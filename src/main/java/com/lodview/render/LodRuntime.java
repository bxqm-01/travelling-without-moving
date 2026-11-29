package com.lodview.render;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import com.lodview.client.LodCompositor;
import com.lodview.client.LodGenQueue;
import com.lodview.client.LodSystem;
import com.lodview.client.RegionSampler;
import com.lodview.core.ColumnView;
import com.lodview.core.FrustumInfo;
import com.lodview.core.LodStats;
import com.lodview.core.LodStore;
import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodTileFiller;
import com.lodview.data.McColumnSupplier;
import com.lodview.pipeline.BorderHeights;
import com.lodview.pipeline.ColumnPipeline;
import com.lodview.store.MapLodStore;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.ShaderInstance;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.lodview.LodView;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P4 运行时：把「数据源 → store → pipeline → GL」串起来，并挂到 LodSystem 的事件上。
 *
 * <p>默认<b>不</b>启用：{@link com.lodview.client.LodSystem#USE_V2} 与 {@link #enabled} 都是 false，
 * 所以 0.4.8 的旧渲染路径（LodRenderer / FarTiers / 合成器）行为逐字节不变。
 *
 * <p>线程模型（照 {@code LodStore} 的 I3）：
 * <ul>
 *   <li>tick 在客户端主线程（= 渲染线程）跑：填数据、建 mesh、传 VBO；</li>
 *   <li>render 只在 {@code RenderLevelStageEvent} 的 AFTER_SKY 跑，只读 VBO；</li>
 *   <li>两边都不在渲染线程读世界：世界数据只在 tick 通过 {@link ColumnSupplier} 采一次。</li>
 * </ul>
 *
 * <h2>与旧路径的关系</h2>
 * USE_V2=true 时 {@link com.lodview.client.LodRenderer#enabled} 被置 false：
 * 旧 L2/L3 与 {@code FarTiers}（它的 handler 开头就判 {@code LodRenderer.enabled}）一起停，
 * 合成器仍复用（v2 自己 begin/end，AFTER_CUTOUT_BLOCKS 照旧合成）。
 */
public final class LodRuntime {

    private static final Logger LOG = LoggerFactory.getLogger("LodView");

    /** 与 {@code LodTileFiller} 的三参构造对齐：3 轮 INTERP 扩散，边界过渡更连续。 */
    private static final int INTERP_PASSES = 3;
    /** 每客户端 tick 最多新填 2 个 tile：单帧建 mesh 预算 ≤3ms 的一半留给重建。 */
    private static final int FILL_BUDGET_TILES = 6;
    /** 半径上限（tile）：10×32 = 320 格，与旧 L2 的 441 tile 同密度（可见环至少盖过默认视距）。 */
    private static final int MAX_RADIUS_TILES = 24;
    /** 超出「当前半径 + 4」的 VBO 直接释放，避免跑图后显存只增不减。 */
    private static final int EVICT_MARGIN_TILES = 4;

    /** 生效开关：由 {@code LodSystem.applyMode()} 维护（USE_V2 && mode 不是 2/3）。 */
    public static boolean enabled = false;

    private static LodRuntime instance;
    private static WeakReference<Level> lastLevel = new WeakReference<>(null);
    /** F7 诊断：0=事件矩阵 1=JOML lookAt 2=事件矩阵、bob 放回投影（默认，实测正确）3=只平移。 */
    public static volatile int VIEW_MODE = 2;

    public static void cycleViewMode() {
        VIEW_MODE = (VIEW_MODE + 1) % 4;
        System.out.println("[LodView] view mode = " + VIEW_MODE);
    }

    /** 自检：相机正前方 100 格的 NDC 与相机 yaw/pitch（F3 HUD 显示）。 */
    private static volatile float DBG_NDC_X, DBG_NDC_Y, DBG_NDC_Z, DBG_YAW, DBG_PITCH;
    private static volatile float DBG_M00, DBG_M02, DBG_M20, DBG_M22;
    private static volatile float DBG_E, DBG_W, DBG_N, DBG_S;

    /** 世界点投影后的 NDC x（镜像自检：面北时 +X 应得正、-X 应得负）。 */
    private static float ndcX(Matrix4f proj, Matrix4f mv, double x, double y, double z) {
        final org.joml.Vector4f p = new org.joml.Vector4f((float) x, (float) y, (float) z, 1.0f)
                .mul(new Matrix4f(proj).mul(mv));
        return p.w == 0.0f ? Float.NaN : p.x / p.w;
    }

    private final MapLodStore store = new MapLodStore();
    private final ColumnPipeline pipeline = new ColumnPipeline();
    private final GlRenderBackend backend = new GlRenderBackend();
    private final LodTileFiller filler;
    private final ColumnSupplier supplier;
    private final Map<Long, Integer> builtVersion = new HashMap<>();
    private long centerTile;
    private int radiusTiles;

    private LodRuntime(Minecraft mc) {
        // RegionSampler 读 .mca 文件、LodGenQueue 读运行期生成队列：两条都只是“候选数据”，
        // 状态机（REGION/GEN/GEN2/INTERP）由 McColumnSupplier 决定，store 只负责落库。
        this.supplier = new McColumnSupplier(mc,
                (x, z) -> RegionSampler.sample(mc, x, z),
                LodGenQueue::dataAt);
        this.filler = new LodTileFiller(store, supplier, INTERP_PASSES);
    }

    // ------------------------------------------------------------------ 事件入口

    /** 客户端 tick：mc.level 为 null 时清空并退出；任何异常都关掉 v2 而不是每帧刷屏。 */
    public static void onClientTick(ClientTickEvent.Post event) {
        if (!LodSystem.USE_V2 || !enabled) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            shutdown();
            return;
        }
        if (mc.level != lastLevel.get()) {
            shutdown();
            lastLevel = new WeakReference<>(mc.level);
        }
        if (mc.player == null) {
            return;
        }
        if (instance == null) {
            instance = new LodRuntime(mc);
        }
        try {
            instance.tick(mc);
        } catch (Throwable t) {
            fail("tick", t);
        }
    }

    /** AFTER_SKY：先开合成 pass，再画 v2，最后把主 framebuffer 绑回来。 */
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!LodSystem.USE_V2 || event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS) {
            return;
        }
        final LodRuntime rt = instance;
        if (rt == null || !enabled) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        try {
            // F6：合成器关掉时不 early-return，而是直接画进主 framebuffer（旁路 FBO）。
            final boolean pass = LodCompositor.beginIfNeeded(mc);
            try {
                final Vec3 cam = event.getCamera().getPosition();
                final org.joml.Vector3f look = event.getCamera().getLookVector();
                // 与旧路径（已验证可用）完全同一条：AFTER_SOLID 的事件矩阵已含相机旋转，
                // 只补一层 translate(-cam) 就得到相机相对视图。
                final Matrix4f mv = new Matrix4f(event.getModelViewMatrix());
                mv.translate((float) -cam.x, (float) -cam.y, (float) -cam.z);
                final Matrix4f bob = viewBobbing(event);
                if (bob != null && VIEW_MODE != 2) {
                    mv.set(bob.mul(mv)); // 原版把 bob 左乘进 view：mv = B · (R · T(-cam))
                }
                // F7 诊断：切换四种视图源，逐一排除“矩阵没进 shader / 顶点空间错位”。
                switch (VIEW_MODE) {
                    case 1 -> mv.set(new Matrix4f().lookAt(
                            (float) cam.x, (float) cam.y, (float) cam.z,
                            (float) (cam.x + look.x), (float) (cam.y + look.y), (float) (cam.z + look.z),
                            0.0f, 1.0f, 0.0f));
                    case 3 -> mv.set(new Matrix4f().translate((float) -cam.x, (float) -cam.y, (float) -cam.z));
                    default -> {
                    }
                }
                final Matrix4f proj0 = wideProjection(unbobbedProjection(event, bob));
                // F7 view=2 定为默认：bob 不再左乘进 view，而是按原版放回投影（P' = P × B），
                // 避免“手写 bob 空间”与 MC 的约定打架；view=2 实测是唯一方向正确的组合。
                final Matrix4f proj = (VIEW_MODE == 2 && bob != null) ? new Matrix4f(proj0).mul(bob) : proj0;
                // 自检：把“相机正前方 100 格”投影一次，NDC 应接近 (0,0,-某值)。
                // 若这里正常而画面仍摊平，就不是视图矩阵的问题，而是绘制/合成阶段。
                {
                    final float sx = (float) (cam.x + look.x * 100.0);
                    final float sy = (float) (cam.y + look.y * 100.0);
                    final float sz = (float) (cam.z + look.z * 100.0);
                    final org.joml.Vector4f p = new org.joml.Vector4f(sx, sy, sz, 1.0f)
                            .mul(new Matrix4f(proj).mul(mv));
                    if (p.w != 0.0f) {
                        DBG_NDC_X = p.x / p.w;
                        DBG_NDC_Y = p.y / p.w;
                        DBG_NDC_Z = p.z / p.w;
                    }
                    DBG_YAW = event.getCamera().getYRot();
                    DBG_PITCH = event.getCamera().getXRot();
                    DBG_M00 = mv.m00();
                    DBG_M02 = mv.m02();
                    DBG_M20 = mv.m20();
                    DBG_M22 = mv.m22();
                    DBG_E = ndcX(proj, mv, cam.x + 50, cam.y, cam.z);
                    DBG_W = ndcX(proj, mv, cam.x - 50, cam.y, cam.z);
                    DBG_N = ndcX(proj, mv, cam.x, cam.y, cam.z - 50);
                    DBG_S = ndcX(proj, mv, cam.x, cam.y, cam.z + 50);
                }
                rt.render(new FrustumInfo(mv, proj, cam.x, cam.y, cam.z));
                if (pass && rt.backend.drawnTiles() > 0 && LodCompositor.isPassOpen()) {
                    LodCompositor.markDrew();
                }
            } finally {
                if (pass) {
                    LodCompositor.endPass(mc);
                }
            }
        } catch (Throwable t) {
            fail("render", t);
        }
    }

    /** 仅 USE_V2 时多一行诊断：tiles/valid/interp/none 直接来自 store.stats()。 */
    public static void onRenderGui(RenderGuiEvent.Post event) {
        if (!LodSystem.USE_V2) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null || mc.player == null) {
            return;
        }
        // 只在 F3 调试屏显示，避免和整合包自带的 HUD 互相遮挡
        if (!mc.getDebugOverlay().showDebugScreen()) {
            return;
        }
        final LodRuntime rt = instance;
        if (rt == null) {
            return;
        }
        final LodStats stats = rt.store.stats();
        final GuiGraphics g = event.getGuiGraphics();
        // draw=本帧实际提交/被径向剔除跳过（P5e）；两个计数都由 GlRenderBackend.draw 每帧重置
        final String line = "v2 tiles=" + stats.tiles()
                + " valid=" + stats.validColumns()
                + " interp=" + stats.count(State.INTERP)
                + " none=" + stats.count(State.NONE)
                + " draw=" + rt.backend.drawnTiles() + "/" + rt.backend.skippedTiles();
        g.drawString(mc.font, line,
                g.guiWidth() - 6 - mc.font.width(line), g.guiHeight() - 6 - 12 * 3, 0xFF66FF99, true);
        final String dbg = String.format(java.util.Locale.ROOT,
                "view=%d ndc=(%.2f,%.2f,%.2f) yaw=%.0f E=%.2f W=%.2f N=%.2f S=%.2f",
                VIEW_MODE, DBG_NDC_X, DBG_NDC_Y, DBG_NDC_Z, DBG_YAW, DBG_E, DBG_W, DBG_N, DBG_S);
        g.drawString(mc.font, dbg,
                g.guiWidth() - 6 - mc.font.width(dbg), g.guiHeight() - 6 - 12 * 5, 0xFF66FF99, true);
    }

    /** 关闭/换世界时释放全部 GL 资源与数据。可从 tick、F10、异常路径调用（都在渲染线程）。 */
    public static void shutdown() {
        final LodRuntime rt = instance;
        instance = null;
        lastLevel = new WeakReference<>(null);
        if (rt == null) {
            return;
        }
        try {
            rt.store.clear();
            rt.builtVersion.clear();
            rt.backend.disposeAll();
            // v2 打开时旧 LodRenderer 停用，它原本承担的世界切换清理必须由这里补上
            RegionSampler.reset();
            LodGenQueue.reset();
        } catch (Throwable t) {
            LOG.error("[LodView] v2 shutdown 失败：{}", t.toString());
        }
    }

    // ------------------------------------------------------------------ 每 tick

    private void tick(Minecraft mc) {
        final int px = Mth.floor(mc.player.getX());
        final int pz = Mth.floor(mc.player.getZ());
        final int ctx = Math.floorDiv(px, LodStore.TILE_SIZE);
        final int ctz = Math.floorDiv(pz, LodStore.TILE_SIZE);
        centerTile = MapLodStore.key(ctx, ctz);

        final int rd = Math.max(2, mc.options.getEffectiveRenderDistance());
        // 比原版视距多 2 个 tile：保证 LOD 至少有一圈露在真地形之外（否则被合成器全让位，等于没画）
        radiusTiles = Math.min(MAX_RADIUS_TILES, rd + 2);

        // 0) 半径外淘汰：数据与 GL 资源一起丢，避免长距离飞行时无限堆积
        final int evictR = radiusTiles + 2;
        final java.util.Iterator<java.util.Map.Entry<Long, Integer>> evictIt = builtVersion.entrySet().iterator();
        while (evictIt.hasNext()) {
            final java.util.Map.Entry<Long, Integer> e = evictIt.next();
            final int etx = (int) (e.getKey() >> 32);
            final int etz = (int) (long) e.getKey();
            if (Math.abs(etx - ctx) > evictR || Math.abs(etz - ctz) > evictR) {
                backend.dispose(etx, etz);
                store.removeTile(etx, etz);
                evictIt.remove();
            }
        }

        // 1) 补数据：每 tick 2 个 tile，由近到远成环推进
        filler.fillSome(ctx, ctz, radiusTiles, FILL_BUDGET_TILES);

        // 2) 版本变了就重建：snapshot -> pipeline -> VBO
        int rebuilt = 0;
        int empty = 0;
        outer:
        for (int dz = -radiusTiles; dz <= radiusTiles; dz++) {
            for (int dx = -radiusTiles; dx <= radiusTiles; dx++) {
                final int tx = ctx + dx;
                final int tz = ctz + dz;
                final long k = MapLodStore.key(tx, tz);
                final int version = store.version(tx, tz);
                if (version < 0) {
                    // tile 不存在：顺手清掉可能残留的 VBO（store.clear 之外的擦除路径）
                    if (builtVersion.remove(k) != null) {
                        backend.dispose(tx, tz);
                    }
                    continue;
                }
                final Integer seen = builtVersion.get(k);
                if (seen != null && seen.intValue() == version) {
                    continue; // 已是最新
                }
                final TileSnapshot snap = store.snapshot(tx, tz);
                if (snap == null) {
                    continue;
                }
                // v2 默认 LIGHTMAP：生成器把每列 packed light 写进顶点 alpha，GL 侧原样上传。
                // 旧路径的 heights 是 34×34、外面一圈是真实邻列，所以 tile 公共边上照常出墙；
                // 这里按同一口径把快照外那一圈（cell 索引 lx/lz ∈ [-1,32]）从 store 采出来，
                // 让 v2 的边界墙与旧路径逐顶点一致（少了它每个 tile 边界会留 1 格竖缝）。
                final int cell = MeshOptions.DEFAULT.cell();
                final BorderHeights borders = (lx, lz) -> {
                    final long wx = ((long) snap.tx() * TileSnapshot.SIZE + lx) * cell;
                    final long wz = ((long) snap.tz() * TileSnapshot.SIZE + lz) * cell;
                    final ColumnView view = store.column((int) wx, (int) wz);
                    return view == null || !view.present() ? BorderHeights.NONE : view.height();
                };
                final Mesh mesh = pipeline.build(snap, MeshOptions.DEFAULT, borders);
                backend.upload(tx, tz, mesh);
                builtVersion.put(k, mesh.version());
                if (mesh.vertexCount() > 0) {
                    rebuilt++;
                } else {
                    empty++;
                }
                // 每 tick 只重建有限个 tile，避免一次补 2400 个把一帧拖死
                if (rebuilt + empty >= 8) {
                    break outer;
                }
            }
        }

        // 3) 淘汰远处的 VBO
        evictFar(ctx, ctz);

        if (rebuilt + empty > 0) {
            LOG.debug("[LodView] v2 center={} radius={} rebuilt={} empty={} vbo={}",
                    centerTile, radiusTiles, rebuilt, empty, backend.tileCount());
        }
    }

    /** 释放 Chebyshev 距离超过 radius+margin 的 tile（只针对已建过版本的 tile）。 */
    private void evictFar(int ctx, int ctz) {
        final int limit = radiusTiles + EVICT_MARGIN_TILES;
        final Iterator<Map.Entry<Long, Integer>> it = builtVersion.entrySet().iterator();
        while (it.hasNext()) {
            final long k = it.next().getKey();
            final int tx = (int) (k >> 32);
            final int tz = (int) k;
            if (Math.max(Math.abs(tx - ctx), Math.abs(tz - ctz)) > limit) {
                it.remove();
                backend.dispose(tx, tz);
            }
        }
    }

    // ------------------------------------------------------------------ 每帧

    private void render(FrustumInfo frustum) {
        backend.draw(frustum, 1.0f);
    }

    // ------------------------------------------------------------------ 相机辅助

    /**
     * F7 诊断用红标记：在相机正前方 20 格放一个 2×2 的面片，走与 LOD 完全相同的
     * shader/矩阵路径。矩阵正确时它永远压在准星上；矩阵少了旋转时它会随转头跑到侧面。
     */
    private static void drawMarker(Matrix4f mv, Matrix4f proj, Vec3 cam, org.joml.Vector3f look) {
        final ShaderInstance shader = LodView.getTerrainShader();
        if (shader == null) {
            return;
        }
        final float cx = (float) (cam.x + look.x * 20.0);
        final float cy = (float) (cam.y + look.y * 20.0);
        final float cz = (float) (cam.z + look.z * 20.0);
        final org.joml.Vector3f up = new org.joml.Vector3f(0, 1, 0);
        final org.joml.Vector3f right = new org.joml.Vector3f(look).cross(up, new org.joml.Vector3f());
        if (right.lengthSquared() < 1e-6f) {
            right.set(1, 0, 0);
        } else {
            right.normalize();
        }
        final org.joml.Vector3f upv = new org.joml.Vector3f();
        new org.joml.Vector3f(look).cross(right, upv).normalize();
        final ByteBufferBuilder bytes = new ByteBufferBuilder(256);
        try {
            final BufferBuilder b = new BufferBuilder(bytes, VertexFormat.Mode.TRIANGLES,
                    DefaultVertexFormat.POSITION_COLOR);
            final int argb = 0x0FFF0000;
            final float[] quad = {-1, -1, 1, -1, 1, 1, -1, -1, 1, 1, -1, 1};
            for (int i = 0; i < quad.length; i += 2) {
                b.addVertex(cx + right.x * quad[i] + upv.x * quad[i + 1],
                                cy + right.y * quad[i] + upv.y * quad[i + 1],
                                cz + right.z * quad[i] + upv.z * quad[i + 1])
                        .setColor(argb);
            }
            final MeshData data = b.build();
            if (data != null) {
                com.mojang.blaze3d.vertex.BufferUploader.drawWithShader(data);
                data.close();
            }
        } finally {
            bytes.close();
        }
    }


    /**
     * 视角晃动矩阵 B（相机空间）。原版是 {@code projection.mul(bobPose)}，即 P' = P × B；
     * 而 view 侧要的是 {@code B · (R · T(-cam))}（左乘），两者乘反了远处会剧烈乱晃。
     *
     * <p>与 {@code LodRenderer.viewBobbing} 逐行一致（那边是包私有，render 包调不到；
     * 不为了复用而扩大旧文件可见性）。
     */
    private static Matrix4f viewBobbing(RenderLevelStageEvent event) {
        final Minecraft mc = Minecraft.getInstance();
        if (!mc.options.bobView().get() || !(mc.getCameraEntity() instanceof Player p)) {
            return null;
        }
        final float pt = event.getPartialTick().getGameTimeDeltaPartialTick(false);
        final float f = p.walkDist - p.walkDistO;
        final float f1 = -(p.walkDist + f * pt);
        final float f2 = Mth.lerp(pt, p.oBob, p.bob);
        final float tx = Mth.sin(f1 * (float) Math.PI) * f2 * 0.5f;
        final float ty = -Math.abs(Mth.cos(f1 * (float) Math.PI) * f2);
        final float rz = Mth.sin(f1 * (float) Math.PI) * f2 * 3.0f * ((float) Math.PI / 180f);
        final float rx = Math.abs(Mth.cos(f1 * (float) Math.PI - 0.2f) * f2) * 5.0f * ((float) Math.PI / 180f);
        return new Matrix4f().translate(tx, ty, 0.0f).rotateZ(rz).rotateX(rx);
    }

    /** 从 P' 里剥掉 bob：直接反解 fov 会带 cos(俯仰) 误差，远处放大成几个格的上下浮动。 */
    private static Matrix4f unbobbedProjection(RenderLevelStageEvent event, Matrix4f bob) {
        final Matrix4f proj = new Matrix4f(event.getProjectionMatrix());
        if (bob == null) {
            return proj;
        }
        return proj.mul(new Matrix4f(bob).invert());
    }

    /**
     * LOD 专用投影：沿用原版 fov/aspect，far 固定 12000（与合成器的 lodFar 必须一致）。
     * 原版 far 随视距走（8 视距约 512 格），远景会被投影面裁掉。
     */
    private static Matrix4f wideProjection(Matrix4f base) {
        final float m00 = base.m00();
        final float m11 = base.m11();
        if (m11 > 1.0e-4f && Math.abs(m00) > 1.0e-6f) {
            final float fov = 2.0f * (float) Math.atan(1.0f / m11);
            final float aspect = m11 / m00;
            return new Matrix4f().perspective(fov, aspect, 0.05f, 12000f);
        }
        return new Matrix4f(base);
    }

    // ------------------------------------------------------------------ 失败处理

    /** 一次异常就永久关掉 v2（并打完整栈），避免每帧刷屏把日志写爆。 */
    private static void fail(String where, Throwable t) {
        LOG.error("[LodView] v2 {} 异常，已关闭 USE_V2（重启用需 F10 重新打开）：{}", where, t.toString());
        LOG.error("[LodView] v2 failure", t);
        LodSystem.USE_V2 = false;
        enabled = false;
        try {
            shutdown();
        } catch (Throwable ignored) {
            // shutdown 自己已经兜底，这里不再掩盖原始异常
        }
        try {
            // 把旧路径的开关重新推一遍：否则 LodRenderer.enabled 会停在 false，两层一起没
            LodSystem.applyMode();
        } catch (Throwable ignored) {
            // 回退失败也不该让原始异常被吞掉之外的后果放大
        }
    }
}

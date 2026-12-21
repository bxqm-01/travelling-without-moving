package com.lodview.render;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.lodview.LodView;
import com.lodview.core.CompactPlan;
import com.lodview.core.FogCurve;
import com.lodview.core.FrustumInfo;
import com.lodview.core.Mesh;
import com.lodview.core.MistField;
import com.lodview.core.MultiDrawPlan;
import com.lodview.core.RenderBackend;
import com.lodview.core.SwitchTable;
import com.lodview.core.TileKey;
import com.lodview.store.MapLodStore;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.shaders.Uniform;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL;
import org.lwjgl.opengl.GL14;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P4 执行层：所有 tile 的顶点写进**同一块 arena VBO**，绘制时只设一次 uniform、
 * 只切一次 VAO，然后逐 tile {@code glDrawArrays(first,count)}。
 *
 * <p>内存管理：arena 只追加、不回收空洞；空洞超过活数据一半时用
 * {@code glCopyBufferSubData} 在 GPU 侧把活 tile 紧凑重排进新 buffer。
 * 1.3.7 起**不再保留每 tile 的 CPU 副本**（那 ≈240MB 纯冗余）：上传只用一块复用暂存，
 * 重排直接读旧 VBO。
 *
 * <p>注意（踩过的坑）：替换同一 tile 时**不能**把旧区间还回 used——旧字节还在 buffer 里，
 * 还回去会让下一次追加覆盖别的 tile 的数据（表现为远景变黑/错位）。
 */
public final class GlRenderBackend implements RenderBackend {

    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");

    /** 一个 tile 的边长（方块）：L2=32，L3=64。仅用于剔除中心计算。 */
    private final int tileBlocks;

    public GlRenderBackend() {
        this(32);
    }

    public GlRenderBackend(int tileBlocks) {
        this.tileBlocks = Math.max(1, tileBlocks);
    }

    /** 顶点存储：VAO/VBO 槽池、上传、释放、扩容与紧凑重排全部交给 VertexArena。 */
    private final VertexArena arena = new VertexArena();

    private int drawnTiles;
    private int occludedTiles;
    private Occluder occluder;
    private int skippedTiles;
    private boolean warnedThread;
    /** V1 合批开关：-Dlodview.nomultidraw=true 可退回逐 tile glDrawArrays（A/B 对照）。 */
    public static volatile boolean MULTI_DRAW = com.lodview.core.SwitchTable.multiDraw();
    private IntBuffer firstBuf;
    private IntBuffer countBuf;
    private boolean multiDrawErrorLogged;
    /** 复用 projection×view，避免每层每帧 new 一个 Matrix4f。 */
    private final Matrix4f vpScratch = new Matrix4f();
    /** 按 ShaderInstance 身份缓存 uniform 对象，避免每帧按名字查找 5 次。 */
    private ShaderInstance uniformShader;
    private Uniform depthAUniform;
    private Uniform depthBUniform;
    private Uniform fogColorUniform;
    private Uniform fogHUniform;
    private Uniform fogFarUniform;
    private Uniform mistOnUniform;
    private Uniform mistOriginUniform;
    private Uniform mistSpanUniform;

    /** V1 水汽距离场（各层共享同一实例，纹理在 MistTexture 里只上传一份）。 */
    private MistField mist;

    public void setMist(MistField field) {
        this.mist = field;
    }

    // ------------------------------------------------------------------ 上传

    @Override
    public void upload(int tx, int tz, Mesh mesh) {
        arena.upload(tx, tz, mesh);
    }

    // ------------------------------------------------------------------ 绘制

    /** 合成器做深度重映射用的系数（LodRuntime 每帧写）。 */
    public static volatile float depthA = 1.0f;
    public static volatile float depthB = 0.0f;
    /** 阶段 C：边缘雾 far（块）；不大于 1 表示关闭边缘雾。由 LodRuntime 每帧写。 */
    public static volatile float fogFar = 0.0f;
    /** 阶段 D：本帧 LOD 宽投影 near/far（合成器按同一组数值线性化深度）。 */
    public static volatile float viewNear = com.lodview.core.ViewRange.NEAR;
    public static volatile float viewFar = com.lodview.core.ViewRange.BASE_FAR;
    /** 阶段 D：圆形绘制边界（块；0=关闭）。只对最外层设置。 */
    private float circleLimit = 0.0f;

    public void setCircleLimit(float blocks) {
        this.circleLimit = blocks > 0.0f ? blocks : 0.0f;
    }

    @Override
    public void draw(FrustumInfo frustum, float partialTick) {
        drawnTiles = 0;
        skippedTiles = 0;
        occludedTiles = 0;
        if (frustum == null || !requireRenderThread("draw") || arena.isEmpty()) {
            return;
        }
        final ShaderInstance shader = LodView.getTerrainShader();
        if (shader == null) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        final Matrix4f view = frustum.view();
        final Matrix4f proj = frustum.projection();
        // V3a：本帧的 projection×view，给合成 pass 的 scissor 包围盒用（每层算一次）。
        final Matrix4f vp = vpScratch.set(proj).mul(view);
        final float camX = (float) frustum.camX();
        final float camY = (float) frustum.camY();
        final float camZ = (float) frustum.camZ();

        final boolean mistOn = SwitchTable.mist() && mist != null && mist.ready();
        final int mistTex = mistOn ? MistTexture.ensure(mist) : 0;
        RenderSystem.setShaderTexture(3, mistTex);
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        // 原版 lightmap 绑到 unit 2；shader 的 Sampler2 直接采它（昼夜/天气/亮度同步）
        mc.gameRenderer.lightTexture().turnOnLightLayer();
        try {
            RenderSystem.setShader(() -> shader);
            // 关键：必须走原版的 setDefaultUniforms —— 它会把 Sampler0..11 逐个设成
            // RenderSystem.getShaderTexture(i)（lightmap 在 unit 2）。只手动设 ModelViewMat/ProjMat
            // 会让 Sampler2 停在默认 0，光照查错纹理 ⇒ 整片远景发黑（1.2.41–43 的黑屏根因）。
            shader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, view, proj, mc.getWindow());
            if (uniformShader != shader) {
                uniformShader = shader;
                depthAUniform = shader.getUniform("DepthA");
                depthBUniform = shader.getUniform("DepthB");
                fogColorUniform = shader.getUniform("TmxFogColor");
                fogHUniform = shader.getUniform("TmxFogH");
                fogFarUniform = shader.getUniform("TmxFogFar");
                mistOnUniform = shader.getUniform("TmxMistOn");
                mistOriginUniform = shader.getUniform("TmxMistOrigin");
                mistSpanUniform = shader.getUniform("TmxMistSpan");
            }
            if (depthAUniform != null) {
                depthAUniform.set(depthA);
            }
            if (depthBUniform != null) {
                depthBUniform.set(depthB);
            }
            // 阶段 C：雾色取原版当前帧的 shader fog color（昼夜/天气/群系自动同步）。
            if (fogColorUniform != null) {
                final float[] fc = RenderSystem.getShaderFogColor();
                fogColorUniform.set(fc[0], fc[1], fc[2], 1.0f);
            }
            if (fogHUniform != null) {
                fogHUniform.set(fogFar > 1.0f ? FogCurve.H : 1.0e30f);
            }
            if (fogFarUniform != null) {
                fogFarUniform.set(fogFar > 1.0f ? fogFar : 0.0f);
            }
            if (mistOnUniform != null) {
                mistOnUniform.set(mistOn ? 1.0f : 0.0f);
            }
            if (mistOn && mistOriginUniform != null) {
                mistOriginUniform.set((float) mist.originCellX() * MistField.CELL,
                        (float) mist.originCellZ() * MistField.CELL);
            }
            if (mistOn && mistSpanUniform != null) {
                mistSpanUniform.set((float) mist.spanCells() * MistField.CELL);
            }
            shader.apply();

            GL30.glBindVertexArray(arena.vao());
            try {
                // 每帧一次：atan/cos/sqrt 与相机位置都与 tile 无关，逐 tile 只剩点乘。
                final RadialCull.Frame cull = RadialCull.frame(view, proj, camX, camY, camZ);
                final boolean multi = MULTI_DRAW && GL.getCapabilities().glMultiDrawArrays != 0L;
                int batch = 0;
                if (multi) {
                    ensureDrawBuffers(arena.size());
                    firstBuf.limit(firstBuf.capacity());
                    countBuf.limit(countBuf.capacity());
                }
                for (Map.Entry<Long, int[]> entry : arena.ranges().entrySet()) {
                    final long key = entry.getKey();
                    final int tx = TileKey.tx(key);
                    final int tz = TileKey.tz(key);
                    final int[] bb = arena.bounds(key);
                    final int minY = bb == null ? -2048 : bb[0];
                    final int maxY = bb == null ? 4096 : bb[1];
                    if (RadialCull.cullsBox(cull, tx * (float) tileBlocks + tileBlocks * 0.5f,
                            minY, maxY, tz * (float) tileBlocks + tileBlocks * 0.5f, tileBlocks)) {
                        skippedTiles++;
                        continue;
                    }
                    if (circleLimit > 1.0f) {
                        final float bx0 = tx * (float) tileBlocks;
                        final float bx1 = bx0 + tileBlocks;
                        final float bz0 = tz * (float) tileBlocks;
                        final float bz1 = bz0 + tileBlocks;
                        final float dx = camX < bx0 ? bx0 - camX : (camX > bx1 ? camX - bx1 : 0.0f);
                        final float dz = camZ < bz0 ? bz0 - camZ : (camZ > bz1 ? camZ - bz1 : 0.0f);
                        if (dx * dx + dz * dz > circleLimit * circleLimit) {
                            skippedTiles++;
                            continue;
                        }
                    }
                    if (occluder != null && bb != null && occluder.hidden(tx, tz, tileBlocks, bb[1])) {
                        occludedTiles++;
                        continue;
                    }
                    // V3a：只有真正要提交绘制的 tile 才计入屏幕包围盒（剔除掉的不算）。
                    final float bx0 = tx * (float) tileBlocks;
                    final float bz0 = tz * (float) tileBlocks;
                    LodScreenBounds.includeBox(bx0, minY, bz0,
                            bx0 + tileBlocks, maxY, bz0 + tileBlocks, vp);
                    final int[] range = entry.getValue();
                    final int first = MultiDrawPlan.first(range[0], VertexArena.VERTEX_BYTES);
                    if (multi) {
                        firstBuf.put(batch, first);
                        countBuf.put(batch, range[1]);
                        batch++;
                    } else {
                        GL11.glDrawArrays(GL11.GL_TRIANGLES, first, range[1]);
                        drawnTiles++;
                    }
                }
                if (multi && batch > 0) {
                    // 注意：SIZE 是数组长度/remaining()；必须用 position/limit 精确裁剪到 batch。
                    firstBuf.position(0).limit(batch);
                    countBuf.position(0).limit(batch);
                    try {
                        GL14.glMultiDrawArrays(GL11.GL_TRIANGLES, firstBuf, countBuf);
                        drawnTiles += batch;
                    } catch (RuntimeException e) {
                        // A4：multiDraw 失败只在本帧降级为逐 tile 重画，绝不向上抛（否则会连锁 fail() 停掉整个模组）。
                        MULTI_DRAW = false;
                        if (!multiDrawErrorLogged) {
                            multiDrawErrorLogged = true;
                            LOG.error("[TWM] glMultiDrawArrays 失败，已切换回逐 tile 绘制", e);
                        }
                        for (int i = 0; i < batch; i++) {
                            try {
                                GL11.glDrawArrays(GL11.GL_TRIANGLES, firstBuf.get(i), countBuf.get(i));
                                drawnTiles++;
                            } catch (RuntimeException ignored) {
                                // 二次异常同样吞掉（只记一次日志），渲染失败不应连锁停掉数据/调度。
                                break;
                            }
                        }
                    } finally {
                        firstBuf.limit(firstBuf.capacity());
                        countBuf.limit(countBuf.capacity());
                    }
                }
            } finally {
                GL30.glBindVertexArray(0);
            }
        } finally {
            mc.gameRenderer.lightTexture().turnOffLightLayer();
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            RenderSystem.enableBlend();
        }
    }

    private void ensureDrawBuffers(int n) {
        final int cap = MultiDrawPlan.capacity(firstBuf == null ? 0 : firstBuf.capacity(), n, 256);
        if (firstBuf != null && firstBuf.capacity() >= n) {
            return;
        }
        firstBuf = ByteBuffer.allocateDirect(cap * Integer.BYTES)
                .order(ByteOrder.nativeOrder()).asIntBuffer();
        countBuf = ByteBuffer.allocateDirect(cap * Integer.BYTES)
                .order(ByteOrder.nativeOrder()).asIntBuffer();
    }

    /**
     * P3-b：逐 tile 遮挡判定。tileBlocks 是该层的 tile 边长（32/64/128），
     * 由 backend 自己传下来 —— 不要在谓词里写死某一层的尺寸。
     * topY 是该 tile 的世界最高点；必须无副作用、可每帧调用。
     */
    public interface Occluder {
        boolean hidden(int tx, int tz, int tileBlocks, int topY);
    }

    public void setOccluder(Occluder occluder) {
        this.occluder = occluder;
    }

    public int occludedTiles() {
        return occludedTiles;
    }

    /**
     * 该 tile 已上传网格的最高点（世界 Y 取整）；未上传返回 {@link Integer#MIN_VALUE}。
     * <p>只给统计/诊断用：让 HUD 的 occ= 与绘制期 drawCut 走同一个判据（topY + blockedRect）。
     */
    public int topOf(int tx, int tz) {
        final int[] b = arena.bounds(TileKey.of(tx, tz));
        return b == null ? Integer.MIN_VALUE : b[1];
    }

    public int drawnTiles() {
        return drawnTiles;
    }

    public int skippedTiles() {
        return skippedTiles;
    }

    /** 当前持有的 tile 数（诊断/HUD 用）。 */
    public int tileCount() {
        return arena.size();
    }

    /** arena 已用/总量（字节），HUD 诊断用。 */
    public int usedBytes() {
        return arena.usedBytes();
    }

    public int capacityBytes() {
        return arena.capacityBytes();
    }

    /** 活数据字节（HUD 用来判断 used 里有多少是能收回的空洞）。 */
    /** Diagnostic: 已不再常驻 per-tile 副本，恒为 0（HUD 兼容保留）。 */
    public int copiesCount() {
        return 0;
    }

    /** Diagnostic: 上传暂存块的字节数（现在只有一块）。 */
    public long copiesBytes() {
        return arena.scratchBytes();
    }

    public long liveBytes() {
        return arena.liveBytes();
    }

    // ------------------------------------------------------------------ 释放

    @Override
    public void dispose(int tx, int tz) {
        if (!requireRenderThread("dispose")) {
            return;
        }
        arena.releaseKey(tx, tz);
    }

    /** 释放整个 arena（换世界/关闭 v2 时用）。 */
    public void disposeAll() {
        if (!requireRenderThread("disposeAll")) {
            return;
        }
        arena.disposeAll();
        MistTexture.dispose();
    }


    private boolean requireRenderThread(String what) {
        if (RenderSystem.isOnRenderThread()) {
            return true;
        }
        if (!warnedThread) {
            warnedThread = true;
            LOG.warn("[TWM] GlRenderBackend.{} 在非渲染线程被调用，已忽略（后续同类调用不再提示）", what);
        }
        return false;
    }
}

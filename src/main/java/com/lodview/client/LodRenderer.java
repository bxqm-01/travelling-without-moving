package com.lodview.client;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.joml.Matrix4f;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

import com.lodview.LodView;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.GrassBlock;
import net.minecraft.world.level.block.LeavesBlock;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/**
 * Phase 0a：真实地表高度 + 方块柱面（平顶 + 侧壁），验证注入点、矩阵与几何形态。
 *
 * 关键教训（1.21.1）：
 * - RenderSystem.setShader() 只改字段，不 bind program、不上传 uniform；
 *   自己持 VBO 时必须用 drawWithShader(mv, proj, shader)。
 * - 相机矩阵用 event.getModelViewMatrix()/getProjectionMatrix()，不要拿 poseStack 猜。
 * - 上传前必须先 bind 自己的 VAO，否则索引缓冲会挂到别的 VAO 上。
 * - 首帧构建时区块往往还没加载（hasChunk=false），必须"未加载满就重试"，否则要等玩家跨 32 格才重建。
 */
public final class LodRenderer {

    private static final int TILE_SIZE = 32;
    /** 日志用：内层起点（tile 数）。真正的内边界是 vanillaCovers（玩家 rd*16）。 */
    private static int startTiles = 16;
    /**
     * 外环半径（tile 数）：必须盖住外边界 b = snapCeil(px+768, 128)。
     * 对齐后最远可比 768 多 127 格 → 需要 (768+128)/32 = 28 圈。
     */
    private static final int RADIUS = (Boundary.EDGE_L2_T2 + Boundary.quantum(0)) / TILE_SIZE;
    private static int radius = RADIUS;
    /** 建造顺序缓存：按距离中心的远近升序（近的先建），只在 radius 变化时重算。 */
    private static int[] ORDER = new int[0];
    private static int orderRadius = -1;
    private static int tileCount = 441;
    private static final float Y_OFFSET = -0.05f;

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("LodView");
    private static long lastLog;
    private static boolean loggedOnce;

    /** M2：按 tile 增量构建——玩家移动只补新进入范围的 tile，旧 tile 直接复用。 */
    private static final Map<Long, TileMesh> TILES = new HashMap<>();
    /** 交给 T2 前先留着旧 tile 的宽限期（毫秒），避免两层交替时出现空档。 */
    private static final Map<Long, Long> EXPIRE = new HashMap<>();
    /**
     * 每块 tile 最后一次「被需要 / 被看见」的时间。只有它超 60s 且离玩家超 1024 区块（16384 格）
     * 才允许真删 VBO；其余情况一律只是让位（代替层确认覆盖后才 close）。
     */
    private static final Map<Long, Long> SEEN = new HashMap<>();
    private static final long GRACE_MS = 4000L;
    private static final int BUILD_BUDGET_TILES = 1;
    private static final long BUILD_BUDGET_MS = 3L;
    /** 区块没加载时 build 会返回 null；限制每帧尝试次数，避免中心没加载时每帧空扫全部 49 个 tile。 */
    private static final int MAX_BUILD_ATTEMPTS = 8;
    private static int centerTX = Integer.MIN_VALUE;
    private static int centerTZ = Integer.MIN_VALUE;
    private static int builtCols;
    private static int expectedCols;
    /** 弱引用：退出世界后不把旧 Level 钉在内存里。 */
    private static WeakReference<Level> lastLevel = new WeakReference<>(null);
    /** 近处 tile 的 block light 哈希扫描（火把/熔岩变化才重建，昼夜由 shader 处理）。 */
    private static long lastLightCheck;
    /** 每 60s 放掉 region 的"缺失"标记。 */
    private static long lastMissingClear;
    /** 每 5s 打一次环分布，定位"隔环不加载"。 */
    private static long lastRingLog;

    private static void logRings(Minecraft mc) {
        if (mc.player == null) {
            return;
        }
        StringBuilder sb = new StringBuilder();
        for (int d = startTiles; d <= radius; d++) {
            int total = 0;
            int built = 0;
            int inner = 0;
            for (int dx = -d; dx <= d; dx++) {
                for (int dz = -d; dz <= d; dz++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != d) {
                        continue;
                    }
                    total++;
                    int tx = centerTX + dx;
                    int tz = centerTZ + dz;
                    if (TILES.containsKey(key(tx, tz))) {
                        built++;
                    } else if (vanillaCovers(mc, tx, tz)) {
                        inner++;
                    }
                }
            }
            if (d % 2 == 0 || built != total) {
                sb.append(d).append(':').append(built).append('/').append(total)
                        .append("(i").append(inner).append(") ");
            }
        }
        LOG.info("[LodView] rings {} | tiles={} rd={} cache={} pending={} missing={}",
                sb, TILES.size(), mc.options.renderDistance().get(),
                com.lodview.client.RegionSampler.cacheSize(),
                com.lodview.client.RegionSampler.pendingCount(),
                com.lodview.client.RegionSampler.missingCount());
    }

    private record TileMesh(VertexBuffer vb, int loadedCols, int blockHash, int regionCols, int missingCols) {
    }

    /** 构建失败的 tile 冷却 5s 再试：避免「角落 8 个没数据的 tile 每帧重试」把后面的 tile 饿死。 */
    private static final Map<Long, Long> FAILED = new HashMap<>();
    /** 带洞 tile 的补洞扫描节奏：region 文件是玩家跑图时才写盘的，数据会晚到。 */
    private static long lastRefill;
    private static final long REFILL_INTERVAL_MS = 20000L;

    private LodRenderer() {
    }

    public static boolean enabled = true;

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!enabled) {
            return;
        }
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }

        // 换维度/换世界：旧 tile 全部失效
        if (mc.level != lastLevel.get()) {
            lastLevel = new WeakReference<>(mc.level);
            clearTiles();
            FarTiers.clear();
            centerTX = Integer.MIN_VALUE;
            centerTZ = Integer.MIN_VALUE;
        }

        int ptx = Mth.floor(mc.player.getX()) >> 5;
        int ptz = Mth.floor(mc.player.getZ()) >> 5;
        // 环带加宽到 rd+8 圈：原来 rd/2+3（rd=24 时只有 15 tile）让 LOD 只剩 4 圈，
        // 看起来就是"一层层方框"。上限 34，防止 tile 数失控。
        // 固定分层：L3（1 格精度）从视距边界铺到 48 区块（768 格），粗层固定从 768 起。
        // RD 变化只影响开始建造的位置，不影响 L3 的外沿，避免粗层被拉到近处。
        int rdChunks = mc.options.renderDistance().get();
        // 内边界不再按视距算：由 vanillaCovers（rd*16 + 4 角真实区块）判定。
        // 外边界固定 = Boundary 的边界 0（世界对齐 768+），保证玩家移动时整条边一起跳。
        startTiles = Math.min(radius, Math.max(1, rdChunks / 2));
        tileCount = (radius * 2 + 1) * (radius * 2 + 1);
        if (ptx != centerTX || ptz != centerTZ) {
            centerTX = ptx;
            centerTZ = ptz;
            expectedCols = tileCount * TILE_SIZE * TILE_SIZE;
        }
        ensureTiles(mc);
        if (System.currentTimeMillis() - lastMissingClear > 60000L) {
            lastMissingClear = System.currentTimeMillis();
            com.lodview.client.RegionSampler.expireMissing();
        }
        if (System.currentTimeMillis() - lastRingLog > 5000L) {
            lastRingLog = System.currentTimeMillis();
            logRings(mc);
        }

        // 每 5s 只扫近处 3×3 的 tile：谁的光照变了就只重建谁；含 region 列的 tile 不扫（口径对不上）
        long nowLight = System.currentTimeMillis();
        if (nowLight - lastLightCheck >= 5000L) {
            lastLightCheck = nowLight;
            for (int dz = -1; dz <= 1; dz++) {
                for (int dx = -1; dx <= 1; dx++) {
                    int tx = centerTX + dx;
                    int tz = centerTZ + dz;
                    TileMesh tile = TILES.get(key(tx, tz));
                    if (tile == null || tile.regionCols() > 0) {
                        continue;
                    }
                    if (scanTileHash(mc, tx, tz) != tile.blockHash()) {
                        rebuildTile(mc, tx, tz);
                    }
                }
            }
        }
        // 每 8s 补几个带洞的 tile：region 文件是跑图后才写盘的，晚到的数据靠这里填
        if (nowLight - lastRefill >= REFILL_INTERVAL_MS) {
            lastRefill = nowLight;
            refillHoles(mc);
        }
        if (TILES.isEmpty()) {
            return;
        }

        boolean composited = LodCompositor.beginIfNeeded(mc);
        Vec3 cam = event.getCamera().getPosition();
        Matrix4f mv = new Matrix4f(event.getModelViewMatrix());
        mv.translate((float) -cam.x, (float) -cam.y, (float) -cam.z);
        applyViewBobbing(mv, event);

        ShaderInstance shader = LodView.getTerrainShader();
        boolean custom = shader != null;
        if (!custom) {
            shader = GameRenderer.getPositionColorShader();
        }
        Matrix4f proj = wideProjection(unbobbedProjection(event));

        // 显式把原版 lightmap 绑到 texture unit 2，shader 里 Sampler2 直接采它：
        // 昼夜、雨/雷、失明效果、玩家的亮度设置都会和近处真实方块完全同步
        mc.gameRenderer.lightTexture().turnOnLightLayer();

        RenderSystem.enableDepthTest();
        // 不写深度：本层在实心地形之前画，后画的原版地形永远能覆盖它
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        org.joml.Vector3f look = event.getCamera().getLookVector();
        int drawn = 0;
        long drawStart = System.nanoTime();
        // 一次性绑 shader + 上传 uniform：之前每个 tile 都走 drawWithShader（重复 apply/clear、
        // 每帧几千次 program 切换），是 550→150 fps 的主要来源。这里只 apply 一次。
        if (custom) {
            shader.safeGetUniform("ModelViewMat").set(mv);
            shader.safeGetUniform("ProjMat").set(proj);
            shader.safeGetUniform("ColorModulator").set(1.0f, 1.0f, 1.0f, 1.0f);
            shader.apply();
        }
        try {
            for (var entry : TILES.entrySet()) {
                long k = entry.getKey();
                int tx = (int) (k >> 32);
                int tz = (int) k;
                int x0 = tx * TILE_SIZE;
                int z0 = tz * TILE_SIZE;
                // 朝向剔除：tile 中心在相机背后一整格以上就不画（比宽视锥稳，宽视锥在真实 modelview 下会误剔）
                double dx = x0 + TILE_SIZE * 0.5 - cam.x;
                double dy = 80.0 - cam.y;
                double dz = z0 + TILE_SIZE * 0.5 - cam.z;
                if (dx * look.x + dy * look.y + dz * look.z < -TILE_SIZE) {
                    continue;
                }
                VertexBuffer vb = entry.getValue().vb();
                vb.bind();
                if (custom) {
                    vb.draw();
                } else {
                    vb.drawWithShader(mv, proj, shader);
                }
                drawn++;
            }
        } finally {
            if (custom) {
                shader.clear();
            }
            RenderSystem.depthMask(true);
            VertexBuffer.unbind();
            // 复位：避免把 unit 2 的 lightmap 绑定泄漏给后续渲染阶段
            mc.gameRenderer.lightTexture().turnOffLightLayer();
        }
        long drawMs = (System.nanoTime() - drawStart) / 1_000_000L;
        if (composited && drawn > 0 && LodCompositor.isPassOpen()) {
            LodCompositor.markDrew();
        }

        long now = System.currentTimeMillis();
        if (!loggedOnce || now - lastLog > 5000L) {
            loggedOnce = true;
            lastLog = now;
            LOG.info("[LodView] cam={} center=({},{}) tiles={} drawn={} cols={}/{} drawMs={} shader={}",
                    cam, centerTX, centerTZ, TILES.size(), drawn, builtCols, expectedCols, drawMs, custom ? "custom" : "vanilla");
        }
    }

    /**
     * LOD 专用投影：沿用原版的 fov/aspect，但把 far 固定到 12000（L4 画到 8192 格）。
     * 原版投影的 far 随视距走（视距 8 时约 512 格），远景会被投影面直接裁掉——
     * 这就是「开 8 视距看不到完整 LOD、必须开 32」的原因。
     */
    static Matrix4f wideProjection(Matrix4f base) {
        float m00 = base.m00();
        float m11 = base.m11();
        if (m11 > 1.0e-4f && Math.abs(m00) > 1.0e-6f) {
            float fov = 2.0f * (float) Math.atan(1.0f / m11);
            float aspect = m11 / m00;
            return new Matrix4f().perspective(fov, aspect, 0.05f, 12000f);
        }
        return new Matrix4f(base);
    }

    /** 视角晃动矩阵 B（相机空间）。原版把 B 乘进投影：P' = P × B。 */
    static Matrix4f viewBobbing(RenderLevelStageEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (!mc.options.bobView().get() || !(mc.getCameraEntity() instanceof Player p)) {
            return null;
        }
        float pt = event.getPartialTick().getGameTimeDeltaPartialTick(false);
        float f = p.walkDist - p.walkDistO;
        float f1 = -(p.walkDist + f * pt);
        float f2 = Mth.lerp(pt, p.oBob, p.bob);
        float tx = Mth.sin(f1 * (float) Math.PI) * f2 * 0.5f;
        float ty = -Math.abs(Mth.cos(f1 * (float) Math.PI) * f2);
        float rz = Mth.sin(f1 * (float) Math.PI) * f2 * 3.0f * ((float) Math.PI / 180f);
        float rx = Math.abs(Mth.cos(f1 * (float) Math.PI - 0.2f) * f2) * 5.0f * ((float) Math.PI / 180f);
        return new Matrix4f().translate(tx, ty, 0.0f).rotateZ(rz).rotateX(rx);
    }

    /** 视角晃动：原版的 bob 作用在相机空间（绕相机转、平移很小）。
     *  必须“左乘”到已有 view 矩阵：mv = B * (R_cam * T(-cam))。
     *  右乘/直接 rotate 会变成绕世界原点旋转，远处会剧烈乱晃。 */
    static void applyViewBobbing(Matrix4f mv, RenderLevelStageEvent event) {
        Matrix4f bob = viewBobbing(event);
        if (bob != null) {
            mv.set(bob.mul(mv));
        }
    }

    /**
     * 去掉投影里的 bob：原版 renderLevel 里是 projection.mul(bobPose)，即 P' = P × B。
     * 直接从 P' 反解 fov/aspect 会带上 bob 的 cos(俯仰) 误差（最坏 ~0.3°），
     * 远距离会放大成几个格的垂直错位，表现就是“走动时 LOD 上下浮动”。
     */
    static Matrix4f unbobbedProjection(RenderLevelStageEvent event) {
        Matrix4f proj = new Matrix4f(event.getProjectionMatrix());
        Matrix4f bob = viewBobbing(event);
        if (bob == null) {
            return proj;
        }
        return proj.mul(bob.invert());
    }

    /** 供 FarTiers 判断是否换了世界（与 L3 共用同一个 Level 弱引用）。 */
    static Level worldRef() {
        return lastLevel.get();
    }

    static void setWorldRef(Level level) {
        lastLevel = new WeakReference<>(level);
    }

    /** 区块是否在玩家当前渲染距离内（这些区块由原版画，LOD 要让位）。 */
    static boolean insideRenderDistance(Minecraft mc, int cx, int cz) {
        int rd = mc.options.renderDistance().get();
        int pcx = Mth.floor(mc.player.getX()) >> 4;
        int pcz = Mth.floor(mc.player.getZ()) >> 4;
        return Math.abs(cx - pcx) <= rd && Math.abs(cz - pcz) <= rd;
    }

    /** 屏幕左上角常驻 HUD：证明事件在跑、shader 用的是哪条、当前画了多少 tile / 列。 */
    public static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            // 退出世界时 GUI 仍在渲染：在这里释放上个世界遗留的 VBO，避免在菜单里一直占显存
            if (!TILES.isEmpty()) {
                clearTiles();
                centerTX = Integer.MIN_VALUE;
                centerTZ = Integer.MIN_VALUE;
            }
            return;
        }
        if (mc.player == null) {
            return;
        }
        GuiGraphics g = event.getGuiGraphics();
        String shader = LodView.getTerrainShader() != null ? "custom" : "vanilla";
        int holes = 0;
        for (TileMesh t : TILES.values()) {
            holes += t.missingCols();
        }
        g.drawString(mc.font, "LodView 0.3.0  tiles=" + TILES.size() + "/" + tileCount
                + "  cols=" + builtCols + "/" + expectedCols + "  holes=" + holes + "  shader=" + shader,
                6, 6, 0xFFFFFF00, true);
        g.drawString(mc.font, "F8 mode=" + LodView.mode + "  (0 all / 1 noL2 / 2 noL3 / 3 none / 4 noComp)",
                6, 18, 0xFFFFFFFF, true);
    }

    private static int countLoadedColumns(Minecraft mc) {
        if (centerTX == Integer.MIN_VALUE) {
            return 0;
        }
        Level level = mc.level;
        int count = 0;
        for (int dz = -radius; dz <= radius; dz++) {
            for (int dx = -radius; dx <= radius; dx++) {
                int tx = centerTX + dx;
                int tz = centerTZ + dz;
                for (int z = 0; z < TILE_SIZE; z++) {
                    for (int x = 0; x < TILE_SIZE; x++) {
                        int wx = tx * TILE_SIZE + x;
                        int wz = tz * TILE_SIZE + z;
                        if (level.getChunkSource().hasChunk(wx >> 4, wz >> 4)) {
                            count++;
                        }
                    }
                }
            }
        }
        return count;
    }

    private static void clearTiles() {
        for (TileMesh tile : TILES.values()) {
            tile.vb().close();
        }
        TILES.clear();
        FAILED.clear();
        EXPIRE.clear();
        SEEN.clear();
        com.lodview.client.RegionSampler.reset();
        builtCols = 0;
    }

    /** 补洞：挑离玩家最近的两个「建成时有缺列」的 tile 重建；region 数据晚到后它们会自己变完整。 */
    private static void refillHoles(Minecraft mc) {
        long best1 = 0L;
        long best2 = 0L;
        long d1 = Long.MAX_VALUE;
        long d2 = Long.MAX_VALUE;
        boolean has1 = false;
        boolean has2 = false;
        for (var e : TILES.entrySet()) {
            if (e.getValue().missingCols() <= 0) {
                continue;
            }
            long k = e.getKey();
            int tx = (int) (k >> 32);
            int tz = (int) (long) k;
            long dx = tx - centerTX;
            long dz = tz - centerTZ;
            long d = dx * dx + dz * dz;
            if (d < d1) {
                d2 = d1;
                best2 = best1;
                has2 = has1;
                d1 = d;
                best1 = k;
                has1 = true;
            } else if (d < d2) {
                d2 = d;
                best2 = k;
                has2 = true;
            }
        }
        if (has1) {
            rebuildTile(mc, (int) (best1 >> 32), (int) (long) best1);
        }
        if (has2) {
            rebuildTile(mc, (int) (best2 >> 32), (int) (long) best2);
        }
    }

    /** 近层覆盖的最外圈（格）= T2 内边界：世界对齐后从 768 起跳（Boundary 的边界 0）。 */
    static int l3EdgeBlocks() {
        return Boundary.EDGE_L2_T2;
    }

    /**
     * 这块矩形是否整块落在"内层"负责的范围内 —— 内层在画，本层就不该建/该让位。
     * 32 格 tile：交给原版（vanillaCovers）；更大 tile：用与内层共享的 Boundary 世界对齐方形。
     */
    static boolean fullyInsideViewCircle(Minecraft mc, int wx, int wz, int tileSize) {
        if (mc.player == null) {
            return false;
        }
        if (tileSize <= TILE_SIZE) {
            return vanillaCovers(mc, Math.floorDiv(wx, TILE_SIZE), Math.floorDiv(wz, TILE_SIZE));
        }
        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        int k = Boundary.innerIndex(tileSize);
        return Boundary.insideSquare(wx, wz, tileSize, k, px, pz);
    }

    /** L2 自己的圆形外边界（半径 768 格）：历史结论——方形判定会画出"方框套方框"的层状观感。 */
    static boolean insideL2(int tx, int tz, int px, int pz) {
        long dx = (long) tx * TILE_SIZE + TILE_SIZE / 2 - px;
        long dz = (long) tz * TILE_SIZE + TILE_SIZE / 2 - pz;
        return dx * dx + dz * dz <= 768L * 768L;
    }

    /** M2：每帧只补 2 个 tile / 12ms，离开范围的 tile 立刻释放；移动时不再一次性重建 49 个。 */
    private static void ensureOrder() {
        if (orderRadius == radius) {
            return;
        }
        // 圈数必须盖住边界 0 对齐后的最远一圈：|x − px| ≤ 768 + (quantum−1)
        int maxOff = (Boundary.EDGE_L2_T2 + Boundary.quantum(0)) / TILE_SIZE;
        java.util.List<int[]> pts = new java.util.ArrayList<>();
        for (int dz = -maxOff; dz <= maxOff; dz++) {
            for (int dx = -maxOff; dx <= maxOff; dx++) {
                pts.add(new int[]{dx, dz, dx * dx + dz * dz});
            }
        }
        pts.sort(java.util.Comparator.comparingInt(p -> p[2]));
        int[] arr = new int[pts.size() * 2];
        for (int i = 0; i < pts.size(); i++) {
            arr[i * 2] = pts.get(i)[0];
            arr[i * 2 + 1] = pts.get(i)[1];
        }
        ORDER = arr;
        orderRadius = radius;
    }

    private static void ensureTiles(Minecraft mc) {
        long deadline = System.currentTimeMillis() + BUILD_BUDGET_MS;
        int pxi = Mth.floor(mc.player.getX());
        int pzi = Mth.floor(mc.player.getZ());
        long now = System.currentTimeMillis();
        // 便宜预筛：离玩家比 rd*16 + 一格还远的 tile 不可能被原版覆盖，就不用去查 8 个区块
        int rdBlocks = mc.options.renderDistance().get() * 16 + TILE_SIZE;
        TILES.entrySet().removeIf(e -> {
            long k = e.getKey();
            int tx = (int) (k >> 32);
            int tz = (int) (long) k;
            int x0 = tx * TILE_SIZE;
            int z0 = tz * TILE_SIZE;
            int wxm = x0 + TILE_SIZE / 2;
            int wzm = z0 + TILE_SIZE / 2;
            // 外边界：与 T2 内边界是同一条世界对齐的线（Boundary 0）→ 玩家移动时两层一起跳，
            // 不会再出现"L3 边界扫过 T2 起点"的随动三角缝
            boolean inBound = insideL2(tx, tz, pxi, pzi);
            int cheb = Math.max(Math.abs(wxm - pxi), Math.abs(wzm - pzi));
            boolean vanilla = cheb <= rdBlocks && vanillaCovers(mc, tx, tz);
            if (inBound && !vanilla) {
                // 本层负责：保留（顺带刷新"被看见"时间）
                SEEN.put(k, now);
                EXPIRE.remove(k);
                return false;
            }
            // 真删的唯一条件：超出 1024 区块（16384 格）且 60s 没被看见
            if (cheb > 1024 * 16) {
                Long seen = SEEN.get(k);
                if (seen != null && now - seen > 60_000L) {
                    releaseTile(k, e.getValue());
                    return true;
                }
                // 还没满 60s：留着，但**不刷新** SEEN（否则永远删不掉）
                return false;
            }
            // 其余情况必须先确认替代层已覆盖：原版真画了这块，或 T2 的 128 tile 已经盖住它
            if (!vanilla && !FarTiers.coversRect(0, x0, z0, TILE_SIZE)) {
                // 替代层还没铺好：留着继续画（比留一条天空缝好），1024 区块内算"被看见"
                SEEN.put(k, now);
                return false;
            }
            releaseTile(k, e.getValue());
            return true;
        });
        int built = 0;
        int attempts = 0;
        ensureOrder();
        for (int oi = 0; oi < ORDER.length && built < BUILD_BUDGET_TILES && attempts < MAX_BUILD_ATTEMPTS; oi += 2) {
            int tx = centerTX + ORDER[oi];
            int tz = centerTZ + ORDER[oi + 1];
            int x0 = tx * TILE_SIZE;
            int z0 = tz * TILE_SIZE;
            // 同一套 Boundary：只铺 world max ≤ b 的 tile（T2 从这条线开始铺，严丝合缝）
            if (!insideL2(tx, tz, pxi, pzi)) {
                continue;
            }
            // 内边界：原版真的画了这块才让位（空壳区块不算）
            if (vanillaCovers(mc, tx, tz)) {
                continue;
            }
            long key = key(tx, tz);
            if (TILES.containsKey(key)) {
                continue;
            }
            Long until = FAILED.get(key);
            if (until != null && now < until) {
                continue;
            }
            if (attempts > 0 && System.currentTimeMillis() > deadline) {
                return;
            }
            attempts++;
            TileMesh result = build(mc, tx, tz);
            if (result == null) {
                FAILED.put(key, now + 500L);
                continue;
            }
            FAILED.remove(key);
            TILES.put(key, result);
            builtCols += result.loadedCols();
            SEEN.put(key, now);
            built++;
        }
    }

    /** 释放一块 tile 的 VBO（唯一出口：保证 builtCols / SEEN / EXPIRE / FAILED 同步）。 */
    private static void releaseTile(long k, TileMesh tile) {
        builtCols -= tile.loadedCols();
        tile.vb().close();
        SEEN.remove(k);
        EXPIRE.remove(k);
        FAILED.remove(k);
    }

    private static void rebuildTile(Minecraft mc, int tx, int tz) {
        long k = key(tx, tz);
        TileMesh result = build(mc, tx, tz);
        if (result == null) {
            return;
        }
        TileMesh old = TILES.get(k);
        if (old != null) {
            builtCols -= old.loadedCols();
            old.vb().close();
        }
        TILES.put(k, result);
        builtCols += result.loadedCols();
        LOG.info("[LodView] rebuilt tile ({},{})", tx, tz);
    }

    /** 每列一个平顶面 + 朝下的邻居侧壁；高度/颜色全部取自真实世界。 */
    private static final java.util.Set<Long> DUMPED = java.util.concurrent.ConcurrentHashMap.newKeySet();

    private static TileMesh build(Minecraft mc, int tileX, int tileZ) {
        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        // 边界守卫：ORDER / 重建请求可能已经过期（玩家动过），这块不再归本层就不建
        if (!insideL2(tileX, tileZ, px, pz) || vanillaCovers(mc, tileX, tileZ)) {
            return null;
        }
        Level level = mc.level;
        int width = TILE_SIZE + 2;
        int[] heights = new int[width * width];
        int[] colors = new int[width * width];
        boolean anyLoaded = false;
        int loadedCenterCols = 0;
        int regionCols = 0;
        int pendingCols = 0;
        int missingCols = 0;
        int blockHash = 1;
        int[] emis = new int[TILE_SIZE * TILE_SIZE];
        boolean[] regionCol = new boolean[TILE_SIZE * TILE_SIZE];
        boolean anyEmis = false;

        for (int gz = 0; gz < width; gz++) {
            for (int gx = 0; gx < width; gx++) {
                int wx = tileX * TILE_SIZE + gx - 1;
                int wz = tileZ * TILE_SIZE + gz - 1;
                int idx = gz * width + gx;
                int cx = wx >> 4;
                int cz = wz >> 4;
                // hasChunk 对客户端占位空壳（EmptyLevelChunk）也返回 true，但它的高度是 minY、
                // 方块是空气；按"已加载"去读会建出一圈画在世界底部的 tile（视觉上就是永远缺一层）。
                // 只认真实区块，空壳交给 region 采样兜底。
                boolean loaded = realChunk(level.getChunkSource(), cx, cz);
                long region = loaded ? -1L : RegionSampler.sample(mc, wx, wz);
                if (!loaded && region < 0L) {
                    // 兜底 1：服务端生成队列里已经有这列（还没落盘）→ 直接用，不用等 region 写盘
                    long gen = LodGenQueue.dataAt(wx, wz);
                    int genH = gen >= 0L ? (int) (gen >>> 32) : Integer.MIN_VALUE;
                    if (genH > level.getMinBuildHeight() + 1) {
                        heights[idx] = genH;
                        colors[idx] = ((int) gen & 0x00FFFFFF) | (0x0F << 24);
                        anyLoaded = true;
                        if (gx >= 1 && gx <= TILE_SIZE && gz >= 1 && gz <= TILE_SIZE) {
                            loadedCenterCols++;
                            regionCols++;
                            regionCol[(gz - 1) * TILE_SIZE + (gx - 1)] = true;
                        }
                        continue;
                    }
                    // 兜底 2：留洞继续建（不再整块丢弃），等 region 写盘后由 refillHoles 补
                    if (RegionSampler.isAvailable(mc) && !RegionSampler.isMissing(mc, wx, wz)) {
                        pendingCols++;
                    } else if (RegionSampler.isAvailable(mc)) {
                        // 确认 region 里没有：先留洞，等文件之后写盘再由 refillHoles 补
                        missingCols++;
                    }
                    heights[idx] = Integer.MIN_VALUE;
                    continue;
                }
                anyLoaded = true;
                if (gx >= 1 && gx <= TILE_SIZE && gz >= 1 && gz <= TILE_SIZE) {
                    loadedCenterCols++;
                }
                if (loaded) {
                    int h = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                    // 兜底：高度图还没初始化的列会返回 minY，这种面画出来是世界底部的平板，直接跳过
                    if (h <= level.getMinBuildHeight() + 1) {
                        heights[idx] = Integer.MIN_VALUE;
                        continue;
                    }
                    heights[idx] = h;
                    {
                        BlockPos pos = new BlockPos(wx, h - 1, wz);
                        BlockState state = level.getBlockState(pos);
                        // alpha 打包光照：高 4 位 block light，低 4 位 sky light；
                        // 亮度由 lod_terrain shader 每帧按当前 SkyDarken 实时计算（昼夜自动变，火把靠 block light）
                        BlockPos lightPos = pos.above();
                        int block = level.getBrightness(LightLayer.BLOCK, lightPos);
                        int sky = level.getBrightness(LightLayer.SKY, lightPos);
                        if (gx >= 1 && gx <= TILE_SIZE && gz >= 1 && gz <= TILE_SIZE) {
                            blockHash = blockHash * 31 + block;
                        }
                        int packed = (block << 4) | sky;
                        colors[idx] = (colorFor(level, pos, state) & 0x00FFFFFF) | (packed << 24);
                    }
                } else {
                    // region 文件里没有光照数据：按 sky=15、block=0 处理（夜里同样会变暗）
                    heights[idx] = (int) (region >>> 32);
                    colors[idx] = ((int) region & 0x00FFFFFF) | (0x0F << 24);
                    if (gx >= 1 && gx <= TILE_SIZE && gz >= 1 && gz <= TILE_SIZE) {
                        regionCols++;
                        int cc = (gz - 1) * TILE_SIZE + (gx - 1);
                        regionCol[cc] = true;
                        if ((region & (1L << 24)) != 0L) {
                            emis[cc] = 15;
                            anyEmis = true;
                        }
                    }
                }
            }
        }
        // 缺列不再整块丢弃（那样会整块消失、而且之后没人补）：只要中心列有 ≥60% 有数据就建，
        // 剩下的洞交给 refillHoles（20s 一轮）在数据晚到后补上。
        if (!anyLoaded || loadedCenterCols * 10 < TILE_SIZE * TILE_SIZE * 2) {
            return null;
        }
        // 诊断：把玩家附近带缺列的 tile 的 32×32 覆盖图打成文本，判断洞是"缺数据"还是"被剔除"
        if (missingCols > 0 && DUMPED.size() < 4 && DUMPED.add(key(tileX, tileZ))) {
            int mx = (tileX << 5) + 16;
            int mz = (tileZ << 5) + 16;
            if (Math.abs(mx - px) < 128 && Math.abs(mz - pz) < 128) {
                LOG.info("[LodView] cover tile ({},{}) missing={} pending={}", tileX, tileZ, missingCols, pendingCols);
                for (int gz = 1; gz <= TILE_SIZE; gz++) {
                    StringBuilder sb = new StringBuilder(TILE_SIZE);
                    for (int gx = 1; gx <= TILE_SIZE; gx++) {
                        sb.append(heights[gz * width + gx] == Integer.MIN_VALUE ? '.' : '#');
                    }
                    LOG.info("[LodView] cov|{}", sb);
                }
            }
        }
        // region 没有光照数据，但光源方块（火把/灯笼）的位置要变成夜景里的光点：
        // 在 32×32 网格上做一次 2D 光扩散（每格 −1，最大 15），只影响 region 列
        if (anyEmis) {
            int[] lit = emis.clone();
            for (int it = 0; it < 15; it++) {
                for (int z = 0; z < TILE_SIZE; z++) {
                    for (int x = 0; x < TILE_SIZE; x++) {
                        int c = z * TILE_SIZE + x;
                        int v = lit[c];
                        if (x > 0) v = Math.max(v, lit[c - 1] - 1);
                        if (x < TILE_SIZE - 1) v = Math.max(v, lit[c + 1] - 1);
                        if (z > 0) v = Math.max(v, lit[c - TILE_SIZE] - 1);
                        if (z < TILE_SIZE - 1) v = Math.max(v, lit[c + TILE_SIZE] - 1);
                        lit[c] = v;
                    }
                }
            }
            for (int z = 0; z < TILE_SIZE; z++) {
                for (int x = 0; x < TILE_SIZE; x++) {
                    int c = z * TILE_SIZE + x;
                    if (!regionCol[c] || lit[c] <= 0) {
                        continue;
                    }
                    int idx = (z + 1) * (TILE_SIZE + 2) + (x + 1);
                    colors[idx] = (colors[idx] & 0x00FFFFFF) | ((lit[c] << 4 | 15) << 24);
                }
            }
        }

        ByteBufferBuilder byteBuffer = new ByteBufferBuilder(262144);
        try {
            BufferBuilder buffer = new BufferBuilder(byteBuffer, VertexFormat.Mode.QUADS,
                    DefaultVertexFormat.POSITION_COLOR);

            for (int z = 0; z < TILE_SIZE; z++) {
                for (int x = 0; x < TILE_SIZE; x++) {
                    int center = (z + 1) * width + (x + 1);
                    int h = heights[center];
                    if (h == Integer.MIN_VALUE) {
                        continue;
                    }
                    int wx = tileX * TILE_SIZE + x;
                    int wz = tileZ * TILE_SIZE + z;
                    float y = h + Y_OFFSET;
                    int color = colors[center];

                    // 平顶
                    buffer.addVertex(wx, y, wz).setColor(color);
                    buffer.addVertex(wx, y, wz + 1).setColor(color);
                    buffer.addVertex(wx + 1, y, wz + 1).setColor(color);
                    buffer.addVertex(wx + 1, y, wz).setColor(color);

                    // 四个方向：邻居更低时补一堵墙；明暗用原版的按面常数（南北 0.8、东西 0.6）
                    addWall(buffer, heights[center - width], wx, wz, wx + 1, wz, y, color, 0.8f);        // -Z
                    addWall(buffer, heights[center + width], wx + 1, wz + 1, wx, wz + 1, y, color, 0.8f); // +Z
                    addWall(buffer, heights[center - 1], wx, wz + 1, wx, wz, y, color, 0.6f);            // -X
                    addWall(buffer, heights[center + 1], wx + 1, wz, wx + 1, wz + 1, y, color, 0.6f);     // +X
                }
            }

            MeshData mesh = buffer.build();
            if (mesh == null) {
                return null;
            }
            VertexBuffer vb = new VertexBuffer(VertexBuffer.Usage.STATIC);
            vb.bind();
            try {
                vb.upload(mesh);
            } finally {
                mesh.close();
            }
            VertexBuffer.unbind();
            return new TileMesh(vb, loadedCenterCols, blockHash, regionCols, missingCols + pendingCols);
        } finally {
            byteBuffer.close();
        }
    }

    /** 与近处方块一致的颜色：顶面贴图平均色 × 群系 tint（草/树叶/水），不是 map color。 */
    private static int colorFor(Level level, BlockPos pos, BlockState state) {
        if (state.getBlock() == Blocks.WATER || state.getFluidState().is(net.minecraft.world.level.material.Fluids.WATER)) {
            return baselineColor(waterColor(level, pos));
        }
        BlockState top = state;
        BlockPos topPos = pos;
        // 花草这类没有顶面模型的方块：往下找第一个有顶面的方块取色。
        // 雪层有自己的顶面（白的），不能跟着往下走，否则雪原会变绿。
        if (!hasUpQuads(state) && pos.getY() > level.getMinBuildHeight()) {
            for (int k = 1; k <= 3; k++) {
                BlockPos below = pos.below(k);
                if (below.getY() < level.getMinBuildHeight()) {
                    break;
                }
                BlockState bs = level.getBlockState(below);
                if (hasUpQuads(bs)) {
                    top = bs;
                    topPos = below;
                    break;
                }
            }
        }
        return baselineColor(textureColor(level, topPos, top));
    }

    /** 方块模型有没有顶面（决定能不能直接取顶面贴图；花草/火把等没有）。 */
    private static boolean hasUpQuads(BlockState state) {
        Minecraft mc = Minecraft.getInstance();
        try {
            return !mc.getBlockRenderer().getBlockModel(state)
                    .getQuads(state, Direction.UP, RandomSource.create(42)).isEmpty();
        } catch (Throwable t) {
            return true;
        }
    }

    /** region 文件路径用：不知道群系，用原版默认 tint（草/树叶/水），颜色仍取贴图平均。 */
    static int colorForRegion(BlockState state) {
        // region 数据里没有群系：水体直接给原版默认水色，否则会走贴图平均（偏灰）
        if (state.getFluidState().is(net.minecraft.world.level.material.Fluids.WATER)) {
            return baselineColor(0x3F76E4);
        }
        Minecraft mc = Minecraft.getInstance();
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        List<BakedQuad> quads = model.getQuads(state, Direction.UP, RandomSource.create(42));
        if (quads.isEmpty()) {
            // 没有顶面（花草/火把等）：用方块地图色兜底，至少是绿的，不是石头灰
            int map = state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                    net.minecraft.core.BlockPos.ZERO).col;
            return baselineColor(map == 0 ? 0x808080 : map);
        }
        BakedQuad quad = quads.get(0);
        int rgb = averageSprite(quad.getSprite());
        int tintIndex = quad.getTintIndex();
        if (tintIndex >= 0) {
            try {
                int tint = mc.getBlockColors().getColor(state, null, null, tintIndex);
                if (tint != -1) {
                    rgb = multiply(rgb, tint);
                }
            } catch (Throwable ignored) {
                // 取不到默认 tint 就用贴图原色
            }
        }
        return baselineColor(rgb);
    }

    /** 水体：只按水深压暗（浅=亮、深=暗），不做水底透色——用户认可这个观感，越简单越稳。 */
    private static int waterColor(Level level, BlockPos pos) {
        int water = BiomeColors.getAverageWaterColor(level, pos);
        int floorY = level.getHeight(Heightmap.Types.OCEAN_FLOOR, pos.getX(), pos.getZ());
        int depth = Math.max(1, pos.getY() - (floorY - 1));
        return waterColorForDepth(water, depth);
    }

    static int waterColorForDepth(int base, int depth) {
        float factor = 0.45f + 0.15f * (float) Math.exp(-Math.max(1, depth) / 10.0);
        return shade(base, factor);
    }

    /** region 水体：没有群系，用默认水色 + 同样的深度公式，避免和近处水面出现深浅网格。 */
    static int regionWaterColor(int depth) {
        return baselineColor(waterColorForDepth(0x3F76E4, depth));
    }

    /** 供生成队列使用：与 L2 相同的贴图平均色×tint；失败回退地图色。 */
    static int extractColor(Level level, BlockPos pos, BlockState state) {
        try {
            int rgb = textureColor(level, pos, state) & 0x00FFFFFF;
            if (rgb != 0) {
                return rgb;
            }
        } catch (Throwable ignored) {
        }
        return state.getMapColor(level, pos).col & 0x00FFFFFF;
    }

    /** 顶面贴图平均色（只统计不透明像素，跳过树叶镂空），再乘上方块的 tint。 */
    private static int textureColor(Level level, BlockPos pos, BlockState state) {        Minecraft mc = Minecraft.getInstance();
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        List<BakedQuad> quads = model.getQuads(state, Direction.UP, RandomSource.create(42));
        if (quads.isEmpty()) {
            return state.getMapColor(level, pos).col;
        }
        BakedQuad quad = quads.get(0);
        int rgb = averageSprite(quad.getSprite());
        int tintIndex = quad.getTintIndex();
        if (tintIndex >= 0) {
            int tint = mc.getBlockColors().getColor(state, level, pos, tintIndex);
            if (tint != -1) {
                rgb = multiply(rgb, tint);
            }
        }
        return rgb;
    }

    private static final Map<TextureAtlasSprite, Integer> SPRITE_AVG = new ConcurrentHashMap<>();

    private static int averageSprite(TextureAtlasSprite sprite) {
        return SPRITE_AVG.computeIfAbsent(sprite, s -> {
            NativeImage img = s.contents().getOriginalImage();
            int w = img.getWidth();
            int h = img.getHeight();
            long r = 0;
            long g = 0;
            long b = 0;
            int n = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int px = img.getPixelRGBA(x, y);
                    if (((px >>> 24) & 0xFF) < 32) {
                        continue;
                    }
                    r += px & 0xFF;
                    g += (px >>> 8) & 0xFF;
                    b += (px >>> 16) & 0xFF;
                    n++;
                }
            }
            if (n == 0) {
                return 0xFFFFFF;
            }
            return (((int) (r / n)) << 16) | (((int) (g / n)) << 8) | (int) (b / n);
        });
    }

    private static int multiply(int a, int t) {
        int r = ((a >> 16) & 0xFF) * ((t >> 16) & 0xFF) / 255;
        int g = ((a >> 8) & 0xFF) * ((t >> 8) & 0xFF) / 255;
        int b = (a & 0xFF) * (t & 0xFF) / 255;
        return (r << 16) | (g << 8) | b;
    }

    /** 和 build() 完全同序地扫单个 tile 的 block light 哈希，用于检测火把/熔岩变化。 */
    private static int scanTileHash(Minecraft mc, int tileX, int tileZ) {
        Level level = mc.level;
        int hash = 1;
        for (int z = 0; z < TILE_SIZE; z++) {
            for (int x = 0; x < TILE_SIZE; x++) {
                int wx = tileX * TILE_SIZE + x;
                int wz = tileZ * TILE_SIZE + z;
                if (!level.getChunkSource().hasChunk(wx >> 4, wz >> 4)) {
                    continue;
                }
                int h = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                int block = level.getBrightness(LightLayer.BLOCK, new BlockPos(wx, h, wz));
                hash = hash * 31 + block;
            }
        }
        return hash;
    }

    private static void addWall(BufferBuilder buffer, int neighborHeight,
            float x1, float z1, float x2, float z2, float topY, int color, float faceShade) {
        if (neighborHeight == Integer.MIN_VALUE) {
            // 邻居没有数据（L3 内圈的接缝/外圈边缘）：画一段裙边封住侧面，
            // 否则从内侧看会直接看到天空（用户说的"L3 丢了一个侧面、白白一块"）
            neighborHeight = (int) (topY - Y_OFFSET) - 24;
        }
        float bottom = neighborHeight + Y_OFFSET;
        if (bottom >= topY) {
            return;
        }
        int shaded = shade(color, faceShade);
        buffer.addVertex(x1, bottom, z1).setColor(shaded);
        buffer.addVertex(x1, topY, z1).setColor(shaded);
        buffer.addVertex(x2, topY, z2).setColor(shaded);
        buffer.addVertex(x2, bottom, z2).setColor(shaded);
    }

    /** 颜色基线：贴图平均色已经是 vanilla 的染色底，先不再做全局降饱和/压暗（有需要再调这两个常量）。 */
    private static final float SATURATION = 1.0f;
    private static final float BRIGHTNESS = 1.0f;

    private static int baselineColor(int rgb) {
        int r = (rgb >> 16) & 0xFF;
        int g = (rgb >> 8) & 0xFF;
        int b = rgb & 0xFF;
        float luma = 0.299f * r + 0.587f * g + 0.114f * b;
        int nr = clamp((int) ((luma + (r - luma) * SATURATION) * BRIGHTNESS));
        int ng = clamp((int) ((luma + (g - luma) * SATURATION) * BRIGHTNESS));
        int nb = clamp((int) ((luma + (b - luma) * SATURATION) * BRIGHTNESS));
        return 0xFF000000 | (nr << 16) | (ng << 8) | nb;
    }

    private static int clamp(int v) {
        return v < 0 ? 0 : (v > 255 ? 255 : v);
    }

    private static int shade(int argb, float factor) {
        int a = (argb >>> 24) & 0xFF;
        int r = (int) (((argb >> 16) & 0xFF) * factor);
        int g = (int) (((argb >> 8) & 0xFF) * factor);
        int b = (int) ((argb & 0xFF) * factor);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }

    private static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }

    /**
     * 内边界判据（唯一）：原版是否**真的**画了这块 32 格 tile。
     *
     * 旧判据用 hasChunk（空壳区块也算）并把 tile 外扩 32 格，内边界因此随玩家 mod 32 摆动；
     * 现在只看两件事：
     * ① 4 角 + 4 边中点所在区块都是真实 LevelChunk（EmptyLevelChunk 不算）；
     * ② 整块 tile 的 world max 落在玩家 rd*16 之内（超出渲染距离的缓存区块原版不会画）。
     * 两条都满足，才允许把这块让给原版（不建 / 释放）。
     */
    static boolean vanillaCovers(Minecraft mc, int tx, int tz) {
        if (mc.level == null || mc.player == null) {
            return false;
        }
        int x0 = tx * TILE_SIZE;
        int z0 = tz * TILE_SIZE;
        int x1 = x0 + TILE_SIZE - 1;
        int z1 = z0 + TILE_SIZE - 1;
        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        int rd = mc.options.renderDistance().get() * 16;
        // ② 整块都在 rd*16 之内（按 world max 到玩家的距离算）
        if (Math.max(Math.abs(x0 - px), Math.abs(x1 - px)) > rd
                || Math.max(Math.abs(z0 - pz), Math.abs(z1 - pz)) > rd) {
            return false;
        }
        var source = mc.level.getChunkSource();
        int mx = x0 + TILE_SIZE / 2;
        int mz = z0 + TILE_SIZE / 2;
        // ① 4 角 + 4 边中点：任一处只是空壳区块，原版就是空洞，不能让位
        return realChunk(source, x0 >> 4, z0 >> 4)
                && realChunk(source, x1 >> 4, z0 >> 4)
                && realChunk(source, x0 >> 4, z1 >> 4)
                && realChunk(source, x1 >> 4, z1 >> 4)
                && realChunk(source, mx >> 4, z0 >> 4)
                && realChunk(source, mx >> 4, z1 >> 4)
                && realChunk(source, x0 >> 4, mz >> 4)
                && realChunk(source, x1 >> 4, mz >> 4);
    }

    /**
     * 这块矩形（边长 size，格）是否已经被本层的 32 格 tile 完全覆盖。
     * 用来给 T2 的"让位"做替代层确认：128 tile → 查 4×4 个 tile 都在 TILES 里。
     */
    static boolean coversRect(int wx, int wz, int size) {
        int tx0 = Math.floorDiv(wx, TILE_SIZE);
        int tx1 = Math.floorDiv(wx + size - 1, TILE_SIZE);
        int tz0 = Math.floorDiv(wz, TILE_SIZE);
        int tz1 = Math.floorDiv(wz + size - 1, TILE_SIZE);
        for (int tx = tx0; tx <= tx1; tx++) {
            for (int tz = tz0; tz <= tz1; tz++) {
                if (!TILES.containsKey(key(tx, tz))) {
                    return false;
                }
            }
        }
        return true;
    }

    static boolean realChunk(net.minecraft.world.level.chunk.ChunkSource source, int cx, int cz) {
        LevelChunk chunk = source.getChunkNow(cx, cz);
        return chunk != null && !(chunk instanceof EmptyLevelChunk);
    }
}

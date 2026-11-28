package com.lodview.client;

import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import org.joml.Matrix4f;

import com.lodview.LodView;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.GameRenderer;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.util.Mth;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

/**
 * 远档（T2/T3/L4）：比 L3 更粗的平面色块，只负责"轮廓 + 颜色"，不再 1 格/列。
 *
 * 档位按区块算（1 区块 = 16 格）：
 *  - T2：cell=4 格，tile=128 格，从 L3 结束处 → 64 区块（1024 格）
 *  - T3：cell=8 格，tile=256 格，64 → 128 区块（2048 格）
 *  - L4：cell=128 格（8 区块/格），tile=1024 格，128 → 512 区块（8192 格）
 *
 * 数据全部来自 RegionSampler（region 存档）；没有数据就不画，不做"凭空生成"。
 */
public final class FarTiers {

    private static final float Y_OFFSET = -0.05f;

    private record Tier(int cell, int tile, int startBlocks, int endBlocks, String name) {}

    private static final Tier[] TIERS = new Tier[3];
    private static final Map<Long, TileMesh>[] MAPS = new Map[3];
    private static final Map<Long, Long>[] FAILED = new Map[3];
    private static final Map<Long, Long>[] LASTBUILD = new Map[3];
    private static final Map<Long, Long>[] LASTSEEN = new Map[3];
    private static int[] CENTER = new int[6];
    private static boolean inited;

    private record TileMesh(VertexBuffer vb, int quads) {}

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("LodView");
    private static long lastLog;
    private static long lastFarBuild;
    /** 生成线程写、渲染线程读：数据更新过的 tile，下次 ensure 时重建。 */
    @SuppressWarnings("unchecked")
    private static final java.util.Set<Long>[] DIRTY = (java.util.Set<Long>[]) new java.util.Set[]{
            java.util.concurrent.ConcurrentHashMap.newKeySet(),
            java.util.concurrent.ConcurrentHashMap.newKeySet(),
            java.util.concurrent.ConcurrentHashMap.newKeySet()
    };

    @SuppressWarnings("unchecked")
    private static void init() {
        if (inited) {
            return;
        }
        inited = true;
        for (int i = 0; i < 3; i++) {
            MAPS[i] = new HashMap<>();
            FAILED[i] = new HashMap<>();
            LASTBUILD[i] = new HashMap<>();
            LASTSEEN[i] = new HashMap<>();
        }
    }

    /** L3 结束时调用一次，把 T2 起点接上（L3 终点 = Boundary 的边界 0 = 768 格，世界对齐）。 */
    static void configure(int l3EndBlocks) {
        init();
        TIERS[0] = new Tier(4, 128, l3EndBlocks, Boundary.EDGE_T2_T3, "T2");
        TIERS[1] = new Tier(8, 256, Boundary.EDGE_T2_T3, Boundary.EDGE_T3_L4, "T3");
        TIERS[2] = new Tier(128, 1024, Boundary.EDGE_T3_L4, 8192, "L4");
    }

    /**
     * 某一档是否已经完整覆盖这块矩形（边长 size，格）。
     * 只用于「让位前的替代层确认」：没覆盖住就绝不 close，宁可多画一层。
     */
    static boolean coversRect(int tier, int wx, int wz, int size) {
        if (!inited || tier < 0 || tier >= TIERS.length || TIERS[tier] == null) {
            return false;
        }
        int tile = TIERS[tier].tile();
        int tx0 = Math.floorDiv(wx, tile);
        int tx1 = Math.floorDiv(wx + size - 1, tile);
        int tz0 = Math.floorDiv(wz, tile);
        int tz1 = Math.floorDiv(wz + size - 1, tile);
        for (int tx = tx0; tx <= tx1; tx++) {
            for (int tz = tz0; tz <= tz1; tz++) {
                if (!MAPS[tier].containsKey(((long) tx << 32) ^ (tz & 0xFFFFFFFFL))) {
                    return false;
                }
            }
        }
        return true;
    }

    /** 由服务端生成队列调用：这一格的数据变了，把覆盖它的各档 tile 标脏。 */
    static void markDirty(int wx, int wz) {
        for (int i = 0; i < 3; i++) {
            Tier t = TIERS[i];
            if (t == null) {
                continue;
            }
            int tx = Math.floorDiv(wx, t.tile());
            int tz = Math.floorDiv(wz, t.tile());
            DIRTY[i].add(((long) tx << 32) ^ (tz & 0xFFFFFFFFL));
        }
    }

    static void clear() {
        if (!inited) {
            return;
        }
        for (int i = 0; i < 3; i++) {
            releaseTier(i);
        }
    }

    private static void releaseTier(int i) {
        for (TileMesh t : MAPS[i].values()) {
            t.vb().close();
        }
        MAPS[i].clear();
        FAILED[i].clear();
        LASTBUILD[i].clear();
        LASTSEEN[i].clear();
        DIRTY[i].clear();
    }

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (!LodRenderer.enabled || LodView.mode == 2 || LodView.mode == 3) {
            return;
        }
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (mc.player == null || mc.level == null) {
            return;
        }
        init();
        int startBlocks = LodRenderer.l3EdgeBlocks();
        if (TIERS[0] == null || TIERS[0].startBlocks() != startBlocks) {
            configure(startBlocks);
            // 视距变了：旧 T2 tile 是按旧起点挑的，会压进 L3 范围，直接清掉重铺
            releaseTier(0);
        }
        if (mc.level != LodRenderer.worldRef()) {
            clear();
            LodRenderer.setWorldRef(mc.level);
        }

        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        for (int i = 0; i < 3; i++) {
            ensure(mc, i, px, pz);
        }

        boolean any = false;
        for (int i = 0; i < 3 && !any; i++) {
            any = !MAPS[i].isEmpty();
        }
        if (!any) {
            return;
        }

        boolean composited = LodCompositor.beginIfNeeded(mc);
        Vec3 cam = event.getCamera().getPosition();
        Matrix4f mv = new Matrix4f(event.getModelViewMatrix());
        mv.translate((float) -cam.x, (float) -cam.y, (float) -cam.z);
        LodRenderer.applyViewBobbing(mv, event);
        Matrix4f proj = LodRenderer.wideProjection(LodRenderer.unbobbedProjection(event));

        ShaderInstance shader = LodView.getTerrainShader();
        boolean custom = shader != null;
        if (!custom) {
            shader = GameRenderer.getPositionColorShader();
        }
        mc.gameRenderer.lightTexture().turnOnLightLayer();
        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        org.joml.Vector3f look = event.getCamera().getLookVector();
        int drawn = 0;
        long t0 = System.nanoTime();
        if (custom) {
            shader.safeGetUniform("ModelViewMat").set(mv);
            shader.safeGetUniform("ProjMat").set(proj);
            shader.safeGetUniform("ColorModulator").set(1.0f, 1.0f, 1.0f, 1.0f);
            shader.apply();
        }
        try {
            for (int i = 0; i < 3; i++) {
                for (var e : MAPS[i].entrySet()) {
                    long k = e.getKey();
                    int tx = (int) (k >> 32);
                    int tz = (int) k;
                    int half = TIERS[i].tile() / 2;
                    double dx = tx * TIERS[i].tile() + half - cam.x;
                    double dy = 80.0 - cam.y;
                    double dz = tz * TIERS[i].tile() + half - cam.z;
                    if (dx * look.x + dy * look.y + dz * look.z < -TIERS[i].tile()) {
                        continue;
                    }
                    VertexBuffer vb = e.getValue().vb();
                    vb.bind();
                    if (custom) {
                        vb.draw();
                    } else {
                        vb.drawWithShader(mv, proj, shader);
                    }
                    drawn++;
                }
            }
        } finally {
            if (custom) {
                shader.clear();
            }
            RenderSystem.depthMask(true);
            RenderSystem.enableCull(); // 必须恢复：否则原版花草薄片会因双面渲染而闪烁
            VertexBuffer.unbind();
            mc.gameRenderer.lightTexture().turnOffLightLayer();
        }
        long drawMs = (System.nanoTime() - t0) / 1_000_000L;
        if (composited && drawn > 0 && LodCompositor.isPassOpen()) {
            LodCompositor.markDrew();
        }
        long now = System.currentTimeMillis();
        if (now - lastLog > 5000L) {
            lastLog = now;
            int n0 = MAPS[0].size();
            int n1 = MAPS[1].size();
            int n2 = MAPS[2].size();
            LOG.info("[LodView] far tiles T2={} T3={} L4={} drawn={} drawMs={}", n0, n1, n2, drawn, drawMs);
        }
    }

    private static void ensure(Minecraft mc, int tier, int px, int pz) {
        Tier t = TIERS[tier];
        int tile = t.tile();
        int cx = Math.floorDiv(px, tile);
        int cz = Math.floorDiv(pz, tile);
        CENTER[tier * 2] = cx;
        CENTER[tier * 2 + 1] = cz;
        // 本层负责的方形环 = 外边界方形内、内边界方形外。两层共用同一条世界对齐的线，
        // 玩家移动时整条边界一起跳 128/256/1024 格，相邻两层的交线永远重合。
        int ix0;
        int ix1;
        int iz0;
        int iz1;
        if (tier + 1 < TIERS.length) {
            ix0 = Math.floorDiv(Boundary.lo(tier + 1, px), tile) - cx;
            ix1 = Math.floorDiv(Boundary.hi(tier + 1, px) - 1, tile) - cx;
            iz0 = Math.floorDiv(Boundary.lo(tier + 1, pz), tile) - cz;
            iz1 = Math.floorDiv(Boundary.hi(tier + 1, pz) - 1, tile) - cz;
        } else {
            // 最外档没有更外一层：以 endBlocks 为最外圈
            int r = Math.max(1, (t.endBlocks() + tile - 1) / tile);
            ix0 = -r;
            ix1 = r;
            iz0 = -r;
            iz1 = r;
        }
        List<int[]> order = new ArrayList<>();
        for (int dz = iz0; dz <= iz1; dz++) {
            for (int dx = ix0; dx <= ix1; dx++) {
                order.add(new int[]{dx, dz, dx * dx + dz * dz});
            }
        }
        order.sort(java.util.Comparator.comparingInt(p -> p[2]));
        int built = 0;
        long deadline = System.currentTimeMillis() + 8L;
        for (int[] p : order) {
            if (built >= 1 || System.currentTimeMillis() > deadline) {
                break;
            }
            int tx = cx + p[0];
            int tz = cz + p[1];
            int x0 = tx * tile;
            int z0 = tz * tile;
            // 内边界（与近层共享 Boundary）：整块落在内层方形里 ⇒ 内层负责，不建
            if (LodRenderer.fullyInsideViewCircle(mc, x0, z0, tile)) {
                continue;
            }
            // 外边界：超出本层方形 ⇒ 下一层负责
            if (tier + 1 < TIERS.length && !Boundary.insideSquare(x0, z0, tile, tier + 1, px, pz)) {
                continue;
            }
            long key = ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
            if (DIRTY[tier].remove(key)) {
                long nowMs = System.currentTimeMillis();
                Long last = LASTBUILD[tier].get(key);
                if (last != null && nowMs - last < 1000L) {
                    DIRTY[tier].add(key); // 一 tile 要 64 个区块才填满：合并短时间内的重复标脏
                    continue;
                }
                TileMesh fresh = build(mc, tier, tx, tz);
                if (fresh == null) {
                    DIRTY[tier].add(key); // 数据没齐：留着脏标记，等下次
                    continue;
                }
                TileMesh old = MAPS[tier].put(key, fresh);
                if (old != null) {
                    old.vb().close(); // 先换后关：重建期间旧 tile 一直在画，不会闪空
                }
                FAILED[tier].remove(key);
                LASTBUILD[tier].put(key, nowMs);
                LASTSEEN[tier].put(key, nowMs);
                built++;
                continue;
            }
            if (MAPS[tier].containsKey(key)) {
                LASTSEEN[tier].put(key, System.currentTimeMillis());
                continue;
            }
            Long until = FAILED[tier].get(key);
            if (until != null && System.currentTimeMillis() < until) {
                continue;
            }
            if (!RegionSampler.isAvailable(mc)) {
                continue;
            }
            if (System.currentTimeMillis() - lastFarBuild < 150L) {
                break; // 远景建 mesh 很贵：全局每 150ms 最多一块，避免每帧卡住渲染线程
            }
            TileMesh mesh = build(mc, tier, tx, tz);
            lastFarBuild = System.currentTimeMillis();
            if (mesh == null) {
                FAILED[tier].put(key, System.currentTimeMillis() + 1000L);
                continue;
            }
            FAILED[tier].remove(key);
            MAPS[tier].put(key, mesh);
            LASTBUILD[tier].put(key, System.currentTimeMillis());
            built++;
        }
        // 卸载/让位：只有「超出 1024 区块（16384 格）且 60s 没被看见」才真删；
        // 靠近玩家、或超出本层方形，都只是让位 —— 且必须替代层已覆盖才 close。
        long sweepNow = System.currentTimeMillis();
        MAPS[tier].entrySet().removeIf(e -> {
            long k = e.getKey();
            int tx = (int) (k >> 32);
            int tz = (int) k;
            int x0 = tx * tile;
            int z0 = tz * tile;
            int cxb = x0 + tile / 2;
            int czb = z0 + tile / 2;
            int cheb = Math.max(Math.abs(cxb - px), Math.abs(czb - pz));
            // 同一套 Boundary：整块在内边界方形外、且在本层外边界方形内 ⇒ 本层负责
            boolean inInner = Boundary.insideSquare(x0, z0, tile, tier, px, pz);
            boolean inOuter = tier + 1 >= TIERS.length
                    ? cheb <= t.endBlocks()
                    : Boundary.insideSquare(x0, z0, tile, tier + 1, px, pz);
            if (!inInner && inOuter) {
                LASTSEEN[tier].put(k, sweepNow); // 保留，顺带刷新"被看见"时间
                return false;
            }
            Long seen = LASTSEEN[tier].get(k);
            boolean cold = seen == null || sweepNow - seen > 60_000L;
            if (cheb > 1024 * 16 && cold) {
                releaseFar(tier, k, e.getValue());
                return true;
            }
            // 让位：内层（inInner）或下一层（!inOuter）必须已经覆盖，否则留着继续画
            boolean replaced;
            if (inInner) {
                replaced = tier == 0
                        ? LodRenderer.coversRect(x0, z0, tile)
                        : coversRect(tier - 1, x0, z0, tile);
            } else {
                replaced = tier + 1 < TIERS.length && coversRect(tier + 1, x0, z0, tile);
            }
            if (!replaced) {
                return false;
            }
            releaseFar(tier, k, e.getValue());
            return true;
        });
    }

    /** 释放远档 tile 的 VBO（唯一出口：三个 map 一起清，避免状态残留）。 */
    private static void releaseFar(int tier, long k, TileMesh tile) {
        tile.vb().close();
        LASTSEEN[tier].remove(k);
        LASTBUILD[tier].remove(k);
        FAILED[tier].remove(k);
    }

    private static TileMesh build(Minecraft mc, int tier, int tx, int tz) {
        Tier t = TIERS[tier];
        int cell = t.cell();
        int cells = t.tile() / cell;
        int width = cells + 2;
        int x0 = tx * t.tile();
        int z0 = tz * t.tile();
        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        // 边界守卫：这块已经不属于本层（玩家动过 / 脏标记过期）就不建
        if (LodRenderer.fullyInsideViewCircle(mc, x0, z0, t.tile())) {
            return null;
        }
        if (tier + 1 < TIERS.length && !Boundary.insideSquare(x0, z0, t.tile(), tier + 1, px, pz)) {
            return null;
        }
        int[] heights = new int[width * width];
        int[] colors = new int[width * width];
        boolean any = false;
        int missingInner = 0;
        for (int gz = 0; gz < width; gz++) {
            for (int gx = 0; gx < width; gx++) {
                int wx = x0 + (gx - 1) * cell + cell / 2;
                int wz = z0 + (gz - 1) * cell + cell / 2;
                int idx = gz * width + gx;
                boolean inner = gx >= 1 && gx <= cells && gz >= 1 && gz <= cells;
                long s = RegionSampler.sample(mc, wx, wz);
                int h;
                int rgb;
                int block;
                if (s >= 0L) {
                    h = (int) (s >>> 32);
                    rgb = (int) s & 0x00FFFFFF;
                    block = (s & (1L << 24)) != 0L ? 15 : 0;
                } else {
                    long g = LodGenQueue.dataAt(wx, wz);
                    if (g >= 0L) {
                        h = (int) (g >>> 32);
                        rgb = (int) g & 0x00FFFFFF;
                        block = 0;
                    } else {
                        // 数据没到：内圈缺一格整块先不建；外圈（只用于侧壁）允许缺，墙会画裙边
                        heights[idx] = Integer.MIN_VALUE;
                        if (inner) {
                            missingInner++;
                        }
                        continue;
                    }
                }
                if ((rgb & 0x00FFFFFF) == 0) {
                    heights[idx] = Integer.MIN_VALUE;
                    if (inner) {
                        missingInner++;
                    }
                    continue;
                }
                if (h <= mc.level.getMinBuildHeight() + 1) {
                    heights[idx] = Integer.MIN_VALUE;
                    if (inner) {
                        missingInner++;
                    }
                    continue;
                }
                heights[idx] = h;
                colors[idx] = rgb | (((block << 4) | 15) << 24);
                if (inner) {
                    any = true;
                }
            }
        }
        if (!any || missingInner > 0) {
            return null;
        }
        ByteBufferBuilder bb = new ByteBufferBuilder(Math.max(65536, cells * cells * 128));
        try {
            BufferBuilder b = new BufferBuilder(bb, VertexFormat.Mode.QUADS, DefaultVertexFormat.POSITION_COLOR);
            for (int z = 0; z < cells; z++) {
                for (int x = 0; x < cells; x++) {
                    int c = (z + 1) * width + (x + 1);
                    int h = heights[c];
                    if (h == Integer.MIN_VALUE) {
                        continue;
                    }
                    int color = colors[c];
                    float y = h + Y_OFFSET;
                    int wx = x0 + x * cell;
                    int wz = z0 + z * cell;
                    b.addVertex(wx, y, wz).setColor(color);
                    b.addVertex(wx, y, wz + cell).setColor(color);
                    b.addVertex(wx + cell, y, wz + cell).setColor(color);
                    b.addVertex(wx + cell, y, wz).setColor(color);
                    addWall(b, heights[c - width], wx, wz, wx + cell, wz, y, color, 0.8f);
                    addWall(b, heights[c + width], wx + cell, wz + cell, wx, wz + cell, y, color, 0.8f);
                    addWall(b, heights[c - 1], wx, wz + cell, wx, wz, y, color, 0.6f);
                    addWall(b, heights[c + 1], wx + cell, wz, wx + cell, wz + cell, y, color, 0.6f);
                }
            }
            MeshData mesh = b.build();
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
            return new TileMesh(vb, cells * cells);
        } finally {
            bb.close();
        }
    }

    private static void addWall(BufferBuilder b, int nh, int x0, int z0, int x1, int z1, float y,
                                int color, float shade) {
        if (nh == Integer.MIN_VALUE) {
            nh = (int) y - 8; // 邻居没数据：画一段裙边，别让下面透空
        }
        if (nh >= Math.round(y)) {
            return;
        }
        float y0 = nh + Y_OFFSET;
        int c = shadeVertical(color, shade);
        b.addVertex(x0, y0, z0).setColor(c);
        b.addVertex(x1, y0, z1).setColor(c);
        b.addVertex(x1, y, z1).setColor(c);
        b.addVertex(x0, y, z0).setColor(c);
    }

    private static int shadeVertical(int color, float f) {
        int a = (color >>> 24) & 0xFF;
        int r = (int) (((color >> 16) & 0xFF) * f);
        int g = (int) (((color >> 8) & 0xFF) * f);
        int bl = (int) ((color & 0xFF) * f);
        return (a << 24) | (r << 16) | (g << 8) | bl;
    }
}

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
    /** 移动节流：玩家动过之后 1.5s 内只铺近带（毛笔式扩散）。 */
    private static int lastMovePx = Integer.MIN_VALUE;
    private static int lastMovePz = Integer.MIN_VALUE;
    private static long lastMoveAt;
    private static boolean MOVING;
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

    /** L3 结束时调用一次，把 T2 起点接上（L3 终点 = 视距+8 区块）。 */
    static void configure(int l3EndBlocks) {
        init();
        TIERS[0] = new Tier(4, 128, l3EndBlocks, 1024, "T2");
        TIERS[1] = new Tier(8, 256, 1024, 2048, "T3");
        TIERS[2] = new Tier(128, 1024, 2048, 8192, "L4");
    }

    /** L3 撤块前查：这一格有没有 T2 覆盖（有才允许 L3 降精度）。 */
    static boolean covers(int wx, int wz) {
        return covers(0, wx, wz);
    }

    /** 查某一档有没有覆盖这一格（用于“降精度后再撤”）。 */
    static boolean covers(int tier, int wx, int wz) {
        if (!inited || tier < 0 || tier >= TIERS.length || TIERS[tier] == null) {
            return false;
        }
        int tile = TIERS[tier].tile();
        long key = ((long) Math.floorDiv(wx, tile) << 32) ^ (Math.floorDiv(wz, tile) & 0xFFFFFFFFL);
        return MAPS[tier].containsKey(key);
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
        long nowMove = System.currentTimeMillis();
        if (px != lastMovePx || pz != lastMovePz) {
            lastMovePx = px;
            lastMovePz = pz;
            lastMoveAt = nowMove;
        }
        MOVING = nowMove - lastMoveAt < 1500L;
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

    private static void ensure(Minecraft mc, int tier, int px, int pz) {        Tier t = TIERS[tier];
        int tile = t.tile();
        int cx = Math.floorDiv(px, tile);
        int cz = Math.floorDiv(pz, tile);
        if (CENTER[tier * 2] != cx || CENTER[tier * 2 + 1] != cz) {
            CENTER[tier * 2] = cx;
            CENTER[tier * 2 + 1] = cz;
        }
        int rEnd = (t.endBlocks() + tile - 1) / tile;
        int rStart = t.startBlocks() / tile;
        List<int[]> order = new ArrayList<>();
        for (int dz = -rEnd; dz <= rEnd; dz++) {
            for (int dx = -rEnd; dx <= rEnd; dx++) {
                int d2 = dx * dx + dz * dz;
                if (d2 >= rStart * rStart && d2 <= rEnd * rEnd) {
                    order.add(new int[]{dx, dz, d2});
                }
            }
        }
        order.sort(java.util.Comparator.comparingInt(p -> p[2]));
        int built = 0;
        long deadline = System.currentTimeMillis() + 8L;
        for (int[] p : order) {
            if (built >= 1 || System.currentTimeMillis() > deadline) {                break;
            }
            int tx = cx + p[0];
            int tz = cz + p[1];
            int cxb = tx * tile + tile / 2;
            int czb = tz * tile + tile / 2;
            int cheb = Math.max(Math.abs(cxb - px), Math.abs(czb - pz));
            if (cheb - tile / 2 < t.startBlocks()) {
                continue; // 本块会压进 L2/原版方形范围：交给近层，避免三层叠加
            }
            if (MOVING && cheb > t.startBlocks() + 2 * tile) {
                continue; // 快速移动时只补近带，远处等停下来再铺（避免移动时网格与上传挤爆帧）
            }
            if (LodRenderer.fullyInsideViewCircle(mc, tx * tile, tz * tile, tile)) {
                continue; // 玩家靠近后这块已进入 L3/原版范围，不再画
            }
            long key = ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
            if (DIRTY[tier].remove(key)) {
                long nowMs = System.currentTimeMillis();
                Long last = LASTBUILD[tier].get(key);
                if (last != null && nowMs - last < 1000L) {
                    DIRTY[tier].add(key); // 一 tile 要 64 个区块才填满：合并短时间内的重复标脏
                    continue;
                }
                TileMesh fresh = build(mc, t, tx, tz);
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
            TileMesh mesh = build(mc, t, tx, tz);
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
        // 卸载规则：只有「超出 256 区块」且「60 秒没被看到」才释放；
        // 靠近玩家的 tile 必须让位给原版（这不是卸载，是让位）。
        long sweepNow = System.currentTimeMillis();
        MAPS[tier].entrySet().removeIf(e -> {
            long k = e.getKey();
            int tx = (int) (k >> 32);
            int tz = (int) k;
            int cxb = tx * tile + tile / 2;
            int czb = tz * tile + tile / 2;
            int cheb = Math.max(Math.abs(cxb - px), Math.abs(czb - pz));
            boolean tooNear = cheb - tile / 2 < t.startBlocks(); // 方形判距：与 L2/原版方形对齐
            boolean beyondOwn = cheb > t.endBlocks();
            boolean coveredByCoarser = tier + 1 < TIERS.length && TIERS[tier + 1] != null
                    && covers(tier + 1, cxb, czb);
            boolean beyond1024 = cheb > 1024 * 16; // 只有超出 1024 区块才真正删除（用户规则）
            Long seen = LASTSEEN[tier].get(k);
            boolean cold = seen != null && sweepNow - seen > 60_000L;
            if (tooNear || (beyondOwn && coveredByCoarser) || (beyond1024 && cold)) {
                e.getValue().vb().close();
                LASTSEEN[tier].remove(k);
                LASTBUILD[tier].remove(k);
                return true;
            }
            return false;
        });
    }

    private static TileMesh build(Minecraft mc, Tier t, int tx, int tz) {
        int cell = t.cell();
        int cells = t.tile() / cell;
        int width = cells + 2;
        int[] heights = new int[width * width];
        int[] colors = new int[width * width];
        boolean any = false;
        int missingInner = 0;
        int x0 = tx * t.tile();
        int z0 = tz * t.tile();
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

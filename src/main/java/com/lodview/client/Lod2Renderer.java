package com.lodview.client;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

import org.joml.Matrix4f;

import com.lodview.LodView;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.BiomeColors;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.client.renderer.block.model.BakedQuad;
import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.util.Mth;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.LightLayer;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.levelgen.Heightmap;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.phys.AABB;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.mojang.blaze3d.vertex.VertexFormatElement;
import com.google.common.collect.ImmutableMap;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.world.inventory.InventoryMenu;

/**
 * L2：视距外到 48 区块的贴图层。
 *
 * 和 L3 的平面色不同，这里每个 2×2 格取一次地表方块，用它的**真实贴图**画顶面/侧壁，
 * 贴图来自方块模型顶面 sprite（草/树叶再乘群系 tint），光照仍采原版 lightmap。
 * 先做"看起来像方块"，不做完整 voxel mesher；远景 2 格/采样在 384 格外只有 3–6 px。
 */
public final class Lod2Renderer {

    private static final int TILE = 32;
    private static final int CELL = 1; // 1 格/采样：与 L1/L3 同口径，接缝和近处观感才一致
    private static final int CELLS = TILE / CELL;
    private static final int GRID = CELLS + 2;
    private static final int END_TILES = 24; // 48 区块
    private static final float Y_OFFSET = -0.05f;
    private static final int FALLBACK_DEPTH = 24;
    /** 这列在玩家渲染距离内、由原版画：L2 不画它，也不拿它做插值/裙边。 */
    private static final int SKIP = Integer.MIN_VALUE + 1;
    /** 逐列让位：原版渲染距离内的列不画，避免和真地形重复（薄片装饰会因此闪烁）。 */
    private static final boolean SKIP_INNER = true;
    /** F8 诊断开关：关掉这层，用来二分"闪的是谁画的"。 */
    public static boolean enabled = true;

    /** UV0=方块内的局部坐标（可大于 1，shader 里 fract 平铺）；UV1=贴图在图集里的左上角。 */
    public static final VertexFormat FMT = VertexFormat.builder()
            .add("Position", VertexFormatElement.POSITION)
            .add("Color", VertexFormatElement.COLOR)
            .add("UV0", VertexFormatElement.UV0)
            .add("UV1", VertexFormatElement.UV1)
            .add("UV2", VertexFormatElement.UV2)
            .build();

    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("LodView");
    private static final Map<Long, Tile> TILES = new HashMap<>();
    /** 延迟卸载宽限期（毫秒）：交给 L3/原版前先留着，等另一边建好。 */
    private static final Map<Long, Long> EXPIRE = new HashMap<>();
    private static final long GRACE_MS = 3000L;
    private static final Map<Long, Long> FAILED = new HashMap<>();
    private static final Map<Long, SpriteInfo> SPRITES = new ConcurrentHashMap<>();
    private static WeakReference<Level> lastLevel = new WeakReference<>(null);
    private static int centerTX = Integer.MIN_VALUE;
    private static int centerTZ = Integer.MIN_VALUE;
    private static int startTiles = 12;
    /** 建造顺序缓存：近的先建；startTiles 变化（视距改动）时重算。 */
    private static int[] ORDER = new int[0];
    private static int orderStart = -1;
    private static int builtCells;
    private static int expectedCells;
    private static long lastLog;

    private record Tile(VertexBuffer vb, int cells, boolean empty) {
    }

    private record SpriteInfo(float u0, float v0, float u1, float v1, int tintIndex, boolean ok) {
    }

    private Lod2Renderer() {
    }

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        if (!enabled || mc.player == null || mc.level == null) {
            return;
        }
        LodCompositor.beginIfNeeded(mc);
        renderInternal(event);
    }

    private static void renderInternal(RenderLevelStageEvent event) {
        Minecraft mc = Minecraft.getInstance();
        if (!enabled) {
            return;
        }
        if (mc.player == null || mc.level == null) {
            return;
        }
        if (mc.level != lastLevel.get()) {
            lastLevel = new WeakReference<>(mc.level);
            clear();
            centerTX = Integer.MIN_VALUE;
            centerTZ = Integer.MIN_VALUE;
        }
        int ptx = Mth.floor(mc.player.getX()) >> 5;
        int ptz = Mth.floor(mc.player.getZ()) >> 5;
        // 从视距边缘内侧一点开始铺，保证和原版地形有重叠、不露缝
        startTiles = Math.max(2, mc.options.renderDistance().get() / 2 - 1);
        if (ptx != centerTX || ptz != centerTZ) {
            centerTX = ptx;
            centerTZ = ptz;
            expectedCells = 0;
            for (int dz = -END_TILES; dz <= END_TILES; dz++) {
                for (int dx = -END_TILES; dx <= END_TILES; dx++) {
                    int d2 = dx * dx + dz * dz;
                    if (d2 >= startTiles * startTiles && d2 <= END_TILES * END_TILES) {
                        expectedCells += CELLS * CELLS;
                    }
                }
            }
        }
        ensureTiles(mc);
        if (TILES.isEmpty()) {
            return;
        }

        ShaderInstance shader = LodView.getTexShader();
        if (shader == null) {
            return;
        }
        Vec3 cam = event.getCamera().getPosition();
        Matrix4f mv = new Matrix4f(event.getModelViewMatrix());
        mv.translate((float) -cam.x, (float) -cam.y, (float) -cam.z);
        LodRenderer.applyViewBobbing(mv, event);
        Matrix4f proj = LodRenderer.wideProjection(LodRenderer.unbobbedProjection(event));

        mc.gameRenderer.lightTexture().turnOnLightLayer();
        RenderSystem.setShaderTexture(0, TextureAtlas.LOCATION_BLOCKS);
        var uSprite = shader.safeGetUniform("SpriteSize");
        if (uSprite != null) {
            uSprite.set(spriteFraction());
        }
        RenderSystem.enableDepthTest();
        // 不写深度：本层在实心地形之前画，后画的原版地形永远能覆盖它
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        org.joml.Vector3f look = event.getCamera().getLookVector();
        int drawn = 0;
        long drawStart = System.nanoTime();
        try {
            for (var e : TILES.entrySet()) {
                long k = e.getKey();
                int tx = (int) (k >> 32);
                int tz = (int) k;
                int x0 = tx * TILE;
                int z0 = tz * TILE;
                double dx = x0 + TILE * 0.5 - cam.x;
                double dy = 80.0 - cam.y;
                double dz = z0 + TILE * 0.5 - cam.z;
                if (dx * look.x + dy * look.y + dz * look.z < -TILE) {
                    continue;
                }
                VertexBuffer vb = e.getValue().vb();
                if (e.getValue().empty()) {
                    continue;
                }
                vb.bind();
                vb.drawWithShader(mv, proj, shader);
                drawn++;
            }
        } finally {
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            VertexBuffer.unbind();
            mc.gameRenderer.lightTexture().turnOffLightLayer();
        }
        long drawMs = (System.nanoTime() - drawStart) / 1_000_000L;
        if (drawn > 0 && LodCompositor.isPassOpen()) {
            LodCompositor.markDrew();
        }
        long now = System.currentTimeMillis();
        if (now - lastLog > 5000L) {
            lastLog = now;
            LOG.info("[LodView] L2 tex tiles={} drawn={} cells={}/{} start={} drawMs={} shader=custom",
                    TILES.size(), drawn, builtCells, expectedCells, startTiles, drawMs);
        }
    }

    public static void onRenderGui(RenderGuiEvent.Post event) {
        Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            if (!TILES.isEmpty()) {
                clear();
            }
            return;
        }
        if (mc.player == null) {
            return;
        }
        // 只在 F3 调试屏显示，避免和整合包自带的 HUD 互相遮挡
        if (!mc.getDebugOverlay().showDebugScreen()) {
            return;
        }
        GuiGraphics g = event.getGuiGraphics();
        int near = 0;
        int rdBlocks = mc.options.renderDistance().get() * 16;
        double px = mc.player.getX();
        double pz = mc.player.getZ();
        for (Long k : TILES.keySet()) {
            int tx = (int) (k >> 32);
            int tz = (int) (long) k;
            double cx = tx * TILE + TILE * 0.5;
            double cz = tz * TILE + TILE * 0.5;
            if (Math.abs(cx - px) < rdBlocks && Math.abs(cz - pz) < rdBlocks) {
                near++;
            }
        }
        String line = "L2 tex tiles=" + TILES.size() + " cells=" + builtCells + "/" + expectedCells
                + " near=" + near;
        g.drawString(mc.font, line,
                g.guiWidth() - 6 - mc.font.width(line), g.guiHeight() - 6 - 12 * 4, 0xFF66FF66, true);
    }

    private static void clear() {
        for (Tile t : TILES.values()) {
            t.vb().close();
        }
        TILES.clear();
        EXPIRE.clear();
        FAILED.clear();
        builtCells = 0;
    }

    private static void ensureOrder() {
        if (orderStart == startTiles) {
            return;
        }
        java.util.List<int[]> pts = new java.util.ArrayList<>();
        for (int dz = -END_TILES; dz <= END_TILES; dz++) {
            for (int dx = -END_TILES; dx <= END_TILES; dx++) {
                int d2 = dx * dx + dz * dz;
                if (d2 >= startTiles * startTiles && d2 <= END_TILES * END_TILES) {
                    pts.add(new int[]{dx, dz, d2});
                }
            }
        }
        pts.sort(java.util.Comparator.comparingInt(p -> p[2]));
        int[] arr = new int[pts.size() * 2];
        for (int i = 0; i < pts.size(); i++) {
            arr[i * 2] = pts.get(i)[0];
            arr[i * 2 + 1] = pts.get(i)[1];
        }
        ORDER = arr;
        orderStart = startTiles;
    }

    private static void ensureTiles(Minecraft mc) {
        long now = System.currentTimeMillis();
        long deadline = now + 16L;
        TILES.entrySet().removeIf(e -> {
            long k = e.getKey();
            int tx = (int) (k >> 32);
            int tz = (int) (long) k;
            int dx = tx - centerTX;
            int dz = tz - centerTZ;
            int d2 = dx * dx + dz * dz;
            if (d2 >= startTiles * startTiles && d2 <= END_TILES * END_TILES && !LodRenderer.vanillaCovers(mc, tx, tz)) {
                EXPIRE.remove(k);
                return false;
            }
            // 延迟卸载：这块马上要交给 L3（外圈）或原版（内圈）时，先留 GRACE_MS，
            // 等另一边真的建出来再撤，避免两层交替的瞬间空一块
            Long until = EXPIRE.get(k);
            if (until == null) {
                EXPIRE.put(k, now + GRACE_MS);
                return false;
            }
            if (now < until) {
                return false;
            }
            EXPIRE.remove(k);
            Tile old = e.getValue();
            builtCells -= old.cells();
            old.vb().close();
            FAILED.remove(k);
            return true;
        });
        int built = 0;
        int attempts = 0;
        ensureOrder();
        for (int oi = 0; oi < ORDER.length && built < 2 && attempts < 8; oi += 2) {
            int dx = ORDER[oi];
            int dz = ORDER[oi + 1];
            {
                int tx = centerTX + dx;
                int tz = centerTZ + dz;
                if (LodRenderer.vanillaCovers(mc, tx, tz)) {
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
                Tile t = build(mc, tx, tz);
                if (t == null) {
                    FAILED.put(key, now + 1000L);
                    continue;
                }
                TILES.put(key, t);
                builtCells += t.cells();
                built++;
            }
        }
    }

    /** 花草/雪层/滴水这类"没有实体顶面又很薄"的方块：L2 不单独画，用脚下实体方块代替。 */
    private static boolean isDecoration(BlockState st) {
        if (st.getFluidState().is(Fluids.WATER)) {
            return false;
        }
        if (st.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock) {
            return false;
        }
        if (st.is(Blocks.SNOW)) {
            return false;
        }
        return !st.blocksMotion() || !st.canOcclude();
    }

    private static Tile build(Minecraft mc, int tx, int tz) {
        Level level = mc.level;
        int minY = level.getMinBuildHeight();
        int[] hs = new int[GRID * GRID];
        int[] ids = new int[GRID * GRID];
        int[] tints = new int[GRID * GRID];
        int[] lights = new int[GRID * GRID];
        boolean[] hidden = new boolean[GRID * GRID];
        boolean any = false;
        int cells = 0;
        for (int gz = 0; gz < GRID; gz++) {
            for (int gx = 0; gx < GRID; gx++) {
                int idx = gz * GRID + gx;
                hs[idx] = Integer.MIN_VALUE;
                int wx = tx * TILE + (gx - 1) * CELL + CELL / 2;
                int wz = tz * TILE + (gz - 1) * CELL + CELL / 2;
                boolean live = LodRenderer.realChunk(level.getChunkSource(), wx >> 4, wz >> 4);
                if (SKIP_INNER && live && LodRenderer.insideRenderDistance(mc, wx >> 4, wz >> 4)) {
                    // 视距内的区块原版会画：顶面让位，但保留真实高度，供相邻列画封口侧壁
                    hidden[idx] = true;
                    int eh = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                    if (eh > minY + 1) {
                        hs[idx] = eh;
                    }
                    continue;
                }
                if (live) {
                    int h = level.getHeight(Heightmap.Types.WORLD_SURFACE, wx, wz);
                    if (h <= minY + 1) {
                        continue;
                    }
                    BlockPos pos = new BlockPos(wx, h - 1, wz);
                    BlockState st = level.getBlockState(pos);
                    // 花草/雪层这类没有实体顶面的方块不单独画（画了就是一片贴着地面的贴图，
                    // 会和真实花草、和脚下的方块重复 → 闪烁）。往下找实体方块，顶面用它。
                    for (int k = 0; k < 4; k++) {
                        if (!isDecoration(st)) {
                            break;
                        }
                        pos = pos.below();
                        st = level.getBlockState(pos);
                    }
                    hs[idx] = pos.getY() + 1;
                    ids[idx] = Block.getId(st);
                    tints[idx] = tintFor(level, st, pos);
                    int b = level.getBrightness(LightLayer.BLOCK, pos.above());
                    int s = level.getBrightness(LightLayer.SKY, pos.above());
                    lights[idx] = (b << 4) | s;
                    any = true;
                } else {
                    long col = RegionSampler.rawColumn(mc, wx, wz);
                    if (col < 0L) {
                        continue;
                    }
                    int rel = (int) (col >>> 40);
                    int id = (int) ((col >>> 16) & 0xFFFFFF);
                    hs[idx] = minY + rel;
                    ids[idx] = id;
                    tints[idx] = tintFor(null, Block.stateById(id), null);
                    lights[idx] = 0x0F;
                    any = true;
                }
                if (gx >= 1 && gx <= CELLS && gz >= 1 && gz <= CELLS) {
                    cells++;
                }
            }
        }
        if (!any) {
            return null;
        }
        // 数据缺口：环内有些列 region/区块都没有。只用一层邻居插值补，避免整片透空看到天空；
        // 大片完全没数据的 tile 仍然跳过（那是客户端数据边界，要靠服务端补）。
        for (int gz = 1; gz <= CELLS; gz++) {
            for (int gx = 1; gx <= CELLS; gx++) {
                int idx = gz * GRID + gx;
                if (hs[idx] != Integer.MIN_VALUE) {
                    continue;
                }
                int sum = 0;
                int n = 0;
                int from = -1;
                for (int dz = -1; dz <= 1; dz++) {
                    for (int dx = -1; dx <= 1; dx++) {
                        if (dx == 0 && dz == 0) {
                            continue;
                        }
                        int j = (gz + dz) * GRID + (gx + dx);
                        if (!hidden[j] && hs[j] != Integer.MIN_VALUE && hs[j] != SKIP) {
                            sum += hs[j];
                            n++;
                            if (from < 0) {
                                from = j;
                            }
                        }
                    }
                }
                if (n >= 2) {
                    hs[idx] = sum / n;
                    ids[idx] = ids[from];
                    tints[idx] = tints[from];
                    lights[idx] = lights[from];
                }
            }
        }
        ByteBufferBuilder bb = new ByteBufferBuilder(262144);
        try {
            BufferBuilder buffer = new BufferBuilder(bb, VertexFormat.Mode.QUADS, FMT);
            for (int cz = 0; cz < CELLS; cz++) {
                for (int cx = 0; cx < CELLS; cx++) {
                    int c = (cz + 1) * GRID + (cx + 1);
                    int h = hs[c];
                    if (hidden[c] || h == Integer.MIN_VALUE || h == SKIP) {
                        continue;
                    }
                    int x0 = tx * TILE + cx * CELL;
                    int z0 = tz * TILE + cz * CELL;
                    float y = h + Y_OFFSET;
                    SpriteInfo top = spriteFor(ids[c], Direction.UP);
                    int tint = tints[c];
                    if (!top.ok()) {
                        // 花草等没有顶面贴图的方块：改用地图色画平顶（和 L3 同一套兜底），
                        // 不能直接跳过，否则这一格会变成洞/透出石头色
                        int flat = mapColorOf(ids[c]);
                        if (flat < 0) {
                            continue;
                        }
                        top = new SpriteInfo(-1f, -1f, 0f, 0f, -1, true);
                        tint = flat;
                    }
                    int light = lights[c];
                    float x1 = x0 + CELL;
                    float z1 = z0 + CELL;
                    // 顶面：UV 直接算到图集坐标，一个方块一张贴图，不做任何 fract/缩放
                    vertex(buffer, x0, y, z0, 0f, 0f, top, tint, light, 1.0f);
                    vertex(buffer, x0, y, z1, 0f, 1f, top, tint, light, 1.0f);
                    vertex(buffer, x1, y, z1, 1f, 1f, top, tint, light, 1.0f);
                    vertex(buffer, x1, y, z0, 1f, 0f, top, tint, light, 1.0f);
                    // 侧壁：邻居更低时补。远处（>16 tile≈512 格）1–2 格的小台阶在屏幕上不到 1px，
                    // 跳过这些墙能砍掉大半几何，且不影响看到的轮廓。
                    boolean farTile = Math.max(Math.abs(tx - centerTX), Math.abs(tz - centerTZ)) > 16;
                    wall(buffer, hs[c - GRID], h, x0, y, z0, x1, z0, ids[c], tint, light, Direction.NORTH, 0.8f, false);
                    wall(buffer, hs[c + GRID], h, x1, y, z1, x0, z1, ids[c], tint, light, Direction.SOUTH, 0.8f, false);
                    wall(buffer, hs[c - 1], h, x0, y, z1, x0, z0, ids[c], tint, light, Direction.WEST, 0.6f, false);
                    wall(buffer, hs[c + 1], h, x1, y, z0, x1, z1, ids[c], tint, light, Direction.EAST, 0.6f, false);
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
            return new Tile(vb, cells, cells == 0);
        } finally {
            bb.close();
        }
    }

    private static void wall(BufferBuilder buffer, int neighborH, int h, float ax, float y,
            float az, float bx, float bz, int stateId, int tint, int light,
            Direction dir, float shade, boolean skipSmall) {

        if (skipSmall && neighborH != Integer.MIN_VALUE && neighborH != SKIP && h - neighborH <= 2) {
            return;
        }
        if (neighborH == Integer.MIN_VALUE) {
            // 邻居数据缺失（region 没这块）：画一段裙边，别让边缘透空
            neighborH = h - FALLBACK_DEPTH;
        }
        float bottom = neighborH + Y_OFFSET;
        if (bottom >= y) {
            return;
        }
        SpriteInfo sp = spriteFor(stateId, dir);
        if (!sp.ok()) {
            // 某些方块没有这个方向的贴图（花草/自定义模型）：改用地图色兜底，别留洞透出天空
            int flat = mapColorOf(stateId);
            if (flat < 0) {
                return;
            }
            sp = new SpriteInfo(-1f, -1f, 0f, 0f, -1, true);
            tint = flat;
        }
        // 一个方块一格侧壁：逐格画，贴图正好铺满一格，不拉伸、不跨格采样
        for (float yy = bottom; yy < y - 1.0e-4f; yy += 1f) {
            float top = Math.min(y, yy + 1f);
            vertex(buffer, ax, yy, az, 0f, 1f, sp, tint, light, shade);
            vertex(buffer, ax, top, az, 0f, 0f, sp, tint, light, shade);
            vertex(buffer, bx, top, bz, 1f, 0f, sp, tint, light, shade);
            vertex(buffer, bx, yy, bz, 1f, 1f, sp, tint, light, shade);
        }
    }

    private static void vertex(BufferBuilder buffer, float x, float y, float z,
            float lu, float lv, SpriteInfo sp, int tint, int light, float shade) {
        int r = (int) (((tint >> 16) & 0xFF) * shade);
        int g = (int) (((tint >> 8) & 0xFF) * shade);
        int b = (int) ((tint & 0xFF) * shade);
        int block = (light >> 4) & 0xF;
        int sky = light & 0xF;
        float u = sp.u0() + lu * (sp.u1() - sp.u0());
        float v = sp.v0() + lv * (sp.v1() - sp.v0());
        buffer.addVertex(x, y, z)
                .setColor(r, g, b, 255)
                .setUv(u, v)
                .setUv1(Math.round(sp.u0() * 32767f), Math.round(sp.v0() * 32767f))
                .setUv2(block * 16, sky * 16);
    }

    /** 没有顶面贴图的方块（花草等）用地图色兜底；失败返回 -1。 */
    private static int mapColorOf(int stateId) {
        try {
            BlockState st = Block.stateById(stateId);
            Minecraft mc = Minecraft.getInstance();
            return st.getMapColor(mc.level, BlockPos.ZERO).col & 0xFFFFFF;
        } catch (Throwable t) {
            return -1;
        }
    }

    /** 一个方块贴图在图集里占的 UV 宽度（16/图集边长），缓存一次。 */
    private static float spriteFraction() {
        if (spriteFrac < 0f) {
            try {
                Minecraft mc = Minecraft.getInstance();
                BakedModel sm = mc.getBlockRenderer().getBlockModel(Blocks.STONE.defaultBlockState());
                var quads = sm.getQuads(Blocks.STONE.defaultBlockState(), Direction.UP, RandomSource.create(42));
                TextureAtlasSprite sp = quads.get(0).getSprite();
                spriteFrac = Math.max(1.0e-4f, sp.getU1() - sp.getU0());
            } catch (Throwable t) {
                spriteFrac = 0.015625f;
            }
        }
        return spriteFrac;
    }

    private static float spriteFrac = -1f;

    private static int tintFor(Level level, BlockState state, BlockPos pos) {
        if (state.getFluidState().is(Fluids.WATER)) {
            if (level != null && pos != null) {
                return BiomeColors.getAverageWaterColor(level, pos) & 0xFFFFFF;
            }
            return 0x3F76E4;
        }
        SpriteInfo sp = spriteFor(Block.getId(state), Direction.UP);
        if (!sp.ok() || sp.tintIndex() < 0) {
            return 0xFFFFFF;
        }
        try {
            int c = Minecraft.getInstance().getBlockColors().getColor(state, level, pos, sp.tintIndex());
            return c == -1 ? 0xFFFFFF : (c & 0xFFFFFF);
        } catch (Throwable t) {
            return 0xFFFFFF;
        }
    }

    private static SpriteInfo spriteFor(int stateId, Direction dir) {
        long key = ((long) stateId << 3) | dir.ordinal();
        return SPRITES.computeIfAbsent(key, k -> computeSprite(stateId, dir));
    }

    private static SpriteInfo computeSprite(int stateId, Direction dir) {
        try {
            Minecraft mc = Minecraft.getInstance();
            BlockState st = Block.stateById(stateId);
            BakedModel model = mc.getBlockRenderer().getBlockModel(st);
            List<BakedQuad> quads = model.getQuads(st, dir, RandomSource.create(dir.ordinal() * 17 + 3));
            if (quads.isEmpty()) {
                quads = model.getQuads(st, Direction.UP, RandomSource.create(42));
            }
            if (quads.isEmpty() && st.getFluidState().is(Fluids.WATER)) {
                BlockState water = Blocks.WATER.defaultBlockState();
                BakedModel wm = mc.getBlockRenderer().getBlockModel(water);
                quads = wm.getQuads(water, dir, RandomSource.create(dir.ordinal() * 17 + 3));
                if (quads.isEmpty()) {
                    quads = wm.getQuads(water, Direction.UP, RandomSource.create(42));
                }
            }
            if (quads.isEmpty()) {
                BakedModel sm = mc.getBlockRenderer().getBlockModel(Blocks.STONE.defaultBlockState());
                quads = sm.getQuads(Blocks.STONE.defaultBlockState(), Direction.UP, RandomSource.create(42));
            }
            if (quads.isEmpty()) {
                return new SpriteInfo(0, 0, 1, 1, -1, false);
            }
            BakedQuad q = quads.get(0);
            TextureAtlasSprite sp = q.getSprite();
            return new SpriteInfo(sp.getU0(), sp.getV0(), sp.getU1(), sp.getV1(), q.getTintIndex(), true);
        } catch (Throwable t) {
            return new SpriteInfo(0, 0, 1, 1, -1, false);
        }
    }

    private static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }
}

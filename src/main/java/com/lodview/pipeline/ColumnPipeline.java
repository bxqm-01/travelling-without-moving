package com.lodview.pipeline;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Arrays;
import java.util.concurrent.atomic.AtomicLong;

import com.lodview.core.Mesh;
import com.lodview.core.MeshBuilder;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;

/**
 * P2 计算层：{@link TileSnapshot} → POSITION_COLOR 顶点流。
 *
 * <p>纯函数：只读入参与自己的局部变量，不访问世界 / 文件 / GL，不分配除输出缓冲以外的对象，
 * 不依赖任何 Minecraft 类型。
 *
 * <h2>坐标空间（世界方块坐标，不是 tile 局部坐标）</h2>
 * 列 {@code (lx,lz)} 的 cell 左上角固定为
 * <pre>wx = ((long) tx * 32 + lx) * cell</pre>
 * （z 同理）。所以：
 * <ul>
 *   <li>tile 的世界边长恒为 {@code 32 * cell}，{@code tx} 每 +1 世界坐标正好推进这么远；</li>
 *   <li>相邻两 tile 在公共边上对同一世界坐标走的是同一条 long 表达式，算出的 float 逐位相同
 *       ⇒ 顶点既不重叠也不留缝，且不依赖邻 tile 是否已加载；</li>
 *   <li>世界坐标相邻列 {@code wx ± cell} 恰好等价于索引 {@code lx ± 1}，与 cell 取值无关，
 *       这就是“跨 tile 邻居按世界坐标判定”的落点；</li>
 *   <li>cell=1/4/8 时 tile 边长 32/128/256 格，与旧 {@code FarTiers} 的 T2/T3 完全同一条边界。</li>
 * </ul>
 *
 * <h2>顶点格式</h2>
 * 每顶点 {@value #VERTEX_BYTES} 字节、native 字节序：{@code float x,y,z} + {@code ubyte r,g,b,a}。
 * alpha 是打包光照 {@code block<<4 | sky}（{@link MeshOptions.LightMode#LIGHTMAP}，逐列取
 * {@link TileSnapshot#lightAt}）或常量 255（{@link MeshOptions.LightMode#FLAT}）；
 * {@code lod_terrain} 直接拿它当 lightmap UV。侧面亮度只压 rgb，不动 alpha。
 * 四边形拆成 2 个三角形共 {@value #VERTS_PER_QUAD} 顶点，{@code indexCount == 0}。
 *
 * <h2>几何规则</h2>
 * <ul>
 *   <li>{@code state == NONE} 的列不产生任何几何；</li>
 *   <li>顶面：{@code y = height + yOffset}，顶点色 = {@code rgb}；</li>
 *   <li>侧壁：四邻居中只有“比自己低”的一侧才画（高的那列独占这面墙，低的一侧不重复画，
 *       否则两面共面 z-fight）。墙顶 = 本列 y，墙底 = 邻居 y；±Z 面亮度 ×0.8，±X 面 ×0.6；</li>
 *   <li>裙边：邻居是快照内 <em>state==NONE</em> 的列时，墙底再下探到
 *       {@code height - skirtDepth}，避免洞边透空；</li>
 *   <li>{@code options.walls() == false} 时只有顶面。</li>
 * </ul>
 *
 * <h2>快照边界外的邻居</h2>
 * 快照只有 32×32，边界外紧邻的那一圈列不在里面。旧路径 {@code client.LodRenderer} 用的是
 * 34×34 高度数组（外面补一圈<em>真实</em>邻列，{@code wx = tileX*32 + gx - 1}），所以旧路径
 * 在 tile 公共边上照常画墙——而“只有比邻居高的一侧才画墙”保证同一条边界只有一面墙、不重叠。
 * 为与旧路径逐顶点一致，这里支持调用方通过 {@link BorderHeights} 提供同一圈邻居：
 * <ul>
 *   <li>给了 {@code BorderHeights}：按旧路径口径判定——邻居更矮就出墙，邻居无数据就走裙边
 *       （{@code base == MIN_VALUE → h - skirtDepth}）；</li>
 *   <li>没给（{@code build(snapshot, options)} 的默认）：边界外视为未知，不画墙。这是 P2 当初
 *       的选择，代价是每个 tile 边界留 1 格竖缝（远处/掠射角可见，与“无缝”验收冲突）。</li>
 * </ul>
 * 快照<em>内部</em>的 NONE 一律按规格画裙边。
 */
public final class ColumnPipeline implements MeshBuilder {

    /** 诊断计数：累计分配的直接缓冲字节数与 build 次数（判定每次 build 新分配造成的堆外增长）。 */
    public static final AtomicLong MESH_BYTES = new AtomicLong();
    public static final AtomicLong BUILDS = new AtomicLong();

    /** 诊断计数：贪心路径的矩形数与被覆盖的列数（比值即合并率，1.0 = 完全没合并）。 */
    public static final AtomicLong GREEDY_RECTS = new AtomicLong();
    public static final AtomicLong GREEDY_CELLS = new AtomicLong();

    /** 合并率 = 矩形数 / 覆盖列数；没跑过贪心时返回 -1。 */
    public static double greedyRatio() {
        long cells = GREEDY_CELLS.get();
        return cells <= 0 ? -1.0 : (double) GREEDY_RECTS.get() / cells;
    }


    /** 每顶点字节数：3×float + 4×ubyte。 */
    public static final int VERTEX_BYTES = 16;
    /** 每个四边形的顶点数（2 个三角形，无索引）。 */
    public static final int VERTS_PER_QUAD = 6;

    private static final int SIZE = TileSnapshot.SIZE;
    private static final int NONE = State.NONE.ordinal();

    /** 邻居方向：0 = -Z（北），1 = +Z（南），2 = -X（西），3 = +X（东）。 */
    private static final int NORTH = 0;
    private static final int SOUTH = 1;
    private static final int WEST = 2;
    private static final int EAST = 3;

    /** 0.8 = 南北（±Z 面），0.6 = 东西（±X 面）。 */
    private static final float[] FACE_SHADE = {0.8f, 0.8f, 0.6f, 0.6f};
    private static final int[] DIR_X = {0, 0, -1, 1};
    private static final int[] DIR_Z = {-1, 1, 0, 0};

    /**
     * 贪心路径的线程本地暂存（U4）：alphas / used / rect 每次 build 复用，避免每 tick
     * 每个 tile 分配三块小数组与每矩形一个 int[4]。同一线程可重入调用（build 内不再调 build）。
     */
    private static final ThreadLocal<GreedyScratch> GREEDY_SCRATCH =
            ThreadLocal.withInitial(GreedyScratch::new);

    private static final class GreedyScratch {
        final int[] alphas = new int[SIZE * SIZE];
        final boolean[] used = new boolean[SIZE * SIZE];
        final int[] rect = new int[4];
    }

    @Override
    public Mesh build(TileSnapshot snapshot, MeshOptions options) {
        return build(snapshot, options, null);
    }

    /**
     * @param borders 快照外一圈邻居的高度来源；{@code null} = 边界外未知、不画墙
     */
    public Mesh build(TileSnapshot snapshot, MeshOptions options, BorderHeights borders) {
        if (!usable(snapshot) || options == null) {
            return empty(snapshot);
        }
        final float yOffset = Float.isFinite(options.yOffset()) ? options.yOffset() : 0f;
        final int skirt = Math.max(0, options.skirtDepth());
        // cell <= 0 会让 tile 边长退化：夹到 1，保证步长与 tile 边界都是正数。
        final int cell = Math.max(1, options.cell());
        final boolean walls = options.walls();

        final short[] heights = snapshot.heights();
        final int[] colors = snapshot.rgb();
        final byte[] lights = snapshot.light();
        final byte[] states = snapshot.state();
        final boolean lightmap = options.lightMode() == MeshOptions.LightMode.LIGHTMAP;

        if (options.greedyTop()) {
            return buildGreedy(snapshot, options, borders);
        }

        // 第一遍：数四边形。两遍法保证输出缓冲一次分配到位、长度正好，
        // 不在上传路径上做扩容/拷贝。
        int quads = 0;
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                int idx = lz * SIZE + lx;
                if (states[idx] == NONE) {
                    continue;
                }
                quads++;
                if (!walls) {
                    continue;
                }
                int h = heights[idx];
                for (int d = 0; d < 4; d++) {
                    if (!Float.isNaN(wallBottom(states, heights, lx, lz, d, h, skirt, yOffset, borders))) {
                        quads++;
                    }
                }
            }
        }
        if (quads == 0) {
            return empty(snapshot);
        }

        // 建到**堆**上：这里每 tick 会构建数块 tile，用 allocateDirect 会持续制造直缓垃圾
        // （DirectByteBuffer 只能等 GC 归还，堆很空时 GC 很少跑 ⇒ 站定不动也涨）。
        // 上传时 GlRenderBackend 用**一块**复用的直缓暂存（1.3.7 起不再按 tile 常驻），拷贝很便宜。
        MESH_BYTES.addAndGet((long) quads * VERTS_PER_QUAD * VERTEX_BYTES);
        BUILDS.incrementAndGet();
        ByteBuffer out = ByteBuffer.allocate(quads * VERTS_PER_QUAD * VERTEX_BYTES)
                .order(ByteOrder.nativeOrder());

        // 第二遍：写几何。顺序固定（z 外层 / x 内层，每列先顶面后四壁），
        // 同一输入必得同一字节流，便于快照对比与回归。
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                int idx = lz * SIZE + lx;
                if (states[idx] == NONE) {
                    continue;
                }
                int h = heights[idx];
                int rgb = colors[idx] & 0x00FFFFFF;
                // LIGHTMAP：逐列真实 packed light；FLAT：保持旧行为（alpha=255，不查 lightmap）。
                int alpha = lightmap ? (lights[idx] & 0xFF) : 0xFF;
                float y = h + yOffset;
                // 世界坐标：tile 原点 + 列内偏移，全部用 long 乘，避免 int 溢出成负值。
                float x0 = (float) (((long) snapshot.tx() * SIZE + lx) * cell);
                float z0 = (float) (((long) snapshot.tz() * SIZE + lz) * cell);
                float x1 = (float) (((long) snapshot.tx() * SIZE + lx + 1) * cell);
                float z1 = (float) (((long) snapshot.tz() * SIZE + lz + 1) * cell);

                // 顶面（法线 +Y：逆时针俯视）。
                put(out, x0, y, z0, rgb, alpha);
                put(out, x0, y, z1, rgb, alpha);
                put(out, x1, y, z1, rgb, alpha);
                put(out, x0, y, z0, rgb, alpha);
                put(out, x1, y, z1, rgb, alpha);
                put(out, x1, y, z0, rgb, alpha);

                if (!walls) {
                    continue;
                }
                for (int d = 0; d < 4; d++) {
                    float bottom = wallBottom(states, heights, lx, lz, d, h, skirt, yOffset, borders);
                    if (Float.isNaN(bottom)) {
                        continue;
                    }
                    int shaded = shade(rgb, FACE_SHADE[d]);
                    // 墙面顶点序与旧 ColumnMesher 一致：法线朝外（不依赖 cull 也能看懂）。
                    switch (d) {
                        case NORTH -> { // z = z0，法线 -Z
                            put(out, x0, bottom, z0, shaded, alpha);
                            put(out, x0, y, z0, shaded, alpha);
                            put(out, x1, y, z0, shaded, alpha);
                            put(out, x0, bottom, z0, shaded, alpha);
                            put(out, x1, y, z0, shaded, alpha);
                            put(out, x1, bottom, z0, shaded, alpha);
                        }
                        case SOUTH -> { // z = z1，法线 +Z
                            put(out, x1, bottom, z1, shaded, alpha);
                            put(out, x1, y, z1, shaded, alpha);
                            put(out, x0, y, z1, shaded, alpha);
                            put(out, x1, bottom, z1, shaded, alpha);
                            put(out, x0, y, z1, shaded, alpha);
                            put(out, x0, bottom, z1, shaded, alpha);
                        }
                        case WEST -> { // x = x0，法线 -X
                            put(out, x0, bottom, z1, shaded, alpha);
                            put(out, x0, y, z1, shaded, alpha);
                            put(out, x0, y, z0, shaded, alpha);
                            put(out, x0, bottom, z1, shaded, alpha);
                            put(out, x0, y, z0, shaded, alpha);
                            put(out, x0, bottom, z0, shaded, alpha);
                        }
                        default -> { // EAST：x = x1，法线 +X
                            put(out, x1, bottom, z0, shaded, alpha);
                            put(out, x1, y, z0, shaded, alpha);
                            put(out, x1, y, z1, shaded, alpha);
                            put(out, x1, bottom, z0, shaded, alpha);
                            put(out, x1, y, z1, shaded, alpha);
                            put(out, x1, bottom, z1, shaded, alpha);
                        }
                    }
                }
            }
        }

        out.flip(); // position=0, limit=已写字节数，可直接给 GL / 测试读
        final float[] b = bounds(heights, states, yOffset, skirt, borders);
        return new Mesh(out, quads * VERTS_PER_QUAD, 0, snapshot.version(), b[0], b[1]);
    }

    /**
     * 垂直包围（含裙边与边界墙底）。扫描 1024 列比补顶点记账便宜，也不会破坏字节流。
     * 边界墙的底是邻 tile 高度（可能低于本 tile 所有列），漏掉会让遮挡剔除误判。
     */
    private static float[] bounds(short[] heights, byte[] states, float yOffset, int skirt,
                                  BorderHeights borders) {
        int min = Integer.MAX_VALUE;
        int max = Integer.MIN_VALUE;
        for (int i = 0; i < states.length; i++) {
            if (states[i] == NONE) {
                continue;
            }
            final int h = heights[i];
            if (h < min) {
                min = h;
            }
            if (h > max) {
                max = h;
            }
        }
        if (min == Integer.MAX_VALUE) {
            return new float[] {0f, 0f};
        }
        int low = min - skirt;
        if (borders != null) {
            for (int i = 0; i < SIZE; i++) {
                low = borderLow(low, borders.heightAt(i, -1));
                low = borderLow(low, borders.heightAt(i, SIZE));
                low = borderLow(low, borders.heightAt(-1, i));
                low = borderLow(low, borders.heightAt(SIZE, i));
            }
        }
        return new float[] {low + yOffset, max + yOffset};
    }

    private static int borderLow(int low, int borderHeight) {
        if (borderHeight == BorderHeights.NONE) {
            return low;
        }
        return Math.min(low, borderHeight);
    }

    /**
     * 方向 d 上的墙底世界 Y（已含 yOffset）；不该画墙返回 {@link Float#NaN}。
     *
     * <p>规则叠加顺序：快照外 → 有 {@link BorderHeights} 就按旧路径口径判定（邻居更矮出墙、
     * 无数据走裙边），没有就视为未知不画；快照内 NONE → 裙边；
     * 邻居不低于本列 → 不画（那面墙归更高的邻居列）。
     */
    /**
     * 顶面贪心合并版（实验，{@link MeshOptions#greedyTop()} 开关）。
     * <p>键 = (高度, rgb, alpha)。只合并顶面；墙仍逐列判、逐列发。两遍扫描保证缓冲一次分配。
     */
    private static Mesh buildGreedy(TileSnapshot snapshot, MeshOptions options, BorderHeights borders) {
        final short[] heights = snapshot.heights();
        final int[] colors = snapshot.rgb();
        final byte[] lights = snapshot.light();
        final byte[] states = snapshot.state();
        final boolean lightmap = options.lightMode() == MeshOptions.LightMode.LIGHTMAP;
        final int cell = Math.max(1, options.cell());
        final float yOffset = Float.isFinite(options.yOffset()) ? options.yOffset() : 0f;
        final int skirt = Math.max(0, options.skirtDepth());
        final boolean walls = options.walls();

        final GreedyScratch scratch = GREEDY_SCRATCH.get();
        final int[] alphas = scratch.alphas;
        final boolean[] used = scratch.used;
        final int[] rect = scratch.rect;
        for (int i = 0; i < alphas.length; i++) {
            alphas[i] = states[i] == NONE ? 0xFF : alphaOf(lights, i, lightmap);
        }

        // 第一遍：数（矩形 + 墙）。
        int quads = 0;
        Arrays.fill(used, false);
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                int idx = lz * SIZE + lx;
                if (states[idx] == NONE || used[idx]) {
                    continue;
                }
                greedyRect(states, heights, colors, alphas, used, lx, lz, rect);
                quads++;
                GREEDY_RECTS.incrementAndGet();
                GREEDY_CELLS.addAndGet((long) rect[2] * rect[3]);
                if (walls) {
                    for (int zz = 0; zz < rect[3]; zz++) {
                        for (int xx = 0; xx < rect[2]; xx++) {
                            int ci = (lz + zz) * SIZE + lx + xx;
                            int hc = heights[ci];
                            for (int d = 0; d < 4; d++) {
                                if (!Float.isNaN(wallBottom(states, heights, lx + xx, lz + zz, d, hc, skirt, yOffset, borders))) {
                                    quads++;
                                }
                            }
                        }
                    }
                }
            }
        }
        if (quads == 0) {
            return empty(snapshot);
        }

        MESH_BYTES.addAndGet((long) quads * VERTS_PER_QUAD * VERTEX_BYTES);
        BUILDS.incrementAndGet();
        ByteBuffer out = ByteBuffer.allocate(quads * VERTS_PER_QUAD * VERTEX_BYTES)
                .order(ByteOrder.nativeOrder());

        // 第二遍：写。矩形先于墙，和逐列版保持同样的“顶面在前”顺序。
        Arrays.fill(used, false);
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                int idx = lz * SIZE + lx;
                if (states[idx] == NONE || used[idx]) {
                    continue;
                }
                greedyRect(states, heights, colors, alphas, used, lx, lz, rect);
                int w = rect[2];
                int depth = rect[3];
                float x0 = (float) (((long) snapshot.tx() * SIZE + lx) * cell);
                float z0 = (float) (((long) snapshot.tz() * SIZE + lz) * cell);
                float x1 = (float) (((long) snapshot.tx() * SIZE + lx + w) * cell);
                float z1 = (float) (((long) snapshot.tz() * SIZE + lz + depth) * cell);
                float y = heights[idx] + yOffset;
                int rgb = colors[idx] & 0x00FFFFFF;
                int alpha = alphas[idx];
                put(out, x0, y, z0, rgb, alpha);
                put(out, x0, y, z1, rgb, alpha);
                put(out, x1, y, z1, rgb, alpha);
                put(out, x0, y, z0, rgb, alpha);
                put(out, x1, y, z1, rgb, alpha);
                put(out, x1, y, z0, rgb, alpha);

                if (!walls) {
                    continue;
                }
                for (int zz = 0; zz < depth; zz++) {
                    for (int xx = 0; xx < w; xx++) {
                        int ci = (lz + zz) * SIZE + lx + xx;
                        int h = heights[ci];
                        int crgb = colors[ci] & 0x00FFFFFF;
                        int calpha = alphas[ci];
                        float cx0 = (float) (((long) snapshot.tx() * SIZE + lx + xx) * cell);
                        float cz0 = (float) (((long) snapshot.tz() * SIZE + lz + zz) * cell);
                        float cx1 = cx0 + cell;
                        float cz1 = cz0 + cell;
                        for (int d = 0; d < 4; d++) {
                            float bottom = wallBottom(states, heights, lx + xx, lz + zz, d, h, skirt, yOffset, borders);
                            if (Float.isNaN(bottom)) {
                                continue;
                            }
                            int shaded = shade(crgb, FACE_SHADE[d]);
                            float cy = h + yOffset;
                            switch (d) {
                                case NORTH -> {
                                    put(out, cx0, bottom, cz0, shaded, calpha);
                                    put(out, cx0, cy, cz0, shaded, calpha);
                                    put(out, cx1, cy, cz0, shaded, calpha);
                                    put(out, cx0, bottom, cz0, shaded, calpha);
                                    put(out, cx1, cy, cz0, shaded, calpha);
                                    put(out, cx1, bottom, cz0, shaded, calpha);
                                }
                                case SOUTH -> {
                                    put(out, cx1, bottom, cz1, shaded, calpha);
                                    put(out, cx1, cy, cz1, shaded, calpha);
                                    put(out, cx0, cy, cz1, shaded, calpha);
                                    put(out, cx1, bottom, cz1, shaded, calpha);
                                    put(out, cx0, cy, cz1, shaded, calpha);
                                    put(out, cx0, bottom, cz1, shaded, calpha);
                                }
                                case WEST -> {
                                    put(out, cx0, bottom, cz1, shaded, calpha);
                                    put(out, cx0, cy, cz1, shaded, calpha);
                                    put(out, cx0, cy, cz0, shaded, calpha);
                                    put(out, cx0, bottom, cz1, shaded, calpha);
                                    put(out, cx0, cy, cz0, shaded, calpha);
                                    put(out, cx0, bottom, cz0, shaded, calpha);
                                }
                                default -> {
                                    put(out, cx1, bottom, cz0, shaded, calpha);
                                    put(out, cx1, cy, cz0, shaded, calpha);
                                    put(out, cx1, cy, cz1, shaded, calpha);
                                    put(out, cx1, bottom, cz0, shaded, calpha);
                                    put(out, cx1, cy, cz1, shaded, calpha);
                                    put(out, cx1, bottom, cz1, shaded, calpha);
                                }
                            }
                        }
                    }
                }
            }
        }

        out.flip();
        final float[] b = bounds(heights, states, yOffset, skirt, borders);
        return new Mesh(out, quads * VERTS_PER_QUAD, 0, snapshot.version(), b[0], b[1]);
    }

    /** 从 (lx,lz) 起按“同高/同色/同光”贪心扩张，返回 {lx, lz, 宽, 深}，并在 used 里标记占用。 */
    private static void greedyRect(byte[] states, short[] heights, int[] colors, int[] alphas,
                                   boolean[] used, int lx, int lz, int[] out) {
        int idx = lz * SIZE + lx;
        int h = heights[idx];
        int rgb = colors[idx] & 0x00FFFFFF;
        int alpha = alphas[idx];
        int w = 1;
        while (lx + w < SIZE) {
            int j = idx + w;
            if (used[j] || states[j] == NONE || heights[j] != h
                    || (colors[j] & 0x00FFFFFF) != rgb || alphas[j] != alpha) {
                break;
            }
            w++;
        }
        int depth = 1;
        boolean grow = true;
        while (grow && lz + depth < SIZE) {
            for (int k = 0; k < w; k++) {
                int j = (lz + depth) * SIZE + lx + k;
                if (used[j] || states[j] == NONE || heights[j] != h
                        || (colors[j] & 0x00FFFFFF) != rgb || alphas[j] != alpha) {
                    grow = false;
                    break;
                }
            }
            if (grow) {
                depth++;
            }
        }
        for (int zz = 0; zz < depth; zz++) {
            for (int xx = 0; xx < w; xx++) {
                used[(lz + zz) * SIZE + lx + xx] = true;
            }
        }
        out[0] = lx;
        out[1] = lz;
        out[2] = w;
        out[3] = depth;
    }

    /** 与逐列路径同一口径的顶点 alpha（packed light）。 */
    private static int alphaOf(byte[] lights, int idx, boolean lightmap) {
        return lightmap ? (lights[idx] & 0xFF) : 0xFF;
    }

    private static float wallBottom(byte[] states, short[] heights, int lx, int lz, int d,
                                    int h, int skirtDepth, float yOffset, BorderHeights borders) {
        int nx = lx + DIR_X[d];
        int nz = lz + DIR_Z[d];
        if (nx < 0 || nz < 0 || nx >= SIZE || nz >= SIZE) {
            if (borders == null) {
                return Float.NaN; // 跨 tile 且没人提供邻居：未知，见类注释（不造边裙）
            }
            int borderHeight = borders.heightAt(nx, nz);
            if (borderHeight == BorderHeights.NONE) {
                // 与旧路径 base == Integer.MIN_VALUE → base = h - skirtDepth 同构。
                return skirtDepth <= 0 ? Float.NaN : h - skirtDepth + yOffset;
            }
            return borderHeight >= h ? Float.NaN : borderHeight + yOffset;
        }
        int nidx = nz * SIZE + nx;
        if (states[nidx] == NONE) {
            // 快照内部的 NONE 只是“这一列暂时没数据”，很快就会补上（V4 的跨 tile 插值也会填边）。
            // 若按 border 的 24 格深裙边处理，四个缺失区会围成箱形/十字框（V3），所以内部只下探 2 格；
            // 深裙边只留给快照外、真正没有邻 tile 的边界。
            final int inner = Math.min(skirtDepth, 2);
            if (inner <= 0) {
                return Float.NaN;
            }
            return h - inner + yOffset;
        }
        int nh = heights[nidx];
        if (nh >= h) {
            return Float.NaN;
        }
        return nh + yOffset;
    }

    /** 写一个顶点：3×float + 4×ubyte(native 序)；alpha = packed light 或 255。 */
    private static void put(ByteBuffer out, float x, float y, float z, int rgb, int alpha) {
        out.putFloat(x).putFloat(y).putFloat(z);
        out.put((byte) ((rgb >> 16) & 0xFF))
                .put((byte) ((rgb >> 8) & 0xFF))
                .put((byte) (rgb & 0xFF))
                .put((byte) (alpha & 0xFF));
    }

    /** 侧面亮度：0..255 截断取整，alpha 不参与（光照随列，不随面的明暗变化）。 */
    private static int shade(int rgb, float f) {
        int r = (int) (((rgb >> 16) & 0xFF) * f);
        int g = (int) (((rgb >> 8) & 0xFF) * f);
        int b = (int) ((rgb & 0xFF) * f);
        return (r << 16) | (g << 8) | b;
    }

    /** 快照数组必须齐全且长度正确，否则按空快照处理（不抛 ARRAY_INDEX 出去）。 */
    private static boolean usable(TileSnapshot s) {
        if (s == null) {
            return false;
        }
        short[] h = s.heights();
        int[] c = s.rgb();
        byte[] l = s.light();
        byte[] st = s.state();
        return h != null && c != null && l != null && st != null
                && h.length >= SIZE * SIZE && c.length >= SIZE * SIZE
                && l.length >= SIZE * SIZE && st.length >= SIZE * SIZE;
    }

    /** 空输出：仍带 version，便于执行层按 I4 判断“这块没有东西可画”。 */
    private static Mesh empty(TileSnapshot s) {
        return new Mesh(ByteBuffer.allocateDirect(0).order(ByteOrder.nativeOrder()),
                0, 0, s == null ? 0 : s.version());
    }
}

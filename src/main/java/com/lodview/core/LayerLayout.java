package com.lodview.core;

/**
 * 层表：每一层的“几何粒度”与“覆盖范围”。
 *
 * <p>命名沿用用户口径：<b>L2</b> = 现在这圈 768 格、cell=1 的方形环（与星空圆形区域相接）；
 * <b>L3</b> 及以后才是往外扩的层。本类只声明层与换算，不建 tile、不改半径——
 * 目的是把“多粒度层”这件事先固定成数据，后续接 L3 时不用再改常数。
 *
 * <p>约定：
 * <ul>
 *   <li>{@code cell} = 一个采样格覆盖的方块边长；tile 边长 = {@link #TILE_COLUMNS} × cell。</li>
 *   <li>{@code startBlocks}/{@code endBlocks} = 该层覆盖的半径区间（切比雪夫，格）。</li>
 *   <li>层与层首尾相接：上一层的 endBlocks == 下一层的 startBlocks。</li>
 * </ul>
 */
public final class LayerLayout {

    /** 每 tile 的列数（32×32），与 {@code LodStore.TILE_SIZE} 一致。 */
    public static final int TILE_COLUMNS = 32;

    /** 一层：序号、格边长、覆盖区间（方块）。 */
    public record Layer(int index, int cell, int startBlocks, int endBlocks) {
        /** tile 边长（方块）。 */
        public int tileBlocks() {
            return TILE_COLUMNS * cell;
        }

        /** 这一层的 tile 数（按半径向上取整后的方形环，仅用于容量估算）。 */
        public int tilesPerSide() {
            return Math.max(1, (endBlocks + tileBlocks() - 1) / tileBlocks());
        }
    }

    /**
     * 层表（唯一真相）。每一层的 {@code endBlocks} 必须等于下一层的 {@code startBlocks}，
     * 且必须是该层 tile 边长的整数倍——这两条由 {@code LayerStackCheck} 断言。
     *
     * <p>注意：这里的“覆盖区间”是<b>设计口径</b>。运行时的内洞（L2 让给原版的那一圈）
     * 不等于 {@code startBlocks}：它随视距变化（{@code rd/2} tile），所以
     * {@code LayerPass} 的 skipTiles 必须由调用方显式传入，不能从这里推导。
     */
    private static final Layer[] DECLARED = {
            new Layer(2, 1, 0, 768),
            new Layer(3, 2, 768, 1024),
            new Layer(4, 4, 1024, 2048),
            new Layer(5, 8, 2048, 4096),
            new Layer(6, 16, 4096, 8192),
            new Layer(7, 32, 8192, 16384),
    };

    private LayerLayout() {
    }

    /** 全部声明层（含未启用的占位层）。 */
    public static Layer[] declared() {
        return DECLARED.clone();
    }

    /** 当前实际启用的层（L2）。接 L3 时在这里加，别处不用改。 */
    private static final Layer[] ACTIVE = {DECLARED[0]};

    /** 当前实际启用的层（L2）。返回共享数组，调用方不得修改。 */
    public static Layer[] active() {
        return ACTIVE;
    }

    /** 按格边长找已声明的层；没有则 null。 */
    public static Layer byCell(int cell) {
        for (Layer l : DECLARED) {
            if (l.cell() == cell) {
                return l;
            }
        }
        return null;
    }

    /** 覆盖某个半径（方块）需要哪一层：返回 endBlocks >= blocks 的第一个已声明层。 */
    public static Layer forRadius(int blocks) {
        for (Layer l : DECLARED) {
            if (blocks <= l.endBlocks()) {
                return l;
            }
        }
        return DECLARED[DECLARED.length - 1];
    }

    /**
     * 外层 tile 是否整块落在内层覆盖圆内（切比雪夫近似）。
     *
     * <p>用 tile 的四个角判定，全部满足 {@code |x| <= innerRadius && |z| <= innerRadius} 才算“被包住”。
     * 只包住一部分的 tile 仍然要建——那正是层间过渡带。
     *
     * @param cell        外层格边长
     * @param tx,tz       外层 tile 坐标（tile 单位）
     * @param innerRadius 内层覆盖半径（方块）
     */
    public static boolean coveredByInner(int cell, int tx, int tz, int innerRadius) {
        final int size = TILE_COLUMNS * cell;
        final int x0 = tx * size;
        final int z0 = tz * size;
        final int x1 = x0 + size;
        final int z1 = z0 + size;
        return Math.abs(x0) <= innerRadius && Math.abs(x1) <= innerRadius
                && Math.abs(z0) <= innerRadius && Math.abs(z1) <= innerRadius;
    }

    /** 人类可读的一行（HUD/日志用）。 */
    public static String describe(Layer l) {
        return "L" + l.index() + " cell=" + l.cell() + " " + l.startBlocks() + "-" + l.endBlocks()
                + " (" + l.tileBlocks() + " 格/tile)";
    }

    // ---------------------------------------------------------------- 世界 ↔ 层坐标
    // 下面四个是纯函数：接 L3 时，取数（supplier）、缓存 key、剔除半径都改调它们，
    // 不再各自写 tx*32 / floorDiv(wx,32)。

    /** 该层的 tile 边长（方块）= 32 × cell。 */
    public static int tileBlocks(int cell) {
        return TILE_COLUMNS * Math.max(1, cell);
    }

    /** 世界方块坐标 → 该层的 tile 坐标（向下取整，含负数）。 */
    public static int tileOf(int block, int cell) {
        return Math.floorDiv(block, TILE_COLUMNS * Math.max(1, cell));
    }

    /** 该层某个 tile 的世界起点（方块）。 */
    public static int tileOrigin(int tile, int cell) {
        return tile * TILE_COLUMNS * Math.max(1, cell);
    }

    /**
     * 世界方块坐标 → 该层 tile 内的列索引（0..31）。
     * <p>一个“列”覆盖 {@code cell×cell} 方块，取包含该方块的那一列。
     */
    public static int columnOf(int block, int cell) {
        final int c = Math.max(1, cell);
        return Math.floorMod(Math.floorDiv(block, c), TILE_COLUMNS);
    }

    /** 以方块为单位的层半径（tile 数 × tile 边长）。 */
    public static int blocksOf(int tiles, int cell) {
        return tiles * TILE_COLUMNS * Math.max(1, cell);
    }

}

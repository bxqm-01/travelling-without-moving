package com.lodview.client;

/**
 * 层间边界的**唯一**判据：把"离玩家多远"换算成**世界坐标对齐**的边界线。
 *
 * 旧判据里每一层各自用「离玩家多远」判断，玩家每走 1 格，边界就跟着动 1 格；
 * 而 tile 是 32/128/256 格的方块，于是边界在 tile 内来回扫 → 相邻两层轮流
 * 出现/消失，表现就是「随玩家移动的三角/条带天空缝」。
 *
 * 现在所有层共用同一个方形边界 k：
 *   hi(k) = snapCeil(px + edge_k, q)
 *   lo(k) = snapFloor(px − edge_k, q)
 *   q = max(内层 tile, 外层 tile)   —— 保证两侧 tile 都不会骑在边界上
 *   edge_0 = 768（32 格层 ↔ 128 格层）、edge_1 = 1024（T2 ↔ T3）、edge_2 = 2048（T3 ↔ L4）
 *
 * 归属（互不重叠、拼起来无缝）：
 *   32 格层：整块在方形 0 内
 *   T2    ：整块在方形 1 内、且不在方形 0 内
 *   T3    ：整块在方形 2 内、且不在方形 1 内
 *   L4    ：整块在方形 2 外
 * 玩家移动时整条边界一起跳 128/256/1024 格，相邻两层的交线永远重合。
 */
public final class Boundary {

    /** 32 格层外边界 / 128 格层内边界（格）。 */
    static final int EDGE_L2_T2 = 768;
    /** T2 外边界 / T3 内边界。 */
    static final int EDGE_T2_T3 = 1024;
    /** T3 外边界 / L4 内边界。 */
    static final int EDGE_T3_L4 = 2048;

    private Boundary() {
    }

    /** 向下对齐到 quantum 的整数倍（负数也向 −∞ 取整）。 */
    public static int snapFloor(int worldCoord, int quantum) {
        return Math.floorDiv(worldCoord, quantum) * quantum;
    }

    /** 向上对齐到 quantum 的整数倍（负数也向 +∞ 取整）。 */
    public static int snapCeil(int worldCoord, int quantum) {
        return -Math.floorDiv(-worldCoord, quantum) * quantum;
    }

    /** 边界 k 的玩家距离（格）。 */
    static int edgeBlocks(int k) {
        return k <= 0 ? EDGE_L2_T2 : (k == 1 ? EDGE_T2_T3 : EDGE_T3_L4);
    }

    /** 边界 k 的对齐量子 = 边界两侧较大的 tile 尺寸。 */
    static int quantum(int k) {
        return k <= 0 ? 128 : (k == 1 ? 256 : 1024);
    }

    /** 边界 k 的 + 方向世界坐标（内层 tile 的 world max 不能超过它）。 */
    static int hi(int k, int playerCoord) {
        return snapCeil(playerCoord + edgeBlocks(k), quantum(k));
    }

    /** 边界 k 的 − 方向世界坐标（内层 tile 的 world min 不能小于它）。 */
    static int lo(int k, int playerCoord) {
        return snapFloor(playerCoord - edgeBlocks(k), quantum(k));
    }

    /** 外层 tile 尺寸 → 它内边界的序号（128→0、256→1、1024→2）。 */
    static int innerIndex(int tileSize) {
        return tileSize <= 128 ? 0 : (tileSize <= 256 ? 1 : 2);
    }

    /** 外层 tile 尺寸 → 它外边界的序号（128→1、256→2、1024→3=没有更外层）。 */
    static int outerIndex(int tileSize) {
        return tileSize <= 128 ? 1 : (tileSize <= 256 ? 2 : 3);
    }

    /**
     * 边长 size 的 tile（world min = x0/z0）是否整块落在边界 k 的方形内。
     * 边界量子 ≥ 两侧 tile，所以 tile 只会整块在里或整块在外，不会骑线。
     */
    static boolean insideSquare(int x0, int z0, int size, int k, int px, int pz) {
        return x0 >= lo(k, px) && x0 + size <= hi(k, px)
                && z0 >= lo(k, pz) && z0 + size <= hi(k, pz);
    }
}

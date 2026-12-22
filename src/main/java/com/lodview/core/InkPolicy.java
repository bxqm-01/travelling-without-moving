package com.lodview.core;

/**
 * 墨水式加载（PLAN-3.0 P4 / 阶段 B）的全部纯计算。
 *
 * <p>两件事分开：
 * <ul>
 *   <li>L2 按“环数”走自己的曲线：基准环 {@code max(12, 2*innerTiles)}，上限 23；</li>
 *   <li>L3/L4 按 768→2048 格的曲线给出 cap（tile 数），并且父层铺满才允许子层出现。</li>
 * </ul>
 * 这里只决定“允许扩到哪”，真正的硬上限仍由 TickQuota/WorkBudget 与各层 30s/环的覆盖闸门
 * 决定。关闭开关（{@code -Dlodview.inkoff=true}）时全部返回 1.5.49 的常量。
 */
public final class InkPolicy {

    public static final int L2_BASE_MIN_TILES = 12;
    public static final int L2_MAX_TILES = 23;
    public static final int L3_MAX_TILES = 16;
    public static final int L4_MAX_TILES = 16;
    public static final int GEN_MIN_CHUNKS = 8;
    public static final int GEN_MAX_CHUNKS = 72;
    public static final int ANCHOR_RADIUS_TILES = 4;
    public static final int TELEPORT_JUMP_TILES = 32;
    /** L2 必须铺到 23 环（(23+1)*32=768 格）才允许 L3：否则 672–768 留 96 格空环。 */
    public static final int L3_PARENT_MIN_TILES = 23;
    /** L3 cap 达到 15（(15+1)*64=1024 格）才允许 L4：否则 832–1024 留空环。 */
    public static final int L3_MIN_CAP_FOR_L4 = 15;
    /** L4 cap 达到 15（(15+1)*128=2048 格）才允许 L5：否则 1664–2048 留空环。 */
    public static final int L4_MIN_CAP_FOR_L5 = 15;
    /** 外层扩张曲线的时间缩放：2 = 相同实际驻留按两倍时间计（整体加载更快）。 */
    public static final long FAR_TIME_SCALE = 2L;

    public static final int FAR_MIN_BLOCKS = 768;
    public static final int FAR_MAX_BLOCKS = 2048;

    private InkPolicy() {
    }

    /** 默认开启；{@code -Dlodview.inkoff=true} 回退到 1.5.49 的固定半径行为。 */
    public static boolean enabled() {
        return SwitchTable.ink();
    }

    /** L2 的起步环（tile 数）：视距越大，原版挖空的内圈越大，起步环也相应变大。 */
    public static int l2BaseRing(int innerTiles) {
        return Math.min(L2_MAX_TILES, Math.max(L2_BASE_MIN_TILES, 2 * Math.max(1, innerTiles)));
    }

    /** L2 当前需求半径（tile 数）；off 时恒为 23。 */
    public static int l2DemandTiles(int innerTiles, long dwellTicks, boolean on) {
        if (!on) {
            return L2_MAX_TILES;
        }
        final int base = l2BaseRing(innerTiles);
        return Math.min(L2_MAX_TILES, Math.max(base, SettleCurve.radiusAt(base, L2_MAX_TILES, dwellTicks)));
    }

    /** 外层块的曲线半径（768→2048 格）；L3/L4 共用同一个“驻留刻度”。 */
    public static int farInkBlocks(long dwellTicks) {
        final long scaled = dwellTicks > Long.MAX_VALUE / FAR_TIME_SCALE
                ? Long.MAX_VALUE / FAR_TIME_SCALE : dwellTicks * FAR_TIME_SCALE;
        return SettleCurve.radiusAt(FAR_MIN_BLOCKS, FAR_MAX_BLOCKS, scaled);
    }

    /**
     * L3 的 cap（tile 数）：L2 覆盖边 (l2Demand+1)*32 必须达到 L3 起点 768（即 23 环）才允许；
     * 之后按 768→2048 曲线换算成 L3 tile（64 格/tile），clamp 到 [12, 16]。
     */
    public static int l3CapTiles(long dwellTicks, int l2DemandTiles, boolean on) {
        if (!on) {
            return L3_MAX_TILES;
        }
        if (l2DemandTiles < L3_PARENT_MIN_TILES) {
            return 0;
        }
        final int cap = farInkBlocks(dwellTicks) / 64;
        return Math.min(L3_MAX_TILES, Math.max(12, cap));
    }

    /**
     * L4 的 cap（tile 数）：L3 覆盖边 (l3Cap+1)*64 必须达到 L4 起点 1024（cap 15）才允许；
     * 曲线半径 <1024 格时也不给需求。
     */
    public static int l4CapTiles(long dwellTicks, int l3CapTiles, boolean l3Full, boolean on) {
        if (!on) {
            return L4_MAX_TILES;
        }
        // 必须覆盖到 L4 起点：cap 15 ⇒ (15+1)*64 = 1024 格，不能只看到 cap>0 就解锁。
        if (l3CapTiles < L3_MIN_CAP_FOR_L4) {
            return 0;
        }
        final int blocks = farInkBlocks(dwellTicks);
        if (blocks < 1024) {
            return 0;
        }
        final int cap = blocks / 128;
        return Math.min(L4_MAX_TILES, Math.max(8, cap));
    }

    /**
     * GEN 半径（区块）：按当前<b>实际活跃</b>的 L2/L3 半径算（不是 cap 上限，也不再加提前量），
     * 让队列只补当前真正在画的环带；L3 未激活（{@code l3ActiveTiles<=0}）时只算 L2。
     *
     * <p>公式里的 {@code +1} 是“tile 自身的宽度”那一块（玩家在 tile 内的位置不同，最外 tile
     * 会跨到下一区块），不是额外提前量：L2 tile=32 格=2 区块、L3 tile=64 格=4 区块。
     */
    public static int genChunks(int l2DemandTiles, int l3ActiveTiles) {
        final int l2 = (Math.max(0, l2DemandTiles) + 1) * 2;
        final int l3 = l3ActiveTiles <= 0 ? 0 : (l3ActiveTiles + 1) * 4;
        final int edge = Math.max(l2, l3);
        return Math.max(GEN_MIN_CHUNKS, Math.min(GEN_MAX_CHUNKS, edge));
    }

    /**
     * 单 tick 位移超过 32 tile：传送/大跳/跨维度。只有这种情况才清空墨水驻留并收缩 cap（1.5.87）。
     */
    public static boolean teleportJump(int ptx, int ptz, int prevTx, int prevTz) {
        final int jump = Math.max(Math.abs(ptx - prevTx), Math.abs(ptz - prevTz));
        return jump > TELEPORT_JUMP_TILES;
    }

    /**
     * 玩家离开了当前驻留锚点超过 4 tile：普通移动，只移动锚点，不清 dwell、不收缩 cap（1.5.87）。
     */
    public static boolean leftAnchor(int ptx, int ptz, int anchorTx, int anchorTz) {
        final int cheb = Math.max(Math.abs(ptx - anchorTx), Math.abs(ptz - anchorTz));
        return cheb > ANCHOR_RADIUS_TILES;
    }

    /**
     * 旧口径（保留给测试/兼容）：离开锚点超过 4 tile 或传送都算锚点失效。
     * 运行时请分别用 {@link #teleportJump} 与 {@link #leftAnchor}。
     */
    public static boolean anchorBroke(int ptx, int ptz, int anchorTx, int anchorTz,
                                      int prevTx, int prevTz) {
        return leftAnchor(ptx, ptz, anchorTx, anchorTz) || teleportJump(ptx, ptz, prevTx, prevTz);
    }
}

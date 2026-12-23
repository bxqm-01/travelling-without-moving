package com.lodview.core;

/**
 * 每客户端 tick 的 fill 配额策略（B1）。
 *
 * <p>此前 {@code FILL_BUDGET_TILES + 4 = 10} 是硬编码的：L2 取 {@code 6-2=4}、
 * 每个外层取 {@code drainDirty 1 + fillSome 2 = 3}，双外层时被分配满；
 * 同时 L2 的 {@code drainDirtyTiles} 与 {@code refreshNearest} 根本没记账。
 *
 * <p>这里把口径集中到一处，按<b>实际外层数</b>计算总桶：
 * <ul>
 *   <li>L2：fill {@value #L2_FILL} + drain {@value #L2_DRAIN} + refresh {@value #L2_REFRESH}；</li>
 *   <li>每个外层：drain {@value #OUTER_DRAIN} + fill {@value #OUTER_FILL}；</li>
 *   <li>总数 = L2 份额 + 外层份额 × 外层数。</li>
 * </ul>
 * 只提供数字，不做运行时状态（纯函数，可离线验证）。
 */
public final class TickQuota {

    public static final int L2_FILL = 8;
    public static final int L2_DRAIN = 4;
    public static final int L2_REFRESH = 1;
    public static final int OUTER_FILL = 4;
    public static final int OUTER_DRAIN = 2;
    /** 单个外层每 tick 最多提交的网格构建数（build 总桶额外为其 +1，L2 份额不变）。 */
    public static final int OUTER_BUILD = 2;
    /** 定期复检周期（tick）：每次最多复检 {@value #REFRESH_PER_CALL} 个 tile，且每次复检计 1 个 fill 配额。 */
    public static final int REFRESH_PERIOD = 10;
    public static final int REFRESH_PER_CALL = 1;
    /** 每 tick 从磁盘缓存队列取回的 tile 上限（批量 merge 已降本，适当提速）。 */
    public static final int CACHE_DRAIN = 16;
    /** 每 tick 预热的缓存请求上限。 */
    public static final int CACHE_PREHEAT = 24;

    private TickQuota() {
    }

    /** 本 tick 的 fill 总桶大小；{@code outerCount} 为外层数量（≥0）。 */
    public static int fillTotal(int outerCount) {
        final int outer = Math.max(0, outerCount);
        return L2_FILL + L2_DRAIN + L2_REFRESH + outer * (OUTER_FILL + OUTER_DRAIN);
    }

    /** F8 加载加速：只放宽每秒工作量，所有硬上限（半径/缓存/内存）仍由别处控制。 */
    public static int scale(int base, boolean fast) {
        return fast ? base * 2 : base;
    }

    /** 本 tick 的 fill 总桶大小；{@code fast} 为 F8 加载加速。 */
    public static int fillTotal(int outerCount, boolean fast) {
        return scale(fillTotal(outerCount), fast);
    }

    /** L2 本 tick 可用的 fill 配额（不包含外层份额）。 */
    public static int l2Share() {
        return L2_FILL + L2_DRAIN + L2_REFRESH;
    }

    /** 单个外层本 tick 可用的 fill 配额。 */
    public static int outerShare() {
        return OUTER_FILL + OUTER_DRAIN;
    }
}

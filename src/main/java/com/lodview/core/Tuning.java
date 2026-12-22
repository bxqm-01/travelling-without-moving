package com.lodview.core;

/**
 * 运行时数值常量的唯一来源。
 *
 * <p>策略规则（半径/配额/层表）仍由 {@code LayerPlan}、{@code TickQuota}、{@code InkPolicy} 持有；
 * 这里只放跨模块共用、与具体策略无关的工程常量，禁止再在各层里散写同一数字。
 */
public final class Tuning {

    private Tuning() {
    }

    /** INTERP 扩散轮数（L2/外层共用）。 */
    public static final int INTERP_PASSES = 3;
    /** 每 tick 上传预算（字节）；队首允许超发一次。 */
    public static final long UPLOAD_BUDGET_BYTES = 2L * 1024 * 1024;
    /** 背压：在途构建/待上传上限。 */
    public static final int MAX_INFLIGHT_BUILDS = 16;
    public static final int MAX_PENDING_UPLOADS = 32;
    /** 每 tick 构建扫描候选上限（正常 / 对账开启时）。 */
    public static final int SCAN_BUDGET_TILES = 512;
    public static final int SCAN_BUDGET_TILES_RECONCILE = 64;
    /** 被原版覆盖后先等待的 tick 数（Sodium 异步重建宽限）。 */
    public static final int CARVE_GRACE_TICKS = 40;
    /** L2 半径上限（tile）；23×32=736，tile 23 覆盖到 768 与 L3 起点对齐。 */
    public static final int L2_MAX_RADIUS_TILES = 23;
    /** 每 tick 淘汰上限。 */
    public static final int MAX_EVICT_PER_TICK = 256;
    /** 外层脏队列容量与低频对账周期。 */
    public static final int OUTER_DIRTY_CAP = 512;
    public static final int OUTER_REPAIR_PERIOD_TICKS = 600;
    /** 交接式延迟卸载：首次越界后最少等多少 tick；等不到替代层最多等多少 tick 后强删（防内存只增）。 */
    public static final int HANDOFF_GRACE_TICKS = 80;
    public static final int HANDOFF_MAX_WAIT_TICKS = 400;
    /** 单 tick 玩家水平位移超过这个方块数就视为传送/跨维度：清空全部 LOD 数据与驻留。 */
    public static final int TELEPORT_JUMP_BLOCKS = 64;
    /** 强制让位（真实地形覆盖）通道单次扫描最多删除的 tile 数，避免批量 GL 删除卡帧。 */
    public static final int MAX_FORCE_CARVE_PER_RUN = 64;
    /** 外层覆盖率生长：阈值与最小间隔（tick）。 */
    public static final int GROW_COVERAGE_PERCENT = 95;
    public static final int GROW_INTERVAL_TICKS = 600;
    /** 磁盘缓存：每 tick 写回上限、预热背压阈值。 */
    public static final int CACHE_SAVES_PER_TICK = 8;
    public static final int CACHE_PREHEAT_BACKPRESSURE = 512;
}

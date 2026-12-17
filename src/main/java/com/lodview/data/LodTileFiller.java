package com.lodview.data;

import java.util.Arrays;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Objects;
import java.util.Set;

import com.lodview.core.ColumnView;
import com.lodview.core.LodStore;
import com.lodview.core.State;
import com.lodview.core.TileKey;
import com.lodview.store.MapLodStore;

/**
 * 把一个 tile（32×32 列）从 {@link ColumnSupplier} 取齐并写进 {@link LodStore}；缺列用邻列平均补 {@link State#INTERP}。
 *
 * <p>规则（对应 PLAN 第 3 节状态机）：
 * <ol>
 *   <li>supplier 有数据 → 原样写入，状态保留 supplier 给的（REGION/GEN2/GEN/LIVE…）；</li>
 *   <li>supplier 无数据（NONE）→ 看上下左右四邻居，<b>≥2 个 present</b> 才取它们的 height/rgb/light
 *       按通道平均写入，状态 {@link State#INTERP}；否则该列保持 NONE（不写库）；</li>
 *   <li>补洞判定以本 tile 的本地 32×32 数组为主；**边缘列会向 store 借界外邻居**
 *       （见 {@code neighborColumn}）——这是刻意的：不借的话，邻 tile 会把这圈当成洞，
 *       在交界处画一圈裙边，视觉上就是竖缝/十字框；代价是边缘列多一次加锁读；</li>
 *   <li>对所有列都 NONE 的坐标<b>不写库</b>：写入 (0,0,NONE) 只会建出空 tile，且会擦掉更好的旧数据。</li>
 * </ol>
 *
 * <p><b>interpPasses 语义（重要）</b>：单遍规则下 4×4 的洞只有 4 个角列满足“≥2 个 present 邻居”，
 * 中间 12 列四邻全 NONE，永远补不出来 —— 这是规则本身决定的，不是实现缺陷。
 * 需要“洞被完全填满”时把 {@code interpPasses} 调到 ≥3（每遍基于上一遍已补的列继续扩散），
 * 代价是“孤立单列（四邻全 NONE）”也会在第二遍被补掉，与“孤立列保持 NONE”互斥。
 * 默认 {@code 1} = 严格按任务书/PLAN 单遍语义。
 *
 * <p><b>线程约束</b>：实例持有复用的 32×32 临时数组，非线程安全、非可重入（监听器里回调本实例会串数据）。
 * 每个填充线程各自持有一个实例。
 */
public final class LodTileFiller {

    private static final int SIZE = LodStore.TILE_SIZE;
    private static final int COLUMNS = SIZE * SIZE;
    private static final byte NONE = (byte) State.NONE.ordinal();

    private static final int[] DIR_X = {0, 0, -1, 1};
    private static final int[] DIR_Z = {-1, 1, 0, 0};

    private final MapLodStore store;
    private final ColumnSupplier supplier;
    private final int interpPasses;
    /** 每列覆盖的方块边长与 tile 方块边长，取自 store（cell=1 时与原行为一致）。 */
    private final int cell;
    private final int tileBlocks;
    /** tile 状态位：一个 tile 只留一条记录，取代原来 filled/covered 两个集合。 */
    private static final int FILLED = 1;
    private static final int COVERED = 2;
    /** 没数据的 tile 隔多久重试（tick）：给 region 落盘/GEN 到达留时间。 */
    private static final int EMPTY_RETRY_TICKS = 60;
    /** 坏数据/异常的重试间隔：比空数据更保守，避免反复撞同一块坏数据。 */
    private static final int ERROR_RETRY_TICKS = 200;
    /** 部分填充（有数据但没铺满）的重试间隔：不标 FILLED，长退避等新数据。 */
    private static final int PARTIAL_RETRY_TICKS = 200;

    /** per-tile 记录（与 RebuildGate 共享同一张表）。 */
    private final com.lodview.core.RecordStore records;

    // 本地缓冲：一次 fillTile 内复用，避免每 tile 分配 3 个 1024 元素数组
    private final short[] heights = new short[COLUMNS];
    private final int[] rgbs = new int[COLUMNS];
    private final byte[] lights = new byte[COLUMNS];
    private final byte[] states = new byte[COLUMNS];
    // INTERP 候选（先判定完一遍再统一写，避免本遍结果影响本遍判定）
    private final int[] pendingIdx = new int[COLUMNS];
    private final int[] pendingHeight = new int[COLUMNS];
    private final int[] pendingRgb = new int[COLUMNS];
    private final int[] pendingLight = new int[COLUMNS];
    /** U5：每行批量取列的结果，复用避免每列一份视图对象；每次 fillTile 覆盖全部 32 槽。 */
    private final ColumnView[] rowViews = new ColumnView[SIZE];

    /** 单遍补洞（保守默认）；需要“洞全填满”时用三参构造传 3。 */
    public LodTileFiller(LodStore store, ColumnSupplier supplier) {
        this(store, supplier, 1);
    }

    /**
     * @param interpPasses 补洞最多迭代几遍；{@code 1} = 单遍，{@code >=3} 可把 4×4 的洞填满（见类注释）
     */
    public LodTileFiller(LodStore store, ColumnSupplier supplier, int interpPasses) {
        this(store, supplier, interpPasses, new com.lodview.core.RecordStore());
    }

    /**
     * @param records 与 {@code RebuildGate} 共用的 per-tile 记录表；传同一个实例才能让
     *                “已填/已建/失败”三种记忆落在一条记录上。
     */
    public LodTileFiller(LodStore store, ColumnSupplier supplier, int interpPasses,
                         com.lodview.core.RecordStore records) {
        this.records = Objects.requireNonNull(records, "records");
        this.store = requireWritable(store);
        this.supplier = Objects.requireNonNull(supplier, "supplier");
        this.cell = this.store.cell();
        this.tileBlocks = this.store.tileBlocks();
        if (interpPasses < 1) {
            throw new IllegalArgumentException("interpPasses 必须 >= 1，实际 " + interpPasses);
        }
        this.interpPasses = interpPasses;
    }

    /**
     * 写入只能走 {@link MapLodStore#setColumn}：{@code core.LodStore} 接口本身没有写入口
     * （PLAN 允许状态只由 store 写，但没给 writer 接口）。这里做一次显式收窄，
     * 非可写实现直接拒绝，而不是静默丢弃数据。
     */
    private static MapLodStore requireWritable(LodStore store) {
        Objects.requireNonNull(store, "store");
        if (store instanceof MapLodStore writable) {
            return writable;
        }
        throw new IllegalArgumentException("LodTileFiller 需要可写的 MapLodStore"
                + "（core.LodStore 没有 setColumn），实际 " + store.getClass().getName());
    }

    /**
     * 填一个 tile。
     *
     * @return 实际写入 store 的列数（supplier 命中的 present 列 + 补出来的 INTERP 列）
     */
    public int fillTile(int tx, int tz) {
        return fillTile(tx, tz, 0);
    }

    /**
     * 填一个 tile（带当前 tick，部分填充时据此设长退避）。
     */
    public int fillTile(int tx, int tz, int nowTick) {
        final int baseX = tx * tileBlocks;
        final int baseZ = tz * tileBlocks;
        final long tk = key(tx, tz);

        // 真实数据已铺满：任何更低来源都改进不了它，直接记“已覆盖”并返回。
        // 这是“已加载区域不反复重读、预算花在没数据的地方”的第一道闸。
        if (store.isCovered(tx, tz)) {
            records.orFillState(tk, COVERED | FILLED);
            return 0;
        }

        Arrays.fill(states, NONE);
        int written = 0;

        // 第一遍：supplier 有数据的列直接落库，同时在本地数组里留下“谁 present”
        for (int lz = 0; lz < SIZE; lz++) {
            final int wz = baseZ + lz * cell;
            supplier.columnRow(baseX, wz, cell, SIZE, rowViews);
            for (int lx = 0; lx < SIZE; lx++) {
                final ColumnView view = rowViews[lx];
                if (view == null || !view.present()) {
                    continue;
                }
                final int idx = lz * SIZE + lx;
                states[idx] = (byte) view.state().ordinal();
                heights[idx] = (short) view.height();
                rgbs[idx] = view.rgb();
                lights[idx] = (byte) (view.light() & 0xFF);
            }
        }

        // U3：不再逐列 setColumn（每列一次加锁 + floorDiv/floorMod）。本地数组全部算完后再整块写入。
        // 补洞：每遍只根据上一遍结束时本地数组的状态判定，本遍候选统一在遍末写入
        for (int pass = 0; pass < interpPasses; pass++) {
            int pending = 0;
            for (int lz = 0; lz < SIZE; lz++) {
                for (int lx = 0; lx < SIZE; lx++) {
                    final int idx = lz * SIZE + lx;
                    if (states[idx] != NONE) {
                        continue;
                    }
                    int n = 0;
                    int sumHeight = 0;
                    int sumR = 0;
                    int sumG = 0;
                    int sumB = 0;
                    int sumBlock = 0;
                    int sumSky = 0;
                    for (int dir = 0; dir < DIR_X.length; dir++) {
                        final int nx = lx + DIR_X[dir];
                        final int nz = lz + DIR_Z[dir];
                        if (nx < 0 || nz < 0 || nx >= SIZE || nz >= SIZE) {
                            // 跨 tile 借邻居：边列不再一律 NONE（否则邻 tile 会把它当空洞画裙边）。
                            final ColumnView adj = store.column(baseX + nx * cell, baseZ + nz * cell);
                            if (adj == null || !adj.present()) {
                                continue;
                            }
                            n++;
                            sumHeight += adj.height();
                            final int rgb = adj.rgb();
                            sumR += (rgb >>> 16) & 0xFF;
                            sumG += (rgb >>> 8) & 0xFF;
                            sumB += rgb & 0xFF;
                            final int light = adj.light() & 0xFF;
                            sumBlock += (light >>> 4) & 0x0F;
                            sumSky += light & 0x0F;
                            continue;
                        }
                        final int nidx = nz * SIZE + nx;
                        if (states[nidx] == NONE) {
                            continue;
                        }
                        n++;
                        sumHeight += heights[nidx];
                        final int rgb = rgbs[nidx];
                        sumR += (rgb >>> 16) & 0xFF;
                        sumG += (rgb >>> 8) & 0xFF;
                        sumB += rgb & 0xFF;
                        final int light = lights[nidx] & 0xFF;
                        sumBlock += (light >>> 4) & 0x0F;
                        sumSky += light & 0x0F;
                    }
                    if (n < 2) {
                        continue; // 邻居不足：保持 NONE，不写库
                    }
                    pendingIdx[pending] = idx;
                    pendingHeight[pending] = roundDiv(sumHeight, n);
                    pendingRgb[pending] = (roundDiv(sumR, n) << 16) | (roundDiv(sumG, n) << 8) | roundDiv(sumB, n);
                    // 打包光照按通道（block 高 4 位、sky 低 4 位）分别取邻居均值，再拼回 0..255。
                    pendingLight[pending] = ((roundDiv(sumBlock, n) & 0x0F) << 4) | (roundDiv(sumSky, n) & 0x0F);
                    pending++;
                }
            }
            if (pending == 0) {
                break;
            }
            for (int i = 0; i < pending; i++) {
                final int idx = pendingIdx[i];
                final int height = pendingHeight[i];
                final int rgb = pendingRgb[i];
                final int light = pendingLight[i];
                states[idx] = (byte) State.INTERP.ordinal();
                heights[idx] = (short) height;
                rgbs[idx] = rgb;
                lights[idx] = (byte) light;
            }
        }

        // 一次锁整块写回：只写 states != NONE 的列，返回真正变化的列数（与逐列语义一致）。
        written = store.setTileColumns(tx, tz, heights, rgbs, lights, states);

        // 完成判定不能用 written：written 只统计“值发生变化”的列，部分填充也会 >0。
        // 只有真正铺满 1024 列才算完成；部分填充设长退避等新数据；一列都没有交给 fillSome 的退避。
        final int after = store.columnsWithData(tx, tz);
        if (after >= COLUMNS) {
            records.orFillState(tk, FILLED);
            records.setRetryAt(tk, 0);
        } else if (after > 0) {
            records.setRetryAt(tk, nowTick + PARTIAL_RETRY_TICKS);
        }
        return written;
    }

    /**
     * 由近到远补若干 tile：按到中心 tile 的 Chebyshev 距离成环推进，
     * 最多填 {@code budgetTiles} 个<b>本实例尚未填过</b>的 tile，半径外的 tile 不碰。
     *
     * <p>同一圈内按 dz 外层、dx 内层的顺序（与旧 {@code LodGenQueue.refill} 同风格），
     * 顺序稳定、可测。tile 在填充<b>之前</b>就记入已填集合：即使 {@code fillTile} 抛异常，
     * 该 tile 也不会被反复重试（缺口留给下一轮真实数据或 INTERP）。
     *
     * @return 实际填了的 tile 数（受 budget 与半径共同限制）
     */
    public int fillSome(int centerTX, int centerTZ, int radiusTiles, int budgetTiles, int skipRadiusTiles, int nowTick) {
        return fillSome(centerTX, centerTZ, radiusTiles, budgetTiles, skipRadiusTiles, nowTick, false);
    }

    /**
     * @param squareSkip true = 内圈按 Chebyshev 方形跳过（外层 L3+ 的带是方形环带）；
     *                   false = 圆形跳过（L2 的圆形内圈由原版覆盖）
     */
    public int fillSome(int centerTX, int centerTZ, int radiusTiles, int budgetTiles, int skipRadiusTiles,
                        int nowTick, boolean squareSkip) {
        if (radiusTiles < 0 || budgetTiles <= 0) {
            return 0;
        }
        final long skip2 = (long) skipRadiusTiles * skipRadiusTiles;
        // 扫描上限：覆盖区/无数据区都不产出，不能无限扫完整圈。
        final int maxAttempts = Math.max(budgetTiles * 8, 16);
        int produced = 0;
        int attempts = 0;
        final int startRing = Math.min(Math.max(skipRadiusTiles, 0), radiusTiles);
        final int span = radiusTiles - startRing + 1;
        // 起点随 tick 轮转：否则每 tick 都从同一条边的同一批 tile 开始，
        // 它们退避到期后又占满预算，后面的 tile（可能有数据）永远轮不到 —— L3 就是这样被饿死的。
        final int ringPhase = (int) Math.floorMod(nowTick, Math.max(1, span));
        for (int ri = 0; ri < span && produced < budgetTiles; ri++) {
            final int ring = startRing + (ri + ringPhase) % span;
            final int side = 2 * ring + 1;
            final int dzPhase = (int) Math.floorMod(nowTick * 7L + ri * 13L, side);
            for (int di = 0; di < side && produced < budgetTiles; di++) {
                final int dz = -ring + (di + dzPhase) % side;
                for (int dx = -ring; dx <= ring && produced < budgetTiles; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue; // 只走当前这一圈，避免重复
                    }
                    final int tx = centerTX + dx;
                    final int tz = centerTZ + dz;
                    if (skip2 > 0 && (squareSkip
                            ? Math.max(Math.abs(dx), Math.abs(dz)) < skipRadiusTiles
                            : (long) dx * dx + (long) dz * dz < skip2)) {
                        // 内圈由原版自己画（圆形覆盖）：不采样、不建网格，省 fill 与内存。
                        continue;
                    }
                    final long k = key(tx, tz);
                    final int st = records.fillState(k);
                    if ((st & COVERED) != 0) {
                        continue; // 全是 LIVE/REGION，谁也改进不了它
                    }
                    if ((st & FILLED) != 0) {
                        continue; // 已经填过；新数据由 chunkLoaded/region 回调 forget 后再来
                    }
                    final int retryAt = records.retryAt(k);
                    if (retryAt != 0 && nowTick < retryAt) {
                        continue; // 退避中：等数据到达或时间到再试
                    }
                    if (++attempts > maxAttempts) {
                        return produced;
                    }
                    try {
                        final int w = fillTile(tx, tz, nowTick);
                        final int cols = store.columnsWithData(tx, tz);
                        if (cols >= COLUMNS) {
                            records.orFillState(k, FILLED);
                            records.setRetryAt(k, 0);
                            produced++;
                        } else if (cols > 0) {
                            // 部分填充：不标 FILLED，仍消耗预算（别让它白占扫描循环），长退避后再试。
                            records.setRetryAt(k, nowTick + PARTIAL_RETRY_TICKS);
                            produced++;
                        } else {
                            // 没数据（region 未写盘 / GEN 还没到）：不标 FILLED，退避后再试。
                            records.setRetryAt(k, nowTick + EMPTY_RETRY_TICKS);
                        }
                    } catch (RuntimeException ex) {
                        // 单个 tile 坏数据不该关掉整个模组：清标记 + 退避重试。
                        records.clearFill(k);
                        records.setRetryAt(k, nowTick + ERROR_RETRY_TICKS);
                    }
                }
            }
        }
        return produced;
    }

    /** 诊断用：该 tile 是否被本实例填过（排查“不加载”时用）。 */
    public boolean isFilled(int tx, int tz) {
        return (records.fillState(key(tx, tz)) & FILLED) != 0;
    }

    /** 对账用：填充位（0 = 没填过）。 */
    public int fillStateAt(int tx, int tz) {
        return records.fillState(key(tx, tz));
    }

    /** 对账用：该 tile 的退避到期 tick（0 = 立即可试）。 */
    public int retryAt(int tx, int tz) {
        return records.retryAt(key(tx, tz));
    }

    /** 与淘汰配对：tile 被丢弃后必须忘掉“已填”标记，否则飞回来再也不会重填（V6）。 */
    public void forget(int tx, int tz) {
        records.clearFill(key(tx, tz));
    }

    /** 诊断用：本实例累计填过的 tile 数（HUD/排查；零运行成本，勿删）。 */
    public int filledTiles() {
        return records.fillCount();
    }

    /**
     * 卸载要清的 tile 全集：已填充/已覆盖但可能还没建过 VBO 的 tile 不在
     * {@code LodRuntime.builtVersion} 里，只按后者淘汰会让状态表只增不减（tile 泄漏）。
     */
    public Set<Long> trackedTiles() {
        return records.trackedFill();
    }

    /** 四舍五入的整数除法（height/gain 都用它，避免通道间串色、避免向下取整偏一）。 */
    private static int roundDiv(int sum, int n) {
        return (sum + n / 2) / n;
    }

    private static long key(int tx, int tz) {
        return TileKey.of(tx, tz);
    }
}

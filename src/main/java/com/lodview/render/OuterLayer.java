package com.lodview.render;

import com.lodview.pipeline.BorderHeights;
import com.lodview.core.ColumnView;
import com.lodview.core.FrustumInfo;
import com.lodview.core.InkPolicy;
import com.lodview.core.LayerLayout;
import com.lodview.core.LayerPlan;
import com.lodview.core.Mesh;
import com.lodview.core.RebuildGate;
import com.lodview.core.State;
import com.lodview.core.TileEvictor;
import com.lodview.core.TileKey;
import com.lodview.core.TilePolicy;
import com.lodview.core.TileSnapshot;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodLayer;
import com.lodview.data.LodTileFiller;
import com.lodview.pipeline.ColumnPipeline;
import com.lodview.core.MeshOptions;
import net.minecraft.client.Minecraft;

/**
 * L3：cell=2（一个采样格 = 2 方块，tile = 64 方块），覆盖 768–1024 格。
 *
 * <p>它不是第二套管线：数据、填充、网格、槽池都复用 L2 的同一批类，
 * 只是各自持有一份实例（不同粒度、不同半径）。这样两层的行为不会漂移。
 */
final class OuterLayer {

    private final LodLayer layer;
    private final LayerPump pump;
    private final GlRenderBackend backend;
    private final RebuildGate gate;
    /** worker 抛异常/空网格时只记一次日志。 */
    private final java.util.Set<Long> buildFailLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 同样的 tile 上传失败只记一次日志（1.5.46 起外层也纳上传预算与失败日志）。 */
    private final java.util.Set<Long> uploadFailLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 每 200 tick 汇总一次的扫描计数，用来判断 L3 卡在哪一步。 */
    private int scanNoVer;
    private int scanBuilt;
    private int scanCand;
    private int scanNoSnap;
    private int scanEmpty;
    private int scanUpFail;
    private final com.lodview.data.ColumnSupplier supplier;
    private com.lodview.core.MistField mist;
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("TravellingWithoutMoving");
    private final LayerLayout.Layer layout;

    /** 本层 tile 边长（方块）。 */
    private final int tileBlocks;
    /** 外圈半径（tile 数）。 */
    private final int maxRadiusTiles;
    private volatile int radiusTiles;
    /** 阶段 B：墨水式加载开/关与当前 cap（tile 半径）；关时 cap 恒为 maxRadiusTiles。 */
    private boolean inkOn;
    private int inkCapTiles;
    private int nextGrowTick;
    private int coverPct;
    /** 内圈让位半径（tile 数）：这些 tile 由 L2 画。 */
    private final int skipTiles;
    private int ticks;
    /** GEN/region/方块事件到达时要重读的 tile（按本层 tile 对齐，去重）。 */
    private final DirtyQueue dirty = new DirtyQueue(com.lodview.core.Tuning.OUTER_DIRTY_CAP);
    /** 上一 tick 的玩家 tile，用来在回调线程判定“这个 tile 是不是 L3 区的”。 */
    private volatile int playerTileX;
    private volatile int playerTileZ;
    /** C3 对账差异（只统计，不动作）：fill/build/evict。 */
    private volatile int recFill;
    private volatile int recBuild;
    private volatile int recEvict;
    private int evictPhase;
    private int evictCtx = Integer.MIN_VALUE;
    private int evictCtz = Integer.MIN_VALUE;
    private int evictRadius = -1;
    private final java.util.LinkedHashSet<Long> evictPending = new java.util.LinkedHashSet<>();
    private final java.util.ArrayList<Long> evictSort = new java.util.ArrayList<>();
    /** 交接式延迟卸载：首次越界的 tick；等待替代层就绪，最多等 HANDOFF_MAX_WAIT_TICKS 后强删防泄漏。 */
    private final java.util.Map<Long, Integer> evictSeen = new java.util.HashMap<>();
    private final java.util.LinkedHashSet<Long> evictDeferred = new java.util.LinkedHashSet<>();
    private Handoff handoff;

    /** 外层淘汰前的替代层就绪回调（由 LayerStack 下发）。 */
    interface Handoff {
        boolean replacementReady(int sourceIndex, int tx, int tz, int sourceTileBlocks, int px, int pz);
        /** 该 tile 是否真的落在某个更近的替代层覆盖区间内（最外层外沿返回 false）。 */
        boolean hasReplacement(int sourceIndex, int tx, int tz, int sourceTileBlocks, int px, int pz);
    }

    void setHandoff(Handoff h) {
        this.handoff = h;
    }
    /** 唯一删除路径的落点：与 L2 共用 TileEvictor 的清理语义。 */
    private final TileEvictor.Sink evictSink = new TileEvictor.Sink() {
        @Override
        public void forgetRecord(long key) {
            gate.forget(key);
            gate.removeRecord(key);
            buildFailLogged.remove(key);
        }

        @Override
        public void disposeMesh(int tx, int tz) {
            backend.dispose(tx, tz);
        }

        @Override
        public void dropData(int tx, int tz) {
            com.lodview.client.LodCacheStore.release(cell(), tx, tz);
            layer.store().removeTile(tx, tz);
            if (mist != null) {
                mist.tileUnloaded(tx, tz, tileBlocks);
            }
        }

        @Override
        public void forgetFill(int tx, int tz) {
            layer.filler().forget(tx, tz);
        }
    };

    OuterLayer(LayerLayout.Layer layout, int skipTiles, ColumnSupplier supplier) {
        this.layout = layout;
        final int maxRadius = LayerPlan.radiusTiles(layout);
        this.layer = new LodLayer(layout, supplier, 3, maxRadius);
        this.pump = new LayerPump("TWM-mesh-l" + layout.index());
        this.tileBlocks = layout.tileBlocks();
        this.maxRadiusTiles = maxRadius;
        this.skipTiles = Math.max(1, skipTiles);
        this.inkOn = InkPolicy.enabled();
        this.inkCapTiles = this.inkOn && layout.index() < 5 ? 0 : maxRadiusTiles;
        // P2“先窄后宽”：L3（有 GEN 数据源）先只画到 896（14 tile），覆盖率达 95% 再扩到 1024。
        // 一步到 1024 会让最外圈长时间半空，观感是“整片缺一块”；先连上再推远更接近“墨迹扩散”。
        // L4+ 只有 region 数据，未探索区本来为空，覆盖率不可能到 95%：直接从满半径起步，
        // 否则 1792–2048 这段即使 region 里有数据也永远不显示（1.5.29）。
        // 阶段 B（墨水式加载）：开了以后所有外层都从 skipTiles 起步，由 InkPolicy 的 cap 逐环放行。
        this.radiusTiles = initialRadius();
        this.nextGrowTick = com.lodview.core.Tuning.GROW_INTERVAL_TICKS;
        this.backend = new GlRenderBackend(tileBlocks);
        this.gate = new RebuildGate(layer.records());
        this.supplier = supplier;
    }

    int index() {
        return layout.index();
    }

    void setMist(com.lodview.core.MistField field) {
        this.mist = field;
        backend.setMist(field);
    }

    int cell() {
        return layout.cell();
    }

    int inkCapTiles() {
        return inkCapTiles;
    }

    /** 是否已经长到本层最大半径（父层“铺满”判据用）。 */
    boolean isFull() {
        return inkOn ? (radiusTiles >= maxRadiusTiles && inkCapTiles >= maxRadiusTiles)
                : radiusTiles >= maxRadiusTiles;
    }

    /** 阶段 B：每 tick 由 LodRuntime 按 InkPolicy 下发本层 cap；off 时恒为满半径。 */
    void setInk(boolean on, int l3CapTiles, int l4CapTiles, boolean l4Full) {
        this.inkOn = on;
        int cap = maxRadiusTiles;
        if (on) {
            if (layout.index() == 3) {
                cap = l3CapTiles;
                // L3 起步半径=skipTiles(12)，cap 增长时同步抬升 radius：
                // 否则 95%×600tick 生长闸门会把 L3 卡在 12..15 环，而 L4 的父层判据
                // 看 isFull（cap 已满 16）提前解锁，造成 832–1024 的空环。
                if (cap > radiusTiles) {
                    radiusTiles = Math.min(maxRadiusTiles, cap);
                }
            } else if (layout.index() == 4) {
                cap = l4CapTiles;
            } else if (layout.index() >= 5) {
                // L5–L7 是 region-only：没有覆盖率闸门，但要等父层（L4）解锁后才出现。
                // 注意 L4 的 isFull 在墨水式下由 cap 决定，不能再用 radiusTiles（恒为满半径）。
                cap = l4Full ? maxRadiusTiles : 0;
            }
        }
        this.inkCapTiles = Math.max(0, Math.min(maxRadiusTiles, cap));
    }

    /** 锚点失联（久飞/传送）时回到初始环；数据由调用方按需清理。 */
    void resetInk() {
        radiusTiles = initialRadius();
        inkCapTiles = inkOn ? 0 : maxRadiusTiles;
        nextGrowTick = ticks + com.lodview.core.Tuning.GROW_INTERVAL_TICKS;
        coverPct = 0;
    }

    private int initialRadius() {
        if (inkOn) {
            if (layout.cell() >= 4) {
                // region-only 层（L4 起）数据覆盖率天然不足 95%，不参与 95% 生长闸门；
                // 用满半径，由 inkCapTiles 控制何时开始显示/填充。
                return maxRadiusTiles;
            }
            return Math.max(1, skipTiles);
        }
        return layout.cell() >= 4 ? maxRadiusTiles : Math.min(maxRadiusTiles, 14);
    }

    /** 当前“需求半径”：墨水式下不超过 cap；cap < skipTiles 表示本层暂不需要数据。 */
    private int demandRadius() {
        if (!inkOn) {
            return radiusTiles;
        }
        return Math.min(radiusTiles, Math.max(0, inkCapTiles));
    }

    int startBlocks() {
        return layout.startBlocks();
    }

    int endBlocks() {
        return layout.endBlocks();
    }

    int tileBlocks() {
        return tileBlocks;
    }

    /** 该 tile 已有网格且不是过期版本（交接判定：替代层必须真的画得出来）。 */
    boolean tileReady(int tx, int tz) {
        final long key = TileKey.of(tx, tz);
        final int version = layer.store().version(tx, tz);
        return version >= 0 && gate.hasBuilt(key) && !gate.stale(key, version);
    }

    int tiles() {
        return backend.tileCount();
    }

    int filled() {
        // D：fill= 的口径是“有数据的 tile 数”，不是追踪集大小（两者在事件丢失/部分填充时不一致）。
        return layer.store().tilesWithData();
    }

    /** 当前半径环带里“完整列”的百分比（0–100）。按 tile 计数，不用 version（会漏半空 tile）。 */
    private int computeCoverage(int ctx, int ctz) {
        final int dr = inkOn ? Math.min(radiusTiles, inkCapTiles) : radiusTiles;
        if (dr < skipTiles) {
            return 0;
        }
        int total = 0;
        int full = 0;
        for (int ring = skipTiles; ring <= dr; ring++) {
            for (int dz = -ring; dz <= ring; dz++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue;
                    }
                    total++;
                    final int tx = ctx + dx;
                    final int tz = ctz + dz;
                    if (layer.store().columnsWithData(tx, tz) >= 1024) {
                        full++;
                    }
                }
            }
        }
        return total == 0 ? 100 : full * 100 / total;
    }

    int radiusNow() {
        return radiusTiles;
    }

    /** GEN 队列需要的本层活跃半径（tile）；被 cap/父层挡住时返回 0，不参与生成半径计算。 */
    int genDemandTiles() {
        final int dr = demandRadius();
        return dr >= skipTiles ? dr : 0;
    }

    int coverPct() {
        return coverPct;
    }

    /**
     * 区块卸载：本层里覆盖该区块的 tile 的 LIVE 列不可信（可能被挖/建），必须降级 NONE 并重读。
     *
     * <p>此前只降级 L2，L3 里的 LIVE 列会永久压住 region/GEN —— 表现为“走远再回来，地形还是错的”。
     */
    void onChunkUnloaded(int cx, int cz) {
        final int tb = layer.store().tileBlocks();
        final int x0 = Math.floorDiv(cx * 16, tb);
        final int x1 = Math.floorDiv(cx * 16 + 15, tb);
        final int z0 = Math.floorDiv(cz * 16, tb);
        final int z1 = Math.floorDiv(cz * 16 + 15, tb);
        for (int tz = z0; tz <= z1; tz++) {
            for (int tx = x0; tx <= x1; tx++) {
                // 只有真的降级了 LIVE 列才作废记录并重读；否则区块卸载会白白重建整块。
                if (layer.store().demoteLive(tx, tz) <= 0) {
                    continue;
                }
                final long k = com.lodview.core.TileKey.of(tx, tz);
                gate.forget(k);
                layer.filler().forget(tx, tz);
                if (TilePolicy.outerWriteDomain(tx, tz, playerTileX, playerTileZ, demandRadius(), skipTiles)) {
                    enqueueDirty(tx, tz);
                }
            }
        }
    }

    void onChunkLoaded(int cx, int cz) {
        final int tx = Math.floorDiv(cx * 16, tileBlocks);
        final int tz = Math.floorDiv(cz * 16, tileBlocks);
        if (!TilePolicy.outerWriteDomain(tx, tz, playerTileX, playerTileZ, demandRadius(), skipTiles)) {
            return;
        }
        enqueueDirty(tx, tz);
    }

    /** 脏事件因队列满被丢弃的累计次数（诊断用，不参与逻辑）。 */
    int dirtyDropped() {
        return dirty.dropped();
    }

    /** 每 30 秒一次的低频对账：只在有事件被丢弃时补扫本层环带。
     *  不读数据、不构建，只做 version 比较 + 入队，成本约 460 个 tile。 */
    private void repairDirty() {
        if (dirty.dropped() == 0) {
            return;
        }
        dirty.takeDropped();
        final int dr = demandRadius();
        for (int ring = skipTiles; ring <= dr; ring++) {
            for (int dz = -ring; dz <= ring; dz++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue;
                    }
                    final int tx = playerTileX + dx;
                    final int tz = playerTileZ + dz;
                    final int v = layer.store().version(tx, tz);
                    if (v >= 0 && gate.stale(TileKey.of(tx, tz), v)) {
                        enqueueDirtyForced(tx, tz);
                    }
                }
            }
        }
    }

    /** 传送/跨维度：旧位置的待重读 tile 全部作废（否则新位置先花几十 tick 处理旧脏块）。 */
    void flush() {
        dirty.clear();
    }

    /** 每 tick 最多重读 1 个脏 tile（U1 起纳入 WorkBudget 记账；此前固定 4 个/层不计账）。 */
    private void drainDirty(com.lodview.core.WorkBudget budget) {
        int done = 0;
        final int maxDone = com.lodview.core.TickQuota.scale(
                com.lodview.core.TickQuota.OUTER_DRAIN, LodRuntime.fastLoad());
        final int guardLimit = LodRuntime.fastLoad() ? 32 : 16;
        for (int guard = 0; guard < guardLimit; guard++) {
            final Long key = dirty.peek();
            if (key == null) {
                return;
            }
            final int tx = TileKey.tx(key);
            final int tz = TileKey.tz(key);
            if (!TilePolicy.outerWriteDomain(tx, tz, playerTileX, playerTileZ, demandRadius(), skipTiles)) {
                dirty.poll();
                com.lodview.client.LodCacheStore.release(cell(), tx, tz);
                continue;
            }
            if (budget.takeFill(1) <= 0) {
                return;
            }
            dirty.poll();
            final int before = layer.store().version(tx, tz);
            layer.filler().forget(tx, tz);
            layer.filler().fillTile(tx, tz, ticks);
            // 与 L2 reloadTile 同语义：只有数据真的变化才作废已建/失败记忆，
            // 否则每次区块事件都会让同一份几何无条件重建。
            if (layer.store().version(tx, tz) != before) {
                gate.forget(key);
            }
            if (++done >= maxDone) {
                return;
            }
        }
    }

    int drawn() {
        return backend.drawnTiles();
    }

    int arenaUsedBytes() {
        return backend.usedBytes();
    }

    long arenaLiveBytes() {
        return backend.liveBytes();
    }

    int arenaCapacityBytes() {
        return backend.capacityBytes();
    }

    /** 上一次 draw 里被遮挡剔除掉的 tile 数（与 L2 的 drawCut 同口径，仅诊断）。 */
    int occludedTiles() {
        return backend.occludedTiles();
    }

    /** 遮挡谓词直通：每层 backend 各自持有，谓词由 LodRuntime 统一提供（tileBlocks 由 backend 传入）。 */
    void setOccluder(GlRenderBackend.Occluder occ) {
        backend.setOccluder(occ);
    }

    int recFill() {
        return recFill;
    }

    int recBuild() {
        return recBuild;
    }

    int recEvict() {
        return recEvict;
    }

    /**
     * C3 对账：只统计本层期望域（跳过由 L2 负责的内圈）的 fill/build/evict，
     * 用于验证“不靠 512 扫描也能补齐”。与 L2 的对账一样，不执行任何动作。
     */
    private void reconcileStats() {
        final com.lodview.core.Reconciler.Book book = new com.lodview.core.Reconciler.Book() {
            @Override
            public int version(int tx, int tz) {
                return layer.store().version(tx, tz);
            }

            @Override
            public int builtVersion(int tx, int tz) {
                return gate.builtVersion(TileKey.of(tx, tz));
            }

            @Override
            public int fillState(int tx, int tz) {
                return layer.filler().fillStateAt(tx, tz);
            }

            @Override
            public int retryAt(int tx, int tz) {
                return layer.filler().retryAt(tx, tz);
            }
        };
        int f = 0;
        int b = 0;
        int e = 0;
        for (com.lodview.core.Reconciler.Hit h : com.lodview.core.Reconciler.scanBookSquare(
                playerTileX, playerTileZ, demandRadius(), skipTiles, ticks, book)) {
            switch (h.act()) {
                case FILL -> {
                    f++;
                    if (LodRuntime.reconcileAct()) {
                        enqueueDirty(h.tx(), h.tz());
                    }
                }
                case BUILD -> b++;
                case EVICT -> e++;
                default -> {
                }
            }
        }
        recFill = f;
        recBuild = b;
        recEvict = e;
        if (LodRuntime.debugHud() && (f + b + e) > 0 && (ticks % 200) == 0) {
            LOG.info("[TWM] l3 reconcile diff fill={} build={} evict={} (r={}, skip={})",
                    f, b, e, radiusTiles, skipTiles);
        }
    }

    /** 每 tick：重读 1 个脏 tile、补至多 2 个 tile 数据、建至多 1 个 tile、隔 tick 淘汰。 */
    void tick(Minecraft mc, com.lodview.core.WorkBudget budget) {
        if (mc == null || mc.player == null || mc.level == null) {
            return;
        }
        ticks++;
        final boolean fast = LodRuntime.fastLoad();
        final int px = (int) Math.floor(mc.player.getX());
        final int pz = (int) Math.floor(mc.player.getZ());
        final int ctx = Math.floorDiv(px, tileBlocks);
        final int ctz = Math.floorDiv(pz, tileBlocks);
        // 先更新玩家 tile：onChunkLoaded 在 IO 线程用它判断“这个 tile 归不归 L3”。
        playerTileX = ctx;
        playerTileZ = ctz;
        drainDirty(budget);
        drainResults(budget);
        if ((ticks % 20) == 0 && (LodRuntime.debugHud() || LodRuntime.reconcileAct())) {
            reconcileStats();
        }
        if ((ticks % com.lodview.core.Tuning.OUTER_REPAIR_PERIOD_TICKS) == 0) {
            repairDirty();
        }
        if ((ticks % 200) == 0) {
            coverPct = computeCoverage(ctx, ctz);
        }
        // P2 先窄后宽：当前半径内 95% 的 tile 都有完整 1024 列，才向外扩一格；
        // 每扩一格至少再等 600 tick（30s），避免“数据刚到就立刻扩、最外圈永远半成品”。
        if (radiusTiles < maxRadiusTiles && (!inkOn || radiusTiles < inkCapTiles)
                && ticks >= nextGrowTick && coverPct >= com.lodview.core.Tuning.GROW_COVERAGE_PERCENT) {
            radiusTiles++;
            nextGrowTick = ticks + com.lodview.core.Tuning.GROW_INTERVAL_TICKS;
            LOG.info("[TWM] L{} radius {} -> {} (coverage ready)", index(), radiusTiles - 1, radiusTiles);
        }

        final long ft0 = System.nanoTime();
        final int dr = demandRadius();
        if (dr >= skipTiles) {
            layer.filler().fillSome(ctx, ctz, dr,
                    budget.takeFill(com.lodview.core.TickQuota.scale(
                            com.lodview.core.TickQuota.OUTER_FILL, fast)), skipTiles, ticks, true);
        }
        com.lodview.core.Diag.fill(System.nanoTime() - ft0);
        if (LodRuntime.debugHud() && (ticks % 200) == 0 && dr >= skipTiles) {
            final int qx = px + 900;
            final long gen = com.lodview.client.LodGenQueue.dataAt(qx, pz);
            final com.lodview.core.ColumnView sample = supplier.column(qx, pz);
            // 直接问一次“这一圈里到底能不能写出列”：0 说明 supplier 全是 NONE（没数据），
            // 非 0 说明数据有、但 fillSome 没走到这里（预算/跳过/退避）。
            final int probeTx = ctx + skipTiles;
            final int v = layer.store().version(probeTx, ctz);
            final int cols = layer.store().columnsWithData(probeTx, ctz);
            final int px2 = probeTx * tileBlocks;
            LOG.info("[TWM] l3 probe at ({},{}): ticks={} gen={} supplier={} filled={} tiles={} | tile({},{}): ver={} cols={} fill={} built={} col({},{})={}",
                    qx, pz, ticks, gen, sample, filled(), tiles(),
                    probeTx, ctz, v, cols, layer.filler().fillStateAt(probeTx, ctz),
                    gate.builtVersion(com.lodview.core.TileKey.of(probeTx, ctz)),
                    px2, ctz * tileBlocks, supplier.column(px2, ctz * tileBlocks));
            LOG.info("[TWM] l3 scan: noVer={} built={} cand={} noSnap={} empty={} upFail={} uploaded={}",
                    scanNoVer, scanBuilt, scanCand, scanNoSnap, scanEmpty, scanUpFail, tiles());
            scanNoVer = 0;
            scanBuilt = 0;
            scanCand = 0;
            scanNoSnap = 0;
            scanEmpty = 0;
            scanUpFail = 0;
        }

        int built = 0;
        // 内圈→外圈固定顺序（用户要求近处先加载）；同一环内按 tick 轮转起始行，
        // 避免固定 -x/-z 方向长期占先（与 1.4.10 修 L2 的同一类饥饿）。
        // 与 L2 同一套背压：worker 跟不上时不再继续提交，避免 LayerPump 无界队列积压 Mesh。
        final boolean backpressured = pump.inflight() >= com.lodview.core.Tuning.MAX_INFLIGHT_BUILDS
                || pump.pending() >= com.lodview.core.Tuning.MAX_PENDING_UPLOADS;
        if (!backpressured && dr >= skipTiles) {
            final int ringSpan = dr - skipTiles + 1;
            final int buildLimit = com.lodview.core.TickQuota.scale(
                    com.lodview.core.TickQuota.OUTER_BUILD, fast);
            for (int ri = 0; ri < ringSpan && built < buildLimit; ri++) {
                final int ring = skipTiles + ri;
                final int side = 2 * ring + 1;
                final int dzPhase = (int) Math.floorMod(ticks * 7L + ring * 13L, side);
                for (int di = 0; di < side && built < buildLimit; di++) {
                    final int dz = -ring + (di + dzPhase) % side;
                    for (int dx = -ring; dx <= ring && built < buildLimit; dx++) {
                        if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                            continue;
                        }
                        final int tx = ctx + dx;
                        final int tz = ctz + dz;
                        if (!TilePolicy.outerWriteDomain(tx, tz, ctx, ctz, dr, skipTiles)) {
                            continue;
                        }
                        if (budget.buildRemaining() <= 0) {
                            break;
                        }
                        if (buildOne(tx, tz)) {
                            budget.takeBuild(1);
                            built++;
                        }
                    }
                }
            }
        }

        evictBeyond(ctx, ctz, px, pz);
    }

    /**
     * U1：淘汰只在“已经离开本层覆盖范围”时删（远边界外的环 + 落到内圈 skipTiles 内的环）。
     * 稳态只枚举新越界的那几圈；首次 / 大跳 / 半径缩小才全表一次。每 2 tick、每次最多 256 个。
     */
    private void evictBeyond(int ctx, int ctz, int px, int pz) {
        if ((evictPhase++ & 1) != 0) {
            return;
        }
        // 淘汰永远按“硬半径”跑：墨水式收缩需求半径只停止填/建，不卸载已经存在的远 tile
        // （用户口径：不轻易卸载；需求变小只是暂时不补，不能一收缩就把数据删了）。
        final int hardRadius = maxRadiusTiles;
        final int limit = hardRadius + 2;
        final int jump = evictCtx == Integer.MIN_VALUE ? Integer.MAX_VALUE
                : Math.max(Math.abs(ctx - evictCtx), Math.abs(ctz - evictCtz));
        final int expected = (2 * limit + 1) * (2 * limit + 1);
        final boolean periodic = ticks > 0 && (ticks % 300) == 0;
        if (evictCtx == Integer.MIN_VALUE || evictRadius != hardRadius || jump > 8
                || periodic || layer.store().tileCount() > expected + 256) {
            fullEvictSweep(ctx, ctz, limit);
        } else if (jump > 0) {
            com.lodview.core.EvictRing.rings(ctx, ctz, limit + 1, limit + jump, (tx, tz) -> {
                final long k = TileKey.of(tx, tz);
                if (hasTile(k, tx, tz)) {
                    evictPending.add(k);
                }
            });
            // 中心移动后新落进内圈（Chebyshev < skipTiles）的圈：距离在 [skip-jump, skip-1]。
            com.lodview.core.EvictRing.rings(ctx, ctz, Math.max(0, skipTiles - jump), skipTiles - 1,
                    (tx, tz) -> {
                        final long k = TileKey.of(tx, tz);
                        if (hasTile(k, tx, tz)) {
                            evictPending.add(k);
                        }
                    });
        }
        evictCtx = ctx;
        evictCtz = ctz;
        evictRadius = hardRadius;
        if (!evictDeferred.isEmpty()) {
            evictPending.addAll(evictDeferred);
            evictDeferred.clear();
        }
        int n = 0;
        final java.util.Iterator<Long> it = evictPending.iterator();
        while (it.hasNext() && n < com.lodview.core.Tuning.MAX_EVICT_PER_TICK) {
            final long k = it.next();
            it.remove();
            final int tx = TileKey.tx(k);
            final int tz = TileKey.tz(k);
            if (!TilePolicy.outerEvictDomain(tx, tz, ctx, ctz, hardRadius, skipTiles)) {
                evictSeen.remove(k);
                continue;
            }
            if (!hasTile(k, tx, tz)) {
                evictSeen.remove(k);
                continue;
            }
            final Integer first = evictSeen.get(k);
            if (first == null) {
                evictSeen.put(k, ticks);
                evictDeferred.add(k);
                continue;
            }
            final int age = ticks - first;
            boolean ready = true;
            if (handoff != null) {
                if (handoff.hasReplacement(index(), tx, tz, tileBlocks, px, pz)) {
                    ready = handoff.replacementReady(index(), tx, tz, tileBlocks, px, pz);
                } else {
                    // 没有更近的层接手（本层外沿）：等本层构建/上传队列清空再删，
                    // 否则移动中正在构建的 tile 会被反复卸载再重载；最多等 HANDOFF_MAX_WAIT_TICKS 兜底。
                    ready = pump.inflight() == 0 && pump.pending() == 0;
                }
            }
            if (age < com.lodview.core.Tuning.HANDOFF_GRACE_TICKS
                    || (age < com.lodview.core.Tuning.HANDOFF_MAX_WAIT_TICKS && !ready)) {
                evictDeferred.add(k);
                continue;
            }
            evictSeen.remove(k);
            evictTile(k, tx, tz);
            n++;
        }
    }

    private boolean hasTile(long k, int tx, int tz) {
        return layer.store().version(tx, tz) >= 0 || gate.hasRecord(k);
    }

    private void evictTile(long k, int tx, int tz) {
        TileEvictor.evict(evictSink, k, tx, tz);
    }

    private void fullEvictSweep(int ctx, int ctz, int limit) {
        evictPending.clear();
        evictSort.clear();
        final java.util.Set<Long> tracked = layer.filler().trackedTiles();
        if (tracked != null) {
            evictSort.addAll(tracked);
        }
        evictSort.addAll(gate.builtKeys());
        evictSort.addAll(gate.failedKeys());
        evictSort.addAll(gate.orphanRetryKeys());
        layer.store().addTileKeys(evictSort);
        for (long k : evictSort) {
            final int tx = TileKey.tx(k);
            final int tz = TileKey.tz(k);
            if (TilePolicy.outerEvictDomain(tx, tz, ctx, ctz, maxRadiusTiles, skipTiles)) {
                evictPending.add(k);
            }
        }
        if (evictPending.size() > com.lodview.core.Tuning.MAX_EVICT_PER_TICK) {
            evictSort.clear();
            evictSort.addAll(evictPending);
            final int fx = ctx;
            final int fz = ctz;
            evictSort.sort((a, b) -> Integer.compare(
                    Math.max(Math.abs(TileKey.tx(b) - fx), Math.abs(TileKey.tz(b) - fz)),
                    Math.max(Math.abs(TileKey.tx(a) - fx), Math.abs(TileKey.tz(a) - fz))));
            evictPending.clear();
            evictPending.addAll(evictSort);
        }
    }

    /**
     * 尝试构建并上传一个 tile，返回是否真的建成了。
     *
     * <p>纯搬家自 {@code tick} 的内层循环（M1-A）；行为与统计口径保持原样：低版本只查缓存、
     * 空网格/上传失败 markFailed、成功才写盘。M1-B 会把“构建”挪到 worker，这里就是那唯一的入口。
     */
    private boolean buildOne(int tx, int tz) {
        final long key = com.lodview.core.TileKey.of(tx, tz);
        final int version = layer.store().version(tx, tz);
        if (version < 0) {
            scanNoVer++;
            // 没有数据：先问磁盘缓存（每 tile 每世界只问一次，TRIED 里记着）。
            com.lodview.client.LodCacheStore.requestLoad(cell(), tx, tz);
            return false;
        }
        if (!gate.stale(key, version)) {
            scanBuilt++;
            return false;
        }
        if (layer.store().columnsWithData(tx, tz) < TileSnapshot.SIZE * TileSnapshot.SIZE) {
            // 外层按需读盘（TRIED 每 tile 每世界只发一次请求）：
            // region-only 区域常有部分 tile 缺区块，缓存到货后 applyCache 会 mergeGenTile 补齐并重建。
            // 只在需要重建的 tile 上查，稳定已建 tile 不付出每 tick 的列计数锁开销。
            com.lodview.client.LodCacheStore.requestLoad(cell(), tx, tz);
        }
        scanCand++;
        if (!pump.begin(key)) {
            return false; // 同一 tile 已有一个构建在跑
        }
        final TileSnapshot snap = layer.store().snapshot(tx, tz);
        if (snap == null) {
            pump.finish(key);
            scanNoSnap++;
            return false;
        }
        // 边界环必须在主线程采（store 非线程安全），worker 只读数组。
        final BorderHeights border = com.lodview.pipeline.TileBorders.sample(layer.store(), tx, tz);
        pump.submit(key, tx, tz, version, snap, border, options(), "l3");
        return true;
    }

    /** 上传已完成构建的结果；过期版本/传送前的结果直接丢弃。 */
    private void drainResults(com.lodview.core.WorkBudget budget) {
        boolean first = true;
        LayerPump.BuildResult r;
        while ((r = pump.peek()) != null) {
            // 先判代次：旧代的运行中 worker 回来时不能动新代的 building。
            if (r.epoch() != pump.epoch()) {
                pump.poll();
                continue;
            }
            if (layer.store().version(r.tx(), r.tz()) != r.version()) {
                pump.poll();
                pump.finish(r.key());
                continue;
            }
            final Mesh mesh = r.mesh();
            if (mesh == null) {
                pump.poll();
                pump.finish(r.key());
                scanEmpty++;
                if (buildFailLogged.add(r.key())) {
                    LOG.error("[TWM] l3 build({},{}) 失败，该版本不再重试", r.tx(), r.tz());
                }
                gate.markFailed(r.key(), r.version());
                continue;
            }
            if (mesh.vertexCount() == 0) {
                pump.poll();
                pump.finish(r.key());
                // 空网格：本版本别再试，否则它每 tick 占掉唯一的名额，后面的 tile 永远轮不到。
                scanEmpty++;
                gate.markFailed(r.key(), r.version());
                continue;
            }
            // A4：外层上传也计入共享上传预算；队首允许超发一次（单 tile 可能大于 2MB 预算）。
            final long bytes = mesh.data() == null ? 0 : mesh.data().remaining();
            if (!first && budget.uploadRemaining() < bytes) {
                break;
            }
            budget.takeUpload(bytes);
            first = false;
            pump.poll();
            pump.finish(r.key());
            try {
                backend.upload(r.tx(), r.tz(), mesh);
            } catch (RuntimeException e) {
                scanUpFail++;
                if (uploadFailLogged.add(r.key())) {
                    LOG.error("[TWM] l3 upload({},{}) 失败，该版本不再重试：{}", r.tx(), r.tz(), e.toString());
                }
                gate.markFailed(r.key(), r.version());
                continue;
            }
            gate.markBuilt(r.key(), r.version());
            if (mist != null) {
                mist.tileLoaded(r.tx(), r.tz(), tileBlocks);
            }
            // 构建成功才写缓存：失败/空网格的 tile 不落盘，免得把“没数据”固化。
            com.lodview.client.LodCacheStore.submitSave(cell(), r.snap());
        }
    }

    /** 把读回的缓存快照按 GEN 等级写进本层 store；已有 REGION/LIVE 的列不动。 */
    void applyCache(TileSnapshot s) {
        if (s == null) {
            return;
        }
        if (!TilePolicy.outerWriteDomain(s.tx(), s.tz(), playerTileX, playerTileZ, demandRadius(), skipTiles)) {
            com.lodview.client.LodCacheStore.release(cell(), s.tx(), s.tz());
            return;
        }
        // U：整块一次加锁合并（只填 NONE/INTERP，已有 GEN 及更高来源不动）。
        final boolean wrote = layer.store().mergeGenTile(s) > 0;
        if (wrote) {
            gate.forget(TileKey.of(s.tx(), s.tz()));
            // 事件化：让调度器知道“这块有数据了”，不再依赖每 tick 的全表扫描（M1-B/C1）。
            enqueueDirty(s.tx(), s.tz());
        }
    }

    /** 方块编辑落在本层某个 tile（M1-B/C1：此前 L3 永远收不到方块事件）。 */
    void onBlockChanged(int wx, int wz) {
        final int tx = Math.floorDiv(wx, tileBlocks);
        final int tz = Math.floorDiv(wz, tileBlocks);
        if (!TilePolicy.outerWriteDomain(tx, tz, playerTileX, playerTileZ, demandRadius(), skipTiles)) {
            return;
        }
        enqueueDirty(tx, tz);
    }

    /** 入队一个待重读 tile；满则计数丢弃（M1-B 会把丢弃改成 overflow 修复）。 */
    private void enqueueDirty(int tx, int tz) {
        final long key = com.lodview.core.TileKey.of(tx, tz);
        dirty.add(key);
    }

    /** 对账专用：修复键超过 DIRTY_CAP 时也强制入队（低频、数量受环带大小约束），保证修复能落队。 */
    private void enqueueDirtyForced(int tx, int tz) {
        final long key = com.lodview.core.TileKey.of(tx, tz);
        dirty.addForced(key);
    }

    void draw(FrustumInfo frustum) {
        backend.draw(frustum, 1.0f);
    }

    /** 阶段 D：最外层圆形绘制边界（0=不裁）；只影响绘制，不影响数据留存。 */
    void setCircleLimit(float blocks) {
        backend.setCircleLimit(blocks);
    }

    /** 传送/跨维度：整层丢弃（与 L2 的硬重置同口径），一次 disposeAll 代替逐 tile GL 删除。 */
    /** 切亮度：只作废网格版本，保留填充位（否则整层会被当未填过重扫）。 */
    void clearBuilt() {
        gate.clearBuilt();
    }

    void resetAll() {
        pump.bumpEpoch();
        pump.clearBuilding();
        buildFailLogged.clear();
        uploadFailLogged.clear();
        pump.clearResults();
        evictPending.clear();
        evictSort.clear();
        evictSeen.clear();
        evictDeferred.clear();
        evictCtx = Integer.MIN_VALUE;
        evictCtz = Integer.MIN_VALUE;
        evictRadius = -1;
        resetInk();
        flush();
        backend.disposeAll();
        layer.store().clear();
        gate.clear();
        scanNoVer = 0;
        scanBuilt = 0;
        scanCand = 0;
        scanNoSnap = 0;
        scanEmpty = 0;
        scanUpFail = 0;
    }

    void disposeAll() {
        pump.bumpEpoch();
        pump.shutdownNow();
        backend.disposeAll();
        gate.clear();
        evictPending.clear();
        evictSort.clear();
        evictSeen.clear();
        evictDeferred.clear();
        evictCtx = Integer.MIN_VALUE;
        evictCtz = Integer.MIN_VALUE;
        evictRadius = -1;
    }

    private MeshOptions options() {
        return MeshOptions.defaultFor(layer.cell());
    }

}

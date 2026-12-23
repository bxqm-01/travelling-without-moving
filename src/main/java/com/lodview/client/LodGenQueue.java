package com.lodview.client;

import java.util.ArrayList;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicInteger;

import net.minecraft.core.BlockPos;
import net.minecraft.server.MinecraftServer;
import net.minecraft.server.level.ChunkResult;
import net.minecraft.server.level.ServerChunkCache;
import net.minecraft.server.level.ServerLevel;
import net.minecraft.server.level.ServerPlayer;
import net.minecraft.server.level.TicketType;
import net.minecraft.world.level.ChunkPos;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.chunk.ChunkAccess;
import net.minecraft.world.level.chunk.LevelChunk;
import net.minecraft.world.level.chunk.status.ChunkStatus;
import net.minecraft.world.level.levelgen.Heightmap;
import net.neoforged.neoforge.event.tick.ServerTickEvent;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 服务端 LOD 区块生成队列：优先级 = 离玩家距离。
 *
 * - 加载：按距离取队首请求原版 FULL 区块，限速/限并发，MSPT 高时暂停。
 * - 生成完立刻抽 8 格列进 GEN（不等落盘）。
 * - 每完成 128 次按距离重排一次队列（用户要求）。
 * - 卸载：每 10 秒清理超出 1.4 倍半径的 GEN/SEEN，玩家回去时会重新请求（读盘很便宜）。
 */
public final class LodGenQueue {

    public static boolean ENABLED = true;

    // 生成半径必须与 L1 实际覆盖范围对齐：tile 半径 = min(24, rd+2) tile × 32 = 最多 768 格 = 24 区块。
    // 之前这里是 64（1024 格），超出的 24–64 环永远没有 tile 去消费，prune 又按 1.4 倍留着，
    // 表现就是“站定不动 gen 还在涨”。
    private static volatile int RADIUS_CHUNKS = 24;

    /** L3 往外扩时把生成半径一起放大（上限由调用方负责）。 */
    public static void setGenRadius(int chunks) {
        RADIUS_CHUNKS = Math.max(8, Math.min(chunks, 72));
    }
    private static double pruneRadius() {
        // 下限 52 区块：墨水式把生成半径缩回 30 区块（冷态）时，别把 L3 环带已经生成的
        // 52–68 区块数据清掉（锚点重置会频繁缩半径；清了就要重新生成）。
        return Math.max(RADIUS_CHUNKS, 52) * 1.3;
    }
    /** L3 环带起点（区块）：从这里开始的外环在排队时享受折扣，避免被内环饿死。 */
    private static final int OUTER_BAND_BONUS_FROM = 48;
    private static final int OUTER_BAND_BONUS = 24;
    private static final int MAX_INFLIGHT = 24;
    private static final long MIN_INTERVAL_MS = 5L;
    private static final float MSPT_PAUSE = 40.0f;
    /** READY 抽取单 tick 的时间预算（纳秒）：READY 来自在途 FULL 请求，最多 24 条，单块抽取可能扫 256 列。 */
    private static final long DRAIN_BUDGET_NS = 1_500_000L;
    private static final int SORT_EVERY = 128;

    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");
    private static final ArrayList<ChunkPos> PENDING = new ArrayList<>();
    /**
     * L3 环带（cheb ≥ 48）的独立队列。与 {@link #PENDING} 分开管理、各自限额，
     * 否则单一距离队列会让内环几千块永远排在前面，L3 只能偶尔捡漏。
     */
    private static final ArrayList<ChunkPos> OUTER = new ArrayList<>();
    /** PENDING/OUTER 是普通 ArrayList：onServerTick 与 reset（客户端线程）必须串行访问。 */
    private static final Object STATE_LOCK = new Object();
    /** 跨线程：reset() 可能由客户端线程调用，onServerTick/完成回调在服务端线程访问。 */
    private static final Set<Long> SEEN = ConcurrentHashMap.newKeySet();
    /** 每个区块上次抽数的步长（1/2/8）：玩家走近后据此重抽，避免 8 格旧值留在近景。 */
    private static final Map<Long, Integer> STEP = new ConcurrentHashMap<>();
    private static final AtomicInteger INFLIGHT = new AtomicInteger();
    /** 代次：换世界/维度时递增；旧代次的 future 回调只释放票据，绝不改新世界的计数/队列/表格。 */
    private static final java.util.concurrent.atomic.AtomicLong EPOCH =
            new java.util.concurrent.atomic.AtomicLong();
    /** READY 必须带来源 ServerLevel：换世界后旧票据也要还给它当时那一层。 */
    private record Ready(ChunkPos pos, ServerLevel level, long epoch) {}
    /** 生成完成、但还没在主线程读过的区块；下个 tick 由服务器线程统一取数据。 */
    private static final java.util.concurrent.ConcurrentLinkedQueue<Ready> READY =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    /** 客户端线程 reset 时收集的待摘票区块：统一挪到服务器线程执行，避免跨线程改 DistanceManager。 */
    private static final java.util.concurrent.ConcurrentLinkedQueue<Ready> PENDING_RELEASES =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static long dropped;
    private static long fast;
    private static long extractCalls;
    private static long extractNull;
    private static long extractWrites;
    /** 一次性取证：GEN 抽到的地表方块计数，F3 调试时打到日志，用来查“草被采成土”。 */
    /** Diagnostic: one-line sizes of the generator tables. */
    public static String memStats() {
        final int pending;
        final int outer;
        synchronized (STATE_LOCK) {
            pending = PENDING.size();
            outer = OUTER.size();
        }
        return "gen=" + (GEN.size() + GEN2.size() + GEN1.size()) + "/seen=" + SEEN.size()
                + "/step=" + STEP.size() + "/pending=" + pending + "/outer=" + outer;
    }

    private static final Map<String, Integer> STATE_HIST = new ConcurrentHashMap<>();

    /** F3 取证：返回出现最多的 8 个地表方块。 */
    public static String stateHistogram() {
        return STATE_HIST.entrySet().stream()
                .sorted((a, b) -> Integer.compare(b.getValue(), a.getValue()))
                .limit(8)
                .map(e -> e.getKey() + "=" + e.getValue())
                .reduce((a, b) -> a + ", " + b)
                .orElse("-");
    }
    /** 8 格一列远场数据：key=(x>>3,z>>3)，value=(h<<32)|rgb，h 为绝对高度。 */
    private static final Map<Long, Long> GEN = new ConcurrentHashMap<>();
    /** 2 格一列近场数据（≤1024 格）：key=(x>>1,z>>1)，避免 32 格 tile 拿到 8 格粗值。 */
    private static final Map<Long, Long> GEN2 = new ConcurrentHashMap<>();
    private static final Map<Long, Long> GEN1 = new ConcurrentHashMap<>();
    private static int lastCenterX;
    private static int lastCenterZ;

    private static long lastRequest;
    private static long done;
    private static long failed;
    private static long lastLog = System.currentTimeMillis();
    private static long lastPrune = System.currentTimeMillis();
    private static int loadsSinceSort;
    private static int lastPcx = Integer.MIN_VALUE;
    private static int lastPcz = Integer.MIN_VALUE;
    private static ServerLevel lastLevel;
    /** 完成回调只置位、由服务器线程在 tick 开头排序：避免跨线程改 ArrayList（并发 CME/错乱）。 */
    private static volatile boolean sortNeeded;

    private LodGenQueue() {}

    public static void onServerTick(ServerTickEvent.Post event) {
        synchronized (STATE_LOCK) {
            onServerTickLocked(event);
        }
    }

    private static void onServerTickLocked(ServerTickEvent.Post event) {
        MinecraftServer server = event.getServer();
        drainPendingReleases();
        if (!com.lodview.render.LodRuntime.enabled) {
            return;
        }
        if (!ENABLED || server.isDedicatedServer() || server.getPlayerList().getPlayers().isEmpty()) {
            return;
        }
        // 必须跟随玩家所在维度：写死 OVERWORLD 会让下界/末地的 LOD 用主世界地形。
        final ServerPlayer player = server.getPlayerList().getPlayers().get(0);
        final ServerLevel level = (ServerLevel) player.level();
        if (level != lastLevel) {
            lastLevel = level;
            reset();
        }

        long now = System.currentTimeMillis();
            if (now - lastLog >= 5000L
                    && (com.lodview.render.LodRuntime.debugHud() || com.lodview.core.SwitchTable.debugLog())) {
                lastLog = now;
                LOG.info("[TWM] gen queue: pending={} outer={} seen={} cells={} done={} failed={} ready={} dropped={} fast={} calls={} null={} writes={} inflight={} holders={} mspt={}",
                    PENDING.size(), OUTER.size(), SEEN.size(), GEN.size() + GEN2.size(), done, failed, READY.size(), dropped,
                    fast, extractCalls, extractNull, extractWrites, INFLIGHT.get(),
                    level.getChunkSource().getLoadedChunksCount(),
                    String.format("%.1f", server.getCurrentSmoothedTickTime()));
        }

        // READY 抽取必须在阀门之前跑（否则在途票永远不还），但用计数/时间预算封顶。
        final boolean slow = server.getCurrentSmoothedTickTime() > MSPT_PAUSE;
        drainReady(level, slow ? 4 : 32);
        if (slow) {
            return;
        }

        ChunkPos center = player.chunkPosition();
        if (sortNeeded) {
            sortNeeded = false;
            sort(center);
        }
        if (Math.abs(center.x - lastPcx) > 8 || Math.abs(center.z - lastPcz) > 8) {
            lastPcx = center.x;
            lastPcz = center.z;
            sort(center);
        }

        if (now - lastPrune >= 10_000L) {
            lastPrune = now;
            prune(center);
        }

        if (PENDING.size() < 64 || OUTER.size() < 64) {
            refill(center);
        }
        ServerChunkCache cache = level.getChunkSource();
        int issued = 0;
        int staleDrops = 0;
        while (issued < 8 && (!PENDING.isEmpty() || !OUTER.isEmpty()) && INFLIGHT.get() < MAX_INFLIGHT) {
            if (now - lastRequest < MIN_INTERVAL_MS) {
                break;
            }
            lastRequest += MIN_INTERVAL_MS;
            if (now - lastRequest > 200L) {
                lastRequest = now;
            }
            // 三发里留一发给外环：内环再多也不会把 L3 饿死。
            final boolean takeOuter = !OUTER.isEmpty() && (issued % 3 == 2 || PENDING.isEmpty());
            ChunkPos pos = takeOuter ? OUTER.remove(0) : PENDING.remove(0);
            final long key = ChunkPos.asLong(pos.x, pos.z);
            final int cheb = Math.max(Math.abs(pos.x - center.x), Math.abs(pos.z - center.z));
            if (cheb > RADIUS_CHUNKS || cheb < skipChunks()) {
                // 生成半径收缩/视距变大后，旧队列里可能还留着不再需要（或落进原版视距）的区块：
                // 丢掉并清 SEEN/STEP，否则仍会被逐个生成（纯浪费），或占着 SEEN 导致以后再接近时排不进来。
                SEEN.remove(key);
                STEP.remove(key);
                if (++staleDrops >= 64) {
                    break;
                }
                continue;
            }
            LevelChunk live = cache.getChunkNow(pos.x, pos.z);
            if (live != null && !(live instanceof net.minecraft.world.level.chunk.EmptyLevelChunk)) {
                // 真正已加载的区块：直接抽数据，不重复生成
                extract(level, pos, live);
                fast++;
                done++;
                issued++;
                continue;
            }
            final ChunkPos target = pos;
            final ServerLevel genLevel = level;
            final long ep = EPOCH.get();
            CompletableFuture<ChunkResult<ChunkAccess>> future;
            try {
                future = cache.getChunkFuture(target.x, target.z, ChunkStatus.FULL, true);
            } catch (Throwable t) {
                // getChunkFuture 可能先挂票再抛异常；异常出口也要还票，避免永久占住 holder。
                failed++;
                releaseTicket(genLevel, target);
                break;
            }
            INFLIGHT.incrementAndGet();
            future.whenComplete((result, error) -> {
                // 旧代次的回调：计数与票据都只属于当时的队列/层，不能污染新世界。
                synchronized (STATE_LOCK) {
                    if (ep == EPOCH.get()) {
                        INFLIGHT.updateAndGet(v -> Math.max(0, v - 1));
                    }
                }
                if (error != null || result == null) {
                    if (ep == EPOCH.get()) {
                        failed++;
                    }
                    // 失败也要摘票：getChunkFuture 会挂一个 UNKNOWN 票（level 33），不摘就永久留在内存里。
                    releaseTicket(genLevel, target);
                    return;
                }
                READY.add(new Ready(target, genLevel, ep));
                if (ep != EPOCH.get()) {
                    return;
                }
                done++;
                loadsSinceSort++;
                if (loadsSinceSort >= SORT_EVERY) {
                    loadsSinceSort = 0;
                    sortNeeded = true;
                }
            });
            issued++;
        }
    }

    /** 在服务器线程统一消费 READY：此时区块一定已挂到 chunk map，getChunkNow 才可靠。 */
    private static void drainReady(ServerLevel level, int maxReady) {
        final long start = System.nanoTime();
        for (int i = 0; i < maxReady; i++) {
            if (i > 0 && System.nanoTime() - start >= DRAIN_BUDGET_NS) {
                return;
            }
            Ready r = READY.poll();
            if (r == null) {
                return;
            }
            final ChunkPos pos = r.pos();
            try {
                if (r.epoch() != EPOCH.get()) {
                    // 旧世界完成的结果：只还票，不抽数据、不改 SEEN。
                    continue;
                }
                LevelChunk lc = level.getChunkSource().getChunkNow(pos.x, pos.z);
                if (lc == null || lc instanceof net.minecraft.world.level.chunk.EmptyLevelChunk) {
                    dropped++;
                    // 完成时没拿到区块：从 SEEN 移除，让 refill 之后还能重新排队（否则永久漏掉）
                    SEEN.remove(ChunkPos.asLong(pos.x, pos.z));
                    continue;
                }
                extract(level, pos, lc);
            } catch (Throwable t) {
                failed++;
            } finally {
                // 抽完立刻摘票：否则区块会以 level 33 常驻内存（1.2.51 那次堆 OOM 的真因）。
                releaseTicket(r.level(), pos);
            }
        }
    }

    /**
     * 摘掉 {@code getChunkFuture(...,ChunkStatus.FULL,true)} 顺手挂上的 {@link TicketType#UNKNOWN} 票。
     *
     * <p>原版 {@code ServerChunkCache.getChunkFutureMainThread} 会执行
     * {@code distanceManager.addTicket(TicketType.UNKNOWN, pos, ChunkLevel.byStatus(FULL)=33, pos)}，
     * 但**不负责移除**；调用方不摘，这个区块就永远停在 level 33（FULL）常驻。
     * {@code removeRegionTicket} 走的是同一个 {@code 33 - distance} 公式，所以 distance=0 正好对应 33。
     */
    private static void releaseTicket(ServerLevel level, ChunkPos pos) {
        final MinecraftServer server = level.getServer();
        if (server != null && !server.isSameThread()) {
            PENDING_RELEASES.add(new Ready(pos, level, 0L));
            return;
        }
        releaseTicketNow(level, pos);
    }

    private static void releaseTicketNow(ServerLevel level, ChunkPos pos) {
        try {
            level.getChunkSource().removeRegionTicket(TicketType.UNKNOWN, pos, 0, pos);
        } catch (Throwable ignored) {
            // 摘票失败不该影响抽数；最坏情况只是这块晚一点卸载。
        }
    }

    private static void drainPendingReleases() {
        Ready r;
        while ((r = PENDING_RELEASES.poll()) != null) {
            releaseTicketNow(r.level(), r.pos());
        }
    }

    /** 生成完立刻抽 8 格一列，喂给 FarTiers；同时把对应 tile 标脏。 */
    private static void extract(ServerLevel level, ChunkPos pos) {
        LevelChunk lc = level.getChunkSource().getChunkNow(pos.x, pos.z);
        if (lc == null) {
            extractNull++;
            return;
        }
        extract(level, pos, lc);
    }

    private static void extract(ServerLevel level, ChunkPos pos, LevelChunk lc) {
        extractCalls++;
        int baseX = pos.getMinBlockX();
        int baseZ = pos.getMinBlockZ();
        int minY = level.getMinBuildHeight();
        // 近处（≤24 区块，384 格）1 格采样、中近（≤64 区块）2 格、远场 8 格；
        // 三张表分开，避免近处 32 格 tile 用粗值画出规则网格。
        int cheb = Math.max(Math.abs(pos.x - lastCenterX), Math.abs(pos.z - lastCenterZ));
        int step = cheb <= 24 ? 1 : (cheb <= 64 ? 2 : 8);
        STEP.put(ChunkPos.asLong(pos.x, pos.z), step);
        int shift = cheb <= 24 ? 0 : (cheb <= 64 ? 1 : 3);
        Map<Long, Long> target = cheb <= 24 ? GEN1 : (cheb <= 64 ? GEN2 : GEN);
        for (int cz = 0; cz < 16; cz += step) {
            for (int cx = 0; cx < 16; cx += step) {
                // 必须采 cell 的左上角（偶数坐标），与 cellKey 的 x>>shift 对齐；
                // 采 step/2 偏移会让每个 cell 的值落到前一个 key 上，查表时整片错位一格。
                int lx = cx;
                int lz = cz;
                int h = lc.getHeight(Heightmap.Types.WORLD_SURFACE, lx, lz);
                if (h <= minY + 1) {
                    continue;
                }
                int x = baseX + lx;
                int z = baseZ + lz;
                int stateY = BlockColor.surfaceBlockY(level, x, z);
                BlockState state = lc.getBlockState(new BlockPos(x, stateY, z));
                state = BlockColor.grassIfDirt(state);
                int rgb = colorOf(level, state, x, stateY, z);
                if (rgb == 0) {
                    continue;
                }
                int sky = Math.max(level.getBrightness(net.minecraft.world.level.LightLayer.SKY,
                                new BlockPos(x, stateY, z)),
                        level.getBrightness(net.minecraft.world.level.LightLayer.SKY,
                                new BlockPos(x, stateY + 1, z)));
                if (sky == 0) {
                    sky = 15; // 地表列露天；生成后光照尚未刷新时兜底，避免远景整片发黑
                }
                int emission = state.getLightEmission();
                int block = BlockColor.emissiveLight(level.getBrightness(
                        net.minecraft.world.level.LightLayer.BLOCK, new BlockPos(x, stateY, z)), emission, sky);
                target.put(cellKey(x, z, shift), com.lodview.core.Column.build(
                        stateY + 1, block, sky, rgb));
                if (STATE_HIST.size() < 64) {
                    STATE_HIST.merge(state.getBlock().toString(), 1, Integer::sum);
                }
                extractWrites++;
            }
        }
        // 数据变了：让对应 tile 重读（否则 8 格旧值看起来永远不变）。
        com.lodview.render.LodRuntime.chunkLoaded(pos.x, pos.z);
    }

    /** GEN 取色：优先贴图平均色×tint（与 region/L2 一致），取不到才退回地图色。 */
    private static int colorOf(net.minecraft.world.level.Level level,
                               BlockState state, int x, int y, int z) {
        try {
            int c = BlockColor.of(level, new BlockPos(x, y, z), state) & 0x00FFFFFF;
            if (c != 0) {
                return c;
            }
        } catch (Throwable ignored) {
            // 落到地图色
        }
        int c = state.getMapColor(level, new BlockPos(x, y, z)).col & 0x00FFFFFF;
        return c == 0 ? 0x6A8F5A : c;
    }

    /** 丢掉某个区块已抽的全部列（GEN/GEN2/GEN1），用于“走近后重抽更细”。 */
    private static void dropChunkData(int cx, int cz) {
        int bx = cx << 4;
        int bz = cz << 4;
        for (int x = bx; x < bx + 16; x++) {
            for (int z = bz; z < bz + 16; z++) {
                GEN.remove(cellKey(x, z, 3));
                GEN2.remove(cellKey(x, z, 1));
                GEN1.remove(cellKey(x, z, 0));
            }
        }
    }

    private static final int REFILL_CAP_INNER = 4096;
    private static final int REFILL_CAP_OUTER = 2048;

    private static void refill(ChunkPos center) {
        lastCenterX = center.x;
        lastCenterZ = center.z;
        final int skip = skipChunks();
        // 两条带各自枚举、各自限额：此前共用一个 8192 的额度且从 ring 0 起扫，
        // rd=12 时环 12..47 就有 8k+ 个待办，外带（L3）一个都进不来 —— L2/L3 永远不同步的根因。
        // B2：内带上限不能超过 RADIUS_CHUNKS，否则 RADIUS=24 时会白生成 24..47 环（随即被 prune）。
        final int innerTop = Math.min(OUTER_BAND_BONUS_FROM - 1, RADIUS_CHUNKS);
        refillBand(center, 0, innerTop, PENDING, REFILL_CAP_INNER, skip);
        final int outer0 = Math.max(OUTER_BAND_BONUS_FROM, skip);
        final int outer1 = Math.max(outer0 - 1, RADIUS_CHUNKS);
        refillBand(center, outer0, outer1, OUTER, REFILL_CAP_OUTER, skip);
    }

    private static void refillBand(ChunkPos center, int ring0, int ring1,
                                   java.util.List<ChunkPos> dest, int cap, int skip) {
        if (ring1 < ring0 || dest.size() >= cap) {
            return;
        }
        final int startRing = Math.max(ring0, skip);
        int added = 0;
        for (int ring = startRing; ring <= ring1 && added < cap; ring++) {
            for (int dz = -ring; dz <= ring; dz++) {
                for (int dx = -ring; dx <= ring; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue;
                    }
                    int cx = center.x + dx;
                    int cz = center.z + dz;
                    final long key = ChunkPos.asLong(cx, cz);
                    final int desired = ring <= 24 ? 1 : (ring <= 64 ? 2 : 8);
                    if (!SEEN.add(key)) {
                        // 走近了但表里还是粗采样：丢掉这份数据、重新排队，按更细步长再抽一次。
                        Integer old = STEP.get(key);
                        if (old != null && old > desired) {
                            dropChunkData(cx, cz);
                            // 重抽目标步长先写回：否则失败后 STEP 缺项，refill 不会再把它当成“该更细”。
                            STEP.put(key, desired);
                            dest.add(new ChunkPos(cx, cz));
                            if (++added >= cap) {
                                return;
                            }
                        }
                        continue;
                    }
                    STEP.put(key, desired);
                    dest.add(new ChunkPos(cx, cz));
                    if (++added >= cap) {
                        return;
                    }
                }
            }
        }
        sort(center);
    }

    /**
     * 玩家当前视距（区块），原样返回。这圈以内交给原版渲染，LOD 队列只负责外面。
     * 注意这里没有留边：需要留边的逻辑在别处（LOD 半径另有一条 +2 tile 的规则）。
     */
    private static int skipChunks() {
        try {
            return net.minecraft.client.Minecraft.getInstance().options.renderDistance().get();
        } catch (Throwable ignored) {
            return 34;
        }
    }

    /** 按到玩家的距离排序，队首最近。权重一次算完（yaw/三角函数不参与比较），稳定排序保持原顺序。 */
    private static void sort(ChunkPos center) {
        final float yaw = viewYaw;
        final boolean hasYaw = !Float.isNaN(yaw);
        final double fx = hasYaw ? -Math.sin(Math.toRadians(yaw)) : 0.0;
        final double fz = hasYaw ? Math.cos(Math.toRadians(yaw)) : 0.0;
        sortBand(PENDING, center.x, center.z, hasYaw, fx, fz);
        sortBand(OUTER, center.x, center.z, hasYaw, fx, fz);
    }

    private static final class WPos {
        final ChunkPos pos;
        final long w;

        WPos(ChunkPos pos, long w) {
            this.pos = pos;
            this.w = w;
        }
    }

    private static void sortBand(java.util.List<ChunkPos> list, int cx, int cz,
                                 boolean hasYaw, double fx, double fz) {
        final int n = list.size();
        if (n < 2) {
            return;
        }
        final ArrayList<WPos> tmp = new ArrayList<>(n);
        for (ChunkPos p : list) {
            tmp.add(new WPos(p, weight(p, cx, cz, hasYaw, fx, fz)));
        }
        tmp.sort((a, b) -> Long.compare(a.w, b.w));
        for (int i = 0; i < n; i++) {
            list.set(i, tmp.get(i).pos);
        }
    }

    /**
     * 排队权重：距离，但外环（L3 环带，cheb ≥ {@link #OUTER_BAND_BONUS_FROM}）打折，
     * 让它和中环交错出队。否则内环几千个区块会把外环饿到几分钟后都轮不到，
     * 表现为"L3 随机、极慢地偶尔冒一块"。
     */
    private static long weight(ChunkPos p, int cx, int cz, boolean hasYaw, double fx, double fz) {
        long dx = p.x - cx;
        long dz = p.z - cz;
        long d2 = dx * dx + dz * dz;
        final long cheb = Math.max(Math.abs(dx), Math.abs(dz));
        long w;
        if (cheb >= OUTER_BAND_BONUS_FROM) {
            // 用"距离平方"口径做等同折扣：把 24 区块的差距减掉。
            final long d = Math.round(Math.sqrt((double) d2)) - OUTER_BAND_BONUS;
            final long dd = Math.max(0L, d);
            w = dd * dd;
        } else {
            w = d2;
        }
        // 扇区优先：正前 ±45° 先补（×0.6），背后后补（×1.25）。原地转头也是需求变化，
        // 由 LodRuntime 每 tick 把 yaw 传进来；16 扇区量化留给调用方做滞回。
        if (hasYaw && d2 > 0) {
            final double inv = 1.0 / Math.sqrt((double) d2);
            final double cos = (dx * fx + dz * fz) * inv;
            if (cos > 0.7071) {
                w = w * 3 / 5;
            } else if (cos < -0.7071) {
                w = w * 5 / 4;
            }
        }
        return w;
    }

    /** 玩家朝向（度，MC 口径：0=+Z，90=-X）。NaN 表示未知，不做扇区加权。 */
    private static volatile float viewYaw = Float.NaN;

    public static void setViewYaw(float yaw) {
        viewYaw = yaw;
    }

    /** 卸载：丢掉超出 1.4 倍半径的缓存/排队项，控制内存与“永久停留”。
     *  6 张表轮流清，每次只清一张：此前一次清 6 张要 18ms（约 139 万个键），
     *  在 10 秒周期上表现成可感知的卡顿；轮转后单次约 2–4ms，一张表最多 60 秒轮一次。 */
    private static int pruneStage;

    /** 单次清理的时间预算：旧实现一次 removeIf 整表 19ms/1.7 万键，在 10 秒周期上就是可见顿挫。 */
    private static final long PRUNE_BUDGET_NANOS = 2_000_000L;

    /** 大表的跨调用续扫游标。CHM 的迭代器是弱一致的，可以安全持有到扫完；
     *  若每次都新建迭代器从表头重扫，GEN1（数十万键）永远扫不完 ⇒ pruneStage 钉死、STEP/SEEN 永不清理。 */
    private static java.util.Iterator<Long> mapIter;
    private static int mapIterStage = -1;

    private static double dist2(int x, int z, ChunkPos c) {
        double dx = (double) (x - c.x);
        double dz = (double) (z - c.z);
        return dx * dx + dz * dz;
    }

    /** 限时遍历：删掉 stale 为真的元素，超过预算返回 false（下次从游标继续，不回头重扫）。 */
    private static <T> boolean pruneIter(java.util.Iterator<T> it, java.util.function.Predicate<T> stale, long t0) {
        int n = 0;
        while (it.hasNext()) {
            T v = it.next();
            if (stale.test(v)) {
                it.remove();
            }
            if ((++n & 511) == 0 && System.nanoTime() - t0 > PRUNE_BUDGET_NANOS) {
                return !it.hasNext();   // 恰好在最后一条超预算时，表其实已经扫完
            }
        }
        return true;
    }

    private static void prune(ChunkPos center) {
        final long t0 = System.nanoTime();
        final int gen0 = GEN.size(), gen20 = GEN2.size(), gen10 = GEN1.size(), seen0 = SEEN.size(), pend0 = PENDING.size();
        final int step0 = STEP.size();
        final double r2 = pruneRadius() * pruneRadius();
        final int stage = pruneStage % 7;
        boolean done = true;
        if (stage == 0) {
            // 小表（≤4096）：整表一次清完，实测 ≤1ms，不需要分片。
            PENDING.removeIf(p -> dist2(p.x, p.z, center) > r2);
        } else if (stage == 1) {
            OUTER.removeIf(p -> dist2(p.x, p.z, center) > r2);
        } else if (stage == 2) {
            SEEN.removeIf(key -> dist2((int) (key >> 32), (int) (long) key, center) > r2);
        } else {
            if (mapIterStage != stage) {
                mapIter = null;
                mapIterStage = stage;
            }
            final java.util.function.Predicate<Long> stale;
            if (stage == 3) {
                stale = key -> {
                    int x = (int) (key >> 32) << 3;
                    int z = (int) (long) key << 3;
                    return dist2(x >> 4, z >> 4, center) > r2;
                };
                if (mapIter == null) {
                    mapIter = GEN.keySet().iterator();
                }
            } else if (stage == 4) {
                stale = key -> {
                    int x = (int) (key >> 32) << 1;
                    int z = (int) (long) key << 1;
                    return dist2(x >> 4, z >> 4, center) > r2;
                };
                if (mapIter == null) {
                    mapIter = GEN2.keySet().iterator();
                }
            } else if (stage == 5) {
                stale = key -> {
                    int x = (int) (key >> 32);
                    int z = (int) (long) key;
                    return dist2(x >> 4, z >> 4, center) > r2;
                };
                if (mapIter == null) {
                    mapIter = GEN1.keySet().iterator();
                }
            } else {
                stale = key -> dist2((int) (key >> 32), (int) (long) key, center) > r2;
                if (mapIter == null) {
                    mapIter = STEP.keySet().iterator();
                }
            }
            done = pruneIter(mapIter, stale, t0);
            if (done) {
                mapIter = null;
                mapIterStage = -1;
            }
        }
        if (done) {
            pruneStage++;
        }
        final int removed = (gen0 - GEN.size()) + (gen20 - GEN2.size()) + (gen10 - GEN1.size())
                + (seen0 - SEEN.size()) + (pend0 - PENDING.size()) + (step0 - STEP.size());
        com.lodview.core.Diag.prune(System.nanoTime() - t0, removed, stage, done);
    }

    private static long cellKey(int x, int z, int shift) {
        return ((long) (x >> shift) << 32) ^ ((z >> shift) & 0xFFFFFFFFL);
    }

    private static long cellKey(int x, int z) {
        return cellKey(x, z, 3);
    }

    /** 诊断开关：GEN 数据染色（已关闭）。 */
    public static final boolean DEBUG_TINT = false;

    public static long dataAt(int x, int z) {
        Long near = GEN1.get(cellKey(x, z, 0));
        if (near != null) {
            return DEBUG_TINT ? (near & 0xFFFFFFFF00000000L) | 0xFF00FFL : near;
        }
        Long fine = GEN2.get(cellKey(x, z, 1));
        if (fine != null) {
            return DEBUG_TINT ? (fine & 0xFFFFFFFF00000000L) | 0xFF00FFL : fine;
        }
        Long far = GEN.get(cellKey(x, z));
        if (far == null) {
            return -1L;
        }
        return DEBUG_TINT ? (far & 0xFFFFFFFF00000000L) | 0x00FFFFL : far;
    }

    public static void reset() {
        synchronized (STATE_LOCK) {
            resetLocked();
        }
    }

    private static void resetLocked() {
        EPOCH.incrementAndGet();
        // 旧世界里已完成但还没消费的 READY：把票还给它们原来的层，再丢弃。
        Ready r;
        while ((r = READY.poll()) != null) {
            releaseTicket(r.level(), r.pos());
        }
        INFLIGHT.set(0);
        PENDING.clear();
        OUTER.clear();
        SEEN.clear();
        STEP.clear();
        GEN.clear();
        GEN2.clear();
        GEN1.clear();
        READY.clear();
        mapIter = null;
        mapIterStage = -1;
        dropped = 0;
        fast = 0;
        extractCalls = 0;
        extractNull = 0;
        extractWrites = 0;
        done = 0;
        failed = 0;
        loadsSinceSort = 0;
        sortNeeded = false;
        lastRequest = 0L;
        lastPcx = Integer.MIN_VALUE;
        lastPcz = Integer.MIN_VALUE;
    }

    public static String status() {
        final int pending;
        synchronized (STATE_LOCK) {
            pending = PENDING.size();
        }
        return "pending=" + pending + " seen=" + SEEN.size() + " cells=" + (GEN.size() + GEN2.size() + GEN1.size())
                + " done=" + done + " failed=" + failed + " inflight=" + INFLIGHT.get();
    }
}

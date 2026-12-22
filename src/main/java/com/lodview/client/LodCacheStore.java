package com.lodview.client;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

import com.lodview.core.LodCache;
import com.lodview.core.TileSnapshot;

import net.minecraft.client.Minecraft;
import net.minecraft.client.multiplayer.ServerData;
import net.minecraft.world.level.storage.LevelResource;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 磁盘 LOD 缓存（P2）。只负责“文件 ↔ 快照”，不碰 store、不碰 GL。
 *
 * <p>安全原则：缓存永远只是<b>候选数据</b>。读回的东西由调用方按 {@code State.GEN} 提交给 store，
 * 写入口的等级守卫会把 LIVE/REGION 拦在上面，所以缓存盖不过真值。
 *
 * <p><b>按 cell 隔离</b>：同一 tx/tz 在 cell=1（L2，32 格 tile）与 cell=2（L3，64 格 tile）
 * 下覆盖的世界范围差一倍。文件名与内存键都带 cell，读写各走各的命名空间；
 * 旧格式（cell-blind、FORMAT=1）读不到就重新生成，不做迁移。
 *
 * <p>目录：{@code <gameDir>/twm-cache/<worldKey>/c<cell>_<tx>_<tz>.bin}，每个 tile 约 8–9 KB。
 */
public final class LodCacheStore {

    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");

    /** 正常 2 线程；≤4 核设备收为 1 线程，避免低配机上后台线程互相抢核。 */
    private static final int IO_THREADS = Runtime.getRuntime().availableProcessors() <= 4 ? 1 : 2;
    private static final ExecutorService IO = Executors.newFixedThreadPool(IO_THREADS, r -> {
        final Thread t = new Thread(r, "TWM-cache");
        t.setDaemon(true);
        return t;
    });
    /** 同一 tile 文件的读写互斥（分 64 条带，避免双 IO 线程并发读写同一文件造成撕裂）。 */
    private static final Object[] FILE_LOCKS = new Object[64];
    static {
        for (int i = 0; i < FILE_LOCKS.length; i++) {
            FILE_LOCKS[i] = new Object();
        }
    }

    /** 一个读回的 tile：带 cell（决定它属于哪一层）与请求时的世界代次 epoch。 */
    public record Entry(int cell, TileSnapshot snap, int epoch) {
    }

    /** 请求状态机：在途去重、TRIED、请求代次、连续 IO 失败计数。key 含 cell。 */
    private static final com.lodview.core.CacheRequestTable TABLE = new com.lodview.core.CacheRequestTable();
    /** 换世界计数：LodRuntime 用它重置“从近到远”的预热游标。 */
    private static final java.util.concurrent.atomic.AtomicInteger EPOCH =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 观测计数：请求过多少、真正读到多少、跳过多少（文件不存在/过期/坏）。 */
    private static final java.util.concurrent.atomic.AtomicInteger REQUESTS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger HITS =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger MISSES =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger SAVES =
            new java.util.concurrent.atomic.AtomicInteger();
    /** 读回、等客户端线程应用的快照（带 cell）。 */
    private static final ConcurrentLinkedQueue<Entry> LOADED = new ConcurrentLinkedQueue<>();
    /** 本世界是否已算过目录（换世界要重置）。 */
    private static volatile long world;
    private static volatile Path dir;
    /** 已经尝试过初始化的 worldKey；目录创建失败时不每 tick 重试/刷日志。 */
    private static volatile long attemptedWorld = Long.MIN_VALUE;

    private LodCacheStore() {
    }

    /** 世界身份：维度 + 存档目录/服务器地址。变化时清空状态。 */
    public static long worldKey(Minecraft mc) {
        final String dim = mc.level == null ? "none" : mc.level.dimension().location().toString();
        String where = "client";
        try {
            if (mc.getSingleplayerServer() != null) {
                where = mc.getSingleplayerServer().getWorldPath(LevelResource.ROOT).toAbsolutePath().toString();
            } else {
                final ServerData server = mc.getCurrentServer();
                if (server != null) {
                    where = server.ip;
                }
            }
        } catch (RuntimeException ignored) {
            // 单人世界还没起来：用默认身份，等下一 tick 再算
        }
        return ((long) dim.hashCode() << 32) ^ (where.hashCode() & 0xffffffffL);
    }

    /** 客户端线程每 tick 调一次：世界变了就换目录。 */
    public static void ensureWorld(Minecraft mc) {
        final long w = worldKey(mc);
        if (w == attemptedWorld) {
            return;
        }
        attemptedWorld = w;
        world = w;
        EPOCH.incrementAndGet();
        TABLE.clear();
        LOADED.clear();
        // D：观测计数按世界清零，避免跨存档累计的 cache= 读数误导。
        REQUESTS.set(0);
        HITS.set(0);
        MISSES.set(0);
        SAVES.set(0);
        dir = mc.gameDirectory.toPath().resolve("twm-cache")
                .resolve(String.format(Locale.ROOT, "%016x", w));
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.warn("[TWM] 无法创建缓存目录 {}：{}", dir, e.toString());
            dir = null;
        }
    }

    /** 请求读一个 tile（幂等；文件不存在时自然什么也不发生）。 */
    public static void requestLoad(int cell, int tx, int tz) {
        final Path d = dir;
        if (d == null) {
            return;
        }
        final long k = key(cell, tx, tz);
        if (TABLE.isTried(k)) {
            return;
        }
        final long gen = TABLE.begin(k);
        if (gen == 0L) {
            return;
        }
        REQUESTS.incrementAndGet();
        // 请求时就把世界身份/代次固定下来：IO 回来时世界可能已经换了。
        final long w = world;
        final int epoch = EPOCH.get();
        IO.execute(() -> {
            if (!TABLE.isCurrent(k, gen)) {
                return; // 已被 release/reset 作废：不得改任何状态
            }
            try {
                final Path f = d.resolve(file(cell, tx, tz));
                byte[] data = null;
                final Object lock = FILE_LOCKS[(int) ((k ^ (k >>> 32)) & 63L)];
                synchronized (lock) {
                    if (Files.isRegularFile(f)) {
                        data = Files.readAllBytes(f);
                    }
                }
                if (data == null) {
                    if (!TABLE.finish(k, gen)) {
                        return;
                    }
                    MISSES.incrementAndGet();
                    return;
                }
                if (EPOCH.get() != epoch || !TABLE.isCurrent(k, gen)) {
                    return; // 旧世界的结果直接丢弃，别灌进新世界
                }
                final TileSnapshot snap = LodCache.decode(data, w, cell);
                if (snap == null) {
                    if (!TABLE.finish(k, gen)) {
                        return;
                    }
                    MISSES.incrementAndGet(); // 旧格式/过期逻辑版本/坏文件：当作没有
                    // 坏文件保持 TRIED：不再本会话反复解码同一份坏数据；文件被重写时 submitSave 会撤销 TRIED。
                    return;
                }
                if (EPOCH.get() != epoch || !TABLE.finish(k, gen)) {
                    return;
                }
                HITS.incrementAndGet();
                LOADED.add(new Entry(cell, snap, epoch));
            } catch (IOException | RuntimeException e) {
                if (EPOCH.get() != epoch || !TABLE.fail(k, gen)) {
                    return;
                }
                LOG.debug("[TWM] 缓存读取失败 (c{}, {},{}): {}", cell, tx, tz, e.toString());
            }
        });
    }

    /** Diagnostic: number of decoded snapshots waiting for the client thread. */
    public static int loadedSize() {
        return LOADED.size();
    }

    /** 客户端线程：取出读回的 tile（调用方负责写进对应层的 store）。 */
    public static List<Entry> drainLoaded(int limit) {
        final List<Entry> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            final Entry s = LOADED.poll();
            if (s == null) {
                break;
            }
            out.add(s);
        }
        return out;
    }

    /**
     * 写一个 tile 的缓存（每次都覆盖写，不做“已存在就跳过”）。
     *
     * <p>刻意不加存在性检查：省下的那次 stat 很小，但会让“数据后来变好了”的 tile
     * 永远写不进缓存（首写时往往还是 GEN 粗数据）。覆盖写只有几十 KB/秒。
     */
    public static void submitSave(int cell, TileSnapshot snap) {
        final Path d = dir;
        if (d == null || snap == null) {
            return;
        }
        final long w = world;
        final int ep = EPOCH.get();
        IO.execute(() -> {
            if (ep != EPOCH.get()) {
                return; // 换世界后迟到任务作废
            }
            try {
                final byte[] data = LodCache.encode(w, cell, snap);
                if (data == null) {
                    return;
                }
                final Path f = d.resolve(file(cell, snap.tx(), snap.tz()));
                final long k = key(cell, snap.tx(), snap.tz());
                final Object lock = FILE_LOCKS[(int) ((k ^ (k >>> 32)) & 63L)];
                synchronized (lock) {
                    Files.write(f, data);
                }
                SAVES.incrementAndGet();
                // 刚写出的文件允许被再读一次（例如写完后立刻传送回来），
                // 否则 TRIED 会把它记成“这个会话已经试过了”。
                TABLE.release(k);
            } catch (IOException | RuntimeException e) {
                LOG.debug("[TWM] 缓存写入失败 (c{}, {},{}): {}", cell, snap.tx(), snap.tz(), e.toString());
            }
        });
    }

    /** 换世界计数（0 表示还没进过世界）。 */
    public static int epoch() {
        return EPOCH.get();
    }

    /** HUD 用：命中/请求 + 写入数。 */
    public static String statsLine() {
        return "cache=" + HITS.get() + "/" + REQUESTS.get() + " save=" + SAVES.get();
    }

    /**
     * 换世界/传送：清空请求状态并使在途 IO 作废（不清统计与目录）。
     * 调用方无需自己动 REQUESTED/TRIED/LOADED。
     */
    public static void resetRequests() {
        EPOCH.incrementAndGet();
        TABLE.clear();
        LOADED.clear();
    }

    public static void reset() {
        resetRequests();
        REQUESTS.set(0);
        HITS.set(0);
        MISSES.set(0);
        SAVES.set(0);
        dir = null;
        world = 0;
        attemptedWorld = Long.MIN_VALUE;
    }

    /** tile 被淘汰：允许以后重新读盘。否则走回来时 TRIED 会永久挡住，形成空洞。 */
    public static void release(int cell, int tx, int tz) {
        TABLE.release(key(cell, tx, tz));
    }

    /** 内存键：8 位 cell + 28 位 tx + 28 位 tz（±1.34 亿方块，远超任何视距）。 */
    private static long key(int cell, int tx, int tz) {
        return ((long) (cell & 0xFF) << 56)
                | ((long) (tx & 0xFFFFFFF) << 28)
                | (tz & 0xFFFFFFFL);
    }

    private static String file(int cell, int tx, int tz) {
        return "c" + cell + "_" + tx + "_" + tz + ".bin";
    }
}

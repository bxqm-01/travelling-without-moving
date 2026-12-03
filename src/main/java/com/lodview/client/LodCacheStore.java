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
 * <p>安全原则：缓存永远只是**候选数据**。读回的东西由调用方按 {@code State.GEN}
 * 提交给 store，写入口的等级守卫会把 LIVE/REGION 挡在上面，所以缓存盖不过真值。
 *
 * <p>目录：{@code <gameDir>/lodview-cache/<worldKey>/<tx>_<tz>.bin}，每个 tile 约 8–9 KB。
 */
public final class LodCacheStore {

    private static final Logger LOG = LoggerFactory.getLogger("LodView");

    /** 单线程 IO：读盘/写盘都不占客户端线程。 */
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        final Thread t = new Thread(r, "LodView-cache");
        t.setDaemon(true);
        return t;
    });

    /** 已请求、尚未读回的 tile（避免重复排队）。 */
    private static final Set<Long> REQUESTED = ConcurrentHashMap.newKeySet();
    /** 每个 tile 每个世界只尝试读一次：否则缺文件的 tile 会每 tick 重新 stat+REQUESTS，白烧 IO 与计数。 */
    private static final Set<Long> TRIED = ConcurrentHashMap.newKeySet();
    /** 换世界计数：LodRuntime 用它重置“从近到远”的预热游标。 */
    private static final java.util.concurrent.atomic.AtomicInteger EPOCH = new java.util.concurrent.atomic.AtomicInteger();
    /** 观测计数：请求过多少、真正读到多少、跳过多少（文件不存在/过期/坏）。 */
    private static final java.util.concurrent.atomic.AtomicInteger REQUESTS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger HITS = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger MISSES = new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger SAVES = new java.util.concurrent.atomic.AtomicInteger();
    /** 读回、等客户端线程应用的快照。 */
    private static final ConcurrentLinkedQueue<TileSnapshot> LOADED = new ConcurrentLinkedQueue<>();
    /** 本世界是否已算过目录（换世界要重置）。 */
    private static volatile long world;
    private static volatile Path dir;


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
        if (w == world && dir != null) {
            return;
        }
        world = w;
        EPOCH.incrementAndGet();
        REQUESTED.clear();
        TRIED.clear();
        LOADED.clear();
        dir = mc.gameDirectory.toPath().resolve("lodview-cache")
                .resolve(String.format(Locale.ROOT, "%016x", w));
        try {
            Files.createDirectories(dir);
        } catch (IOException e) {
            LOG.warn("[LodView] 无法创建缓存目录 {}：{}", dir, e.toString());
            dir = null;
        }
    }

    /** 请求读一个 tile（幂等；文件不存在时自然什么也不发生）。 */
    public static void requestLoad(int tx, int tz) {
        final Path d = dir;
        if (d == null) {
            return;
        }
        final long k = key(tx, tz);
        if (!TRIED.add(k)) {
            return;
        }
        REQUESTS.incrementAndGet();
        if (!REQUESTED.add(k)) {
            return;
        }
        // 请求时就把世界身份/代次固定下来：IO 回来时世界可能已经换了。
        final long w = world;
        final int epoch = EPOCH.get();
        IO.execute(() -> {
            try {
                final Path f = d.resolve(tx + "_" + tz + ".bin");
                if (!Files.isRegularFile(f)) {
                    MISSES.incrementAndGet();
                    return;
                }
                final byte[] data = Files.readAllBytes(f);
                if (EPOCH.get() != epoch) {
                    return; // 旧世界的结果直接丢弃，别灌进新世界
                }
                final TileSnapshot snap = LodCache.decode(data, w);
                if (snap == null) {
                    MISSES.incrementAndGet(); // 旧格式/过期逻辑版本/坏文件：当作没有
                    REQUESTED.remove(k); // 允许以后（文件被重写后）再读一次
                    TRIED.remove(k);     // TRIED 必须在“失败”时也撤销，否则本会话永久 miss
                    return;
                }
                HITS.incrementAndGet();
                LOADED.add(snap);
                REQUESTED.remove(k);
            } catch (IOException | RuntimeException e) {
                REQUESTED.remove(k);
                LOG.debug("[LodView] 缓存读取失败 ({},{}): {}", tx, tz, e.toString());
            }
        });
    }

    /** 客户端线程：取出读回的 tile（调用方负责写进 store）。 */
    /** Diagnostic: number of decoded snapshots waiting for the client thread. */
    public static int loadedSize() {
        return LOADED.size();
    }

    public static List<TileSnapshot> drainLoaded(int limit) {
        final List<TileSnapshot> out = new ArrayList<>(limit);
        for (int i = 0; i < limit; i++) {
            final TileSnapshot s = LOADED.poll();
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
    public static void submitSave(TileSnapshot snap) {
        final Path d = dir;
        if (d == null || snap == null) {
            return;
        }
        final byte[] data = LodCache.encode(world, snap);
        if (data == null) {
            return;
        }
        IO.execute(() -> {
            try {
                final Path f = d.resolve(snap.tx() + "_" + snap.tz() + ".bin");
                Files.write(f, data);
                SAVES.incrementAndGet();
                // 刚写出的文件允许被再读一次（例如写完后立刻传送回来），
                // 否则 TRIED 会把它记成“这个会话已经试过了”。
                TRIED.remove(key(snap.tx(), snap.tz()));
            } catch (IOException | RuntimeException e) {
                LOG.debug("[LodView] 缓存写入失败 ({},{}): {}", snap.tx(), snap.tz(), e.toString());
            }
        });
    }

    /** 该 tile 是否已经请求过（HUD 诊断用）。 */
    public static int pendingLoads() {
        return REQUESTED.size();
    }

    /** 换世界计数（0 表示还没进过世界）。 */
    public static int epoch() {
        return EPOCH.get();
    }

    /** HUD 用：命中/请求 + 写入数。 */
    public static String statsLine() {
        return "cache=" + HITS.get() + "/" + REQUESTS.get() + " save=" + SAVES.get();
    }

    public static void reset() {
        REQUESTED.clear();
        TRIED.clear();
        LOADED.clear();
        dir = null;
        world = 0;
    }

    private static long key(int tx, int tz) {
        return com.lodview.core.TileKey.of(tx, tz);
    }


}

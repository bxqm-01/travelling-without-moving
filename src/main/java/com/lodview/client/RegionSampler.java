package com.lodview.client;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.HashMap;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import com.lodview.core.ColumnView;
import com.lodview.core.State;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.Blocks;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.world.level.storage.LevelResource;

/**
 * 只用于"视距之外"的测试：直接读存档 region 文件，拿客户端没加载区块的
 * 高度（Heightmaps.WORLD_SURFACE）和地表方块。
 * 只覆盖探索过的区块；没探索过的返回 -1，由调用方跳过。
 *
 * 关键点：缓存的是**每区块 256 列压好的数据**，不是整个 CompoundTag。
 * 整个 tag 一条 50–200KB，1500 个 tile 需要几千个区块，旧实现 1024 条就清空
 * → 反复重读 + 构建失败，表现为外环永远补不齐。
 */
public final class RegionSampler {
    private RegionSampler() {
    }

    private static boolean tried;
    private static Path regionDir;
    /**
     * 目录代次：reset()/换世界时自增。IO 线程读盘回来时若代次已变，结果整份丢弃，
     * 更不能写 MISSING——否则会把“上一局/上一维度没有这个文件”记成本局永久缺失。
     */
    private static final java.util.concurrent.atomic.AtomicLong GENERATION =
            new java.util.concurrent.atomic.AtomicLong();
    /** 当前 regionDir 对应的世界身份（路径字符串）：换存档必须换缓存。 */
    private static String worldKey;
    /** region 里的高度是相对 minY 的；取方块时必须换回绝对 y。 */
    private static int minY = -64;
    /** 读盘完成回调（区块坐标）：让 LOD 把该区块覆盖的 tile 重新读一遍。 */
    private static volatile java.util.function.BiConsumer<Integer, Integer> onLoaded;

    /**
     * 主线程绝不能读盘：异步读盘，主线程只取已完成的结果。
     * 2–4 线程：NBT 解压/解码在 RAF_LOCK 之外并发；文件句柄/区块头位图仍由 RAF_LOCK
     * 串行保护。按核数自动取（4 核→2，8 核及以上→4），避免低配机与聚合包抢线程。
     */
    private static final int IO_THREADS =
            Math.max(2, Math.min(4, Runtime.getRuntime().availableProcessors() / 2));
    private static final java.util.concurrent.atomic.AtomicInteger IO_THREAD_COUNTER =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final ExecutorService IO = Executors.newFixedThreadPool(IO_THREADS, r -> {
        Thread t = new Thread(r, "TWM-region-io-" + IO_THREAD_COUNTER.incrementAndGet());
        t.setDaemon(true);
        return t;
    });
    /** 每区块 256 列：heightRel << 40 | stateId << 24 | depth << 8 | water；LRU 淘汰，避免整表清空抖动。 */
    private static final int CACHE_CHUNKS = cacheChunksFor(Runtime.getRuntime().maxMemory());
    private static int cacheChunksFor(long maxMemory) {
        final long mib = 1024L * 1024L;
        if (maxMemory <= 2560L * mib) {
            return 8192;
        }
        if (maxMemory <= 4096L * mib) {
            return 16384;
        }
        return 24576;
    }
    private static final Map<Long, long[]> CACHE = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, long[]> eldest) {
                    return size() > CACHE_CHUNKS;
                }
            });
    private static final Set<Long> PENDING = ConcurrentHashMap.newKeySet();
    /**
     * 每区块失效代次：invalidate 时自增；在途读盘完成时若代次已变就丢弃，
     * 防止区块卸载/方块编辑前发出的旧读盘结果回写覆盖新缓存。
     */
    private static final Map<Long, Integer> CHUNK_STAMPS = new ConcurrentHashMap<>();
    /** 确认不存在的区块：key → 过期时间(ns)。按 TTL 逐块过期，不再每 10 秒整表清空造成重读风暴。 */
    private static final Map<Long, Long> MISSING = new ConcurrentHashMap<>();
    private static final int MAX_PENDING = 4096;
    private static final long MISSING_TTL_NANOS = 60_000_000_000L;
    /** 读盘失败（IOException/NBT 损坏等，可重试）：key → 允许重试的时间戳(ns)。与 MISSING 分开。 */
    private static final Map<Long, Long> READ_FAILED = new ConcurrentHashMap<>();
    /** 读盘成功过的 region 文件（rx,rz）：避免同一 region 的每个区块都 Files.isRegularFile。 */
    private static final Set<Long> REGION_PRESENT = ConcurrentHashMap.newKeySet();
    /** 确认不存在的 region 文件（rx,rz）→ 过期时间(ns)：文件可能之后才被存盘创建。 */
    private static final Map<Long, Long> REGION_MISSING = new ConcurrentHashMap<>();
    private static final long REGION_MISSING_TTL_NANOS = 60_000_000_000L;
    /** 最近读过的 region 文件句柄（LRU，仅 IO 线程使用；换世界 reset 时关闭）。 */
    private static final int MAX_REGION_HANDLES = 8;
    private static final Map<Long, RandomAccessFile> REGION_HANDLES =
            new java.util.LinkedHashMap<>(16, 0.75f, true);
    private static final Object RAF_LOCK = new Object();
    /**
     * region 文件 4KB 头的占用位图（每 region 1024 位）。很多 region 文件存在、但里面大量区块
     * 未生成（未探索区）；没有位图时每个缺失区块都要 seek+读一次 4 字节头。这里一次读 4KB，
     * 之后 1024 个区块的存在性判断都在内存里完成；文件长度变化或 TTL 到期会重读。
     */
    private static final int MAX_REGION_HEADERS = 64;
    private static final long REGION_HEADER_TTL_NANOS = 2_000_000_000L;
    private static final Map<Long, RegionHeader> REGION_HEADERS =
            new java.util.LinkedHashMap<>(32, 0.75f, true);
    private static final class RegionHeader {
        final long length;
        final long[] occupied;
        final long loadedAt;
        RegionHeader(long length, long[] occupied, long loadedAt) {
            this.length = length;
            this.occupied = occupied;
            this.loadedAt = loadedAt;
        }
        boolean present(int index) {
            return (occupied[index >>> 6] & (1L << (index & 63))) != 0L;
        }
    }

    /** 换世界/退出时清空，避免旧存档的区块数据串到新存档。 */
    public static void reset() {
        CACHE.clear();
        PENDING.clear();
        MISSING.clear();
        READ_FAILED.clear();
        CHUNK_STAMPS.clear();
        REGION_PRESENT.clear();
        REGION_MISSING.clear();
        closeRegionHandles();
        // 关键：tried/regionDir 必须一起清。否则单机 A→B 换存档后 init 直接 return，
        // regionDir 仍指 A，会以 REGION 级读到旧世界的 mca 并压过 GEN。
        tried = false;
        regionDir = null;
        worldKey = null;
        GENERATION.incrementAndGet();
    }

    /**
     * 区块内容已变（卸载时已写盘/方块被改）：丢掉该区块的 region 缓存、缺失与失败标记，
     * 并让在途旧读盘结果失效，下一次查该区块会重新读盘。主线程调用。
     */
    public static void invalidate(int cx, int cz) {
        final long key = ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
        CACHE.remove(key);
        MISSING.remove(key);
        READ_FAILED.remove(key);
        CHUNK_STAMPS.merge(key, 1, Integer::sum);
    }

    /**
     * region 文件所在维度子目录：主世界在存档根，下界 {@code DIM-1}，末地 {@code DIM1}，
     * 自定义维度在 {@code dimensions/<ns>/<path>}。以前一律读根目录的 region，
     * 下界/末地会拿主世界的 mca 当 REGION 级真值，画面直接串台。
     */
    private static String dimensionFolder(net.minecraft.world.level.Level level) {
        if (level == null) {
            return "";
        }
        var key = level.dimension().location();
        if ("minecraft".equals(key.getNamespace())) {
            return switch (key.getPath()) {
                case "the_nether" -> "DIM-1";
                case "the_end" -> "DIM1";
                default -> "";
            };
        }
        return "dimensions/" + key.getNamespace() + "/" + key.getPath();
    }

    /** 注册读盘完成回调（区块坐标）。 */
    public static void setLoadListener(java.util.function.BiConsumer<Integer, Integer> listener) {
        onLoaded = listener;
    }

    /** 定期放掉"缺失"标记：玩家刚跑过的区块可能这之后才写进 region 文件。 */
    public static void expireMissing() {
        final long now = System.nanoTime();
        MISSING.entrySet().removeIf(e -> e.getValue() <= now);
        READ_FAILED.entrySet().removeIf(e -> e.getValue() <= now);
        REGION_MISSING.entrySet().removeIf(e -> e.getValue() <= now);
    }

    static int cacheSize() {
        return CACHE.size();
    }

    static int missingCount() {
        return MISSING.size();
    }

    /** Diagnostic: one-line sizes of the sampler-side collections. */
    public static String memStats() {
        return "region=" + CACHE.size() + "/missing=" + MISSING.size() + "/pending=" + PENDING.size();
    }

    static int pendingCount() {
        return PENDING.size();
    }

    /** region 兜底是否可用（只有单机/局域网且能定位到存档目录时可用）。 */
    static boolean isAvailable(Minecraft mc) {
        init(mc);
        return regionDir != null;
    }

    /** 该列所在区块是否已确认「region 里没有」（读过了，确实没有）。 */
    static boolean isMissing(Minecraft mc, int x, int z) {
        init(mc);
        long key = ((long) (x >> 4) << 32) ^ ((z >> 4) & 0xFFFFFFFFL);
        final Long until = MISSING.get(key);
        return until != null && until > System.nanoTime();
    }

    private static void init(Minecraft mc) {
        // minY 随维度变化（主世界 -64 / 下界 0），每次都要刷新；它不影响缓存内容。
        if (mc.level != null) {
            minY = mc.level.getMinBuildHeight();
        }
        if (tried) {
            return;
        }
        try {
            var server = mc.getSingleplayerServer();
            // 多人/服务端未就绪：不要置 tried，否则 region 在本进程内永久不可用。
            if (server == null) {
                return;
            }
            final Path dir = server.getWorldPath(LevelResource.ROOT)
                    .resolve(dimensionFolder(mc.level))
                    .resolve("region");
            final String key = dir.toAbsolutePath().toString();
            if (!key.equals(worldKey)) {
                // 换了存档/换了世界：旧缓存一律作废。
                CACHE.clear();
                PENDING.clear();
                MISSING.clear();
                READ_FAILED.clear();
                CHUNK_STAMPS.clear();
                REGION_PRESENT.clear();
                REGION_MISSING.clear();
                closeRegionHandles();
                GENERATION.incrementAndGet();
                worldKey = key;
            }
            regionDir = dir;
            tried = true; // 只有在真正解析成功后才算“试过”
        } catch (Throwable ignored) {
            regionDir = null;
        }
    }

    static int minY() {
        return minY;
    }

    /** L2 贴图层要用：原始列数据 relHeight<<40 | stateId<<16 | depth<<8 | water，未探索返回 -1。 */
    static long rawColumn(Minecraft mc, int x, int z) {
        init(mc);
        if (regionDir == null || mc.level == null) {
            return -1L;
        }
        long[] cols = chunk(x >> 4, z >> 4);
        if (cols == null) {
            return -1L;
        }
        long col = cols[(z & 15) * 16 + (x & 15)];
        return col == 0L ? -1L : col;
    }

    /** @return height &lt;&lt; 32 | rgb，未探索/读不到返回 -1。P4：render 包注入用，故放开为 public。 */
    public static long sample(Minecraft mc, int x, int z) {
        init(mc);
        if (regionDir == null || mc.level == null) {
            return -1L;
        }
        int cx = x >> 4;
        int cz = z >> 4;
        long[] cols = chunk(cx, cz);
        if (cols == null) {
            return -1L;
        }
        long col = cols[(z & 15) * 16 + (x & 15)];
        if (col == 0L) {
            return -1L;
        }
        int minY = mc.level.getMinBuildHeight();
        int relH = (int) (col >>> 48);
        int stateId = (int) ((col >>> 16) & 0xFFFFFF);
        int depth = (int) ((col >>> 8) & 0xFF);
        boolean water = (col & 1L) != 0L;
        int h = minY + relH;
        int rgb;
        if (water) {
            rgb = regionWaterColor(Math.max(1, depth));
        } else {
            BlockState state = Block.stateById(stateId);
            rgb = colorForRegion(state);
        }
        // 自发光方块保留真实贴图色；亮不亮交给光照（白天不加、夜里 block light 顶起来）。
        // bit 24 单独存「这一列有光源方块」标记（rgb 只占 0..23），
        // 不能直接让调用方 region & 2 判断——那会撞上 rgb 的蓝通道最低位，导致整片变亮
        long emissive = (col & 2L) != 0L ? (1L << 24) : 0L;
        // bits 40..47 是读盘时铺好的方块光（岩浆/光源 0..15）；0 表示没有，退回旧口径天空 15。
        int packed = (int) ((col >>> 40) & 0xFF);
        if (packed == 0) {
            packed = 0x0F;
        }
        return com.lodview.core.Column.build(h, (packed >> 4) & 0xF, packed & 0xF,
                (int) (emissive | rgb));
    }

    /**
     * U5：批量取一行 region 列（世界 z 固定，沿 +X 以 step 为步长取 count 列）。
     * 只处理 {@code needMask} 置位的槽；命中写入 {@code out[i]}（State.REGION）并在返回值里置位。
     * 同一区块的多列只做一次 {@link #chunk(int,int)} 查找；解码语义与 {@link #sample} 完全一致。
     */
    public static long sampleRow(Minecraft mc, int wx0, int wz, int step, int count, long needMask, ColumnView[] out) {
        if (count <= 0 || count > 62 || out == null || out.length < count) {
            return 0L;
        }
        init(mc);
        if (regionDir == null || mc.level == null) {
            return 0L;
        }
        final int levelMinY = mc.level.getMinBuildHeight();
        final int cz = wz >> 4;
        final int lz = wz & 15;
        long hits = 0L;
        int lastCx = Integer.MIN_VALUE;
        int lastCz = Integer.MIN_VALUE;
        long[] cols = null;
        for (int i = 0; i < count; i++) {
            if ((needMask & (1L << i)) == 0L) {
                continue;
            }
            final int wx = wx0 + i * step;
            final int cx = wx >> 4;
            if (cx != lastCx || cz != lastCz) {
                cols = chunk(cx, cz);
                lastCx = cx;
                lastCz = cz;
            }
            if (cols == null) {
                continue;
            }
            final long col = cols[lz * 16 + (wx & 15)];
            if (col == 0L) {
                continue;
            }
            out[i] = viewOf(col, levelMinY);
            hits |= 1L << i;
        }
        return hits;
    }

    /** 单列解码：与 {@link #sample} 同口径（颜色去掉 bit24 标记，光照 0 回退 0x0F）。 */
    private static ColumnView viewOf(long col, int minY) {
        int relH = (int) (col >>> 48);
        int stateId = (int) ((col >>> 16) & 0xFFFFFF);
        int depth = (int) ((col >>> 8) & 0xFF);
        boolean water = (col & 1L) != 0L;
        int h = minY + relH;
        int rgb;
        if (water) {
            rgb = regionWaterColor(Math.max(1, depth));
        } else {
            BlockState state = Block.stateById(stateId);
            rgb = colorForRegion(state);
        }
        int packed = (int) ((col >>> 40) & 0xFF);
        if (packed == 0) {
            packed = 0x0F;
        }
        return new ColumnView(h, rgb & 0x00FFFFFF, packed, State.REGION);
    }

    /** 深水压暗：与 LIVE/GEN 共用 {@link BlockColor#water(int)}，三路同色。 */
    private static int regionWaterColor(int depth) {
        return BlockColor.water(depth);
    }

    /** 无贴图色可用时的兜底：贴图平均色×默认 tint；失败再退地图色/中灰。 */
    private static int colorForRegion(BlockState state) {
        try {
            int c = BlockColor.region(state) & 0x00FFFFFF;
            if (c != 0) {
                return c;
            }
        } catch (Throwable ignored) {
            // 落到地图色
        }
        int c = state.getMapColor(net.minecraft.world.level.EmptyBlockGetter.INSTANCE,
                net.minecraft.core.BlockPos.ZERO).col & 0x00FFFFFF;
        return c == 0 ? 0x808080 : c;
    }

    private static long[] chunk(int cx, int cz) {
        long key = ((long) cx << 32) ^ (cz & 0xFFFFFFFFL);
        long[] hit = CACHE.get(key);
        if (hit != null) {
            return hit;
        }
        final Long missingUntil = MISSING.get(key);
        if (missingUntil != null) {
            if (missingUntil > System.nanoTime()) {
                return null;
            }
            MISSING.remove(key);
        }
        final Long retryAt = READ_FAILED.get(key);
        if (retryAt != null) {
            if (System.nanoTime() < retryAt) {
                return null;
            }
            READ_FAILED.remove(key);
        }
        // 目录与代次都在主线程取快照：IO 途中 reset()/换世界不会把结果写回错的世界。
        final Path dir = regionDir;
        if (dir == null) {
            return null;
        }
        final long gen = GENERATION.get();
        final int stamp = CHUNK_STAMPS.getOrDefault(key, 0);
        if (PENDING.size() >= MAX_PENDING) {
            return null;
        }
        if (PENDING.add(key)) {
            final int taskMinY = minY;
            IO.execute(() -> {
                try {
                    long[] data = readChunkData(dir, cx, cz, taskMinY);
                    if (gen != GENERATION.get()) {
                        return; // 旧世界/旧维度的结果：丢弃，不写缓存也不写 MISSING
                    }
                    if (CHUNK_STAMPS.getOrDefault(key, 0) != stamp) {
                        return; // 读盘期间该区块被失效（卸载/方块编辑）：丢弃旧结果
                    }
                    if (data != null) {
                        CACHE.put(key, data);
                        READ_FAILED.remove(key);
                        // 读到真值必须通知：否则这一块永远停在 GEN/INTERP，直到玩家走近。
                        final var cb = onLoaded;
                        if (cb != null) {
                            cb.accept(cx, cz);
                        }
                    } else {
                        MISSING.put(key, System.nanoTime() + MISSING_TTL_NANOS);
                    }
                } catch (ReadFailure ignored) {
                    if (gen == GENERATION.get()) {
                        READ_FAILED.put(key, System.nanoTime() + 2_000_000_000L);
                    }
                } finally {
                    PENDING.remove(key);
                }
            });
        }
        return null;
    }

    /** 在 IO 线程把整个区块压成 256 列，主线程只做颜色查表。 */
    private static long[] readChunkData(Path dir, int cx, int cz, int levelMinY) {
        try {
            CompoundTag tag = readChunk(dir, cx, cz);
            if (tag == null) {
                return null;
            }
            CompoundTag heightmaps = tag.getCompound("Heightmaps");
            long[] hm = heightmaps.getLongArray("WORLD_SURFACE");
            long[] motion = heightmaps.getLongArray("MOTION_BLOCKING");
            if (hm.length == 0 && motion.length == 0) {
                return null;
            }
            long[] floorHm = heightmaps.getLongArray("OCEAN_FLOOR");
            int perLong = 64 / 9;
            long[] out = new long[256];
            int[] lamps = new int[256];
            boolean anyLamp = false;
            HashMap<Integer, SectionView> sections = readSections(tag);
            for (int i = 0; i < 256; i++) {
                int lx = i & 15;
                int lz = i >> 4;
                // 地表方块按原版高度图取，自己不再下探：MOTION_BLOCKING 已经跳过花草/雪层/水。
                int yMotion = motion.length > 0 ? levelMinY + heightAt(motion, i, perLong) - 1 : levelMinY;
                int yWorld = hm.length > 0 ? levelMinY + heightAt(hm, i, perLong) - 1 : yMotion;
                int stateY = yMotion;
                final SectionView topSection = sections.get(Math.floorDiv(yWorld, 16));
                if (topSection != null) {
                    final int topPi = paletteIndex(topSection, lx, yWorld, lz);
                    if (topSection.snow()[topPi]) {
                        stateY = yWorld;
                    }
                }
                final SectionView section = sections.get(Math.floorDiv(stateY, 16));
                if (section == null) {
                    out[i] = 0L;
                    continue;
                }
                final int pi = paletteIndex(section, lx, stateY, lz);
                final int stateId = section.stateIds()[pi];
                if (stateId < 0) {
                    out[i] = 0L;
                    continue;
                }
                // 顺手记录这一列有没有光源方块（火把/灯笼/岩浆…）：region 里没有光照数据，
                // 但夜里远处的灯光是玩家定位的重要线索，L3 会按这个标记自己铺一圈光
                int emission = section.emissions()[pi];
                lamps[i] = emission;
                if (emission > 0) {
                    anyLamp = true;
                }
                boolean water = section.water()[pi];
                int depth = 1;
                int relOut = stateY + 1 - levelMinY;
                if (water && floorHm.length > 0) {
                    int frel = (int) ((floorHm[i / perLong] >> ((i % perLong) * 9)) & 0x1FFL);
                    depth = Math.max(1, relOut - frel);
                }
                // 方块状态 id 必须是 24 位：大型整合包里 Block.getId 很容易超过 65535，
                // 截成 16 位会解出完全不相干的方块（典型现象：水面变成石头的灰色）。
                // 布局：relOut 48..56 | 光照 40..47 | stateId 16..39 | depth 8..15 | flags 0..7。
                out[i] = ((long) relOut << 48)
                        | ((long) (stateId & 0xFFFFFF) << 16)
                        | ((long) Math.min(255, depth) << 8)
                        | (water ? 1L : 0L)
                        | (emission > 0 ? 2L : 0L);
            }
            // 光源铺光：region 里没有光照引擎的结果，岩浆/萤石在夜里完全看不见。
            // 按本区块内的光源列做一次半径 7 的衰减（每格 -2 级），写进列的光照字节。
            if (!anyLamp) {
                return out;
            }
            final int glow = 7;
            for (int i = 0; i < 256; i++) {
                final int lx = i & 15;
                final int lz = i >> 4;
                int best = lamps[i] > 0 ? 15 : 0;
                for (int dz = -glow; dz <= glow && best < 15; dz++) {
                    final int zz = lz + dz;
                    if (zz < 0 || zz > 15) {
                        continue;
                    }
                    for (int dx = -glow; dx <= glow; dx++) {
                        final int xx = lx + dx;
                        if (xx < 0 || xx > 15) {
                            continue;
                        }
                        final int e = lamps[zz * 16 + xx];
                        if (e <= 0) {
                            continue;
                        }
                        final int dist = Math.max(Math.abs(dx), Math.abs(dz));
                        final int v = e - 2 * dist;
                        if (v > best) {
                            best = v;
                        }
                    }
                }
                if (best > 0) {
                    // 与 GEN 同口径：block light 上限 12，避免光源在夜里顶成白块。
                    best = Math.min(12, best);
                    // 打包成 block<<4 | sky，兼容 sample() 与顶点 alpha 的口径。
                    out[i] |= (((long) (best & 0xF) << 4) | 0x0FL) << 40;
                }
            }
            return out;
        } catch (ReadFailure rf) {
            throw rf;
        } catch (Throwable ignored) {
            // 区分“文件不存在（MISSING）”与“读盘/解码失败（可退避重试）”。
            throw new ReadFailure();
        }
    }

    /** 读盘失败信号：与“确认没有这个区块”分开，避免 expireMissing 把失败当缺失反复重读。 */
    private static final class ReadFailure extends RuntimeException {
        ReadFailure() {
            super(null, null, false, false);
        }
    }

    private static CompoundTag readChunk(Path dir, int cx, int cz) {
        final long rkey = ((long) (cx >> 5) << 32) ^ ((cz >> 5) & 0xFFFFFFFFL);
        final long now = System.nanoTime();
        final Long missingUntil = REGION_MISSING.get(rkey);
        if (missingUntil != null) {
            if (missingUntil > now) {
                return null;
            }
            REGION_MISSING.remove(rkey);
        }
        final Path file = dir.resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
        try {
            if (!REGION_PRESENT.contains(rkey)) {
                if (!Files.isRegularFile(file)) {
                    REGION_MISSING.put(rkey, now + REGION_MISSING_TTL_NANOS);
                    return null;
                }
                REGION_PRESENT.add(rkey);
            }
            int index = (cx & 31) + (cz & 31) * 32;
            final byte[] data;
            final int compression;
            synchronized (RAF_LOCK) {
                RandomAccessFile raf = REGION_HANDLES.get(rkey);
                if (raf == null) {
                    raf = new RandomAccessFile(file.toFile(), "r");
                    REGION_HANDLES.put(rkey, raf);
                    trimRegionHandles();
                }
                try {
                    if (!headerPresentLocked(raf, rkey, index)) {
                        return null;
                    }
                    raf.seek(index * 4L);
                    int b0 = raf.readUnsignedByte();
                    int b1 = raf.readUnsignedByte();
                    int b2 = raf.readUnsignedByte();
                    int sectors = raf.readUnsignedByte();
                    if (sectors == 0) {
                        return null;
                    }
                    long offset = ((long) (b0 << 16 | b1 << 8 | b2)) * 4096L;
                    raf.seek(offset);
                    int length = raf.readInt();
                    compression = raf.readUnsignedByte();
                    if (length <= 1 || length > (1 << 24)) {
                        throw new ReadFailure();
                    }
                    data = new byte[length - 1];
                    raf.readFully(data);
                } catch (Throwable t) {
                    dropRegionHandleLocked(rkey);
                    throw t;
                }
            }
            CompoundTag tag = readTag(data, compression);
            if (tag == null) {
                throw new ReadFailure();
            }
            return tag;
        } catch (ReadFailure rf) {
            REGION_PRESENT.remove(rkey);
            dropRegionHandle(rkey);
            throw rf;
        } catch (Throwable ignored) {
            REGION_PRESENT.remove(rkey);
            dropRegionHandle(rkey);
            throw new ReadFailure();
        }
    }

    /** 调用方已持有 RAF_LOCK。判断 region 头里该区块槽位是否被分配。 */
    private static boolean headerPresentLocked(RandomAccessFile raf, long rkey, int index) throws java.io.IOException {
        final long now = System.nanoTime();
        final long len = raf.length();
        RegionHeader hdr = REGION_HEADERS.get(rkey);
        if (hdr == null || hdr.length != len || now - hdr.loadedAt > REGION_HEADER_TTL_NANOS) {
            final byte[] head = new byte[4096];
            raf.seek(0L);
            final long avail = Math.min(len, 4096L);
            int off = 0;
            while (off < avail) {
                int n = raf.read(head, off, (int) (avail - off));
                if (n < 0) {
                    break;
                }
                off += n;
            }
            long[] occupied = new long[16];
            for (int i = 0; i < 1024; i++) {
                int p = i * 4;
                if (p + 3 >= head.length) {
                    break;
                }
                if ((head[p] | head[p + 1] | head[p + 2] | head[p + 3]) != 0) {
                    occupied[i >>> 6] |= 1L << (i & 63);
                }
            }
            hdr = new RegionHeader(len, occupied, now);
            REGION_HEADERS.put(rkey, hdr);
            while (REGION_HEADERS.size() > MAX_REGION_HEADERS) {
                java.util.Iterator<Map.Entry<Long, RegionHeader>> it = REGION_HEADERS.entrySet().iterator();
                if (!it.hasNext()) {
                    break;
                }
                it.next();
                it.remove();
            }
        }
        return hdr.present(index);
    }

    /** 调用方已持有 RAF_LOCK（或单线程 reset）。 */
    private static void trimRegionHandles() {
        while (REGION_HANDLES.size() > MAX_REGION_HANDLES) {
            java.util.Iterator<Map.Entry<Long, RandomAccessFile>> it = REGION_HANDLES.entrySet().iterator();
            if (!it.hasNext()) {
                return;
            }
            Map.Entry<Long, RandomAccessFile> eldest = it.next();
            it.remove();
            try {
                eldest.getValue().close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void dropRegionHandleLocked(long rkey) {
        REGION_HEADERS.remove(rkey);
        RandomAccessFile raf = REGION_HANDLES.remove(rkey);
        if (raf != null) {
            try {
                raf.close();
            } catch (Throwable ignored) {
            }
        }
    }

    private static void dropRegionHandle(long rkey) {
        synchronized (RAF_LOCK) {
            dropRegionHandleLocked(rkey);
        }
    }

    private static void closeRegionHandles() {
        synchronized (RAF_LOCK) {
            REGION_HEADERS.clear();
            for (RandomAccessFile raf : REGION_HANDLES.values()) {
                try {
                    raf.close();
                } catch (Throwable ignored) {
                }
            }
            REGION_HANDLES.clear();
        }
    }

    private static CompoundTag readTag(byte[] data, int compression) throws Exception {
        InputStream raw = new ByteArrayInputStream(data);
        InputStream in = switch (compression) {
            case 1 -> new GZIPInputStream(raw);
            case 2 -> new InflaterInputStream(raw);
            case 3 -> raw;
            default -> null;
        };
        if (in == null) {
            return null;
        }
        try (DataInputStream dis = new DataInputStream(in)) {
            return NbtIo.read(dis);
        }
    }

    /** 从 9 bits/格、64 格/长度的原版高度图里取一格（相对 minY）。 */
    private static int heightAt(long[] hm, int i, int perLong) {
        return (int) ((hm[i / perLong] >> ((i % perLong) * 9)) & 0x1FFL);
    }

    /**
     * 一个 section 的解码数据：palette 只解析一次，并把每列查询需要的 stateId/亮度/雪/水
     * 预先摊平成按调色板下标索引的数组，256 列扫描不再重复 getBlockState/Block.getId/流体查询。
     */
    private record SectionView(long[] data, int bits, int perLong, int size,
                               int[] stateIds, int[] emissions, boolean[] snow, boolean[] water) {}

    private static HashMap<Integer, SectionView> readSections(CompoundTag tag) {
        ListTag list = tag.getList("sections", 10);
        HashMap<Integer, SectionView> out = new HashMap<>(list.size() * 2);
        for (int i = 0; i < list.size(); i++) {
            CompoundTag section = list.getCompound(i);
            int sy = section.getInt("Y");
            CompoundTag bs = section.getCompound("block_states");
            ListTag palette = bs.getList("palette", 10);
            int size = palette.size();
            if (size == 0) {
                continue;
            }
            int[] stateIds = new int[size];
            int[] emissions = new int[size];
            boolean[] snow = new boolean[size];
            boolean[] water = new boolean[size];
            for (int j = 0; j < size; j++) {
                String name = palette.getCompound(j).getString("Name");
                ResourceLocation id = ResourceLocation.tryParse(name);
                if (id == null) {
                    stateIds[j] = -1;
                    continue;
                }
                Block block = BuiltInRegistries.BLOCK.get(id);
                if (block == null) {
                    stateIds[j] = -1;
                    continue;
                }
                BlockState st = block.defaultBlockState();
                stateIds[j] = Block.getId(st);
                emissions[j] = st.getLightEmission();
                snow[j] = st.is(Blocks.SNOW);
                water[j] = st.getFluidState().is(Fluids.WATER);
            }
            long[] data = bs.getLongArray("data");
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(size - 1));
            int perLong = 64 / bits;
            out.put(sy, new SectionView(data, bits, perLong, size, stateIds, emissions, snow, water));
        }
        return out;
    }

    /** 在 section 内取 palette 下标；越界回退 0，与原先 stateAt 的 fallback 一致。 */
    private static int paletteIndex(SectionView sec, int lx, int y, int lz) {
        int ly = Math.floorMod(y, 16);
        int idx = (ly * 16 + lz) * 16 + lx;
        int pi;
        if (sec.data().length > 0) {
            long word = sec.data()[idx / sec.perLong()];
            pi = (int) ((word >> ((idx % sec.perLong()) * sec.bits())) & ((1L << sec.bits()) - 1L));
        } else {
            pi = 0;
        }
        if (pi < 0 || pi >= sec.size()) {
            pi = 0;
        }
        return pi;
    }
}

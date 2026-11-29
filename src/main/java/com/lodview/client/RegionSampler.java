package com.lodview.client;

import java.io.ByteArrayInputStream;
import java.io.DataInputStream;
import java.io.InputStream;
import java.io.RandomAccessFile;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.zip.GZIPInputStream;
import java.util.zip.InflaterInputStream;

import net.minecraft.client.Minecraft;
import net.minecraft.core.registries.BuiltInRegistries;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.nbt.ListTag;
import net.minecraft.nbt.NbtIo;
import net.minecraft.resources.ResourceLocation;
import net.minecraft.world.level.block.Block;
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
    /** 当前 regionDir 对应的世界身份（路径字符串）：换存档必须换缓存。 */
    private static String worldKey;
    /** region 里的高度是相对 minY 的；取方块时必须换回绝对 y。 */
    private static int minY = -64;
    /** 读盘完成回调（区块坐标）：让 LOD 把该区块覆盖的 tile 重新读一遍。 */
    private static volatile java.util.function.BiConsumer<Integer, Integer> onLoaded;

    // 主线程绝不能读盘：异步单线程读，主线程只取已完成的结果
    private static final ExecutorService IO = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "LodView-region-io");
        t.setDaemon(true);
        return t;
    });
    /** 每区块 256 列：heightRel << 40 | stateId << 24 | depth << 8 | water；LRU 淘汰，避免整表清空抖动。 */
    private static final int CACHE_CHUNKS = 24576;
    private static final Map<Long, long[]> CACHE = java.util.Collections.synchronizedMap(
            new java.util.LinkedHashMap<>(1024, 0.75f, true) {
                @Override
                protected boolean removeEldestEntry(Map.Entry<Long, long[]> eldest) {
                    return size() > CACHE_CHUNKS;
                }
            });
    private static final Set<Long> PENDING = ConcurrentHashMap.newKeySet();
    private static final Set<Long> MISSING = ConcurrentHashMap.newKeySet();
    private static final java.util.concurrent.atomic.AtomicInteger DBG = new java.util.concurrent.atomic.AtomicInteger();

    /** 换世界/退出时清空，避免旧存档的区块数据串到新存档。 */
    public static void reset() {
        CACHE.clear();
        PENDING.clear();
        MISSING.clear();
        // 关键：tried/regionDir 必须一起清。否则单机 A→B 换存档后 init 直接 return，
        // regionDir 仍指 A，会以 REGION 级读到旧世界的 mca 并压过 GEN。
        tried = false;
        regionDir = null;
        worldKey = null;
    }

    /** 注册读盘完成回调（区块坐标）。 */
    public static void setLoadListener(java.util.function.BiConsumer<Integer, Integer> listener) {
        onLoaded = listener;
    }

    /** 定期放掉"缺失"标记：玩家刚跑过的区块可能这之后才写进 region 文件。 */
    public static void expireMissing() {
        MISSING.clear();
    }

    static int cacheSize() {
        return CACHE.size();
    }

    static int missingCount() {
        return MISSING.size();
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
        return MISSING.contains(key);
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
            final Path dir = server.getWorldPath(LevelResource.ROOT).resolve("region");
            final String key = dir.toAbsolutePath().toString();
            if (!key.equals(worldKey)) {
                // 换了存档/换了世界：旧缓存一律作废。
                CACHE.clear();
                PENDING.clear();
                MISSING.clear();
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
        int relH = (int) (col >>> 40);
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
        if (DBG.getAndIncrement() < 8) {
            BlockState dbgState = Block.stateById(stateId);
            org.slf4j.LoggerFactory.getLogger("LodView").info(
                    "[LodView] region sample id={} state={} h={} rgb={}",
                    stateId, dbgState, h, Integer.toHexString(rgb));
        }
        // bit 24 单独存「这一列有光源方块」标记（rgb 只占 0..23），
        // 不能直接让调用方 region & 2 判断——那会撞上 rgb 的蓝通道最低位，导致整片变亮
        long emissive = (col & 2L) != 0L ? (1L << 24) : 0L;
        // bits 32..39 是读盘时铺好的方块光（岩浆/光源 0..15）；0 表示没有，退回旧口径天空 15。
        int packed = (int) ((col >>> 32) & 0xFF);
        if (packed == 0) {
            packed = 0x0F;
        }
        return ((long) h << 40) | ((long) packed << 32) | emissive | (rgb & 0x00FFFFFFL);
    }

    /** 深水压暗（与旧 LodRenderer 一致，保证 region 与 GEN 水面同色系）。 */
    private static int regionWaterColor(int depth) {
        float f = 0.45f + 0.15f * (float) Math.exp(-depth / 10.0);
        int r = (int) (0x3F * f);
        int g = (int) (0x76 * f);
        int b = (int) (0xE4 * f);
        return (r << 16) | (g << 8) | b;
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
        if (MISSING.contains(key)) {
            return null;
        }
        if (PENDING.add(key)) {
            IO.execute(() -> {
                try {
                    long[] data = readChunkData(cx, cz);
                    if (data != null) {
                        CACHE.put(key, data);
                        // 读到真值必须通知：否则这一块永远停在 GEN/INTERP，直到玩家走近。
                        final var cb = onLoaded;
                        if (cb != null) {
                            cb.accept(cx, cz);
                        }
                    } else {
                        MISSING.add(key);
                    }
                } finally {
                    PENDING.remove(key);
                }
            });
        }
        return null;
    }

    /** 在 IO 线程把整个区块压成 256 列，主线程只做颜色查表。 */
    private static long[] readChunkData(int cx, int cz) {
        try {
            CompoundTag tag = readChunk(cx, cz);
            if (tag == null) {
                return null;
            }
            long[] hm = tag.getCompound("Heightmaps").getLongArray("WORLD_SURFACE");
            if (hm.length == 0) {
                return null;
            }
            long[] floorHm = tag.getCompound("Heightmaps").getLongArray("OCEAN_FLOOR");
            int perLong = 64 / 9;
            long[] out = new long[256];
            int[] lamps = new int[256];
            for (int i = 0; i < 256; i++) {
                int rel = (int) ((hm[i / perLong] >> ((i % perLong) * 9)) & 0x1FFL);
                int lx = i & 15;
                int lz = i >> 4;
                // rel 是相对 minY 的高度；取"地表方块"要传绝对 y，否则会查到地表上方 64 格（空气→灰）
                int stateY = minY + rel - 1;
                BlockState state = blockAt(tag, lx, stateY, lz);
                if (state == null) {
                    out[i] = 0L;
                    continue;
                }
                // WORLD_SURFACE 会把花草也算进高度；花草没有顶面，取色会退成灰。
                // 往下找到第一个"挡人"的方块：树叶虽然不遮挡光但挡人，必须保留（否则会穿过树冠掉进空气变灰）；
                // 雪层自己保留（顶面是白的）。最多下探 4 格。
                // 水面不能下探：水底下探会把整片海渲染成海底方块（沙子/石头）
                boolean fluidSurface = state.getFluidState().is(Fluids.WATER);
                // 顺手记录这一列有没有光源方块（火把/灯笼/岩浆…）：region 里没有光照数据，
                // 但夜里远处的灯光是玩家定位的重要线索，L3 会按这个标记自己铺一圈光
                int emission = state.getLightEmission();
                for (int k = 0; k < 4 && !fluidSurface && state != null
                        && !state.blocksMotion()
                        && !(state.getBlock() instanceof net.minecraft.world.level.block.LeavesBlock)
                        && !state.is(net.minecraft.world.level.block.Blocks.SNOW); k++) {
                    stateY--;
                    state = blockAt(tag, lx, stateY, lz);
                    if (state != null) {
                        emission = Math.max(emission, state.getLightEmission());
                    }
                }
                if (state == null) {
                    out[i] = 0L;
                    continue;
                }
                // 人造结构（木板/圆石/石砖…）：LOD 表现不了建筑，压平会变成"土色平台"。
                // 与 live 路径同一口径，下探到自然地表。
                for (int k = 0; k < 16 && !fluidSurface && BlockColor.artificial(state)
                        && stateY > minY; k++) {
                    stateY--;
                    state = blockAt(tag, lx, stateY, lz);
                    if (state != null) {
                        emission = Math.max(emission, state.getLightEmission());
                        fluidSurface = state.getFluidState().is(Fluids.WATER);
                    }
                }
                lamps[i] = emission;
                boolean water = state != null && state.getFluidState().is(Fluids.WATER);
                int depth = 1;
                // 高度必须跟取色方块一致：下探过建筑后按新地表重算，否则哨站还是屋顶高度的平台。
                int relOut = stateY + 1 - minY;
                if (water && floorHm.length > 0) {
                    int frel = (int) ((floorHm[i / perLong] >> ((i % perLong) * 9)) & 0x1FFL);
                    depth = Math.max(1, relOut - frel);
                }
                if (state == null) {
                    out[i] = 0L;
                    continue;
                }
                // 方块状态 id 必须是 24 位：大型整合包里 Block.getId 很容易超过 65535，
                // 截成 16 位会解出完全不相干的方块（典型现象：水面变成石头的灰色）。
                int stateId = Block.getId(state) & 0xFFFFFF;
                out[i] = ((long) relOut << 40)
                        | ((long) stateId << 16)
                        | ((long) Math.min(255, depth) << 8)
                        | (water ? 1L : 0L)
                        | (emission > 0 ? 2L : 0L);
            }
            // 光源铺光：region 里没有光照引擎的结果，岩浆/萤石在夜里完全看不见。
            // 按本区块内的光源列做一次半径 7 的衰减（每格 -2 级），写进列的光照字节。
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
                    // 打包成 block<<4 | sky，兼容 sample() 与顶点 alpha 的口径。
                    out[i] |= (((long) (best & 0xF) << 4) | 0x0FL) << 32;
                }
            }
            return out;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static CompoundTag readChunk(int cx, int cz) {
        try {
            Path file = regionDir.resolve("r." + (cx >> 5) + "." + (cz >> 5) + ".mca");
            if (!Files.isRegularFile(file)) {
                return null;
            }
            int index = (cx & 31) + (cz & 31) * 32;
            try (RandomAccessFile raf = new RandomAccessFile(file.toFile(), "r")) {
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
                int compression = raf.readUnsignedByte();
                if (length <= 1 || length > (1 << 24)) {
                    return null;
                }
                byte[] data = new byte[length - 1];
                raf.readFully(data);
                return readTag(data, compression);
            }
        } catch (Throwable ignored) {
            return null;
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

    private static BlockState blockAt(CompoundTag tag, int lx, int y, int lz) {
        int sy = Math.floorDiv(y, 16);
        ListTag sections = tag.getList("sections", 10);
        for (int i = 0; i < sections.size(); i++) {
            CompoundTag section = sections.getCompound(i);
            if (section.getInt("Y") != sy) {
                continue;
            }
            CompoundTag bs = section.getCompound("block_states");
            ListTag palette = bs.getList("palette", 10);
            if (palette.isEmpty()) {
                return null;
            }
            long[] data = bs.getLongArray("data");
            int ly = Math.floorMod(y, 16);
            int idx = (ly * 16 + lz) * 16 + lx;
            int size = palette.size();
            int bits = Math.max(4, 32 - Integer.numberOfLeadingZeros(size - 1));
            int perLong = 64 / bits;
            int pi = 0;
            if (data.length > 0) {
                long word = data[idx / perLong];
                pi = (int) ((word >> ((idx % perLong) * bits)) & ((1L << bits) - 1L));
            }
            if (pi < 0 || pi >= size) {
                pi = 0;
            }
            String name = palette.getCompound(pi).getString("Name");
            ResourceLocation id = ResourceLocation.tryParse(name);
            if (id == null) {
                return null;
            }
            Block block = BuiltInRegistries.BLOCK.get(id);
            return block == null ? null : block.defaultBlockState();
        }
        return null;
    }
}

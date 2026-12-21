package com.lodview.core;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;

/**
 * V1 水汽/高度雾的“已加载区域”距离场（纯函数，无 GL/无 Minecraft 依赖）。
 *
 * <p>坐标系统：CELL=32 格一格，窗口 512×512 格（±256 格 = ±8192 方块），
 * 覆盖 L2(768)/L3(1024)/L4(2048)/L5(4096) 全部范围。未加载格为种子（mist=1），
 * 已加载格按到最近未加载格的距离向加载区内部渐淡到 {@code mist=0}
 * （反比曲线，8 格=256 格的过渡带）——这样有网格可画的加载边缘雾浓、内部清晰。
 * 原版真实地形覆盖的内圈永远视为“已加载”，避免雾蔓延到真地形/LOD 交界处。
 * 密度变化用时间缓动逐次逼近目标（每次重算向目标靠拢一半），不会数据一到就瞬间消失。
 * 玩家跨过 64 格（2048 方块）才把窗口重新居中。
 *
 * <p>输出 8bit 密度供 {@code lod_terrain} 着色器叠加水汽雾；只有 LOD 绘制时才会
 * 使用，数据/上传路径完全不变。tick 线程写、渲染线程只在 draw 时读 density()。
 */
public final class MistField {
    /** 网格边长（方块）。L2/L3/L4/L5 的 tileBlocks 都是它的整数倍。 */
    public static final int CELL = 32;
    /** 半窗口（格）：±256 格 = ±8192 方块。 */
    public static final int HALF_CELLS = 256;
    /** 网格边长（格）。 */
    public static final int SIZE = HALF_CELLS * 2;
    /** 水汽从 0 涨到 1 的过渡带（格）：8 格=256 格，反比曲线，边缘柔和、不过长。 */
    public static final int FADE_CELLS = 8;
    /** 窗口重新居中的阈值（格）。 */
    public static final int RECENTER_CELLS = 64;
    private static final int MIN_RECOMPUTE_TICKS = 10;
    private static final int INF = 15000;
    private static final int FOCUS_NONE = Integer.MIN_VALUE;

    private final Map<Long, Integer> activeTiles = new HashMap<>();
    private final byte[] density = new byte[SIZE * SIZE];
    private final byte[] next = new byte[SIZE * SIZE];
    private final short[] dist = new short[SIZE * SIZE];
    private final boolean[] present = new boolean[SIZE * SIZE];
    private final boolean[] innerMask = new boolean[SIZE * SIZE];
    private long innerBlockX = Long.MIN_VALUE;
    private long innerBlockZ;
    private int innerRadiusBlocks;

    private int originCellX;
    private int originCellZ;
    private int centerCellX = FOCUS_NONE;
    private int centerCellZ = FOCUS_NONE;
    private boolean anchored;
    private boolean dirty = true;
    private boolean computed;
    private boolean settled = true;
    private int lastComputeTick = Integer.MIN_VALUE;
    private int version;

    private static long tileKey(int tx, int tz, int tileBlocks) {
        return ((long) (tileBlocks & 0xFF) << 56)
                | (((long) tx & 0x0FFFFFFFL) << 28)
                | ((long) tz & 0x0FFFFFFFL);
    }

    private static int sign28(long v) {
        return (int) (v << 4) >> 4;
    }

    /** 原版真实地形覆盖的内圈：整圈标记为“已加载”，不产生雾，也不会把雾拖到真地形交界处。 */
    public void setInner(long blockX, long blockZ, int radiusBlocks) {
        final int r = Math.max(0, radiusBlocks);
        if (innerBlockX == blockX && innerBlockZ == blockZ && innerRadiusBlocks == r) {
            return;
        }
        innerBlockX = blockX;
        innerBlockZ = blockZ;
        innerRadiusBlocks = r;
        dirty = true;
    }

    /** 某个 tile 已上传可用（其覆盖的网格不再是“未加载”种子）。 */
    public void tileLoaded(int tx, int tz, int tileBlocks) {
        if (tileBlocks <= 0) {
            return;
        }
        if (activeTiles.put(tileKey(tx, tz, tileBlocks), tileBlocks) == null) {
            dirty = true;
        }
    }

    public void tileUnloaded(int tx, int tz, int tileBlocks) {
        if (activeTiles.remove(tileKey(tx, tz, tileBlocks)) != null) {
            dirty = true;
        }
    }

    public void clear() {
        activeTiles.clear();
        Arrays.fill(density, (byte) 0);
        Arrays.fill(next, (byte) 0);
        dirty = true;
        computed = false;
        settled = true;
        anchored = false;
        innerBlockX = Long.MIN_VALUE;
        innerRadiusBlocks = 0;
        lastComputeTick = Integer.MIN_VALUE;
        version++;
    }

    /** 每 tick 调用；位置/脏标记触发重算（最小间隔 10 tick，避免加载期每 tick 重算）。 */
    public void update(int centerCellX, int centerCellZ, int nowTick) {
        boolean recentered = false;
        if (!anchored
                || Math.abs(centerCellX - this.centerCellX) > RECENTER_CELLS
                || Math.abs(centerCellZ - this.centerCellZ) > RECENTER_CELLS) {
            this.centerCellX = centerCellX;
            this.centerCellZ = centerCellZ;
            originCellX = centerCellX - HALF_CELLS;
            originCellZ = centerCellZ - HALF_CELLS;
            anchored = true;
            recentered = true;
            dirty = true;
        }
        if (!dirty && computed && settled && !recentered) {
            return;
        }
        if (!recentered && computed && lastComputeTick != Integer.MIN_VALUE
                && nowTick - lastComputeTick < MIN_RECOMPUTE_TICKS) {
            return;
        }
        dirty = false;
        lastComputeTick = nowTick;
        compute();
        computed = true;
    }

    private void compute() {
        Arrays.fill(present, false);
        Arrays.fill(innerMask, false);
        if (innerRadiusBlocks > 0) {
            final long r2 = (long) innerRadiusBlocks * innerRadiusBlocks;
            final long originX = (long) originCellX * CELL;
            final long originZ = (long) originCellZ * CELL;
            final int x0 = Math.max(0, (int) Math.floorDiv(innerBlockX - innerRadiusBlocks - originX, CELL));
            final int x1 = Math.min(SIZE - 1, (int) Math.floorDiv(innerBlockX + innerRadiusBlocks - originX, CELL));
            final int z0 = Math.max(0, (int) Math.floorDiv(innerBlockZ - innerRadiusBlocks - originZ, CELL));
            final int z1 = Math.min(SIZE - 1, (int) Math.floorDiv(innerBlockZ + innerRadiusBlocks - originZ, CELL));
            for (int z = z0; z <= z1; z++) {
                final long wz = (long) (originCellZ + z) * CELL + CELL / 2L;
                final long dz = wz - innerBlockZ;
                final int row = z * SIZE;
                for (int x = x0; x <= x1; x++) {
                    final long wx = (long) (originCellX + x) * CELL + CELL / 2L;
                    final long dx = wx - innerBlockX;
                    if (dx * dx + dz * dz <= r2) {
                        present[row + x] = true;
                        innerMask[row + x] = true;
                    }
                }
            }
        }
        for (Map.Entry<Long, Integer> e : activeTiles.entrySet()) {
            final long k = e.getKey();
            final int tb = e.getValue();
            final int cells = tb / CELL;
            if (cells <= 0) {
                continue;
            }
            final int tx = sign28((k >> 28) & 0x0FFFFFFFL);
            final int tz = sign28(k & 0x0FFFFFFFL);
            final int x0 = tx * cells - originCellX;
            final int z0 = tz * cells - originCellZ;
            if (x0 + cells <= 0 || x0 >= SIZE || z0 + cells <= 0 || z0 >= SIZE) {
                continue;
            }
            final int sx0 = Math.max(0, x0);
            final int sx1 = Math.min(SIZE, x0 + cells);
            final int sz0 = Math.max(0, z0);
            final int sz1 = Math.min(SIZE, z0 + cells);
            for (int z = sz0; z < sz1; z++) {
                final int row = z * SIZE;
                for (int x = sx0; x < sx1; x++) {
                    present[row + x] = true;
                }
            }
        }
        for (int i = 0; i < present.length; i++) {
            dist[i] = (short) (present[i] ? INF : 0);
        }
        // 两遍 chamfer 3/4 距离变换：未加载（absent）为 0，其余是到最近 absent 的近似欧氏距离×3。
        for (int z = 0; z < SIZE; z++) {
            final int row = z * SIZE;
            for (int x = 0; x < SIZE; x++) {
                final int i = row + x;
                int d = dist[i];
                if (d == 0) {
                    continue;
                }
                if (x > 0) {
                    d = Math.min(d, dist[i - 1] + 3);
                }
                if (z > 0) {
                    d = Math.min(d, dist[i - SIZE] + 3);
                    if (x > 0) {
                        d = Math.min(d, dist[i - SIZE - 1] + 4);
                    }
                    if (x + 1 < SIZE) {
                        d = Math.min(d, dist[i - SIZE + 1] + 4);
                    }
                }
                if (d > INF) {
                    d = INF;
                }
                dist[i] = (short) d;
            }
        }
        for (int z = SIZE - 1; z >= 0; z--) {
            final int row = z * SIZE;
            for (int x = SIZE - 1; x >= 0; x--) {
                final int i = row + x;
                int d = dist[i];
                if (d == 0) {
                    continue;
                }
                if (x + 1 < SIZE) {
                    d = Math.min(d, dist[i + 1] + 3);
                }
                if (z + 1 < SIZE) {
                    d = Math.min(d, dist[i + SIZE] + 3);
                    if (x > 0) {
                        d = Math.min(d, dist[i + SIZE - 1] + 4);
                    }
                    if (x + 1 < SIZE) {
                        d = Math.min(d, dist[i + SIZE + 1] + 4);
                    }
                }
                if (d > INF) {
                    d = INF;
                }
                dist[i] = (short) d;
            }
        }
        boolean changed = false;
        boolean same = true;
        for (int i = 0; i < dist.length; i++) {
            final double cells = dist[i] / 3.0;
            // 未加载=1；反比曲线快速下降后拖一段淡尾，到 FADE_CELLS 处完全收 0。
            final double t = Math.max(0.0, Math.min(1.0, (cells - 0.5) / FADE_CELLS));
            final double m = (1.0 - t) / (1.0 + 1.5 * t);
            final int target = innerMask[i] ? 0
                    : (m <= 0.0 ? 0 : (m >= 1.0 ? 255 : (int) Math.round(m * 255.0)));
            next[i] = (byte) target;
            final int cur = density[i] & 0xFF;
            if (cur != target) {
                int delta = (target - cur) / 2;
                if (delta == 0) {
                    delta = target > cur ? 1 : -1;
                }
                density[i] = (byte) (cur + delta);
                changed = true;
            }
            if ((density[i] & 0xFF) != target) {
                same = false;
            }
        }
        settled = same;
        if (changed) {
            version++;
        }
    }

    public boolean ready() {
        return computed;
    }

    public int version() {
        return version;
    }

    public int originCellX() {
        return originCellX;
    }

    public int originCellZ() {
        return originCellZ;
    }

    public int spanCells() {
        return SIZE;
    }

    public int tileCount() {
        return activeTiles.size();
    }

    public byte[] density() {
        return density;
    }
}

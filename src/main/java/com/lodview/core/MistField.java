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
    /** 未平滑的目标密度与 3×3 边界平滑后的目标密度（圆角过渡，1.5.88 C）。 */
    private final byte[] rawTarget = new byte[SIZE * SIZE];
    private final byte[] targetSmooth = new byte[SIZE * SIZE];
    private final short[] dist = new short[SIZE * SIZE];
    private final boolean[] innerMask = new boolean[SIZE * SIZE];
    /**
     * 距离（chamfer×3）→ 目标密度的查找表，避免每次重算对 26 万格做浮点除法/round。
     * cells=dist/3，t=clamp((cells-0.5)/FADE_CELLS)，m=(1-t)^2/(1+1.5t)：
     * 内端（t→1）斜率→0（C1 尾端），到边界处自然归零、不留残雾（1.5.88 C）。
     */
    private static final byte[] TARGET_BY_DIST = buildTargetTable();
    private long innerBlockX = Long.MIN_VALUE;
    private long innerBlockZ;
    private int innerRadiusBlocks;
    /** 上次完整 compute 时生效的内圈（用于内圈单独移动时做增量更新）。 */
    private long lastInnerX = Long.MIN_VALUE;
    private long lastInnerZ;
    private int lastInnerR;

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
    /** 已加载 tile 集合的变化计数；只变内圈时不必重做距离变换和全图缓动。 */
    private int tilesVersion;
    private int computedTilesVersion = -1;

    private static byte[] buildTargetTable() {
        // dist>26 时 t>=1 ⇒ m=0；表长 32 足够覆盖所有非零目标。
        final byte[] table = new byte[32];
        for (int d = 0; d < table.length; d++) {
            final double cells = d / 3.0;
            final double t = Math.max(0.0, Math.min(1.0, (cells - 0.5) / FADE_CELLS));
            final double u = 1.0 - t;
            final double m = (u * u) / (1.0 + 1.5 * t);
            table[d] = (byte) (m <= 0.0 ? 0 : (m >= 1.0 ? 255 : (int) Math.round(m * 255.0)));
        }
        return table;
    }

    private static long tileKey(int tx, int tz, int tileBlocks) {
        // 32-block tile is 1 cell; 64/128/256/512/1024 encode as 2/4/8/16/32.
        // 直接 &0xFF 会让 L5 的 256 变成 0，L6/L7 的 512/1024 同样变 0（跨层 key 冲突）。
        return (((long) (tileBlocks >> 5) & 0xFFL) << 56)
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
            tilesVersion++;
        }
    }

    public void tileUnloaded(int tx, int tz, int tileBlocks) {
        if (activeTiles.remove(tileKey(tx, tz, tileBlocks)) != null) {
            dirty = true;
            tilesVersion++;
        }
    }

    public void clear() {
        activeTiles.clear();
        Arrays.fill(density, (byte) 0);
        dirty = true;
        computed = false;
        settled = true;
        anchored = false;
        innerBlockX = Long.MIN_VALUE;
        lastInnerX = Long.MIN_VALUE;
        innerRadiusBlocks = 0;
        lastComputeTick = Integer.MIN_VALUE;
        tilesVersion++;
        computedTilesVersion = -1;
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
        if (!recentered && computed && settled && tilesVersion == computedTilesVersion) {
            updateInnerOnly();
            return;
        }
        compute();
        computed = true;
        computedTilesVersion = tilesVersion;
    }

    private static int targetOf(int d, boolean inner) {
        if (inner) {
            return 0;
        }
        return d < TARGET_BY_DIST.length ? (TARGET_BY_DIST[d] & 0xFF) : 0;
    }

    /** 只移动了内圈、且 tile 集合没变：只重算新旧圆并集内的遮罩格子，不做 512×512 距离场。 */
    private void updateInnerOnly() {
        if (innerRadiusBlocks == lastInnerR
                && innerBlockX == lastInnerX && innerBlockZ == lastInnerZ) {
            return;
        }
        int minX = SIZE, minZ = SIZE, maxX = -1, maxZ = -1;
        final long originX = (long) originCellX * CELL;
        final long originZ = (long) originCellZ * CELL;
        if (innerRadiusBlocks > 0) {
            final int x0 = Math.max(0, (int) Math.floorDiv(innerBlockX - innerRadiusBlocks - originX, CELL));
            final int x1 = Math.min(SIZE - 1, (int) Math.floorDiv(innerBlockX + innerRadiusBlocks - originX, CELL));
            final int z0 = Math.max(0, (int) Math.floorDiv(innerBlockZ - innerRadiusBlocks - originZ, CELL));
            final int z1 = Math.min(SIZE - 1, (int) Math.floorDiv(innerBlockZ + innerRadiusBlocks - originZ, CELL));
            if (x0 <= x1 && z0 <= z1) {
                if (x0 < minX) minX = x0;
                if (x1 > maxX) maxX = x1;
                if (z0 < minZ) minZ = z0;
                if (z1 > maxZ) maxZ = z1;
            }
        }
        if (lastInnerR > 0) {
            final int x0 = Math.max(0, (int) Math.floorDiv(lastInnerX - lastInnerR - originX, CELL));
            final int x1 = Math.min(SIZE - 1, (int) Math.floorDiv(lastInnerX + lastInnerR - originX, CELL));
            final int z0 = Math.max(0, (int) Math.floorDiv(lastInnerZ - lastInnerR - originZ, CELL));
            final int z1 = Math.min(SIZE - 1, (int) Math.floorDiv(lastInnerZ + lastInnerR - originZ, CELL));
            if (x0 <= x1 && z0 <= z1) {
                if (x0 < minX) minX = x0;
                if (x1 > maxX) maxX = x1;
                if (z0 < minZ) minZ = z0;
                if (z1 > maxZ) maxZ = z1;
            }
        }
        if (maxX >= minX && maxZ >= minZ) {
            final long newR2 = (long) innerRadiusBlocks * innerRadiusBlocks;
            boolean maskChanged = false;
            for (int z = minZ; z <= maxZ; z++) {
                final long wz = (long) (originCellZ + z) * CELL + CELL / 2L;
                final long newDz = wz - innerBlockZ;
                final int row = z * SIZE;
                for (int x = minX; x <= maxX; x++) {
                    final long wx = (long) (originCellX + x) * CELL + CELL / 2L;
                    final long newDx = wx - innerBlockX;
                    final boolean inNew = innerRadiusBlocks > 0
                            && newDx * newDx + newDz * newDz <= newR2;
                    final int i = row + x;
                    if (innerMask[i] == inNew) {
                        continue;
                    }
                    innerMask[i] = inNew;
                    maskChanged = true;
                }
            }
            if (!maskChanged) {
                lastInnerX = innerBlockX;
                lastInnerZ = innerBlockZ;
                lastInnerR = innerRadiusBlocks;
                return;
            }
            // 离开内圈的格子若没有活跃 tile 覆盖，现在变成了“未加载”种子（dist=0），
            // 原来它作为内圈格时 dist 还是 INF；只改 rawTarget 会让拖尾处雾停在旧值。
            // 在并集外扩一个过渡带内重新做局部 chamfer 距离变换，边界外的旧 dist 作为固定边界值。
            final int pad = FADE_CELLS + 4;
            final int ex0 = Math.max(0, minX - pad);
            final int ex1 = Math.min(SIZE - 1, maxX + pad);
            final int ez0 = Math.max(0, minZ - pad);
            final int ez1 = Math.min(SIZE - 1, maxZ + pad);
            for (int z = ez0; z <= ez1; z++) {
                final int row = z * SIZE;
                for (int x = ex0; x <= ex1; x++) {
                    final int i = row + x;
                    dist[i] = (short) (innerMask[i] ? INF : 0);
                }
            }
            // 活跃 tile 覆盖的格子同样是 present（dist=INF）。
            for (Map.Entry<Long, Integer> e : activeTiles.entrySet()) {
                final long k = e.getKey();
                final int tb = e.getValue();
                final int cells = tb / CELL;
                if (cells <= 0) {
                    continue;
                }
                final int tx = sign28((k >> 28) & 0x0FFFFFFFL);
                final int tz = sign28(k & 0x0FFFFFFFL);
                final int tx0 = tx * cells - originCellX;
                final int tz0 = tz * cells - originCellZ;
                final int x0 = Math.max(ex0, tx0);
                final int x1 = Math.min(ex1, tx0 + cells - 1);
                final int z0 = Math.max(ez0, tz0);
                final int z1 = Math.min(ez1, tz0 + cells - 1);
                if (x0 > x1 || z0 > z1) {
                    continue;
                }
                for (int z = z0; z <= z1; z++) {
                    final int row = z * SIZE;
                    for (int x = x0; x <= x1; x++) {
                        dist[row + x] = (short) INF;
                    }
                }
            }
            // 两遍 chamfer（3/4 距离）。读写都允许参考局部框外的旧 dist，保持边界连续。
            for (int z = ez0; z <= ez1; z++) {
                final int row = z * SIZE;
                for (int x = ex0; x <= ex1; x++) {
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
            for (int z = ez1; z >= ez0; z--) {
                final int row = z * SIZE;
                for (int x = ex1; x >= ex0; x--) {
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
            for (int z = ez0; z <= ez1; z++) {
                final int row = z * SIZE;
                for (int x = ex0; x <= ex1; x++) {
                    final int i = row + x;
                    rawTarget[i] = (byte) targetOf(dist[i] & 0xFFFF, innerMask[i]);
                }
            }
            smoothRegion(ex0, ez0, ex1, ez1);
            for (int z = ez0; z <= ez1; z++) {
                final int row = z * SIZE;
                for (int x = ex0; x <= ex1; x++) {
                    final int i = row + x;
                    final int target = targetSmooth[i] & 0xFF;
                    if ((density[i] & 0xFF) != target) {
                        density[i] = (byte) target;
                        version++;
                    }
                }
            }
        }
        lastInnerX = innerBlockX;
        lastInnerZ = innerBlockZ;
        lastInnerR = innerRadiusBlocks;
    }

    private void compute() {
        Arrays.fill(dist, (short) 0);
        Arrays.fill(innerMask, false);
        int minX = SIZE, minZ = SIZE, maxX = -1, maxZ = -1;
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
                        dist[row + x] = (short) INF;
                        innerMask[row + x] = true;
                        if (x < minX) minX = x;
                        if (x > maxX) maxX = x;
                        if (z < minZ) minZ = z;
                        if (z > maxZ) maxZ = z;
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
                    dist[row + x] = (short) INF;
                }
                if (sz0 < minZ) minZ = sz0;
                if (sz1 - 1 > maxZ) maxZ = sz1 - 1;
            }
            if (sx0 < minX) minX = sx0;
            if (sx1 - 1 > maxX) maxX = sx1 - 1;
        }
        // 只有 present 格（已加载/内圈）的环绕框需要做距离变换；框外全是未加载（dist=0）。
        if (maxX >= minX && maxZ >= minZ) {
            // 两遍 chamfer 3/4 距离变换：未加载（absent）为 0，其余是到最近 absent 的近似欧氏距离×3。
            for (int z = minZ; z <= maxZ; z++) {
                final int row = z * SIZE;
                for (int x = minX; x <= maxX; x++) {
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
            for (int z = maxZ; z >= minZ; z--) {
                final int row = z * SIZE;
                for (int x = maxX; x >= minX; x--) {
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
        }
        for (int i = 0; i < dist.length; i++) {
            rawTarget[i] = (byte) targetOf(dist[i] & 0xFFFF, innerMask[i]);
        }
        smoothRegion(0, 0, SIZE - 1, SIZE - 1);
        boolean changed = false;
        boolean same = true;
        for (int i = 0; i < dist.length; i++) {
            final int target = targetSmooth[i] & 0xFF;
            final int cur = density[i] & 0xFF;
            if (cur != target) {
                int delta = (target - cur) / 2;
                if (delta == 0) {
                    delta = target > cur ? 1 : -1;
                }
                final int nextDensity = cur + delta;
                density[i] = (byte) nextDensity;
                changed = true;
                if (nextDensity != target) {
                    same = false;
                }
            }
        }
        settled = same;
        if (changed) {
            version++;
        }
        lastInnerX = innerBlockX;
        lastInnerZ = innerBlockZ;
        lastInnerR = innerRadiusBlocks;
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

    /**
     * 3×3 权重 [1 2 1; 2 4 2; 1 2 1]/16 平滑边界：只有 rawTarget 边界附近才有变化，
     * 内部 0 与未加载 255 保持原值；原版内圈（innerMask）强制 0，避免雾蔓延进真实地形。
     */
    private void smoothRegion(int x0, int z0, int x1, int z1) {
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                final int i = z * SIZE + x;
                if (innerMask[i]) {
                    targetSmooth[i] = 0;
                    continue;
                }
                int sum = 0;
                for (int dz = -1; dz <= 1; dz++) {
                    final int nz = Math.max(0, Math.min(SIZE - 1, z + dz));
                    final int row = nz * SIZE;
                    final int wz = dz == 0 ? 2 : 1;
                    for (int dx = -1; dx <= 1; dx++) {
                        final int nx = Math.max(0, Math.min(SIZE - 1, x + dx));
                        final int wx = dx == 0 ? 2 : 1;
                        sum += (rawTarget[row + nx] & 0xFF) * wx * wz;
                    }
                }
                targetSmooth[i] = (byte) ((sum + 8) >> 4);
            }
        }
    }
}

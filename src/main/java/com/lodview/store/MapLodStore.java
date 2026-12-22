package com.lodview.store;

import com.lodview.core.ColumnView;
import com.lodview.core.LodStats;
import com.lodview.core.LodStore;
import com.lodview.core.State;
import com.lodview.core.TileKey;
import com.lodview.core.TileSnapshot;

import java.util.Objects;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 内存版数据层：{@code ConcurrentHashMap<(tx,tz), Tile>} + 每个 tile 一张 32×32 列表。
 *
 * <p>线程模型：
 * <ul>
 *   <li>map 本身用 {@link ConcurrentHashMap}，tile 的创建走 {@code computeIfAbsent}，
 *       映射函数内不做任何回调；</li>
 *   <li>单个 tile 的列数组由该 tile 自己的 {@code lock} 保护，因此不同 tile 的写入互不阻塞；</li>
 * </ul>
 *
 * <p>版本语义：一次写入只有在 (height, rgb, light, state) 四元组真正变化时才让 {@code version++}，
 * 重复写同值不产生版本。新建 tile 的第一列有效数据视为一次变化（version 0 → 1）。
 * 往不存在的 tile 写“默认值”（height=0、rgb=0、state=NONE）不会创建 tile，避免空 tile 污染统计
 * ——此时 light 无意义（NONE 列不产生几何），所以判据里不看它。
 */
public final class MapLodStore implements LodStore {

    private static final int COLUMNS = TILE_SIZE * TILE_SIZE;
    private static final State[] STATES = State.values();

    private final ConcurrentHashMap<Long, Tile> tiles = new ConcurrentHashMap<>();
    /** 每列覆盖的方块边长；所有世界坐标 ↔ tile/列索引的换算都以它为准。 */
    private final int cell;

    /** L2 及以前的默认形态：一格一列。 */
    public MapLodStore() {
        this(1);
    }

    public MapLodStore(int cell) {
        if (cell < 1) {
            throw new IllegalArgumentException("cell 必须 >= 1，实际 " + cell);
        }
        this.cell = cell;
    }

    @Override
    public int cell() {
        return cell;
    }

    /** tile 键：高 32 位 tx，低 32 位 tz。 */
    public static long key(int tx, int tz) {
        return TileKey.of(tx, tz);
    }

    // ------------------------------------------------------------------ 写入口

    /**
     * 数据源写入口：提交一列候选数据（I2：状态只在这里落库）。
     *
     * @param wx     世界 X（任意整数，内部 floorDiv 到 tile）
     * @param wz     世界 Z
     * @param height 绝对 Y；内部按 short 存储
     * @param rgb    0xRRGGBB
     * @param light  打包光照 {@code block<<4 | sky}，低 8 位有效；无光照数据传
     *               {@link ColumnView#DEFAULT_LIGHT}
     * @param state  非 null；{@link State#NONE} 表示擦除该列
     */
    public boolean setColumn(int wx, int wz, int height, int rgb, int light, State state) {
        Objects.requireNonNull(state, "state");

        final short h = (short) height;
        final byte l = (byte) (light & 0xFF);
        final byte s = (byte) state.ordinal();
        final int blocks = tileBlocks();
        final int tx = Math.floorDiv(wx, blocks);
        final int tz = Math.floorDiv(wz, blocks);
        final int idx = Math.floorMod(wz, blocks) / cell * TILE_SIZE + Math.floorMod(wx, blocks) / cell;

        Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            // 默认值不建 tile：否则 stats 的 tiles/columns 会被“写了等于没写”的坐标撑大。
            if (h == 0 && rgb == 0 && s == State.NONE.ordinal()) {
                return false;
            }
            tile = tiles.computeIfAbsent(key(tx, tz), k -> new Tile());
        }

        final boolean changed;
        synchronized (tile.lock) {
            changed = apply(tile, idx, h, rgb, l, s);
        }
        return changed;
    }

    /** 向后兼容：还没有光照数据（或光照未知）的调用方按 {@link ColumnView#DEFAULT_LIGHT} 落库。 */
    public boolean setColumn(int wx, int wz, int height, int rgb, State state) {
        return setColumn(wx, wz, height, rgb, ColumnView.DEFAULT_LIGHT, state);
    }

    /**
     * U3：一次锁整块 tile，按列数组批量写（下标 = lz * 32 + lx，与内部数组一致）。
     *
     * <p>只写 {@code state[i] != NONE} 的列（NONE 表示“这列本次没有数据”，不动库里旧值）；
     * 每一列仍走 {@link #apply} 的来源等级守卫与“四元组变化才 version++”规则，
     * 返回值是真正发生变化的列数，语义与逐列 {@link #setColumn} 完全一致。
     */
    public int setTileColumns(int tx, int tz, short[] heights, int[] rgb, byte[] light, byte[] state) {
        Objects.requireNonNull(heights, "heights");
        Objects.requireNonNull(rgb, "rgb");
        Objects.requireNonNull(light, "light");
        Objects.requireNonNull(state, "state");
        final byte none = (byte) State.NONE.ordinal();
        boolean any = false;
        for (int i = 0; i < state.length; i++) {
            if (state[i] != none) {
                any = true;
                break;
            }
        }
        if (!any) {
            return 0;
        }
        final Tile tile = tiles.computeIfAbsent(key(tx, tz), k -> new Tile());
        int changed = 0;
        synchronized (tile.lock) {
            final int n = Math.min(COLUMNS, state.length);
            for (int i = 0; i < n; i++) {
                final byte s = state[i];
                if (s == none) {
                    continue;
                }
                if (apply(tile, i, heights[i], rgb[i], light[i], s)) {
                    changed++;
                }
            }
        }
        return changed;
    }

    /**
     * 区块卸载时把该 tile 里所有 LIVE 列降回 NONE，让下一次 fillTile 用 region/GEN 重写。
     * <p>不降级的话，{@code LodTileFiller} 的 isCovered 短路会把“卸载前的 LIVE 快照”当成永久权威，
     * 这段时间里 /setblock、破坏方块在 LOD 上永远不会体现。
     *
     * @return 被降级的列数
     */
    public int demoteLive(int tx, int tz) {
        final Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            return 0;
        }
        int n = 0;
        synchronized (tile.lock) {
            final byte live = (byte) State.LIVE.ordinal();
            final byte none = (byte) State.NONE.ordinal();
            for (int i = 0; i < tile.state.length; i++) {
                if (tile.state[i] == live) {
                    tile.byState[live]--;
                    tile.byState[none]++;
                    tile.valid--;
                    tile.state[i] = none;
                    n++;
                }
            }
            if (n > 0) {
                tile.version++;
            }
        }
        return n;
    }

    /**
     * 磁盘缓存回灌：整块只锁一次 tile。缓存里保存的是上一局真实来源（LIVE/REGION/GEN2/GEN/INTERP），
     * 合并时按该来源决定覆盖强度（缓存 LIVE 至多按 REGION），而不是一律当最低级的 GEN。
     *
     * <p>写进 store 时仍落 GEN/GEN2（不写 State.REGION/LIVE）：否则 {@code isCovered} 会把缓存
     * 当成“本局真值”，之后区块加载/方块编辑产生的 dirty 重读都会被 fillTile 短路掉。
     * 缓存里 REGION/LIVE/GEN2 写到 State.GEN2（比 GEN 高一档，避免被本局粗 GEN 覆盖，可被
     * 本局 REGION/LIVE 覆盖）；缓存里 GEN/INTERP 仍写 State.GEN。
     *
     * @return 实际发生变化的列数
     */
    public int mergeGenTile(TileSnapshot snap) {
        Objects.requireNonNull(snap, "snap");
        final short[] sh = snap.heights();
        final int[] srgb = snap.rgb();
        final byte[] slight = snap.light();
        final byte[] sstate = snap.state();
        final byte none = (byte) State.NONE.ordinal();
        boolean any = false;
        for (int i = 0; i < COLUMNS; i++) {
            if (sstate[i] != none) {
                any = true;
                break;
            }
        }
        if (!any) {
            return 0;
        }
        final Tile tile = tiles.computeIfAbsent(key(snap.tx(), snap.tz()), k -> new Tile());
        final byte gen = (byte) State.GEN.ordinal();
        final byte gen2 = (byte) State.GEN2.ordinal();
        final int genPriority = State.GEN.priority();
        final int gen2Priority = State.GEN2.priority();
        final int regionPriority = State.REGION.priority();
        int changed = 0;
        synchronized (tile.lock) {
            for (int i = 0; i < COLUMNS; i++) {
                final byte cached = sstate[i];
                if (cached == none) {
                    continue;
                }
                final int cachedPriority = STATES[cached].priority();
                final int effectivePriority;
                final byte writeState;
                if (cachedPriority >= regionPriority) {
                    // 缓存 REGION/LIVE：按 REGION 级别覆盖本局粗 GEN，但存成 GEN2 避免 isCovered 短路。
                    effectivePriority = regionPriority;
                    writeState = gen2;
                } else if (cachedPriority >= gen2Priority) {
                    effectivePriority = gen2Priority;
                    writeState = gen2;
                } else {
                    effectivePriority = genPriority;
                    writeState = gen;
                }
                final byte old = tile.state[i];
                if (old != none && STATES[old].priority() >= effectivePriority) {
                    continue;
                }
                if (apply(tile, i, sh[i], srgb[i], slight[i], writeState)) {
                    changed++;
                }
            }
        }
        return changed;
    }

    /** 调用方必须持有 {@code tile.lock}。 */
    private static boolean apply(Tile tile, int idx, short h, int rgb, byte l, byte s) {
        final byte oldState = tile.state[idx];
        // 低可信来源不得覆盖高可信来源：GEN/INTERP 不能盖掉 REGION/LIVE，GEN 也不能盖 GEN2。
        // 同来源允许覆盖（LIVE 刷新、INTERP 换更好的邻居）；擦除（NONE）保持显式放行。
        if (oldState != State.NONE.ordinal() && s != State.NONE.ordinal()
                && STATES[oldState].priority() > STATES[s].priority()) {
            return false;
        }
        if (oldState == s && tile.heights[idx] == h && tile.rgb[idx] == rgb && tile.light[idx] == l) {
            return false;
        }
        if (oldState != s) {
            tile.byState[oldState]--;
            tile.byState[s]++;
            if (oldState == State.NONE.ordinal()) {
                tile.valid++;
            } else if (s == State.NONE.ordinal()) {
                tile.valid--;
            }
        }
        tile.heights[idx] = h;
        tile.rgb[idx] = rgb;
        tile.light[idx] = l;
        tile.state[idx] = s;
        tile.version++;
        return true;
    }

    // ------------------------------------------------------------------ 读接口

    @Override
    public ColumnView column(int wx, int wz) {
        final int blocks = tileBlocks();
        final Tile tile = tiles.get(key(Math.floorDiv(wx, blocks), Math.floorDiv(wz, blocks)));
        if (tile == null) {
            return ColumnView.NONE;
        }
        final int idx = Math.floorMod(wz, blocks) / cell * TILE_SIZE + Math.floorMod(wx, blocks) / cell;
        synchronized (tile.lock) {
            final byte s = tile.state[idx];
            if (s == State.NONE.ordinal()) {
                return ColumnView.NONE;
            }
            return new ColumnView(tile.heights[idx], tile.rgb[idx], tile.light[idx] & 0xFF, STATES[s]);
        }
    }

    @Override
    public TileSnapshot snapshot(int tx, int tz) {
        final Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            return null;
        }
        synchronized (tile.lock) {
            // 深拷贝：渲染线程拿到的数组与 store 内部完全脱钩。
            // 每次调用都分配新数组（约 8 KB/tile）；按 version 缓存快照是调用方（P2 的 LodRuntime）的事。
            return new TileSnapshot(tx, tz, tile.version, tile.valid,
                    tile.heights.clone(), tile.rgb.clone(), tile.light.clone(), tile.state.clone());
        }
    }

    @Override
    public int version(int tx, int tz) {
        final Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            return -1;
        }
        synchronized (tile.lock) {
            return tile.version;
        }
    }

    /**
     * 该 tile 是否已全部由真实来源（LIVE/REGION）覆盖。
     * 覆盖后没有任何更低来源能改进它，填充预算应转去别处（“加载花在没被加载的地方”）。
     */
    public boolean isCovered(int tx, int tz) {
        final Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            return false;
        }
        synchronized (tile.lock) {
            return tile.byState[State.LIVE.ordinal()] + tile.byState[State.REGION.ordinal()] == COLUMNS;
        }
    }

    /** 各状态列数（下标 = {@link State#ordinal()}），无该 tile 时返回 null。 */
    public int[] stateCounts(int tx, int tz) {
        final Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            return null;
        }
        synchronized (tile.lock) {
            return tile.byState.clone();
        }
    }

    @Override
    public int columnsWithData(int tx, int tz) {
        final Tile tile = tiles.get(key(tx, tz));
        if (tile == null) {
            return 0;
        }
        synchronized (tile.lock) {
            return tile.valid;
        }
    }

    @Override
    public LodStats stats() {
        final int[] byState = new int[STATES.length];
        int valid = 0;
        for (Tile tile : tiles.values()) {
            synchronized (tile.lock) {
                for (int i = 0; i < byState.length; i++) {
                    byState[i] += tile.byState[i];
                }
                valid += tile.valid;
            }
        }
        final int tileCount = tiles.size();
        // dirtyTiles：本阶段没有异步重建队列，恒为 0。
        return new LodStats(tileCount, tileCount * COLUMNS, valid, byState, 0);
    }

    @Override
    public void clear() {
        tiles.clear();
        // clear 不逐个 tile 通知：调用方（换世界）本来就要整体丢弃渲染资源。
    }

    /**
     * 淘汰对账用：把当前所有 tile 键拷进 out。包含 fillState 已被清掉、
     * 也没建过网格的“孤儿 tile”（1.5.29 修的 L2 tiles 膨胀来源），所以不能只看追踪集合。
     */
    public void addTileKeys(java.util.Collection<Long> out) {
        out.addAll(tiles.keySet());
    }

    /** 当前 store 里的 tile 数（淘汰兜底判溢用）。 */
    public int tileCount() {
        return tiles.size();
    }

    /** 有数据（至少一列有效）的 tile 数：HUD 的 fill= 口径（D）。 */
    public int tilesWithData() {
        int n = 0;
        for (Tile tile : tiles.values()) {
            synchronized (tile.lock) {
                if (tile.valid > 0) {
                    n++;
                }
            }
        }
        return n;
    }

    @Override
    public void removeTile(int tx, int tz) {
        tiles.remove(key(tx, tz));
        // stats() 每次从 tiles 现算，无需额外维护计数；也不通知监听器（没有新数据）。
    }

    @Override
    public void close() {
        clear();
    }

    // ------------------------------------------------------------------ 存储

    private static final class Tile {
        final short[] heights = new short[COLUMNS]; // 绝对 Y，初始 0
        final int[] rgb = new int[COLUMNS];
        final byte[] light = new byte[COLUMNS];     // packed block<<4|sky，初值由构造器填 DEFAULT_LIGHT
        final byte[] state = new byte[COLUMNS];     // State.ordinal()，初始 0 = NONE
        final int[] byState = new int[STATES.length];
        final Object lock = new Object();
        int valid;
        int version;

        Tile() {
            // 新 tile 的 1024 列全部是 NONE，统计基数必须从 1024 起算。
            byState[State.NONE.ordinal()] = COLUMNS;
            // 从未写过的列 lightAt 也要与 ColumnView.NONE 一致（0x0F），否则 NONE 读出来是 0。
            java.util.Arrays.fill(light, (byte) ColumnView.DEFAULT_LIGHT);
        }
    }
}

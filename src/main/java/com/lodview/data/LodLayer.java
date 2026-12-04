package com.lodview.data;

import com.lodview.core.LayerLayout;
import com.lodview.store.MapLodStore;

/**
 * 一层 LOD 的运行时组合：布局（cell / 覆盖范围）+ 数据表（store）+ 填充器（filler）。
 *
 * <p>现在的 L2 就是“一层”。接 L3 时新增一个 {@code LodLayer(declared[1], ...)}，
 * 把 tick 里的循环改成遍历 {@code List<LodLayer>}，上层不用再碰 store/filler 的构造细节。
 *
 * <p>线程约束：store 允许主线程与 worker 通过 {@link MapLodStore} 的读写接口访问；
 * filler 只在主线程 tick 里使用（内部持有复用数组，非线程安全）。
 */
public final class LodLayer {

    private final LayerLayout.Layer layout;
    private final MapLodStore store;
    private final LodTileFiller filler;
    private final com.lodview.core.RecordStore records;
    private final int maxRadiusTiles;

    public LodLayer(LayerLayout.Layer layout, ColumnSupplier supplier,
                    int interpPasses, int maxRadiusTiles) {
        this.layout = layout;
        this.store = new MapLodStore(layout.cell());
        this.records = new com.lodview.core.RecordStore();
        this.filler = new LodTileFiller(store, supplier, interpPasses, records);
        this.maxRadiusTiles = maxRadiusTiles;
    }

    /** 本层唯一的 per-tile 记录表（填充位与版本记忆共用）。 */
    public com.lodview.core.RecordStore records() {
        return records;
    }

    public LayerLayout.Layer layout() {
        return layout;
    }

    public MapLodStore store() {
        return store;
    }

    public LodTileFiller filler() {
        return filler;
    }

    public int cell() {
        return layout.cell();
    }

    /**
     * L2 必须覆盖到 768 格（L3 的起点），否则低视距时 L2/L3 之间会留下空白环。
     * tile 23 覆盖 [736,768)，正好抵达 768；取 24 会多出 768–800 与 L3 重叠 32 格。
     */
    private static final int MIN_RADIUS_TILES = 23;

    /** 本层要建到多少个 tile 半径（tile 数）。原版视距越远，外圈越宽。 */
    public int radiusTiles(int renderDistanceChunks) {
        return Math.min(maxRadiusTiles, Math.max(renderDistanceChunks + 2, MIN_RADIUS_TILES));
    }

    /** 本层是否覆盖这个方块范围（用于“内圈让位给原版”这类判断）。 */
    public boolean coversBlocks(int blockRadius) {
        return blockRadius <= layout.endBlocks();
    }
}

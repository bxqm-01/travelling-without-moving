package com.lodview.core;

/**
 * tile 键的唯一编码。
 *
 * <p>L2（layer=0、cell=1）沿用历史编码 {@code (tx << 32) ^ (tz & 0xffffffffL)}，
 * 保证既有数据/缓存/检查器的数值不变；只有当 layer 或 cell 偏离默认值时才切到
 * “带层号”的编码，供将来多分辨率层共用一张表时区分。
 */
public final class TileKey {

    private TileKey() {
    }

    /** 兼容编码：仅 tile 坐标。 */
    public static long of(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xffffffffL);
    }

    /**
     * 带层号编码：{@code layer(3) | cellLog2(4) | tx(28) | tz(28)}，
     * tx/tz 取低 28 位（±1.34 亿 tile，远超世界边界）。
     */
    public static long of(int layer, int cell, int tx, int tz) {
        if (layer == 0 && cell == 1) {
            return of(tx, tz);
        }
        int cellLog2 = cell <= 0 ? 0 : Integer.numberOfTrailingZeros(cell);
        return ((long) (layer & 7) << 61)
                | ((long) (cellLog2 & 15) << 57)
                | (((long) tx & 0xFFFFFFFL) << 29)
                | ((long) tz & 0x1FFFFFFFL);
    }
}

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

    // ---- 解码（唯一入口：任何地方都不许再手写 >> 32 / 掩码）----

    /** 兼容编码下的 tile x。 */
    public static int tx(long key) {
        return (int) (key >> 32);
    }

    /** 兼容编码下的 tile z。 */
    public static int tz(long key) {
        return (int) key;
    }

    /** 带层号编码的层号（0–7）；兼容编码上无意义。 */
    public static int layer(long key) {
        return (int) ((key >>> 61) & 7L);
    }

    /** 带层号编码的 cell 边长（2 的幂）；兼容编码上无意义。 */
    public static int cell(long key) {
        return 1 << (int) ((key >>> 57) & 15L);
    }

    /** 带层号编码下的 tile x（28 位符号扩展）。 */
    public static int txStacked(long key) {
        return (int) ((key << 7) >> 36);
    }

    /** 带层号编码下的 tile z（28 位符号扩展）。 */
    public static int tzStacked(long key) {
        return (int) ((key << 36) >> 36);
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

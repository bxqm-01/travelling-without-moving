package com.lodview.core;

/**
 * 一个 tile 的只读快照。渲染层只允许消费它，不得回头查世界。
 *
 * <p>heights: 绝对 Y；rgb: 0xRRGGBB；light: 打包光照 {@code block<<4 | sky}（0..255，见
 * {@link ColumnView}）；state: {@link State#ordinal()}；valid: 非 NONE 的列数。
 *
 * <p>light 只对 present 列有意义：{@code state == NONE} 的列不会产生任何几何，
 * 其 light 值不会被渲染层读取。
 */
public record TileSnapshot(int tx, int tz, int version, int valid,
                           short[] heights, int[] rgb, byte[] light, byte[] state) {

    public static final int SIZE = 32;

    public int heightAt(int lx, int lz) {
        return heights[lz * SIZE + lx];
    }

    public int rgbAt(int lx, int lz) {
        return rgb[lz * SIZE + lx];
    }

    /** 该列打包光照（0..255，block&lt;&lt;4 | sky）；无符号读取，避免 byte 负值。 */
    public int lightAt(int lx, int lz) {
        return light[lz * SIZE + lx] & 0xFF;
    }

    public State stateAt(int lx, int lz) {
        return State.byOrdinal(state[lz * SIZE + lx]);
    }

    public boolean present(int lx, int lz) {
        return state[lz * SIZE + lx] != State.NONE.ordinal();
    }
}

package com.lodview.core;

/**
 * 一个 tile 的只读快照。渲染层只允许消费它，不得回头查世界。
 *
 * <p>heights: 绝对 Y；rgb: 0xRRGGBB；state: {@link State#ordinal()}；
 * valid: 非 NONE 的列数。
 */
public record TileSnapshot(int tx, int tz, int version, int valid,
                           short[] heights, int[] rgb, byte[] state) {

    public static final int SIZE = 32;

    public int heightAt(int lx, int lz) {
        return heights[lz * SIZE + lx];
    }

    public int rgbAt(int lx, int lz) {
        return rgb[lz * SIZE + lx];
    }

    public State stateAt(int lx, int lz) {
        return State.values()[state[lz * SIZE + lx]];
    }

    public boolean present(int lx, int lz) {
        return state[lz * SIZE + lx] != State.NONE.ordinal();
    }
}

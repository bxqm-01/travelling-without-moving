package com.lodview.core;

/** 数据层统计快照，供 HUD / 命令 / 断言使用。 */
public record LodStats(int tiles, int columns, int validColumns,
                       int[] byState, int dirtyTiles) {

    public int count(State s) {
        return byState[s.ordinal()];
    }

    public int missing() {
        return columns - validColumns;
    }
}

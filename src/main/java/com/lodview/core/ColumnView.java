package com.lodview.core;

/** 单列视图：高度（绝对 Y）、颜色（0xRRGGBB）、来源状态。 */
public record ColumnView(int height, int rgb, State state) {
    public static final ColumnView NONE = new ColumnView(0, 0, State.NONE);

    public boolean present() {
        return state != State.NONE;
    }
}

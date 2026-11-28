package com.lodview.core;

/**
 * 单列视图：高度（绝对 Y）、颜色（0xRRGGBB）、打包光照（{@code block<<4 | sky}，0..255）、来源状态。
 *
 * <p>light 的编码与 {@code lod_terrain} shader 一致：高 4 位方块光、低 4 位天空光
 * （0x0F = 方块光 0 / 天空光 15，与原版 {@code LightTexture.pack(block, sky)} 同口径）。
 * 光照未知（{@link State#NONE}、旧数据源、region/GEN 尚未升级）统一用
 * {@link #DEFAULT_LIGHT}，与 P5c 之前的占位值完全相同，所以渲染结果不会变暗。
 */
public record ColumnView(int height, int rgb, int light, State state) {

    /** 默认打包光照：方块光 0 / 天空光 15（= 0x0F）。 */
    public static final int DEFAULT_LIGHT = 0x0F;

    public static final ColumnView NONE = new ColumnView(0, 0, DEFAULT_LIGHT, State.NONE);

    /** 向后兼容：还没有光照数据的数据源按 {@link #DEFAULT_LIGHT} 落库。 */
    public ColumnView(int height, int rgb, State state) {
        this(height, rgb, DEFAULT_LIGHT, state);
    }

    public boolean present() {
        return state != State.NONE;
    }
}

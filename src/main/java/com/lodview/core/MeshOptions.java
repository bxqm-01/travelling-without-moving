package com.lodview.core;

/** 网格生成参数：采样步长、抬升、裙边、是否画墙、光照模式。 */
public record MeshOptions(int cell, float yOffset, int skirtDepth,
                          boolean walls, LightMode lightMode) {

    public enum LightMode {
        /** 顶点色 × lightmap：顶点 alpha 携带 packed light（{@code block<<4 | sky}），由 shader 查光照贴图。 */
        LIGHTMAP,
        /** 纯顶点色：alpha 恒 255，不查 lightmap（旧 L3/FarTiers 的口径）。 */
        FLAT
    }

    public static final MeshOptions DEFAULT =
            new MeshOptions(1, 0.05f, 8, true, LightMode.LIGHTMAP);
}

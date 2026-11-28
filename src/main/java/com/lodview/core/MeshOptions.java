package com.lodview.core;

/** 网格生成参数：采样步长、抬升、裙边、是否画墙、光照模式。 */
public record MeshOptions(int cell, float yOffset, int skirtDepth,
                          boolean walls, LightMode lightMode) {

    public enum LightMode {
        /** 顶点色 × 光照贴图（现有 L2 的做法）。 */
        LIGHTMAP,
        /** 纯顶点色（现有 L3/FarTiers 的做法）。 */
        FLAT
    }

    public static final MeshOptions DEFAULT =
            new MeshOptions(1, 0.05f, 8, true, LightMode.FLAT);
}

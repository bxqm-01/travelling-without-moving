package com.lodview.core;

/**
 * 网格生成参数：采样步长、抬升、裙边、是否画墙、光照模式与贪心顶面。
 *
 * <p>这些值全部是<b>入参</b>，不在构建过程里读静态状态：同一快照 + 同一 options 必须得到
 * 同一份顶点字节（离线对比见 {@code scratch/MeshHash}）。options 由 {@code LodRuntime}
 * 每 tick 构造一次传进来。
 */
public record MeshOptions(int cell, float yOffset, int skirtDepth,
                          boolean walls, LightMode lightMode, boolean greedyTop) {

    public enum LightMode {
        /** 顶点色 × lightmap：顶点 alpha 携带 packed light（{@code block<<4 | sky}），由 shader 查光照贴图。 */
        LIGHTMAP,
        /** 纯顶点色：alpha 恒 255，不查 lightmap（旧 L3/FarTiers 的口径）。 */
        FLAT
    }

    /**
     * 与旧 L3 路径逐顶点对齐的默认值。
     *
     * <p>{@code yOffset = -0.05f}：旧路径 {@code LodRenderer.Y_OFFSET}（以及 {@code FarTiers}、
     * {@code Lod2Renderer}）都是 <em>负</em> 0.05——顶面压到真实地表下 0.05 格。这不是美观微调：
     * {@code LodCompositor} 按视距比较 lod / vanilla 深度决定取谁，抬到地表<em>上</em> 0.05 会让
     * LOD 在掠射角下赢下大片真实地形（观感“整个 LOD 变成一个平面”，俯视时又翻回真实地形）；
     * 沉下去则真实地形永远赢，与旧路径同口径。
     *
 * <p>{@code skirtDepth = 1}：裙边只留 1 格，避免在数据边界出现醒目的垂直色带；
 * 真正的远景遮挡交给水汽/雾和地形本身。
 */
    public static final int SKIRT_DEPTH = 1;

    public static final MeshOptions DEFAULT =
            new MeshOptions(1, -0.05f, SKIRT_DEPTH, true, LightMode.LIGHTMAP, false);

    /** 运行时唯一的标准选项（各层只传 cell，不各自拼字段）。 */
    public static MeshOptions defaultFor(int cell) {
        return new MeshOptions(cell, -0.05f, SKIRT_DEPTH, true, LightMode.LIGHTMAP, true);
    }
}

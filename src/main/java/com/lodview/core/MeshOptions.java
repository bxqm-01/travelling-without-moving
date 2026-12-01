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

    /**
     * 与旧 L3 路径逐顶点对齐的默认值。
     *
     * <p>{@code yOffset = -0.05f}：旧路径 {@code LodRenderer.Y_OFFSET}（以及 {@code FarTiers}、
     * {@code Lod2Renderer}）都是 <em>负</em> 0.05——顶面压到真实地表下 0.05 格。这不是美观微调：
     * {@code LodCompositor} 按视距比较 lod / vanilla 深度决定取谁，抬到地表<em>上</em> 0.05 会让
     * LOD 在掠射角下赢下大片真实地形（观感“整个 LOD 变成一个平面”，俯视时又翻回真实地形）；
     * 沉下去则真实地形永远赢，与旧路径同口径。
     *
     * <p>{@code skirtDepth = 24}：旧 L3 调 {@code ColumnMesher.emit(..., 1, Y_OFFSET, 24)}
     * （{@code FarTiers} 的 8 是给 4/8 格粗采样的 T2/T3 用的，v2 目前只建 cell=1）。
     */
    public static final MeshOptions DEFAULT =
            new MeshOptions(1, -0.05f, 24, true, LightMode.LIGHTMAP);

    /**
     * 采样列（GEN/GEN2/INTERP）的天光补偿级数。这些列没有真实光照，夜里远景整片发黑，
     * 玩家找不到村庄/岩浆这类亮点；这里只抬天光、不动方块光，真实来源（LIVE/REGION）不受影响。
     * 由 F11 循环切换（0/2/4/6），不需要重启。
     */
    public static volatile int LIGHT_BOOST = 2;

    /**
     * 2D 贪心合并顶面（默认关的实验开关）：同高、同色、同光照的相邻顶面合成一个矩形。
     * <p>只影响顶面，墙面仍逐列生成，所以不改变接缝规则。几何层面的改动，需实机确认无接缝后
     * 才考虑默认开启；离线对比见 {@code scratch/GreedyCheck}。
     */
    public static volatile boolean GREEDY_TOP = false;
}

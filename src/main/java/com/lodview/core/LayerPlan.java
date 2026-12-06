package com.lodview.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 这次运行要开哪几层。
 *
 * <p>“层表”（{@link LayerLayout}）是设计口径，“激活层”是运行时口径：
 * <ul>
 *   <li>L2 永远在（它负责原版之外的第一圈）；</li>
 *   <li>L3 由 {@code -Dlodview.l3off=true} 关（默认开）；</li>
 *   <li>L4 只在 {@code -Dlodview.layers=4} 且显式允许时开（默认关，理由见 PLAN-1.6）。</li>
 * </ul>
 *
 * <p>本类只决定“开哪几层”，不建 tile、不分配内存；真正的实例由 {@code LayerStack} 建。
 */
public final class LayerPlan {

    private LayerPlan() {
    }

    /** 当前要激活的层（按近→远）。 */
    public static List<LayerLayout.Layer> active() {
        return active(l3Enabled(), l4Enabled());
    }

    /** 测试/诊断用：显式指定开关。 */
    public static List<LayerLayout.Layer> active(boolean l3, boolean l4) {
        final List<LayerLayout.Layer> out = new ArrayList<>(3);
        out.add(LayerLayout.byCell(1));                 // L2：cell=1，0–768
        if (l3) {
            out.add(LayerLayout.byCell(2));             // L3：cell=2，768–1024
        }
        if (l4) {
            out.add(LayerLayout.byCell(4));             // L4：cell=4，1024–2048
        }
        return out;
    }

    /** L3 默认开；{@code -Dlodview.l3off=true} 可关（排障用）。 */
    public static boolean l3Enabled() {
        return !Boolean.getBoolean("lodview.l3off");
    }

    /**
     * L4 默认关。开启需要两个条件同时满足，避免“开关打开却静默无事发生”：
     * <ol>
     *   <li>{@code -Dlodview.layers=4}；</li>
     *   <li>数据源允许（当前只接受 region-only：不抬生成半径，未探索区留空）。</li>
     * </ol>
     */
    public static boolean l4Enabled() {
        return "4".equals(System.getProperty("lodview.layers", "").trim())
                && !Boolean.getBoolean("lodview.l4gen");
    }

    /**
     * 某层“应该从哪一格开始画”（tile 单位）。
     *
     * <p>注意：L2 的 skip 不是 0，而是“原版覆盖半径”{@code max(1, rd/2)}；
     * L3 的 skip 是上一层的外沿（768/64 = 12）。两者语义不同，故必须按层给。
     */
    public static int skipTiles(LayerLayout.Layer layer, int rdChunks, int innerTilesL2) {
        if (layer.cell() == 1) {
            return Math.max(1, innerTilesL2);
        }
        final int tileBlocks = layer.tileBlocks();
        return Math.max(1, (layer.startBlocks() + tileBlocks - 1) / tileBlocks);
    }

    /** 某层的最大 tile 半径（含）。 */
    public static int radiusTiles(LayerLayout.Layer layer) {
        final int tileBlocks = layer.tileBlocks();
        return Math.max(1, (layer.endBlocks() + tileBlocks - 1) / tileBlocks);
    }

    /**
     * 父层覆盖谓词（纯函数）：父层已覆盖到 {@code parentEnd}，子层 tile 覆盖
     * {@code [tileStart, tileEnd]}（格）。只有父层覆盖到该区间一半以上才允许交接，
     * 否则子层先画出来、父层还没数据，会出现“近处空、远处有”的裂缝。
     *
     * <p>注意：判的是<b>覆盖下界</b>，不是“父 tile 存在”（后者正是 1.4.x 父层谓词失效的原因）。
     */
    public static boolean parentCovers(double tileStart, double tileEnd, double parentEnd) {
        if (!(tileEnd > tileStart)) {
            return false;
        }
        final double half = tileStart + (tileEnd - tileStart) * 0.5;
        return parentEnd >= half;
    }
}

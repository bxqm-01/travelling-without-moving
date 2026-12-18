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
 *   <li>L4 默认开（region-only：不抬生成半径，未探索区留空）；{@code -Dlodview.l4off=true} 排障时关。</li>
 *   <li>L5 默认开（cell=8，2048–4096，region-only）；{@code -Dlodview.l5off=true} 可关。</li>
 * </ul>
 *
 * <p>本类只决定“开哪几层”，不建 tile、不分配内存；真正的实例由 {@code LayerStack} 建。
 */
public final class LayerPlan {

    private LayerPlan() {
    }

    /** 当前要激活的层（按近→远）。 */
    public static List<LayerLayout.Layer> active() {
        return build(l3Enabled(), l4Enabled(), l5Enabled(), l6Enabled(), l7Enabled());
    }

    /** 测试/诊断用：显式指定开关。 */
    public static List<LayerLayout.Layer> active(boolean l3, boolean l4) {
        return build(l3, l4, false, false, false);
    }

    /** L6/L7 默认关（region-only，最远 16384 格；显式 -Dlodview.l6=true / -Dlodview.l7=true 开启）。 */
    public static List<LayerLayout.Layer> active(boolean l3, boolean l4, boolean l5, boolean l6, boolean l7) {
        return build(l3, l4, l5, l6, l7);
    }

    private static List<LayerLayout.Layer> build(boolean l3, boolean l4, boolean l5, boolean l6, boolean l7) {
        final List<LayerLayout.Layer> out = new ArrayList<>(6);
        // 单一真值：按 LayerLayout.DECLARED 的顺序与属性挑层，不再在这里重复区间数字。
        for (final LayerLayout.Layer layer : LayerLayout.declared()) {
            if (layer.cell() == 1) {
                out.add(layer);                          // L2：基础环，始终启用
            } else if (layer.cell() == 2) {
                if (l3) {
                    out.add(layer);                      // L3：GEN 数据源
                }
            } else if (layer.cell() == 4) {
                if (l4) {
                    out.add(layer);                      // L4：region-only
                }
            } else if (layer.cell() == 8) {
                if (l5) {
                    out.add(layer);                      // L5：region-only（默认关）
                }
            } else if (layer.cell() == 16) {
                if (l6) {
                    out.add(layer);                      // L6：region-only（默认关）
                }
            } else if (layer.cell() == 32) {
                if (l7) {
                    out.add(layer);                      // L7：region-only（默认关）
                }
            }
        }
        return out;
    }

    /** L3 默认开；{@code -Dlodview.l3off=true} 可关（排障用）。 */
    public static boolean l3Enabled() {
        return !Boolean.getBoolean("lodview.l3off");
    }

    /**
     * L4 默认开（cell=4，1024–2048，tile 边长 128 块）。
     *
     * <p>数据源只用 LIVE/REGION（GEN 半径 64 区块 = 1024 块，正好到 L4 的起点，L4 区间内
     * GEN 本来就没有数据），未探索区留空属预期；不抬生成半径。{@code -Dlodview.l4off=true} 排障时关。
     */
    public static boolean l4Enabled() {
        return !Boolean.getBoolean("lodview.l4off");
    }

    public static boolean l5Enabled() {
        return !Boolean.getBoolean("lodview.l5off");
    }

    public static boolean l6Enabled() {
        return Boolean.getBoolean("lodview.l6");
    }

    public static boolean l7Enabled() {
        return Boolean.getBoolean("lodview.l7");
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
        return layer.tilesPerSide();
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

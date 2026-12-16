package com.lodview.core;

import java.util.Objects;

/**
 * 一层 LOD 的静态规格：哪一段格子、多大范围、在共享预算里占多少。
 *
 * <p>层只是“配置”，计算路径只有一条；将来加第三层只是多一个 {@code LayerSpec}，
 * 不需要再复制一份 tick/mesh/draw 逻辑。
 */
public final class LayerSpec {

    public final int id;
    /** 一个 LOD 列覆盖多少方块（1=每格一列，2=每 2×2 一格……）。 */
    public final int cell;
    /** 本层从多少方块半径开始（含）。 */
    public final int startBlocks;
    /** 本层到多少方块半径结束（含）。 */
    public final int endBlocks;
    /** 与其它层共享预算时的占比（1..100）。单层用 100。 */
    public final int sharePercent;

    private LayerSpec(int id, int cell, int startBlocks, int endBlocks, int sharePercent) {
        this.id = id;
        this.cell = cell;
        this.startBlocks = startBlocks;
        this.endBlocks = endBlocks;
        this.sharePercent = sharePercent;
    }

    /**
     * 从层表派生规格：id/cell/start/end 的唯一来源是 {@link LayerLayout#declared()}，
     * 这里不再接受第二套数字，避免运行时 spec 与层表漂移。
     */
    public static LayerSpec from(LayerLayout.Layer layer, int sharePercent) {
        if (layer == null) {
            throw new IllegalArgumentException("layer == null");
        }
        return new LayerSpec(layer.index(), layer.cell(), layer.startBlocks(), layer.endBlocks(),
                Math.max(1, Math.min(100, sharePercent)));
    }

    /** 把总预算按占比分给本层；至少 1，避免小占比把某层饿死。 */
    public int budget(int total) {
        if (total <= 0) {
            return 0;
        }
        return Math.max(1, (int) Math.round(total * (sharePercent / 100.0)));
    }

    @Override
    public String toString() {
        return "L" + id + "(cell=" + cell + "," + startBlocks + "-" + endBlocks
                + "," + sharePercent + "%)";
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof LayerSpec other)) {
            return false;
        }
        return id == other.id && cell == other.cell && startBlocks == other.startBlocks
                && endBlocks == other.endBlocks && sharePercent == other.sharePercent;
    }

    @Override
    public int hashCode() {
        return Objects.hash(id, cell, startBlocks, endBlocks, sharePercent);
    }
}

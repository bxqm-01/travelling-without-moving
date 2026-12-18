package com.lodview.core;

/**
 * 阶段 D：LOD 宽投影的 near/far 与档位远度的统一口径（纯函数，ViewRangeCheck 断言）。
 *
 * <p>默认仍保留 far=12000（1.5.x 基线）；开启更远层（L5–L7）时 far 随最外层数据边界扩大。
 * near 从 0.05 提到 8 格：LOD 最内圈（原版视距外）远大于 8 格，提高深度精度、减少接缝 z-fight；
 * 合成器用同一组 near/far 线性化深度，画面不变。
 */
public final class ViewRange {

    public static final float NEAR = 8.0f;
    public static final float BASE_FAR = 12000.0f;
    /** 边缘余量：投影 far 至少比最外层数据半径多这么多格。 */
    public static final float FAR_MARGIN = 512.0f;

    private ViewRange() {
    }

    public static float farFor(int activeFarBlocks) {
        final float need = Math.max(768, activeFarBlocks) + FAR_MARGIN;
        return Math.max(BASE_FAR, need);
    }

    public static float nearFor() {
        return NEAR;
    }
}

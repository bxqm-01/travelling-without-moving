package com.lodview.core;

/**
 * 「墨水式」扩张曲线（PLAN-2.0 §11）：玩家在一个地方待得越久，允许的加载半径越远。
 *
 * <p>用对数曲线而不是线性：前几十秒涨得快（新玩家/刚落地的体感），之后每往外一环
 * 需要成倍更久的驻留（收敛性）。参数按秒给，tick 由调用方换算。
 *
 * <p>纯函数，便于离线验证单调性与“前快后慢”。
 */
public final class SettleCurve {

    /** 参考时长：60 秒（1200 tick）。t = 60s 时半径约 1.35×rMin。 */
    public static final int REFERENCE_SECONDS = 60;

    private SettleCurve() {
    }

    /**
     * 当前允许半径（格）。
     *
     * @param rMin       起步半径（格），通常等于当前层表的最小可画半径
     * @param rMax       上限（格），由档位/层表给出
     * @param dwellTicks 在当前区域连续驻留的 tick 数
     */
    public static int radiusAt(int rMin, int rMax, long dwellTicks) {
        if (rMax <= rMin) {
            return Math.max(0, rMin);
        }
        if (dwellTicks <= 0L) {
            return Math.max(0, rMin);
        }
        final double refTicks = REFERENCE_SECONDS * 20.0;
        // 1 + 0.5·ln(1 + t/T)：t=T 时 1.35×，t=10T 时 2.15×，t=60T 时 3.3×
        final double k = 1.0 + 0.5 * Math.log1p(dwellTicks / refTicks);
        final long r = Math.round(rMin * k);
        return (int) Math.min(rMax, Math.max(rMin, r));
    }

    /** 连续驻留多少 tick 才允许从 rMin 扩到某个半径（用于 HUD/日志解释）。 */
    public static long ticksToReach(int rMin, int targetBlocks) {
        if (rMin <= 0 || targetBlocks <= rMin) {
            return 0L;
        }
        final double refTicks = REFERENCE_SECONDS * 20.0;
        final double k = targetBlocks / (double) rMin;
        final double t = Math.exp((k - 1.0) / 0.5) - 1.0;
        return Math.max(0L, Math.round(t * refTicks));
    }
}

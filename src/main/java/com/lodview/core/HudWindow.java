package com.lodview.core;

/**
 * HUD 速率窗口的纯换算（D）：采样窗口固定 10 tick（0.5 s），换算成“每秒”。
 * 只做整数运算，避免再次出现“采样间隔 × 换算系数 ≠ 1 秒”的错误（1.4.21 曾把 ×5 当每秒）。
 */
public final class HudWindow {

    /** 采样窗口（tick）：10 tick = 0.5 s @ 20 TPS。 */
    public static final int SAMPLE_TICKS = 10;

    private HudWindow() {
    }

    /** 把窗口内增量 delta 换算为每秒（向下取整）。 */
    public static int perSecond(long delta, int ticks) {
        if (ticks <= 0) {
            return 0;
        }
        return (int) (delta * 20L / ticks);
    }

    /** 字节增量 → KB/s（向下取整）。 */
    public static int kbPerSecond(long bytes, int ticks) {
        if (ticks <= 0) {
            return 0;
        }
        return (int) (bytes / 1024L * 20L / ticks);
    }
}

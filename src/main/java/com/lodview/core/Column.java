package com.lodview.core;

/**
 * 列数据的唯一编解码入口。任何“打包/拆包”都必须走这里，别在业务代码里手写位移。
 *
 * <pre>
 * 位布局（第 63 位最高）：
 *   bits 40..63  height  绝对 Y（可负），存的就是漏斗里那一格“地表方块”的 y
 *   bits 32..39  light   block &lt;&lt; 4 | sky，各 4 位
 *   bits 24..31  保留     bit24 = 该列是自发光方块（仅 region 用；读取颜色时按需掩掉）
 *   bits  0..23  rgb     0xRRGGBB
 * </pre>
 */
public final class Column {

    /** 只取颜色，去掉 bit24 的自发光标记。 */
    public static final int RGB_MASK = 0x00FFFFFF;

    private Column() {
    }

    public static long pack(int y, int light, int rgb) {
        return ((long) y << 40)
                | ((long) (light & 0xFF) << 32)
                | (rgb & 0xFFFFFFFFL);
    }

    /** 绝对 Y；24 位符号扩展（负数如 -64 会正确还原）。用算术右移，不能用 >>>。 */
    public static int height(long col) {
        return (int) (col >> 40);
    }

    /** block &lt;&lt; 4 | sky，低 8 位。 */
    public static int light(long col) {
        return (int) ((col >>> 32) & 0xFF);
    }

    /** 0xRRGGBB（不含 bit24 标记）。 */
    public static int rgb(long col) {
        return (int) (col & RGB_MASK);
    }

    /** 颜色侧的附加标记位（bit24 = 自发光列）；build 时原样保留。 */
    public static final int RGB_FLAGS = 0xFF000000;

    /**
     * 列的最终裁决——LIVE / REGION / GEN 三路都必须走这里：
     * 颜色为 0 视为“这列没有数据”，返回 -1；光照统一按 {@code block<<4 | sky} 打包。
     */
    public static long build(int y, int block, int sky, int rgb) {
        final int c = rgb & RGB_MASK;
        if (c == 0) {
            return -1L;
        }
        return pack(y, ((block & 0xF) << 4) | (sky & 0xF), c | (rgb & RGB_FLAGS));
    }

    /** tile 键：高 32 位 tx，低 32 位 tz。 */
    public static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }
}

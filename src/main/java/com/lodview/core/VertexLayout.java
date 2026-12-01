package com.lodview.core;

import java.nio.ByteBuffer;

/**
 * 12B 顶点布局的编码层（尚未接入渲染）。
 *
 * <pre>
 * 0..1   x   int16  tile 内局部格（0..1024，cell ≤ 32 的 32 列）
 * 2..3   z   int16  同上
 * 4..5   y   int16  y×20（yOffset 是 0.05 的整数倍，故 1/20 格可精确还原）
 * 6..8   rgb 3×ubyte
 * 9      alpha ubyte（packed light）
 * 10..11 保留（面朝向 / cell 指数）
 * </pre>
 *
 * <p>接入时需要：shader 把 x/z 加回 tileOrigin、y 除以 20；VAO 步长 12、属性类型改 short。
 * 这些都是“必须看画面”的改动，见 {@code docs/VERTEX-12B.md}。本类只负责编码正确性，
 * 由 {@code scratch/VertexPackCheck} 做往返校验。
 */
public final class VertexLayout {

    public static final int BYTES = 12;
    public static final int OFF_X = 0;
    public static final int OFF_Z = 2;
    public static final int OFF_Y20 = 4;
    public static final int OFF_RGB = 6;
    public static final int OFF_ALPHA = 9;
    public static final int Y_SCALE = 20;

    private VertexLayout() {
    }

    public static void put(ByteBuffer out, int lx, float y, int lz, int rgb, int alpha) {
        out.putShort((short) lx);
        out.putShort((short) lz);
        out.putShort((short) Math.round(y * Y_SCALE));
        out.put((byte) ((rgb >> 16) & 0xFF));
        out.put((byte) ((rgb >> 8) & 0xFF));
        out.put((byte) (rgb & 0xFF));
        out.put((byte) (alpha & 0xFF));
        out.putShort((short) 0); // 保留
    }

    public static int x(ByteBuffer in) {
        return in.getShort();
    }

    public static int z(ByteBuffer in) {
        return in.getShort();
    }

    public static float y(ByteBuffer in) {
        return in.getShort() / (float) Y_SCALE;
    }

    public static int rgb(ByteBuffer in) {
        int r = in.get() & 0xFF;
        int g = in.get() & 0xFF;
        int b = in.get() & 0xFF;
        return (r << 16) | (g << 8) | b;
    }

    public static int alpha(ByteBuffer in) {
        return in.get() & 0xFF;
    }
}

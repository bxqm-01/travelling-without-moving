package com.lodview.render;

import org.joml.Matrix4f;

/**
 * V3a：本帧实际绘制 LOD 几何的屏幕（NDC）包围盒，供合成 pass 用 scissor 只处理这一块像素。
 *
 * <p>不依赖 Minecraft，只接收已经合并好的 {@code M = projection × view}（相机相对空间）。
 * 每层、每个通过视锥/遮挡剔除的 tile 在真正提交绘制前调用 {@link #includeBox}；
 * 同一帧跨所有层累积，{@link #reset} 在每帧 LOD 绘制开始时调用一次。
 *
 * <p>坐标系：OpenGL NDC，x/y ∈ [-1,1]；y=+1 是屏幕顶部。
 * 投影时对近平面（w=0）做边裁剪，避免相机在 tile 内或跨近平面时翻转/发散；
 * 任何非有限值或退化矩阵都会退回全屏（{@link #full()}），宁可多算也不裁掉要画的像素。
 */
public final class LodScreenBounds {

    /** 屏幕裁剪矩形（像素，原点左下角，与 glScissor 一致）。 */
    public record Rect(int x, int y, int w, int h) {
    }

    private static final float NEAR_EPS = 1e-5f;

    private static final float[] CX = new float[8];
    private static final float[] CY = new float[8];
    private static final float[] CZ = new float[8];
    private static final float[] CW = new float[8];

    private static final int[] EDGE = {
            0, 1, 1, 3, 3, 2, 2, 0,
            4, 5, 5, 7, 7, 6, 6, 4,
            0, 4, 1, 5, 2, 6, 3, 7
    };

    private static float minX = Float.POSITIVE_INFINITY;
    private static float maxX = Float.NEGATIVE_INFINITY;
    private static float minY = Float.POSITIVE_INFINITY;
    private static float maxY = Float.NEGATIVE_INFINITY;
    private static boolean any;
    private static boolean full;

    private LodScreenBounds() {
    }

    /** 每帧 LOD 开始绘制之前调用。 */
    public static void reset() {
        minX = Float.POSITIVE_INFINITY;
        maxX = Float.NEGATIVE_INFINITY;
        minY = Float.POSITIVE_INFINITY;
        maxY = Float.NEGATIVE_INFINITY;
        any = false;
        full = false;
    }

    /** 本帧是否至少提交过一块可见 tile（或已退回全屏）。 */
    public static boolean any() {
        return any;
    }

    /** 是否退回全屏（非有限投影等异常情况）。 */
    public static boolean full() {
        return full;
    }

    public static float minX() {
        return minX;
    }

    public static float maxX() {
        return maxX;
    }

    public static float minY() {
        return minY;
    }

    public static float maxY() {
        return maxY;
    }

    public static void markFull() {
        any = true;
        full = true;
    }

    /**
     * 把一个世界（相机相对）AABB 投影进本帧包围盒。
     *
     * @param m projection × view（相机相对空间）
     */
    public static void includeBox(float x0, float y0, float z0, float x1, float y1, float z1, Matrix4f m) {
        if (full) {
            return;
        }
        if (m == null) {
            markFull();
            return;
        }
        int n = 0;
        for (int i = 0; i < 8; i++) {
            final float x = (i & 1) == 0 ? x0 : x1;
            final float y = (i & 2) == 0 ? y0 : y1;
            final float z = (i & 4) == 0 ? z0 : z1;
            final float cx = m.m00() * x + m.m10() * y + m.m20() * z + m.m30();
            final float cy = m.m01() * x + m.m11() * y + m.m21() * z + m.m31();
            final float cz = m.m02() * x + m.m12() * y + m.m22() * z + m.m32();
            final float cw = m.m03() * x + m.m13() * y + m.m23() * z + m.m33();
            if (!Float.isFinite(cx) || !Float.isFinite(cy) || !Float.isFinite(cz) || !Float.isFinite(cw)) {
                markFull();
                return;
            }
            CX[i] = cx;
            CY[i] = cy;
            CZ[i] = cz;
            CW[i] = cw;
            if (cw > NEAR_EPS) {
                n++;
            }
        }
        // 8 个角全在近平面后面 = 整块在相机背后，被 GPU 裁掉，不贡献屏幕范围。
        if (n == 0) {
            return;
        }
        boolean added = false;
        for (int i = 0; i < 8; i++) {
            if (CW[i] > NEAR_EPS) {
                add(CX[i] / CW[i], CY[i] / CW[i]);
                added = true;
            }
        }
        for (int k = 0; k < EDGE.length; k += 2) {
            final int a = EDGE[k];
            final int b = EDGE[k + 1];
            final boolean inA = CW[a] > NEAR_EPS;
            final boolean inB = CW[b] > NEAR_EPS;
            if (inA == inB) {
                continue;
            }
            final float t = (NEAR_EPS - CW[a]) / (CW[b] - CW[a]);
            final float ix = CX[a] + (CX[b] - CX[a]) * t;
            final float iy = CY[a] + (CY[b] - CY[a]) * t;
            final float nx = ix / NEAR_EPS;
            final float ny = iy / NEAR_EPS;
            if (!Float.isFinite(nx) || !Float.isFinite(ny)) {
                markFull();
                return;
            }
            add(nx, ny);
            added = true;
        }
        if (added) {
            any = true;
        }
    }

    private static void add(float nx, float ny) {
        if (!Float.isFinite(nx) || !Float.isFinite(ny)) {
            markFull();
            return;
        }
        if (nx < minX) {
            minX = nx;
        }
        if (nx > maxX) {
            maxX = nx;
        }
        if (ny < minY) {
            minY = ny;
        }
        if (ny > maxY) {
            maxY = ny;
        }
    }

    /**
     * 把本帧 NDC 包围盒转成 framebuffer 像素裁剪矩形（左下角原点，与 glScissor 一致），
     * 四周各扩 pad 像素并 clamp 到屏幕内。没有任何可见范围时返回 null（可跳过合成）。
     */
    public static Rect pixelRect(int fbW, int fbH, int pad) {
        if (fbW <= 0 || fbH <= 0) {
            return null;
        }
        if (!any) {
            return null;
        }
        if (full) {
            return new Rect(0, 0, fbW, fbH);
        }
        final float nx0 = Math.max(-1.0f, minX);
        final float nx1 = Math.min(1.0f, maxX);
        final float ny0 = Math.max(-1.0f, minY);
        final float ny1 = Math.min(1.0f, maxY);
        if (nx0 > nx1 || ny0 > ny1) {
            return null;
        }
        int x0 = (int) Math.floor((nx0 * 0.5f + 0.5f) * fbW) - pad;
        int x1 = (int) Math.ceil((nx1 * 0.5f + 0.5f) * fbW) + pad;
        int y0 = (int) Math.floor((ny0 * 0.5f + 0.5f) * fbH) - pad;
        int y1 = (int) Math.ceil((ny1 * 0.5f + 0.5f) * fbH) + pad;
        x0 = clamp(x0, 0, fbW);
        x1 = clamp(x1, 0, fbW);
        y0 = clamp(y0, 0, fbH);
        y1 = clamp(y1, 0, fbH);
        if (x1 <= x0 || y1 <= y0) {
            return null;
        }
        return new Rect(x0, y0, x1 - x0, y1 - y0);
    }

    private static int clamp(int v, int lo, int hi) {
        return v < lo ? lo : (v > hi ? hi : v);
    }
}

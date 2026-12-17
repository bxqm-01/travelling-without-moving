package com.lodview.core;

/**
 * V1 合批的纯算术：把 arena 字节偏移换算成 glDrawArrays 的顶点下标，并给出复用缓冲的容量策略。
 *
 * <p>GL14.glMultiDrawArrays 的 first/count 单位都是**顶点**（与 glDrawArrays 一致）；
 * arena 槽位按 16 字节对齐（VERTEX_BYTES=16），所以字节偏移除以 16 恰好是顶点下标。
 */
public final class MultiDrawPlan {

    private MultiDrawPlan() {
    }

    /** 字节偏移 → 顶点下标；偏移必须非负且按顶点字节数对齐。 */
    public static int first(int offsetBytes, int vertexBytes) {
        if (vertexBytes <= 0) {
            throw new IllegalArgumentException("vertexBytes must be > 0");
        }
        if (offsetBytes < 0 || offsetBytes % vertexBytes != 0) {
            throw new IllegalArgumentException("unaligned offset " + offsetBytes);
        }
        return offsetBytes / vertexBytes;
    }

    /** 复用缓冲容量：够用就沿用，不够按 max(minCap, need, current*2) 扩。 */
    public static int capacity(int current, int need, int minCap) {
        if (current >= need) {
            return current;
        }
        return Math.max(minCap, Math.max(need, current * 2));
    }
}

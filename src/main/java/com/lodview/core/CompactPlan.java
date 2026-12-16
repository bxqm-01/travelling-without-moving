package com.lodview.core;

/**
 * 紧凑重排的纯计算：给定按旧偏移升序排列的区间，算出各自的新偏移。
 *
 * <p>调用方应先把结果存在临时数组里、等所有 GPU 拷贝都成功后再一次性写回 range，
 * 这样中途异常时旧 range 偏移仍和旧 VBO 一致（不会出现“VBO 没换、偏移先变了”的半更新）。
 */
public final class CompactPlan {

    private CompactPlan() {
    }

    /**
     * @param oldOffsets 每个活区间当前在旧 VBO 的字节偏移（顺序必须是按旧偏移升序）
     * @param vertices   每个区间的顶点数（&lt;=0 视为空区间：保留原偏移、不占新空间）
     * @param vertexBytes 每顶点字节数
     * @return 与入参等长的新偏移数组（新数组，不修改入参）
     */
    public static int[] plan(int[] oldOffsets, int[] vertices, int vertexBytes) {
        if (oldOffsets.length != vertices.length) {
            throw new IllegalArgumentException("oldOffsets.length != vertices.length");
        }
        final int[] out = new int[oldOffsets.length];
        int cursor = 0;
        for (int i = 0; i < oldOffsets.length; i++) {
            final int bytes = vertices[i] * vertexBytes;
            if (bytes <= 0) {
                out[i] = oldOffsets[i];
                continue;
            }
            out[i] = cursor;
            cursor += bytes;
        }
        return out;
    }
}

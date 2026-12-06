package com.lodview.core;

import java.nio.ByteBuffer;

/**
 * 计算层输出：独立的顶点缓冲 + 版本号，不含任何 GL 句柄。
 *
 * <p>{@code minY}/{@code maxY} 是世界坐标下的垂直包围（含裙边），供剔除与地平线判定使用；
 * 之前只有顶点数据，剔除只能用固定探针高度 {@code TILE_PROBE_Y}，高层地形会被误剔。
 * 旧的四参构造保留（{@code minY=maxY=0}），避免离线检查器/旧调用点编译失败。
 */
public record Mesh(ByteBuffer data, int vertexCount, int indexCount, int version,
                   float minY, float maxY) {

    public Mesh(ByteBuffer data, int vertexCount, int indexCount, int version) {
        this(data, vertexCount, indexCount, version, 0f, 0f);
    }
}

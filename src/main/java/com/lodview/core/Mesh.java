package com.lodview.core;

import java.nio.ByteBuffer;

/** 计算层输出：独立的顶点缓冲 + 版本号，不含任何 GL 句柄。 */
public record Mesh(ByteBuffer data, int vertexCount, int indexCount, int version) {
}

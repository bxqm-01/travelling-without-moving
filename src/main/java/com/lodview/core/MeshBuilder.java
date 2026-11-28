package com.lodview.core;

/**
 * 计算层：纯函数。输入快照，输出 Mesh；不得访问世界、文件、GL 状态。
 */
@FunctionalInterface
public interface MeshBuilder {
    Mesh build(TileSnapshot snapshot, MeshOptions options);
}

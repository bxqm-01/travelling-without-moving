package com.lodview.core;

/**
 * 数据层：唯一写者，渲染层只读。
 *
 * <p>不变量：
 * <ul>
 *   <li>I1 渲染出的每个顶点都来自 state != NONE 的列；</li>
 *   <li>I2 状态只能由本接口的实现写，数据源只能“提交候选”；</li>
 *   <li>I3 渲染线程不得通过本接口读取世界或文件；</li>
 *   <li>I4 快照带 version，落后的 mesh 不得绘制。</li>
 * </ul>
 */
public interface LodStore extends AutoCloseable {

    int TILE_SIZE = 32;

    /** 单列读取（供数据源/测试用，渲染线程不应逐列调用）。 */
    ColumnView column(int wx, int wz);

    /** 只读快照；无该 tile 时返回 null。 */
    TileSnapshot snapshot(int tx, int tz);

    /** 该 tile 的当前版本号；无数据返回 -1。 */
    int version(int tx, int tz);

    void addListener(TileListener listener);

    void removeListener(TileListener listener);

    LodStats stats();

    /** 释放全部数据（换世界时调用）。 */
    void clear();

    /** 丢弃一个 tile 的数据与统计（半径淘汰用）；不存在时无操作。 */
    void removeTile(int tx, int tz);
}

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

    /** 每 tile 的列数（列 = cell×cell 个方块）。与 cell 相乘才是 tile 的方块边长。 */
    int TILE_SIZE = 32;

    /** 每列覆盖的方块边长；L2 为 1，L3 起为 2/4/…。 */
    int cell();

    /** 一个 tile 的方块边长 = {@link #TILE_SIZE} × {@link #cell()}。 */
    default int tileBlocks() {
        return TILE_SIZE * cell();
    }

    /** 单列读取（供数据源/测试用，渲染线程不应逐列调用）。 */
    ColumnView column(int wx, int wz);

    /** 只读快照；无该 tile 时返回 null。 */
    TileSnapshot snapshot(int tx, int tz);

    /** 该 tile 的当前版本号；无数据返回 -1。 */
    int version(int tx, int tz);

    /**
     * 该 tile 已写入的列数（state != NONE）。无该 tile 返回 0。
     *
     * <p>与 {@link #version} 的区别：version 只有在整块被填满后才 +1，所以
     * “version &lt; 0 但列数 &gt; 0”就是“有数据却一直构不出来”——HUD 的 miss 用它度量。
     */
    int columnsWithData(int tx, int tz);

    LodStats stats();

    /** 释放全部数据（换世界时调用）。 */
    void clear();

    /** 丢弃一个 tile 的数据与统计（半径淘汰用）；不存在时无操作。 */
    void removeTile(int tx, int tz);
}

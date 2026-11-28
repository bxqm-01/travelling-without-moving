package com.lodview.pipeline;

/**
 * tile 边界之外那一圈邻居列的高度来源（cell 索引空间：{@code lx/lz ∈ [-1, 32]}）。
 *
 * <p>存在的理由：旧路径 {@code client.LodRenderer} 生成 L3 mesh 时用的高度数组是 34×34，
 * 外面多一圈从同一数据源（活区块 heightmap / region / gen）采出来的<em>真实</em>邻列
 * （{@code wx = tileX*32 + gx - 1}）。所以旧路径在 tile 公共边上照常画墙，且因为“只有比
 * 邻居高的一侧才画墙”，同一条边界只会被高的一侧画一面，既不留缝也不重复。
 *
 * <p>{@link ColumnPipeline} 的快照只有 32×32、拿不到邻 tile 的列，于是把这件事交给调用方：
 * 传了 {@code BorderHeights} 就按旧路径的 border 环口径出墙，传 {@code null} 则维持
 * “边界外未知、不画墙”。
 */
@FunctionalInterface
public interface BorderHeights {

    /** 无数据的哨兵值，与旧路径高度数组里的 {@code Integer.MIN_VALUE} 同值。 */
    int NONE = Integer.MIN_VALUE;

    /**
     * @param lx cell 索引，允许 {@code -1} 或 {@code 32}（即 tile 外紧邻的一列/一行）
     * @param lz 同上
     * @return 该列绝对 Y；无数据返回 {@link #NONE}（mesher 会按“洞边裙边”处理，与旧路径
     *         {@code base == Integer.MIN_VALUE → h - skirtDepth} 同构）
     */
    int heightAt(int lx, int lz);
}

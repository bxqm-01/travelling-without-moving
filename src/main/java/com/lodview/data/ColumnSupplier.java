package com.lodview.data;

import com.lodview.core.ColumnView;

/**
 * 一列 LOD 数据的供给源（P3 数据层入口）。
 *
 * <p>契约：
 * <ul>
 *   <li>返回 {@link ColumnView#NONE}（或 {@code null}，调用方按 NONE 处理）表示“这一列没有数据”，
 *       不得返回高度/颜色无意义的占位值；</li>
 *   <li>不得访问 GL，不得在渲染线程做文件 IO（I3：渲染线程不取数）；</li>
 *   <li>可以按任意顺序被调用，同一个坐标允许被重复查询（结果应稳定）。</li>
 * </ul>
 */
@FunctionalInterface
public interface ColumnSupplier {

    ColumnView column(int wx, int wz);

    /**
     * U5：批量取一行（世界 z 固定，沿 +X 以 {@code step} 为步长取 {@code count} 列，
     * 写入 {@code out[0..count-1]}，没数据的槽位必须写 {@link ColumnView#NONE}）。
     *
     * <p>默认实现逐列委托 {@link #column}；能按区块批量查表的实现（如 region）可覆写以减少
     * 每列重复的区块查找/world 检查。结果必须与逐列调用完全一致。
     */
    default void columnRow(int wx0, int wz, int step, int count, ColumnView[] out) {
        for (int i = 0; i < count; i++) {
            out[i] = column(wx0 + i * step, wz);
        }
    }
}

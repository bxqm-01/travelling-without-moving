package com.lodview.core;

/** 列数据的来源状态。渲染前只允许画非 NONE 的列。 */
public enum State {
    /** 没有数据（未生成、未写盘、被裁掉、异步未到，均归此类，需靠统计区分来源）。 */
    NONE,
    /** 来自客户端已加载区块（最准）。 */
    LIVE,
    /** 来自存档 region 文件。 */
    REGION,
    /** 来自生成队列近场 2 格采样。 */
    GEN2,
    /** 来自生成队列远场 8 格采样。 */
    GEN,
    /** 邻居平均补出来的近似值。 */
    INTERP
}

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
    INTERP;

    /** {@code values()} 每次返回新数组；按 ordinal 反查时用这份缓存，避免逐列 clone。 */
    private static final State[] ALL = values();

    /** 按 {@link #ordinal()} 取枚举，越界时退化为 NONE（数据损坏不应让渲染崩）。 */
    public static State byOrdinal(int ordinal) {
        return ordinal >= 0 && ordinal < ALL.length ? ALL[ordinal] : NONE;
    }

    /**
     * 来源可信度：数值越大越可信，低可信不得覆盖高可信。
     * NONE 只表示“无数据”，不参与比较（擦除是显式操作）。
     */
    public int priority() {
        return switch (this) {
            case LIVE -> 4;
            case REGION -> 3;
            case GEN2 -> 2;
            case GEN -> 1;
            case INTERP -> 0;
            case NONE -> -1;
        };
    }
}

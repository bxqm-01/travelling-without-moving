package com.lodview.core;

/**
 * 一条 tile 记录：把“调度态”集中在一个对象里，而不是散在若干张平行 map 中。
 *
 * <p>只由客户端主线程调度路径读写；worker 仍然只吃 {@code TileSnapshot} 深拷贝，
 * 所以这里不需要加锁。列数据本体仍留在数据层（{@code MapLodStore}），记录只描述
 * “它处于什么状态、哪一版、什么时候可以再试”。
 */
public final class LodRecord {

    public final long key;

    /** 调度状态（{@link State#NONE} 表示没有数据/已淘汰）。 */
    public State state = State.NONE;

    /** 数据版本（由数据层递增；-1 表示没有数据）。 */
    public int dataVersion = -1;

    /** 已成功上传的版本（-1 表示从未建成）。 */
    public int builtVersion = -1;

    /** 最近一次构建失败的数据版本（用于同版本不重复提交）。 */
    public int failedVersion = -1;

    /** 填充期状态位：bit0=已填过，bit1=已覆盖。 */
    public int fillState;

    /** 冷却到期的 tick（0 表示无冷却）。 */
    public int retryAt;

    public LodRecord(long key) {
        this.key = key;
    }

    public boolean stale(int version) {
        return builtVersion != version && failedVersion != version;
    }

    public void markBuilt(int version) {
        builtVersion = version;
        failedVersion = -1;
    }

    public void markFailed(int version) {
        failedVersion = version;
    }

    public void forget() {
        builtVersion = -1;
        failedVersion = -1;
        fillState = 0;
        retryAt = 0;
    }
}

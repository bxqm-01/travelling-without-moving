package com.lodview.core;

import java.util.Set;

/**
 * 重建闸门：决定“某个 tile 的某个数据版本，要不要提交去建 mesh”。
 *
 * <p>状态已经收进 {@link RecordStore} 的 per-tile {@link LodRecord}；本类保留原来的
 * 方法形状，避免调用方一次性改写。纯逻辑、无 GL、无线程。
 */
public final class RebuildGate {

    private final RecordStore records;

    public RebuildGate() {
        this(new RecordStore());
    }

    public RebuildGate(RecordStore records) {
        this.records = records;
    }

    /** 共享的记录表（要与 filler/淘汰共用同一张表时取它）。 */
    public RecordStore records() {
        return records;
    }

    /** 该 tile 的这一版是否需要提交重建。 */
    public boolean stale(long key, int version) {
        return records.stale(key, version);
    }

    /** 已建网格版本；-1 = 没建过（对账用）。 */
    public int builtVersion(long key) {
        return records.builtVersion(key);
    }

    /** 失败版本；-1 = 没失败过（对账用）。 */
    public int failedVersion(long key) {
        return records.failedVersion(key);
    }

    /** 记录“已上传成功”。 */
    public void markBuilt(long key, int version) {
        records.markBuilt(key, version);
    }

    /** 记录“这一版构建失败”，同版本不再提交。 */
    public void markFailed(long key, int version) {
        records.markFailed(key, version);
    }

    /** 该 tile 是否已有可画的网格（任何版本）。 */
    public boolean hasBuilt(long key) {
        return records.hasBuilt(key);
    }

    /** 该 tile 是否还有任何调度/填充记录。 */
    public boolean hasRecord(long key) {
        return records.hasRecord(key);
    }

    /** 数据变了/被淘汰：版本记忆清空，下一轮重新判断。 */
    public void forget(long key) {
        records.forget(key);
    }

    /** 删掉整条记录（淘汰时用）：只清版本会让记录永远留在表里（百万元素级泄漏）。 */
    public void removeRecord(long key) {
        records.remove(key);
    }

    /** 全部清空（换世界、换位置）。会连 fillState 一起清：数据已丢，重扫是必要的。 */
    public void clear() {
        records.clear();
    }

    /** 只清网格版本（数据没变、只需重建，如切亮度）：保留 fillState，避免整图重扫。 */
    public void clearBuilt() {
        records.clearBuilt();
    }

    /** 已建 tile 的快照（淘汰时与 filler 的跟踪表求并集用）。 */
    public Set<Long> builtKeys() {
        return records.builtKeys();
    }

    /** 失败表里的键（淘汰时与 built 求并集，否则失败键会一直涨）。 */
    public Set<Long> failedKeys() {
        return records.failedKeys();
    }

    /** 只有 retryAt 的孤儿记录键（淘汰时并集，防止只增不减）。 */
    public Set<Long> orphanRetryKeys() {
        return records.orphanRetryKeys();
    }

    /** 诊断用：排查“卡在失败态”时看这里。零运行成本，勿当死代码删除。 */
    public int builtCount() {
        return records.builtCount();
    }

    /** 诊断用：同上，失败表里有多少 tile 按当前版本被拒。 */
    public int failedCount() {
        return records.failedCount();
    }
}

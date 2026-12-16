package com.lodview.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * 单张 per-tile 记录表：替代“built/failed/fillState 各一张 map”的散落状态。
 *
 * <p>仅供客户端主线程调度路径使用。构造时可选是否线程安全（{@code ConcurrentHashMap}），
 * 便于 scratch 检查器复现并发写入；运行时用默认构造即可。
 */
public final class RecordStore {

    private final Map<Long, LodRecord> records;

    public RecordStore() {
        this(true);
    }

    public RecordStore(boolean concurrent) {
        this.records = concurrent ? new ConcurrentHashMap<>() : new HashMap<>();
    }

    public LodRecord record(long key) {
        LodRecord r = records.get(key);
        if (r != null) {
            return r;
        }
        final LodRecord created = new LodRecord(key);
        final LodRecord prev = concurrentPutIfAbsent(key, created);
        return prev != null ? prev : created;
    }

    private LodRecord concurrentPutIfAbsent(long key, LodRecord created) {
        if (records instanceof ConcurrentHashMap<Long, LodRecord> map) {
            return map.putIfAbsent(key, created);
        }
        final LodRecord prev = records.get(key);
        if (prev == null) {
            records.put(key, created);
        }
        return prev;
    }

    public LodRecord peek(long key) {
        return records.get(key);
    }

    /** 该 tile 是否还有任何调度/填充记录（淘汰时快速判存）。 */
    public boolean hasRecord(long key) {
        return records.containsKey(key);
    }

    public boolean stale(long key, int version) {
        final LodRecord r = records.get(key);
        return r == null || r.stale(version);
    }

    public void markBuilt(long key, int version) {
        record(key).markBuilt(version);
    }

    public void markFailed(long key, int version) {
        record(key).markFailed(version);
    }

    public boolean hasBuilt(long key) {
        final LodRecord r = records.get(key);
        return r != null && r.builtVersion >= 0;
    }

    /** 已建网格版本；-1 = 没建过（对账用）。 */
    public int builtVersion(long key) {
        final LodRecord r = records.get(key);
        return r == null ? -1 : r.builtVersion;
    }

    /** 失败版本；-1 = 没失败过（对账用）。 */
    public int failedVersion(long key) {
        final LodRecord r = records.get(key);
        return r == null ? -1 : r.failedVersion;
    }

    public void forget(long key) {
        final LodRecord r = records.get(key);
        if (r != null) {
            r.forget();
        }
    }

    // ---- 填充期状态位（FILLED/COVERED）：与版本记忆同表，但清除语义不同 ----

    /** 填充位：bit0=FILLED、bit1=COVERED；无记录返回 0。 */
    public int fillState(long key) {
        final LodRecord r = records.get(key);
        return r == null ? 0 : r.fillState;
    }

    public void orFillState(long key, int bits) {
        record(key).fillState |= bits;
    }

    /** 只清填充位，不动版本记忆（数据没变、只是要重填时用）。 */
    public void clearFill(long key) {
        final LodRecord r = records.get(key);
        if (r != null) {
            r.fillState = 0;
        }
    }

    /** 该 tile 下次允许重试的时刻（tick）；0 = 立即可试。 */
    public int retryAt(long key) {
        final LodRecord r = records.get(key);
        return r == null ? 0 : r.retryAt;
    }

    public void setRetryAt(long key, int tick) {
        record(key).retryAt = tick;
    }

    /** 已填过的 tile 键集合（覆盖位也算，便于淘汰求并集）。 */
    public Set<Long> trackedFill() {
        final Set<Long> out = new HashSet<>();
        for (Map.Entry<Long, LodRecord> e : records.entrySet()) {
            if (e.getValue().fillState != 0) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    public int fillCount() {
        int n = 0;
        for (LodRecord r : records.values()) {
            if ((r.fillState & 1) != 0) {
                n++;
            }
        }
        return n;
    }

    /** 删掉整条记录（真正不需要它了；区别于 forget 只清版本记忆）。 */
    public void remove(long key) {
        records.remove(key);
    }

    public void clear() {
        records.clear();
    }

    /** 只清网格版本记忆（数据没变、只需重建）：保留 fillState/retryAt。
     *  切亮度这类“重建但不重填”的全局选项必须用它，否则整张图会被当未填过重扫。 */
    public void clearBuilt() {
        for (LodRecord r : records.values()) {
            r.builtVersion = -1;
            r.failedVersion = -1;
        }
    }

    public Set<Long> builtKeys() {
        final Set<Long> out = new HashSet<>();
        for (Map.Entry<Long, LodRecord> e : records.entrySet()) {
            if (e.getValue().builtVersion >= 0) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    public Set<Long> failedKeys() {
        final Set<Long> out = new HashSet<>();
        for (Map.Entry<Long, LodRecord> e : records.entrySet()) {
            if (e.getValue().failedVersion >= 0) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    /**
     * 孤儿退避键：只有 retryAt、没有任何版本/填充记忆的记录。
     * <p>fillSome 对“没数据”的 tile 会 setRetryAt，这会新建一条记录；它不在 trackedFill /
     * built / failed 任何并集里，只增不减。淘汰时并入这些键，让记录随半径真正回收。
     */
    public Set<Long> orphanRetryKeys() {
        final Set<Long> out = new HashSet<>();
        for (Map.Entry<Long, LodRecord> e : records.entrySet()) {
            final LodRecord r = e.getValue();
            if (r.fillState == 0 && r.builtVersion < 0 && r.failedVersion < 0 && r.retryAt != 0) {
                out.add(e.getKey());
            }
        }
        return out;
    }

    public int size() {
        return records.size();
    }

    public int builtCount() {
        int n = 0;
        for (LodRecord r : records.values()) {
            if (r.builtVersion >= 0) {
                n++;
            }
        }
        return n;
    }

    public int failedCount() {
        int n = 0;
        for (LodRecord r : records.values()) {
            if (r.failedVersion >= 0) {
                n++;
            }
        }
        return n;
    }
}

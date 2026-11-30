package com.lodview.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 重建闸门：决定“某个 tile 的某个数据版本，要不要提交去建 mesh”。
 *
 * <p>三种记忆：
 * <ul>
 *   <li>已建（built）：这一版已经上传过，不用再建；</li>
 *   <li>失败（failed）：这一版建过但抛异常，同版本不再反复提交（否则坏 tile 会
 *       每 tick 重占 8 个重建名额，worker 空转、日志刷屏）；</li>
 *   <li>未知：新 tile 或数据版本刚变 ⇒ 应提交。</li>
 * </ul>
 *
 * <p>纯逻辑、无 GL、无线程；{@code LodRuntime} 只在客户端线程调用。放在这里是为了
 * 能被 scratch 检查器直接测，而不是埋在渲染控制器里。
 */
public final class RebuildGate {

    private final Map<Long, Integer> built = new HashMap<>();
    private final Map<Long, Integer> failed = new HashMap<>();

    /** 该 tile 的这一版是否需要提交重建。 */
    public boolean stale(long key, int version) {
        final Integer b = built.get(key);
        if (b != null && b == version) {
            return false;
        }
        final Integer f = failed.get(key);
        return f == null || f != version;
    }

    /** 记录“已上传成功”。 */
    public void markBuilt(long key, int version) {
        built.put(key, version);
        failed.remove(key);
    }

    /** 记录“这一版构建失败”，同版本不再提交。 */
    public void markFailed(long key, int version) {
        failed.put(key, version);
    }

    /** 该 tile 是否已有可画的网格（任何版本）。 */
    public boolean hasBuilt(long key) {
        return built.containsKey(key);
    }

    /** 数据变了/被淘汰：两边的记忆一起清，下一轮重新判断。 */
    public void forget(long key) {
        built.remove(key);
        failed.remove(key);
    }

    /** 全部清空（换世界、改全局选项）。 */
    public void clear() {
        built.clear();
        failed.clear();
    }

    /** 已建 tile 的快照（淘汰时与 filler 的跟踪表求并集用）。 */
    public Set<Long> builtKeys() {
        return new HashSet<>(built.keySet());
    }

    /** 失败表里的键（淘汰时与 built 求并集，否则失败键会一直涨）。 */
    public Set<Long> failedKeys() {
        return new HashSet<>(failed.keySet());
    }

    /** 诊断用：排查“卡在失败态”时看这里。零运行成本，勿当死代码删除。 */
    public int builtCount() {
        return built.size();
    }

    /** 诊断用：同上，失败表里有多少 tile 按当前版本被拒。 */
    public int failedCount() {
        return failed.size();
    }
}

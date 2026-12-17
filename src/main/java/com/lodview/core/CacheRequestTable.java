package com.lodview.core;

import java.util.HashMap;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;

/**
 * 磁盘缓存请求状态机（纯 Java，无 Minecraft 依赖，可离线测试）。
 *
 * <p>不变量：
 * <ul>
 *   <li>同一 key 同一时刻最多一个在途请求（{@link #begin} 返回 0 表示已有请求或本会话已试过）；</li>
 *   <li>每个请求带一个代次 gen；{@link #release} / {@link #clear} 使在途结果作废，迟到结果不得改任何状态；</li>
 *   <li>缺文件 / 坏文件 / IO 失败完成后清 requested，缺文件与坏文件保留 tried，IO 失败连续 2 次后保留 tried。</li>
 * </ul>
 */
public final class CacheRequestTable {

    private final Set<Long> requested = new HashSet<>();
    private final Set<Long> tried = new HashSet<>();
    private final Map<Long, Long> gen = new HashMap<>();
    private final Map<Long, Integer> fails = new HashMap<>();
    private long seq;

    /** 尝试开始一次请求；返回请求代次（&gt;0），若已试过或已有在途请求返回 0。 */
    public synchronized long begin(long k) {
        if (tried.contains(k) || !requested.add(k)) {
            return 0L;
        }
        tried.add(k);
        final long g = ++seq;
        gen.put(k, g);
        return g;
    }

    public synchronized boolean isCurrent(long k, long g) {
        final Long cur = gen.get(k);
        return cur != null && cur == g;
    }

    /** IO 成功或确认文件不存在/坏文件后的正常收尾；只有当前代次有效，旧代次返回 false 且不改状态。 */
    public synchronized boolean finish(long k, long g) {
        if (!isCurrent(k, g)) {
            return false;
        }
        requested.remove(k);
        gen.remove(k);
        return true;
    }

    /** IO 异常：当前代次才收尾；前一次失败允许重试（清 tried），第 2 次起保留 tried。 */
    public synchronized boolean fail(long k, long g) {
        if (!isCurrent(k, g)) {
            return false;
        }
        requested.remove(k);
        gen.remove(k);
        final int f = fails.merge(k, 1, Integer::sum);
        if (f < 2) {
            tried.remove(k);
        }
        return true;
    }

    /** tile 被淘汰/越界释放：作废在途请求并允许以后重新读盘。 */
    public synchronized void release(long k) {
        tried.remove(k);
        requested.remove(k);
        gen.remove(k);
        fails.remove(k);
    }

    /** 换世界/传送：清空请求状态并使所有在途 IO 作废。 */
    public synchronized void clear() {
        requested.clear();
        tried.clear();
        gen.clear();
        fails.clear();
    }

    public synchronized int requestedSize() {
        return requested.size();
    }

    public synchronized boolean isTried(long k) {
        return tried.contains(k);
    }
}

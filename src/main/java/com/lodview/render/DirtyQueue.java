package com.lodview.render;

import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;

/**
 * 每层的有界/无界脏 tile 队列：入队即去重，超过上限计数丢弃（供低频对账修复）。
 *
 * <p>L2 与 L3+ 共用这一份实现，取代原先 L2 的静态 DIRTY_TILES/QUEUED 与外层各自的
 * dirty/dirtySet/DIRTY_CAP 两套代码。只允许客户端主线程与事件发布线程访问：
 * 队列与去重集合都是并发容器；上限检查不是原子的，但只影响是否多丢一条事件（对账兜底）。
 */
final class DirtyQueue {

    private final Queue<Long> queue = new ConcurrentLinkedQueue<>();
    private final Set<Long> queued = ConcurrentHashMap.newKeySet();
    private final int cap;
    private int dropped;

    DirtyQueue(int cap) {
        this.cap = cap;
    }

    /** 入队（去重 + 上限）；真实入队返回 true。 */
    boolean add(long key) {
        if (queued.size() >= cap) {
            dropped++;
            return false;
        }
        if (!queued.add(key)) {
            return false;
        }
        queue.offer(key);
        return true;
    }

    /** 对账修复用：不受上限约束（低频、数量受环带大小约束）。 */
    void addForced(long key) {
        if (queued.add(key)) {
            queue.offer(key);
        }
    }

    Long peek() {
        return queue.peek();
    }

    /** 弹出队首并同步移除去重集合。 */
    Long poll() {
        final Long key = queue.poll();
        if (key != null) {
            queued.remove(key);
        }
        return key;
    }

    int size() {
        return queue.size();
    }

    /** 累计丢弃数（不重置，HUD/诊断读）。 */
    int dropped() {
        return dropped;
    }

    /** 读取并清零累计丢弃数（低频对账消费）。 */
    int takeDropped() {
        final int d = dropped;
        dropped = 0;
        return d;
    }

    void clear() {
        queue.clear();
        queued.clear();
        dropped = 0;
    }
}

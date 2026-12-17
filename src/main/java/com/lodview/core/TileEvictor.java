package com.lodview.core;

/**
 * 单一删除路径：所有“这个 tile 的网格/数据不要了”都从这里走，避免内圈挖空、
 * 覆盖让位、外侧淘汰、换世界各写一套、各漏一半。
 *
 * <p>当前唯一使用的强度是 {@link #evict}（丢 VBO + 数据 + 填充位，飞远/换世界/覆盖让位）。
 * 旧的 {@code mesh}/{@code fill} 半强度没有调用点，已删除（D）。
 *
 * <p>纯接口编排，不碰 GL/线程；渲染层实现 {@link Sink}。
 */
public final class TileEvictor {

    /** 由渲染/数据层实现的落点。 */
    public interface Sink {
        /** 清该 tile 的版本记忆（已建/失败）。 */
        void forgetRecord(long key);

        /** 释放该 tile 的网格（GL 必须在渲染线程）。 */
        void disposeMesh(int tx, int tz);

        /** 丢掉数据层里的列（之后要重新取数）。 */
        void dropData(int tx, int tz);

        /** 清填充位，允许重新 fill。 */
        void forgetFill(int tx, int tz);
    }

    private TileEvictor() {
    }

    /** 完整淘汰：网格 + 数据 + 填充位。 */
    public static void evict(Sink sink, long key, int tx, int tz) {
        sink.forgetRecord(key);
        sink.disposeMesh(tx, tz);
        sink.dropData(tx, tz);
        sink.forgetFill(tx, tz);
    }

    /** 淘汰判定：Chebyshev 距离超过 {@code limit} 个 tile。 */
    public static boolean outside(int tx, int tz, int centerTx, int centerTz, int limit) {
        return Math.max(Math.abs(tx - centerTx), Math.abs(tz - centerTz)) > limit;
    }
}

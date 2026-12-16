package com.lodview.core;

/**
 * 淘汰候选的环形枚举：只访问“新近越界”的那些 tile，不再每次扫全表并集。
 *
 * <p>方形边界下的 Chebyshev 环：距离 {@code r} 的环有 {@code 8r} 个格（r=0 时只有中心 1 格）。
 * 纯计算，无分配（回调式），供 L2 与各外层共用。
 */
public final class EvictRing {

    /** 访问一个 tile 坐标。 */
    public interface Sink {
        void accept(int tx, int tz);
    }

    private EvictRing() {
    }

    /** 枚举距离 {@code ctx,ctz} 恰好为 {@code ring} 的一圈（ring<=0 时只给中心格一次）。 */
    public static void ring(int ctx, int ctz, int ring, Sink sink) {
        if (ring <= 0) {
            sink.accept(ctx, ctz);
            return;
        }
        final int x0 = ctx - ring;
        final int x1 = ctx + ring;
        final int z0 = ctz - ring;
        final int z1 = ctz + ring;
        for (int tx = x0; tx <= x1; tx++) {
            sink.accept(tx, z0);
            sink.accept(tx, z1);
        }
        for (int tz = z0 + 1; tz <= z1 - 1; tz++) {
            sink.accept(x0, tz);
            sink.accept(x1, tz);
        }
    }

    /** 枚举 Chebyshev 距离在 {@code [fromRing, toRing]} 内的所有格。 */
    public static void rings(int ctx, int ctz, int fromRing, int toRing, Sink sink) {
        final int from = Math.max(0, fromRing);
        if (toRing < from) {
            return;
        }
        for (int r = from; r <= toRing; r++) {
            ring(ctx, ctz, r, sink);
        }
    }
}

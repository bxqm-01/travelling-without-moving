package com.lodview.core;

/**
 * 只读诊断计数器：为"到底哪一段慢"提供实测，不参与任何决策。
 *
 * <p>全部是 volatile long，累加式；HUD 用 {@link #line()} 打印均值与最大值。
 * 这些计数只由主线程与 mesh worker 写，读在主线程渲染，允许轻微竞争（只用于判断量级）。</p>
 */
public final class Diag {

    /** build（L2 worker / L3 主线程）累计与最大值，单位 ns。 */
    public static volatile long buildNanos;
    public static volatile long buildCount;
    public static volatile long buildMaxNanos;

    /** fillSome 累计，单位 ns。 */
    public static volatile long fillNanos;
    public static volatile long fillCount;

    /** 边界环采样（34×34 store.column）累计。 */
    public static volatile long brdNanos;
    public static volatile long brdCalls;

    /** GEN prune 最近一次耗时与删除条数。 */
    public static volatile long pruneNanos;
    public static volatile long pruneRemoved;
    public static volatile long pruneRuns;
    /** 本轮清理的是第几张表（0..6）。 */
    public static volatile int pruneStage;
    /** 这张表是否已扫完（false = 下轮从游标继续）。 */
    public static volatile boolean pruneDone = true;

    private Diag() {
    }

    public static void build(final long nanos) {
        buildNanos += nanos;
        buildCount++;
        if (nanos > buildMaxNanos) {
            buildMaxNanos = nanos;
        }
    }

    public static void fill(final long nanos) {
        fillNanos += nanos;
        fillCount++;
    }

    public static void borders(final long nanos, final int calls) {
        brdNanos += nanos;
        brdCalls += calls;
    }

    /** @param stage 本轮清理的是第几张表（0..6）；@param done 这张表是否已扫完（false = 下轮从游标继续） */
    public static void prune(final long nanos, final int removed, final int stage, final boolean done) {
        pruneNanos = nanos;
        pruneRemoved = removed;
        pruneStage = stage;
        pruneDone = done;
        pruneRuns++;
    }

    private static long avgUs(final long nanos, final long count) {
        return count <= 0 ? 0 : (nanos / count) / 1000;
    }

    /** 单行诊断：bld=均值/最大µs fill=均值µs brd=次数 prune=最近ms/条数。 */
    public static String line() {
        return "bld=" + avgUs(buildNanos, buildCount) + "/" + (buildMaxNanos / 1000) + "us"
                + " fill=" + avgUs(fillNanos, fillCount) + "us"
                + " brd=" + brdCalls
                + " prune=" + (pruneNanos / 1_000_000) + "ms/" + pruneRemoved
                + " s" + pruneStage + (pruneDone ? "" : "~");
    }
}

package com.lodview.core;

import java.util.ArrayList;
import java.util.List;

/**
 * 调度对账（M1-B/C3 第 1 步）：纯函数，不碰任何全局状态。
 *
 * <p>把「期望域」——玩家半径内、内圈之外的每个 tile——逐个和其它三张记忆比对，
 * 找出「该有却没有」「有数据却没建」「数据没了但网格/填充位还在」三类偏差。
 * 调用方只在 1 Hz 的低频对账里用它补洞，平时仍走事件；它本身不改任何东西，
 * 所以可以离线注入假 store 做单测。
 *
 * <p>为什么必须枚举期望域：事件只能告诉你「发生了什么」，告诉不了你「什么没发生」；
 * 淘汰、传送、视距变大之后的空洞都属于后者。
 */
public final class Reconciler {

    private Reconciler() {
    }

    /** 对账需要看到的最小状态。所有坐标都是 tile 坐标。 */
    public interface View {
        /** 数据版本；-1 = 没有数据。 */
        int dataVersion(int tx, int tz);

        /** 已建网格版本；-1 = 没建过。 */
        int builtVersion(int tx, int tz);

        /** 失败版本；-1 = 没失败过。 */
        int failedVersion(int tx, int tz);

        /** 填充位：bit0=FILLED、bit1=COVERED。 */
        int fillState(int tx, int tz);

        /** 下次允许重试的 tick；0 = 立即可试。 */
        int retryAt(int tx, int tz);
    }

    /** 需要调度器做的动作。 */
    public enum Act {
        /** 从没采过数据：安排一次 fill。 */
        FILL,
        /** 数据版本比网格新：安排一次重建。 */
        BUILD,
        /** 数据已经没了，但网格/填充位还留着：淘汰。 */
        EVICT
    }

    /** 一个待处理动作。 */
    public record Hit(int tx, int tz, Act act) {
    }

    /**
     * 只按「版本 + 填充位」对账的最小视图：L3 等外层用它。
     * 外层没有“失败版本”表（失败只由 retryAt 退避表达），所以比 {@link View} 少一项。
     */
    public interface Book {
        /** 数据版本；-1 = 没有数据。 */
        int version(int tx, int tz);

        /** 已建网格版本；-1 = 没建过。 */
        int builtVersion(int tx, int tz);

        /** 填充位：bit0=FILLED、bit1=COVERED。 */
        int fillState(int tx, int tz);

        /** 下次允许重试的 tick；0 = 立即可试。 */
        int retryAt(int tx, int tz);
    }

    /** 按 {@link Book} 扫期望域；语义与 {@link #scan} 相同（先 EVICT、再 FILL、最后 BUILD）。 */
    public static List<Hit> scanBook(int ctx, int ctz, int radiusTiles, int skipTiles,
                                     int nowTick, Book book) {
        return scanBookImpl(ctx, ctz, radiusTiles, skipTiles, nowTick, book, false);
    }

    /**
     * 外层方形环带（Chebyshev）版本的对账：域为 skipTiles ≤ cheb ≤ radiusTiles。
     * 与 {@code TilePolicy.outerWriteDomain} 同一把尺子。
     */
    public static List<Hit> scanBookSquare(int ctx, int ctz, int radiusTiles, int skipTiles,
                                           int nowTick, Book book) {
        return scanBookImpl(ctx, ctz, radiusTiles, skipTiles, nowTick, book, true);
    }

    private static List<Hit> scanBookImpl(int ctx, int ctz, int radiusTiles, int skipTiles,
                                          int nowTick, Book book, boolean square) {
        final List<Hit> evict = new ArrayList<>();
        final List<Hit> fill = new ArrayList<>();
        final List<Hit> build = new ArrayList<>();
        final int r = Math.max(0, radiusTiles);
        final int skip = Math.max(0, skipTiles);
        final long skip2 = (long) skip * skip;
        final long r2 = (long) r * r;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                final long d2 = (long) dx * dx + (long) dz * dz;
                if (square) {
                    final int cheb = Math.max(Math.abs(dx), Math.abs(dz));
                    if (cheb > r || cheb < skip) {
                        continue;
                    }
                } else if (d2 > r2 || d2 < skip2) {
                    continue;
                }
                final int tx = ctx + dx;
                final int tz = ctz + dz;
                final int data = book.version(tx, tz);
                final int built = book.builtVersion(tx, tz);
                final int fillState = book.fillState(tx, tz);
                if (data < 0) {
                    if (built >= 0 || fillState != 0) {
                        evict.add(new Hit(tx, tz, Act.EVICT));
                    } else if (book.retryAt(tx, tz) <= nowTick) {
                        fill.add(new Hit(tx, tz, Act.FILL));
                    }
                } else if (built != data) {
                    build.add(new Hit(tx, tz, Act.BUILD));
                }
            }
        }
        final List<Hit> out = new ArrayList<>(evict.size() + fill.size() + build.size());
        out.addAll(evict);
        out.addAll(fill);
        out.addAll(build);
        return out;
    }

    /**
     * 扫一遍期望域，返回需要处理的动作（顺序：先 EVICT，再 FILL，最后 BUILD）。
     *
     * @param ctx        玩家所在 tile x
     * @param ctz        玩家所在 tile z
     * @param radiusTiles 外层半径（含）
     * @param skipTiles  内圈半径（不含；由内层/原版负责）
     * @param nowTick    当前 tick，用于尊重 retryAt
     */
    public static List<Hit> scan(int ctx, int ctz, int radiusTiles, int skipTiles,
                                 int nowTick, View view) {
        final List<Hit> evict = new ArrayList<>();
        final List<Hit> fill = new ArrayList<>();
        final List<Hit> build = new ArrayList<>();
        final int r = Math.max(0, radiusTiles);
        final int skip = Math.max(0, skipTiles);
        final long skip2 = (long) skip * skip;
        final long r2 = (long) r * r;
        for (int dz = -r; dz <= r; dz++) {
            for (int dx = -r; dx <= r; dx++) {
                final long d2 = (long) dx * dx + (long) dz * dz;
                if (d2 > r2 || d2 < skip2) {
                    continue;
                }
                final int tx = ctx + dx;
                final int tz = ctz + dz;
                final int data = view.dataVersion(tx, tz);
                final int built = view.builtVersion(tx, tz);
                final int failed = view.failedVersion(tx, tz);
                final int fillState = view.fillState(tx, tz);
                if (data < 0) {
                    if (built >= 0 || failed >= 0 || fillState != 0) {
                        // 数据被淘汰/卸载了，但调度记忆还留着：先清，下一次对账再按需补。
                        evict.add(new Hit(tx, tz, Act.EVICT));
                    } else if (view.retryAt(tx, tz) <= nowTick) {
                        // 从没采过（或采集失败已过退避）：这才是“该有却没有”。
                        fill.add(new Hit(tx, tz, Act.FILL));
                    }
                } else if (built != data && failed != data) {
                    build.add(new Hit(tx, tz, Act.BUILD));
                }
            }
        }
        final List<Hit> out = new ArrayList<>(evict.size() + fill.size() + build.size());
        out.addAll(evict);
        out.addAll(fill);
        out.addAll(build);
        return out;
    }
}

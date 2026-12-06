package com.lodview.core;

/**
 * 「热力图」需求场（PLAN-2.0 §11）：每个 tile 记一份热度，玩家在附近待着就升温。
 *
 * <p>它只回答“这块地方玩家到底在不在”，不决定发多少生成请求——发多少由预算决定。
 * 需求优先级 = 热度（同热度再按距离），这样“待得久的地方先铺远”，而不是“四面八方一起铺”。
 *
 * <p>固定容量、无对象分配；坐标越界返回 0。
 */
public final class HeatField {

    /** 单 tile 的热度上限，防止长时间驻留后溢出。 */
    public static final int MAX_HEAT = 1000;

    private final int radiusTiles;
    private final int side;
    private final int[] heat;

    public HeatField(int radiusTiles) {
        this.radiusTiles = Math.max(1, radiusTiles);
        this.side = this.radiusTiles * 2 + 1;
        this.heat = new int[side * side];
    }

    private int index(int dx, int dz) {
        return (dz + radiusTiles) * side + (dx + radiusTiles);
    }

    /**
     * 每秒（20 tick）调用一次：把玩家所在 tile 周围的热度抬一点。
     *
     * <p>近处升得快、远处升得慢（墨水由中心向外渗），这样边缘不会先于中心被铺满。
     *
     * @param ctx     玩家 tile x
     * @param ctz     玩家 tile z
     * @param innerTiles 内圈（由原版/L2 负责）——内圈也记热度，用来判断“这里真的有人”
     */
    public void tick(int ctx, int ctz, int innerTiles) {
        for (int dz = -radiusTiles; dz <= radiusTiles; dz++) {
            for (int dx = -radiusTiles; dx <= radiusTiles; dx++) {
                final long d2 = (long) dx * dx + (long) dz * dz;
                if (d2 > (long) radiusTiles * radiusTiles) {
                    continue;
                }
                final int i = index(dx, dz);
                // 距离权重：中心每 tick +4，边缘 +1（至少 +1），并封顶
                final double dist = Math.sqrt(d2);
                final int gain = dist <= innerTiles ? 4 : (dist <= innerTiles * 2.0 ? 2 : 1);
                final int v = heat[i] + gain;
                heat[i] = Math.min(MAX_HEAT, v);
            }
        }
    }

    /** 当前热度；不在窗口内返回 0。 */
    public int heat(int dx, int dz) {
        if (dx < -radiusTiles || dx > radiusTiles || dz < -radiusTiles || dz > radiusTiles) {
            return 0;
        }
        return heat[index(dx, dz)];
    }

    /** 清空（传送/换世界）。 */
    public void clear() {
        java.util.Arrays.fill(heat, 0);
    }

    /** 已升温的 tile 数（热度 > 0），用于日志。 */
    public int warmTiles() {
        int n = 0;
        for (int v : heat) {
            if (v > 0) {
                n++;
            }
        }
        return n;
    }
}

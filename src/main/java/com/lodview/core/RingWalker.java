package com.lodview.core;

/**
 * 从内到外的方形环遍历：0 环是 (0,0)，之后每环 8r 个格子。
 *
 * <p>用途：进世界时“按近到远”请求磁盘缓存，而不是随机冒块。纯计算、可离线测。
 */
public final class RingWalker {

    private final int maxRing;
    private int ring;
    private int index;
    private int perimeter;

    public RingWalker(int maxRing) {
        this.maxRing = Math.max(0, maxRing);
        this.ring = 0;
        this.index = 0;
        this.perimeter = 1; // 0 环只有 1 个
    }

    /** 下一个格子（相对中心的 dx,dz）；遍历完返回 false。 */
    public boolean next(int[] out) {
        if (ring > maxRing) {
            return false;
        }
        if (perimeter == 1) {
            out[0] = 0;
            out[1] = 0;
            advance();
            return true;
        }
        final int r = ring;
        final int i = index;
        if (i < 2 * r) {
            out[0] = -r + i;
            out[1] = -r;
        } else if (i < 4 * r) {
            out[0] = r;
            out[1] = -r + (i - 2 * r);
        } else if (i < 6 * r) {
            out[0] = r - (i - 4 * r);
            out[1] = r;
        } else {
            out[0] = -r;
            out[1] = r - (i - 6 * r);
        }
        advance();
        return true;
    }

    private void advance() {
        index++;
        if (index >= perimeter) {
            index = 0;
            ring++;
            perimeter = ring == 0 ? 1 : 8 * ring;
            // 跳到下一个有效环（ring 可能已超过 maxRing）
            if (ring <= maxRing && ring > 0) {
                perimeter = 8 * ring;
            }
        }
    }

    /** 已走到的环（诊断用）。 */
    public int ring() {
        return ring;
    }
}

package com.lodview.core;

/**
 * 阶段 C：大气消光 + 边缘雾的纯函数（与 lod_terrain.fsh 同公式，FogCurveCheck 对拍）。
 *
 * <p>消光是固定的物理效果（与档位/加载策略无关）：{@code T(d) = exp(-(d/H)^1.25)}，
 * H=5120 格。边缘雾是工程手段：在当前 far 的最后 12% 把颜色平滑压到雾色，藏住数据边界；
 * 档位/远层变化时只需改 far，不改公式。
 */
public final class FogCurve {

    /** 消光标高（格）。 */
    public static final float H = 5120.0f;
    /** 消光曲线的幂次。 */
    public static final float POWER = 1.25f;
    /** 边缘雾起点 = far × 0.88（最后 12% 完全过渡到雾色）。 */
    public static final double EDGE_START_FRAC = 0.88;

    private FogCurve() {
    }

    public static boolean enabled() {
        return !Boolean.getBoolean(SwitchTable.FOG_OFF);
    }

    /** 大气透过率 T(d) ∈ (0,1]；d=0 时为 1。 */
    public static double transmittance(double distance) {
        if (distance <= 0.0) {
            return 1.0;
        }
        return Math.exp(-Math.pow(distance / H, POWER));
    }

    /** 边缘雾系数：far<=1 时关闭（返回 1）；否则最后 12% 用 smoothstep 从 1 降到 0。 */
    public static double edgeFactor(double distance, double far) {
        if (far <= 1.0) {
            return 1.0;
        }
        final double start = far * EDGE_START_FRAC;
        if (distance <= start) {
            return 1.0;
        }
        if (distance >= far) {
            return 0.0;
        }
        final double t = (distance - start) / (far - start);
        return 1.0 - (t * t * (3.0 - 2.0 * t));
    }

    /** 最终可见度 = 大气透过率 × 边缘雾系数。 */
    public static double visible(double distance, double far) {
        return transmittance(distance) * edgeFactor(distance, far);
    }

    /** 混入雾色的比例（1 - visible），夹到 [0,1]。 */
    public static double haze(double distance, double far) {
        final double h = 1.0 - visible(distance, far);
        return h < 0.0 ? 0.0 : (h > 1.0 ? 1.0 : h);
    }

    /** 边缘雾起点（块）。 */
    public static double edgeStart(double far) {
        return far <= 1.0 ? 0.0 : far * EDGE_START_FRAC;
    }
}

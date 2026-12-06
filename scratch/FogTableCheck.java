/**
 * M0：高度 → 可视距离 → 雾 的离线表检查（纯函数，无 Minecraft 依赖）。
 *
 * <p>数值来源见 docs/TUNING-2.0.md。
 * 断言：单调、取整、近处不被雾吞、远端雾满、层激活单调。
 */
public final class FogTableCheck {

    private static final long R = 335544L;
    private static final double H = 5120.0;
    private static final int[] HEIGHTS = {76, 100, 140, 190, 250, 320, 400};
    private static final long[] LAYER_MIN_FAR = {0, 768, 1024, 4096, 9216};

    public static void main(String[] args) {
        int checks = 0;
        double prevHorizon = 0;
        int prevfar = 0;
        for (int y : HEIGHTS) {
            final double horizon = Math.sqrt(2.0 * R * y);
            final int far = (int) (Math.round(horizon / 512.0) * 512);
            final double t768 = transmittance(768);
            final double t1024 = transmittance(1024);

            check("y=" + y + " horizon=" + fmt(horizon) + " 单调", horizon > prevHorizon, "地平线不单调");
            check("y=" + y + " far=" + far + " 为 512 倍数", far % 512 == 0, "far 不是 512 的倍数");
            check("y=" + y + " |far-horizon|<512", Math.abs(far - horizon) < 512, "far 偏离地平线超过 512");
            check("y=" + y + " far 单调", far >= prevfar, "far 随高度下降");
            check("y=" + y + " T(768)>=0.8", t768 >= 0.8, "近处被雾吞（768 处透过率 <80%）");
            check("y=" + y + " T(1024)>=0.5", t1024 >= 0.5, "L3 起点被雾吞");

            prevHorizon = horizon;
            prevfar = far;
            checks += 6;
        }

        final int far400 = (int) (Math.round(Math.sqrt(2.0 * R * 400) / 512.0) * 512);
        check("y=400 far==16384", far400 == 16384, "最大值与 PLAN 不符");
        check("T(16384)<=0.02", transmittance(16384) <= 0.02, "远端雾不满");
        check("T 单调递减", transmittance(512) > transmittance(4096)
                && transmittance(4096) > transmittance(16384), "透过率不单调");
        checks += 3;

        // 层激活单调：far 从 0 到 16384 逐 512 步进，激活层数不减。
        int prevLayers = 0;
        for (int far = 0; far <= 16384; far += 512) {
            final int layers = activeLayers(far);
            check("far=" + far + " 层数不减", layers >= prevLayers, "far 增大反而少了一层");
            prevLayers = layers;
            checks++;
        }

        check("far=768 激活 L3", activeLayers(768) == 2, "768 未激活 L3");
        check("far=9216 激活 L5b", activeLayers(9216) == 5, "9216 未激活 L5b");
        check("far=1023 不激活 L4", activeLayers(1023) == 2, "L4 提前激活");
        checks += 3;

        System.out.println("FogTableCheck: checks=" + checks + " PASS (H=" + H + ")");
    }

    /** 激活层数：L2 恒有；其余按 far 门槛。 */
    private static int activeLayers(int far) {
        int n = 1;
        for (int i = 1; i < LAYER_MIN_FAR.length; i++) {
            if (far >= LAYER_MIN_FAR[i]) {
                n++;
            }
        }
        return n;
    }

    private static double transmittance(double d) {
        return Math.exp(-Math.pow(d / H, 1.25));
    }

    private static String fmt(double v) {
        return String.format(java.util.Locale.ROOT, "%.1f", v);
    }

    private static void check(String what, boolean ok, String why) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what + " —— " + why);
        }
    }
}

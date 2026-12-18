import com.lodview.core.FogCurve;
import com.lodview.core.SwitchTable;

/** 阶段 C 离线检查：大气消光 T(d) 与边缘雾系数，和 lod_terrain.fsh 同公式。 */
public final class FogCurveCheck {
    private static int checks;
    private static int fails;

    private static void ok(String name, boolean cond) {
        checks++;
        if (!cond) {
            fails++;
            System.out.println("FAIL " + name);
        }
    }

    private static boolean near(double a, double b, double eps) {
        return Math.abs(a - b) <= eps;
    }

    public static void main(String[] args) {
        ok("T0", near(FogCurve.transmittance(0), 1.0, 1e-12));
        ok("T5120=exp(-1)", near(FogCurve.transmittance(5120), Math.exp(-1.0), 1e-9));
        ok("T2048", near(FogCurve.transmittance(2048), 0.7278, 1e-3));
        ok("T10240", near(FogCurve.transmittance(10240), 0.0927, 1e-3));
        ok("T-monotone", FogCurve.transmittance(1000) > FogCurve.transmittance(4000));
        ok("Tfar<0.06", FogCurve.transmittance(12000) < 0.06);
        ok("edge-off", FogCurve.edgeFactor(5000, 0) == 1.0);
        ok("edge-before", FogCurve.edgeFactor(1802, 2048) == 1.0);
        ok("edge-mid", near(FogCurve.edgeFactor((1802.24 + 2048) / 2, 2048), 0.5, 0.01));
        ok("edge-end", FogCurve.edgeFactor(2048, 2048) == 0.0);
        ok("edge-beyond", FogCurve.edgeFactor(3000, 2048) == 0.0);
        ok("visible-edge", FogCurve.visible(2048, 2048) == 0.0);
        ok("haze-range", FogCurve.haze(500, 2048) >= 0.0 && FogCurve.haze(500, 2048) <= 1.0);
        ok("haze-far", FogCurve.haze(2048, 2048) == 1.0);
        ok("edgeStart", FogCurve.edgeStart(2048) == 2048 * 0.88);
        ok("switch-off", SwitchTable.ALL.length >= 7);
        boolean hasFog = false;
        for (String s : SwitchTable.ALL) {
            if (s.equals(SwitchTable.FOG_OFF)) {
                hasFog = true;
            }
        }
        ok("switch-fog", hasFog);
        System.out.println("FogCurveCheck checks=" + checks + " fails=" + fails);
        if (fails > 0) {
            System.exit(1);
        }
    }
}

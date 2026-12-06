import com.lodview.core.HeatField;
import com.lodview.core.SettleCurve;

/** 墨水式需求基元：驻留曲线单调/前快后慢/封顶；热度场中心快于边缘、可清空。 */
public final class GrowthCheck {
    private static int checks;
    private static int fails;

    public static void main(String[] args) {
        // --- SettleCurve ---
        eq("r0", 768, SettleCurve.radiusAt(768, 7680, 0));
        eq("r-neg", 768, SettleCurve.radiusAt(768, 7680, -5));
        int prev = -1;
        boolean mono = true;
        for (long t = 0; t <= 200_000; t += 200) {
            int r = SettleCurve.radiusAt(768, 7680, t);
            if (r < prev) {
                mono = false;
                break;
            }
            prev = r;
        }
        ok("monotonic", mono);
        eq("cap", 7680, SettleCurve.radiusAt(768, 7680, Long.MAX_VALUE / 4));
        int r60 = SettleCurve.radiusAt(768, 7680, 1200);
        ok("1min", Math.abs(r60 - 1036) <= 2);
        int r10m = SettleCurve.radiusAt(768, 7680, 12000);
        ok("10min", Math.abs(r10m - 1689) <= 5);
        int r1h = SettleCurve.radiusAt(768, 7680, 72000);
        ok("1h", Math.abs(r1h - 2346) <= 10);
        // 前快后慢：前 10 分钟的增量应大于之后每一分钟的增量
        int d0 = SettleCurve.radiusAt(768, 7680, 600) - 768;
        int dLater = SettleCurve.radiusAt(768, 7680, 7200) - SettleCurve.radiusAt(768, 7680, 6600);
        ok("fast-early", d0 > dLater);
        long t = SettleCurve.ticksToReach(768, 1036);
        ok("inverse", Math.abs(t - 1200) <= 40);
        eq("reach-below", 0L, SettleCurve.ticksToReach(768, 700));
        eq("rmin-r0", 768, SettleCurve.radiusAt(768, 500, 9999));

        // --- HeatField ---
        HeatField h = new HeatField(8);
        h.tick(0, 0, 1);
        eq("center", 4, h.heat(0, 0));
        eq("mid", 2, h.heat(2, 0));
        eq("edge", 1, h.heat(5, 0));
        eq("outside", 0, h.heat(9, 0));
        int before = h.heat(0, 0);
        for (int i = 0; i < 300; i++) {
            h.tick(0, 0, 1);
        }
        ok("capped", h.heat(0, 0) <= HeatField.MAX_HEAT);
        ok("grew", h.heat(0, 0) >= before);
        h.clear();
        eq("cleared", 0, h.heat(0, 0));
        eq("cleared-warm", 0, h.warmTiles());

        h.tick(0, 0, 8);
        int inside = 0;
        for (int dz = -8; dz <= 8; dz++) {
            for (int dx = -8; dx <= 8; dx++) {
                if (dx * dx + dz * dz <= 64) {
                    inside++;
                }
            }
        }
        eq("warm-count", inside, h.warmTiles());

        System.out.println("GROWTH CHECK: checks=" + checks + " fails=" + fails);
        if (fails != 0) {
            throw new IllegalStateException("GrowthCheck failed: " + fails);
        }
        System.out.println("GROWTH CHECK: PASS");
    }

    private static void ok(String name, boolean cond) {
        checks++;
        if (!cond) {
            fails++;
            System.out.println("FAIL " + name);
        }
    }

    private static void eq(String name, long expect, long actual) {
        checks++;
        if (expect != actual) {
            fails++;
            System.out.println("FAIL " + name + " expect=" + expect + " actual=" + actual);
        }
    }
}

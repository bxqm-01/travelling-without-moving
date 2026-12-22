import com.lodview.core.InkPolicy;
import com.lodview.core.SettleCurve;
import com.lodview.core.SwitchTable;

/** 阶段 B：墨水式加载策略（InkPolicy）的纯函数检查。 */
public final class InkCheck {
    private static int checks;
    private static int fails;

    public static void main(String[] args) {
        // 开关默认开，且注册在 SwitchTable（可见于日志/诊断）
        ok("enabled-default", InkPolicy.enabled());
        boolean found = false;
        for (String s : SwitchTable.ALL) {
            if (SwitchTable.INK_OFF.equals(s)) {
                found = true;
            }
        }
        ok("switch-listed", found);

        // 关闭 = 1.5.49 常量
        eq("l2-off", 23, InkPolicy.l2DemandTiles(6, 0, false));
        eq("l3-off", 16, InkPolicy.l3CapTiles(0, 0, false));
        eq("l4-off", 16, InkPolicy.l4CapTiles(0, 0, false, false));

        // L2 起步环：max(12, 2*inner)，封顶 23
        eq("base-6", 12, InkPolicy.l2BaseRing(6));
        eq("base-8", 16, InkPolicy.l2BaseRing(8));
        eq("base-12", 23, InkPolicy.l2BaseRing(12));
        eq("base-16", 23, InkPolicy.l2BaseRing(16));
        eq("base-1", 12, InkPolicy.l2BaseRing(1));

        // L2 demand：rd12(inner6) 从 12 起步；新曲线约 72s 到 23
        eq("l2-t0", 12, InkPolicy.l2DemandTiles(6, 0, true));
        eq("l2-t60s", 22, InkPolicy.l2DemandTiles(6, 1200, true));
        eq("l2-t72s", 23, InkPolicy.l2DemandTiles(6, 1440, true));
        eq("l2-t5min", 23, InkPolicy.l2DemandTiles(6, 6300, true));
        eq("l2-cap", 23, InkPolicy.l2DemandTiles(6, Long.MAX_VALUE / 4, true));
        int prev = -1;
        boolean mono = true;
        for (long t = 0; t <= 20_000; t += 100) {
            int r = InkPolicy.l2DemandTiles(6, t, true);
            if (r < prev) {
                mono = false;
                break;
            }
            prev = r;
        }
        ok("l2-monotonic", mono);
        // rd32(inner16) 直接是满 23
        eq("l2-rd32", 23, InkPolicy.l2DemandTiles(16, 0, true));

        // 外层曲线：768 -> 2048
        eq("far-0", 768, InkPolicy.farInkBlocks(0));
        eq("far-1min", 1695, InkPolicy.farInkBlocks(1200));
        eq("far-cap", 2048, InkPolicy.farInkBlocks(Long.MAX_VALUE / 4));

        // L3 cap：覆盖边 (l2Demand+1)*32 必须达到 L3 起点 768 ⇒ l2Demand >= 23
        eq("l3-needs-l2", 0, InkPolicy.l3CapTiles(99_999, 22, true));
        eq("l3-allowed-at-23", 12, InkPolicy.l3CapTiles(0, 23, true));
        eq("l3-t0", 12, InkPolicy.l3CapTiles(0, 23, true));
        eq("l3-1min", 16, InkPolicy.l3CapTiles(1200, 23, true));
        eq("l3-cap", 16, InkPolicy.l3CapTiles(Long.MAX_VALUE / 4, 23, true));
        // 覆盖边界断言：门控门槛必须让父层覆盖边 >= 子层起点
        ok("l2-edge-covers-l3",
                (InkPolicy.L3_PARENT_MIN_TILES + 1) * 32 >= com.lodview.core.LayerLayout.byCell(2).startBlocks());
        ok("l3-edge-covers-l4",
                (InkPolicy.L3_MIN_CAP_FOR_L4 + 1) * 64 >= com.lodview.core.LayerLayout.byCell(4).startBlocks());
        ok("l4-edge-covers-l5",
                (InkPolicy.L4_MIN_CAP_FOR_L5 + 1) * 128 >= com.lodview.core.LayerLayout.byCell(8).startBlocks());

        // L4 cap：L3 cap 覆盖边需达到 1024（cap >= 15）且曲线 >= 1024 格
        eq("l4-needs-l3cap-14", 0, InkPolicy.l4CapTiles(99_999, 14, false, true));
        eq("l4-allowed-at-15", 16, InkPolicy.l4CapTiles(Long.MAX_VALUE / 4, 15, false, true));
        eq("l4-t0", 0, InkPolicy.l4CapTiles(0, 16, true, true));
        eq("l4-1min", 13, InkPolicy.l4CapTiles(1200, 15, false, true));
        eq("l4-cap", 16, InkPolicy.l4CapTiles(Long.MAX_VALUE / 4, 16, true, true));

        // GEN 半径：按实际活跃半径（L2/L3 tile 宽换算），无额外提前量，clamp [8,72]
        eq("gen-cold", 26, InkPolicy.genChunks(12, 0));
        eq("gen-l2full", 48, InkPolicy.genChunks(23, 0));
        eq("gen-l3-12", 52, InkPolicy.genChunks(23, 12));
        eq("gen-l3-16", 68, InkPolicy.genChunks(23, 16));
        eq("gen-min", 8, InkPolicy.genChunks(0, 0));
        eq("gen-clamp", 72, InkPolicy.genChunks(40, 20));

        // 锚点：走出 4 tile 或单 tick 跳 >32 tile 才重置
        ok("anchor-same", !InkPolicy.anchorBroke(10, 10, 10, 10, 10, 10));
        ok("anchor-4", !InkPolicy.anchorBroke(14, 10, 10, 10, 14, 10));
        ok("anchor-5", InkPolicy.anchorBroke(15, 10, 10, 10, 15, 10));
        ok("anchor-jump32", !InkPolicy.anchorBroke(42, 10, 40, 10, 10, 10));
        ok("anchor-jump33", InkPolicy.anchorBroke(43, 10, 40, 10, 10, 10));
        ok("anchor-diag", InkPolicy.anchorBroke(15, 15, 10, 10, 15, 15));

        // 曲线与基元一致（同一 SettleCurve）
        eq("same-curve", SettleCurve.radiusAt(768, 2048, 3600 * InkPolicy.FAR_TIME_SCALE),
                InkPolicy.farInkBlocks(3600));

        System.out.println("INK CHECK: checks=" + checks + " fails=" + fails);
        if (fails != 0) {
            throw new IllegalStateException("InkCheck failed: " + fails);
        }
        System.out.println("INK CHECK: PASS");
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

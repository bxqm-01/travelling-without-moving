/** D：HUD 速率窗口换算与开关表（无 Minecraft 依赖）。 */
public final class HudWindowCheck {

    public static void main(String[] args) {
        int checks = 0;
        // 10 tick 窗口 = 0.5 s ⇒ ×2
        check("10 tick delta 20 => 40/s", com.lodview.core.HudWindow.perSecond(20, 10) == 40, "换算错");
        check("10 tick bytes 5120 => 10 KB/s", com.lodview.core.HudWindow.kbPerSecond(5120, 10) == 10, "KB 换算错");
        check("0 tick => 0", com.lodview.core.HudWindow.perSecond(100, 0) == 0, "零窗口应 0");
        check("negative tick => 0", com.lodview.core.HudWindow.kbPerSecond(100, -5) == 0, "负窗口应 0");
        checks += 4;
        // 采样窗口常量与换算自洽：SAMPLE_TICKS tick 的 delta 恰好 *20/SAMPLE_TICKS
        check("SAMPLE_TICKS=10", com.lodview.core.HudWindow.SAMPLE_TICKS == 10, "窗口常量变了");
        check("SAMPLE_TICKS: 50 => 100/s", com.lodview.core.HudWindow.perSecond(50, com.lodview.core.HudWindow.SAMPLE_TICKS) == 100,
                "换算与窗口不一致");
        checks += 2;
        // 开关表：无重复、非空
        final java.util.Set<String> uniq = new java.util.HashSet<>();
        for (String s : com.lodview.core.SwitchTable.ALL) {
            check("switch non-empty", s != null && !s.isEmpty(), "空开关");
            check("switch unique " + s, uniq.add(s), "重复开关 " + s);
            checks += 2;
        }
        check("switch count >= 5", com.lodview.core.SwitchTable.ALL.length >= 5, "开关表缺项");
        check("no removed layers switch", !uniq.contains("lodview.layers"), "已废弃开关仍在表里");
        check("no removed l4gen switch", !uniq.contains("lodview.l4gen"), "已废弃开关仍在表里");
        checks += 3;
        System.out.println("HudWindowCheck: checks=" + checks + " PASS");
    }

    private static void check(String what, boolean ok, String why) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what + " — " + why);
        }
    }
}

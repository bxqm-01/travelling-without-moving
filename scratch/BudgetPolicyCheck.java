/**
 * M1-A：预算与父层谓词的纯离线检查（无 Minecraft 依赖）。
 */
public final class BudgetPolicyCheck {

    public static void main(String[] args) {
        int checks = 0;

        // fill 配额：不能超取（WorkBudget 只留 take，未提供 fillRemaining）
        com.lodview.core.WorkBudget b = new com.lodview.core.WorkBudget(6, 8, 1024);
        check("fill take 4 = 4", b.takeFill(4) == 4, "fill 少给");
        check("fill take 99 = 2", b.takeFill(99) == 2, "fill 超卖");
        check("fill exhausted", b.takeFill(1) == 0, "fill 未耗尽");
        checks += 3;

        // build 配额
        b = new com.lodview.core.WorkBudget(0, 8, 0);
        check("build left 8", b.buildRemaining() == 8, "初始余量错");
        check("build take 9 = 8", b.takeBuild(9) == 8, "build 超卖");
        b.refundBuild(1);
        check("build refund", b.buildRemaining() == 1, "build 退款失败");
        check("build exhausted", b.takeBuild(1) == 1 && b.buildRemaining() == 0, "build 未耗尽");
        checks += 4;

        // upload 字节
        b = new com.lodview.core.WorkBudget(0, 0, 1000);
        check("upload take 600", b.takeUpload(600) == 600, "upload 少给");
        check("upload take 600 again = 400", b.takeUpload(600) == 400, "upload 超卖");
        check("upload exhausted", b.uploadRemaining() == 0, "upload 未耗尽");
        check("upload take after exhausted = 0", b.takeUpload(10) == 0, "upload 超卖");
        checks += 3;

        // 负参数被夹到 0
        b = new com.lodview.core.WorkBudget(-1, -1, -1);
        check("negative clamped", b.takeFill(1) == 0 && b.buildRemaining() == 0 && b.uploadRemaining() == 0,
                "负参数未夹到 0");
        checks++;

        // TickQuota：按实际外层数分配 fill 总桶
        check("quota 0 outer", com.lodview.core.TickQuota.fillTotal(0) == com.lodview.core.TickQuota.l2Share(),
                "无外层时总桶应等于 L2 份额");
        check("quota 1 outer", com.lodview.core.TickQuota.fillTotal(1)
                == com.lodview.core.TickQuota.l2Share() + com.lodview.core.TickQuota.outerShare(), "单外层配额错");
        check("quota 2 outer", com.lodview.core.TickQuota.fillTotal(2)
                == com.lodview.core.TickQuota.l2Share() + 2 * com.lodview.core.TickQuota.outerShare(), "双外层配额错");
        check("quota negative outer", com.lodview.core.TickQuota.fillTotal(-3) == com.lodview.core.TickQuota.l2Share(),
                "负外层应夹到 0");
        check("l2 share includes drain+refresh",
                com.lodview.core.TickQuota.l2Share()
                        == com.lodview.core.TickQuota.L2_FILL + com.lodview.core.TickQuota.L2_DRAIN
                        + com.lodview.core.TickQuota.L2_REFRESH, "L2 份额未包含记账项");
        checks += 5;

        // 父层覆盖谓词：覆盖下界，不是“父 tile 存在”
        check("parent covers full", com.lodview.core.LayerPlan.parentCovers(768, 1024, 1024), "覆盖满却不允许交接");
        check("parent covers half", com.lodview.core.LayerPlan.parentCovers(768, 1024, 896), "恰好一半应允许");
        check("parent covers less than half", !com.lodview.core.LayerPlan.parentCovers(768, 1024, 895),
                "不足一半却允许交接（会出现近处空）");
        check("parent covers none", !com.lodview.core.LayerPlan.parentCovers(768, 1024, 448),
                "父层没数据却允许交接");
        check("degenerate span", !com.lodview.core.LayerPlan.parentCovers(768, 768, 999), "零宽区间应拒绝");
        checks += 5;

        // 层表连续性：相邻层的 end/start 必须对齐，差 0（或 1 tile 容差由 LayerGapCheck 负责）
        final java.util.List<com.lodview.core.LayerLayout.Layer> all =
                java.util.Arrays.asList(com.lodview.core.LayerLayout.declared());
        for (int i = 1; i < all.size(); i++) {
            final int prevEnd = all.get(i - 1).endBlocks();
            final int start = all.get(i).startBlocks();
            check("layer " + all.get(i).index() + " start(" + start + ") == prev end(" + prevEnd + ")",
                    start == prevEnd, "层表有缝或有叠");
            checks++;
        }

        System.out.println("BudgetPolicyCheck: checks=" + checks + " PASS");
    }

    private static void check(String what, boolean ok, String why) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what + " —— " + why);
        }
    }
}

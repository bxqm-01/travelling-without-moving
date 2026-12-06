/**
 * M1-A：预算与父层谓词的纯离线检查（无 Minecraft 依赖）。
 */
public final class BudgetPolicyCheck {

    public static void main(String[] args) {
        int checks = 0;

        // fill 配额：不能超取
        com.lodview.core.WorkBudget b = new com.lodview.core.WorkBudget(6, 8, 1024);
        check("fill take 4 = 4", b.takeFill(4) == 4, "fill 少给");
        check("fill take 99 = 2", b.takeFill(99) == 2, "fill 超卖");
        check("fill exhausted", b.fillRemaining() == 0, "fill 未耗尽");
        b.refundFill(2);
        check("fill refund", b.fillRemaining() == 2, "fill 退款失败");
        checks += 4;

        // build 配额 + 预留
        b = new com.lodview.core.WorkBudget(0, 8, 0);
        check("reserve 2", b.reserveBuild(2) == 2, "预留失败");
        check("build left 6", b.buildRemaining() == 6, "预留后余量错");
        check("build take 6", b.takeBuild(9) == 6, "build 超卖");
        b.refundBuild(1);
        check("build refund", b.buildRemaining() == 1, "build 退款失败");
        checks += 4;

        // upload 字节
        b = new com.lodview.core.WorkBudget(0, 0, 1000);
        check("upload take 600", b.takeUpload(600) == 600, "upload 少给");
        check("upload take 600 again = 400", b.takeUpload(600) == 400, "upload 超卖");
        check("upload exhausted", b.uploadRemaining() == 0, "upload 未耗尽");
        b.refundUpload(100);
        check("upload refund", b.uploadRemaining() == 100, "upload 退款失败");
        checks += 4;

        // 负参数被夹到 0
        b = new com.lodview.core.WorkBudget(-1, -1, -1);
        check("negative clamped", b.fillRemaining() == 0 && b.buildRemaining() == 0 && b.uploadRemaining() == 0,
                "负参数未夹到 0");
        checks++;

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

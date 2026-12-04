import com.lodview.core.LayerLayout;
import com.lodview.core.LayerPlan;

import java.util.List;

/**
 * 层表 / 激活层 / skip 语义的离线检查。
 *
 * <p>重点断言（来自审计）：
 * <ul>
 *   <li>L2 的 skip 是“原版覆盖半径”，随视距变，不能由 startBlocks=0 推导成 0；</li>
 *   <li>L3 的 skip 是上一层外沿 768/64 = 12，与 rd 无关；</li>
 *   <li>DECLARED 必须首尾相接，且 endBlocks 能被该层 tile 边长整除。</li>
 * </ul>
 */
public final class LayerStackCheck {

    private static int checks;
    private static int fails;

    public static void main(String[] args) {
        final LayerLayout.Layer[] declared = LayerLayout.declared();
        for (int i = 0; i < declared.length; i++) {
            final LayerLayout.Layer l = declared[i];
            check(l.endBlocks() % l.tileBlocks() == 0,
                    "L" + l.index() + " end " + l.endBlocks() + " 不是 " + l.tileBlocks() + " 的倍数");
            if (i > 0) {
                check(declared[i - 1].endBlocks() == l.startBlocks(),
                        "L" + declared[i - 1].index() + " end != L" + l.index() + " start");
                check(l.cell() > declared[i - 1].cell(), "cell 必须递增");
            }
        }

        // 默认激活：L2 + L3
        final List<LayerLayout.Layer> active = LayerPlan.active(true, false);
        check(active.size() == 2, "默认应激活 2 层，实际 " + active.size());
        check(active.get(0).cell() == 1 && active.get(1).cell() == 2, "默认层顺序应为 cell 1,2");

        // L3 关闭
        check(LayerPlan.active(false, false).size() == 1, "关 L3 后应只剩 L2");

        // L2 skip 随视距变（关键：不能恒 0）
        final LayerLayout.Layer l2 = LayerLayout.byCell(1);
        for (int rd = 4; rd <= 32; rd += 4) {
            final int expect = Math.max(1, rd / 2);
            check(LayerPlan.skipTiles(l2, rd, expect) == expect, "L2 skip rd=" + rd);
        }
        check(LayerPlan.skipTiles(l2, 32, 16) != 0, "L2 skip 不得为 0（会铺到玩家脚下）");

        // L3 skip/radius 与 rd 无关
        final LayerLayout.Layer l3 = LayerLayout.byCell(2);
        for (int rd : new int[]{4, 8, 16, 32}) {
            check(LayerPlan.skipTiles(l3, rd, rd / 2) == 12, "L3 skip 恒 12（rd=" + rd + "）");
        }
        check(LayerPlan.radiusTiles(l3) == 16, "L3 radius 应为 16");

        // L4（声明但不默认激活）
        final LayerLayout.Layer l4 = LayerLayout.byCell(4);
        check(l4.startBlocks() == 1024 && l4.endBlocks() == 2048, "L4 区间 1024-2048");
        check(LayerPlan.skipTiles(l4, 32, 16) == 8, "L4 skip 应为 8（1024/128）");
        check(LayerPlan.radiusTiles(l4) == 16, "L4 radius 应为 16（2048/128）");
        check(!LayerPlan.active(true, false).contains(l4), "L4 默认不激活");

        System.out.println("LayerStackCheck: checks=" + checks + " fails=" + fails
                + (fails == 0 ? " PASS" : " FAIL"));
        if (fails != 0) {
            System.exit(1);
        }
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) {
            fails++;
            System.out.println("  FAIL: " + what);
        }
    }

    private LayerStackCheck() {
    }
}

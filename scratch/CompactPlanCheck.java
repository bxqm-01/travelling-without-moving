import com.lodview.core.CompactPlan;

import java.util.Arrays;

/**
 * T2：紧凑重排偏移计算的纯逻辑检查（不碰 GL）。
 */
public final class CompactPlanCheck {

    public static void main(String[] args) {
        final int[] old = {0, 160, 320, 480};
        final int[] v = {10, 0, 20, 5};
        final int[] plan = CompactPlan.plan(old, v, 16);
        require(Arrays.equals(plan, new int[]{0, 160, 160, 480}), "新偏移应按字节紧凑，空区间保留原偏移：" + Arrays.toString(plan));
        require(old[0] == 0 && old[1] == 160 && old[2] == 320 && old[3] == 480, "入参偏移数组不得被修改");
        require(plan != old, "返回新数组，不改 ranges 原数组");

        final int[] zero = CompactPlan.plan(new int[]{}, new int[]{}, 16);
        require(zero.length == 0, "空输入返回空数组");

        final int[] same = {0, 16, 32};
        final int[] plan2 = CompactPlan.plan(same, new int[]{1, 1, 1}, 16);
        require(Arrays.equals(plan2, same), "无空洞时偏移不变");

        try {
            CompactPlan.plan(new int[]{0}, new int[]{1, 2}, 16);
            require(false, "长度不一致应抛异常");
        } catch (IllegalArgumentException expected) {
            // ok
        }
        System.out.println("COMPACT PLAN CHECK: PASS");
    }

    private static void require(boolean ok, String msg) {
        if (!ok) {
            System.out.println("FAIL: " + msg);
            System.exit(1);
        }
    }

    private CompactPlanCheck() {
    }
}

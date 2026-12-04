import com.lodview.core.LayerLayout;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodLayer;

/**
 * 视距 / 层覆盖检查：L2 必须一直够到 L3 的起点（768 格），否则画面上会出现空白环。
 *
 * <p>L2 tile = 32 格，tile r 覆盖到 (r+1)*32；L3 起点固定 768（tile = 64 格）。
 * 判定：L2 覆盖末端 ≥ 768（无空白）；允许至多 32 格重叠（radius=24 时 768–800，32 视距的既有行为）。
 */
public final class LayerGapCheck {

    private static final int L3_START = 768;
    private static final int L2_TILE = 32;
    private static final ColumnSupplier STUB = (wx, wz) -> null;

    public static void main(String[] args) {
        int checks = 0;
        for (int rd = 2; rd <= 32; rd++) {
            final int radius = new LodLayer(LayerLayout.active()[0], STUB, 3, 24).radiusTiles(rd);
            final int l2End = (radius + 1) * L2_TILE;
            final int overlap = l2End - L3_START;
            check("rd=" + rd + " radius=" + radius + " l2End=" + l2End + " overlap=" + overlap,
                    l2End >= L3_START, "L2 未覆盖到 L3 起点（空白环）");
            check("rd=" + rd + " overlap<=32", overlap <= 32, "重叠超过一个 L2 tile，可能与 L3 z-fight");
            check("rd=" + rd + " radius>=23", radius >= 23, "半径低于 23，够不到 768");
            checks += 3;
        }
        check("rd=32 radius==24",
                new LodLayer(LayerLayout.active()[0], STUB, 3, 24).radiusTiles(32) == 24,
                "32 视距行为发生变化");
        checks++;
        System.out.println("LayerGapCheck: checks=" + checks + " PASS");
    }

    private static void check(String what, boolean ok, String why) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what + " —— " + why);
        }
    }
}

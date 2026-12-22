import com.lodview.core.LayerLayout;
import com.lodview.core.LayerPlan;
import com.lodview.core.ViewRange;
import java.util.List;

/** 阶段 D 离线检查：动态 far/near 与远层开关（L5 默认开，L6/L7 默认关）。 */
public final class ViewRangeCheck {
    private static int checks;
    private static int fails;

    private static void ok(String name, boolean cond) {
        checks++;
        if (!cond) {
            fails++;
            System.out.println("FAIL " + name);
        }
    }

    public static void main(String[] args) {
        ok("near=8", ViewRange.nearFor() == 8.0f);
        ok("far-default", ViewRange.farFor(768) == 12000.0f);
        ok("far-L4", ViewRange.farFor(2048) == 12000.0f);
        ok("far-L5", ViewRange.farFor(4096) == 12000.0f);
        ok("far-L6", ViewRange.farFor(8192) == 12000.0f);
        ok("far-L7", ViewRange.farFor(16384) == 16896.0f);
        ok("far-monotone", ViewRange.farFor(16384) >= ViewRange.farFor(12000));
        final List<LayerLayout.Layer> def = LayerPlan.active();
        ok("default-size", def.size() == 4 && def.get(0).cell() == 1 && def.get(1).cell() == 2
                && def.get(2).cell() == 4 && def.get(3).cell() == 8);
        ok("two-arg-off", LayerPlan.active(false, false).size() == 1);
        final List<LayerLayout.Layer> all = LayerPlan.active(true, true, true, true, true);
        ok("all-size", all.size() == 6);
        ok("all-cells", all.get(3).cell() == 8 && all.get(4).cell() == 16 && all.get(5).cell() == 32);
        ok("all-ranges", all.get(3).startBlocks() == 2048 && all.get(3).endBlocks() == 3072
                && all.get(4).startBlocks() == 3072 && all.get(4).endBlocks() == 8192
                && all.get(5).startBlocks() == 8192 && all.get(5).endBlocks() == 16384);
        ok("all-tiles", all.get(5).tileBlocks() == 1024 && all.get(5).tilesPerSide() == 16);
        System.out.println("ViewRangeCheck checks=" + checks + " fails=" + fails);
        if (fails > 0) {
            System.exit(1);
        }
    }
}

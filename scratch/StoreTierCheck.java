import com.lodview.core.ColumnView;
import com.lodview.core.LodStore;
import com.lodview.core.State;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodTileFiller;
import com.lodview.store.MapLodStore;

/** 离线检查：来源等级守卫、覆盖判定、填充跳过。纯 Java，不依赖游戏。 */
public final class StoreTierCheck {

    private static int failed;

    public static void main(String[] args) {
        tierGuard();
        liveRefreshAllowed();
        coveredTileSkipped();
        System.out.println(failed == 0 ? "StoreTierCheck PASS" : "StoreTierCheck FAIL " + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void tierGuard() {
        MapLodStore s = new MapLodStore();
        s.setColumn(0, 0, 64, 0x00FF0000, State.LIVE);
        s.setColumn(0, 0, 70, 0x0000FF00, State.GEN);      // 低来源：必须被拒
        s.setColumn(0, 0, 72, 0x000000FF, State.INTERP);   // 更低：必须被拒
        expect("GEN 不覆盖 LIVE", 64, s.column(0, 0).height());
        expect("状态仍是 LIVE", State.LIVE.ordinal(), s.column(0, 0).state().ordinal());

        s.setColumn(1, 0, 80, 0x111111, State.GEN);
        s.setColumn(1, 0, 82, 0x222222, State.GEN2);        // 更高：允许
        expect("GEN2 覆盖 GEN", 82, s.column(1, 0).height());

        s.setColumn(2, 0, 90, 0x333333, State.REGION);
        s.setColumn(2, 0, 95, 0x444444, State.LIVE);        // 更高：允许
        expect("LIVE 覆盖 REGION", 95, s.column(2, 0).height());
    }

    private static void liveRefreshAllowed() {
        MapLodStore s = new MapLodStore();
        s.setColumn(0, 0, 64, 0x00FF0000, State.LIVE);
        boolean changed = s.setColumn(0, 0, 65, 0x00FF0000, State.LIVE); // 同来源刷新
        check("同来源允许刷新", changed);
        expect("刷新后高度更新", 65, s.column(0, 0).height());
    }

    private static void coveredTileSkipped() {
        MapLodStore s = new MapLodStore();
        ColumnSupplier all = (x, z) -> new ColumnView(64, 0x91BD59, 0x0F, State.REGION);
        LodTileFiller f = new LodTileFiller(s, all);
        int w1 = f.fillTile(0, 0);
        expect("首轮写入 1024 列", LodStore.TILE_SIZE * LodStore.TILE_SIZE, w1);
        check("满真实数据后 isCovered", s.isCovered(0, 0));
        int w2 = f.fillTile(0, 0);
        expect("覆盖后第二轮零写入", 0, w2);
    }

    private static void expect(String name, int want, int got) {
        if (want != got) {
            failed++;
            System.out.println("FAIL " + name + ": want=" + want + " got=" + got);
        } else {
            System.out.println("ok   " + name);
        }
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            failed++;
            System.out.println("FAIL " + name);
        } else {
            System.out.println("ok   " + name);
        }
    }
}

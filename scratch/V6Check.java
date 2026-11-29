import com.lodview.core.ColumnView;
import com.lodview.core.State;
import com.lodview.data.LodTileFiller;
import com.lodview.store.MapLodStore;

/**
 * V6 离线检查：tile 被淘汰（removeTile）后必须 forget；
 * 否则 filler 认为“已填”，飞回来时不再重填。
 */
public final class V6Check {
    public static void main(String[] args) {
        MapLodStore store = new MapLodStore();
        LodTileFiller filler = new LodTileFiller(store, (wx, wz) ->
                new ColumnView(64, 0x556677, 0x0F, State.REGION));

        filler.fillTile(0, 0);
        boolean filled1 = filler.isFilled(0, 0);
        int v1 = store.version(0, 0);

        // 模拟淘汰
        store.removeTile(0, 0);
        filler.forget(0, 0);
        boolean filledAfterForget = filler.isFilled(0, 0);
        int vAfterRemove = store.version(0, 0);

        // 飞回来：应能重新填
        filler.fillTile(0, 0);
        int v2 = store.version(0, 0);
        boolean filled2 = filler.isFilled(0, 0);

        System.out.printf("v1=%d filled1=%s  afterRemove: v=%d filled=%s  refill: v=%d filled=%s%n",
                v1, filled1, vAfterRemove, filledAfterForget, v2, filled2);
        boolean ok = filled1 && v1 >= 0 && !filledAfterForget && vAfterRemove < 0
                && filled2 && v2 >= 0;
        System.out.println(ok ? "V6 CHECK: PASS" : "V6 CHECK: FAIL");
    }
}

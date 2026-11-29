import com.lodview.core.ColumnView;
import com.lodview.core.State;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodTileFiller;
import com.lodview.store.MapLodStore;

/**
 * V4 离线检查：tile 边列缺数据时，filler 应借用邻 tile（store 里已有的列）做 INTERP，
 * 而不是在本 tile 边留下一圈 NONE（那会沿 tile 边生成竖缝）。
 */
public final class V4Check {
    public static void main(String[] args) {
        MapLodStore store = new MapLodStore();
        // 邻 tile (1,0) 全为 h=80
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                store.setColumn(32 + x, z, 80, 0x336699, 0x0F, State.REGION);
            }
        }
        // 本 tile (0,0)：除 x=31 的边列外都有数据
        ColumnSupplier supplier = (wx, wz) -> {
            if (wx == 31) return ColumnView.NONE;
            return new ColumnView(64, 0x556677, 0x0F, State.REGION);
        };
        LodTileFiller filler = new LodTileFiller(store, supplier);
        int written = filler.fillTile(0, 0);

        ColumnView edge = store.column(31, 10);
        ColumnView neighbor = store.column(32, 10);
        System.out.printf("written=%d edge=%s h=%d  neighbor h=%d%n",
                written, edge == null ? "null" : edge.state(), edge == null ? -1 : edge.height(),
                neighbor == null ? -1 : neighbor.height());
        boolean ok = edge != null && edge.state() == State.INTERP
                && edge.height() > 64 && edge.height() < 80;
        System.out.println(ok ? "V4 CHECK: PASS" : "V4 CHECK: FAIL");
    }
}

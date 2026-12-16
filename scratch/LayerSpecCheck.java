import com.lodview.core.LayerSpec;
import com.lodview.core.LayerLayout;

/** 离线检查：层规格的预算分配与边界钳制（不需要游戏）。 */
public final class LayerSpecCheck {

    private static int n;

    public static void main(String[] args) {
        final LayerLayout.Layer l2 = new LayerLayout.Layer(2, 1, 0, 768);
        final LayerLayout.Layer l2OtherCell = new LayerLayout.Layer(2, 2, 0, 768);
        final LayerLayout.Layer l3 = new LayerLayout.Layer(3, 8, 2048, 4096);
        final LayerLayout.Layer l3Range = new LayerLayout.Layer(2, 1, 768, 1024);
        check("full", LayerSpec.from(l2, 100).budget(6) == 6);
        check("half", LayerSpec.from(l2, 50).budget(8) == 4);
        check("min1", LayerSpec.from(l2, 10).budget(6) == 1);
        check("zero-total", LayerSpec.from(l2, 100).budget(0) == 0);
        check("share-low-clamped", LayerSpec.from(l2, 0).sharePercent == 1);
        check("share-high-clamped", LayerSpec.from(l2, 200).sharePercent == 100);
        check("cell8", LayerSpec.from(l3, 100).cell == 8);
        check("equal", LayerSpec.from(l2, 100).equals(LayerSpec.from(l2, 100)));
        check("not-equal", !LayerSpec.from(l2, 100).equals(LayerSpec.from(l2OtherCell, 100)));
        check("range", LayerSpec.from(l3Range, 100).endBlocks == 1024);
        check("round", LayerSpec.from(l2, 30).budget(10) == 3);
        check("from-layer-table", LayerSpec.from(LayerLayout.byCell(2), 100).cell == 2
                && LayerSpec.from(LayerLayout.byCell(2), 100).startBlocks == LayerLayout.byCell(2).startBlocks());
        System.out.println("LAYERSPEC CHECK: " + n + " checks");
        System.out.println("LAYERSPEC CHECK: PASS");
    }

    private static void check(String name, boolean ok) {
        if (!ok) {
            throw new AssertionError(name);
        }
        n++;
    }
}

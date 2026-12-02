import com.lodview.core.LayerSpec;

/** 离线检查：层规格的预算分配与边界钳制（不需要游戏）。 */
public final class LayerSpecCheck {

    private static int n;

    public static void main(String[] args) {
        check("full", LayerSpec.of(2, 1, 0, 768, 100).budget(6) == 6);
        check("half", LayerSpec.of(2, 1, 0, 768, 50).budget(8) == 4);
        check("min1", LayerSpec.of(2, 1, 0, 768, 10).budget(6) == 1);
        check("zero-total", LayerSpec.of(2, 1, 0, 768, 100).budget(0) == 0);
        check("share-low-clamped", LayerSpec.of(2, 1, 0, 768, 0).sharePercent == 1);
        check("share-high-clamped", LayerSpec.of(2, 1, 0, 768, 200).sharePercent == 100);
        check("cell8", LayerSpec.of(3, 8, 2048, 4096, 100).cell == 8);
        check("equal", LayerSpec.of(2, 1, 0, 768, 100).equals(LayerSpec.of(2, 1, 0, 768, 100)));
        check("not-equal", !LayerSpec.of(2, 1, 0, 768, 100).equals(LayerSpec.of(2, 2, 0, 768, 100)));
        check("range", LayerSpec.of(2, 1, 768, 1024, 100).endBlocks == 1024);
        check("round", LayerSpec.of(2, 1, 0, 768, 30).budget(10) == 3);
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

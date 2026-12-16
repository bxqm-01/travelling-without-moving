import com.lodview.core.LayerLayout;

/**
 * 层表与让位判定的离线检查（不碰渲染）。
 * <p>运行：javac -proc:none -cp build\classes -d scratch scratch\LayerLayoutCheck.java
 * <pre>java -cp "build\classes;scratch" LayerLayoutCheck</pre>
 */
public final class LayerLayoutCheck {

    public static void main(String[] args) {
        chain();
        cells();
        coverage();
        coords();
        System.out.println("LayerLayoutCheck PASS");
    }

    /** 世界 ↔ 层坐标：cell=1 必须与旧的 floorDiv(wx,32)、tx*32 完全一致；cell=2 覆盖 64 格。 */
    private static void coords() {
        // cell=1：与旧口径逐点一致（含负数，floorDiv 不是截断）
        for (int x = -100; x <= 100; x++) {
            expect(LayerLayout.tileOf(x, 1) == Math.floorDiv(x, 32), "tileOf cell1 " + x);
            expect(LayerLayout.columnOf(x, 1) == Math.floorMod(x, 32), "columnOf cell1 " + x);
        }
        expect(LayerLayout.tileOrigin(0, 1) == 0, "origin0");
        expect(LayerLayout.tileOrigin(-1, 1) == -32, "origin-1");
        expect(LayerLayout.tileOrigin(2, 1) == 64, "origin2");

        // cell=2：一个 tile 覆盖 64 格，一个列覆盖 2 格
        expect(LayerLayout.tileBlocks(2) == 64, "tileBlocks cell2");
        expect(LayerLayout.tileOf(63, 2) == 0, "63 → tile 0");
        expect(LayerLayout.tileOf(64, 2) == 1, "64 → tile 1");
        expect(LayerLayout.tileOf(-1, 2) == -1, "-1 → tile -1");
        expect(LayerLayout.tileOrigin(1, 2) == 64, "origin cell2");
        expect(LayerLayout.columnOf(0, 2) == 0, "col 0..1 → 0");
        expect(LayerLayout.columnOf(1, 2) == 0, "col 0..1 → 0 (第二格)");
        expect(LayerLayout.columnOf(2, 2) == 1, "col 2..3 → 1");
        expect(LayerLayout.columnOf(-1, 2) == 31, "-1 归上一个 tile 的最后一列");

        // 半径换算：24 tile × cell 2 = 1536 格
        expect(LayerLayout.blocksOf(24, 2) == 1536, "blocksOf");
    }

    /** 层与层首尾相接，覆盖 0..16384，且 cell 单调增。 */
    private static void chain() {
        LayerLayout.Layer[] all = LayerLayout.declared();
        expect(all.length >= 2, "need declared layers");
        expect(all[0].startBlocks() == 0, "first layer must start at 0");
        for (int i = 1; i < all.length; i++) {
            expect(all[i].startBlocks() == all[i - 1].endBlocks(), "gap at layer " + all[i].index());
            expect(all[i].cell() > all[i - 1].cell(), "cell must grow outward");
        }
        expect(all[all.length - 1].endBlocks() >= 8192, "must reach far");
    }

    /** tile 边长 = 32×cell；tile 数估算 >= 1。 */
    private static void cells() {
        for (LayerLayout.Layer l : LayerLayout.declared()) {
            expect(l.tileBlocks() == 32 * l.cell(), "tileBlocks");
            expect(l.tilesPerSide() >= 1, "tilesPerSide");
        }
        expect(LayerLayout.byCell(1) != null, "cell 1 declared");
        expect(LayerLayout.byCell(3) == null, "cell 3 not declared");
        expect(LayerLayout.byCell(1).cell() == 1, "L2 is cell 1");
        expect(LayerLayout.byCell(1).tileBlocks() == 32, "L2 tile 32 blocks");
        expect(LayerLayout.forRadius(100).cell() == 1, "100 blocks still L2");
        expect(LayerLayout.forRadius(1000).cell() == 2, "1000 blocks L3");
    }

    /** 让位判定：完全被内圈包住的 tile 才算 covered；压线的要保留。 */
    private static void coverage() {
        // cell=2：tile 边长 64
        expect(LayerLayout.coveredByInner(2, 0, 0, 768), "center covered");
        expect(LayerLayout.coveredByInner(2, 11, 11, 768), "last fully-inside tile (11*64+64=768)");
        expect(!LayerLayout.coveredByInner(2, 12, 0, 768), "tile crossing the edge keeps");
        expect(!LayerLayout.coveredByInner(2, -13, 0, 768), "negative crossing keeps");
        expect(LayerLayout.coveredByInner(2, -11, -11, 768), "negative fully-inside");
        expect(!LayerLayout.coveredByInner(1, 24, 0, 768), "cell1 out of range");
    }

    private static void expect(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }
}

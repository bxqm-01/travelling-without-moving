import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.lodview.core.ColumnView;
import com.lodview.core.LodStats;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodTileFiller;
import com.lodview.store.MapLodStore;

/**
 * P3 数据层的离线自检（纯 Java，不加载 Minecraft）。
 *
 * <p>覆盖：ChainSupplier 语义、LodTileFiller 的 present 透传 / 邻列平均补 INTERP /
 * 孤立列保持 NONE / fillSome 由近到远的顺序与预算、以及 interpPasses 的两种语义。
 *
 * <p>运行：
 * <pre>
 * javac -cp build\classes -d scratch\out scratch\FillerCheck.java
 * java -cp "scratch\out;build\classes" FillerCheck
 * </pre>
 * 全部通过打印 {@code FILLER CHECK: PASS}；失败打印 {@code FAIL: ...} 并以非 0 退出。
 */
public final class FillerCheck {

    private static final int SIZE = 32;
    private static final int COLS = SIZE * SIZE;
    private static final int FLOOR_H = 64;
    private static final int FLOOR_RGB = 0x336633;
    private static final State NONE = State.NONE;
    private static final State REGION = State.REGION;
    private static final State INTERP = State.INTERP;

    private static int checks;

    public static void main(String[] args) {
        // ------------------------------------------------------------ 1. 4×4 洞 / 单遍
        section("1. 3×3 tile 铺底 + 中心 tile 挖 4×4 洞（interpPasses=1，任务书默认语义）");

        final FakeSupplier floor = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        floor.digRect(14, 14, 4, 4);
        // (14,14) 的两个 present 邻居：0x2A = block2/sky10、0x4C = block4/sky12。
        floor.setLight(13, 14, 0x2A);
        floor.setLight(14, 13, 0x4C);

        final MapLodStore store = new MapLodStore();
        final LodTileFiller filler = new LodTileFiller(store, floor);
        final int written = filler.fillTile(0, 0);

        final TileSnapshot snap = store.snapshot(0, 0);
        require(snap != null, "fillTile 后应存在 tile 0,0");
        final int[] counts = countStates(snap);
        require(written == 1012, "写入列数应为 1012（1008 present + 4 INTERP），实际 " + written);
        require(store.version(0, 0) == written, "version 应等于真实写入列数（I4），实际 " + store.version(0, 0));
        require(snap.valid() == 1012, "valid 应为 1012，实际 " + snap.valid());
        require(counts[INTERP.ordinal()] == 4, "单遍只应补出 4 个角列，实际 " + counts[INTERP.ordinal()]);
        require(counts[NONE.ordinal()] == 12, "洞内其余 12 列应保持 NONE，实际 " + counts[NONE.ordinal()]);
        require(counts[REGION.ordinal()] == 1008, "REGION 列数应为 1008，实际 " + counts[REGION.ordinal()]);

        // 洞的四个角：各有 2 个 present 邻居（洞外两个），应被补成 INTERP 且高度/颜色不变
        final int[][] corners = {{14, 14}, {17, 14}, {14, 17}, {17, 17}};
        for (int[] c : corners) {
            require(snap.stateAt(c[0], c[1]) == INTERP, "角列 " + c[0] + "," + c[1] + " 应为 INTERP");
            require(snap.heightAt(c[0], c[1]) == FLOOR_H, "补出来的高度应保持 " + FLOOR_H);
            require(snap.rgbAt(c[0], c[1]) == FLOOR_RGB, "补出来的颜色应保持 0x336633");
        }

        // light：present 列原样透传；INTERP 列按 block/sky 通道取邻居均值
        require(snap.lightAt(13, 14) == 0x2A, "present 列应原样透传 light，实际 0x"
                + Integer.toHexString(snap.lightAt(13, 14)));
        require(snap.lightAt(14, 14) == 0x3B, "角列 (14,14) 的 light 应为两邻居通道均值 0x3B，实际 0x"
                + Integer.toHexString(snap.lightAt(14, 14)));
        for (int[] c : new int[][]{{17, 14}, {14, 17}, {17, 17}}) {
            require(snap.lightAt(c[0], c[1]) == ColumnView.DEFAULT_LIGHT,
                    "角列 " + c[0] + "," + c[1] + " 的邻居都是 0x0F，light 应保持 0x0F");
        }

        // 洞内非角列：只有 1 个或 0 个 present 邻居 → 保持 NONE
        require(!snap.present(16, 16), "洞中心列（四邻全 NONE）应保持 NONE");        require(!snap.present(14, 15), "洞边中点（仅 1 个 present 邻居）应保持 NONE");
        require(snap.stateAt(13, 14) == REGION, "洞外相邻列不应被改动");
        require(snap.heightAt(0, 0) == FLOOR_H && snap.rgbAt(31, 31) == FLOOR_RGB, "洞外列原样透传");

        final LodStats stats = store.stats();
        require(stats.tiles() == 1 && stats.columns() == COLS, "应只有一个 tile / 1024 列");
        require(stats.validColumns() == 1012 && stats.missing() == 12, "有效列 1012 / 缺 12 列");
        require(stats.count(INTERP) == 4, "stats INTERP 应为 4，实际 " + stats.count(INTERP));
        require(stats.count(NONE) == 12, "stats NONE 应为 12，实际 " + stats.count(NONE));
        System.out.println("-> 写入 " + written + " 列, valid=" + snap.valid()
                + ", state: REGION=" + counts[REGION.ordinal()] + " INTERP=" + counts[INTERP.ordinal()]
                + " NONE=" + counts[NONE.ordinal()] + ", version=" + store.version(0, 0));

        // ------------------------------------------------------------ 2. 4×4 洞 / 3 遍
        section("2. 同一个 4×4 洞，interpPasses=3（每遍基于上一遍结果继续扩散）");

        final MapLodStore store3 = new MapLodStore();
        final FakeSupplier floor3 = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        floor3.digRect(14, 14, 4, 4);
        final int written3 = new LodTileFiller(store3, floor3, 3).fillTile(0, 0);
        final TileSnapshot snap3 = store3.snapshot(0, 0);
        final int[] counts3 = countStates(snap3);

        require(written3 == COLS, "3 遍应写满 1024 列，实际 " + written3);
        require(counts3[NONE.ordinal()] == 0, "3 遍后 V=NONE 应为 0，实际 " + counts3[NONE.ordinal()]);
        require(counts3[INTERP.ordinal()] == 16, "3 遍后 INTERP 应为 16（整个洞），实际 " + counts3[INTERP.ordinal()]);
        require(snap3.valid() == COLS, "3 遍后 valid 应为 1024");
        for (int lz = 14; lz < 18; lz++) {
            for (int lx = 14; lx < 18; lx++) {
                require(snap3.stateAt(lx, lz) == INTERP, "洞内 (" + lx + "," + lz + ") 应为 INTERP");
                require(snap3.heightAt(lx, lz) == FLOOR_H, "洞内高度应保持 64");
                require(snap3.rgbAt(lx, lz) == FLOOR_RGB, "洞内颜色应保持 0x336633");
                require(snap3.lightAt(lx, lz) == ColumnView.DEFAULT_LIGHT,
                        "洞内 light 由全 0x0F 邻居平均而来，应保持 0x0F，实际 0x"
                                + Integer.toHexString(snap3.lightAt(lx, lz)));
            }
        }
        require(store3.stats().count(INTERP) == 16 && store3.stats().count(NONE) == 0, "stats 应与快照一致");

        // 确定性：同样的输入跑第二遍，结果逐列一致（补洞不依赖 store 里的残留状态）
        final MapLodStore store3b = new MapLodStore();
        final FakeSupplier floor3b = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        floor3b.digRect(14, 14, 4, 4);
        new LodTileFiller(store3b, floor3b, 3).fillTile(0, 0);
        final TileSnapshot snap3b = store3b.snapshot(0, 0);
        require(java.util.Arrays.equals(snap3.state(), snap3b.state()), "两次运行 state 数组应完全一致");
        require(java.util.Arrays.equals(snap3.heights(), snap3b.heights()), "两次运行 heights 数组应完全一致");
        require(java.util.Arrays.equals(snap3.rgb(), snap3b.rgb()), "两次运行 rgb 数组应完全一致");
        require(java.util.Arrays.equals(snap3.light(), snap3b.light()), "两次运行 light 数组应完全一致");
        System.out.println("-> 写入 " + written3 + " 列, valid=" + snap3.valid()
                + ", state: REGION=" + counts3[REGION.ordinal()] + " INTERP=" + counts3[INTERP.ordinal()]
                + " NONE=" + counts3[NONE.ordinal()] + ", 两次运行逐列一致");

        // ------------------------------------------------------------ 3. 孤立单列（十字洞）
        section("3. 孤立单列：四邻居全 NONE 时单遍必须保持 NONE");

        final MapLodStore crossStore = new MapLodStore();
        final FakeSupplier cross = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        cross.dig(15, 15);
        cross.dig(14, 15);
        cross.dig(16, 15);
        cross.dig(15, 14);
        cross.dig(15, 16);
        // 臂列 (14,15) 的 3 个 present 邻居：0x12/0x14/0x18 全是 block1，sky 2/4/8
        // → 均值 block1 / sky round(14/3)=5 → 0x15。
        cross.setLight(13, 15, 0x12);
        cross.setLight(14, 14, 0x14);
        cross.setLight(14, 16, 0x18);
        new LodTileFiller(crossStore, cross).fillTile(0, 0);

        final TileSnapshot crossSnap = crossStore.snapshot(0, 0);
        final int[] crossCounts = countStates(crossSnap);
        require(!crossSnap.present(15, 15), "孤立列（四邻全 NONE）应保持 NONE");
        require(crossCounts[NONE.ordinal()] == 1, "缺口应为 1 列，实际 " + crossCounts[NONE.ordinal()]);
        require(crossCounts[INTERP.ordinal()] == 4, "四个臂列各有 3 个 present 邻居，应补成 INTERP，实际 "
                + crossCounts[INTERP.ordinal()]);
        require(crossSnap.stateAt(14, 15) == INTERP && crossSnap.heightAt(14, 15) == FLOOR_H, "臂列补值应为 64");
        require(crossSnap.lightAt(14, 15) == 0x15,
                "臂列 light 应为 3 个 present 邻居的通道均值 0x15，实际 0x"
                        + Integer.toHexString(crossSnap.lightAt(14, 15)));
        final LodStats crossStats = crossStore.stats();
        require(crossStats.count(NONE) == 1 && crossStats.count(INTERP) == 4,
                "单 tile 时 stats NONE 应正好等于快照缺口（1）");

        final MapLodStore cross2Store = new MapLodStore();
        final FakeSupplier cross2 = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        cross2.dig(15, 15);
        cross2.dig(14, 15);
        cross2.dig(16, 15);
        cross2.dig(15, 14);
        cross2.dig(15, 16);
        new LodTileFiller(cross2Store, cross2, 2).fillTile(0, 0);
        final TileSnapshot cross2Snap = cross2Store.snapshot(0, 0);
        require(cross2Snap.present(15, 15), "2 遍时孤立列会被上一遍的 INTERP 邻居补掉（说明两种语义互斥）");
        require(countStates(cross2Snap)[NONE.ordinal()] == 0, "2 遍后无缺口");
        System.out.println("-> passes=1: present=" + (COLS - 1) + " INTERP=4 NONE=1 | passes=2: present=" + COLS
                + " INTERP=" + countStates(cross2Snap)[INTERP.ordinal()] + " NONE=0");

        // ------------------------------------------------------------ 4. fillSome 顺序与预算
        section("4. fillSome 按 Chebyshev 距离由近到远，受 budget 限制且不重复填");

        final MapLodStore someStore = new MapLodStore();
        final FakeSupplier someFloor = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        final LodTileFiller some = new LodTileFiller(someStore, someFloor);

        require(some.fillSome(0, 0, 1, 0, 0, 0) == 0, "预算 0 应一个都不填");
        require(some.fillSome(0, 0, -1, 5, 0, 0) == 0, "半径负数应一个都不填");
        require(some.filledTiles() == 0, "上两步不应留下副作用");

        final int firstTwo = some.fillSome(0, 0, 1, 2, 0, 0);
        require(firstTwo == 2, "预算 2 应填 2 个 tile，实际 " + firstTwo);
        require(someFloor.order.size() == 2, "应只查询 2 个 tile 的列，实际 " + someFloor.order.size());
        require(someFloor.order.get(0)[0] == 0 && someFloor.order.get(0)[1] == 0, "第一个应是中心 tile (0,0)");
        require(chebyshev(someFloor.order.get(1), 0, 0) == 1, "第二个应是距离 1 的环上 tile");

        final int rest = some.fillSome(0, 0, 1, 100, 0, 0);
        require(rest == 7, "半径 1 共 9 个 tile，已填 2 个，应再填 7 个，实际 " + rest);
        require(some.fillSome(0, 0, 1, 100, 0, 0) == 0, "已填过的 tile 不应再填");
        require(some.filledTiles() == 9, "半径 1 的 3×3 应全部填过");

        final List<long[]> order = someFloor.order;
        require(order.size() == 9, "应查询 9 个 tile（各自 1024 列），实际 " + order.size());
        final Set<Long> distinct = new HashSet<>();
        int lastRing = 0;
        for (int i = 0; i < order.size(); i++) {
            final long[] tile = order.get(i);
            require(distinct.add(tileKey((int) tile[0], (int) tile[1])), "不应重复填充 tile " + tile[0] + "," + tile[1]);
            final int ring = chebyshev(tile, 0, 0);
            require(ring >= lastRing, "填充顺序的 Chebyshev 距离应非递减（第 " + i + " 个是 " + ring + "）");
            lastRing = ring;
        }
        final LodStats someStats = someStore.stats();
        require(someStats.tiles() == 9, "应有 9 个 tile，实际 " + someStats.tiles());
        require(someStats.validColumns() == 9 * COLS, "9 个 tile 应写满 9216 列，实际 " + someStats.validColumns());
        require(someStats.count(REGION) == 9 * COLS, "全 present 时 REGION 应占满");
        // 每个 tile 恰好写 1024 次（每列一次），version 应等于写入列数
        for (long[] tile : order) {
            final int tx = (int) tile[0];
            final int tz = (int) tile[1];
            require(someStore.version(tx, tz) == COLS, "tile " + tx + "," + tz + " 的 version 应为 1024");
            require(someStore.snapshot(tx, tz).valid() == COLS, "tile " + tx + "," + tz + " 应满列");
        }

        // 相对中心：偏离原点的中心也应按到该中心的距离推进
        final MapLodStore offsetStore = new MapLodStore();
        final FakeSupplier offsetFloor = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        final LodTileFiller offset = new LodTileFiller(offsetStore, offsetFloor);
        require(offset.fillSome(5, -4, 2, 1, 0, 0) == 1, "半径 2 预算 1 应只填中心");
        require(offsetFloor.order.get(0)[0] == 5 && offsetFloor.order.get(0)[1] == -4, "第一个应是 (5,-4)");
        System.out.println("-> budget=2 先填 " + fmt(someFloor.order.get(0)) + " " + fmt(someFloor.order.get(1))
                + "；半径 1 共 9 tile 的查询顺序 " + fmtAll(order));

        // ------------------------------------------------------------ 6. tile 边界
        section("5. tile 边界：不跨 tile 借邻居、也不回填已填过的 tile");

        final MapLodStore edgeStore = new MapLodStore();
        final FakeSupplier edge = FakeSupplier.uniform(FLOOR_H, FLOOR_RGB);
        edge.dig(32, 32);   // tile(1,1) 的 (0,0)
        edge.dig(33, 32);   // tile(1,1) 的 (1,0)
        edge.dig(32, 33);   // tile(1,1) 的 (0,1)

        final LodTileFiller edgeFiller = new LodTileFiller(edgeStore, edge);
        edgeFiller.fillTile(1, 1);
        final TileSnapshot edgeSnap = edgeStore.snapshot(1, 1);
        require(!edgeSnap.present(0, 0), "tile(1,1) 的角列只有跨 tile 的邻居有数据，本 tile 内四邻全 NONE，应保持 NONE");
        require(edgeSnap.stateAt(1, 0) == INTERP && edgeSnap.stateAt(0, 1) == INTERP,
                "(1,0)/(0,1) 在本 tile 内各有 2 个 present 邻居，应被补成 INTERP");
        require(edgeSnap.valid() == COLS - 1, "tile(1,1) 应只缺 1 列（角列），实际缺 " + (COLS - edgeSnap.valid()));

        // 邻居 tile 铺满后，已填过的 tile 不应被回头补（fillTile 内部记忆 + 不跨 tile 扫描）
        edgeFiller.fillTile(0, 0);
        edgeFiller.fillTile(1, 0);
        require(!edgeStore.snapshot(1, 1).present(0, 0), "邻居 tile 数据到达后不应回头改写已填 tile 的缺口");
        require(edgeStore.snapshot(0, 0).valid() == COLS && edgeStore.snapshot(1, 0).valid() == COLS, "邻居 tile 应各自铺满");

        // 重复填同一 tile：值没变 → 版本不变（I4：只有真实变化才 version++）
        final int beforeVersion = edgeStore.version(1, 1);
        edgeFiller.fillTile(1, 1);
        require(edgeStore.version(1, 1) == beforeVersion, "重复填充同值不应产生版本变化");
        require(!edgeStore.snapshot(1, 1).present(0, 0), "重复填充也不应把跨 tile 邻居算进来");
        System.out.println("-> tile(1,1) valid=" + edgeSnap.valid() + "（缺的 1 列=跨 tile 角列，保持 NONE）；"
                + "邻 tile 铺满后不回填；version 保持不变(" + beforeVersion + ")");

        // ------------------------------------------------------------ 5. 边界
        section("6. 边界：全 NONE 不建 tile / 参数校验");

        final MapLodStore blankStore = new MapLodStore();
        final int blankWritten = new LodTileFiller(blankStore, (x, z) -> ColumnView.NONE).fillTile(0, 0);
        require(blankWritten == 0, "全 NONE 时应写入 0 列，实际 " + blankWritten);
        require(blankStore.stats().tiles() == 0, "全 NONE 不应建出空 tile（写入 (0,0,NONE) 只会污染统计）");
        require(blankStore.snapshot(0, 0) == null, "没有数据时 snapshot 应为 null");

        require(!new LodTileFiller(blankStore, (x, z) -> ColumnView.NONE, 5).isFilled(9, 9), "未填过的 tile 应为 false");
        try {
            new LodTileFiller(blankStore, (x, z) -> ColumnView.NONE, 0);
            fail("interpPasses=0 应被拒绝");
        } catch (IllegalArgumentException expected) {
            checks++;
        }
        try {
            new LodTileFiller(null, (x, z) -> ColumnView.NONE);
            fail("store 为 null 应被拒绝");
        } catch (NullPointerException expected) {
            checks++;
        }
        try {
            new LodTileFiller(blankStore, null);
            fail("supplier 为 null 应被拒绝");
        } catch (NullPointerException expected) {
            checks++;
        }

        // null supplier 的返回值：调用方按 NONE 处理，不应 NPE
        final MapLodStore nullStore = new MapLodStore();
        final int nullWritten = new LodTileFiller(nullStore, (x, z) -> null).fillTile(0, 0);
        require(nullWritten == 0, "supplier 返回 null 应按 NONE 处理");

        // ------------------------------------------------------------ 7. T3 部分填充
        section("7. T3 部分填充：不满 1024 不标 FILLED，设长退避");
        final MapLodStore partStore = new MapLodStore();
        final LodTileFiller partFiller = new LodTileFiller(partStore,
                (x, z) -> (x == 0 && z == 0) ? new ColumnView(FLOOR_H, FLOOR_RGB,
                        ColumnView.DEFAULT_LIGHT, REGION) : ColumnView.NONE);
        final int partWritten = partFiller.fillTile(0, 0, 50);
        require(partWritten == 1, "只写 1 列，实际 " + partWritten);
        require(partStore.columnsWithData(0, 0) == 1, "部分填充应只有 1 列");
        require(!partFiller.isFilled(0, 0), "部分填充不应标 FILLED");
        require(partFiller.retryAt(0, 0) == 250, "部分填充应退避 nowTick+200，实际 " + partFiller.retryAt(0, 0));

        final MapLodStore fullStore = new MapLodStore();
        final boolean[] expanded = {false};
        final LodTileFiller fullFiller = new LodTileFiller(fullStore,
                (x, z) -> (expanded[0] || (x == 0 && z == 0))
                        ? new ColumnView(FLOOR_H, FLOOR_RGB, ColumnView.DEFAULT_LIGHT, REGION)
                        : ColumnView.NONE);
        require(fullFiller.fillTile(0, 0, 0) == 1, "扩满前 1 列");
        require(!fullFiller.isFilled(0, 0), "扩满前不应 FILLED");
        expanded[0] = true;
        require(fullFiller.fillTile(0, 0, 0) == 1023, "扩满后补 1023 列");
        require(fullFiller.isFilled(0, 0), "铺满 1024 才标 FILLED");
        require(fullFiller.retryAt(0, 0) == 0, "铺满后清退避");

        // fillSome：部分填充仍计 produced，但退避后重试；满 1024 才 FILLED
        final MapLodStore partSomeStore = new MapLodStore();
        final LodTileFiller someFiller = new LodTileFiller(partSomeStore,
                (x, z) -> (expanded[0] || (x == 0 && z == 0))
                        ? new ColumnView(FLOOR_H, FLOOR_RGB, ColumnView.DEFAULT_LIGHT, REGION)
                        : ColumnView.NONE);
        expanded[0] = false;
        require(someFiller.fillSome(0, 0, 0, 1, 0, 100) == 1, "部分填充应计 produced=1");
        require(!someFiller.isFilled(0, 0), "fillSome 部分填充不应 FILLED");
        require(someFiller.retryAt(0, 0) == 300, "fillSome 部分填充应退避 300，实际 " + someFiller.retryAt(0, 0));
        require(someFiller.fillSome(0, 0, 0, 1, 0, 150) == 0, "退避中不应重试");
        expanded[0] = true;
        require(someFiller.fillSome(0, 0, 0, 1, 0, 301) == 1, "到期后应重试并铺满");
        require(someFiller.isFilled(0, 0), "满 1024 应标 FILLED");
        require(someFiller.retryAt(0, 0) == 0, "满 1024 后清退避");

        // ------------------------------------------------------------ 汇总
        System.out.println();
        System.out.println("=== interpPasses 权衡（4×4 洞，单 tile 1024 列） ===");
        System.out.printf("passes=1 : present=%4d (%.1f%%)  INTERP=%2d  NONE=%2d%n",
                1012, 100.0 * 1012 / COLS, 4, 12);
        System.out.printf("passes=3 : present=%4d (%.1f%%)  INTERP=%2d  NONE=%2d%n",
                1024, 100.0 * 1024 / COLS, 16, 0);
        System.out.println("孤立单列(十字洞): passes=1 -> NONE=1(NONE 保持) / passes=2 -> NONE=0(被补掉)");
        System.out.println("结论：'洞全填满' 与 '孤立列保持 NONE' 不能同时成立，二者只能选一个语义。");
        System.out.println();
        System.out.println("FILLER CHECK: checks=" + checks);
        System.out.println("FILLER CHECK: PASS");
    }

    // ---------------------------------------------------------------- 断言

    private static void require(boolean ok, String message) {
        checks++;
        if (!ok) {
            fail(message);
        }
    }

    private static void fail(String message) {
        System.out.println("FAIL: " + message);
        System.exit(1);
    }

    private static void section(String title) {
        System.out.println();
        System.out.println("// ---------------------------------------------------------------- " + title);
    }

    // ---------------------------------------------------------------- 工具

    private static int[] countStates(TileSnapshot snap) {
        final int[] counts = new int[State.values().length];
        for (byte b : snap.state()) {
            counts[b]++;
        }
        return counts;
    }

    private static int chebyshev(long[] tile, int centerTX, int centerTZ) {
        return Math.max(Math.abs((int) tile[0] - centerTX), Math.abs((int) tile[1] - centerTZ));
    }

    private static long tileKey(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }

    private static String fmt(long[] tile) {
        return "(" + tile[0] + "," + tile[1] + ")";
    }

    private static String fmtAll(List<long[]> tiles) {
        final StringBuilder sb = new StringBuilder();
        for (long[] tile : tiles) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(fmt(tile));
        }
        return sb.toString();
    }

    /**
     * 假数据源：默认 3×3 tile 范围（-32..63）内全部 present（height/rgb/state 可配），
     * 可挖掉若干列；同时记录被查询到的 tile 顺序，用于断言 fillSome 的推进顺序。
     */
    private static final class FakeSupplier implements ColumnSupplier {

        private final int height;
        private final int rgb;
        private final int light;
        private final State state;
        private final Set<Long> holes = new HashSet<>();
        private final Set<Long> queriedTiles = new HashSet<>();
        private final Map<Long, Integer> lightOverrides = new HashMap<>();
        final List<long[]> order = new ArrayList<>();

        private FakeSupplier(int height, int rgb, int light, State state) {
            this.height = height;
            this.rgb = rgb;
            this.light = light & 0xFF;
            this.state = state;
        }

        static FakeSupplier uniform(int height, int rgb) {
            return new FakeSupplier(height, rgb, ColumnView.DEFAULT_LIGHT, REGION);
        }

        /** 给某一列指定 packed light（默认全 0x0F）。 */
        void setLight(int wx, int wz, int light) {
            lightOverrides.put(tileKey(wx, wz), light & 0xFF);
        }

        void dig(int wx, int wz) {
            holes.add(tileKey(wx, wz));
        }

        void digRect(int wx0, int wz0, int w, int h) {
            for (int z = 0; z < h; z++) {
                for (int x = 0; x < w; x++) {
                    dig(wx0 + x, wz0 + z);
                }
            }
        }

        @Override
        public ColumnView column(int wx, int wz) {
            final int tx = Math.floorDiv(wx, SIZE);
            final int tz = Math.floorDiv(wz, SIZE);
            if (queriedTiles.add(tileKey(tx, tz))) {
                order.add(new long[]{tx, tz});
            }
            if (holes.contains(tileKey(wx, wz))) {
                return ColumnView.NONE;
            }
            // 故意不限制“3×3 范围”：越界与否由 fillSome 的半径断言（order 里出现过哪些 tile）来兜
            final Integer override = lightOverrides.get(tileKey(wx, wz));
            return new ColumnView(height, rgb, override != null ? override : light, state);
        }
    }

    private FillerCheck() {
    }
}

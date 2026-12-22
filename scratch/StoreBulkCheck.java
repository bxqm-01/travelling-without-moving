import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.store.MapLodStore;

/** 离线检查：U3 整块批量写入与逐列 setColumn 完全等价（含等级守卫/版本/NONE 跳过/计数）。 */
public final class StoreBulkCheck {

    private static int failed;

    public static void main(String[] args) {
        batchMatchesPerColumn();
        guardAndNoneSkip();
        countsAndVersion();
        fillerStillFills();
        mergeGenTile();
        mergeRespectsCachedSource();
        System.out.println(failed == 0 ? "StoreBulkCheck PASS" : "StoreBulkCheck FAIL " + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }

    private static void mergeGenTile() {
        MapLodStore s = new MapLodStore();
        // idx0 LIVE、idx1 REGION、idx2 GEN2、idx3 GEN、idx4 INTERP、idx5 NONE
        s.setColumn(0, 0, 64, 0x110000, State.LIVE);
        s.setColumn(1, 0, 65, 0x110001, State.REGION);
        s.setColumn(2, 0, 66, 0x110002, State.GEN2);
        s.setColumn(3, 0, 67, 0x110003, State.GEN);
        s.setColumn(4, 0, 68, 0x110004, State.INTERP);
        short[] h = new short[1024];
        int[] rgb = new int[1024];
        byte[] light = new byte[1024];
        byte[] st = new byte[1024];
        java.util.Arrays.fill(light, (byte) 0x0F);
        for (int i = 0; i < 1024; i++) {
            h[i] = 70;
            rgb[i] = 0x220000 + i;
            if (i <= 5) {
                st[i] = (byte) State.GEN.ordinal();
            }
        }
        TileSnapshot snap = new TileSnapshot(0, 0, 0, 1024, h, rgb, light, st);
        int changed = s.mergeGenTile(snap);
        expect("mergeGenTile 只写 INTERP+NONE 2 列", 2, changed);
        expect("LIVE 不动", 64, s.column(0, 0).height());
        expect("REGION 不动", 65, s.column(1, 0).height());
        expect("GEN2 不动", 66, s.column(2, 0).height());
        expect("已有 GEN 不覆盖", 67, s.column(3, 0).height());
        expect("INTERP 升为 GEN", 70, s.column(4, 0).height());
        expect("INTERP 状态变 GEN", State.GEN.ordinal(), s.column(4, 0).state().ordinal());
        expect("NONE 填入", 70, s.column(5, 0).height());
        expect("NONE 状态变 GEN", State.GEN.ordinal(), s.column(5, 0).state().ordinal());
        expect("再次 merge 同快照 0 变化", 0, s.mergeGenTile(snap));

        MapLodStore empty = new MapLodStore();
        byte[] allNone = new byte[1024];
        TileSnapshot emptySnap = new TileSnapshot(0, 0, 0, 0,
                new short[1024], new int[1024], new byte[1024], allNone);
        expect("全 NONE 快照不创建 tile", 0, empty.mergeGenTile(emptySnap));
        expect("全 NONE 后 version=-1", -1, empty.version(0, 0));
    }

    private static void mergeRespectsCachedSource() {
        MapLodStore s = new MapLodStore();
        // idx0 旧 GEN、idx1 旧 GEN2、idx2 旧 REGION、idx3 NONE、idx4 旧 INTERP、idx5 旧 LIVE
        s.setColumn(0, 0, 60, 0x100000, State.GEN);
        s.setColumn(1, 0, 61, 0x100001, State.GEN2);
        s.setColumn(2, 0, 62, 0x100002, State.REGION);
        s.setColumn(4, 0, 64, 0x100004, State.INTERP);
        s.setColumn(5, 0, 65, 0x100005, State.LIVE);
        short[] h = new short[1024];
        int[] rgb = new int[1024];
        byte[] light = new byte[1024];
        byte[] st = new byte[1024];
        java.util.Arrays.fill(light, (byte) 0x0F);
        for (int i = 0; i < 1024; i++) {
            h[i] = (short) (80 + (i % 5));
            rgb[i] = 0x200000 + i;
        }
        st[0] = (byte) State.REGION.ordinal();
        st[1] = (byte) State.REGION.ordinal();
        st[2] = (byte) State.LIVE.ordinal();
        st[3] = (byte) State.GEN2.ordinal();
        st[4] = (byte) State.GEN.ordinal();
        st[5] = (byte) State.REGION.ordinal();
        final int changed = s.mergeGenTile(new TileSnapshot(0, 0, 0, 1024, h, rgb, light, st));
        expect("缓存来源合并改变 4 列", 4, changed);
        expect("缓存 REGION 覆盖旧 GEN", 80, s.column(0, 0).height());
        expect("缓存 REGION 覆盖旧 GEN 后状态 GEN2", State.GEN2.ordinal(), s.column(0, 0).state().ordinal());
        expect("缓存 REGION 覆盖旧 GEN2", 81, s.column(1, 0).height());
        expect("旧 REGION 不被缓存 LIVE 覆盖", 62, s.column(2, 0).height());
        expect("旧 REGION 状态不变", State.REGION.ordinal(), s.column(2, 0).state().ordinal());
        expect("缓存 GEN2 填入 NONE", 83, s.column(3, 0).height());
        expect("缓存 GEN2 状态 GEN2", State.GEN2.ordinal(), s.column(3, 0).state().ordinal());
        expect("缓存 GEN 覆盖旧 INTERP", 84, s.column(4, 0).height());
        expect("缓存 GEN 状态 GEN", State.GEN.ordinal(), s.column(4, 0).state().ordinal());
        expect("旧 LIVE 不被缓存 REGION 覆盖", 65, s.column(5, 0).height());

        // 整块缓存 REGION 回灌不得把 tile 标成 isCovered（否则后续 dirty 重读会被 fillTile 短路）
        MapLodStore full = new MapLodStore();
        short[] fh = new short[1024];
        int[] frgb = new int[1024];
        byte[] flight = new byte[1024];
        byte[] fst = new byte[1024];
        java.util.Arrays.fill(flight, (byte) 0x0F);
        java.util.Arrays.fill(fst, (byte) State.REGION.ordinal());
        for (int i = 0; i < 1024; i++) {
            fh[i] = 70;
            frgb[i] = 0x300000 + i;
        }
        expect("整块缓存 REGION 写入 1024 列", 1024,
                full.mergeGenTile(new TileSnapshot(5, 5, 0, 1024, fh, frgb, flight, fst)));
        expect("缓存 REGION 状态落 GEN2", State.GEN2.ordinal(), full.column(5 * 32, 5 * 32).state().ordinal());
        expect("缓存回灌后 tile 不算被真值覆盖", 0, full.isCovered(5, 5) ? 1 : 0);
    }

    private static void batchMatchesPerColumn() {
        final int n = 1024;
        short[] h = new short[n];
        int[] rgb = new int[n];
        byte[] light = new byte[n];
        byte[] state = new byte[n];
        for (int i = 0; i < n; i++) {
            h[i] = (short) (60 + (i % 13));
            rgb[i] = ((i * 31) & 0xFF) << 16 | ((i * 7) & 0xFF) << 8 | (i & 0xFF);
            light[i] = (byte) 0x0F;
            state[i] = (byte) ((i % 5 == 0) ? State.NONE.ordinal()
                    : (i % 3 == 0 ? State.GEN.ordinal()
                    : (i % 3 == 1 ? State.REGION.ordinal() : State.LIVE.ordinal())));
        }
        MapLodStore bulk = new MapLodStore();
        MapLodStore one = new MapLodStore();
        int changedBulk = bulk.setTileColumns(0, 0, h, rgb, light, state);
        int changedOne = 0;
        for (int lz = 0; lz < 32; lz++) {
            for (int lx = 0; lx < 32; lx++) {
                int i = lz * 32 + lx;
                if (state[i] == (byte) State.NONE.ordinal()) {
                    continue;
                }
                if (one.setColumn(lx, lz, h[i], rgb[i], light[i] & 0xFF, State.values()[state[i]])) {
                    changedOne++;
                }
            }
        }
        expect("changed 与逐列一致", changedOne, changedBulk);
        expect("version 与逐列一致", one.version(0, 0), bulk.version(0, 0));
        expect("columnsWithData 一致", one.columnsWithData(0, 0), bulk.columnsWithData(0, 0));
        boolean same = true;
        for (int lz = 0; lz < 32 && same; lz++) {
            for (int lx = 0; lx < 32; lx++) {
                var a = one.column(lx, lz);
                var b = bulk.column(lx, lz);
                if (a.present() != b.present() || a.height() != b.height() || a.rgb() != b.rgb()
                        || a.light() != b.light() || a.state() != b.state()) {
                    same = false;
                    System.out.println("mismatch at " + lx + "," + lz + " : " + a + " vs " + b);
                    break;
                }
            }
        }
        check("每列内容逐项一致", same);
    }

    private static void guardAndNoneSkip() {
        MapLodStore s = new MapLodStore();
        s.setColumn(0, 0, 64, 0x00FF0000, State.LIVE);
        short[] h = new short[1024];
        int[] rgb = new int[1024];
        byte[] light = new byte[1024];
        byte[] st = new byte[1024];
        java.util.Arrays.fill(light, (byte) 0x0F);
        // idx0: GEN 不得覆盖 LIVE；idx1: GEN2 新写；idx2: NONE 不写
        h[0] = 70; rgb[0] = 0x00FF00; st[0] = (byte) State.GEN.ordinal();
        h[1] = 72; rgb[1] = 0x0000FF; st[1] = (byte) State.GEN2.ordinal();
        st[2] = (byte) State.NONE.ordinal();
        int changed = s.setTileColumns(0, 0, h, rgb, light, st);
        expect("只有 idx1 变化", 1, changed);
        expect("LIVE 未被 GEN 覆盖", 64, s.column(0, 0).height());
        expect("idx0 状态仍 LIVE", State.LIVE.ordinal(), s.column(0, 0).state().ordinal());
        expect("idx1 写入 GEN2", 72, s.column(1, 0).height());
        expect("idx1 状态 GEN2", State.GEN2.ordinal(), s.column(1, 0).state().ordinal());
        check("idx2 未建出数据", !s.column(2, 0).present());

        MapLodStore empty = new MapLodStore();
        byte[] allNone = new byte[1024];
        expect("全 NONE 不创建 tile", 0, empty.setTileColumns(0, 0, new short[1024], new int[1024], new byte[1024], allNone));
        expect("全 NONE 后 version=-1", -1, empty.version(0, 0));
    }

    private static void countsAndVersion() {
        MapLodStore s = new MapLodStore();
        ColumnBatch b = new ColumnBatch();
        b.set(0, 0, 60, 0x112233, State.GEN);
        b.set(1, 0, 61, 0x112233, State.REGION);
        b.set(2, 0, 62, 0x112233, State.LIVE);
        expect("批量写 3 列", 3, s.setTileColumns(0, 0, b.h, b.rgb, b.light, b.st));
        expect("version=3", 3, s.version(0, 0));
        expect("columnsWithData=3", 3, s.columnsWithData(0, 0));
        // 同值重写不涨 version
        expect("同值重写 0 变化", 0, s.setTileColumns(0, 0, b.h, b.rgb, b.light, b.st));
        expect("version 仍=3", 3, s.version(0, 0));
        // 降级被拒不算变化
        ColumnBatch low = new ColumnBatch();
        low.set(0, 0, 99, 0x222222, State.INTERP);
        expect("低来源被拒 0 变化", 0, s.setTileColumns(0, 0, low.h, low.rgb, low.light, low.st));
    }

    private static void fillerStillFills() {
        MapLodStore s = new MapLodStore();
        // 仅测批量写入接口与 filler 仍能写满（几何检查由 StoreTierCheck/FillerCheck 覆盖）
        short[] h = new short[1024];
        int[] rgb = new int[1024];
        byte[] light = new byte[1024];
        byte[] st = new byte[1024];
        java.util.Arrays.fill(h, (short) 64);
        java.util.Arrays.fill(rgb, 0x91BD59);
        java.util.Arrays.fill(light, (byte) 0x0F);
        java.util.Arrays.fill(st, (byte) State.REGION.ordinal());
        expect("满块写入 1024", 1024, s.setTileColumns(0, 0, h, rgb, light, st));
        check("isCovered 为真", s.isCovered(0, 0));
        expect("columnsWithData=1024", 1024, s.columnsWithData(0, 0));
    }

    private static final class ColumnBatch {
        final short[] h = new short[1024];
        final int[] rgb = new int[1024];
        final byte[] light = new byte[1024];
        final byte[] st = new byte[1024];

        ColumnBatch() {
            java.util.Arrays.fill(light, (byte) 0x0F);
            java.util.Arrays.fill(st, (byte) State.NONE.ordinal());
        }

        void set(int lx, int lz, int height, int color, State state) {
            int i = lz * 32 + lx;
            h[i] = (short) height;
            rgb[i] = color;
            st[i] = (byte) state.ordinal();
        }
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

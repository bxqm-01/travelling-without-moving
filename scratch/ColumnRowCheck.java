import com.lodview.core.Column;
import com.lodview.core.ColumnView;
import com.lodview.core.State;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.McColumnSupplier;

/**
 * U5 批量取列检查：default columnRow 与逐列 column 一致；McColumnSupplier 的
 * live/region/gen 掩码合并、regionRow 只填 needMask 槽位且与逐列结果一致。
 */
public final class ColumnRowCheck {

    public static void main(String[] args) {
        defaultRowMatchesColumns();
        supplierRowMatchesColumns();
        regionRowRespectsMask();
        System.out.println("ColumnRowCheck PASS");
    }

    private static void defaultRowMatchesColumns() {
        ColumnSupplier s = (wx, wz) -> {
            if (wz != 7) {
                return ColumnView.NONE;
            }
            int i = Math.floorMod(wx, 32);
            return (i % 3 == 0) ? ColumnView.NONE
                    : new ColumnView(60 + i, 0x112233 + i, 0x0F, State.LIVE);
        };
        ColumnView[] out = new ColumnView[32];
        for (int i = 0; i < out.length; i++) {
            out[i] = ColumnView.NONE;
        }
        s.columnRow(100, 7, 1, 32, out);
        for (int i = 0; i < 32; i++) {
            check(out[i].equals(s.column(100 + i, 7)), "default row i=" + i);
        }
        System.out.println("ok   default columnRow");
    }

    private static void supplierRowMatchesColumns() {
        McColumnSupplier.RawSource live = (wx, wz) -> (Math.floorMod(wx, 6) == 0)
                ? Column.build(70 + wx, 1, 14, 0x010203 + Math.floorMod(wx, 255)) : -1L;
        McColumnSupplier.RawSource region = (wx, wz) -> (Math.floorMod(wx, 7) == 2)
                ? Column.build(50 + wx, 0, 15, 0x304050 + Math.floorMod(wx, 255)) : -1L;
        McColumnSupplier.RawSource gen = (wx, wz) -> (Math.floorMod(wx, 4) == 3)
                ? Column.build(40 + wx, 2, 13, 0x607080 + Math.floorMod(wx, 255)) : -1L;
        McColumnSupplier sup = new McColumnSupplier(null, live, region, null, gen);
        ColumnView[] out = new ColumnView[32];
        sup.columnRow(0, 9, 1, 32, out);
        int liveN = 0, regionN = 0, genN = 0, noneN = 0;
        for (int i = 0; i < 32; i++) {
            ColumnView expected = sup.column(i, 9);
            check(expected.equals(out[i]), "supplier row i=" + i + " got=" + out[i] + " exp=" + expected);
            switch (expected.state()) {
                case LIVE -> liveN++;
                case REGION -> regionN++;
                case GEN -> genN++;
                case NONE -> noneN++;
                default -> {
                }
            }
        }
        check(liveN > 0 && regionN > 0 && genN > 0 && noneN > 0,
                "states live=" + liveN + " region=" + regionN + " gen=" + genN + " none=" + noneN);
        System.out.println("ok   supplier row live=" + liveN + " region=" + regionN + " gen=" + genN + " none=" + noneN);
    }

    private static void regionRowRespectsMask() {
        McColumnSupplier.RawSource live = (wx, wz) -> (wx == 0) ? Column.build(99, 0, 15, 0xAAAAAA) : -1L;
        McColumnSupplier.RawSource region = (wx, wz) -> (wx >= 1 && wx <= 3)
                ? Column.build(80 + wx, 0, 14, 0x333333 + wx) : -1L;
        McColumnSupplier.RawSource gen = (wx, wz) -> (wx == 4) ? Column.build(60, 1, 15, 0x444444) : -1L;
        long[] called = new long[1];
        McColumnSupplier.RawRowSource row = (wx0, wz, step, count, needMask, out) -> {
            called[0] = needMask;
            long hits = 0L;
            for (int i = 0; i < count; i++) {
                int wx = wx0 + i * step;
                if ((needMask & (1L << i)) != 0L && wx >= 1 && wx <= 3) {
                    out[i] = new ColumnView(80 + wx, 0x333333 + wx, 0x0E, State.REGION);
                    hits |= 1L << i;
                }
            }
            return hits;
        };
        McColumnSupplier sup = new McColumnSupplier(null, live, region, row, gen);
        ColumnView[] out = new ColumnView[8];
        sup.columnRow(0, 0, 1, 8, out);
        // live 占 i=0，needMask 不应包含 bit0
        check((called[0] & 1L) == 0L, "needMask should exclude live bit: " + called[0]);
        check((called[0] & 0b1110L) == 0b1110L, "needMask should include bits 1..3: " + called[0]);
        for (int i = 0; i < 8; i++) {
            ColumnView expected = sup.column(i, 0);
            check(expected.equals(out[i]), "mask row i=" + i + " got=" + out[i] + " exp=" + expected);
        }
        System.out.println("ok   regionRow needMask filter");
    }

    private static void check(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }
}

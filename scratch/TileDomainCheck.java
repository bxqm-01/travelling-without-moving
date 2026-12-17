import com.lodview.core.Reconciler;
import com.lodview.core.TilePolicy;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/** 批次4 Step1 A2/A3：外层方形写域/淘汰域 + 方形对账域。纯 Java，不依赖游戏。 */
public final class TileDomainCheck {

    public static void main(String[] args) {
        int fail = 0;
        fail += chunk("write domain boundaries", () -> {
            check(!TilePolicy.outerWriteDomain(0, 0, 0, 0, 16, 12), "中心不属于外层写域");
            check(TilePolicy.outerWriteDomain(12, 0, 0, 0, 16, 12), "skip 边界应含自己");
            check(!TilePolicy.outerWriteDomain(11, 0, 0, 0, 16, 12), "skip-1 不应属于写域");
            check(TilePolicy.outerWriteDomain(16, 0, 0, 0, 16, 12), "radius 应含");
            check(!TilePolicy.outerWriteDomain(17, 0, 0, 0, 16, 12), "radius+1 不应属于写域");
            check(TilePolicy.outerEvictDomain(19, 0, 0, 0, 16, 12), "radius+3 应淘汰");
            check(!TilePolicy.outerEvictDomain(18, 0, 0, 0, 16, 12), "radius+2 仍在缓冲内");
            check(TilePolicy.outerEvictDomain(11, 0, 0, 0, 16, 12), "skip-1 应被内圈淘汰");
            check(!TilePolicy.outerEvictDomain(12, 0, 0, 0, 16, 12), "skip 边界不应淘汰");
        });
        fail += chunk("reconciler square domain", () -> {
            Reconciler.Book emptyBook = new Reconciler.Book() {
                @Override public int version(int tx, int tz) { return -1; }
                @Override public int builtVersion(int tx, int tz) { return -1; }
                @Override public int fillState(int tx, int tz) { return 0; }
                @Override public int retryAt(int tx, int tz) { return 0; }
            };
            List<Reconciler.Hit> square = Reconciler.scanBookSquare(0, 0, 16, 12, 1, emptyBook);
            int expect = (2 * 16 + 1) * (2 * 16 + 1) - (2 * 11 + 1) * (2 * 11 + 1);
            check(square.size() == expect, "方形域 count=" + square.size() + " expect=" + expect);
            Map<Long, Integer> seen = new HashMap<>();
            for (Reconciler.Hit h : square) {
                int cheb = Math.max(Math.abs(h.tx()), Math.abs(h.tz()));
                check(cheb >= 12 && cheb <= 16, "hit 必须在方形环带内 (" + h.tx() + "," + h.tz() + ")");
                check(seen.merge(((long) h.tx() << 32) ^ (h.tz() & 0xffffffffL), 1, Integer::sum) == 1, "不得重复");
            }
            List<Reconciler.Hit> circle = Reconciler.scanBook(0, 0, 16, 12, 1, emptyBook);
            int circleExpect = 0;
            for (int dz = -16; dz <= 16; dz++) {
                for (int dx = -16; dx <= 16; dx++) {
                    long d2 = (long) dx * dx + (long) dz * dz;
                    if (d2 <= 16L * 16 && d2 >= 12L * 12) circleExpect++;
                }
            }
            check(circle.size() == circleExpect, "圆形域 count=" + circle.size() + " expect=" + circleExpect);
            check(circle.size() != square.size(), "方形域与圆形域应有差异（角落）");
        });
        System.out.println(fail == 0 ? "TILE DOMAIN CHECK: PASS" : "TILE DOMAIN CHECK: FAIL " + fail);
        if (fail != 0) System.exit(1);
    }

    private static int chunk(String name, Runnable r) {
        try {
            r.run();
            return 0;
        } catch (Throwable t) {
            System.out.println("FAIL [" + name + "]: " + t.getMessage());
            return 1;
        }
    }

    private static void check(boolean ok, String msg) {
        if (!ok) throw new AssertionError(msg);
    }
}

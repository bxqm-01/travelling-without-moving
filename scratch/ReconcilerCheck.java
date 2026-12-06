import com.lodview.core.Reconciler;

import java.util.HashMap;
import java.util.List;
import java.util.Map;

/**
 * Reconciler 离线单测：假 store 注入 12 类偏差，断言动作集合完全一致；
 * 再做一轮“应用动作”后的收敛检查（同一输入重复扫描不再产生动作）。
 */
public final class ReconcilerCheck {

    private static final class Fake implements Reconciler.View {
        final Map<Long, Integer> data = new HashMap<>();
        final Map<Long, Integer> built = new HashMap<>();
        final Map<Long, Integer> failed = new HashMap<>();
        final Map<Long, Integer> fill = new HashMap<>();
        final Map<Long, Integer> retry = new HashMap<>();

        static long k(int x, int z) {
            return ((long) x << 32) ^ (z & 0xFFFFFFFFL);
        }

        public int dataVersion(int x, int z) {
            return data.getOrDefault(k(x, z), -1);
        }

        public int builtVersion(int x, int z) {
            return built.getOrDefault(k(x, z), -1);
        }

        public int failedVersion(int x, int z) {
            return failed.getOrDefault(k(x, z), -1);
        }

        public int fillState(int x, int z) {
            return fill.getOrDefault(k(x, z), 0);
        }

        public int retryAt(int x, int z) {
            return retry.getOrDefault(k(x, z), 0);
        }

        void put(Map<Long, Integer> m, int x, int z, int v) {
            m.put(k(x, z), v);
        }
    }

    private static int checks;
    private static int fails;

    public static void main(String[] args) {
        emptyTileNeedsFill();
        retryGateSuppressesFill();
        dataWithoutMeshNeedsBuild();
        upToDateDoesNothing();
        newerDataNeedsBuild();
        sameFailedVersionWaits();
        staleMeshWithNoDataEvicts();
        staleFillWithNoDataEvicts();
        innerCircleIgnored();
        outsideRadiusIgnored();
        squareCornerIgnored();
        convergeAfterApply();
        bookScan();
        System.out.println("RECONCILER CHECK: " + (fails == 0 ? "PASS" : "FAIL")
                + " checks=" + checks + " fails=" + fails);
        if (fails != 0) {
            System.exit(1);
        }
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            fails++;
            System.out.println("  FAIL " + name);
        }
    }

    private static Map<String, Integer> actions(List<Reconciler.Hit> hits) {
        final Map<String, Integer> m = new HashMap<>();
        for (Reconciler.Hit h : hits) {
            m.merge(h.act().name(), 1, Integer::sum);
        }
        return m;
    }

    private static void emptyTileNeedsFill() {
        final Fake f = new Fake();
        final List<Reconciler.Hit> hits = Reconciler.scan(0, 0, 3, 1, 100, f);
        final Map<String, Integer> a = actions(hits);
        check("empty->FILL", a.getOrDefault("FILL", 0) > 0);
        check("empty->no EVICT", !a.containsKey("EVICT"));
        check("empty->no BUILD", !a.containsKey("BUILD"));
    }

    private static void retryGateSuppressesFill() {
        final Fake f = new Fake();
        f.put(f.retry, 2, 2, 500);
        final List<Reconciler.Hit> hits = Reconciler.scan(2, 2, 0, 0, 100, f);
        check("retry future suppresses FILL", hits.isEmpty());
    }

    private static void dataWithoutMeshNeedsBuild() {
        final Fake f = new Fake();
        f.put(f.data, 1, 0, 7);
        final List<Reconciler.Hit> hits = Reconciler.scan(0, 0, 1, 0, 0, f);
        final Map<String, Integer> a = actions(hits);
        check("data->BUILD", a.getOrDefault("BUILD", 0) == 1);
    }

    private static void upToDateDoesNothing() {
        final Fake f = new Fake();
        f.put(f.data, 1, 0, 7);
        f.put(f.built, 1, 0, 7);
        f.put(f.data, 0, 0, -1);
        final List<Reconciler.Hit> hits = Reconciler.scan(1, 0, 0, 0, 0, f);
        check("up-to-date", hits.isEmpty());
    }

    private static void newerDataNeedsBuild() {
        final Fake f = new Fake();
        f.put(f.data, 0, 0, 8);
        f.put(f.built, 0, 0, 7);
        final List<Reconciler.Hit> hits = Reconciler.scan(0, 0, 0, 0, 0, f);
        check("newer data->BUILD", hits.size() == 1 && hits.get(0).act() == Reconciler.Act.BUILD);
    }

    private static void sameFailedVersionWaits() {
        final Fake f = new Fake();
        f.put(f.data, 0, 0, 9);
        f.put(f.failed, 0, 0, 9);
        check("same failed version no BUILD", Reconciler.scan(0, 0, 0, 0, 0, f).isEmpty());
    }

    private static void staleMeshWithNoDataEvicts() {
        final Fake f = new Fake();
        f.put(f.built, 3, 3, 4);
        final List<Reconciler.Hit> hits = Reconciler.scan(3, 3, 0, 0, 0, f);
        check("stale mesh->EVICT", hits.size() == 1 && hits.get(0).act() == Reconciler.Act.EVICT);
    }

    private static void staleFillWithNoDataEvicts() {
        final Fake f = new Fake();
        f.put(f.fill, -2, 1, 1);
        final List<Reconciler.Hit> hits = Reconciler.scan(-2, 1, 0, 0, 0, f);
        check("stale fill->EVICT", hits.size() == 1 && hits.get(0).act() == Reconciler.Act.EVICT);
    }

    private static void innerCircleIgnored() {
        final Fake f = new Fake();
        final List<Reconciler.Hit> hits = Reconciler.scan(0, 0, 5, 4, 0, f);
        for (Reconciler.Hit h : hits) {
            final long d2 = (long) h.tx() * h.tx() + (long) h.tz() * h.tz();
            check("inner circle ignored d2=" + d2, d2 >= 16);
        }
        check("inner circle produced some hits", !hits.isEmpty());
    }

    private static void outsideRadiusIgnored() {
        final Fake f = new Fake();
        final List<Reconciler.Hit> hits = Reconciler.scan(0, 0, 2, 0, 0, f);
        boolean allInside = true;
        for (Reconciler.Hit h : hits) {
            if ((long) h.tx() * h.tx() + (long) h.tz() * h.tz() > 4) {
                allInside = false;
            }
        }
        check("outside radius ignored", allInside);
    }

    private static void squareCornerIgnored() {
        final Fake f = new Fake();
        final List<Reconciler.Hit> hits = Reconciler.scan(0, 0, 3, 0, 0, f);
        boolean noCorner = true;
        for (Reconciler.Hit h : hits) {
            if (h.tx() == 3 && h.tz() == 3) {
                noCorner = false;
            }
        }
        check("square corner (3,3) excluded", noCorner);
    }

    /** Book 版本（L3 用）必须与 View 版本判定一致：无数据/无记忆=FILL、数据新=BUILD、数据没了但还有网格=EVICT。 */
    private static void bookScan() {
        final Map<Long, Integer> ver = new java.util.HashMap<>();
        final Map<Long, Integer> built = new java.util.HashMap<>();
        final Map<Long, Integer> fill = new java.util.HashMap<>();
        final Reconciler.Book b = new Reconciler.Book() {
            @Override
            public int version(int tx, int tz) {
                return ver.getOrDefault(k(tx, tz), -1);
            }

            @Override
            public int builtVersion(int tx, int tz) {
                return built.getOrDefault(k(tx, tz), -1);
            }

            @Override
            public int fillState(int tx, int tz) {
                return fill.getOrDefault(k(tx, tz), 0);
            }

            @Override
            public int retryAt(int tx, int tz) {
                return 0;
            }
        };
        final List<Reconciler.Hit> empty = Reconciler.scanBook(0, 0, 2, 1, 0, b);
        check("book: empty domain asks FILL only", !empty.isEmpty()
                && empty.stream().allMatch(h -> h.act() == Reconciler.Act.FILL));
        // (2,0) 有数据没网格 -> BUILD
        ver.put(k(2, 0), 7);
        final List<Reconciler.Hit> oneBuild = Reconciler.scanBook(0, 0, 2, 1, 0, b);
        check("book: data without mesh asks BUILD", oneBuild.stream()
                .anyMatch(h -> h.act() == Reconciler.Act.BUILD && h.tx() == 2 && h.tz() == 0)
                && oneBuild.stream().noneMatch(h -> h.act() == Reconciler.Act.FILL && h.tx() == 2 && h.tz() == 0));
        // 数据没了但网格还在 -> EVICT
        ver.remove(k(2, 0));
        built.put(k(2, 0), 7);
        final List<Reconciler.Hit> oneEvict = Reconciler.scanBook(0, 0, 2, 1, 0, b);
        check("book: stale mesh without data asks EVICT",
                oneEvict.stream().anyMatch(h -> h.act() == Reconciler.Act.EVICT && h.tx() == 2 && h.tz() == 0));
        // 数据与网格一致 -> 无动作
        ver.put(k(2, 0), 7);
        final List<Reconciler.Hit> clean = Reconciler.scanBook(0, 0, 2, 1, 0, b);
        check("book: in-sync tile does nothing", clean.stream()
                .noneMatch(h -> h.tx() == 2 && h.tz() == 0));
        // 内圈跳过：skip=3 时半径 2 为空
        check("book: inner ring skipped", Reconciler.scanBook(0, 0, 2, 3, 0, b).isEmpty());
    }

    private static long k(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }

    private static void convergeAfterApply() {
        final Fake f = new Fake();
        f.put(f.data, 1, 1, 5);
        f.put(f.built, 1, 1, 4);
        final int radius = 2;
        List<Reconciler.Hit> hits = Reconciler.scan(0, 0, radius, 1, 0, f);
        check("initial diff non-empty", !hits.isEmpty());
        // 应用：BUILD 后 built=data；FILL 模拟数据到达；EVICT 清版本与填充位。
        for (Reconciler.Hit h : hits) {
            final long k = Fake.k(h.tx(), h.tz());
            switch (h.act()) {
                case FILL -> f.data.put(k, 3);
                case BUILD -> f.built.put(k, f.data.getOrDefault(k, -1));
                case EVICT -> {
                    f.built.remove(k);
                    f.failed.remove(k);
                    f.fill.remove(k);
                }
            }
        }
        hits = Reconciler.scan(0, 0, radius, 1, 0, f);
        int remaining = 0;
        for (Reconciler.Hit h : hits) {
            if (h.act() != Reconciler.Act.BUILD) {
                remaining++;
            }
        }
        check("converged (only BUILD left for new fill data)", remaining == 0);
        for (Reconciler.Hit h : hits) {
            f.built.put(Fake.k(h.tx(), h.tz()), f.data.getOrDefault(Fake.k(h.tx(), h.tz()), -1));
        }
        check("idempotent after second apply", Reconciler.scan(0, 0, radius, 1, 0, f).isEmpty());
    }
}

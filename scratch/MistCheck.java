import com.lodview.core.MistField;

/** V1 水汽距离场：未加载=1、边界已加载≈高、内部=0、卸载/重算/节流。纯 Java。 */
public final class MistCheck {

    public static void main(String[] args) {
        int checks = 0;
        final MistField f = new MistField();
        check("not ready before update", !f.ready());

        // 单个 tile 已加载：本身紧邻未加载区，应>0；未加载角落=255。
        f.tileLoaded(0, 0, 32);
        f.update(0, 0, 0);
        check("ready after update", f.ready());
        final int center = (MistField.HALF_CELLS) * MistField.SIZE + MistField.HALF_CELLS;
        final int corner = 0;
        check("fade-in starts partial", (f.density()[corner] & 0xFF) > 0 && (f.density()[corner] & 0xFF) < 255);
        final int v1 = f.version();
        checks += 4;

        // 同一 tick 内多次 tileLoaded 不重复全量重算；10 tick 后才刷新。
        f.tileLoaded(1, 0, 32);
        final int v2 = f.version();
        f.update(0, 0, 1);
        check("throttled update keeps old data", f.version() == v2);
        f.update(0, 0, 10);
        check("update runs after 10 ticks", f.version() > v2);
        checks += 2;

        settle(f, 20);
        check("single loaded tile near hole mist>0", (f.density()[center] & 0xFF) > 0);
        check("unloaded corner mist=255", (f.density()[corner] & 0xFF) == 255);
        checks += 2;

        // 一片已加载区域：内部中心=0、边界已加载格>0、未加载边缘=255。
        final MistField solid = new MistField();
        for (int tz = -20; tz <= 20; tz++) {
            for (int tx = -20; tx <= 20; tx++) {
                solid.tileLoaded(tx, tz, 32);
            }
        }
        solid.update(0, 0, 0);
        settle(solid, 10);
        check("solid interior mist=0", (solid.density()[center] & 0xFF) == 0);
        final int edgeIdx = MistField.HALF_CELLS * MistField.SIZE + (MistField.HALF_CELLS + 20);
        check("loaded boundary cell mist>0", (solid.density()[edgeIdx] & 0xFF) > 0);
        check("inverse tail still visible 6 cells inside", (solid.density()[edgeIdx - 6] & 0xFF) > 0);
        check("inverse tail ends before 8 cells", (solid.density()[edgeIdx - 8] & 0xFF) == 0);
        check("solid far outside mist=255", (solid.density()[0] & 0xFF) == 255);
        checks += 5;

        // 全部加载：整屏为 0。
        final MistField all = new MistField();
        for (int tz = -32; tz < 32; tz++) {
            for (int tx = -32; tx < 32; tx++) {
                all.tileLoaded(tx, tz, 256);
            }
        }
        all.update(0, 0, 0);
        settle(all, 10);
        int max = 0;
        for (byte b : all.density()) {
            max = Math.max(max, b & 0xFF);
        }
        check("all loaded -> all zero", max == 0);
        checks++;

        // 全部卸载：中心变为 255。
        for (int tz = -32; tz < 32; tz++) {
            for (int tx = -32; tx < 32; tx++) {
                all.tileUnloaded(tx, tz, 256);
            }
        }
        all.update(0, 0, 1000);
        settle(all, 1010);
        check("all unloaded -> mist=255", (all.density()[center] & 0xFF) == 255);
        checks++;

        // 原版真实地形内圈（setInner）不产生雾，边缘未加载区照常。
        final MistField inner = new MistField();
        inner.setInner(16, 16, 40);
        inner.update(0, 0, 0);
        settle(inner, 10);
        check("inner vanilla zone mist=0", (inner.density()[center] & 0xFF) == 0);
        check("outside inner still mist=255", (inner.density()[corner] & 0xFF) == 255);
        checks += 2;

        // 最近加载半径/最近点变化后重算耗时：500 次强制重算 < 5000ms（避免 CI 抖动误红）。
        final MistField bench = new MistField();
        for (int tz = -4; tz < 4; tz++) {
            for (int tx = -4; tx < 4; tx++) {
                bench.tileLoaded(tx, tz, 32);
            }
        }
        final long t0 = System.nanoTime();
        for (int i = 0; i < 500; i++) {
            bench.update(i * 100, 0, i * 20);
        }
        final long ms = (System.nanoTime() - t0) / 1_000_000L;
        System.out.println("MistCheck: 500 recomputes " + ms + " ms");
        check("recompute perf", ms < 5000);
        checks++;
        System.out.println("MistCheck: checks=" + checks + " PASS");
    }

    private static void settle(MistField f, int startTick) {
        for (int i = 0; i < 60; i++) {
            f.update(0, 0, startTick + i * 10);
        }
    }

    private static void check(String what, boolean ok) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what);
        }
    }
}

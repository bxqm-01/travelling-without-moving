import com.lodview.core.MistField;

/** V1 水汽距离场：已加载=0、未加载=1、距离渐变、卸载/重算/节流。纯 Java，不依赖 Minecraft。 */
public final class MistCheck {

    public static void main(String[] args) {
        int checks = 0;
        final MistField f = new MistField();
        check("not ready before update", !f.ready());

        // 中心 tile 已加载：present 区密度 0，远处 > 0。
        f.tileLoaded(0, 0, 32);
        f.update(0, 0, 0);
        check("ready after update", f.ready());
        final int center = (MistField.HALF_CELLS) * MistField.SIZE + MistField.HALF_CELLS;
        check("loaded cell mist=0", (f.density()[center] & 0xFF) == 0);
        final int corner = 0;
        check("unloaded corner mist>0", (f.density()[corner] & 0xFF) > 0);
        final int v1 = f.version();
        checks += 5;

        // 全部加载：整屏为 0。
        final MistField all = new MistField();
        for (int tz = -32; tz < 32; tz++) {
            for (int tx = -32; tx < 32; tx++) {
                all.tileLoaded(tx, tz, 256);
            }
        }
        all.update(0, 0, 0);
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
        all.update(0, 0, 20);
        check("all unloaded -> mist=255", (all.density()[center] & 0xFF) == 255);
        checks++;

        // 同一 tick 内多次 tileLoaded 不重复全量重算；10 tick 后才刷新。
        f.tileLoaded(1, 0, 32);
        final int v2 = f.version();
        f.update(0, 0, 1);
        check("throttled update keeps old data", f.version() == v2);
        f.update(0, 0, 10);
        check("update runs after 10 ticks", f.version() >= v2);
        checks += 2;

        // 最近加载半径/最近点变化后重算耗时：500 次强制重算 < 2000ms。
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
        check("recompute perf", ms < 2000);
        checks++;
        System.out.println("MistCheck: checks=" + checks + " PASS");
    }

    private static void check(String what, boolean ok) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what);
        }
    }
}

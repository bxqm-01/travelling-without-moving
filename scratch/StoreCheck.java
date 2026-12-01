import com.lodview.core.ColumnView;
import com.lodview.core.LodStats;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.store.MapLodStore;

import java.util.Arrays;
import java.util.HashMap;
import java.util.Map;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * MapLodStore 离线自检（纯 Java，无 Minecraft 依赖）。
 *
 * <pre>
 * javac -cp build\classes -d scratch\out scratch\StoreCheck.java
 * java -cp "scratch\out;build\classes" StoreCheck
 * </pre>
 */
public final class StoreCheck {

    private static final int SIZE = 32;
    private static final int COLUMNS = SIZE * SIZE;
    private static final State[] STATES = State.values();

    public static void main(String[] args) throws Exception {
        MapLodStore store = new MapLodStore();

        // 50 个 tile，覆盖负坐标（tx -5..4，tz -3..1）
        final int nx = 10;
        final int nz = 5;
        final int tileCount = nx * nz;
        final int[] tileX = new int[tileCount];
        final int[] tileZ = new int[tileCount];
        final short[][] heights = new short[tileCount][COLUMNS];
        final int[][] rgbs = new int[tileCount][COLUMNS];
        final byte[][] lights = new byte[tileCount][COLUMNS];
        final byte[][] states = new byte[tileCount][COLUMNS];
        final int[] versions = new int[tileCount];
        final Map<Long, Integer> tileIndex = new HashMap<>();

        int t = 0;
        for (int i = 0; i < nx; i++) {
            for (int j = 0; j < nz; j++) {
                tileX[t] = i - 5;
                tileZ[t] = j - 3;
                tileIndex.put(MapLodStore.key(tileX[t], tileZ[t]), t);
                t++;
            }
        }

        // 先给每个 tile 落一列有效数据，保证 50 个 tile 真实存在
        for (int i = 0; i < tileCount; i++) {
            int lx = 31;
            int lz = 31;
            int idx = lz * SIZE + lx;
            int rgb = 0x112233 + i;
            int light = 0x20 + i;
            State s = State.LIVE;
            store.setColumn(tileX[i] * SIZE + lx, tileZ[i] * SIZE + lz, -60 + i, rgb, light, s);
            heights[i][idx] = (short) (-60 + i);
            rgbs[i][idx] = rgb;
            lights[i][idx] = (byte) light;
            states[i][idx] = (byte) s.ordinal();
            versions[i] = 1;
        }

        // ---------------------------------------------------------------- 1. 随机写 100000 列
        Random rnd = new Random(20261128L);
        final int writes = 100000;
        int changedWrites = 0;
        for (int n = 0; n < writes; n++) {
            int ti = rnd.nextInt(tileCount);
            int lx = rnd.nextInt(SIZE);
            int lz = rnd.nextInt(SIZE);
            int idx = lz * SIZE + lx;

            int p = rnd.nextInt(100);
            State s = p < 20 ? State.NONE
                    : p < 40 ? State.LIVE
                    : p < 60 ? State.REGION
                    : p < 75 ? State.GEN2
                    : p < 90 ? State.GEN
                    : State.INTERP;
            short h = (short) rnd.nextInt(-64, 321);
            int rgb = rnd.nextInt() & 0xFFFFFF;
            int light = rnd.nextInt(256);

            byte oldState = states[ti][idx];
            State oldS = STATES[oldState];
            // 与 MapLodStore 的等级守卫同步：旧列非 NONE 且优先级更高时，新写会被拒。
            boolean apply = oldS == State.NONE || s == State.NONE || s.priority() >= oldS.priority();
            if (!apply) {
                continue;
            }
            boolean changed = oldState != (byte) s.ordinal()
                    || heights[ti][idx] != h
                    || rgbs[ti][idx] != rgb
                    || lights[ti][idx] != (byte) light;

            store.setColumn(tileX[ti] * SIZE + lx, tileZ[ti] * SIZE + lz, h, rgb, light, s);

            heights[ti][idx] = h;
            rgbs[ti][idx] = rgb;
            lights[ti][idx] = (byte) light;
            states[ti][idx] = (byte) s.ordinal();
            if (changed) {
                versions[ti]++;
                changedWrites++;
            }
        }
        System.out.println("STORE CHECK: random writes=" + writes
                + " changed=" + changedWrites + " tiles=" + tileCount);

        // ---------------------------------------------------------------- 2. stats 与影子模型对齐
        long[] expectedByState = new long[STATES.length];
        long expectedValid = 0;
        for (int i = 0; i < tileCount; i++) {
            for (int c = 0; c < COLUMNS; c++) {
                byte b = states[i][c];
                expectedByState[b]++;
                if (b != State.NONE.ordinal()) {
                    expectedValid++;
                }
            }
        }

        LodStats stats = store.stats();
        require(stats.tiles() == tileCount, "stats.tiles=" + stats.tiles() + " expected " + tileCount);
        require(stats.columns() == tileCount * COLUMNS,
                "stats.columns=" + stats.columns() + " expected " + tileCount * COLUMNS);
        require(stats.validColumns() == (int) expectedValid,
                "stats.validColumns=" + stats.validColumns() + " expected " + expectedValid);
        require(stats.dirtyTiles() == 0, "stats.dirtyTiles=" + stats.dirtyTiles() + " expected 0");
        StringBuilder sb = new StringBuilder();
        for (State s : STATES) {
            require(stats.count(s) == (int) expectedByState[s.ordinal()],
                    "stats.count(" + s + ")=" + stats.count(s) + " expected " + expectedByState[s.ordinal()]);
            sb.append(s).append('=').append(stats.count(s)).append(' ');
        }
        require(stats.count(State.NONE) + stats.validColumns() == stats.columns(),
                "NONE + valid != columns");
        System.out.println("STORE CHECK: stats tiles=" + stats.tiles() + " columns=" + stats.columns()
                + " valid=" + stats.validColumns() + " dirty=" + stats.dirtyTiles());
        System.out.println("STORE CHECK: byState " + sb.toString().trim());

        // ---------------------------------------------------------------- 3. 每个 tile 的 version 与变化次数一致
        for (int i = 0; i < tileCount; i++) {
            int v = store.version(tileX[i], tileZ[i]);
            require(v == versions[i], "tile(" + tileX[i] + "," + tileZ[i] + ") version=" + v
                    + " expected " + versions[i]);
        }
        require(store.version(999, 999) == -1, "absent tile version should be -1");

        // ---------------------------------------------------------------- 4. 抽查 100 列
        int samples = 100;
        for (int n = 0; n < samples; n++) {
            int ti = rnd.nextInt(tileCount);
            int lx = rnd.nextInt(SIZE);
            int lz = rnd.nextInt(SIZE);
            int idx = lz * SIZE + lx;
            ColumnView cv = store.column(tileX[ti] * SIZE + lx, tileZ[ti] * SIZE + lz);
            byte expectedState = states[ti][idx];
            if (expectedState == State.NONE.ordinal()) {
                require(cv == ColumnView.NONE || !cv.present(), "sample " + n + " expected NONE, got " + cv);
                require(cv.height() == 0 && cv.rgb() == 0, "sample " + n + " NONE payload not zero: " + cv);
                require(cv.light() == ColumnView.DEFAULT_LIGHT,
                        "sample " + n + " NONE light=" + cv.light() + " expected 0x0F");
            } else {
                require(cv.present(), "sample " + n + " expected present state " + STATES[expectedState]);
                require(cv.height() == heights[ti][idx], "sample " + n + " height=" + cv.height()
                        + " expected " + heights[ti][idx]);
                require(cv.rgb() == rgbs[ti][idx], "sample " + n + " rgb=" + Integer.toHexString(cv.rgb())
                        + " expected " + Integer.toHexString(rgbs[ti][idx]));
                require(cv.light() == (lights[ti][idx] & 0xFF), "sample " + n + " light=" + cv.light()
                        + " expected " + (lights[ti][idx] & 0xFF));
                require(cv.state() == STATES[expectedState], "sample " + n + " state=" + cv.state()
                        + " expected " + STATES[expectedState]);
            }
        }
        System.out.println("STORE CHECK: sampled columns=" + samples);

        // ---------------------------------------------------------------- 5. version：改一列 +1，重复写同值不变
        int ti = 12;
        int tx = tileX[ti];
        int tz = tileZ[ti];
        int lx = 5;
        int lz = 7;
        int idx = lz * SIZE + lx;
        int wx = tx * SIZE + lx;
        int wz = tz * SIZE + lz;
        State newState = states[ti][idx] == State.REGION.ordinal() ? State.LIVE : State.REGION;
        int newHeight = heights[ti][idx] != 200 ? 200 : 201;
        int newRgb = rgbs[ti][idx] ^ 0x0F0F0F;
        int newLight = (lights[ti][idx] & 0xFF) != 0x5A ? 0x5A : 0x5B;

        int v0 = store.version(tx, tz);
        store.setColumn(wx, wz, newHeight, newRgb, newLight, newState);
        int v1 = store.version(tx, tz);
        require(v1 == v0 + 1, "version should be +1 after change: " + v0 + " -> " + v1);
        store.setColumn(wx, wz, newHeight, newRgb, newLight, newState);
        int v2 = store.version(tx, tz);
        require(v2 == v1, "identical rewrite must not bump version: " + v1 + " -> " + v2);
        ColumnView after = store.column(wx, wz);
        require(after.height() == newHeight && after.rgb() == newRgb
                        && after.light() == newLight && after.state() == newState,
                "written column mismatch: " + after);

        // 旧 5 参入口保留可用：light 固定回落 0x0F，同值重复写同样不涨版本。
        // 注意 1.2.30 起有等级守卫：这里必须用不低于当前列等级的状态（LIVE），否则写会被拒。
        int legacyHeight = newHeight + 3;
        int legacyRgb = newRgb ^ 0x010101;
        int beforeLegacy = store.version(tx, tz);
        store.setColumn(wx, wz, legacyHeight, legacyRgb, State.LIVE);
        require(store.column(wx, wz).light() == ColumnView.DEFAULT_LIGHT,
                "legacy 5-arg setColumn must fall back to light 0x0F, got " + store.column(wx, wz).light());
        require(store.version(tx, tz) == beforeLegacy + 1,
                "legacy 5-arg write should bump version once");
        store.setColumn(wx, wz, legacyHeight, legacyRgb, State.LIVE);
        require(store.version(tx, tz) == beforeLegacy + 1,
                "legacy 5-arg identical rewrite must not bump version");
        System.out.println("STORE CHECK: version " + v0 + " -> " + v1 + " -> " + v2
                + " (identical rewrite no-op); legacy 5-arg light=0x0F");

        // ---------------------------------------------------------------- 6. snapshot 不可变性
        int snapTx = tileX[0] - 1; // 一个不存在的 tile
        require(store.snapshot(snapTx, tileZ[0]) == null, "snapshot of absent tile should be null");

        TileSnapshot snapA = store.snapshot(tx, tz);
        require(snapA != null, "snapshot should not be null");
        require(snapA.version() == store.version(tx, tz), "snapshot version mismatch");
        require(snapA.heights().length == COLUMNS && snapA.rgb().length == COLUMNS
                && snapA.light().length == COLUMNS
                && snapA.state().length == COLUMNS, "snapshot array length != 1024");

        short[] hCopy = snapA.heights().clone();
        int[] rgbCopy = snapA.rgb().clone();
        byte[] lightCopy = snapA.light().clone();
        byte[] stateCopy = snapA.state().clone();

        int versionBeforeMutation = store.version(tx, tz);
        snapA.heights()[10] = 12345;
        snapA.rgb()[10] = 0xABCDEF;
        snapA.light()[10] = (byte) 0x33;
        snapA.state()[10] = (byte) State.INTERP.ordinal();

        TileSnapshot snapB = store.snapshot(tx, tz);
        require(snapB != snapA && snapB.heights() != snapA.heights(), "snapshot must be a fresh copy");
        require(Arrays.equals(snapB.heights(), hCopy), "mutating snapshot leaked into store heights");
        require(Arrays.equals(snapB.rgb(), rgbCopy), "mutating snapshot leaked into store rgb");
        require(Arrays.equals(snapB.light(), lightCopy), "mutating snapshot leaked into store light");
        require(Arrays.equals(snapB.state(), stateCopy), "mutating snapshot leaked into store state");
        require(store.version(tx, tz) == versionBeforeMutation, "snapshot mutation changed version");
        ColumnView col10 = store.column(tx * SIZE + 10, tz * SIZE + 0);
        if (col10.present()) {
            require(snapB.heightAt(10, 0) == col10.height(), "snapshot vs column height mismatch");
            require(snapB.rgbAt(10, 0) == col10.rgb(), "snapshot vs column rgb mismatch");
            require(snapB.lightAt(10, 0) == col10.light(), "snapshot vs column light mismatch");
        }
        System.out.println("STORE CHECK: snapshot immutable, copy arrays independent (incl. light)");

        // ---------------------------------------------------------------- 7. 监听器
        MapLodStore s3 = new MapLodStore();
        AtomicInteger calls = new AtomicInteger();
        Map<Long, Integer> perTile = new HashMap<>();
        s3.addListener((ltx, ltz, version) -> {
            calls.incrementAndGet();
            perTile.merge(MapLodStore.key(ltx, ltz), 1, Integer::sum);
            // 监听器在 tile 锁外回调：这里回头读必须不阻塞、不抛异常。
            require(s3.version(ltx, ltz) == version,
                    "listener observed stale version " + s3.version(ltx, ltz) + " != " + version);
            ColumnView cv = s3.column(ltx * SIZE, ltz * SIZE);
            require(cv != null, "listener re-entrant column returned null");
            require(s3.snapshot(ltx, ltz) != null, "listener re-entrant snapshot returned null");
        });

        int[][] targets = {{2, -1}, {-3, 4}};
        int changes = 0;
        for (int[] target : targets) {
            for (int k = 0; k < 4; k++) {
                s3.setColumn(target[0] * SIZE + 1 + k, target[1] * SIZE + 2 + k, -40 + k, 0x223344 + k, 0x30 + k, State.GEN);
                changes++;
            }
        }
        require(calls.get() >= targets.length, "listener fired " + calls.get() + " times, expected >= " + targets.length);
        require(calls.get() <= changes, "listener fired " + calls.get() + " times, expected <= " + changes);
        for (int[] target : targets) {
            int n = perTile.getOrDefault(MapLodStore.key(target[0], target[1]), 0);
            require(n >= 1, "listener missed tile (" + target[0] + "," + target[1] + ")");
        }
        System.out.println("STORE CHECK: listener calls=" + calls.get() + " for " + changes
                + " changes across " + targets.length + " tiles (perTile=" + perTile + ")");

        int stableVersion = s3.version(2, -1);
        calls.set(0);
        perTile.clear();
        s3.setColumn(2 * SIZE + 1, -1 * SIZE + 2, -40, 0x223344, 0x30, State.GEN);
        require(calls.get() == 0, "identical rewrite must not notify, got " + calls.get());
        require(s3.version(2, -1) == stableVersion, "identical rewrite bumped version");
        System.out.println("STORE CHECK: identical rewrite -> 0 listener calls, version stable");

        // light 单独变化也必须算一次变更：比较包含 light，监听器照常通知。
        s3.setColumn(2 * SIZE + 1, -1 * SIZE + 2, -40, 0x223344, 0x31, State.GEN);
        require(s3.version(2, -1) == stableVersion + 1,
                "light-only change should bump version: " + stableVersion + " -> " + s3.version(2, -1));
        require(calls.get() == 1, "light-only change should notify once, got " + calls.get());
        System.out.println("STORE CHECK: light-only change -> 1 listener call, version=" + s3.version(2, -1));

        // 写默认值不得凭空造 tile
        MapLodStore s4 = new MapLodStore();
        s4.setColumn(1000, -1000, 0, 0, State.NONE);
        // NONE 列的 light 没有意义：即使带非 0x0F 的 light，也不应凭此建出 tile。
        s4.setColumn(1001, -1001, 0, 0, 0xFF, State.NONE);
        require(s4.stats().tiles() == 0, "default write must not create tile, tiles=" + s4.stats().tiles());
        require(s4.version(31, -32) == -1, "default write made version readable");

        s3.removeListener(null);
        System.out.println("STORE CHECK: listener remove(null) tolerated");

        // ---------------------------------------------------------------- 8. 并发写 + 并发读（同一 tile 争锁）
        MapLodStore s5 = new MapLodStore();
        AtomicInteger concurrentCalls = new AtomicInteger();
        s5.addListener((ltx, ltz, version) -> {
            concurrentCalls.incrementAndGet();
            s5.stats();                     // 监听器内读统计（锁外回调，不得死锁）
            s5.snapshot(ltx, ltz);
        });
        final int writers = 4;
        final int perWriter = COLUMNS / writers;
        Thread[] threads = new Thread[writers];
        for (int w = 0; w < writers; w++) {
            final int base = w * perWriter;
            threads[w] = new Thread(() -> {
                for (int c = base; c < base + perWriter; c++) {
                    s5.setColumn(-SIZE + c % SIZE, -SIZE + c / SIZE, -50 + c, 0x334455 + c, c & 0xFF, State.LIVE);
                }
            }, "writer-" + w);
        }
        AtomicInteger readerChecks = new AtomicInteger();
        AtomicInteger readerErrors = new AtomicInteger();
        Thread reader = new Thread(() -> {
            while (!Thread.currentThread().isInterrupted() && readerErrors.get() == 0) {
                LodStats st = s5.stats();
                if (st.columns() != COLUMNS || st.count(State.NONE) + st.validColumns() != st.columns()) {
                    readerErrors.incrementAndGet();
                }
                TileSnapshot snap = s5.snapshot(-1, -1);
                if (snap != null) {
                    if (snap.light().length != COLUMNS) {
                        readerErrors.incrementAndGet();
                    }
                    int present = 0;
                    for (byte b : snap.state()) {
                        if (b != State.NONE.ordinal()) {
                            present++;
                        }
                    }
                    if (present != snap.valid()) {
                        readerErrors.incrementAndGet();
                    }
                }
                readerChecks.incrementAndGet();
                Thread.yield();
            }
        }, "reader");

        for (Thread th : threads) {
            th.start();
        }
        reader.start();
        for (Thread th : threads) {
            th.join();
        }
        reader.interrupt();
        reader.join();

        require(readerErrors.get() == 0, "reader observed inconsistent stats/snapshot: " + readerErrors.get());
        LodStats concurrentStats = s5.stats();
        require(concurrentStats.tiles() == 1, "concurrent stats.tiles=" + concurrentStats.tiles());
        require(concurrentStats.columns() == COLUMNS, "concurrent stats.columns=" + concurrentStats.columns());
        require(concurrentStats.validColumns() == COLUMNS, "concurrent valid=" + concurrentStats.validColumns());
        require(concurrentStats.count(State.LIVE) == COLUMNS, "concurrent LIVE=" + concurrentStats.count(State.LIVE));
        require(s5.version(-1, -1) == COLUMNS, "concurrent version=" + s5.version(-1, -1) + " expected " + COLUMNS);
        require(concurrentCalls.get() == COLUMNS,
                "concurrent listener calls=" + concurrentCalls.get() + " expected " + COLUMNS);
        System.out.println("STORE CHECK: concurrent " + writers + " writers + 1 reader, checks="
                + readerChecks.get() + " calls=" + concurrentCalls.get() + " version=" + s5.version(-1, -1));

        // ---------------------------------------------------------------- 9. clear
        s3.clear();
        LodStats empty = s3.stats();
        require(empty.tiles() == 0 && empty.columns() == 0 && empty.validColumns() == 0,
                "clear left data: " + empty);
        require(s3.version(2, -1) == -1, "clear should reset version to -1");
        require(s3.snapshot(2, -1) == null, "clear should drop snapshot");
        require(!s3.column(2 * SIZE, -1 * SIZE).present(), "clear should drop column");
        System.out.println("STORE CHECK: clear reset tiles/columns/valid");

        System.out.println("STORE CHECK: PASS");
    }

    private static void require(boolean condition, String message) {
        if (!condition) {
            fail(message);
        }
    }

    private static void fail(String message) {
        System.out.println("FAIL: " + message);
        System.exit(1);
    }
}

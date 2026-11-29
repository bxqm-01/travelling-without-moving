import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;

import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

/**
 * S5a 的离线证据：ColumnPipeline 是纯函数，多个线程并发 build 同一快照，
 * 输出必须逐字节等于单线程基线（证明它没有共享可变状态，挪到 worker 不会串数据）。
 *
 * 运行：
 * javac -cp build\classes -d scratch\out scratch\ThreadBuildCheck.java
 * java -cp "scratch\out;build\classes" ThreadBuildCheck
 */
public final class ThreadBuildCheck {

    private static final int SIZE = TileSnapshot.SIZE;
    private static final int COLS = SIZE * SIZE;

    public static void main(String[] args) throws Exception {
        final TileSnapshot snap = bumpy();

        final ColumnPipeline pipeline = new ColumnPipeline();
        final Mesh base = pipeline.build(snap, MeshOptions.DEFAULT, (lx, lz) -> 64);
        final byte[] baseBytes = bytesOf(base);
        System.out.println("baseline verts=" + base.vertexCount() + " bytes=" + baseBytes.length);

        final int jobs = 16;
        final ExecutorService pool = Executors.newFixedThreadPool(4);
        try {
            final List<Callable<Mesh>> tasks = new ArrayList<>();
            for (int i = 0; i < jobs; i++) {
                tasks.add(() -> pipeline.build(snap, MeshOptions.DEFAULT, (lx, lz) -> 64));
            }
            final List<Future<Mesh>> futures = pool.invokeAll(tasks);
            int ok = 0;
            for (Future<Mesh> f : futures) {
                final Mesh m = f.get();
                if (m.vertexCount() != base.vertexCount()) {
                    throw new IllegalStateException("顶点数不一致: " + m.vertexCount() + " vs " + base.vertexCount());
                }
                if (!Arrays.equals(baseBytes, bytesOf(m))) {
                    throw new IllegalStateException("并发 build 的字节与单线程基线不一致");
                }
                ok++;
            }
            System.out.println("concurrent builds identical: " + ok + "/" + jobs);
        } finally {
            pool.shutdownNow();
        }

        // 真实耗时：单次 build 的平均值（同一快照，热身后）
        for (int i = 0; i < 5; i++) {
            pipeline.build(snap, MeshOptions.DEFAULT, (lx, lz) -> 64);
        }
        final int n = 200;
        final long t0 = System.nanoTime();
        for (int i = 0; i < n; i++) {
            pipeline.build(snap, MeshOptions.DEFAULT, (lx, lz) -> 64);
        }
        final long us = (System.nanoTime() - t0) / 1000 / n;
        System.out.println("build avg us=" + us);

        System.out.println("THREAD BUILD CHECK: PASS");
    }

    /** 起伏表面 + 少量洞：让流水线真的产墙、产顶面、产 skirt。 */
    private static TileSnapshot bumpy() {
        final short[] h = new short[COLS];
        final int[] rgb = new int[COLS];
        final byte[] light = new byte[COLS];
        final byte[] state = new byte[COLS];
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                final int i = lz * SIZE + lx;
                final int y = 60 + (int) Math.round(6 * Math.sin(lx * 0.35) + 4 * Math.cos(lz * 0.27));
                h[i] = (short) y;
                rgb[i] = 0x336633;
                light[i] = (byte) 0x0F;
                state[i] = (byte) State.REGION.ordinal();
            }
        }
        // 中心挖 2×2 个洞，逼出 INTERP/skirt 分支
        for (int dz = 15; dz <= 16; dz++) {
            for (int dx = 15; dx <= 16; dx++) {
                state[dz * SIZE + dx] = (byte) State.NONE.ordinal();
                h[dz * SIZE + dx] = 0;
                rgb[dz * SIZE + dx] = 0;
            }
        }
        return new TileSnapshot(0, 0, 1020, 1020, h, rgb, light, state);
    }

    private static byte[] bytesOf(Mesh m) {
        final ByteBuffer b = m.data();
        if (b == null) {
            return new byte[0];
        }
        final ByteBuffer copy = b.duplicate();
        copy.rewind();
        final byte[] out = new byte[copy.remaining()];
        copy.get(out);
        return out;
    }
}

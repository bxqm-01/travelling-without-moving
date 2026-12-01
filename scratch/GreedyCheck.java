import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

/**
 * 顶面贪心合并的离线检查：
 * 1) 全平 32x32 应合并成 1 个四边形；
 * 2) 随机起伏地形：贪心前后的“顶面覆盖面积”必须完全相等（每个格子恰好被盖一次）；
 * 3) 贪心后四边形数应显著少于逐列数。
 * 运行：javac -cp build\classes -d scratch scratch\GreedyCheck.java && java -cp "build\classes;scratch" GreedyCheck
 */
public final class GreedyCheck {

    private static final int SIZE = TileSnapshot.SIZE;

    public static void main(String[] args) {
        flat();
        flatCell2();
        randomTerrain();
        System.out.println("GreedyCheck PASS");
    }

    /** 远层 cell=2：同一个 32×32 快照，合并后仍应是 1 个矩形，覆盖面积按 cell² 放大到 4096 格²。 */
    private static void flatCell2() {
        TileSnapshot s = snapshot((lx, lz) -> 64, (lx, lz) -> 0x6A9A3F);
        int off = quadsOfCell(s, false, 2);
        int on = quadsOfCell(s, true, 2);
        expect(off == SIZE * SIZE, "cell2 off quads=" + off);
        expect(on == 1, "cell2 on quads=" + on);
        long area = areaOfCell(s, true, 2);
        expect(area == (long) (SIZE * 2) * (SIZE * 2), "cell2 area=" + area);
        System.out.printf("flat cell=2: off=%d on=%d area=%d%n", off, on, area);
    }

    private static void flat() {
        TileSnapshot s = snapshot((lx, lz) -> 64, (lx, lz) -> 0x6A9A3F);
        int off = quadsOf(s, false);
        int on = quadsOf(s, true);
        expect(off == SIZE * SIZE, "flat off quads=" + off);
        expect(on == 1, "flat on quads=" + on);
        expect(areaOf(s, false) == areaOf(s, true), "flat area mismatch");
        System.out.printf("flat: off=%d on=%d (%.1fx)%n", off, on, off / (double) on);
    }

    private static void randomTerrain() {
        Random r = new Random(42);
        short[][] hs = new short[SIZE][SIZE];
        int[][] rgb = new int[SIZE][SIZE];
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                // 高低两级 + 少量颜色带，制造“可合并的平坦块 + 不可合并的边界”
                hs[z][x] = (short) (64 + ((x / 4) % 3) * 2 + (r.nextInt(5) == 0 ? 1 : 0));
                rgb[z][x] = (x / 8) % 2 == 0 ? 0x6A9A3F : 0x8A7A50;
            }
        }
        TileSnapshot s = snapshot((lx, lz) -> hs[lz][lx], (lx, lz) -> rgb[lz][lx]);
        int off = quadsOf(s, false);
        int on = quadsOf(s, true);
        expect(on < off, "greedy should reduce quads: off=" + off + " on=" + on);
        expect(areaOf(s, false) == areaOf(s, true), "area mismatch: off=" + areaOf(s, false) + " on=" + areaOf(s, true));
        System.out.printf("terrain: off=%d on=%d (%.2fx), area=%d%n", off, on, off / (double) on, areaOf(s, true));
    }

    private interface H { short at(int lx, int lz); }

    private interface C { int at(int lx, int lz); }

    private static TileSnapshot snapshot(H hf, C cf) {
        short[] heights = new short[SIZE * SIZE];
        int[] rgb = new int[SIZE * SIZE];
        byte[] light = new byte[SIZE * SIZE];
        byte[] state = new byte[SIZE * SIZE];
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                int i = z * SIZE + x;
                heights[i] = hf.at(x, z);
                rgb[i] = cf.at(x, z);
                light[i] = (byte) 0xF0;          // block 0, sky 15
                state[i] = (byte) State.GEN.ordinal();
            }
        }
        return new TileSnapshot(0, 0, 1, SIZE * SIZE, heights, rgb, light, state);
    }

    private static int quadsOf(TileSnapshot s, boolean greedy) {
        return build(s, greedy, 1)[0];
    }

    private static int quadsOfCell(TileSnapshot s, boolean greedy, int cell) {
        return build(s, greedy, cell)[0];
    }

    private static int[] build(TileSnapshot s, boolean greedy) {
        return build(s, greedy, 1);
    }

    private static int[] build(TileSnapshot s, boolean greedy, int cell) {
        boolean old = MeshOptions.GREEDY_TOP;
        MeshOptions.GREEDY_TOP = greedy;
        try {
            MeshOptions opts = new MeshOptions(cell, MeshOptions.DEFAULT.yOffset(),
                    MeshOptions.DEFAULT.skirtDepth(), MeshOptions.DEFAULT.walls(),
                    MeshOptions.DEFAULT.lightMode());
            var mesh = new ColumnPipeline().build(s, opts, null);
            return new int[]{mesh.vertexCount() / ColumnPipeline.VERTS_PER_QUAD};
        } finally {
            MeshOptions.GREEDY_TOP = old;
        }
    }

    /** 顶面覆盖面积（世界格数）：每个顶面四边形的 (x1-x0)*(z1-z0) 之和。 */
    private static long areaOf(TileSnapshot s, boolean greedy) {
        return areaOfCell(s, greedy, 1);
    }

    private static long areaOfCell(TileSnapshot s, boolean greedy, int cell) {
        boolean old = MeshOptions.GREEDY_TOP;
        MeshOptions.GREEDY_TOP = greedy;
        try {
            MeshOptions opts = new MeshOptions(cell, MeshOptions.DEFAULT.yOffset(),
                    MeshOptions.DEFAULT.skirtDepth(), MeshOptions.DEFAULT.walls(),
                    MeshOptions.DEFAULT.lightMode());
            var mesh = new ColumnPipeline().build(s, opts, null);
            ByteBuffer buf = mesh.data().order(ByteOrder.nativeOrder());
            int verts = mesh.vertexCount();
            long area = 0;
            // 每 6 顶点 = 1 四边形；顶面在同一 y，墙面 y 不同，这里只统计 v0/v2 y 相等的顶面
            for (int q = 0; q + 5 < verts; q += 6) {
                int base = q * 16;
                float y0 = buf.getFloat(base + 4);
                int base2 = (q + 2) * 16;
                float y2 = buf.getFloat(base2 + 4);
                if (Math.abs(y0 - y2) > 1e-4f) {
                    continue;
                }
                float x0 = buf.getFloat(base);
                float z0 = buf.getFloat(base + 8);
                float x1 = buf.getFloat(base2);
                float z1 = buf.getFloat(base2 + 8);
                area += Math.round(Math.abs(x1 - x0) * Math.abs(z1 - z0));
            }
            return area;
        } finally {
            MeshOptions.GREEDY_TOP = old;
        }
    }

    private static void expect(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }
}

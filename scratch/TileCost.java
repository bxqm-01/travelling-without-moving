import com.lodview.core.LayerLayout;
import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

/**
 * M0：各 cell 的单 tile 构建成本（纯离线，不依赖游戏）。
 *
 * <p>目的：
 * <ul>
 *   <li>拿到 cell=1/2/4/8/16 的 build 耗时与顶点字节，校准 PLAN-2.0 的顶点预算表；</li>
 *   <li>确认「更大的 cell 是不是更便宜」（预期：墙更少 ⇒ 顶点更少）。</li>
 * </ul>
 *
 * <p>跑法：
 * <pre>
 * javac -encoding UTF-8 -cp build\classes -d scratch scratch\TileCost.java
 * java -cp "build\classes;scratch" TileCost
 * </pre>
 */
public final class TileCost {

    private static final int WARMUP = 200;
    private static final int ROUNDS = 500;

    public static void main(String[] args) {
        System.out.println("cell  tileBlocks  verts  bytes   avgUs  p99Us");
        for (int cell : new int[]{1, 2, 4, 8, 16}) {
            final LayerLayout.Layer layer = LayerLayout.byCell(cell);
            final int span = layer == null ? 32 * cell : layer.tileBlocks();

            final TileSnapshot snap = snapshot(span, cell);
            final int[] ring = ring(span);

            final ColumnPipeline pipeline = new ColumnPipeline();
            final MeshOptions options = new MeshOptions(cell, -0.05f, 24, true,
                    MeshOptions.LightMode.LIGHTMAP, MeshOptions.DEFAULT_LIGHT_BOOST, true);
            final com.lodview.pipeline.BorderHeights border = (lx, lz) ->
                    ring[(lz + 1) * (span + 2) + lx + 1];

            for (int i = 0; i < WARMUP; i++) {
                pipeline.build(snap, options, border);
            }

            final long[] us = new long[ROUNDS];
            Mesh last = null;
            for (int i = 0; i < ROUNDS; i++) {
                final long t0 = System.nanoTime();
                last = pipeline.build(snap, options, border);
                us[i] = (System.nanoTime() - t0) / 1000L;
            }
            java.util.Arrays.sort(us);
            final long sum = java.util.Arrays.stream(us).sum();
            System.out.printf("%4d  %10d  %5d  %6d  %5d  %5d%n",
                    cell, span, last.vertexCount(), last.data().capacity(),
                    sum / ROUNDS, us[(int) (ROUNDS * 0.99)]);
        }
    }

    private static TileSnapshot snapshot(int span, int cell) {
        final int n = 32 * 32;
        final short[] h = new short[n];
        final int[] rgb = new int[n];
        final byte[] light = new byte[n];
        final byte[] state = new byte[n];
        int valid = 0;
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                final int i = z * 32 + x;
                long v = x * 0x1F123BB5L + z * 0x27220A95L + cell * 0x9E3779B97F4A7C15L;
                v ^= v >>> 13;
                v *= 0x2545F4914F6CDD1DL;
                v ^= v >>> 17;
                final int height = 60 + (int) Math.floorMod(v, 40L);
                light[i] = (byte) 0x0F;
                if (Math.floorMod(v >> 9, 10) == 0) {
                    state[i] = (byte) State.NONE.ordinal();
                } else {
                    state[i] = (byte) State.REGION.ordinal();
                    h[i] = (short) height;
                    rgb[i] = 0x224466 + x * 19 + z * 7;
                    valid++;
                }
            }
        }
        return new TileSnapshot(3, -4, 1, valid, h, rgb, light, state);
    }

    private static int[] ring(int span) {
        final int[] ring = new int[(span + 2) * (span + 2)];
        for (int rz = 0; rz < span + 2; rz++) {
            for (int rx = 0; rx < span + 2; rx++) {
                final int lx = rx - 1;
                final int lz = rz - 1;
                ring[rz * (span + 2) + rx] = 70 + Math.floorMod(lx * 23 + lz * 29, 21);
            }
        }
        return ring;
    }

    private TileCost() {
    }
}

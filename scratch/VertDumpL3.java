import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

import java.security.MessageDigest;

/**
 * L3 专用顶点转储：cell=2 + greedyTop=true + lightBoost=2（与 OuterLayer 的冻结口径一致）。
 *
 * <p>为什么不复用 VertDump：{@code VertDump} 走 cell=1 + DEFAULT(cell=1,greedy=false)，
 * 根本不经过 L3 的 cell/贪心/裙边路径，无法证明 S2 的参数化没改 L3 的几何。
 * 两个转储都要跑：L2 看 {@code VertDump}，L3 看本类。
 */
public final class VertDumpL3 {

    private static final int SIZE = 32;

    private static final MeshOptions L3 = new MeshOptions(
            2, -0.05f, 24, true, MeshOptions.LightMode.LIGHTMAP,
            MeshOptions.DEFAULT_LIGHT_BOOST, true);

    public static void main(String[] args) throws Exception {
        final int n = SIZE * SIZE;
        final short[] heights = new short[n];
        final int[] rgb = new int[n];
        final byte[] light = new byte[n];
        final byte[] state = new byte[n];
        int valid = 0;
        for (int z = 0; z < SIZE; z++) {
            for (int x = 0; x < SIZE; x++) {
                int i = z * SIZE + x;
                long v = x * 0x1F123BB5L + z * 0x27220A95L + 11L * 0x9E3779B97F4A7C15L;
                v ^= v >>> 13;
                v *= 0x2545F4914F6CDD1DL;
                v ^= v >>> 17;
                int h = 60 + (int) Math.floorMod(v, 40L);
                light[i] = (byte) (0x0F + (x + 2 * z) % 3);
                if (Math.floorMod(v >> 9, 10) == 0) {
                    state[i] = (byte) State.NONE.ordinal();
                } else {
                    state[i] = (byte) State.REGION.ordinal();
                    heights[i] = (short) h;
                    rgb[i] = 0x224466 + x * 19 + z * 7;
                    valid++;
                }
            }
        }
        final TileSnapshot snap = new TileSnapshot(5, -6, 3, valid, heights, rgb, light, state);

        final int[] ring = new int[34 * 34];
        for (int rz = 0; rz < 34; rz++) {
            for (int rx = 0; rx < 34; rx++) {
                int lx = rx - 1;
                int lz = rz - 1;
                if (lx >= 0 && lx < SIZE && lz >= 0 && lz < SIZE) {
                    int i = lz * SIZE + lx;
                    ring[rz * 34 + rx] = state[i] == State.NONE.ordinal()
                            ? Integer.MIN_VALUE : heights[i];
                } else {
                    ring[rz * 34 + rx] = 70 + Math.floorMod(lx * 23 + lz * 29, 21);
                }
            }
        }

        Mesh mesh = new ColumnPipeline().build(snap, L3, (lx, lz) -> ring[(lz + 1) * 34 + lx + 1]);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(mesh.data().duplicate());
        System.out.println("l3 verts=" + mesh.vertexCount()
                + " sha=" + java.util.HexFormat.of().formatHex(md.digest()));
    }

    private VertDumpL3() {
    }
}

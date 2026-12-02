import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

import java.security.MessageDigest;

/**
 * 顶点字节转储：固定快照 + 34×34 边界高度，打印顶点数与 SHA-256。
 *
 * <p>用法：分别用基线 jar 与当前 build/classes 运行，比较两行输出即可证明
 * “几何（含墙与裙边）逐字节一致”。种子固定，不含任何随机。
 */
public final class VertDump {

    private static final int SIZE = 32;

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
                long v = x * 0x1F123BB5L + z * 0x27220A95L + 7L * 0x9E3779B97F4A7C15L;
                v ^= v >>> 13;
                v *= 0x2545F4914F6CDD1DL;
                v ^= v >>> 17;
                int h = 40 + (int) Math.floorMod(v, 50L);
                light[i] = (byte) (0x0F + (x + z) % 3);
                if (Math.floorMod(v >> 9, 12) == 0) {   // ~8% 洞，触发裙边
                    state[i] = (byte) State.NONE.ordinal();
                } else {
                    state[i] = (byte) State.REGION.ordinal();
                    heights[i] = (short) h;
                    rgb[i] = 0x336699 + x * 17 + z * 5;
                    valid++;
                }
            }
        }
        final TileSnapshot snap = new TileSnapshot(3, -4, 7, valid, heights, rgb, light, state);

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
                    ring[rz * 34 + rx] = 60 + Math.floorMod(lx * 31 + lz * 17, 25);
                }
            }
        }

        Mesh mesh = new ColumnPipeline().build(snap, MeshOptions.DEFAULT, (lx, lz) -> ring[(lz + 1) * 34 + lx + 1]);
        MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(mesh.data().duplicate());
        System.out.println("verts=" + mesh.vertexCount()
                + " sha=" + java.util.HexFormat.of().formatHex(md.digest()));
    }

    private VertDump() {
    }
}

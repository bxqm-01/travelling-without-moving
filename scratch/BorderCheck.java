import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

import java.util.Arrays;

/**
 * T10：边界环 34×34 里，管线只读外圈 132 格的高度；内圈 1024 格放任意垃圾都不影响顶点字节。
 */
public final class BorderCheck {

    private static final int SIZE = 32;

    public static void main(String[] args) {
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
                if (Math.floorMod(v >> 9, 12) == 0) {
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

        final int[] full = new int[34 * 34];
        final int[] sparse = new int[34 * 34];
        for (int rz = 0; rz < 34; rz++) {
            for (int rx = 0; rx < 34; rx++) {
                int lx = rx - 1;
                int lz = rz - 1;
                if (lx >= 0 && lx < SIZE && lz >= 0 && lz < SIZE) {
                    int i = lz * SIZE + lx;
                    full[rz * 34 + rx] = state[i] == State.NONE.ordinal()
                            ? Integer.MIN_VALUE : heights[i];
                    sparse[rz * 34 + rx] = 7777 + lx + lz; // 内圈垃圾值
                } else {
                    int edge = 60 + Math.floorMod(lx * 31 + lz * 17, 25);
                    full[rz * 34 + rx] = edge;
                    sparse[rz * 34 + rx] = edge;
                }
            }
        }

        final ColumnPipeline pipe = new ColumnPipeline();
        final Mesh m1 = pipe.build(snap, MeshOptions.DEFAULT, (lx, lz) -> full[(lz + 1) * 34 + lx + 1]);
        final Mesh m2 = pipe.build(snap, MeshOptions.DEFAULT, (lx, lz) -> sparse[(lz + 1) * 34 + lx + 1]);
        require(m1.vertexCount() == m2.vertexCount(), "顶点数应相同");
        final byte[] b1 = new byte[m1.data().remaining()];
        final byte[] b2 = new byte[m2.data().remaining()];
        m1.data().duplicate().get(b1);
        m2.data().duplicate().get(b2);
        require(Arrays.equals(b1, b2), "内圈 1024 格被改也不应影响顶点字节（只读外圈 132）");

        int changed = 0;
        for (int i = 0; i < full.length; i++) {
            if (full[i] != sparse[i]) {
                changed++;
            }
        }
        require(changed == 1024, "内圈应有 1024 个值被改成垃圾，实际 " + changed);
        System.out.println("BORDER CHECK: PASS verts=" + m1.vertexCount() + " innerChanged=" + changed);
    }

    private static void require(boolean ok, String msg) {
        if (!ok) {
            System.out.println("FAIL: " + msg);
            System.exit(1);
        }
    }

    private BorderCheck() {
    }
}

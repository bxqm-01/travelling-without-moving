import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

import java.security.MessageDigest;

/**
 * 版本间顶点字节对比：固定一份 32×32 快照，用 {@link ColumnPipeline} 构建，
 * 打印顶点数与顶点字节的 SHA-256。用法：
 * {@code java -cp "scratch;build/classes" MeshHash} 与
 * {@code java -cp "scratch;build/libs/<旧版>.jar" MeshHash} 对比两行输出。
 */
public final class MeshHash {

    public static void main(String[] args) throws Exception {
        final int size = TileSnapshot.SIZE;
        final int n = size * size;
        final short[] heights = new short[n];
        final int[] rgb = new int[n];
        final byte[] light = new byte[n];
        final byte[] state = new byte[n];
        for (int z = 0; z < size; z++) {
            for (int x = 0; x < size; x++) {
                final int i = z * size + x;
                heights[i] = (short) (60 + ((x * 7 + z * 13) % 20));
                rgb[i] = 0x336699 + x * 17 + z * 5;
                light[i] = (byte) ((x + z) % 256);
                state[i] = (byte) State.LIVE.ordinal();
            }
        }
        final TileSnapshot snap = new TileSnapshot(3, -4, 7, n, heights, rgb, light, state);
        final Mesh mesh = new ColumnPipeline().build(snap, MeshOptions.DEFAULT);
        final MessageDigest md = MessageDigest.getInstance("SHA-256");
        md.update(mesh.data().duplicate());
        System.out.println("verts=" + mesh.vertexCount()
                + " sha=" + java.util.HexFormat.of().formatHex(md.digest()));
    }
}

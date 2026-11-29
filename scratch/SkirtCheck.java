import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;
import com.lodview.store.MapLodStore;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/**
 * V3 离线检查：快照内部一个 NONE 列，邻列画出的墙底部应只下探 2 格（61.95），
 * 而不是 24 格（39.95）。纯 Java，不依赖 Minecraft。
 */
public final class SkirtCheck {
    public static void main(String[] args) {
        MapLodStore store = new MapLodStore();
        for (int z = 0; z < 32; z++) {
            for (int x = 0; x < 32; x++) {
                if (x == 16 && z == 16) continue;
                store.setColumn(x, z, 64, 0x556677, 0x0F, State.REGION);
            }
        }
        TileSnapshot snap = store.snapshot(0, 0);
        if (snap == null) {
            System.out.println("SKIRT CHECK: FAIL (no snapshot)");
            return;
        }
        Mesh mesh = new ColumnPipeline().build(snap, MeshOptions.DEFAULT, null);
        ByteBuffer b = mesh.data().duplicate().order(ByteOrder.LITTLE_ENDIAN);
        final int stride = 16;
        int top = 0, skirt2 = 0, skirt24 = 0;
        for (int i = 0; i < mesh.vertexCount(); i++) {
            float y = b.getFloat(i * stride + 4);
            if (Math.abs(y - 63.95f) < 0.02f) top++;
            if (Math.abs(y - 61.95f) < 0.02f) skirt2++;
            if (Math.abs(y - 39.95f) < 0.02f) skirt24++;
        }
        System.out.printf("verts=%d top=%.2f:%d skirt2=%.2f:%d skirt24=%.2f:%d%n",
                mesh.vertexCount(), 63.95f, top, 61.95f, skirt2, 39.95f, skirt24);
        boolean ok = skirt2 > 0 && skirt24 == 0;
        System.out.println(ok ? "SKIRT CHECK: PASS" : "SKIRT CHECK: FAIL");
    }
}

import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.BorderHeights;
import com.lodview.pipeline.ColumnPipeline;

/** 离线检查：采样列（GEN/INTERP）的天光补偿只作用于非真实来源。 */
public final class LightBoostCheck {

    public static void main(String[] args) {
        int gen = alphaOf(State.GEN, 14, 2);
        int interp = alphaOf(State.INTERP, 9, 4);
        int region = alphaOf(State.REGION, 14, 2);
        int live = alphaOf(State.LIVE, 14, 6);
        int zero = alphaOf(State.GEN, 7, 0);

        check("GEN 14 + 2 -> 15", gen == 0x0F, gen);
        check("INTERP 9 + 4 -> 13", interp == 0x0D, interp);
        check("REGION 不补偿", region == 0x0E, region);
        check("LIVE 不补偿", live == 0x0E, live);
        check("boost=0 不加", zero == 0x07, zero);
    }

    private static int alphaOf(State state, int sky, int boost) {
        MeshOptions opts = new MeshOptions(1, -0.05f, 24, true, MeshOptions.LightMode.LIGHTMAP, boost, false);
        short[] heights = new short[32 * 32];
        int[] rgb = new int[32 * 32];
        byte[] light = new byte[32 * 32];
        byte[] states = new byte[32 * 32];
        for (int i = 0; i < heights.length; i++) {
            heights[i] = 64;
            rgb[i] = 0x91BD59;
            light[i] = (byte) sky;
            states[i] = (byte) state.ordinal();
        }
        TileSnapshot snap = new TileSnapshot(0, 0, 1, heights.length, heights, rgb, light, states);
        BorderHeights b = (lx, lz) -> 64;
        Mesh mesh = new ColumnPipeline().build(snap, opts, b);
        return mesh.data().get(15) & 0xFF;
    }

    private static void check(String name, boolean ok, int got) {
        System.out.println((ok ? "ok   " : "FAIL ") + name + " alpha=" + Integer.toHexString(got));
        if (!ok) {
            System.exit(1);
        }
    }
}

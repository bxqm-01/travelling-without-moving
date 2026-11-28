import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.List;

/**
 * 离线对拍：旧 {@code client.ColumnMesher}（{@link ParityBaseline}，逐行拷贝）vs 新
 * {@link ColumnPipeline}（真实类，不依赖 MC）。
 *
 * <p>比较口径：两边都按“每 quad 4 个规范顶点”展开。旧路径是 QUADS 模式（每 quad 4 顶点
 * a,b,c,d），新路径是 TRIANGLES（每 quad 6 顶点 a,b,c,a,c,d），故新侧取下标 0,1,2,5。
 * 顶点三元组按 {@link Float#floatToIntBits} 逐位比较（不允许 1e-6 容差），颜色 int 严格比较。
 *
 * <p>输入是同一份 34×34 ring（带 1 圈 tile 外邻居，模拟旧路径的 border 环）：
 * <ul>
 *   <li>旧侧：把 ring 整块交给 {@code ColumnMesher.emit}（width=34, cells=32）；</li>
 *   <li>新侧：把 ring 内圈拷成 32×32 {@link TileSnapshot}，外圈通过
 *       {@code BorderHeights} 回调提供（{@code --no-border} 时传 null，复现“边界不画墙”）。</li>
 * </ul>
 *
 * <p>旧侧参数取旧 L3 的真实调用值：{@code cell=1, yOffset=-0.05f, skirtDepth=24}
 * （LodRenderer:868-869）。新侧用 {@link MeshOptions#DEFAULT}，即测的是产品默认值。
 *
 * <p>用法：{@code java -cp "build/classes;scratch/out2" GeometryParity [--no-border]}
 */
public final class GeometryParity {

    private static final int SIZE = TileSnapshot.SIZE;
    private static final int RING_W = SIZE + 2;
    private static final int MIN = Integer.MIN_VALUE;

    /** 旧路径 L3 的真实参数。 */
    private static final float OLD_Y_OFFSET = -0.05f;
    private static final int OLD_SKIRT = 24;
    private static final int OLD_CELL = 1;

    private static final int LIGHT = 0x0F;

    private GeometryParity() {
    }

    record V(float x, float y, float z, int rgb) {
        @Override
        public String toString() {
            return "(" + x + "," + y + "," + z + ",#" + String.format("%08X", rgb) + ")";
        }
    }

    // ── 用例数据 ────────────────────────────────────────────────────────────

    /** ring[(lz+1)*34 + (lx+1)]，lx/lz ∈ [-1,32]；MIN = 无数据（旧路径的 MIN_VALUE）。 */
    record Case(String name, int[] ring, int tx, int tz) {
        int h(int lx, int lz) {
            return ring[(lz + 1) * RING_W + (lx + 1)];
        }
    }

    interface Fn {
        int apply(int lx, int lz);
    }

    private static int[] ring(Fn fn) {
        int[] r = new int[RING_W * RING_W];
        for (int lz = -1; lz <= SIZE; lz++) {
            for (int lx = -1; lx <= SIZE; lx++) {
                r[(lz + 1) * RING_W + (lx + 1)] = fn.apply(lx, lz);
            }
        }
        return r;
    }

    private static int colorOf(int h) {
        if (h == MIN) {
            return 0;
        }
        int r = 0x40 + ((h * 7) & 0x3F);
        int g = 0x80 + ((h * 13) & 0x3F);
        int b = 0x30 + ((h * 3) & 0x3F);
        return ((r & 0xFF) << 16) | ((g & 0xFF) << 8) | (b & 0xFF);
    }

    private static List<Case> cases() {
        List<Case> out = new ArrayList<>();
        out.add(new Case("flat", ring((lx, lz) -> 64), 0, 0));
        out.add(new Case("slope", ring((lx, lz) -> 64 + Math.floorDiv(lx, 8) + Math.floorDiv(lz, 8)), 0, 0));
        out.add(new Case("cliff", ring((lx, lz) -> lx < 16 ? 80 : 56), 0, 0));
        out.add(new Case("hole8", ring((lx, lz) -> lx >= 12 && lx < 20 && lz >= 12 && lz < 20 ? MIN : 64), 0, 0));
        // 边界邻居更低：东侧 lx=32 是 40，期待 x=32 处出现一面墙（旧路径 border 环的标准场景）
        out.add(new Case("borderLowE", ring((lx, lz) -> lx >= SIZE ? 40 : 64), 0, 0));
        // 边界邻居无数据：期待 24 深裙边
        out.add(new Case("borderNoneE", ring((lx, lz) -> lx >= SIZE ? MIN : 64), 0, 0));
        // 四边邻居各不相同
        out.add(new Case("borderMix", ring((lx, lz) -> {
            if (lz < 0) {
                return 70;
            }
            if (lz >= SIZE) {
                return 58;
            }
            if (lx < 0) {
                return MIN;
            }
            if (lx >= SIZE) {
                return 62;
            }
            return 64 + ((lx * 3 + lz * 5) % 7);
        }), 0, 0));
        // 负 tile 原点（wx0=-64, wz0=96）
        out.add(new Case("negOrigin", ring((lx, lz) -> 64 + Math.floorMod(lx + lz, 5)), -2, 3));
        out.add(new Case("negOrigin2", ring((lx, lz) -> lx % 4 == 0 ? 90 : 50), -7, -9));
        // 随机地形：无洞 / 带洞 / 边界与内部不同，多种子
        for (int seed = 1; seed <= 6; seed++) {
            final int sd = seed;
            final long salt = 0x9E3779B97F4A7C15L * sd;
            out.add(new Case("random" + seed, ring((lx, lz) -> {
                long v = (lx * 0x1F123BB5L + lz * 0x27220A95L + salt);
                v ^= (v >>> 13);
                v *= 0x2545F4914F6CDD1DL;
                v ^= (v >>> 17);
                int h = 40 + (int) Math.floorMod(v, 50L);
                if (Math.floorMod(v >> 8, 10) == 0) {
                    return MIN; // 10% 洞
                }
                return h;
            }), sd % 5 - 2, (sd * 3) % 7 - 3));
        }
        return out;
    }

    // ── 两侧生成 ────────────────────────────────────────────────────────────

    /** 旧侧：ring 整块 → ColumnMesher.emit（width=34, cells=32）。 */
    private static List<V> buildOld(Case c) {
        int[] heights = c.ring().clone();
        int[] colors = new int[heights.length];
        for (int i = 0; i < heights.length; i++) {
            colors[i] = (LIGHT << 24) | colorOf(heights[i]);
        }
        List<ParityBaseline.Vert> raw = new ArrayList<>();
        ParityBaseline.emit(raw, heights, colors, RING_W, SIZE, c.tx() * SIZE, c.tz() * SIZE,
                OLD_CELL, OLD_Y_OFFSET, OLD_SKIRT);
        List<V> out = new ArrayList<>(raw.size());
        for (ParityBaseline.Vert v : raw) {
            out.add(new V(v.x(), v.y(), v.z(), v.argb()));
        }
        return out;
    }

    /** 新侧：32×32 快照 + 可选 BorderHeights（回指同一 ring）。 */
    private static List<V> buildNew(Case c, boolean borders, MeshOptions opts) {
        short[] heights = new short[SIZE * SIZE];
        int[] rgb = new int[SIZE * SIZE];
        byte[] light = new byte[SIZE * SIZE];
        byte[] state = new byte[SIZE * SIZE];
        int valid = 0;
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                int idx = lz * SIZE + lx;
                int h = c.h(lx, lz);
                if (h == MIN) {
                    state[idx] = (byte) State.NONE.ordinal();
                    heights[idx] = 0;
                    rgb[idx] = 0;
                    light[idx] = (byte) LIGHT;
                } else {
                    state[idx] = (byte) State.REGION.ordinal();
                    heights[idx] = (short) h;
                    rgb[idx] = colorOf(h);
                    light[idx] = (byte) LIGHT;
                    valid++;
                }
            }
        }
        TileSnapshot snap = new TileSnapshot(c.tx(), c.tz(), 1, valid, heights, rgb, light, state);
        Mesh mesh = new ColumnPipeline().build(snap, opts, borders ? (lx, lz) -> c.h(lx, lz) : null);
        return decode(mesh);
    }

    /** 16 字节/顶点：float x,y,z + ubyte r,g,b,a（native 序）。 */
    private static List<V> decode(Mesh mesh) {
        ByteBuffer b = mesh.data().duplicate().order(ByteOrder.nativeOrder());
        List<V> out = new ArrayList<>();
        while (b.remaining() >= ColumnPipeline.VERTEX_BYTES) {
            float x = b.getFloat();
            float y = b.getFloat();
            float z = b.getFloat();
            int r = b.get() & 0xFF;
            int g = b.get() & 0xFF;
            int bl = b.get() & 0xFF;
            int a = b.get() & 0xFF;
            out.add(new V(x, y, z, (a << 24) | (r << 16) | (g << 8) | bl));
        }
        return out;
    }

    // ── 比较 ───────────────────────────────────────────────────────────────

    /** 旧 4 顶点/quad；新 6 顶点/quad 的 0,1,2,5。统一成 4 元组序列。 */
    private static List<V[]> quads(List<V> verts, int per) {
        if (verts.size() % per != 0) {
            throw new IllegalStateException("顶点数 " + verts.size() + " 不是 " + per + " 的整数倍");
        }
        List<V[]> out = new ArrayList<>(verts.size() / per);
        for (int i = 0; i < verts.size(); i += per) {
            V[] q = per == 4
                    ? new V[] {verts.get(i), verts.get(i + 1), verts.get(i + 2), verts.get(i + 3)}
                    : new V[] {verts.get(i), verts.get(i + 1), verts.get(i + 2), verts.get(i + 5)};
            out.add(q);
        }
        return out;
    }

    private static boolean same(V a, V b) {
        return Float.floatToIntBits(a.x()) == Float.floatToIntBits(b.x())
                && Float.floatToIntBits(a.y()) == Float.floatToIntBits(b.y())
                && Float.floatToIntBits(a.z()) == Float.floatToIntBits(b.z())
                && a.rgb() == b.rgb();
    }

    public static void main(String[] args) {
        boolean borders = true;
        boolean legacyDefault = false;
        for (String a : args) {
            if ("--no-border".equals(a)) {
                borders = false;
            }
            if ("--v2-old-default".equals(a)) {
                legacyDefault = true; // 复现修复前的 v2 默认值，用来证明本程序能抓到那 2 个差异
            }
        }
        MeshOptions opts = legacyDefault
                ? new MeshOptions(1, 0.05f, 8, true, MeshOptions.LightMode.LIGHTMAP)
                : MeshOptions.DEFAULT;
        System.out.println("新侧参数: " + opts + "  borders=" + borders);
        System.out.println("旧侧参数: cell=" + OLD_CELL + " yOffset=" + OLD_Y_OFFSET + " skirt=" + OLD_SKIRT);
        System.out.println();

        int pass = 0;
        int fail = 0;
        for (Case c : cases()) {
            List<V> oldV = buildOld(c);
            List<V> newV = buildNew(c, borders, opts);
            List<V[]> oq = quads(oldV, 4);
            List<V[]> nq = quads(newV, 6);
            int diffs = 0;
            String first = null;
            if (oq.size() != nq.size()) {
                diffs++;
                first = "quad 数不同: old=" + oq.size() + " new=" + nq.size()
                        + " (oldVerts=" + oldV.size() + " newVerts=" + newV.size() + ")";
            }
            int n = Math.min(oq.size(), nq.size());
            for (int i = 0; i < n && diffs < 1000000; i++) {
                V[] o = oq.get(i);
                V[] nw = nq.get(i);
                for (int k = 0; k < 4; k++) {
                    if (!same(o[k], nw[k])) {
                        diffs++;
                        if (first == null) {
                            first = "quad#" + i + " vert#" + k + "\n    old=" + o[k] + "\n    new=" + nw[k];
                        }
                        break;
                    }
                }
            }
            String status = diffs == 0 ? "PASS" : "FAIL";
            System.out.printf("%-12s %s  quads old=%d new=%d  diffs=%d%n",
                    c.name(), status, oq.size(), nq.size(), diffs);
            if (first != null) {
                System.out.println("    首个差异: " + first);
            }
            if (diffs == 0) {
                pass++;
            } else {
                fail++;
            }
        }
        System.out.println();
        System.out.println("结果: PASS=" + pass + " FAIL=" + fail + (fail == 0 ? "  → 逐顶点一致" : "  → 不一致"));
        if (fail != 0) {
            System.exit(1);
        }
    }
}

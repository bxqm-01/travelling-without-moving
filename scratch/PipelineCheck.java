import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.ColumnPipeline;

/**
 * P2 计算层离线验收（纯 Java，不碰 MC / 文件 / GL）。
 *
 * <p>覆盖：平地 / 一级台阶 / 24 格断崖 / 中心 8×8 空洞 / cell=4 采样 / 相邻 tile 接缝 / 空快照。
 * 顶点只在“格式”这一层做白盒（16 字节、native 序、6 顶点/四边形），几何全部按输出字节流反推
 * 三角形法线来分类（法线为 ±Y ⇒ 顶面，水平 ⇒ 侧壁），不依赖生成顺序。
 */
public final class PipelineCheck {

    private static final int SIZE = TileSnapshot.SIZE;
    private static final int CELLS = SIZE * SIZE;
    private static final float Y_OFF = 0.05f;
    private static final int SKIRT = 8;
    private static final int RGB = 0x6A8F3C;
    private static final float EPS = 1e-3f;
    private static final int VERTEX_BYTES = 16;

    private static final Map<String, List<String>> FAILED = new LinkedHashMap<>();
    private static int checks;

    /** 两参 int 函数，避免测试里到处装箱。 */
    @FunctionalInterface
    interface IntBin {
        int apply(int a, int b);
    }

    /** 一个四边形：按 2 个三角形反推出的包围盒 + 类别。 */
    record Quad(boolean top, float minX, float maxX, float minZ, float maxZ,
                float minY, float maxY) {
    }

    /** 解析后的顶点流。 */
    static final class Raw {
        final int verts;
        final float[] x, y, z;
        final int[] rgb;
        final int[] alpha;
        final List<Quad> quads = new ArrayList<>();

        Raw(Mesh mesh) {
            this(mesh, true);
        }

        /**
         * @param requireOpaqueAlpha true = 老用例的白盒约束（FLAT 模式 alpha 必须 255）；
         *                           LIGHTMAP 用例传 false，alpha 由列 light 决定
         */
        Raw(Mesh mesh, boolean requireOpaqueAlpha) {
            ByteBuffer b = mesh.data().duplicate().order(ByteOrder.nativeOrder());
            int bytes = b.remaining();
            if (bytes % VERTEX_BYTES != 0) {
                fail("format", "data.remaining()=" + bytes + " 不是 " + VERTEX_BYTES + " 的整数倍");
            }
            verts = bytes / VERTEX_BYTES;
            x = new float[verts];
            y = new float[verts];
            z = new float[verts];
            rgb = new int[verts];
            alpha = new int[verts];
            for (int i = 0; i < verts; i++) {
                x[i] = b.getFloat();
                y[i] = b.getFloat();
                z[i] = b.getFloat();
                int r = b.get() & 0xFF;
                int g = b.get() & 0xFF;
                int bl = b.get() & 0xFF;
                alpha[i] = b.get() & 0xFF;
                rgb[i] = (r << 16) | (g << 8) | bl;
                if (requireOpaqueAlpha && alpha[i] != 255) {
                    fail("format", "顶点 " + i + " alpha=" + alpha[i] + "（应为 255）");
                    return;
                }
            }
            if (verts % 6 != 0) {
                fail("format", "顶点数 " + verts + " 不是 6 的倍数（必须 2 三角形/四边形）");
            }
            for (int q = 0; q + 5 < verts; q += 6) {
                double[] n = normal(q);
                boolean top = n[1] != 0.0 && n[0] == 0.0 && n[2] == 0.0;
                boolean wall = n[1] == 0.0 && (n[0] != 0.0 || n[2] != 0.0);
                if (!top && !wall) {
                    fail("format", "四边形 " + (q / 6) + " 既不是顶面也不是轴向侧壁: n=("
                            + n[0] + "," + n[1] + "," + n[2] + ")");
                }
                float mnx = Float.MAX_VALUE;
                float mxx = -Float.MAX_VALUE;
                float mnz = Float.MAX_VALUE;
                float mxz = -Float.MAX_VALUE;
                float mny = Float.MAX_VALUE;
                float mxy = -Float.MAX_VALUE;
                for (int i = q; i < q + 6; i++) {
                    mnx = Math.min(mnx, x[i]);
                    mxx = Math.max(mxx, x[i]);
                    mnz = Math.min(mnz, z[i]);
                    mxz = Math.max(mxz, z[i]);
                    mny = Math.min(mny, y[i]);
                    mxy = Math.max(mxy, y[i]);
                }
                quads.add(new Quad(top, mnx, mxx, mnz, mxz, mny, mxy));
            }
        }

        double[] normal(int q) {
            double ax = x[q + 1] - (double) x[q];
            double ay = y[q + 1] - (double) y[q];
            double az = z[q + 1] - (double) z[q];
            double bx = x[q + 2] - (double) x[q];
            double by = y[q + 2] - (double) y[q];
            double bz = z[q + 2] - (double) z[q];
            return new double[]{ay * bz - az * by, az * bx - ax * bz, ax * by - ay * bx};
        }

        long topCount() {
            return quads.stream().filter(Quad::top).count();
        }

        long wallCount() {
            return quads.stream().filter(q -> !q.top()).count();
        }

        List<Quad> tops() {
            return quads.stream().filter(Quad::top).toList();
        }

        List<Quad> walls() {
            return quads.stream().filter(q -> !q.top()).toList();
        }
    }

    public static void main(String[] args) {
        // Windows 控制台默认可能是 GBK：固定按 UTF-8 写 stdout，中文诊断信息才不会乱码。
        System.setOut(new java.io.PrintStream(new java.io.FileOutputStream(java.io.FileDescriptor.out),
                true, java.nio.charset.StandardCharsets.UTF_8));
        ColumnPipeline pipe = new ColumnPipeline();
        String[] cases = {"flat", "step", "cliff", "hole", "grid4", "seam", "light", "empty"};
        for (String c : cases) {
            try {
                switch (c) {
                    case "flat" -> flat(pipe);
                    case "step" -> step(pipe);
                    case "cliff" -> cliff(pipe);
                    case "hole" -> hole(pipe);
                    case "grid4" -> grid4(pipe);
                    case "seam" -> seam(pipe);
                    case "light" -> light(pipe);
                    case "empty" -> empty(pipe);
                    default -> fail(c, "未知用例");
                }
            } catch (RuntimeException e) {
                fail(c, "抛异常 " + e.getClass().getSimpleName() + ": " + e.getMessage());
            }
        }
        if (!FAILED.isEmpty()) {
            for (Map.Entry<String, List<String>> e : FAILED.entrySet()) {
                for (String msg : e.getValue()) {
                    System.out.println("FAIL: " + e.getKey() + ": " + msg);
                }
            }
            System.out.println("PIPELINE CHECK: FAILED (" + FAILED.values().stream()
                    .mapToInt(List::size).sum() + " 项, " + cases.length + " 用例)");
            System.exit(1);
        }
        System.out.println("PIPELINE CHECK: PASS (" + checks + " 断言, " + cases.length + " 用例)");
    }

    // ---------------------------------------------------------------- 用例

    /** 平地：1024 列全部 REGION、height=64 ⇒ 每列恰好 1 个顶面四边形，且没有墙。 */
    private static void flat(ColumnPipeline pipe) {
        TileSnapshot s = snap(0, 0, 9, (x, z) -> 1, (x, z) -> 64);
        Mesh m = pipe.build(s, opts(1));
        Raw r = new Raw(m);
        int expect = CELLS * 6;

        check("flat", "vertexCount=" + m.vertexCount() + "（期望 " + expect + "）",
                m.vertexCount() == expect);
        check("flat", "解析顶点数=" + r.verts + " 与 vertexCount 不一致", r.verts == expect);
        check("flat", "data.remaining()=" + m.data().remaining() + "（期望 " + expect * 16 + "）",
                m.data().remaining() == expect * 16);
        check("flat", "indexCount=" + m.indexCount() + "（期望 0）", m.indexCount() == 0);
        check("flat", "version=" + m.version() + "（期望 9）", m.version() == 9);
        check("flat", "顶面数=" + r.topCount() + "（期望 " + CELLS + "）", r.topCount() == CELLS);
        check("flat", "侧壁数=" + r.wallCount() + "（平地不应有墙）", r.wallCount() == 0);
        for (Quad q : r.tops()) {
            if (Math.abs(q.minY() - (64 + Y_OFF)) > EPS || Math.abs(q.maxY() - (64 + Y_OFF)) > EPS) {
                fail("flat", "顶面 y=" + q.minY() + "（期望 " + (64 + Y_OFF) + "）");
                break;
            }
            if (Math.abs((q.maxX() - q.minX()) - 1f) > EPS
                    || Math.abs((q.maxZ() - q.minZ()) - 1f) > EPS) {
                fail("flat", "cell=1 的四边形边长不是 1: " + (q.maxX() - q.minX())
                        + "×" + (q.maxZ() - q.minZ()));
                break;
            }
        }
        checkFinite("flat", r);
        System.out.println("ok flat: verts=" + r.verts + " top=" + r.topCount()
                + " wall=" + r.wallCount() + " y=" + fmt(64 + Y_OFF));
    }

    /** 一级台阶：右半 65、左半 64 ⇒ 台阶那 32 列各有 1 道 1 格高的墙，顶点数大于平地。 */
    private static void step(ColumnPipeline pipe) {
        int flatVerts = CELLS * 6;
        TileSnapshot s = snap(0, 0, 1, (x, z) -> 1, (x, z) -> x >= 16 ? 65 : 64);
        Raw r = new Raw(pipe.build(s, opts(1)));

        check("step", "顶点数=" + r.verts + " 应 > 平地 " + flatVerts, r.verts > flatVerts);
        check("step", "顶点数=" + r.verts + "（期望 " + (flatVerts + 32 * 6) + "）",
                r.verts == flatVerts + 32 * 6);
        check("step", "侧壁数=" + r.wallCount() + "（期望 32，每列一面）", r.wallCount() == 32);
        check("step", "顶面数=" + r.topCount() + "（期望 1024）", r.topCount() == CELLS);
        check("step", "顶面高度应含 64 与 65", countTopAt(r, 64 + Y_OFF) == 512
                && countTopAt(r, 65 + Y_OFF) == 512);
        int shaded = shade(0x6A8F3C, 0.6f);
        for (Quad q : r.walls()) {
            if (Math.abs(q.maxX() - 16f) > EPS || Math.abs(q.minX() - 16f) > EPS) {
                fail("step", "台阶墙不在 x=16 平面: x∈[" + q.minX() + "," + q.maxX() + "]");
                break;
            }
            if (Math.abs(q.minY() - (64 + Y_OFF)) > EPS || Math.abs(q.maxY() - (65 + Y_OFF)) > EPS) {
                fail("step", "台阶墙 y∈[" + q.minY() + "," + q.maxY() + "] 期望 ["
                        + (64 + Y_OFF) + "," + (65 + Y_OFF) + "]");
                break;
            }
        }
        // 台阶墙是东西向面：任一墙面顶点的颜色必须按 0.6 压暗
        for (int q = 0; q < r.verts; q += 6) {
            if (r.quads.get(q / 6).top()) {
                continue;
            }
            check("step", "东西向墙面颜色=0x" + Integer.toHexString(r.rgb[q])
                    + "（期望 0x" + Integer.toHexString(shaded) + "）", r.rgb[q] == shaded);
            break;
        }
        checkFinite("step", r);
        System.out.println("ok step: verts=" + r.verts + " wall=" + r.wallCount()
                + " wallY=[" + fmt(64 + Y_OFF) + "," + fmt(65 + Y_OFF) + "]");
    }

    /** 24 格断崖：左 80 / 右 56 ⇒ 墙面必须正好覆盖 24 格（56.05 → 80.05）。 */
    private static void cliff(ColumnPipeline pipe) {
        TileSnapshot s = snap(0, 0, 2, (x, z) -> 1, (x, z) -> x < 16 ? 80 : 56);
        Raw r = new Raw(pipe.build(s, opts(1)));

        check("cliff", "侧壁数=" + r.wallCount() + "（期望 32）", r.wallCount() == 32);
        float minY = Float.MAX_VALUE;
        float maxY = -Float.MAX_VALUE;
        for (int i = 0; i < r.verts; i++) {
            minY = Math.min(minY, r.y[i]);
            maxY = Math.max(maxY, r.y[i]);
        }
        check("cliff", "顶点 y 范围 [" + fmt(minY) + "," + fmt(maxY) + "] 高度差="
                        + fmt(maxY - minY) + "（应 ≥ 24）",
                (maxY - minY) >= 24f - EPS);
        check("cliff", "最低点=" + fmt(minY) + "（期望 " + fmt(56 + Y_OFF) + "）",
                Math.abs(minY - (56 + Y_OFF)) <= EPS);
        check("cliff", "最高点=" + fmt(maxY) + "（期望 " + fmt(80 + Y_OFF) + "）",
                Math.abs(maxY - (80 + Y_OFF)) <= EPS);
        for (Quad q : r.walls()) {
            if (Math.abs(q.minY() - (56 + Y_OFF)) > EPS || Math.abs(q.maxY() - (80 + Y_OFF)) > EPS) {
                fail("cliff", "墙面 y∈[" + q.minY() + "," + q.maxY() + "] 未覆盖 24 格");
                break;
            }
        }
        checkFinite("cliff", r);
        System.out.println("ok cliff: verts=" + r.verts + " wall=" + r.wallCount()
                + " span=" + fmt(maxY - minY) + " 格");
    }

    /** 中心 8×8 NONE 洞：NONE 列无顶面；洞四周一圈裙边；y 不低于 height-裙边深度。 */
    private static void hole(ColumnPipeline pipe) {
        IntBin present = (x, z) -> (x >= 12 && x < 20 && z >= 12 && z < 20) ? 0 : 1;
        TileSnapshot s = snap(0, 0, 3, present, (x, z) -> 64);
        Raw r = new Raw(pipe.build(s, opts(1)));

        int holeCells = 8 * 8;
        int perimeter = 4 * 8;
        check("hole", "顶面数=" + r.topCount() + "（期望 " + (CELLS - holeCells) + "）",
                r.topCount() == CELLS - holeCells);
        check("hole", "侧壁数=" + r.wallCount() + "（期望洞周长 " + perimeter + "）",
                r.wallCount() == perimeter);
        check("hole", "顶点数=" + r.verts + "（期望 "
                        + ((CELLS - holeCells) * 6 + perimeter * 6) + "）",
                r.verts == (CELLS - holeCells) * 6 + perimeter * 6);

        // NONE 列不得有顶面：把每个顶面四边形映回列索引，检查该列是 present。
        for (Quad q : r.tops()) {
            int lx = Math.round(q.minX());
            int lz = Math.round(q.minZ());
            if (present.apply(lx, lz) == 0) {
                fail("hole", "NONE 列 (" + lx + "," + lz + ") 出现了顶面");
                break;
            }
        }

        // V3 口径：快照内部的 NONE 邻列只下探 min(裙边, 2) 格（深裙边只留给快照外真边界），
        // 否则四块缺数据会围成箱形/十字框。所以这里的洞边最低点是 64 - min(SKIRT,2)。
        float floor = 64 - Math.min(SKIRT, 2) + Y_OFF;
        float minY = Float.MAX_VALUE;
        for (int i = 0; i < r.verts; i++) {
            minY = Math.min(minY, r.y[i]);
        }
        check("hole", "最低点=" + fmt(minY) + " 不得低于 height-裙边深度=" + fmt(floor),
                minY >= floor - EPS);
        check("hole", "洞边裙边存在（最低点应 == " + fmt(floor) + "，实际 " + fmt(minY) + "）",
                Math.abs(minY - floor) <= EPS);
        for (Quad q : r.walls()) {
            boolean onPerimeter = Math.abs(q.minX() - 12f) <= EPS || Math.abs(q.maxX() - 20f) <= EPS
                    || Math.abs(q.minZ() - 12f) <= EPS || Math.abs(q.maxZ() - 20f) <= EPS;
            if (!onPerimeter) {
                fail("hole", "墙面不在洞边: x∈[" + q.minX() + "," + q.maxX()
                        + "] z∈[" + q.minZ() + "," + q.maxZ() + "]");
                break;
            }
        }
        checkFinite("hole", r);
        System.out.println("ok hole: verts=" + r.verts + " top=" + r.topCount()
                + " skirtWall=" + r.wallCount() + " minY=" + fmt(minY));
    }

    /** cell=4：每 cell 一个 quad，边长 4 格、世界坐标 4 对齐，负 tile 坐标也不能错位。 */
    private static void grid4(ColumnPipeline pipe) {
        int tx = 3;
        int tz = -2;
        int cell = 4;
        IntBin present = (x, z) -> (x >= 14 && x < 18 && z >= 14 && z < 18) ? 0 : 1;
        TileSnapshot s = snap(tx, tz, 4, present, (x, z) -> 64);
        Raw r = new Raw(pipe.build(s, opts(cell)));

        int validCells = CELLS - 4 * 4;
        int perimeter = 4 * 4;
        check("grid4", "顶面数=" + r.topCount() + "（有效 cell 数 " + validCells + "）",
                r.topCount() == validCells);
        check("grid4", "侧壁数=" + r.wallCount() + "（期望 " + perimeter + "）",
                r.wallCount() == perimeter);
        check("grid4", "顶点数=" + r.verts + "（期望 " + (validCells * 6 + perimeter * 6) + "）",
                r.verts == validCells * 6 + perimeter * 6);

        long baseX = (long) tx * SIZE * cell;
        long baseZ = (long) tz * SIZE * cell;
        for (Quad q : r.tops()) {
            if (Math.abs((q.maxX() - q.minX()) - cell) > EPS
                    || Math.abs((q.maxZ() - q.minZ()) - cell) > EPS) {
                fail("grid4", "四边形边长 " + (q.maxX() - q.minX()) + "×"
                        + (q.maxZ() - q.minZ()) + "（每 cell 一个 quad，边长应为 " + cell + "）");
                break;
            }
            long lx = Math.round(q.minX()) / cell - (long) tx * SIZE;
            long lz = Math.round(q.minZ()) / cell - (long) tz * SIZE;
            if (lx < 0 || lz < 0 || lx >= SIZE || lz >= SIZE) {
                fail("grid4", "四边形原点 (" + q.minX() + "," + q.minZ() + ") 越出 tile");
                break;
            }
            if (Math.round(q.minX()) % cell != 0 || Math.round(q.minZ()) % cell != 0) {
                fail("grid4", "顶点未与 cell=" + cell + " 对齐: ("
                        + q.minX() + "," + q.minZ() + ")");
                break;
            }
            if (present.apply((int) lx, (int) lz) == 0) {
                fail("grid4", "NONE cell (" + lx + "," + lz + ") 出现了顶面");
                break;
            }
        }
        float minX = Float.MAX_VALUE;
        float maxX = -Float.MAX_VALUE;
        float minZ = Float.MAX_VALUE;
        float maxZ = -Float.MAX_VALUE;
        for (int i = 0; i < r.verts; i++) {
            minX = Math.min(minX, r.x[i]);
            maxX = Math.max(maxX, r.x[i]);
            minZ = Math.min(minZ, r.z[i]);
            maxZ = Math.max(maxZ, r.z[i]);
        }
        check("grid4", "x 范围 [" + minX + "," + maxX + "]（期望 [" + baseX + ","
                        + (baseX + (long) SIZE * cell) + "]）",
                Math.abs(minX - baseX) <= EPS
                        && Math.abs(maxX - (baseX + (long) SIZE * cell)) <= EPS);
        check("grid4", "z 范围 [" + minZ + "," + maxZ + "]（期望 [" + baseZ + ","
                        + (baseZ + (long) SIZE * cell) + "]）",
                Math.abs(minZ - baseZ) <= EPS
                        && Math.abs(maxZ - (baseZ + (long) SIZE * cell)) <= EPS);
        checkFinite("grid4", r);
        System.out.println("ok grid4: verts=" + r.verts + " top=" + r.topCount()
                + " wall=" + r.wallCount() + " quad=" + cell + "格 x∈[" + minX + "," + maxX + "]");
    }

    /** 相邻 tile 接缝：两块平地共享同一条世界边界，坐标必须逐位相接且都不长边裙。 */
    private static void seam(ColumnPipeline pipe) {
        for (int cell : new int[]{1, 4}) {
            Mesh a = pipe.build(snap(0, 0, 1, (x, z) -> 1, (x, z) -> 64), opts(cell));
            Mesh b = pipe.build(snap(1, 0, 1, (x, z) -> 1, (x, z) -> 64), opts(cell));
            Raw ra = new Raw(a);
            Raw rb = new Raw(b);
            float edge = (float) SIZE * cell;
            float maxA = -Float.MAX_VALUE;
            float minB = Float.MAX_VALUE;
            for (int i = 0; i < ra.verts; i++) {
                maxA = Math.max(maxA, ra.x[i]);
            }
            for (int i = 0; i < rb.verts; i++) {
                minB = Math.min(minB, rb.x[i]);
            }
            check("seam", "cell=" + cell + " 左 tile 东边缘 x=" + maxA + " 应 == 世界边界 " + edge,
                    Math.abs(maxA - edge) <= EPS);
            check("seam", "cell=" + cell + " 右 tile 西边缘 x=" + minB + " 应 == 世界边界 " + edge,
                    Math.abs(minB - edge) <= EPS);
            check("seam", "cell=" + cell + " 左 tile 不应有边裙（wall=" + ra.wallCount() + "）",
                    ra.wallCount() == 0);
            check("seam", "cell=" + cell + " 右 tile 不应有边裙（wall=" + rb.wallCount() + "）",
                    rb.wallCount() == 0);
            check("seam", "cell=" + cell + " 两 tile 顶点数一致",
                    ra.verts == rb.verts && ra.verts == CELLS * 6);
        }
        System.out.println("ok seam: cell=1/4 接缝坐标对齐、无边裙");
    }

    /**
     * LIGHTMAP：顶点 alpha == 该列快照 packed light；侧面 shade 只压 rgb、不改 alpha。
     * FLAT 仍必须写 255（默认值切到 LIGHTMAP 后老行为不能被破坏）。
     */
    private static void light(ColumnPipeline pipe) {
        IntBin height = (x, z) -> x >= 16 ? 65 : 64;
        IntBin lightFn = (x, z) -> ((1 + (x % 15)) << 4) | (1 + (z % 15));
        TileSnapshot s = snap(0, 0, 5, (x, z) -> 1, height, lightFn);

        Raw r = new Raw(pipe.build(s, opts(1, MeshOptions.LightMode.LIGHTMAP)), false);
        check("light", "顶点数=" + r.verts + "（期望 " + (CELLS * 6 + 32 * 6) + "）",
                r.verts == CELLS * 6 + 32 * 6);
        check("light", "侧壁数=" + r.wallCount() + "（期望 32）", r.wallCount() == 32);

        int badTop = 0;
        int badWall = 0;
        int wallRgbBad = 0;
        int shaded = shade(RGB, 0.6f);
        for (int qi = 0; qi < r.quads.size(); qi++) {
            Quad q = r.quads.get(qi);
            int base = qi * 6;
            final int expected;
            if (q.top()) {
                expected = s.lightAt(Math.round(q.minX()), Math.round(q.minZ()));
            } else {
                // 唯一一组墙：x=16 处左右半高差，归属 x>=16 的高侧列（局部 lx=16）。
                expected = s.lightAt(16, Math.round(q.minZ()));
                if (r.rgb[base] != shaded) {
                    wallRgbBad++;
                }
            }
            for (int v = base; v < base + 6; v++) {
                if (r.alpha[v] != expected) {
                    if (q.top()) {
                        badTop++;
                    } else {
                        badWall++;
                    }
                }
            }
        }
        check("light", "顶面 alpha 等于快照 light（不一致 " + badTop + " 个顶点）", badTop == 0);
        check("light", "墙面 alpha 未受 shade 影响（不一致 " + badWall + " 个顶点）", badWall == 0);
        check("light", "墙面 rgb 仍按 0.6 压暗（不一致 " + wallRgbBad + " 个四边形）", wallRgbBad == 0);

        // 同一快照切 FLAT：alpha 必须全部回到 255。
        Raw flat = new Raw(pipe.build(s, opts(1)), false);
        int flatBad = 0;
        for (int i = 0; i < flat.verts; i++) {
            if (flat.alpha[i] != 255) {
                flatBad++;
            }
        }
        check("light", "FLAT 模式 alpha 恒 255（不一致 " + flatBad + " 个顶点）", flatBad == 0);
        checkFinite("light", r);
        System.out.println("ok light: verts=" + r.verts + " wall=" + r.wallCount()
                + " top alpha 来自快照 light, FLAT=255");
    }

    /** 空快照：全 NONE 与 null 都必须给空 mesh，且不抛异常。 */
    private static void empty(ColumnPipeline pipe) {
        Mesh m = pipe.build(snap(0, 0, 7, (x, z) -> 0, (x, z) -> 0), opts(1));
        check("empty", "全 NONE 快照 vertexCount=" + m.vertexCount() + "（期望 0）",
                m.vertexCount() == 0);
        check("empty", "全 NONE 快照 indexCount=" + m.indexCount() + "（期望 0）",
                m.indexCount() == 0);
        check("empty", "全 NONE 快照 data.remaining()=" + m.data().remaining() + "（期望 0）",
                m.data().remaining() == 0);
        check("empty", "空 mesh 仍带 version=" + m.version() + "（期望 7）", m.version() == 7);

        Mesh n = pipe.build(null, opts(1));
        check("empty", "null 快照 vertexCount=" + n.vertexCount() + "（期望 0）",
                n.vertexCount() == 0);
        System.out.println("ok empty: verts=0 version 透传");
    }

    // ---------------------------------------------------------------- 工具

    private static MeshOptions opts(int cell) {
        return opts(cell, MeshOptions.LightMode.FLAT);
    }

    private static MeshOptions opts(int cell, MeshOptions.LightMode mode) {
        return new MeshOptions(cell, Y_OFF, SKIRT, true, mode);
    }

    private static TileSnapshot snap(int tx, int tz, int version, IntBin present, IntBin height) {
        return snap(tx, tz, version, present, height, (x, z) -> 0x0F);
    }

    private static TileSnapshot snap(int tx, int tz, int version, IntBin present, IntBin height, IntBin light) {
        short[] h = new short[CELLS];
        int[] c = new int[CELLS];
        byte[] l = new byte[CELLS];
        byte[] st = new byte[CELLS];
        int valid = 0;
        for (int lz = 0; lz < SIZE; lz++) {
            for (int lx = 0; lx < SIZE; lx++) {
                int i = lz * SIZE + lx;
                boolean p = present.apply(lx, lz) != 0;
                st[i] = (byte) (p ? State.REGION.ordinal() : State.NONE.ordinal());
                if (p) {
                    valid++;
                    h[i] = (short) height.apply(lx, lz);
                    l[i] = (byte) (light.apply(lx, lz) & 0xFF);
                }
                c[i] = p ? RGB : 0;
            }
        }
        return new TileSnapshot(tx, tz, version, valid, h, c, l, st);
    }

    private static int countTopAt(Raw r, float y) {
        int n = 0;
        for (Quad q : r.tops()) {
            if (Math.abs(q.minY() - y) <= EPS) {
                n++;
            }
        }
        return n;
    }

    /** 与 ColumnPipeline 同口径的截断取整（独立实现，用来校验 0.8 / 0.6 压暗）。 */
    private static int shade(int rgb, float f) {
        return ((int) (((rgb >> 16) & 0xFF) * f) << 16)
                | ((int) (((rgb >> 8) & 0xFF) * f) << 8)
                | (int) ((rgb & 0xFF) * f);
    }

    private static void checkFinite(String test, Raw r) {
        for (int i = 0; i < r.verts; i++) {
            if (!Float.isFinite(r.x[i]) || !Float.isFinite(r.y[i]) || !Float.isFinite(r.z[i])) {
                fail(test, "顶点 " + i + " 含 NaN/Inf: (" + r.x[i] + "," + r.y[i] + "," + r.z[i] + ")");
                return;
            }
        }
    }

    private static void check(String test, String msg, boolean ok) {
        checks++;
        if (!ok) {
            fail(test, msg);
        }
    }

    private static void fail(String test, String msg) {
        FAILED.computeIfAbsent(test, k -> new ArrayList<>()).add(msg);
    }

    private static String fmt(float v) {
        return String.format(Locale.ROOT, "%.2f", v);
    }
}

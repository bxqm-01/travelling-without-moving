import com.lodview.core.OcclusionPlan;

/**
 * 遮挡计划（P3-a）的纯函数检查：只验证“高度场 → 扇区地平线 → 是否被挡”，
 * 不涉及任何渲染或加载行为。
 */
public final class OcclusionCheck {

    public static void main(String[] args) {
        int checks = 0;

        // 1) 空数据：全部扇区为 -inf，任何目标都不判遮挡
        float[] empty = OcclusionPlan.sectorTans(new int[]{-2000, -2000, -2000, -2000}, 2, 4,
                0, 0, 0, 0, 64);
        for (float t : empty) {
            check("empty sector -inf", t == Float.NEGATIVE_INFINITY, "空网格不应产生地平线");
        }
        checks++;
        check("empty not blocked", !OcclusionPlan.blocked(empty, 100, 0, 0, 64, 0.01),
                "没有数据时不能判遮挡");

        // 2) 平地：眼高 64、地面 63，半径 64 处仰角约 -0.0156，扇区值应为负
        int n = 21;
        int step = 4;
        int[] flat = new int[n * n];
        java.util.Arrays.fill(flat, 63);
        double px = 0;
        double pz = 0;
        double eye = 64;
        float[] flatTans = OcclusionPlan.sectorTans(flat, n, step, -40, -40, px, pz, eye);
        for (int s = 0; s < OcclusionPlan.SECTORS; s++) {
            check("flat sector " + s + " negative", flatTans[s] < 0, "平地不应产生正仰角");
        }
        checks++;
        check("flat far point not blocked",
                !OcclusionPlan.blocked(flatTans, 300, 0, 63, eye, 0.01),
                "平地远处不应被挡");

        // 3) +X 方向的墙：x=32 处高度 90，眼高 64 ⇒ tan≈26/32≈0.81，落在 0 号扇区
        int[] wall = new int[n * n];
        java.util.Arrays.fill(wall, 63);
        for (int iz = 0; iz < n; iz++) {
            for (int ix = 0; ix < n; ix++) {
                int wx = -40 + ix * step;
                int wz = -40 + iz * step;
                if (wx >= 28 && wx <= 36 && Math.abs(wz) <= 8) {
                    wall[iz * n + ix] = 90;
                }
            }
        }
        float[] wallTans = OcclusionPlan.sectorTans(wall, n, step, -40, -40, px, pz, eye);
        int sx = OcclusionPlan.sectorOf(32, 0);
        check("wall sector has positive tan", wallTans[sx] > 0.5,
                "墙所在扇区应得到明显正仰角，实际 " + wallTans[sx]);
        checks++;
        check("behind wall low point blocked",
                OcclusionPlan.blocked(wallTans, 200, 0, 63, eye, 0.01),
                "墙后的低处应被判遮挡");
        check("above wall not blocked",
                !OcclusionPlan.blocked(wallTans, 200, 0, 300, eye, 0.01),
                "高于地平线（沿墙顶延长线之上）的目标不应被挡");
        check("other side not blocked",
                !OcclusionPlan.blocked(wallTans, -200, 0, 63, eye, 0.01),
                "反方向没有墙，不应被挡");
        checks += 2;

        // 4) 扇区边界：+X=0、+Z=SECTORS/4、-X=SECTORS/2、-Z=3·SECTORS/4
        check("+X sector 0", OcclusionPlan.sectorOf(1, 0) == 0, "+X 应是 0 号扇区");
        check("+Z sector S/4", OcclusionPlan.sectorOf(0, 1) == OcclusionPlan.SECTORS / 4,
                "+Z 应是四分之一处");
        check("-X sector S/2", OcclusionPlan.sectorOf(-1, 0) == OcclusionPlan.SECTORS / 2,
                "-X 应是二分之一处");
        check("-Z sector 3S/4", OcclusionPlan.sectorOf(0, -1) == OcclusionPlan.SECTORS * 3 / 4,
                "-Z 应是四分之三处");
        checks += 4;

        // 4b) 横向分辨率：64 扇区张角 5.6°，20° 外的点必须落到另一个扇区。
        //     16 扇区时它和 +X 同扇区 ⇒ 会被墙的仰角误剔（山脊旁边的谷口整片消失）。
        check("20deg off-axis is a different sector",
                OcclusionPlan.sectorOf(Math.cos(Math.toRadians(20)), Math.sin(Math.toRadians(20)))
                        != OcclusionPlan.sectorOf(1, 0),
                "20° 偏角应与 +X 分属不同扇区");
        checks++;
        // 4c) 扇区宽度：64 扇区 = 5.6°，才谈得上“山脊旁边不误剔”
        check("sector width < 6deg", 360.0 / OcclusionPlan.SECTORS < 6.0,
                "扇区太粗会把 ±11° 内的地形都当成同一道墙");
        checks++;
        // 4d) 墙只在 +X 方向（z∈[-10,10] ≈ ±18°），25° 方向应看得见
        check("off-wall direction not blocked",
                !OcclusionPlan.blocked(wallTans, 200 * Math.cos(Math.toRadians(25)),
                        200 * Math.sin(Math.toRadians(25)), 63, eye, 0.01),
                "墙不覆盖这个方向，不应被挡");
        checks++;

        // 5) 无样本扇区不判遮挡
        float[] partial = new float[OcclusionPlan.SECTORS];
        java.util.Arrays.fill(partial, Float.NEGATIVE_INFINITY);
        partial[3] = 1.0f;
        check("unknown sector not blocked",
                !OcclusionPlan.blocked(partial, 100, 0, 0, 64, 0.01),
                "没有样本的方向一律不判");
        checks++;

        // 6) margin：贴着地平线时 margin 决定是否剔除
        float[] edge = new float[OcclusionPlan.SECTORS];
        java.util.Arrays.fill(edge, 0.5f);
        check("edge with margin blocked",
                OcclusionPlan.blocked(edge, 100, 0, 64 + 0.5 * 100 - 5, 64, 0.01),
                "低于地平线应被判遮挡");
        check("edge above not blocked",
                !OcclusionPlan.blocked(edge, 100, 0, 64 + 0.5 * 100 + 2, 64, 0.01),
                "高于地平线不应被判遮挡");
        checks += 2;

        // 7) tile 版判据（P3-b）：用最近角、带最小距离
        check("rect behind wall blocked",
                OcclusionPlan.blockedRect(wallTans, 200, -1, 32, 0, 0, 63, eye, 0.01, 160),
                "墙后方整块低处应被判遮挡");
        check("rect above wall not blocked",
                !OcclusionPlan.blockedRect(wallTans, 200, -1, 32, 0, 0, 300, eye, 0.01, 160),
                "高于地平线的 tile 不应被挡");
        check("rect camera inside not blocked",
                !OcclusionPlan.blockedRect(wallTans, -16, -1, 32, 0, 0, 63, eye, 0.01, 160),
                "相机在 tile 内时不能判遮挡");
        check("rect near guard not blocked",
                !OcclusionPlan.blockedRect(wallTans, 100, -1, 32, 0, 0, 63, eye, 0.01, 160),
                "160 格内的 tile 一律不判");
        check("rect uses nearest corner (conservative)",
                !OcclusionPlan.blockedRect(edge, 200, -1, 32, 0, 0, 64 + 0.51 * 200, eye, 0.01, 160),
                "最近角仰角高于地平线时不应判遮挡（按中心算会误判）");
        checks += 5;

        // 8) U9：复用输出数组的重载与分配版逐位一致（每 10 tick 重建表时不再分配 float[64]）
        final int hn = 9;
        final int[] hs = new int[hn * hn];
        for (int iz = 0; iz < hn; iz++) {
            for (int ix = 0; ix < hn; ix++) {
                hs[iz * hn + ix] = 64 + ((ix * 3 + iz) % 5);
            }
        }
        final float[] alloc = OcclusionPlan.sectorTans(hs, hn, 4, -16, -16, 0.5, 0.5, 70.0);
        final float[] reuse = new float[OcclusionPlan.SECTORS];
        java.util.Arrays.fill(reuse, 123.0f);
        OcclusionPlan.sectorTans(hs, hn, 4, -16, -16, 0.5, 0.5, 70.0, reuse);
        check("sectorTans reuse overload matches",
                java.util.Arrays.equals(alloc, reuse),
                "复用输出数组的结果必须与分配版逐位一致");
        checks++;

        // 9) V2：快速 sectorOf（象限+斜率）与旧 atan2 公式逐点一致
        int mismatch = 0;
        for (int dx = -200; dx <= 200; dx++) {
            for (int dz = -200; dz <= 200; dz++) {
                if (dx == 0 && dz == 0) {
                    continue;
                }
                if (OcclusionPlan.sectorOf(dx, dz) != oldSectorOf(dx, dz)) {
                    mismatch++;
                }
            }
        }
        final java.util.Random rnd = new java.util.Random(20261216L);
        for (int i = 0; i < 200000; i++) {
            final double dx = (rnd.nextDouble() - 0.5) * 2000.0;
            final double dz = (rnd.nextDouble() - 0.5) * 2000.0;
            if (OcclusionPlan.sectorOf(dx, dz) != oldSectorOf(dx, dz)) {
                mismatch++;
            }
        }
        check("fast sectorOf matches atan2", mismatch == 0,
                "网格+随机方向与 atan2 不一致数量=" + mismatch);
        checks++;
        check("sectorOf diagonals", OcclusionPlan.sectorOf(1, 1) == 8
                        && OcclusionPlan.sectorOf(-1, 1) == 24
                        && OcclusionPlan.sectorOf(-1, -1) == 40
                        && OcclusionPlan.sectorOf(1, -1) == 56,
                "45° 对角线扇区错误");

        System.out.println("OcclusionCheck: checks=" + checks + " PASS");
    }

    private static void check(String what, boolean ok, String why) {
        if (!ok) {
            throw new IllegalStateException("FAIL " + what + " —— " + why);
        }
    }

    /** 旧实现（V1 前）的扇区公式，仅用于对拍新实现。 */
    private static int oldSectorOf(double dx, double dz) {
        double a = Math.atan2(dz, dx);
        if (a < 0) {
            a += 2 * Math.PI;
        }
        int s = (int) (a / (2 * Math.PI) * OcclusionPlan.SECTORS);
        if (s >= OcclusionPlan.SECTORS) {
            s = 0;
        }
        return s;
    }
}

package com.lodview.core;

/**
 * 遮挡计划（P3-a，只统计、不改变绘制）。
 *
 * <p>思路：玩家周围的地形形成“地平线”——某个方向上的仰角上限。远处 tile 的最高点
 * 若低于这个上限，就说明它被近处地形挡住。它只依赖高度场，不需要深度回读，也不看
 * 树叶/建筑/洞穴（这些在 2.5D 列数据里本来就不存在）。
 *
 * <p>这里只做两件事：
 * <ol>
 *   <li>把一圈高度采样折成 {@link #SECTORS} 个扇区的最大仰角正切；</li>
 *   <li>给一个点（dx,dz,topY），判断它是否落在扇区地平线之下。</li>
 * </ol>
 * 是否据此剔除、以及剔除绘制还是加载，由调用方决定。
 */
public final class OcclusionPlan {

    /**
     * 水平方向切成多少个扇区。
     *
     * <p>16 个扇区时每个扇区张角 22.5°，一格近处山体会罩住 ±11°，横向误剔明显
     * （山脊旁边的谷口被当成山体）。64 个扇区张角 5.6°，横向误差降到可接受；
     * 扇区数只影响表的分辨率，不影响单次判定的成本。
     */
    public static final int SECTORS = 64;

    private OcclusionPlan() {
    }

    /**
     * 由方形高度采样网格计算 {@link #SECTORS} 个扇区的最大仰角正切。
     *
     * @param heights  n×n 的高度数组；{@code < -1000} 表示该点无数据（跳过）
     * @param n        网格边长
     * @param step     采样间距（方块）
     * @param worldX0  网格左上角的世界 X（heights[0] 对应的列）
     * @param worldZ0  网格左上角的世界 Z
     * @param playerX  玩家世界 X
     * @param playerZ  玩家世界 Z
     * @param eyeY     玩家眼高
     * @return 长度 {@link #SECTORS} 的数组，单位是 tan(仰角)；无样本的扇区为
     *         {@link Float#NEGATIVE_INFINITY}
     */
    public static float[] sectorTans(int[] heights, int n, int step,
                                     int worldX0, int worldZ0,
                                     double playerX, double playerZ, double eyeY) {
        final float[] out = new float[SECTORS];
        sectorTans(heights, n, step, worldX0, worldZ0, playerX, playerZ, eyeY, out);
        return out;
    }

    /**
     * 复用输出数组的版本（U9）：每 0.5 秒重建表时不再分配新的 {@code float[SECTORS]}。
     * {@code out} 长度必须为 {@link #SECTORS}；会被先填成 -inf 再写入。
     */
    public static void sectorTans(int[] heights, int n, int step,
                                  int worldX0, int worldZ0,
                                  double playerX, double playerZ, double eyeY,
                                  float[] out) {
        if (out == null || out.length != SECTORS) {
            throw new IllegalArgumentException("out must have length " + SECTORS);
        }
        java.util.Arrays.fill(out, Float.NEGATIVE_INFINITY);
        if (heights == null || n <= 0 || step <= 0) {
            return;
        }
        for (int iz = 0; iz < n; iz++) {
            for (int ix = 0; ix < n; ix++) {
                final int h = heights[iz * n + ix];
                if (h < -1000) {
                    continue;
                }
                final double wx = worldX0 + (double) ix * step + step * 0.5;
                final double wz = worldZ0 + (double) iz * step + step * 0.5;
                final double dx = wx - playerX;
                final double dz = wz - playerZ;
                final double dist = Math.sqrt(dx * dx + dz * dz);
                if (dist < 1.0e-3) {
                    continue;
                }
                final float tan = (float) ((h - eyeY) / dist);
                final int s = sectorOf(dx, dz);
                if (tan > out[s]) {
                    out[s] = tan;
                }
            }
        }
    }

    /** 把方向折成 0..SECTORS-1；0 号扇区朝 +X，绕 Y 轴逆时针递增（+Z=SECTORS/4、-X=SECTORS/2、-Z=3·SECTORS/4）。 */
    public static int sectorOf(double dx, double dz) {
        double a = Math.atan2(dz, dx); // -pi..pi
        if (a < 0) {
            a += 2 * Math.PI;
        }
        int s = (int) (a / (2 * Math.PI) * SECTORS);
        if (s >= SECTORS) {
            s = 0;
        }
        return s;
    }

    /**
     * 目标点是否被地平线挡住。
     *
     * @param tans    {@link #sectorTans} 的结果
     * @param dx     目标相对玩家的 X
     * @param dz     目标相对玩家的 Z
     * @param topY   目标最高点（方块）
     * @param eyeY   玩家眼高
     * @param margin 额外余量（正切）；建议 0.01 左右，避免贴着地平线闪烁
     * @return true 表示该点的最高点低于该方向的地平线
     */
    public static boolean blocked(float[] tans, double dx, double dz, double topY,
                                  double eyeY, double margin) {
        if (tans == null || tans.length != SECTORS) {
            return false;
        }
        final double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist < 1.0e-3) {
            return false;
        }
        final float tan = tans[sectorOf(dx, dz)];
        if (tan == Float.NEGATIVE_INFINITY) {
            return false;
        }
        final double target = (topY - eyeY) / dist;
        return target + margin < tan;
    }

    /**
     * tile 版判据（P3-b）：相机落在矩形内 / 最近点距离小于 minDist 时一律不判；
     * 否则要求**四个角全部**落在同一扇区的遮挡之下才剔（保守，宁可不剔）。
     *
     * <p>只用“最近角”在 L3 上不保守：L3 的 tile 是 64 格（角宽约 4.8°），而扇区只有 5.625°，
     * 近角被挡、远半截伸进相邻无遮挡扇区时整块仍会被剔掉，天际线出现缺口。
     * 四角全挡只多 3 次查表（blocked() 内部仍是常数时间）。
     */
    public static boolean blockedRect(float[] tans, int tileMinX, int tileMinZ, int tileBlocks,
                                      double camX, double camZ, double topY, double eyeY,
                                      double margin, double minDist) {
        if (tans == null || tans.length != SECTORS || tileBlocks <= 0) {
            return false;
        }
        final double nx = Math.max(tileMinX, Math.min(camX, tileMinX + tileBlocks));
        final double nz = Math.max(tileMinZ, Math.min(camZ, tileMinZ + tileBlocks));
        final double ndx = nx - camX;
        final double ndz = nz - camZ;
        if (ndx * ndx + ndz * ndz < minDist * minDist) {
            return false;
        }
        final double x0 = tileMinX - camX;
        final double x1 = tileMinX + tileBlocks - camX;
        final double z0 = tileMinZ - camZ;
        final double z1 = tileMinZ + tileBlocks - camZ;
        return blocked(tans, x0, z0, topY, eyeY, margin)
                && blocked(tans, x1, z0, topY, eyeY, margin)
                && blocked(tans, x0, z1, topY, eyeY, margin)
                && blocked(tans, x1, z1, topY, eyeY, margin);
    }
}

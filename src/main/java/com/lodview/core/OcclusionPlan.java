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

    /**
     * 四分之一圆内的扇区边界正切：tan(k·π/32)，k=0..8。
     * 用象限 + 斜率比较代替 atan2，边界值取固定 1.0（8 号边界=45°，避免 Math.tan 舍入把它算成
     * 0.9999999 或 1.0000001 导致等分方向落错扇区）。
     */
    private static final double[] TAN32 = new double[9];

    static {
        for (int k = 0; k <= 7; k++) {
            TAN32[k] = Math.tan(k * (Math.PI / 32.0));
        }
        TAN32[8] = 1.0;
    }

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

    /**
     * 把方向折成 0..SECTORS-1；0 号扇区朝 +X，绕 Y 轴逆时针递增（+Z=SECTORS/4、-X=SECTORS/2、-Z=3·SECTORS/4）。
     *
     * <p>V2：用象限 + 斜率比较代替 {@code Math.atan2}（绘制期每 tile 四角各调一次）。
     * 结果与旧 atan2 版在非边界方向逐点一致（OcclusionCheck 用 80 万+ 方向对拍）；
     * 轴对齐（dx/dz 为 0）和 45° 用显式分支锁死，避免浮点边界抖动。
     */
    public static int sectorOf(double dx, double dz) {
        if (dx == 0.0 && dz == 0.0) {
            return 0;
        }
        if (dx == 0.0) {
            return dz > 0.0 ? SECTORS / 4 : SECTORS * 3 / 4;
        }
        if (dz == 0.0) {
            return dx > 0.0 ? 0 : SECTORS / 2;
        }
        final double ax = Math.abs(dx);
        final double az = Math.abs(dz);
        final int quad;
        final int local;
        if ((dx > 0.0) == (dz > 0.0)) {
            quad = dx > 0.0 ? 0 : 2; // Q1 基 0 / Q3 基 32；象限内角 = atan(|dz|/|dx|)
            if (az <= ax) {
                local = localSectorLeq(az / ax);
            } else {
                local = 15 - localSectorLt(ax / az);
            }
        } else {
            quad = dz > 0.0 ? 1 : 3; // Q2 基 16 / Q4 基 48；象限内角 = atan(|dx|/|dz|)
            if (ax <= az) {
                local = localSectorLeq(ax / az);
            } else {
                local = 15 - localSectorLt(az / ax);
            }
        }
        int s = quad * 16 + local;
        if (s >= SECTORS) {
            s = 0;
        }
        return s;
    }

    /** 斜率 t∈[0,1] 对应的象限内扇区（0..8）。 */
    private static int localSectorLeq(double t) {
        int k = 0;
        while (k < 8 && t >= TAN32[k + 1]) {
            k++;
        }
        return k;
    }

    /** 斜率 t∈[0,1) 对应的扇区索引（0..7）：atan(t) 的扇区 floor。 */
    private static int localSectorLt(double t) {
        int k = 0;
        while (k < 7 && t >= TAN32[k + 1]) {
            k++;
        }
        return k;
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
     * tile 版判据（P3-b；C1 重写为“跨扇区保守”）：相机落在矩形内 / 最近点距离小于 minDist 时一律不判；
     * 否则取矩形水平覆盖的**全部扇区**（跨 0° 环绕、边界各多扩一个扇区），要求这些扇区都非 -inf，
     * 且它们的**最小值**严格大于 tile 顶面可取得的最大仰角 + margin，才判被挡。
     *
     * <p>旧实现只查四个角各自的扇区：角上的扇区被挡、角之间的谷口扇区没挡时也会整块剔掉，
     * 山脊旁的天际线出现缺口。这里改为覆盖全部中间扇区并取最小地平线，宁可少剔也不误剔。
     * tile 顶面最大仰角：{@code topY >= eyeY} 时在最近点取得，{@code topY < eyeY}（俯视）时在最远角
     * 取得；实现上取四角与最近点 tan 的最大值，覆盖两种情况。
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
        if ((x0 <= 0.0 && x1 >= 0.0 && z0 <= 0.0 && z1 >= 0.0)) {
            return false;   // 相机在矩形水平范围内：不判
        }
        // 顶面可取得的最大仰角 tan（覆盖俯视/仰视两种情况）
        double maxTileTan = Math.max(tanAt(x0, z0, topY, eyeY),
                Math.max(tanAt(x1, z0, topY, eyeY),
                        Math.max(tanAt(x0, z1, topY, eyeY), tanAt(x1, z1, topY, eyeY))));
        final double ndd = Math.sqrt(ndx * ndx + ndz * ndz);
        if (ndd > 1.0e-3) {
            maxTileTan = Math.max(maxTileTan, (topY - eyeY) / ndd);
        }
        // 矩形水平方向覆盖的角度区间（四个角的方位角，取包含它们的最短圆弧）
        final double[] angles = new double[4];
        angles[0] = angleOf(x0, z0);
        angles[1] = angleOf(x1, z0);
        angles[2] = angleOf(x0, z1);
        angles[3] = angleOf(x1, z1);
        java.util.Arrays.sort(angles);
        double largestGap = (angles[0] + Math.PI * 2.0) - angles[3];
        int gapAfter = 3;
        for (int i = 0; i < 3; i++) {
            final double g = angles[i + 1] - angles[i];
            if (g > largestGap) {
                largestGap = g;
                gapAfter = i;
            }
        }
        final double start = angles[(gapAfter + 1) % 4];
        double end = angles[gapAfter];
        if (end < start) {
            end += Math.PI * 2.0;
        }
        final double span = end - start;
        if (span >= Math.PI * 0.75) {
            return false;   // 矩形张角过大（几乎把相机围住）：保守不判
        }
        final double sectorWidth = (Math.PI * 2.0) / SECTORS;
        final int s0 = (int) Math.floor(start / sectorWidth) - 1;
        final int s1 = (int) Math.floor(end / sectorWidth) + 1;
        float minSectorTan = Float.POSITIVE_INFINITY;
        for (int s = s0; s <= s1; s++) {
            int k = s % SECTORS;
            if (k < 0) {
                k += SECTORS;
            }
            final float t = tans[k];
            if (t == Float.NEGATIVE_INFINITY) {
                return false;   // 任一覆盖扇区无样本：不剔
            }
            if (t < minSectorTan) {
                minSectorTan = t;
            }
        }
        return (double) minSectorTan > maxTileTan + margin;
    }

    private static double angleOf(double dx, double dz) {
        double a = Math.atan2(dz, dx);
        if (a < 0.0) {
            a += Math.PI * 2.0;
        }
        return a;
    }

    private static double tanAt(double dx, double dz, double topY, double eyeY) {
        final double dist = Math.sqrt(dx * dx + dz * dz);
        if (dist < 1.0e-3) {
            return Double.NEGATIVE_INFINITY;
        }
        return (topY - eyeY) / dist;
    }
}

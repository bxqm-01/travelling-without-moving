package com.lodview.render;

import org.joml.Matrix4f;

/**
 * P5e 保守径向视锥剔除：只依赖 view/projection 矩阵，纯数学，不碰 Minecraft / GL。
 *
 * <h2>为什么不用 {@code Frustum}</h2>
 * v2 用的是自建宽投影（far=12000），把 Minecraft 的 {@code Frustum} 和它组合历史上有过
 * “全剔”的记录。这里改用最稳的几何判据：相机前向 vs tile 中心方向的夹角。
 *
 * <h2>公式</h2>
 * <ul>
 *   <li>前向：{@code forward = normalize(-(view.m02, view.m12, view.m22))}。
 *       <b>注意不是 m20/m21/m22</b>：JOML 的 {@code m<col><row>} 命名下，第三行才是
 *       gluLookAt 的 {@code -forward}；第三列只是旋转矩阵的一列，不是前向。
 *       实测 {@code lookAt(+X)} 时 {@code -(m20,m21,m22)=(-1,0,0)}（反了），
 *       而 {@code -(m02,m12,m22)=(1,0,0)}（正确）。CullingCheck 用 lookAt(+X) 用例锁死这个符号。</li>
 *   <li>水平半视角：{@code halfX = atan(1/|proj.m00|)}（{@code proj.m00 = 1/(aspect*tan(fovY/2))}）。</li>
 *   <li>保守放大：{@code limit = min(85°, halfX*1.2 + 12°)}，只用水平半角。
 *       对同一个点，3D 夹角 ≥ 水平夹角，所以用水平界限判 3D 夹角只会多留、不会多剔。</li>
 *   <li>{@code dist > 8} 才剔（近处大 tile 即使中心在背后也可能有一角在画面里）。</li>
 *   <li>{@code cosA <= 0} 直接剔（背后）。</li>
 * </ul>
 *
 * <p>本类独立于 {@link GlRenderBackend} 是为了让 {@code scratch/CullingCheck} 能只带
 * JOML 就跑：GlRenderBackend 的静态初始化会拉 slf4j/Minecraft，验收命令的 classpath 里没有。
 */
public final class RadialCull {

    /** 回退开关：false = 一帧都不剔（恢复 P5d 行为），便于线上对照。 */
    public static boolean CULL_RADIAL = true;

    /** 半视角放大系数：20% 余量。 */
    private static final float HALF_ANGLE_SCALE = 1.2f;
    /** 再额外加 12°。 */
    private static final float HALF_ANGLE_PAD_DEG = 12.0f;
    /** 上限 85°：再大就只剔“几乎正后方”的 tile，避免侧后方误伤。 */
    private static final float MAX_HALF_ANGLE_DEG = 85.0f;
    /** 近处不剔（格）：tile 宽 32，中心 8 格外仍可能贴脸入画。 */
    private static final float MIN_CULL_DIST = 8.0f;
    private static final float DEG_TO_RAD = (float) (Math.PI / 180.0);
    private static final float EPS = 1.0e-6f;

    private RadialCull() {
    }

    /**
     * 该 tile 是否应被剔除。
     *
     * @param cx,cy,cz tile 中心（世界坐标）
     * @param view      modelview（世界 → 相机）
     * @param proj      projection（LOD 宽投影）
     * @param camX,camY,camZ 相机世界坐标
     * @return true = 跳过（明显在视野外）
     */
    public static boolean culls(float cx, float cy, float cz,
                                Matrix4f view, Matrix4f proj,
                                float camX, float camY, float camZ) {
        if (!CULL_RADIAL || view == null || proj == null) {
            return false;
        }
        final float dx = cx - camX;
        final float dy = cy - camY;
        final float dz = cz - camZ;
        final float distSq = dx * dx + dy * dy + dz * dz;
        if (distSq <= MIN_CULL_DIST * MIN_CULL_DIST) {
            return false; // dist <= 8：近处不剔
        }

        // 第 3 行 = -forward（gluLookAt 的第三行）；取负得世界前向。
        // 用 m20/m21/m22（第 3 列）是错的：lookAt(+X) 实测会得到 (-1,0,0)。
        float fx = -view.m02();
        float fy = -view.m12();
        float fz = -view.m22();
        final float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        if (fl <= EPS) {
            return false; // 矩阵退化：不剔
        }
        final float invDist = 1.0f / (float) Math.sqrt(distSq);
        final float cosA = (dx * fx + dy * fy + dz * fz) * invDist / fl;
        if (cosA <= 0.0f) {
            return true; // 背后（含正侧方）
        }

        final float m00 = proj.m00();
        if (Math.abs(m00) <= EPS) {
            return false; // 没有可用的水平投影：保守不剔
        }
        final float halfXDeg = (float) Math.toDegrees(Math.atan(1.0 / Math.abs(m00)));
        final float limitDeg = Math.min(MAX_HALF_ANGLE_DEG,
                halfXDeg * HALF_ANGLE_SCALE + HALF_ANGLE_PAD_DEG);
        final float cosLimit = (float) Math.cos(limitDeg * DEG_TO_RAD);
        return cosA < cosLimit;
    }
}

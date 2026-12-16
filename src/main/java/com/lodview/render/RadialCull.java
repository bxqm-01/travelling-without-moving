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
     * 一帧内不变的量：前向单位向量、相机位置、{@code cos(limit)}。
     *
     * <p>这些量此前在每个 tile 上重算（933 次/帧的 atan/cos/sqrt）。现在每帧建一次，
     * 逐 tile 只剩“方向点乘 + 比较”。
     */
    public static final class Frame {
        private final float camX;
        private final float camY;
        private final float camZ;
        private final float fx;
        private final float fy;
        private final float fz;
        private final float fl;
        private final float cosLimit;
        private final float sinLimit;
        private final boolean active;
        /** 投影矩阵是否给出可用的水平半角；false 时只按“背后”剔除。 */
        private final boolean hasLimit;

        private Frame(boolean active, float camX, float camY, float camZ,
                      float fx, float fy, float fz, float fl, float cosLimit, float sinLimit,
                      boolean hasLimit) {
            this.active = active;
            this.camX = camX;
            this.camY = camY;
            this.camZ = camZ;
            this.fx = fx;
            this.fy = fy;
            this.fz = fz;
            this.fl = fl;
            this.cosLimit = cosLimit;
            this.sinLimit = sinLimit;
            this.hasLimit = hasLimit;
        }
    }

    /** 每帧调用一次：把矩阵里与 tile 无关的量提出来。 */
    public static Frame frame(Matrix4f view, Matrix4f proj,
                              float camX, float camY, float camZ) {
        if (!CULL_RADIAL || view == null || proj == null) {
            return new Frame(false, camX, camY, camZ, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, 0.0f, false);
        }
        // 第 3 行 = -forward（gluLookAt 的第三行）；取负得世界前向。
        final float fx = -view.m02();
        final float fy = -view.m12();
        final float fz = -view.m22();
        final float fl = (float) Math.sqrt(fx * fx + fy * fy + fz * fz);
        final float m00 = proj.m00();
        if (Math.abs(m00) <= EPS) {
            // 没有可用的水平投影：仍保留“背后剔除”，只是不做角度判定（与原实现同序）。
            return new Frame(true, camX, camY, camZ, fx, fy, fz, fl, 0.0f, 0.0f, false);
        }
        final float halfXDeg = (float) Math.toDegrees(Math.atan(1.0 / Math.abs(m00)));
        final float limitDeg = Math.min(MAX_HALF_ANGLE_DEG,
                halfXDeg * HALF_ANGLE_SCALE + HALF_ANGLE_PAD_DEG);
        final float cosLimit = (float) Math.cos(limitDeg * DEG_TO_RAD);
        final float sinLimit = (float) Math.sin(limitDeg * DEG_TO_RAD);
        return new Frame(true, camX, camY, camZ, fx, fy, fz, fl, cosLimit, sinLimit, true);
    }

    /**
     * 该 tile 是否应被剔除（使用每帧预计算的 {@link Frame}）。
     *
     * <p>逐 tile 的算式与原实现逐字一致：{@code (dot * invDist) / fl}（不是 {@code * (1/fl)}，
     * 乘法与除法的 float 舍入不同，边界 tile 会翻转）。判断顺序也保持一致：
     * 先“背后”，再“没有水平投影就不剔”。
     *
     * @param cx,cy,cz tile 中心（世界坐标）
     * @return true = 跳过（明显在视野外）
     */
    public static boolean culls(Frame f, float cx, float cy, float cz) {
        if (f == null || !f.active) {
            return false;
        }
        final float dx = cx - f.camX;
        final float dy = cy - f.camY;
        final float dz = cz - f.camZ;
        final float distSq = dx * dx + dy * dy + dz * dz;
        if (distSq <= MIN_CULL_DIST * MIN_CULL_DIST) {
            return false; // dist <= 8：近处不剔
        }
        if (f.fl <= EPS) {
            return false; // 矩阵退化：不剔
        }
        final float invDist = 1.0f / (float) Math.sqrt(distSq);
        final float cosA = (dx * f.fx + dy * f.fy + dz * f.fz) * invDist / f.fl;
        if (cosA <= 0.0f) {
            return true; // 背后（含正侧方）
        }
        if (!f.hasLimit) {
            return false;
        }
        return cosA < f.cosLimit;
    }

    /**
     * V2：带垂直范围的保守版本（替代写死的 {@code TILE_PROBE_Y=80}）。
     *
     * <p>把 tile 的包围盒近似为球：水平半宽取方形的外接半径 {@code tileBlocks/√2}，
     * 垂直半高取 {@code (maxY-minY)/2}，球心在 tile 中心与垂直中点。球与视锥“背后/角度”
     * 严格比较：只有整个球都在锥外才剔；因此对任何高度的 tile 都不会因探针高度写死而误剔。
     *
     * @param minY,maxY 该 tile 网格的世界垂直范围（来自 {@link Mesh} 的包围）
     * @param tileBlocks 该层 tile 的边长（方块）
     */
    public static boolean cullsBox(Frame f, float cx, int minY, int maxY, float cz, int tileBlocks) {
        if (f == null || !f.active) {
            return false;
        }
        final float dx = cx - f.camX;
        final float dy = (minY + maxY) * 0.5f - f.camY;
        final float dz = cz - f.camZ;
        final float distSq = dx * dx + dy * dy + dz * dz;
        final float halfW = Math.max(1, tileBlocks) * 0.5f;
        final float halfH = Math.max(0, maxY - minY) * 0.5f;
        final float radius = (float) Math.sqrt(2.0f * halfW * halfW + halfH * halfH);
        if (distSq <= (MIN_CULL_DIST + radius) * (MIN_CULL_DIST + radius)) {
            return false;
        }
        if (f.fl <= EPS) {
            return false;
        }
        final float dist = (float) Math.sqrt(distSq);
        final float sinAlpha = Math.min(1.0f, radius / dist);
        final float cosA = (dx * f.fx + dy * f.fy + dz * f.fz) / dist / f.fl;
        if (!f.hasLimit) {
            // 没有水平投影可用：只剔整个球都在背后的情况（方向角 > 90°+α）。
            return cosA < -sinAlpha;
        }
        // cos(limit + α) = cosLimit·cosα − sinLimit·sinα；球心角 > limit+α 才剔。
        final float cosAlpha = (float) Math.sqrt(Math.max(0.0f, 1.0f - sinAlpha * sinAlpha));
        final float cosBound = f.cosLimit * cosAlpha - f.sinLimit * sinAlpha;
        return cosA < cosBound;
    }

    /**
     * 单点便捷入口（离线检查用）：语义与 {@link #culls(Frame, float, float, float)} 相同，
     * 只是每调用一次现算 Frame。热路径请改用 {@link #frame} + {@link #culls(Frame, ...)}。
     */
    public static boolean culls(float cx, float cy, float cz,
                                Matrix4f view, Matrix4f proj,
                                float camX, float camY, float camZ) {
        return culls(frame(view, proj, camX, camY, camZ), cx, cy, cz);
    }
}

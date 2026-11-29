import org.joml.Matrix4f;

/** 侧向剔除的保守性检查：屏幕内(FOV)的列，是否会被“只看 tile 中心”的圆锥剔掉。 */
public final class CullCheck2 {
    public static void main(String[] a) {
        float fovDeg = a.length > 0 ? Float.parseFloat(a[0]) : 70f;
        float aspect = 16f / 9f;
        Matrix4f proj = new Matrix4f().perspective((float) Math.toRadians(fovDeg), aspect, 0.05f, 12000f);
        float m00 = proj.m00();
        float halfX = (float) Math.toDegrees(Math.atan(1.0 / Math.abs(m00)));
        float limit = Math.min(85f, halfX * 1.2f + 12f);

        int[] dists = {64, 128, 200, 300, 512, 768};
        for (int d : dists) {
            double tileHalf = Math.toDegrees(Math.atan(22.63 / d));   // 32×32 tile 半对角
            int visibleCols = 0, culledVisible = 0, culledVisiblePadded = 0;
            // 在距离 d 的圆上、沿水平方向扫 ±110°
            for (int ang = -110; ang <= 110; ang++) {
                double rad = Math.toRadians(ang);
                float cx = (float) (d * -Math.sin(rad)); // 与 MC 前向约定一致
                float cz = (float) (d * Math.cos(rad));
                double ca = Math.cos(rad);
                boolean inScreen = Math.abs(ang) <= halfX;
                if (!inScreen) continue;
                visibleCols++;
                boolean culled = ca < Math.cos(Math.toRadians(limit));
                boolean culledPadded = ca < Math.cos(Math.toRadians(limit + tileHalf));
                if (culled) culledVisible++;
                if (culledPadded) culledVisiblePadded++;
            }
            System.out.printf("fov=%.0f d=%4d halfX=%.1f limit=%.1f tileHalf=%.1f  visible=%d culledVisible=%d culledPadded=%d%n",
                    fovDeg, d, halfX, limit, tileHalf, visibleCols, culledVisible, culledVisiblePadded);
        }
    }
}

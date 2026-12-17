import com.lodview.render.LodScreenBounds;
import org.joml.Matrix4f;

/**
 * V3a 纯逻辑检查：NDC 包围盒（含近平面裁剪）→ framebuffer 像素 scissor 矩形。
 * 不依赖 Minecraft，只依赖 build\classes + JOML。
 */
public final class ScreenRectCheck {

    private static int failed = 0;
    private static int total = 0;

    private static void ok(String name, boolean cond) {
        total++;
        if (!cond) {
            failed++;
            System.out.println("FAIL " + name);
        }
    }

    private static void near(String name, float got, float want) {
        ok(name + " (got=" + got + " want=" + want + ")", Math.abs(got - want) < 1e-4f);
    }

    private static void rectEq(String name, LodScreenBounds.Rect r, int x, int y, int w, int h) {
        ok(name + " rect=" + r,
                r != null && r.x() == x && r.y() == y && r.w() == w && r.h() == h);
    }

    public static void main(String[] args) {
        // 1) 正交投影 + 单位视图：x/y ±50 在 ±100 范围 ⇒ NDC ±0.5
        Matrix4f ortho = new Matrix4f().ortho(-100f, 100f, -100f, 100f, 0.1f, 1000f);
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-50, -50, -20, 50, 50, -10, ortho);
        ok("ortho any", LodScreenBounds.any());
        ok("ortho not full", !LodScreenBounds.full());
        near("ortho minX", LodScreenBounds.minX(), -0.5f);
        near("ortho maxX", LodScreenBounds.maxX(), 0.5f);
        near("ortho minY", LodScreenBounds.minY(), -0.5f);
        near("ortho maxY", LodScreenBounds.maxY(), 0.5f);
        rectEq("ortho pixels", LodScreenBounds.pixelRect(800, 600, 0), 200, 150, 400, 300);

        // 2) y 方向：NDC y=+1 是屏幕顶部，像素 y（左下原点）应更大，不翻
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-10, 10, -20, 10, 50, -10, ortho);
        near("y up minY", LodScreenBounds.minY(), 0.1f);
        near("y up maxY", LodScreenBounds.maxY(), 0.5f);
        rectEq("y up pixels", LodScreenBounds.pixelRect(800, 600, 0), 360, 330, 80, 120);

        // 3) 透视：完全在相机背后（z>0 ⇒ w=-z<=0）⇒ 不贡献任何屏幕范围
        Matrix4f persp = new Matrix4f().perspective((float) Math.toRadians(90), 1f, 0.1f, 100f);
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-1, -1, 1, 1, 1, 5, persp);
        ok("behind camera not any", !LodScreenBounds.any());
        ok("behind camera rect null", LodScreenBounds.pixelRect(800, 600, 0) == null);

        // 4) 透视：相机前方 z=-10..-5，x/y ±2；最近面 z=-5 处 w=5 ⇒ ndc ±2/5=±0.4（tan45=1）
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-2, -2, -10, 2, 2, -5, persp);
        ok("persp any", LodScreenBounds.any());
        near("persp minX", LodScreenBounds.minX(), -0.4f);
        near("persp maxX", LodScreenBounds.maxX(), 0.4f);

        // 5) 跨近平面：z -10..+1 的盒子只有部分在前方，应裁出有限范围而不是全屏
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-1, -1, -10, 1, 1, 1, persp);
        ok("near clip any", LodScreenBounds.any());
        ok("near clip not full", !LodScreenBounds.full());
        ok("near clip finite", Float.isFinite(LodScreenBounds.minX()) && Float.isFinite(LodScreenBounds.maxX())
                && Float.isFinite(LodScreenBounds.minY()) && Float.isFinite(LodScreenBounds.maxY()));
        ok("near clip covers center", LodScreenBounds.minX() <= 0.0f && LodScreenBounds.maxX() >= 0.0f);

        // 6) NaN / null 矩阵 ⇒ 退回全屏（宁可多算）
        LodScreenBounds.reset();
        Matrix4f bad = new Matrix4f();
        bad.m00(Float.NaN);
        LodScreenBounds.includeBox(-1, -1, -1, 1, 1, 1, bad);
        ok("nan full", LodScreenBounds.full());
        rectEq("nan rect", LodScreenBounds.pixelRect(800, 600, 2), 0, 0, 800, 600);

        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-1, -1, -1, 1, 1, 1, null);
        ok("null matrix full", LodScreenBounds.full());

        // 7) 两盒并集：像素矩形覆盖两者
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-90, -20, -20, -60, 20, -10, ortho);
        LodScreenBounds.includeBox(60, -10, -20, 90, 10, -10, ortho);
        near("union minX", LodScreenBounds.minX(), -0.9f);
        near("union maxX", LodScreenBounds.maxX(), 0.9f);
        LodScreenBounds.Rect u = LodScreenBounds.pixelRect(1000, 1000, 0);
        ok("union rect covers left", u != null && u.x() <= 50 && u.x() + u.w() >= 950);
        ok("union rect y tight", u != null && u.y() == 400 && u.y() + u.h() == 600);

        // 8) 完全在屏幕外（NDC > 1）⇒ null（跳过合成）
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(150, -10, -20, 250, 10, -10, ortho);
        ok("offscreen any", LodScreenBounds.any());
        ok("offscreen rect null", LodScreenBounds.pixelRect(800, 600, 0) == null);

        // 9) pad 扩边 + clamp 边界
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-100, -100, -20, 100, 100, -10, ortho);
        rectEq("full ndc pad", LodScreenBounds.pixelRect(800, 600, 5), 0, 0, 800, 600);
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(-50, -50, -20, 50, 50, -10, ortho);
        rectEq("pad 3", LodScreenBounds.pixelRect(800, 600, 3), 197, 147, 406, 306);

        // 10) 矩阵顺序：M = proj × view；相机在世界 (50,0,10) 看向 -Z，盒子世界 x 50..60、z -20..-10
        Matrix4f view = new Matrix4f().translate(-50f, 0f, -10f);
        Matrix4f vp = new Matrix4f(ortho).mul(view);
        LodScreenBounds.reset();
        LodScreenBounds.includeBox(50, -50, -20, 60, 50, -10, vp);
        // 相机空间 x=0..10、y=±50、z=-30..-20 ⇒ ndc x 0..0.1、y ±0.5
        near("vp order minX", LodScreenBounds.minX(), 0.0f);
        near("vp order maxX", LodScreenBounds.maxX(), 0.1f);
        near("vp order minY", LodScreenBounds.minY(), -0.5f);
        near("vp order maxY", LodScreenBounds.maxY(), 0.5f);

        // 11) 重置后状态清空
        LodScreenBounds.reset();
        ok("reset clears any", !LodScreenBounds.any());
        ok("reset clears full", !LodScreenBounds.full());
        ok("reset rect null", LodScreenBounds.pixelRect(800, 600, 0) == null);

        System.out.println("ScreenRectCheck: total=" + total + " failed=" + failed);
        if (failed != 0) {
            System.exit(1);
        }
    }
}

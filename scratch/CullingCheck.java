import java.util.ArrayList;
import java.util.List;

import com.lodview.render.RadialCull;

import org.joml.Matrix4f;

/**
 * P5e offline check for the conservative radial culling predicate.
 *
 * <p>The predicate lives in {@link RadialCull} (JOML-only) so that this check can run
 * with just build\classes + joml on the classpath. {@code GlRenderBackend} cannot be
 * used here directly: its static initializer needs slf4j/Minecraft, which is not on
 * the acceptance classpath.
 *
 * <pre>
 * javac -cp "build\classes;&lt;joml&gt;" -d scratch\out scratch\CullingCheck.java
 * java -cp "scratch\out;build\classes;&lt;joml&gt;" CullingCheck
 * </pre>
 *
 * <p>Exit 0 = all assertions pass; exit 1 = at least one FAIL line was printed.
 */
public final class CullingCheck {

    private static final float DEG = (float) (Math.PI / 180.0);

    private static int checks;
    private static final List<String> FAILURES = new ArrayList<>();

    public static void main(String[] args) {
        RadialCull.CULL_RADIAL = true;

        sectionFov70();
        sectionNear();
        sectionSwitch();
        sectionSignCalibration();
        sectionAspect();
        sectionCameraOffset();
        sectionBox();

        if (!FAILURES.isEmpty()) {
            for (String f : FAILURES) {
                System.out.println("FAIL: " + f);
            }
            System.out.println("CULLING CHECK: FAILED (" + FAILURES.size() + " of " + checks + " assertions)");
            System.exit(1);
        }
        System.out.println("CULLING CHECK: PASS (" + checks + " assertions)");
    }

    /** Camera at origin, forward (0,0,-1), vertical fov 70, aspect 1 -> limit ~54 deg. */
    private static void sectionFov70() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 1.0f, 0.05f, 20000f);
        Matrix4f view = new Matrix4f(); // identity: camera looks down -Z

        expect("fov70", "tile straight ahead (0,-100)", false, 0f, 0f, -100f, view, proj);
        expect("fov70", "tile straight behind (0,+100)", true, 0f, 0f, 100f, view, proj);
        expect("fov70", "tile side-back (100,+100)", true, 100f, 0f, 100f, view, proj);
        expect("fov70", "tile side-front 45deg (100,-100)", false, 100f, 0f, -100f, view, proj);
        // Margin: limit = 35*1.2 + 12 = 54 deg.
        expect("fov70", "tile at 50deg (within 54)", false,
                100f * (float) Math.tan(50f * DEG), 0f, -100f, view, proj);
        expect("fov70", "tile at 60deg (beyond 54)", true,
                100f * (float) Math.tan(60f * DEG), 0f, -100f, view, proj);
        System.out.println("ok fov70: front kept, back/side-back culled, 45/50 kept, 60 culled");
    }

    /** dist > 8 is required before culling; near tiles are always kept. */
    private static void sectionNear() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 1.0f, 0.05f, 20000f);
        Matrix4f view = new Matrix4f();

        expect("near", "behind at dist=5 kept", false, 0f, 0f, 5f, view, proj);
        expect("near", "behind at dist=7 kept", false, 0f, 0f, 7f, view, proj);
        expect("near", "behind at dist=8 kept (dist > 8 only)", false, 0f, 0f, 8f, view, proj);
        expect("near", "behind at dist=8.5 culled", true, 0f, 0f, 8.5f, view, proj);
        expect("near", "side at dist=3 kept", false, 3f, 0f, 0f, view, proj);
        System.out.println("ok near: dist<=8 kept, dist=8.5 behind culled");
    }

    /** CULL_RADIAL=false must disable every cull. */
    private static void sectionSwitch() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 1.0f, 0.05f, 20000f);
        Matrix4f view = new Matrix4f();
        boolean saved = RadialCull.CULL_RADIAL;
        try {
            RadialCull.CULL_RADIAL = false;
            expect("switch", "back tile kept when off", false, 0f, 0f, 100f, view, proj);
            expect("switch", "60deg tile kept when off", false,
                    100f * (float) Math.tan(60f * DEG), 0f, -100f, view, proj);
            expect("switch", "side-back kept when off", false, 100f, 0f, 100f, view, proj);
        } finally {
            RadialCull.CULL_RADIAL = saved;
        }
        require("switch", "CULL_RADIAL restored to true", RadialCull.CULL_RADIAL);
        System.out.println("ok switch: CULL_RADIAL=false keeps back/side-back/60deg tiles");
    }

    /**
     * Calibrate the forward sign with a real lookAt matrix: camera at origin looking +X.
     * With the wrong indices (m20/m21/m22) this flips and fails.
     */
    private static void sectionSignCalibration() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 1.0f, 0.05f, 20000f);
        Matrix4f view = new Matrix4f().lookAt(0f, 0f, 0f, 1f, 0f, 0f, 0f, 1f, 0f);

        expect("sign", "lookAt(+X): tile at +X kept", false, 100f, 0f, 0f, view, proj);
        expect("sign", "lookAt(+X): tile at -X culled", true, -100f, 0f, 0f, view, proj);
        expect("sign", "lookAt(+X): tile at +Z (90deg) culled", true, 0f, 0f, 100f, view, proj);
        expect("sign", "lookAt(+X): tile at 45deg front kept", false, 100f, 0f, -100f, view, proj);
        System.out.println("ok sign: lookAt(+X) forward = +X (m02/m12/m22), not m20/m21/m22");
    }

    /** halfX must come from proj.m00 (aspect-corrected), not m11. */
    private static void sectionAspect() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 16.0f / 9.0f, 0.05f, 20000f);
        Matrix4f view = new Matrix4f();
        // halfX = atan(16/9 * tan(35)) ~= 51.2deg -> limit ~= 73.5deg.
        expect("aspect", "16:9 tile at 60deg kept (limit ~73.5)", false,
                100f * (float) Math.tan(60f * DEG), 0f, -100f, view, proj);
        expect("aspect", "16:9 tile at 80deg culled", true,
                100f * (float) Math.tan(80f * DEG), 0f, -100f, view, proj);
        System.out.println("ok aspect: 16:9 limit ~73.5deg from m00 (60 kept, 80 culled)");
    }

    /** Camera not at the origin: d must be tile - camera. */
    private static void sectionCameraOffset() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 1.0f, 0.05f, 20000f);
        // World -> camera for a camera at (1000,70,-500) looking -Z: p_cam = p - cam.
        Matrix4f view = new Matrix4f().translate(-1000f, -70f, 500f);

        expectAt("camera", "tile 100 ahead in -Z kept", false, 1000f, 70f, -600f, view, proj,
                1000f, 70f, -500f);
        expectAt("camera", "tile 100 behind in +Z culled", true, 1000f, 70f, -400f, view, proj,
                1000f, 70f, -500f);
        expectAt("camera", "tile 100 side-front kept", false, 1100f, 70f, -600f, view, proj,
                1000f, 70f, -500f);
        System.out.println("ok camera: offset camera origin subtracted correctly");
    }

    /**
     * V2：cullsBox 用 Mesh 的垂直包围（球体）而不是写死探针高度 y=80。
     * 相机在 (0,300,-500) 平视：高空 256–320 的 tile 不能被“80 探针”误剔；远处背后仍要剔。
     */
    private static void sectionBox() {
        Matrix4f proj = new Matrix4f().perspective(70f * DEG, 1.0f, 0.05f, 20000f);
        Matrix4f view = new Matrix4f();
        final RadialCull.Frame f = RadialCull.frame(view, proj, 0f, 300f, 0f);
        // 正前方 300 格、高度 256..320：球心在视线水平上 → 必须保留
        require("box", "high tile ahead kept",
                !RadialCull.cullsBox(f, 0f, 256, 320, -300f, 32));
        // 正后方 300 格：整球在背后 → 必须剔除
        require("box", "behind tile culled",
                RadialCull.cullsBox(f, 0f, 60, 88, 300f, 32));
        // 斜后方 60° 处应被剔（限角 54° 以外）
        require("box", "side-back tile culled",
                RadialCull.cullsBox(f, 300f, 60, 88, 300f, 32));
        // 很近的 tile（球与相机距离 < MIN_CULL_DIST + r）不剔
        require("box", "near tile kept",
                !RadialCull.cullsBox(f, 0f, 290, 310, -20f, 32));
        System.out.println("ok box: vertical bounds respected (probe-y removed)");
    }

    // ------------------------------------------------------------------ helpers

    private static void expect(String test, String what, boolean wantCull,
                               float cx, float cy, float cz, Matrix4f view, Matrix4f proj) {
        expectAt(test, what, wantCull, cx, cy, cz, view, proj, 0f, 0f, 0f);
    }

    private static void expectAt(String test, String what, boolean wantCull,
                                 float cx, float cy, float cz, Matrix4f view, Matrix4f proj,
                                 float camX, float camY, float camZ) {
        boolean got = RadialCull.culls(cx, cy, cz, view, proj, camX, camY, camZ);
        checks++;
        if (got != wantCull) {
            FAILURES.add(test + ": " + what + " -> culls=" + got + " (want " + wantCull + ")");
        }
    }

    private static void require(String test, String what, boolean ok) {
        checks++;
        if (!ok) {
            FAILURES.add(test + ": " + what);
        }
    }
}

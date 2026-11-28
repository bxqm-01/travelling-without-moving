import net.minecraft.client.renderer.culling.Frustum;
import net.minecraft.world.phys.AABB;
import org.joml.Matrix4f;

public class FrustumTest {
    public static void main(String[] a) {
        float fov = (float) Math.toRadians(70);
        float aspect = 16f / 9f;
        Matrix4f wide = new Matrix4f().perspective(fov, aspect, 0.05f, 40000f);
        Matrix4f view = new Matrix4f(); // camera at origin, looking -Z
        Frustum f = new Frustum(wide, view);
        f.prepare(0, 0, 0);
        for (int d : new int[] {100, 500, 1000, 5000, 10000}) {
            AABB box = new AABB(-32, 0, -d - 32, 32, 64, -d + 32);
            System.out.println("dist " + d + " visible=" + f.isVisible(box));
        }
        // 相机在原点、看向 -Z；也试相机位置 prepare 非零
        Frustum f2 = new Frustum(wide, new Matrix4f());
        f2.prepare(1000, 64, 1000);
        AABB near = new AABB(968, 0, 968, 1032, 128, 1032);
        System.out.println("prepare(1000,64,1000) box at 1000 visible=" + f2.isVisible(near));
        Matrix4f base = new Matrix4f().perspective(fov, aspect, 0.05f, 512f);
        System.out.println("base m00=" + base.m00() + " m11=" + base.m11());
    }
}

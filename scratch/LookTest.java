import org.joml.*;
public class LookTest {
  public static void main(String[] a) {
    Matrix4f mv = new Matrix4f().lookAt(0f,0f,0f, 0f,0f,-100f, 0f,1f,0f);
    Matrix4f proj = new Matrix4f().perspective((float)java.lang.Math.toRadians(70), 16f/9f, 0.05f, 12000f);
    Vector4f p = new Vector4f(0,0,-100,1).mul(new Matrix4f(proj).mul(mv));
    System.out.println("mv="+mv);
    System.out.println("ndc="+(p.x/p.w)+","+(p.y/p.w)+","+(p.z/p.w)+" w="+p.w);
  }
}
import com.lodview.core.VertexLayout;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.Random;

/**
 * 12B 顶点编码的往返校验：x/z 局部格、y×20、rgb24、alpha 必须原值还原。
 * 运行：javac -proc:none -cp build\classes -d scratch scratch\VertexPackCheck.java
 *       java -cp "build\classes;scratch" VertexPackCheck
 */
public final class VertexPackCheck {

    public static void main(String[] args) {
        expect(VertexLayout.BYTES == 12, "vertex size must be 12");
        edge();
        random();
        System.out.println("VertexPackCheck PASS");
    }

    private static void edge() {
        check(0, 0.05f, 0, 0x000000, 0);
        check(1024, 320.0f, 1024, 0xFFFFFF, 255);
        check(-0, -64.0f, 0, 0x3F76E4, 0xF0); // y=-64，区块最低
        check(31, 63.95f, 31, 0x123456, 7);
    }

    private static void random() {
        Random r = new Random(7);
        for (int i = 0; i < 20000; i++) {
            int lx = r.nextInt(1025);
            int lz = r.nextInt(1025);
            int y20 = r.nextInt(6401) - 1280;     // -64.00 .. 320.00
            float y = y20 / 20f;
            int rgb = r.nextInt() & 0xFFFFFF;
            int alpha = r.nextInt(256);
            check(lx, y, lz, rgb, alpha);
        }
    }

    private static void check(int lx, float y, int lz, int rgb, int alpha) {
        ByteBuffer buf = ByteBuffer.allocate(VertexLayout.BYTES).order(ByteOrder.nativeOrder());
        VertexLayout.put(buf, lx, y, lz, rgb, alpha);
        expect(buf.position() == VertexLayout.BYTES, "write size " + buf.position());
        buf.flip();
        int gx = VertexLayout.x(buf);
        int gz = VertexLayout.z(buf);
        float gy = VertexLayout.y(buf);
        int grgb = VertexLayout.rgb(buf);
        int ga = VertexLayout.alpha(buf);
        expect(gx == lx, "x " + gx + " != " + lx);
        expect(gz == lz, "z " + gz + " != " + lz);
        expect(Math.abs(gy - y) < 1e-4f, "y " + gy + " != " + y);
        expect(grgb == rgb, "rgb " + Integer.toHexString(grgb) + " != " + Integer.toHexString(rgb));
        expect(ga == alpha, "alpha " + ga + " != " + alpha);
    }

    private static void expect(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }
}

import com.lodview.core.Column;

/** 列编码往返检查：正负高度、光照、颜色、bit24 标记。 */
public final class ColumnCheck {

    public static void main(String[] args) {
        check("neg height", -64, 0x5A, 0x123456);
        check("pos height", 319, 0x0F, 0xFFFFFF);
        check("emissive flag", 70, 0xF0, 0x112233 | (1 << 24));

        long a = Column.pack(70, 0xF0, 0x112233 | (1 << 24));
        long b = Column.pack(70, 0xF0, 0x112233);
        if ((a & 0xFFFFFF) != (b & 0xFFFFFF)) {
            throw new AssertionError("bit24 不该影响低 24 位颜色");
        }
        if (Column.rgb(a) != 0x112233) {
            throw new AssertionError("rgb 必须掩掉 bit24，实际 " + Integer.toHexString(Column.rgb(a)));
        }
        System.out.println("ColumnCheck PASS");
    }

    private static void check(String name, int y, int light, int rgb) {
        long c = Column.pack(y, light, rgb);
        if (Column.height(c) != y) {
            throw new AssertionError(name + " height " + Column.height(c) + " != " + y);
        }
        if (Column.light(c) != light) {
            throw new AssertionError(name + " light " + Column.light(c) + " != " + light);
        }
        int wantRgb = rgb & Column.RGB_MASK;
        if (Column.rgb(c) != wantRgb) {
            throw new AssertionError(name + " rgb " + Integer.toHexString(Column.rgb(c)) + " != " + Integer.toHexString(wantRgb));
        }
        System.out.println("ok " + name);
    }
}

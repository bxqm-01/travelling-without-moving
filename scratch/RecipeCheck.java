import com.lodview.core.Column;

/** 三路共用的列裁决：Column.build 的离线自检（不依赖游戏）。 */
public class RecipeCheck {
    static int fails;

    public static void main(String[] args) {
        long c = Column.build(64, 12, 15, 0x112233);
        expect(c != -1, "valid column");
        expect(Column.height(c) == 64, "height 64");
        expect(Column.light(c) == 0xCF, "light block=12 sky=15");
        expect(Column.rgb(c) == 0x112233, "rgb");

        long neg = Column.build(-64, 0, 15, 0x808080);
        expect(Column.height(neg) == -64, "negative height");

        long flag = Column.build(70, 0, 15, 0x01112233);
        expect(Column.rgb(flag) == 0x112233, "flag stripped from rgb view");
        expect(((flag >>> 24) & 1) == 1, "bit24 flag preserved");

        expect(Column.build(64, 0, 15, 0) == -1L, "rgb 0 => no data");

        // 光照上下界：block/sky 都被掩到 4 位
        long edge = Column.build(64, 15, 15, 0xFFFFFF);
        expect(Column.light(edge) == 0xFF, "light 15/15");

        System.out.println(fails == 0 ? "RecipeCheck PASS" : "RecipeCheck FAIL " + fails);
        if (fails != 0) System.exit(1);
    }

    static void expect(boolean ok, String what) {
        if (ok) {
            System.out.println("ok " + what);
        } else {
            System.out.println("FAIL " + what);
            fails++;
        }
    }
}

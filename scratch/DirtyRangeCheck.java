import com.lodview.core.TilePolicy;

/**
 * 1.5.41 修复的回归检查：L2 脏回调/缓存回灌只在 L2 范围内生效。
 *
 * <p>背景：GEN 生成区块到 64–72 区块远、region 读取到 2048 格（L4），这些回调都会通知 L2；
 * 不过滤会把远处 tile 写进 L2 store，而 U1 的增量淘汰只枚举穿过的边界环，抓不到事后写入，
 * 实测 rd=32 时 L2 tiles 涨到 12969（理论上限 2601）。
 */
public final class DirtyRangeCheck {

    public static void main(String[] args) {
        final int tb = 32;
        final int radius = 23;
        final int inner = 16;
        final long px = 16;
        final long pz = 16;

        // 1) 边界：半径 + 2 以内保留、以外拒绝
        ok(TilePolicy.l2DirtyRelevant(25, 0, 0, 0, radius, inner, tb, px, pz), "tx=25 在 radius+2 内");
        ok(!TilePolicy.l2DirtyRelevant(26, 0, 0, 0, radius, inner, tb, px, pz), "tx=26 在 radius+2 外");
        ok(TilePolicy.l2DirtyRelevant(-25, 0, 0, 0, radius, inner, tb, px, pz), "tx=-25 在 radius+2 内");
        ok(!TilePolicy.l2DirtyRelevant(-26, 0, 0, 0, radius, inner, tb, px, pz), "tx=-26 在 radius+2 外");
        ok(!TilePolicy.l2DirtyRelevant(0, 26, 0, 0, radius, inner, tb, px, pz), "tz=26 在 radius+2 外");

        // 2) 内圈：被原版完全覆盖的 tile 不值得重读/回灌
        ok(!TilePolicy.l2DirtyRelevant(0, 0, 0, 0, radius, inner, tb, px, pz), "中心 tile 被原版完全覆盖");
        ok(!TilePolicy.l2DirtyRelevant(3, 3, 0, 0, radius, inner, tb, px, pz), "内圈 tile(3,3) 被完全覆盖");
        ok(!TilePolicy.l2DirtyRelevant(-3, -3, 0, 0, radius, inner, tb, px, pz), "内圈 tile(-3,-3) 被完全覆盖");
        // tile(15,15) 外角 (512,512) 距玩家 (16,16) = 701 > 512，未被完全覆盖 ⇒ 保留
        ok(TilePolicy.l2DirtyRelevant(15, 15, 0, 0, radius, inner, tb, px, pz), "边界 tile(15,15) 只被部分覆盖");
        // 方形圈角：cheb=23 但距中心远，未被覆盖 ⇒ 保留
        ok(TilePolicy.l2DirtyRelevant(23, 23, 0, 0, radius, inner, tb, px, pz), "方形圈角 tile(23,23)");
        ok(TilePolicy.l2DirtyRelevant(-23, 23, 0, 0, radius, inner, tb, px, pz), "方形圈角 tile(-23,23)");

        // 3) 远处（L3/L4 的 GEN/region 回调）全部拒绝
        ok(!TilePolicy.l2DirtyRelevant(30, 0, 0, 0, radius, inner, tb, px, pz), "GEN 到 30 tile 远");
        ok(!TilePolicy.l2DirtyRelevant(48, 48, 0, 0, radius, inner, tb, px, pz), "region 到 48 tile 远");
        ok(!TilePolicy.l2DirtyRelevant(64, 0, 0, 0, radius, inner, tb, px, pz), "L4 半径 64 tile 远");

        // 4) 上限：rd=32 时相关 tile 数 ≤ (2*(radius+2)+1)^2 = 2601（旧实现无上限）
        int rel = 0;
        for (int tx = -60; tx <= 60; tx++) {
            for (int tz = -60; tz <= 60; tz++) {
                if (TilePolicy.l2DirtyRelevant(tx, tz, 0, 0, radius, inner, tb, px, pz)) {
                    rel++;
                }
            }
        }
        final int max = (2 * (radius + 2) + 1) * (2 * (radius + 2) + 1);
        ok(rel > 0 && rel <= max, "过滤后 tile 数 " + rel + " ≤ 上限 " + max);

        // 5) tile 映射：chunk 坐标 → L2 tile 坐标（floorDiv(cx*16, 32) == floorDiv(cx, 2)）
        for (int cx = -2000; cx <= 2000; cx += 7) {
            if (Math.floorDiv(cx * 16, 32) != Math.floorDiv(cx, 2)) {
                throw new AssertionError("chunk→tile 映射不一致 cx=" + cx);
            }
        }
        // 6) 中心随玩家移动：同一远处回调在新中心下被拒
        ok(!TilePolicy.l2DirtyRelevant(130, 130, 96, 96, radius, inner, tb, 96L * 32, 96L * 32), "移动后的远处仍被拒");
        ok(TilePolicy.l2DirtyRelevant(113, 113, 96, 96, radius, inner, tb, 96L * 32, 96L * 32), "新中心附近保留");

        System.out.println("DirtyRangeCheck PASS (rel=" + rel + " max=" + max + ")");
    }

    private static void ok(boolean cond, String msg) {
        if (!cond) {
            throw new AssertionError("FAIL: " + msg);
        }
    }
}

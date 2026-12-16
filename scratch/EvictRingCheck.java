import com.lodview.core.EvictRing;

import java.util.HashSet;
import java.util.Set;

/**
 * U1：淘汰环形枚举与“稳态增量淘汰 == 全表淘汰”的纯逻辑检查（不碰 GL）。
 */
public final class EvictRingCheck {

    public static void main(String[] args) {
        // 1) 单环：数量 = 8r（r>0），中心 1 格，无重复，Chebyshev 距离恰为 r。
        for (int r : new int[]{0, 1, 2, 5, 17, 26}) {
            final Set<Long> seen = new HashSet<>();
            final int[] count = {0};
            final int[] bad = {0};
            EvictRing.ring(100, -100, r, (tx, tz) -> {
                count[0]++;
                final int d = Math.max(Math.abs(tx - 100), Math.abs(tz + 100));
                if (d != Math.max(0, r)) {
                    bad[0]++;
                }
                if (!seen.add((((long) tx) << 32) ^ (tz & 0xffffffffL))) {
                    bad[0]++;
                }
            });
            final int expect = r <= 0 ? 1 : 8 * r;
            require(count[0] == expect, "ring " + r + " count=" + count[0] + " expect " + expect);
            require(bad[0] == 0, "ring " + r + " 有重复或距离不对: " + bad[0]);
        }

        // 2) 环带并集数量 = (2*to+1)^2 - (2*(from-1)+1)^2。
        final int from = 10;
        final int to = 12;
        final int[] n = {0};
        EvictRing.rings(0, 0, from, to, (tx, tz) -> n[0]++);
        final int expect = (2 * to + 1) * (2 * to + 1) - (2 * (from - 1) + 1) * (2 * (from - 1) + 1);
        require(n[0] == expect, "rings[10,12]=" + n[0] + " expect " + expect);

        // 空前缀：from > to 不产出。
        final int[] zero = {0};
        EvictRing.rings(0, 0, 5, 4, (tx, tz) -> zero[0]++);
        require(zero[0] == 0, "from>to 应无输出");

        // 3) L2 增量淘汰模拟：初始 tile 在半径 limit=26 的正方形内，中心走 300 步（每步 ≤3 tile）。
        //    每步只枚举新越界的环（与新中心 jump 对应），最后剩余必须恰等于“初始 ∩ 当前正方形”。
        final int limit = 26;
        final Set<Long> tiles = new HashSet<>();
        for (int tx = -limit; tx <= limit; tx++) {
            for (int tz = -limit; tz <= limit; tz++) {
                tiles.add(key(tx, tz));
            }
        }
        final Set<Long> initial = new HashSet<>(tiles);
        int cx = 0;
        int cz = 0;
        final int[] seeds = {1, -1, 2, 0, 3, -2, 1, 0, -1, 2};
        for (int step = 0; step < 300; step++) {
            final int ncx = cx + seeds[step % seeds.length];
            final int ncz = cz + seeds[(step * 7 + 3) % seeds.length];
            final int jump = Math.max(Math.abs(ncx - cx), Math.abs(ncz - cz));
            final int fx = ncx;
            final int fz = ncz;
            EvictRing.rings(ncx, ncz, limit + 1, limit + jump, (tx, tz) -> tiles.remove(key(tx, tz)));
            cx = ncx;
            cz = ncz;
            // 必须没有任何现存 tile 在当前正方形外。
            for (long k : tiles) {
                final int tx = (int) (k >> 32);
                final int tz = (int) k;
                require(Math.max(Math.abs(tx - fx), Math.abs(tz - fz)) <= limit,
                        "第 " + step + " 步仍有越界 tile (" + tx + "," + tz + ")");
            }
        }
        // 最后剩余必须 = 初始里落在当前 limit 方框内的那些（没有任何一个被误删）。
        int remaining = 0;
        for (long k : initial) {
            final int tx = (int) (k >> 32);
            final int tz = (int) k;
            final boolean inside = Math.max(Math.abs(tx - cx), Math.abs(tz - cz)) <= limit;
            if (inside != tiles.contains(k)) {
                require(false, "tile (" + tx + "," + tz + ") 误删或漏删 inside=" + inside);
            }
            if (inside) {
                remaining++;
            }
        }
        require(tiles.size() == remaining, "剩余数不等于箱内数");

        // 4) 外层环带模拟：初始 tile 在 skip=12 … radius=16 的带内（limit=radius+2=18），
        //    每步淘汰 far（>limit）或 covered（<skip）；剩余必须恰等于带内的初始 tile 交集，
        //    且候选来自两条新环（远环 [limit+1,limit+jump] 与内环 [skip-jump,skip-1]）。
        final int skip = 12;
        final int radius = 16;
        final int flimit = radius + 2;
        final Set<Long> band = new HashSet<>();
        for (int tx = -flimit; tx <= flimit; tx++) {
            for (int tz = -flimit; tz <= flimit; tz++) {
                final int d = Math.max(Math.abs(tx), Math.abs(tz));
                if (d >= skip && d <= radius) {
                    band.add(key(tx, tz));
                }
            }
        }
        final Set<Long> bandInitial = new HashSet<>(band);
        cx = 0;
        cz = 0;
        for (int step = 0; step < 200; step++) {
            final int ncx = cx + seeds[step % seeds.length];
            final int ncz = cz + seeds[(step * 5 + 1) % seeds.length];
            final int jump = Math.max(Math.abs(ncx - cx), Math.abs(ncz - cz));
            final int ax = ncx;
            final int az = ncz;
            final Set<Long> cand = new HashSet<>();
            EvictRing.rings(ncx, ncz, flimit + 1, flimit + jump, (tx, tz) -> cand.add(key(tx, tz)));
            EvictRing.rings(ncx, ncz, Math.max(0, skip - jump), skip - 1, (tx, tz) -> cand.add(key(tx, tz)));
            for (long k : cand) {
                if (!band.contains(k)) {
                    continue;
                }
                final int tx = (int) (k >> 32);
                final int tz = (int) k;
                final int d = Math.max(Math.abs(tx - ax), Math.abs(tz - az));
                if (d > flimit || d < skip) {
                    band.remove(k);
                }
            }
            cx = ncx;
            cz = ncz;
            for (long k : band) {
                final int tx = (int) (k >> 32);
                final int tz = (int) k;
                final int d = Math.max(Math.abs(tx - ax), Math.abs(tz - az));
                require(d >= skip && d <= flimit, "外层第 " + step + " 步仍有带外 tile d=" + d);
            }
        }
        for (long k : bandInitial) {
            final int tx = (int) (k >> 32);
            final int tz = (int) k;
            final int d = Math.max(Math.abs(tx - cx), Math.abs(tz - cz));
            final boolean inside = d >= skip && d <= flimit;
            require(inside == band.contains(k), "外层 tile (" + tx + "," + tz + ") 误删或漏删 d=" + d);
        }
        System.out.println("EVICT RING CHECK: PASS");
    }

    private static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xffffffffL);
    }

    private static void require(boolean ok, String msg) {
        if (!ok) {
            System.out.println("FAIL: " + msg);
            System.exit(1);
        }
    }

    private EvictRingCheck() {
    }
}

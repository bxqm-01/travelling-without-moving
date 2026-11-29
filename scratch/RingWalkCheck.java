import java.util.HashSet;
import java.util.Set;

import com.lodview.core.RingWalker;

/**
 * 环形遍历的离线检查：覆盖完整、不重复、环序不减。
 *
 * javac -cp build\classes -d scratch\out scratch\RingWalkCheck.java
 * java -cp "scratch\out;build\classes" RingWalkCheck
 */
public final class RingWalkCheck {

    public static void main(String[] args) {
        for (int max = 0; max <= 6; max++) {
            final RingWalker w = new RingWalker(max);
            final Set<Long> seen = new HashSet<>();
            final int[] p = new int[2];
            int lastRing = -1;
            int count = 0;
            while (w.next(p)) {
                final int ring = Math.max(Math.abs(p[0]), Math.abs(p[1]));
                if (ring < lastRing) {
                    throw new IllegalStateException("环序回退: " + ring + " < " + lastRing);
                }
                if (ring > max) {
                    throw new IllegalStateException("越界: " + p[0] + "," + p[1]);
                }
                lastRing = ring;
                if (!seen.add(((long) p[0] << 32) ^ (p[1] & 0xFFFFFFFFL))) {
                    throw new IllegalStateException("重复格子: " + p[0] + "," + p[1]);
                }
                count++;
            }
            final int expect = (2 * max + 1) * (2 * max + 1);
            if (count != expect) {
                throw new IllegalStateException("R=" + max + " 覆盖 " + count + " != " + expect);
            }
            System.out.println("R=" + max + " ok, tiles=" + count + ", lastRing=" + lastRing);
        }
        System.out.println("RING WALK CHECK: PASS");
    }
}

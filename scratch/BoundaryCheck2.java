import java.util.HashSet;
import java.util.Set;

public class BoundaryCheck2 {
    static final int TILE = 32;

    static boolean insideBlocks(int x, int z, int r) {
        long dx = x, dz = z;
        return dx * dx + dz * dz <= (long) r * r;
    }

    static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }

    public static void main(String[] a) {
        int rd = 32, startTiles = rd / 2, radius = startTiles + 1, edge = (radius + 1) * TILE;
        Set<Long> l2 = new HashSet<>();
        for (int tx = -20; tx <= 20; tx++) {
            for (int tz = -20; tz <= 20; tz++) {
                int x0 = tx * 32, z0 = tz * 32;
                int nx = Math.max(x0, Math.min(0, x0 + 31));
                int nz = Math.max(z0, Math.min(0, z0 + 31));
                long dx = nx, dz = nz;
                if (dx * dx + dz * dz <= (long) edge * edge) l2.add(key(tx, tz));
            }
        }
        int tile = 128;
        Set<Long> t2 = new HashSet<>();
        for (int tx = -9; tx <= 8; tx++) {
            for (int tz = -9; tz <= 8; tz++) {
                int cheb = Math.max(Math.abs(tx * tile + 64), Math.abs(tz * tile + 64));
                if (cheb - 64 < edge || cheb - 64 > 1024) continue;
                int x0 = tx * tile, z0 = tz * tile;
                long r2 = (long) edge * edge;
                boolean corners = (long) x0 * x0 + (long) z0 * z0 <= r2
                        && (long) (x0 + tile) * (x0 + tile) + (long) z0 * z0 <= r2
                        && (long) x0 * x0 + (long) (z0 + tile) * (z0 + tile) <= r2
                        && (long) (x0 + tile) * (x0 + tile) + (long) (z0 + tile) * (z0 + tile) <= r2;
                if (corners) continue;
                t2.add(key(tx, tz));
            }
        }
        System.out.println("edge=" + edge + " l2Tiles=" + l2.size() + " t2Tiles=" + t2.size());
        int shown = 0;
        long miss = 0;
        for (int x = -1024; x <= 1024; x++) {
            for (int z = -1024; z <= 1024; z++) {
                long d2 = (long) x * x + (long) z * z;
                if (d2 > (long) 1024 * 1024) continue;
                boolean in = insideBlocks(x, z, edge);
                boolean cov = in ? l2.contains(key(Math.floorDiv(x, 32), Math.floorDiv(z, 32)))
                                 : t2.contains(key(Math.floorDiv(x, tile), Math.floorDiv(z, tile)));
                if (!cov) {
                    miss++;
                    if (shown++ < 10) System.out.println("miss x=" + x + " z=" + z + " d=" + (int) Math.sqrt(d2) + " in=" + in);
                }
            }
        }
        System.out.println("uncovered=" + miss);
    }
}

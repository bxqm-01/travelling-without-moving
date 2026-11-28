import java.util.HashSet;
import java.util.Set;

/** 鐢ㄤ笌娓告垙涓浉鍚岀殑鍒ゆ嵁锛岀绾挎鏌?L2 鍦嗕笌 T2 鏂逛箣闂存槸鍚﹁繕鏈夆€滆皝閮戒笉鐢烩€濈殑鍒椼€?*/
public class BoundaryCheck {
    static final int TILE = 32;

    static boolean l2Touches(int tx, int tz, int px, int pz, int r) {
        int x0 = tx * TILE, z0 = tz * TILE;
        int nx = Math.max(x0, Math.min(px, x0 + TILE - 1));
        int nz = Math.max(z0, Math.min(pz, z0 + TILE - 1));
        long dx = nx - px, dz = nz - pz;
        return dx * dx + dz * dz <= (long) r * r;
    }

    static boolean insideBlocks(int x, int z, int px, int pz, int r) {
        long dx = x - px, dz = z - pz;
        return dx * dx + dz * dz <= (long) r * r;
    }

    static boolean corner(int x, int z, int px, int pz, long r2) {
        long dx = x - px, dz = z - pz;
        return dx * dx + dz * dz <= r2;
    }

    static boolean cornersInside(int x0, int z0, int size, int px, int pz, int r) {
        long r2 = (long) r * r;
        return corner(x0, z0, px, pz, r2) && corner(x0 + size, z0, px, pz, r2)
                && corner(x0, z0 + size, px, pz, r2) && corner(x0 + size, z0 + size, px, pz, r2);
    }

    public static void main(String[] args) {
        for (int rd : new int[] { 8, 12, 32 }) {
            int startTiles = Math.max(1, rd / 2);
            int radius = startTiles + 1;
            int edge = (radius + 1) * TILE;
            int span = radius + 2;
            Set<Long> l2 = new HashSet<>();
            for (int tx = -span; tx <= span; tx++) {
                for (int tz = -span; tz <= span; tz++) {
                    if (l2Touches(tx, tz, 0, 0, edge)) {
                        l2.add(key(tx, tz));
                    }
                }
            }
            int tile = 128;
            Set<Long> t2 = new HashSet<>();
            for (int tx = -12; tx <= 12; tx++) {
                for (int tz = -12; tz <= 12; tz++) {
                    int cheb = Math.max(Math.abs(tx * tile + 64), Math.abs(tz * tile + 64));
                    if (cheb - tile / 2 < edge) continue;
                    if (cheb - tile / 2 > 1024) continue;
                    if (cornersInside(tx * tile, tz * tile, tile, 0, 0, edge)) continue;
                    t2.add(key(tx, tz));
                }
            }
            long miss = 0, checked = 0;
            for (int x = -1024; x <= 1024; x++) {
                for (int z = -1024; z <= 1024; z++) {
                    long d2 = (long) x * x + (long) z * z;
                    if (d2 > (long) 1024 * 1024) continue;
                    checked++;
                    boolean in = insideBlocks(x, z, 0, 0, edge);
                    boolean cov;
                    if (in) {
                        cov = l2.contains(key(Math.floorDiv(x, TILE), Math.floorDiv(z, TILE)));
                    } else {
                        cov = t2.contains(key(Math.floorDiv(x, tile), Math.floorDiv(z, tile)))
                                && !insideBlocks(x, z, 0, 0, edge);
                    }
                    if (!cov) { if (miss < 8) System.out.println("  miss x="+x+" z="+z+" d="+(int)Math.sqrt(d2)+" in="+in); miss++; }
                }
            }
            System.out.println("RD=" + rd + " edge=" + edge + " l2Tiles=" + l2.size()
                    + " t2Tiles=" + t2.size() + " checked=" + checked + " uncovered=" + miss);
        }
    }

    static long key(int tx, int tz) {
        return ((long) tx << 32) ^ (tz & 0xFFFFFFFFL);
    }
}


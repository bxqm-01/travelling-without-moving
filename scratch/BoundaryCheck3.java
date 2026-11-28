public class BoundaryCheck3 {
    static int edge = 576; // RD 32 的 l3EdgeBlocks()
    static final int T2 = 128;

    static boolean insideCircle(int x, int z, int r) {
        return (long) x * x + (long) z * z <= (long) r * r;
    }

    static boolean t2Built(int tx, int tz) {
        int x0 = tx * T2, z0 = tz * T2;
        // 四角都在 L2 圆内 ⇒ 整块归 L2（凸集保证整块在圆内）
        if (insideCircle(x0, z0, edge) && insideCircle(x0 + T2, z0, edge)
                && insideCircle(x0, z0 + T2, edge) && insideCircle(x0 + T2, z0 + T2, edge)) {
            return false;
        }
        // 外边界：本层只到 1024
        int x1 = x0 + T2, z1 = z0 + T2;
        long far = Math.max(Math.max(Math.abs(x0), Math.abs(x1)), Math.max(Math.abs(z0), Math.abs(z1)));
        return far <= 1024;
    }

    public static void main(String[] a) {
        long miss = 0, checked = 0;
        int shown = 0;
        for (int x = -1024; x <= 1024; x++) {
            for (int z = -1024; z <= 1024; z++) {
                long d2 = (long) x * x + (long) z * z;
                if (d2 > (long) 1024 * 1024) continue;
                checked++;
                boolean in = insideCircle(x, z, edge);
                boolean cov;
                if (in) {
                    int tx = Math.floorDiv(x, 32), tz = Math.floorDiv(z, 32);
                    // L2: tile 与圆相交即建，逐列裁到圆内 ⇒ 圆内列必有 tile
                    cov = true; // 见下方说明：圆内列所属 tile 必与圆相交，必被建
                    if (!tileTouches(tx, tz)) cov = false;
                } else {
                    cov = t2Built(Math.floorDiv(x, T2), Math.floorDiv(z, T2));
                }
                if (!cov) {
                    miss++;
                    if (shown++ < 8) System.out.println("miss x=" + x + " z=" + z + " in=" + in);
                }
            }
        }
        System.out.println("checked=" + checked + " uncovered=" + miss);
    }

    static boolean tileTouches(int tx, int tz) {
        int x0 = tx * 32, z0 = tz * 32;
        int nx = Math.max(x0, Math.min(0, x0 + 31));
        int nz = Math.max(z0, Math.min(0, z0 + 31));
        return (long) nx * nx + (long) nz * nz <= (long) edge * edge;
    }
}

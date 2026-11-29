/** V1 专项：内圈整 tile 让位后，是否存在“原版也不覆盖”的列（双弃）。 */
public final class CoverageCheck {
    static final int TILE = 32;

    public static void main(String[] a) {
        int rd = a.length > 0 ? Integer.parseInt(a[0]) : 12;
        int R = Math.min(24, Math.max(2, rd) + 2);
        int inner = Math.max(1, rd / 2);
        int rdBlocks = rd * 16;
        int ctx = 0, ctz = 0;

        long skippedTiles = 0, badTiles = 0, badCols = 0;
        String example = null;
        for (int dtz = -R; dtz <= R; dtz++) {
            for (int dtx = -R; dtx <= R; dtx++) {
                int m = Math.max(Math.abs(dtx), Math.abs(dtz));
                boolean skipped;
                if (m < inner) skipped = true;
                else {
                    double dx = (double) dtx * TILE, dz = (double) dtz * TILE;
                    skipped = dx * dx + dz * dz < (double) rdBlocks * rdBlocks;
                }
                if (!skipped) continue;
                skippedTiles++;
                // tile 的 32×32 列里，有多少落在原版方形覆盖之外
                int x0 = (ctx + dtx) * TILE, z0 = (ctz + dtz) * TILE;
                int outside = 0;
                for (int x = x0; x < x0 + TILE; x++) {
                    for (int z = z0; z < z0 + TILE; z++) {
                        if (Math.abs(x) >= rdBlocks || Math.abs(z) >= rdBlocks) outside++;
                    }
                }
                if (outside > 0) {
                    badTiles++;
                    badCols += outside;
                    if (example == null) example = "tile " + (ctx + dtx) + "," + (ctz + dtz)
                            + " cheb=" + m + " outsideCols=" + outside;
                }
            }
        }
        System.out.printf("rd=%d rdBlocks=%d R=%d inner=%d%n", rd, rdBlocks, R, inner);
        System.out.printf("skippedTiles=%d badTiles=%d badCols=%d%n", skippedTiles, badTiles, badCols);
        if (example != null) System.out.println("example: " + example);

        // 修复口径：仅当 tile 四角全部在方形内才让位
        long skipped2 = 0, bad2 = 0;
        for (int dtz = -R; dtz <= R; dtz++) {
            for (int dtx = -R; dtx <= R; dtx++) {
                int x0 = dtx * TILE, z0 = dtz * TILE;
                boolean fully = Math.abs(x0) >= rdBlocks - TILE && Math.abs(x0 + TILE - 1) < rdBlocks
                        && Math.abs(z0) >= 0 && false; // placeholder, replaced below
                fully = (x0 >= -rdBlocks && x0 + TILE - 1 < rdBlocks
                        && z0 >= -rdBlocks && z0 + TILE - 1 < rdBlocks);
                if (!fully) continue;
                skipped2++;
                for (int x = x0; x < x0 + TILE; x++)
                    for (int z = z0; z < z0 + TILE; z++)
                        if (Math.abs(x) >= rdBlocks || Math.abs(z) >= rdBlocks) bad2++;
            }
        }
        System.out.printf("square-fully rule: skippedTiles=%d badCols=%d%n", skipped2, bad2);
    }
}

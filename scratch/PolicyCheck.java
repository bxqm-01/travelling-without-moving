import com.lodview.core.TilePolicy;

/** 覆盖/让位判定的等价性检查：新实现必须与旧内联公式逐点一致。 */
public final class PolicyCheck {

    public static void main(String[] args) {
        int checks = 0;

        // 1) withinInner == 旧公式 max(|dx|,|dz|) <= inner-1
        for (int inner = 1; inner <= 16; inner++) {
            for (int dx = -20; dx <= 20; dx++) {
                for (int dz = -20; dz <= 20; dz++) {
                    boolean old = Math.max(Math.abs(dx), Math.abs(dz)) <= inner - 1;
                    boolean neu = TilePolicy.withinInner(dx, dz, inner);
                    if (old != neu) {
                        throw new AssertionError("withinInner mismatch inner=" + inner + " d=(" + dx + "," + dz + ")");
                    }
                    checks++;
                }
            }
        }

        // 2) coveredByVanilla == 旧内联（int 中心、int 半径）
        for (int tileBlocks : new int[]{16, 32, 64}) {
            for (int inner = 1; inner <= 8; inner++) {
                for (int px = -300; px <= 300; px += 37) {
                    for (int pz = -300; pz <= 300; pz += 37) {
                        for (int tx = -8; tx <= 8; tx++) {
                            for (int tz = -8; tz <= 8; tz++) {
                                int cx = tx * tileBlocks + tileBlocks / 2;
                                int cz = tz * tileBlocks + tileBlocks / 2;
                                long ddx = cx - px;
                                long ddz = cz - pz;
                                boolean old = ddx * ddx + ddz * ddz
                                        < (long) inner * tileBlocks * inner * tileBlocks;
                                boolean neu = TilePolicy.coveredByVanilla(tx, tz, tileBlocks, inner, px, pz);
                                if (old != neu) {
                                    throw new AssertionError("covered mismatch tb=" + tileBlocks + " inner=" + inner
                                            + " p=(" + px + "," + pz + ") t=(" + tx + "," + tz + ")");
                                }
                                checks++;
                            }
                        }
                    }
                }
            }
        }

        // 3) 边界：inner=0 一律不覆盖
        if (TilePolicy.coveredByVanilla(0, 0, 32, 0, 0, 0)) {
            throw new AssertionError("inner=0 should not cover");
        }

        System.out.println("POLICY CHECK: checks=" + checks);
        System.out.println("POLICY CHECK: PASS");
    }
}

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

        // 4) coveredByVanillaFully 必须比中心判据更保守：fully => center，且存在“中心在圆内、四角不全在圆内”的边界 tile
        int strict = 0;
        for (int tileBlocks : new int[]{32, 64}) {
            for (int inner = 1; inner <= 8; inner++) {
                for (int px = -90; px <= 90; px += 7) {
                    for (int pz = -90; pz <= 90; pz += 7) {
                        for (int tx = -8; tx <= 8; tx++) {
                            for (int tz = -8; tz <= 8; tz++) {
                                boolean center = TilePolicy.coveredByVanilla(tx, tz, tileBlocks, inner, px, pz);
                                boolean fully = TilePolicy.coveredByVanillaFully(tx, tz, tileBlocks, inner, px, pz);
                                if (fully && !center) {
                                    throw new AssertionError("fully must imply center: tb=" + tileBlocks
                                            + " inner=" + inner + " p=(" + px + "," + pz + ") t=(" + tx + "," + tz + ")");
                                }
                                if (center && !fully) {
                                    strict++;
                                }
                                checks++;
                            }
                        }
                    }
                }
            }
        }
        if (strict == 0) {
            throw new AssertionError("fully should reject some center-covered boundary tiles");
        }
        System.out.println("POLICY CHECK: boundary-tiles-kept-by-fully=" + strict);
        // 3) 边界：inner=0 一律不覆盖
        if (TilePolicy.coveredByVanilla(0, 0, 32, 0, 0, 0)) {
            throw new AssertionError("inner=0 should not cover");
        }

        System.out.println("POLICY CHECK: checks=" + checks);
        System.out.println("POLICY CHECK: PASS");
    }
}

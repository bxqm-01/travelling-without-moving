package com.lodview.core;

/**
 * 覆盖/让位判定的唯一实现。
 *
 * <p>以前这三条判据分别内联在 {@code LodRuntime}（内圈挖空、淘汰）与 {@code OuterLayer}
 * （被 L2 覆盖），各自用方形/圆形/带 ±1 缓冲的不同写法，改一处就会和另一处对不上。
 * 这里只放纯函数，参数全部显式传入，离线可测（见 {@code scratch/PolicyCheck}）。
 *
 * <p>不变量：
 * <ul>
 *   <li>“是否被原版画到”用<b>圆形</b>（欧氏距离）：方形会在圆-方之间留下既被我们挖空、
 *       又不在原版渲染范围内的三角空带；</li>
 *   <li>“是否落在内层覆盖范围”用<b>Chebyshev</b>（方形），与 tile 的方块范围对齐；</li>
 *   <li>所有半径都以 tile 为单位，乘 {@code tileBlocks} 才是方块距离。</li>
 * </ul>
 */
public final class TilePolicy {

    private TilePolicy() {
    }

    /**
     * 该 tile 是否已被原版自己画到（因此 LOD 不必再画、数据也可以直接删）。
     *
     * <p>判据是 tile <b>中心</b>到玩家的欧氏距离 &lt; {@code innerTiles * tileBlocks}；
     * 用 {@code long} 乘法避免大坐标溢出。
     */
    public static boolean coveredByVanilla(int tx, int tz, int tileBlocks, int innerTiles, long px, long pz) {
        if (innerTiles <= 0) {
            return false;
        }
        final long cx = (long) tx * tileBlocks + tileBlocks / 2L;
        final long cz = (long) tz * tileBlocks + tileBlocks / 2L;
        final long dx = cx - px;
        final long dz = cz - pz;
        final long r = (long) innerTiles * tileBlocks;
        return dx * dx + dz * dz < r * r;
    }

    /** 该 tile 是否落在以内层 tile 中心为基准的方形（Chebyshev）范围内。 */
    public static boolean withinInner(int dx, int dz, int innerTiles) {
        return Math.max(Math.abs(dx), Math.abs(dz)) < innerTiles;
    }

    /**
     * 更保守的“被原版画到”：tile <b>四角全部</b>落在圆内才算。
     *
     * <p>只判中心会把“中心在圆内、外侧一角伸到圆外”的边界 tile 也删掉——那一条伸出去的部分
     * 原版不画，于是玩家在新位置看到的第一个画面就是沿边界的小三角/小楔形缺口，等
     * region/GEN 把这块重新填上才消失。四角判据宁可多留一圈 tile（与原版重叠，同高不显），
     * 也不留洞。
     */
    public static boolean coveredByVanillaFully(int tx, int tz, int tileBlocks, int innerTiles, long px, long pz) {
        if (innerTiles <= 0) {
            return false;
        }
        final long r = (long) innerTiles * tileBlocks;
        final long r2 = r * r;
        final long minX = (long) tx * tileBlocks;
        final long minZ = (long) tz * tileBlocks;
        final long maxX = minX + tileBlocks;
        final long maxZ = minZ + tileBlocks;
        return cornerInside(minX, minZ, px, pz, r2)
                && cornerInside(maxX, minZ, px, pz, r2)
                && cornerInside(minX, maxZ, px, pz, r2)
                && cornerInside(maxX, maxZ, px, pz, r2);
    }

    private static boolean cornerInside(long x, long z, long px, long pz, long r2) {
        final long dx = x - px;
        final long dz = z - pz;
        return dx * dx + dz * dz < r2;
    }

    /** 同 {@link #withinInner}，但入参是绝对 tile 坐标。 */
    public static boolean withinInner(int tx, int tz, int ctx, int ctz, int innerTiles) {
        return withinInner(tx - ctx, tz - ctz, innerTiles);
    }

    /**
     * L2 脏队列/缓存回灌是否值得处理这个 tile。
     *
     * <p>GEN 生成区块到 64–72 区块远、region 读取到 2048 格（L4），这些回调都会通知 L2；
     * 以前 {@code chunkLoaded} 无条件入队、{@code drainDirtyTiles} 无范围过滤，把远处
     * tile 也写进 L2 store。U1 的增量淘汰只枚举"移动穿过的边界环"，抓不到事后在半径外
     * 写入的 tile ⇒ L2 store 的 tile 数无限增长（1.5.40 实测 rd=32 涨到 12969）。
     * 这里统一过滤：半径 +2 以内、且没被原版完全覆盖才值得重读/回灌。
     */
    public static boolean l2DirtyRelevant(int tx, int tz, int ctx, int ctz, int radiusTiles,
                                          int innerTiles, int tileBlocks, long px, long pz) {
        if (Math.max(Math.abs(tx - ctx), Math.abs(tz - ctz)) > radiusTiles + 2) {
            return false;
        }
        return !coveredByVanillaFully(tx, tz, tileBlocks, innerTiles, px, pz);
    }

    /**
     * 外层（L3 起）的写入域：方形环带，Chebyshev 距离在 [skipTiles, radiusTiles] 之内。
     *
     * <p>外层所有写入入口（脏回灌、方块变化、缓存回灌、填充、构建、对账）都必须用这
     * 一条判据；1.5.45 及之前有的地方用圆、有的地方只判下界，导致角落 tile 反复被填
     * 又按方形淘汰。
     */
    public static boolean outerWriteDomain(int tx, int tz, int ctx, int ctz,
                                           int radiusTiles, int skipTiles) {
        final int cheb = Math.max(Math.abs(tx - ctx), Math.abs(tz - ctz));
        return cheb >= skipTiles && cheb <= radiusTiles;
    }

    /**
     * 外层的淘汰域：超出外侧 +2，或落进内圈 skipTiles 之内（被下一层/原版覆盖）。
     * 与 {@link #outerWriteDomain} 共用同一把切比雪夫尺子，避免圆/方交界处抖振。
     */
    public static boolean outerEvictDomain(int tx, int tz, int ctx, int ctz,
                                           int radiusTiles, int skipTiles) {
        final int cheb = Math.max(Math.abs(tx - ctx), Math.abs(tz - ctz));
        return cheb > radiusTiles + 2 || cheb < skipTiles;
    }
}

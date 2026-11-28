package com.lodview.client;

import net.minecraft.client.Minecraft;
import net.minecraft.util.Mth;
import net.minecraft.world.level.chunk.ChunkSource;
import net.minecraft.world.level.chunk.EmptyLevelChunk;
import net.minecraft.world.level.chunk.LevelChunk;

/**
 * 所有 LOD 边界判据的唯一实现（0.4.0 S2）。
 *
 * <p>旧代码把同类判断散在 LodRenderer、FarTiers、Boundary 三处，改一处漏一处。
 * 这里集中三件事：
 * <ul>
 *   <li>L2 的圆形外边界（768 格，历史教训：方形判定会画成“方框套方框”）；</li>
 *   <li>原版是否真的覆盖了某块 32 格 tile（真实区块 + 视距）；</li>
 *   <li>更大 tile（128/256/1024）与内层共享的世界对齐方形。</li>
 * </ul>
 */
public final class LodLayout {
    public static final int TILE = 32;
    public static final int L2_RADIUS_BLOCKS = 768;

    private LodLayout() {
    }

    /** L2 圆形外边界：tile 中心到玩家 ≤ radiusBlocks 格。 */
    public static boolean insideL2(int tx, int tz, int px, int pz, int radiusBlocks) {
        long dx = (long) tx * TILE + TILE / 2 - px;
        long dz = (long) tz * TILE + TILE / 2 - pz;
        return dx * dx + dz * dz <= (long) radiusBlocks * radiusBlocks;
    }

    /** 整块矩形（4 个角）是否都落在 L2 圆内——T2 的内边界用它，避免圆-方之间留下三角空。 */
    public static boolean insideL2Circle(int x0, int z0, int size, int px, int pz, int radiusBlocks) {
        long r2 = (long) radiusBlocks * radiusBlocks;
        return cornerInside(x0, z0, px, pz, r2)
                && cornerInside(x0 + size, z0, px, pz, r2)
                && cornerInside(x0, z0 + size, px, pz, r2)
                && cornerInside(x0 + size, z0 + size, px, pz, r2);
    }

    private static boolean cornerInside(int x, int z, int px, int pz, long r2) {
        long dx = x - px;
        long dz = z - pz;
        return dx * dx + dz * dz <= r2;
    }

    /** 单列是否落在 L2 圆内（FarTiers 逐格跳过，避免与 L2 重复几何 z-fight）。 */
    public static boolean insideL2Blocks(int x, int z, int px, int pz, int radiusBlocks) {
        long dx = x - px;
        long dz = z - pz;
        return dx * dx + dz * dz <= (long) radiusBlocks * radiusBlocks;
    }

    /**
     * tile 矩形是否与 L2 圆相交（最近点距离 ≤ radiusBlocks）。
     * 选中用它、逐列再用 insideL2Blocks 裁——这样 L2 与 T2 的边界落在同一列上，
     * 不会再出现「tile 中心在外、圆内那几列谁都不画」的弧形空带。
     */
    public static boolean l2Touches(int tx, int tz, int px, int pz, int radiusBlocks) {
        int x0 = tx * TILE;
        int z0 = tz * TILE;
        int nx = Math.max(x0, Math.min(px, x0 + TILE - 1));
        int nz = Math.max(z0, Math.min(pz, z0 + TILE - 1));
        long dx = nx - px;
        long dz = nz - pz;
        return dx * dx + dz * dz <= (long) radiusBlocks * radiusBlocks;
    }

    /**
     * 原版是否**真的**会画这块 32 格 tile。
     * ① 4 角 + 4 边中点所在区块都是真实 LevelChunk（EmptyLevelChunk 不算）；
     * ② 整块 tile 落在玩家 rd*16 之内（缓存里超出渲染距离的区块原版不画）。
     */
    public static boolean vanillaCovers(Minecraft mc, int tx, int tz) {
        if (mc.level == null || mc.player == null) {
            return false;
        }
        int x0 = tx * TILE;
        int z0 = tz * TILE;
        int x1 = x0 + TILE - 1;
        int z1 = z0 + TILE - 1;
        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        int rd = mc.options.renderDistance().get() * 16;
        if (Math.max(Math.abs(x0 - px), Math.abs(x1 - px)) > rd
                || Math.max(Math.abs(z0 - pz), Math.abs(z1 - pz)) > rd) {
            return false;
        }
        ChunkSource source = mc.level.getChunkSource();
        int mx = x0 + TILE / 2;
        int mz = z0 + TILE / 2;
        return realChunk(source, x0 >> 4, z0 >> 4)
                && realChunk(source, x1 >> 4, z0 >> 4)
                && realChunk(source, x0 >> 4, z1 >> 4)
                && realChunk(source, x1 >> 4, z1 >> 4)
                && realChunk(source, mx >> 4, z0 >> 4)
                && realChunk(source, mx >> 4, z1 >> 4)
                && realChunk(source, x0 >> 4, mz >> 4)
                && realChunk(source, x1 >> 4, mz >> 4);
    }

    /** 32 格 tile 查原版覆盖；更大 tile 查 Boundary 的世界对齐方形。 */
    public static boolean fullyInsideView(Minecraft mc, int wx, int wz, int tileSize) {
        if (mc.player == null) {
            return false;
        }
        if (tileSize <= TILE) {
            return vanillaCovers(mc, Math.floorDiv(wx, TILE), Math.floorDiv(wz, TILE));
        }
        int px = Mth.floor(mc.player.getX());
        int pz = Mth.floor(mc.player.getZ());
        return Boundary.insideSquare(wx, wz, tileSize, Boundary.innerIndex(tileSize), px, pz);
    }

    /** getChunkNow 对未加载区块返回 EmptyLevelChunk 占位，不能当“已加载”。 */
    public static boolean realChunk(ChunkSource source, int cx, int cz) {
        LevelChunk chunk = source.getChunkNow(cx, cz);
        return chunk != null && !(chunk instanceof EmptyLevelChunk);
    }
}

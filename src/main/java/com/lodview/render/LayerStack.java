package com.lodview.render;

import com.lodview.core.FrustumInfo;
import net.minecraft.client.Minecraft;

import java.util.ArrayList;
import java.util.List;

/**
 * 多层容器：目前只装 L2 之外的外层（L3），但接口按“列表”设计。
 *
 * <p>每层必须是独立实例：{@code GlRenderBackend} 的剔除中心、{@code MapLodStore} 的 cell、
 * {@code RebuildGate} 的版本表都按层固定，不能共享。共享的只有调度预算与数据源。
 */
final class LayerStack {

    private final List<OuterLayer> layers = new ArrayList<>(2);
    /** L2 的“某 tile 已上传且未过期”判定，由 LodRuntime 注入（L2 不在这张外层列表里）。 */
    private java.util.function.BiPredicate<Integer, Integer> l2TileReady;

    void add(OuterLayer layer) {
        layers.add(layer);
    }

    /** 把“替代层是否就绪”的回调下发给每个外层（外层淘汰前会问）。 */
    void setHandoff(OuterLayer.Handoff handoff) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).setHandoff(handoff);
        }
    }

    void setL2TileReady(java.util.function.BiPredicate<Integer, Integer> ready) {
        this.l2TileReady = ready;
    }

    /**
     * 交接式延迟卸载（1.5.87 B）：按源 tile 中心到玩家的 Chebyshev 距离找到应该接手它的活跃层，
     * 要求那个层覆盖该世界矩形的所有 tile 都已构建且未过期；没有活跃层覆盖（最外层外沿/层关闭）返回 true，
     * 交给调用方只按宽限处理。
     */
    boolean replacementReady(int sourceIndex, int tx, int tz, int sourceTileBlocks, int px, int pz) {
        final long tb = Math.max(1, sourceTileBlocks);
        final long wx0 = (long) tx * tb;
        final long wz0 = (long) tz * tb;
        final long wx1 = wx0 + tb;
        final long wz1 = wz0 + tb;
        final long dcx = wx0 + tb / 2 - px;
        final long dcz = wz0 + tb / 2 - pz;
        final long cheb = Math.max(Math.abs(dcx), Math.abs(dcz));
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            if (l.index() == sourceIndex) {
                continue;
            }
            if (cheb >= l.startBlocks() && cheb < l.endBlocks()) {
                return outerCovers(l, wx0, wz0, wx1, wz1);
            }
        }
        if (cheb < 768) {
            // L2 自己被 L2 替代：不能拿“这个 tile 是否已就绪”当替代层条件（自等 400 tick）。
            // 外层（L3+）源在 cheb<768 时仍必须等 L2 覆盖。
            return sourceIndex == 2 || l2Covers(wx0, wz0, wx1, wz1);
        }
        return true;
    }

    /**
     * 这个 tile 的位置是否真的由更近的层/原版覆盖。最外层外沿返回 false（没有替代层，
     * 淘汰时由调用方改为等待本层构建队列清空）。
     */
    boolean hasReplacement(int sourceIndex, int tx, int tz, int sourceTileBlocks, int px, int pz) {
        final long tb = Math.max(1, sourceTileBlocks);
        final long wx0 = (long) tx * tb;
        final long wz0 = (long) tz * tb;
        final long dcx = wx0 + tb / 2 - px;
        final long dcz = wz0 + tb / 2 - pz;
        final long cheb = Math.max(Math.abs(dcx), Math.abs(dcz));
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            if (l.index() == sourceIndex) {
                continue;
            }
            if (cheb >= l.startBlocks() && cheb < l.endBlocks()) {
                return true;
            }
        }
        return cheb < 768;
    }

    private boolean outerCovers(OuterLayer l, long wx0, long wz0, long wx1, long wz1) {
        final int tb = l.tileBlocks();
        final int x0 = (int) Math.floorDiv(wx0, (long) tb);
        final int x1 = (int) Math.floorDiv(wx1 - 1, (long) tb);
        final int z0 = (int) Math.floorDiv(wz0, (long) tb);
        final int z1 = (int) Math.floorDiv(wz1 - 1, (long) tb);
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                if (!l.tileReady(x, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    private boolean l2Covers(long wx0, long wz0, long wx1, long wz1) {
        if (l2TileReady == null) {
            return true;
        }
        final int tb = 32;
        final int x0 = (int) Math.floorDiv(wx0, (long) tb);
        final int x1 = (int) Math.floorDiv(wx1 - 1, (long) tb);
        final int z0 = (int) Math.floorDiv(wz0, (long) tb);
        final int z1 = (int) Math.floorDiv(wz1 - 1, (long) tb);
        for (int z = z0; z <= z1; z++) {
            for (int x = x0; x <= x1; x++) {
                if (!l2TileReady.test(x, z)) {
                    return false;
                }
            }
        }
        return true;
    }

    /** V1 水汽距离场：所有外层共享同一字段实例（纹理只上传一份）。 */
    void setMist(com.lodview.core.MistField mist) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).setMist(mist);
        }
    }

    boolean isEmpty() {
        return layers.isEmpty();
    }

    /** 任一层是否已有已上传到显示后端的 tile（没有时可跳过整帧 LOD 合成 pass）。 */
    boolean hasTiles() {
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).tiles() > 0) {
                return true;
            }
        }
        return false;
    }

    int size() {
        return layers.size();
    }

    /** 阶段 B：把 InkPolicy 算出的 cap 下发给各层（按层号取用）。 */
    void setInk(boolean on, int l3CapTiles, int l4CapTiles, boolean l4Full) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).setInk(on, l3CapTiles, l4CapTiles, l4Full);
        }
    }

    /** 锚点失联：各层回到初始环（数据不删，只是停止扩/补）。 */
    void resetInk() {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).resetInk();
        }
    }

    boolean hasLayer(int index) {
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).index() == index) {
                return true;
            }
        }
        return false;
    }

    boolean layerFull(int index) {
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).index() == index) {
                return layers.get(i).isFull();
            }
        }
        return true;
    }

    /** 某层当前实际活跃的 GEN 需求半径（tile）；层不存在/未激活时返回 0。 */
    int layerGenDemandTiles(int index) {
        for (int i = 0; i < layers.size(); i++) {
            if (layers.get(i).index() == index) {
                return layers.get(i).genDemandTiles();
            }
        }
        return 0;
    }

    void tick(net.minecraft.client.Minecraft mc, com.lodview.core.WorkBudget budget) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).tick(mc, budget);
        }
    }

    void draw(FrustumInfo frustum) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).draw(frustum);
        }
    }

    /** 读回的缓存 tile 按 cell 归层：找不到对应层就丢弃（不跨层写，tile 尺寸不同）。 */
    void applyCache(int cell, com.lodview.core.TileSnapshot snap) {
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            if (l.cell() == cell) {
                l.applyCache(snap);
                return;
            }
        }
        // 没有对应层（层被关闭/移除）：释放请求表里的占用，允许以后重新请求。
        if (snap != null) {
            com.lodview.client.LodCacheStore.release(cell, snap.tx(), snap.tz());
        }
    }

    void onChunkLoaded(int cx, int cz) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).onChunkLoaded(cx, cz);
        }
    }

    /** 区块卸载：每层各自降级 LIVE 并重读（否则外层 LIVE 会永久压住 region/GEN）。 */
    void onChunkUnloaded(int cx, int cz) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).onChunkUnloaded(cx, cz);
        }
    }

    /** 方块编辑：每层按自己的 tile 尺寸换算后重读（此前 L3 收不到，只更新了 L2）。 */
    void blockChanged(int wx, int wz) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).onBlockChanged(wx, wz);
        }
    }

    void resetAll() {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).resetAll();
        }
    }

    void disposeAll() {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).disposeAll();
        }
    }

    /** 当前数据能覆盖到的最远块数（边缘雾的 far；L2 恒覆盖 0..768）。 */
    int farBlocks() {
        int far = 768;
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            if (l.endBlocks() > far) {
                far = l.endBlocks();
            }
        }
        return far;
    }

    /** 阶段 D：只对最外层做圆形边界裁剪（外沿方角在圆外，避免浪费绘制；内层保持方形防止层间缺角）。 */
    void setCircleLimits() {
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            final boolean outermost = i == layers.size() - 1;
            l.setCircleLimit(outermost ? l.endBlocks() : 0f);
        }
    }

    /** 切亮度/改网格选项：只作废网格版本，保留填充位。 */
    void clearBuilt() {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).clearBuilt();
        }
    }

    /** 遮挡谓词：所有外层用同一张地平线表（由 LodRuntime 提供），每层自带 tileBlocks。 */
    void setOccluder(GlRenderBackend.Occluder occ) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).setOccluder(occ);
        }
    }

    long arenaUsedBytes() {
        long sum = 0;
        for (int i = 0; i < layers.size(); i++) {
            sum += layers.get(i).arenaUsedBytes();
        }
        return sum;
    }

    long arenaLiveBytes() {
        long sum = 0;
        for (int i = 0; i < layers.size(); i++) {
            sum += layers.get(i).arenaLiveBytes();
        }
        return sum;
    }

    long arenaCapacityBytes() {
        long sum = 0;
        for (int i = 0; i < layers.size(); i++) {
            sum += layers.get(i).arenaCapacityBytes();
        }
        return sum;
    }

    /** 每层两行（F3 用，均衡行宽，避免长行被左侧挡住）。 */
    String[] hudLines() {
        final String[] out = new String[layers.size() * 2];
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            final String tag = "[L" + l.index() + "]";
            out[i * 2] = tag + " " + l.startBlocks() + "-" + l.endBlocks() + " cell" + l.cell()
                    + " tiles=" + l.tiles() + " draw=" + l.drawn()
                    + " drop=" + l.dirtyDropped()
                    + " cut=" + l.occludedTiles();
            out[i * 2 + 1] = tag + " fill=" + l.filled()
                    + " r=" + l.radiusNow() + " cap=" + l.inkCapTiles() + " cov=" + l.coverPct() + "%"
                    + " recStat=" + l.recFill() + "/" + l.recBuild() + "/" + l.recEvict()
                    + " arena=" + (l.arenaUsedBytes() >> 20) + "/" + (l.arenaLiveBytes() >> 20)
                    + "/" + (l.arenaCapacityBytes() >> 20) + "MB";
        }
        return out;
    }
}

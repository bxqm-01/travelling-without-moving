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

    void add(OuterLayer layer) {
        layers.add(layer);
    }

    boolean isEmpty() {
        return layers.isEmpty();
    }

    int size() {
        return layers.size();
    }

    /** 阶段 B：把 InkPolicy 算出的 cap 下发给各层（按层号取用）。 */
    void setInk(boolean on, int l3CapTiles, int l4CapTiles) {
        for (int i = 0; i < layers.size(); i++) {
            layers.get(i).setInk(on, l3CapTiles, l4CapTiles);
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

    /** 每层一行（F3 用）：层/覆盖/数量/绘制/填充/剔除。 */
    String[] hudLines() {
        final String[] out = new String[layers.size()];
        for (int i = 0; i < layers.size(); i++) {
            final OuterLayer l = layers.get(i);
            out[i] = "[L" + l.index() + "] cell" + l.cell() + " " + l.startBlocks() + "-" + l.endBlocks()
                    + "  tiles=" + l.tiles() + " draw=" + l.drawn() + " fill=" + l.filled()
                    + " drop=" + l.dirtyDropped()
                    + " cut=" + l.occludedTiles()
                    + " r=" + l.radiusNow() + " cap=" + l.inkCapTiles() + " cov=" + l.coverPct() + "%"
                    + " recStat=" + l.recFill() + "/" + l.recBuild() + "/" + l.recEvict();
        }
        return out;
    }
}

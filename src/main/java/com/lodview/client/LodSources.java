package com.lodview.client;

import net.minecraft.client.Minecraft;

/**
 * 取数链：region（已存盘）→ GEN/GEN2（本次运行生成）。
 * 所有渲染层都只通过这里取列数据，避免各自实现一套兜底与取色口径。
 */
public final class LodSources {
    private static final LodSource[] CHAIN = new LodSource[]{
            (mc, x, z) -> RegionSampler.sample(mc, x, z),
            (mc, x, z) -> LodGenQueue.dataAt(x, z)
    };

    private LodSources() {
    }

    /** (h&lt;&lt;32)|rgb，-1L 表示所有来源都没有这一列。 */
    public static long column(Minecraft mc, int x, int z) {
        for (LodSource source : CHAIN) {
            long value = source.column(mc, x, z);
            if (value >= 0L) {
                return value;
            }
        }
        return -1L;
    }
}

package com.lodview.pipeline;

import java.util.Arrays;

import com.lodview.core.ColumnView;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;
import com.lodview.store.MapLodStore;

/**
 * 唯一的 34×34 tile 边界环采样器：只采外圈 132 格（pipeline 只会读越界列），内圈填 NONE。
 *
 * <p>必须在客户端主线程调用（store 的列读取需要锁）。L2 与外层共用同一口径，
 * 避免两处各写一遍、一边多判一个 State.NONE 一边少判而漂移。
 */
public final class TileBorders {

    private TileBorders() {
    }

    public static BorderHeights sample(MapLodStore store, int tx, int tz) {
        final int cell = store.cell();
        final int[] ringH = new int[34 * 34];
        Arrays.fill(ringH, BorderHeights.NONE);
        final long baseX = (long) tx * TileSnapshot.SIZE;
        final long baseZ = (long) tz * TileSnapshot.SIZE;
        for (int i = -1; i <= 32; i++) {
            final int idx = i + 1;
            final long wx = (baseX + i) * cell;
            final long wz = (baseZ + i) * cell;
            final ColumnView vt = store.column((int) wx, (int) ((baseZ - 1) * cell));
            ringH[0 * 34 + idx] = vt == null || !vt.present() || vt.state() == State.NONE
                    ? BorderHeights.NONE : vt.height();
            final ColumnView vb = store.column((int) wx, (int) ((baseZ + 32) * cell));
            ringH[33 * 34 + idx] = vb == null || !vb.present() || vb.state() == State.NONE
                    ? BorderHeights.NONE : vb.height();
            final ColumnView vl = store.column((int) ((baseX - 1) * cell), (int) wz);
            ringH[idx * 34 + 0] = vl == null || !vl.present() || vl.state() == State.NONE
                    ? BorderHeights.NONE : vl.height();
            final ColumnView vr = store.column((int) ((baseX + 32) * cell), (int) wz);
            ringH[idx * 34 + 33] = vr == null || !vr.present() || vr.state() == State.NONE
                    ? BorderHeights.NONE : vr.height();
        }
        return (lx, lz) -> ringH[(lz + 1) * 34 + (lx + 1)];
    }
}

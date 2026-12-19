package com.lodview.data;

import java.util.Objects;

import com.lodview.client.LodGenQueue;
import com.lodview.client.RegionSampler;
import com.lodview.core.ColumnView;
import com.lodview.core.State;

import net.minecraft.client.Minecraft;
import net.minecraft.world.level.ChunkPos;

/**
 * 旧数据源（region 采样 / Gen 队列）到 {@link ColumnSupplier} 的桥。
 *
 * <p>取值顺序与旧 {@code client.LodSources.column} 一致：先 region 采样，再查 Gen 队列；
 * 两者都没有则 {@link ColumnView#NONE}。区别是本类把命中来源如实落进 {@link State}：
 * region 命中 → {@link State#REGION}，Gen 命中 → {@link State#GEN2}（近场）或 {@link State#GEN}（远场）。
 *
 * <p><b>唯一允许依赖 Minecraft 类的 data 包文件</b>（任务书要求）。不访问 GL：
 * 只做纯数据读取。但两个旧入口都会读 client 侧的方块/颜色缓存，因此
 * <b>只能在客户端主线程调用</b>。
 *
 * <p>返回值解包（两条旧入口同格式）：{@code (height << 32) | payload}，-1 表示无数据；
 * region 的 payload bit24 是自发光标记，本类按 {@code rgb & 0x00FFFFFF} 取色（自发光位丢弃，
 * 与旧渲染取色口径一致）。
 *
 * <p><b>光照</b>：region 采样与 Gen 队列的旧编码都<b>没有</b>光照数据，所以本类统一返回
 * {@link ColumnView#DEFAULT_LIGHT}（方块光 0 / 天空光 15）——与 P5c 之前的占位值一致。
 * 真实光照待 provider 升级：以后 G/region 数据源能给出 light 时，直接在 {@link #unpack}
 * 里透传，不要在这里凭颜色/高度造光。
 */
public final class McColumnSupplier implements ColumnSupplier {

    /** 与 {@code LodGenQueue.RADIUS_CHUNKS} 一致：Chebyshev 距离 ≤ 该值的 chunk 视为近场。 */
    public static final int NEAR_RADIUS_CHUNKS = 64;

    private static final int CHUNK = 16;

    /** 旧编码的原始取值函数：{@code (wx, wz) -> (h<<32)|rgb}，-1 表示无数据。 */
    @FunctionalInterface
    public interface RawSource {

        long columnRaw(int wx, int wz);
    }

    /** U5：批量取一行原始列，只填 needMask 置位的槽，返回命中位掩码。 */
    @FunctionalInterface
    public interface RawRowSource {

        long row(int wx0, int wz, int step, int count, long needMask, ColumnView[] out);
    }

    private final Minecraft mc;
    private final RawSource liveFetch;
    private final RawSource regionFetch;
    private final RawRowSource regionRow;
    private final RawSource genFetch;
    /** L4+ 是 region-only 层：禁止回退到 GEN，否则粗采样外层会被 GEN 填入并盖住 region 真值。 */
    private final boolean allowGen;

    public McColumnSupplier(Minecraft mc, RawSource regionFetch, RawSource genFetch) {
        this(mc, null, regionFetch, genFetch);
    }

    /**
     * @param liveFetch   已加载区块的活数据（可为 null）；有它 LOD 才能即时跟上玩家眼前
     * @param regionFetch 已写盘 region 数据
     * @param genFetch    生成队列的候选数据
     */
    public McColumnSupplier(Minecraft mc, RawSource liveFetch, RawSource regionFetch, RawSource genFetch) {
        this(mc, liveFetch, regionFetch, null, genFetch);
    }

    /**
     * U5 批量构造：{@code regionRow} 可选（null 时逐列走 {@code regionFetch}）。
     */
    public McColumnSupplier(Minecraft mc, RawSource liveFetch, RawSource regionFetch,
                            RawRowSource regionRow, RawSource genFetch) {
        this(mc, liveFetch, regionFetch, regionRow, genFetch, true);
    }

    public McColumnSupplier(Minecraft mc, RawSource liveFetch, RawSource regionFetch,
                            RawRowSource regionRow, RawSource genFetch, boolean allowGen) {
        this.mc = mc;
        this.liveFetch = liveFetch;
        this.regionFetch = Objects.requireNonNull(regionFetch, "regionFetch");
        this.regionRow = regionRow;
        this.genFetch = Objects.requireNonNull(genFetch, "genFetch");
        this.allowGen = allowGen;
    }

    /**
     * 旧数据源直连：region 用 {@code RegionSampler.sample}（已是 public），Gen 用
     * {@code LodGenQueue.dataAt}，两者都是纯方法引用，不需要反射。
     */
    public static McColumnSupplier of(Minecraft mc) {
        return of(mc, true);
    }

    /** {@code allowGen=false}：L4+ region-only 层用，禁止回退到 GEN。 */
    public static McColumnSupplier of(Minecraft mc, boolean allowGen) {
        Objects.requireNonNull(mc, "mc");
        return new McColumnSupplier(mc, null,
                (wx, wz) -> RegionSampler.sample(mc, wx, wz),
                (wx0, wz, step, count, need, out) -> RegionSampler.sampleRow(mc, wx0, wz, step, count, need, out),
                LodGenQueue::dataAt, allowGen);
    }

    @Override
    public ColumnView column(int wx, int wz) {
        if (liveFetch != null) {
            final long live = liveFetch.columnRaw(wx, wz);
            if (live >= 0L) {
                return unpack(live, State.LIVE);
            }
        }
        final long region = regionFetch.columnRaw(wx, wz);
        if (region >= 0L) {
            return unpack(region, State.REGION);
        }
        if (allowGen) {
            final long gen = genFetch.columnRaw(wx, wz);
            if (gen >= 0L) {
                return unpack(gen, near(wx, wz) ? State.GEN2 : State.GEN);
            }
        }
        return ColumnView.NONE;
    }

    @Override
    public void columnRow(int wx0, int wz, int step, int count, ColumnView[] out) {
        if (count <= 0) {
            return;
        }
        for (int i = 0; i < count; i++) {
            out[i] = ColumnView.NONE;
        }
        if (count > 62 || (liveFetch == null && regionRow == null)) {
            for (int i = 0; i < count; i++) {
                out[i] = column(wx0 + i * step, wz);
            }
            return;
        }
        long missing = (count == 64 ? -1L : (1L << count) - 1L);
        if (liveFetch != null) {
            for (int i = 0; i < count; i++) {
                final long raw = liveFetch.columnRaw(wx0 + i * step, wz);
                if (raw >= 0L) {
                    out[i] = unpack(raw, State.LIVE);
                    missing &= ~(1L << i);
                }
            }
            if (missing == 0L) {
                return;
            }
        }
        if (regionRow != null) {
            final long hits = regionRow.row(wx0, wz, step, count, missing, out);
            missing &= ~hits;
            if (missing == 0L) {
                return;
            }
        } else {
            for (int i = 0; i < count; i++) {
                if ((missing & (1L << i)) == 0L) {
                    continue;
                }
                final long raw = regionFetch.columnRaw(wx0 + i * step, wz);
                if (raw >= 0L) {
                    out[i] = unpack(raw, State.REGION);
                    missing &= ~(1L << i);
                }
            }
            if (missing == 0L) {
                return;
            }
        }
        if (!allowGen) {
            return;
        }
        for (int i = 0; i < count; i++) {
            if ((missing & (1L << i)) == 0L) {
                continue;
            }
            final int wx = wx0 + i * step;
            final long raw = genFetch.columnRaw(wx, wz);
            if (raw >= 0L) {
                out[i] = unpack(raw, near(wx, wz) ? State.GEN2 : State.GEN);
            }
        }
    }

    /** 近场判据：与 {@code LodGenQueue.extract} 相同的 Chebyshev chunk 距离，中心取玩家当前 chunk。 */
    private boolean near(int wx, int wz) {
        if (mc == null || mc.player == null) {
            return false;
        }
        final ChunkPos center = mc.player.chunkPosition();
        final int dx = Math.abs(Math.floorDiv(wx, CHUNK) - center.x);
        final int dz = Math.abs(Math.floorDiv(wz, CHUNK) - center.z);
        return Math.max(dx, dz) <= NEAR_RADIUS_CHUNKS;
    }

    private static ColumnView unpack(long raw, State state) {
        return new ColumnView(
                com.lodview.core.Column.height(raw),
                com.lodview.core.Column.rgb(raw),
                com.lodview.core.Column.light(raw),
                state);
    }
}

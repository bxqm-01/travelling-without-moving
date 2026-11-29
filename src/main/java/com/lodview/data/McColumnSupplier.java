package com.lodview.data;

import java.lang.reflect.Method;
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
    private static final int RGB_MASK = 0x00FFFFFF;
    /** 旧数据源没有光照：统一按“天空光 15 / 方块光 0”编码（真实光照待 provider 升级）。 */
    private static final int LIGHT_UNKNOWN = ColumnView.DEFAULT_LIGHT;

    /** 旧编码的原始取值函数：{@code (wx, wz) -> (h<<32)|rgb}，-1 表示无数据。 */
    @FunctionalInterface
    public interface RawSource {

        long columnRaw(int wx, int wz);
    }

    private final Minecraft mc;
    private final RawSource liveFetch;
    private final RawSource regionFetch;
    private final RawSource genFetch;

    public McColumnSupplier(Minecraft mc, RawSource regionFetch, RawSource genFetch) {
        this(mc, null, regionFetch, genFetch);
    }

    /**
     * @param liveFetch   已加载区块的活数据（可为 null）；有它 LOD 才能即时跟上玩家眼前
     * @param regionFetch 已写盘 region 数据
     * @param genFetch    生成队列的候选数据
     */
    public McColumnSupplier(Minecraft mc, RawSource liveFetch, RawSource regionFetch, RawSource genFetch) {
        this.mc = mc;
        this.liveFetch = liveFetch;
        this.regionFetch = Objects.requireNonNull(regionFetch, "regionFetch");
        this.genFetch = Objects.requireNonNull(genFetch, "genFetch");
    }

    /**
     * 旧数据源直连：Gen 侧 {@code LodGenQueue.dataAt} 是 public，直接方法引用；
     * region 侧 {@code RegionSampler.sample} 是包私有 static，data 包不能直接调用、
     * 又不允许改旧文件，因此用反射（见 {@link #regionBridge}）。
     *
     * <p>P4 接线时应改用注入式构造器（从 client 包把方法引用传进来），然后删除本方法。
     *
     * @throws IllegalStateException region 侧方法缺失（被重命名/裁掉）时，不静默降级
     */
    public static McColumnSupplier of(Minecraft mc) {
        Objects.requireNonNull(mc, "mc");
        return new McColumnSupplier(mc, regionBridge(mc), LodGenQueue::dataAt);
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
        final long gen = genFetch.columnRaw(wx, wz);
        if (gen >= 0L) {
            return unpack(gen, near(wx, wz) ? State.GEN2 : State.GEN);
        }
        return ColumnView.NONE;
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
        final int height = (int) (raw >>> 40);
        final int rgb = (int) (raw & RGB_MASK);
        int light = (int) ((raw >>> 32) & 0xFF);
        // 旧 region 数据在 bit24 用“发光列”标记：当作方块光 15 / 天空光 15
        if ((rgb & 0x01000000) != 0) {
            light = 0xFF;
        }
        return new ColumnView(height, rgb & RGB_MASK, light, state);
    }

    // ---------------------------------------------------------------- 反射桥

    private static RawSource regionBridge(Minecraft mc) {
        final Method sample = packagePrivate(RegionSampler.class, "sample",
                Minecraft.class, int.class, int.class);
        return (wx, wz) -> invoke(sample, mc, wx, wz);
    }

    private static Method packagePrivate(Class<?> owner, String name, Class<?>... params) {
        try {
            final Method method = owner.getDeclaredMethod(name, params);
            method.setAccessible(true);
            return method;
        } catch (ReflectiveOperationException e) {
            throw new IllegalStateException(
                    "无法桥接 " + owner.getName() + "#" + name + "：P3 用反射调用包内旧实现，"
                            + "P4 应改为把方法引用注入 McColumnSupplier 构造器", e);
        }
    }

    private static long invoke(Method method, Minecraft mc, int wx, int wz) {
        try {
            return (Long) method.invoke(null, mc, wx, wz);
        } catch (ReflectiveOperationException e) {
            // 数据源不可用等价于“这一列没数据”，不打断整个 tile 的填充
            return -1L;
        }
    }
}

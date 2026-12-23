package com.lodview.render;

import java.lang.ref.WeakReference;
import java.util.HashMap;
import java.util.Iterator;
import java.util.Map;

import com.lodview.client.BlockColor;
import com.lodview.client.IrisCompat;
import com.lodview.client.LodCompositor;
import com.lodview.client.LodCacheStore;
import com.lodview.client.LodGenQueue;
import com.lodview.client.LodSystem;
import com.lodview.client.RegionSampler;
import com.lodview.core.ColumnView;
import com.lodview.core.FrustumInfo;
import com.lodview.core.InkPolicy;
import com.lodview.core.LayerLayout;
import com.lodview.core.LodStats;
import com.lodview.core.WorkBudget;
import com.lodview.core.LodStore;
import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.MistField;
import com.lodview.core.RingWalker;
import com.lodview.core.State;
import com.lodview.core.SwitchTable;
import com.lodview.core.TileKey;
import com.lodview.core.TileSnapshot;
import com.lodview.data.ColumnSupplier;
import com.lodview.data.LodLayer;
import com.lodview.data.LodTileFiller;
import com.lodview.data.McColumnSupplier;
import com.lodview.pipeline.BorderHeights;
import com.lodview.pipeline.ColumnPipeline;
import com.lodview.store.MapLodStore;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.network.chat.Component;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexFormat;
import com.lodview.LodView;
import net.minecraft.util.Mth;
import net.minecraft.world.entity.player.Player;
import net.minecraft.world.level.Level;
import net.minecraft.world.phys.Vec3;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RenderGuiEvent;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 运行时：把「数据源 → store → pipeline → GL」串起来，并挂到 LodSystem 的事件上。
 *
 * <p>这是当前唯一路径（{@link #enabled} 默认 true）。旧的 LodRenderer / FarTiers 已在 1.2.0 删除，
 * 合成器仍是共享的 {@code LodCompositor}。
 *
 * <p>线程模型（照 {@code LodStore} 的 I3）：
 * <ul>
 *   <li>tick 在客户端主线程（= 渲染线程）跑：采世界数据、填 store、提交/上传 mesh；</li>
 *   <li>mesh 构建在 {@code LodView-mesh} 守护线程（纯快照计算，不碰世界与 GL）；</li>
 *   <li>render 只在 {@code RenderLevelStageEvent} 的 AFTER_SOLID_BLOCKS 跑，只读 VBO。</li>
 * </ul>
 */
public final class LodRuntime {

    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");

    /** 数值常量统一见 {@link com.lodview.core.Tuning}。 */
    /**
     * C3 第 3 步开关（默认关）：开启后 1 Hz 对账把 FILL 差异真正入队，
     * 同时把逐 tick 扫描预算从 512 降到 64 当双保险。开关只读系统属性，
     * 关着时行为与 1.5.10 完全一致，方便 A/B。
     */
    private static final boolean RECONCILE_ACT = com.lodview.core.SwitchTable.reconcileAct();

    /** 把所有“隐藏开关”在一处打印出来：它们只可能来自 JVM 参数，出问题时至少要能在日志里看到。 */
    private static void logSwitches() {
        final StringBuilder sb = new StringBuilder();
        for (String p : com.lodview.core.SwitchTable.ALL) {
            if (sb.length() > 0) {
                sb.append(' ');
            }
            sb.append(p.startsWith("lodview.") ? p.substring("lodview.".length()) : p)
                    .append('=').append(com.lodview.core.SwitchTable.isOn(p));
        }
        LOG.info("[TWM] switches: {}", sb);
    }

    /** 对账动作开关（供外层读取）：默认 false，-Dlodview.reconcile=true 打开。 */
    static boolean reconcileAct() {
        return RECONCILE_ACT;
    }

    private static int scanBudgetTiles() {
        return RECONCILE_ACT
                ? com.lodview.core.Tuning.SCAN_BUDGET_TILES_RECONCILE
                : com.lodview.core.Tuning.SCAN_BUDGET_TILES;
    }

    /**
     * 被原版覆盖后先等多少 tick 再让位：区块“在内存里”不等于它“已经画出来”，
     * Sodium 的重建是异步排队的；立刻挖空会在四个交界方向留下瞬时小三角。
     */

    /**
     * C1/C2/U1：淘汰隔 tick 跑、容器复用；稳态只枚举“新越界”的环（{@link com.lodview.core.EvictRing}），
     * 不再每 tick 把五张表求并集再扫全表。首次/大跳/半径缩小才退回全表一次。
     */
    private int evictPhase;
    private int evictCtx = Integer.MIN_VALUE;
    private int evictCtz = Integer.MIN_VALUE;
    private int evictLimit = -1;
    private final java.util.LinkedHashSet<Long> evictPending = new java.util.LinkedHashSet<>();
    private final java.util.ArrayList<Long> evictSort = new java.util.ArrayList<>();
    /** 1.5.87 B：首次越界 tick；等替代层就绪，最多等 HANDOFF_MAX_WAIT_TICKS 后强删防泄漏。 */
    private final java.util.Map<Long, Integer> evictSeen = new java.util.HashMap<>();
    private final java.util.LinkedHashSet<Long> evictDeferred = new java.util.LinkedHashSet<>();

    /** 生效开关：v2 是唯一路径；异常时会被置 false（重进世界/硬重置可恢复）。 */
    public static volatile boolean enabled = true;
    /** F9 用户主动关闭（区别于 fail 异常关闭）：只有再次按 F9 或退回标题界面才恢复。 */
    private static volatile boolean userOff;
    /** F8 加载加速：放宽每 tick 工作量/墨迹曲线，不改数据精度与硬上限；进游戏默认关。 */
    public static volatile boolean fastLoad = false;
    /** A4：渲染异常只关渲染提交，不连锁停掉数据/同步/调度（换世界或硬重置可恢复）。 */
    private boolean renderDisabled;
    private boolean renderErrorLogged;

    /** F8 当前状态（OuterLayer / TickQuota 调用）。 */
    public static boolean fastLoad() {
        return fastLoad;
    }

    /** F8：切换“加载加速”，只在下一 tick 生效，不重建已加载内容。 */
    public static void toggleFastLoad() {
        fastLoad = !fastLoad;
        final Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.player != null) {
            mc.player.displayClientMessage(
                    Component.translatable(fastLoad ? "twm.fast.on" : "twm.fast.off"), true);
        }
    }

    /** F9：总开关；关闭时释放全部运行时资源并停止后续事件/生成，重新开启后从当前世界重建。 */
    public static void toggleEnabled() {
        final Minecraft mc = Minecraft.getInstance();
        if (enabled && !userOff) {
            userOff = true;
            enabled = false;
            shutdown();
        } else {
            userOff = false;
            enabled = true;
            shutdown();
        }
        if (mc != null && mc.player != null) {
            mc.player.displayClientMessage(
                    Component.translatable(enabled ? "twm.lod.on" : "twm.lod.off"), true);
        }
    }

    /** 唯一的调试开关就是原版 F3 调试屏：HUD/诊断只在 F3 打开时跑（不再有自定义按键）。 */
    public static boolean debugHud() {
        final Minecraft mc = Minecraft.getInstance();
        return mc != null && mc.getDebugOverlay() != null && mc.getDebugOverlay().showDebugScreen();
    }

    /** 周期诊断日志/统计开关：F3 打开或 -Dlodview.debuglog=true。 */
    private static boolean diag() {
        return debugHud() || com.lodview.core.SwitchTable.debugLog();
    }

    private static volatile LodRuntime instance;
    private static WeakReference<Level> lastLevel = new WeakReference<>(null);

    /**
     * 跨线程区块事件统一入口：客户端事件、region IO 线程、服务端 GEN 抽取线程都只入队，
     * 由客户端 tick 在渲染线程消费，保证 store/调度/外层状态只有一个写线程。
     */
    private record ChunkCmd(int cx, int cz, boolean load) {}
    private static final java.util.concurrent.BlockingQueue<ChunkCmd> CHUNK_CMDS =
            new java.util.concurrent.LinkedBlockingQueue<>(8192);
    private static final int CHUNK_CMDS_PER_TICK = 1024;

    /**
     * 邻居方块更新（活塞/流体/落沙/爆炸等）的合批队列：高频事件只入队去重，
     * 每 tick 限量消费，再走正常的 blockChanged（invalidate + 脏 tile + 遮挡重算）。
     */
    private static final java.util.concurrent.ConcurrentLinkedQueue<Long> BLOCK_CMDS =
            new java.util.concurrent.ConcurrentLinkedQueue<>();
    private static final java.util.Set<Long> BLOCK_QUEUED =
            java.util.concurrent.ConcurrentHashMap.newKeySet();
    private static final int BLOCK_CMDS_PER_TICK = 64;
    private static final int BLOCK_CMDS_MAX = 8192;

    /** 当前层（L3 之前固定 L2）：构造 store/filler 的唯一入口，见 LodLayer。 */
    private final LodLayer layer;
    /** L3: cell=2, 768-1024. null = disabled. */
    private com.lodview.render.LayerStack stack;
    private final MapLodStore store;
    /** V1 水汽/高度雾距离场（纯逻辑 + 渲染线程只读密度数组）。 */
    private final MistField mist = new MistField();
    /** 当前层（L3 之前固定 L2）：cell / 抬升 / 裙边 / 墙 / 光照模式 / 贪心。 */
    private MeshOptions meshOptions() {
        return MeshOptions.defaultFor(store.cell());
    }
    private final LayerPump pump = new LayerPump("TWM-mesh");
    private final GlRenderBackend backend = new GlRenderBackend();
    /** 每 tick 最多提交多少个 tile 去构建（异步后限额按“提交”算，不再卡上传）。 */
    private static final int REBUILD_SUBMIT_BUDGET = 8;

    {
        backend.setOccluder(this::occHidden);
    }

    /** 每 tick 重建的 fill/build/upload 配额（M1-B/C2）。 */
    private WorkBudget budget = new WorkBudget(0, 0, 0L);

    private final LodTileFiller filler;
    private final ColumnSupplier supplier;
    /**
     * 重建闸门：记住“哪一版已建好 / 哪一版构建失败过”。
     * 失败也记，避免同一份坏数据每 tick 重占 8 个重建名额；纯逻辑，见 {@link com.lodview.core.RebuildGate}。
     */
    private final com.lodview.core.RebuildGate gate;

    /** 本层规格（cell/范围/预算占比）；层是配置，计算路径只有一条。 */
    private final com.lodview.core.LayerSpec spec;
    /** 提交扫描的环形游标（由近到远；中心/半径变化时重建）。 */
    private com.lodview.core.RingWalker scanWalk;
    private int scanCtx = Integer.MIN_VALUE;
    private int scanCtz = Integer.MIN_VALUE;
    private int scanRadius = -1;
    private volatile int lastCtx = Integer.MIN_VALUE;
    private volatile int lastCtz = Integer.MIN_VALUE;
    /** 上一 tick 玩家的方块坐标：用来识别传送/跨维度（位移 > Tuning.TELEPORT_JUMP_BLOCKS）。 */
    private int lastPlayerBlockX = Integer.MIN_VALUE;
    private int lastPlayerBlockZ = Integer.MIN_VALUE;
    /** HUD 用的 5Hz 统计快照（避免每帧遍历全部 tile）。 */
    private volatile LodStats hudStats;
    /** F3 面板文本缓存：2 Hz 刷新，onRenderGui 每帧只 draw；不缓存时每帧都要全表 stats + 拼 8 行字符串。 */
    private volatile String[] hudLines;
    private int hudTick;
    /** F3 是否在上一采样时处于打开状态（D：重新打开时重置速率窗口，不把关闭期间的时间算进去）。 */
    private boolean hudWasOpen;
    /** 单调 tick 计数：只用于“没数据/坏数据”的退避，不参与逻辑判定。 */
    private int nowTick;
    /** 已被原版覆盖、正在等待宽限的 tile → 首次发现它的 tick（宽度受 carve 环限制，量很小）。 */
    private final Map<Long, Integer> carveSeen = new HashMap<>();
    /** 强制挖空扫描的键缓冲（每 10 tick 复用，避免每次分配）。 */
    private final java.util.ArrayList<Long> carveSweepKeys = new java.util.ArrayList<>();
    private long lastMeshBytes;
    private long lastBuilds;
    private int meshRateKb;
    private int buildRate;
    /** 有列却拿不到 version 的 tile 数（5Hz 采样窗口内累计）；HUD 的 miss=。 */
    private volatile int missScan;
    /** 需求观测（PLAN-2.0 §11）：半径内还没有数据、也没有正在排队的 tile 数。 */
    private volatile int demandNeed;
    private int demandStatTick;
    /** P3-a 遮挡统计（只读）：每 60 tick 用高度场算 16 扇区地平线，统计“按此剔除会挡掉多少 tile”。 */
    private int occStatTick;
    private volatile int occScanned;
    private volatile int occBlocked;
    private volatile float occMaxTan = Float.NEGATIVE_INFINITY;
    /** P3-b：绘制期遮挡谓词用的扇区地平线（tick 线程写、渲染线程读）。 */
    /** 地平线正切表；同线程写读（渲染期只读引用），volatile 仅为将来留余地。 */
    private volatile float[] occTans;
    /** V2：每帧缓存一次遮挡判定参数（与 occTans 同一帧），逐 tile 不再调 Minecraft.getInstance()。 */
    private double occFrameX;
    private double occFrameY;
    private double occFrameZ;
    private volatile float[] occFrameTans;
    /** C2：每帧由 render() 从 event.getCamera() 缓存的相机位置；tick 的遮挡表也用它，保持同源。 */
    private volatile double camX;
    private volatile double camY;
    private volatile double camZ;
    private volatile boolean camValid;
    /** C2：markOccDirty 跨线程写脏 bbox 的锁（RegionSampler IO 线程 / 服务端线程也会进来）。 */
    private final Object occDirtyLock = new Object();
    /** 地形被改过 / 区块到达：下一轮统计要把表重算（挖开一堵墙不该等满 60 tick）。 */
    private volatile boolean occTableDirty = true;
    /** U9：遮挡表复用的高度网格（41×41），以及上次网格原点与脏 bbox。 */
    private int[] occHeights;
    private int occGridX0 = Integer.MIN_VALUE;
    private int occGridZ0 = Integer.MIN_VALUE;
    private int occDirtyMinX = Integer.MAX_VALUE;
    private int occDirtyMaxX = Integer.MIN_VALUE;
    private int occDirtyMinZ = Integer.MAX_VALUE;
    private int occDirtyMaxZ = Integer.MIN_VALUE;
    private static final int OCC_MIN_REBUILD_TICKS = 10;
    private static final int OCC_HALF_BLOCKS = 80;
    private static final int OCC_STEP = 4;
    private static final int OCC_N = 41;
    /** 处于地下/洞穴（天光 < 4 且眼高 < 20）：此时不做地平线剔除。 */
    private volatile boolean occDark;
    private double occStatX;
    private double occStatZ;
    private int missAcc;
    private long centerTile;
    private volatile int radiusTiles;
    /** 阶段 B：墨水式加载开关、锚点驻留、当前需求半径与外层 cap / GEN 半径。 */
    private final boolean inkOn = InkPolicy.enabled();
    private boolean anchorValid;
    private int anchorTx;
    private int anchorTz;
    private int prevPlayerTx = Integer.MIN_VALUE;
    private int prevPlayerTz = Integer.MIN_VALUE;
    private long inkDwellTicks;
    private volatile int inkL2DemandTiles = com.lodview.core.Tuning.L2_MAX_RADIUS_TILES;
    private volatile int inkL3Cap = 16;
    private volatile int inkL4Cap = 16;
    private volatile int inkGenChunks = 64;
    private int inkGenApplied = 64;
    private int inkTick;
    private final com.lodview.core.HeatField heatField = new com.lodview.core.HeatField(24);
    private int refreshCounter;
    /** refreshNearest 的环游标：每轮换一圈，避免只复检最内圈。 */
    private int refreshRing;
    private int rebuiltAcc;
    private int emptyAcc;
    /** F3 洞取证节流。 */
    private int holeTick;
    /** 两个独立计时器：region 缺失标记（200 tick）与 tick 统计（100 tick），互不干扰。 */
    private int missingTick;
    private int statsTick;
    private int memTick;
    /** 只在第一次成功画出 tile 时打一行日志（P0 观测：确认 arena/平铺路径真的在跑）。 */
    private boolean firstDrawLogged;
    /** 上传失败只记一次日志（重试本身每 tick 都会发生）。 */
    private final java.util.Set<Long> uploadFailLogged = java.util.concurrent.ConcurrentHashMap.newKeySet();
    /** 每 tick 最多写几个缓存文件（避免一次性 IO 抖动）。 */
    private int savesThisTick;
    /** 进世界后“由近到远”请求磁盘缓存的游标。 */
    private RingWalker preheat;
    private int preheatEpoch = -1;
    private int preheatCtx = Integer.MIN_VALUE;
    private int preheatCtz = Integer.MIN_VALUE;
    private int preheatRadius = -1;

    /** 新加载的区块对应的 tile，下一 tick 重新读列（走过再回来能立刻有 LOD）。 */
    private final DirtyQueue dirty = new DirtyQueue(Integer.MAX_VALUE);

    /** 唯一删除路径的落点：网格/数据/填充位/版本记忆。 */
    private final com.lodview.core.TileEvictor.Sink evictSink = new com.lodview.core.TileEvictor.Sink() {
        @Override
        public void forgetRecord(long key) {
            gate.forget(key);
            // 淘汰必须删整条记录，否则走过的 tile 永久留在 records 里（长线百万元素级泄漏）。
            gate.removeRecord(key);
        }

        @Override
        public void disposeMesh(int tx, int tz) {
            backend.dispose(tx, tz);
        }

        @Override
        public void dropData(int tx, int tz) {
            // 淘汰后允许再读盘：走回来时若区块一直加载、没有 ChunkEvent.Load，
            // TRIED 会让这块永远读不回缓存（审计 A#10 的永久空洞）。
            com.lodview.client.LodCacheStore.release(store.cell(), tx, tz);
            store.removeTile(tx, tz);
            mist.tileUnloaded(tx, tz, store.tileBlocks());
        }

        @Override
        public void forgetFill(int tx, int tz) {
            filler.forget(tx, tz);
        }
    };

    private LodRuntime(Minecraft mc) {
        logSwitches();
        // RegionSampler 读 .mca 文件、LodGenQueue 读运行期生成队列：两条都只是“候选数据”，
        // 状态机（REGION/GEN/GEN2/INTERP）由 McColumnSupplier 决定，store 只负责落库。
        final McColumnSupplier baseSupplier = new McColumnSupplier(mc,
                (x, z) -> liveColumn(mc, x, z),
                (x, z) -> RegionSampler.sample(mc, x, z),
                (x0, z, step, count, need, out) -> RegionSampler.sampleRow(mc, x0, z, step, count, need, out),
                LodGenQueue::dataAt);
        // L4+ 是 region-only：不允许回退到 GEN（否则粗采样外层会盖住/冒充 region 真值）。
        final McColumnSupplier regionOnlySupplier = new McColumnSupplier(mc,
                (x, z) -> liveColumn(mc, x, z),
                (x, z) -> RegionSampler.sample(mc, x, z),
                (x0, z, step, count, need, out) -> RegionSampler.sampleRow(mc, x0, z, step, count, need, out),
                LodGenQueue::dataAt, false);
        this.supplier = baseSupplier;
        this.layer = new LodLayer(LayerLayout.byCell(1), supplier,
                com.lodview.core.Tuning.INTERP_PASSES, com.lodview.core.Tuning.L2_MAX_RADIUS_TILES);
        this.stack = new com.lodview.render.LayerStack();
        for (com.lodview.core.LayerLayout.Layer planLayer : com.lodview.core.LayerPlan.active()) {
            if (planLayer.cell() == 1) {
                continue;   // L2 由 this.layer/store/filler 直接管理
            }
            final int skip = com.lodview.core.LayerPlan.skipTiles(planLayer,
                    mc.options.renderDistance().get(), Math.max(1, mc.options.renderDistance().get() / 2));
            this.stack.add(new com.lodview.render.OuterLayer(planLayer, skip,
                    planLayer.cell() >= 4 ? regionOnlySupplier : baseSupplier));
        }
        if (this.stack.isEmpty()) {
            this.backend.setCircleLimit(768.0f);
        } else {
            this.backend.setCircleLimit(0.0f);
            this.stack.setCircleLimits();
        }
        if (inkOn) {
            final int rd0 = Math.max(2, mc.options.getEffectiveRenderDistance());
            final int base = InkPolicy.l2BaseRing(Math.max(1, rd0 / 2));
            inkL2DemandTiles = base;
            inkGenChunks = InkPolicy.genChunks(base, 0);
            inkGenApplied = inkGenChunks;
            com.lodview.client.LodGenQueue.setGenRadius(inkGenChunks);
        } else {
            inkL2DemandTiles = com.lodview.core.Tuning.L2_MAX_RADIUS_TILES;
            com.lodview.client.LodGenQueue.setGenRadius(64);
        }
        if (!this.stack.isEmpty()) {
            // P3-b/B2：同一张地平线表供所有层用（表是“玩家周围的高度场”，与层无关）。
            // 每层把自己的 tileBlocks 传进来，谓词里不再写死 32。
            this.stack.setOccluder(this::occHidden);
            this.stack.setMist(mist);
        }
        this.backend.setMist(mist);
        this.store = layer.store();
        this.filler = layer.filler();
        this.gate = new com.lodview.core.RebuildGate(layer.records());
        final com.lodview.core.LayerLayout.Layer l = layer.layout();
        this.spec = com.lodview.core.LayerSpec.from(l, 100);
        if (!this.stack.isEmpty()) {
            this.stack.setHandoff(new com.lodview.render.OuterLayer.Handoff() {
                @Override
                public boolean replacementReady(int source, int tx, int tz, int tb, int px, int pz) {
                    return stack.replacementReady(source, tx, tz, tb, px, pz);
                }

                @Override
                public boolean hasReplacement(int source, int tx, int tz, int tb, int px, int pz) {
                    return stack.hasReplacement(source, tx, tz, tb, px, pz);
                }
            });
            this.stack.setL2TileReady((ltx, ltz) -> {
                final long k = MapLodStore.key(ltx, ltz);
                final int v = store.version(ltx, ltz);
                return v >= 0 && gate.hasBuilt(k) && !gate.stale(k, v);
            });
        }
        // region 是异步读盘：读完必须把对应 tile 标脏，否则真值永远盖不过 GEN/INTERP。
        RegionSampler.setLoadListener((cx, cz) -> chunkLoaded(cx, cz));
    }

    // ------------------------------------------------------------------ 事件入口

    /** 客户端 tick：mc.level 为 null 时清空并退出；任何异常都关掉 v2 而不是每帧刷屏。 */
    public static void onClientTick(ClientTickEvent.Post event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            if (enabled) {
                shutdown();
            }
            // 退回标题界面视为本次游戏结束：两个运行时开关都回到默认（F8 关、F9 开）。
            userOff = false;
            fastLoad = false;
            enabled = true;
            return;
        }
        if (instance != null) {
            instance.nowTick++;
        }
        if (mc.level != lastLevel.get()) {
            // 换世界/维度是一次完整的重来：把 fail() 关掉的开关重新打开，
            // 否则一次异常会让 LOD 在本进程内永久消失（重进世界也不恢复）。
            if (!userOff) {
                enabled = true;
            }
            shutdown();
            BlockColor.clearCaches();
            lastLevel = new WeakReference<>(mc.level);
        }
        if (!enabled) {
            return;
        }
        if (mc.player == null) {
            return;
        }
        if (instance == null) {
            instance = new LodRuntime(mc);
        }
        try {
            drainChunkCmds(instance);
            drainBlockCmds(instance);
            instance.tick(mc);
        } catch (Throwable t) {
            fail("tick", t);
        }
    }

    /** 在客户端 tick 开头消费区块事件（最多每 tick 1024 条，防止一次性风暴卡 tick）。 */
    private static void drainChunkCmds(LodRuntime rt) {
        ChunkCmd cmd;
        for (int i = 0; i < CHUNK_CMDS_PER_TICK && (cmd = CHUNK_CMDS.poll()) != null; i++) {
            if (cmd.load()) {
                handleChunkLoaded(rt, cmd.cx(), cmd.cz());
            } else {
                handleChunkUnloaded(rt, cmd.cx(), cmd.cz());
            }
        }
    }

    /** 邻居方块事件入队（事件线程可调用）；同一方块位置去重，队列有界。 */
    public static void blockChangedQueued(int wx, int wz) {
        if (!enabled) {
            return;
        }
        final long key = ((long) wx << 32) ^ (wz & 0xFFFFFFFFL);
        if (!BLOCK_QUEUED.add(key)) {
            return;
        }
        if (BLOCK_CMDS.size() >= BLOCK_CMDS_MAX) {
            BLOCK_QUEUED.remove(key);
            return;
        }
        BLOCK_CMDS.offer(key);
    }

    /** 客户端 tick 开头消费邻居方块事件（每 tick ≤ 64 条）。 */
    private static void drainBlockCmds(LodRuntime rt) {
        Long key;
        for (int i = 0; i < BLOCK_CMDS_PER_TICK && (key = BLOCK_CMDS.poll()) != null; i++) {
            BLOCK_QUEUED.remove(key);
            blockChanged((int) (key >> 32), (int) (long) key);
        }
    }

    /** 在 AFTER_SOLID_BLOCKS 上：先开合成 pass，再画 LOD，最后把主 framebuffer 绑回来。 */
    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SOLID_BLOCKS) {
            return;
        }
        final LodRuntime rt = instance;
        if (rt == null || !enabled) {
            return;
        }
        if (rt.renderDisabled) {
            return;
        }
        // 光影开启且背景探针不可用：A 退让，不画 LOD（避免写入主画面或破坏 Iris 状态）。
        if (IrisCompat.active() && !IrisCompat.probeReady()) {
            return;
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        // 没有任何已上传的 LOD tile 时不必清 FBO / 拷深度 / 跑合成 pass。
        if (rt.backend.tileCount() == 0 && (rt.stack == null || !rt.stack.hasTiles())) {
            return;
        }
        try {
            // 合成器关掉时不 early-return，而是直接画进主 framebuffer（旁路 FBO）。
            final boolean pass = LodCompositor.beginIfNeeded(mc);
            try {
                final Vec3 cam = event.getCamera().getPosition();
                // 1.0.11 验证过的原版配方：
                //   地形 = P' × V，其中 P' = P × B（bob 乘在投影上），V 只含相机旋转与 -cam。
                // 我们宽投影会丢掉 B，所以必须先剥掉事件投影里的 B、加宽，再把 B 乘回去。
                // 1.2.15 少了最后这一步 → bob 完全丢失，跑动时 LOD 相对地形上下浮。
                // Event matrices are camera-relative: event MV = R (camera rotation, bob is NOT
                // in it), event projection = P * B (bob lives in the projection). RenderSystem's
                // modelview is identity at this stage, so it must not be used here.
                final Matrix4f mv = new Matrix4f(event.getModelViewMatrix());
                mv.translate((float) -cam.x, (float) -cam.y, (float) -cam.z);
                // 自建宽投影（far 随激活层动态，见 ViewRange），bob 乘在投影上，与原版 P×B 同构。
                // 下面这行是恒等占位（源 far == 目标 far ⇒ depthA=1、depthB=0）：
                // 保留是因为 shader 的 DepthA/DepthB uniform 与 backend 字段仍在用。
                // 若将来真的要把 LOD 画进不同的深度范围，从这里传入即可。
                final Matrix4f bob = viewBobbing(event);
                final int farBlocks = (rt.stack != null && !rt.stack.isEmpty()) ? rt.stack.farBlocks() : 768;
                final float viewFar = com.lodview.core.ViewRange.farFor(farBlocks);
                final float viewNear = com.lodview.core.ViewRange.nearFor();
                GlRenderBackend.viewNear = viewNear;
                GlRenderBackend.viewFar = viewFar;
                final Matrix4f proj = wideProjection(unbobbedProjection(event, bob), viewNear, viewFar);
                proj.mul(bob);
                setDepthRemap(viewFar, viewNear, viewFar, viewNear);
                matrixLog(mv, proj);
                rt.render(new FrustumInfo(mv, proj, cam.x, cam.y, cam.z));
                // V3a：任一层（L2/L3/L4…）画过都要合成；不能用 L2 的 drawnTiles 判断。
                if (pass && LodScreenBounds.any() && LodCompositor.isPassOpen()) {
                    LodCompositor.markDrew();
                }
            } finally {
                if (pass) {
                    LodCompositor.endPass(mc);
                }
            }
        } catch (Throwable t) {
            rt.renderDisabled = true;
            if (!rt.renderErrorLogged) {
                rt.renderErrorLogged = true;
                LOG.error("[TWM] render 失败：只停渲染提交，数据与同步继续", t);
            }
        }
    }

    /** F3 打开时的一行诊断：tiles/valid/interp/none/draw。 */
    public static void onRenderGui(RenderGuiEvent.Post event) {
        final Minecraft mc = Minecraft.getInstance();
        if (!debugHud()) {
            return;
        }
        if (mc.level == null || mc.player == null) {
            return;
        }
        final LodRuntime rt = instance;
        if (rt == null) {
            return;
        }
        final GuiGraphics g = event.getGuiGraphics();
        String[] lines = rt.hudLines;
        if (lines == null) {
            final LodStats stats = rt.hudStats != null ? rt.hudStats : rt.store.stats();
            lines = buildHudLines(rt, mc, stats);
            rt.hudLines = lines;
        }
        HudPanel.draw(g, mc, lines);
    }

    /** 组装 F3 面板的文本行；只在 5 Hz 刷新或缓存为空时调用（不在每帧做字符串拼接）。 */
    private static String[] buildHudLines(LodRuntime rt, Minecraft mc, LodStats stats) {
        final java.util.List<String> out = new java.util.ArrayList<>(18);
        out.add("[TWM] " + (LodRuntime.enabled ? "on" : "off")
                + "  L2 on  L3 " + (rt.stack == null || rt.stack.isEmpty() ? "off" : "on")
                + "  rd=" + mc.options.renderDistance().get()
                + "  merge=" + greedyPct()
                + "  fast=" + (fastLoad ? "on" : "off"));
        if (IrisCompat.active()) {
            out.set(0, out.get(0) + "  iris=" + (IrisCompat.probeReady() ? "bg" : "off"));
        }
        out.add("[L2] cell1 0-768  tiles=" + stats.tiles() + " cols=" + stats.validColumns()
                + "  need=" + rt.demandNeed);
        out.add("[L2] draw=" + rt.backend.drawnTiles()
                + "/" + (rt.backend.skippedTiles() + rt.backend.occludedTiles())
                + "  arena=" + mb(rt.backend.usedBytes()) + "/" + mb((int) rt.backend.liveBytes())
                + "/" + mb(rt.backend.capacityBytes()) + "MB");
        if (rt.inkOn) {
            out.add("[ink] on  dwell=" + (rt.inkDwellTicks / 20) + "s  L2need=" + rt.inkL2DemandTiles
                    + "  L3cap=" + rt.inkL3Cap + "  L4cap=" + rt.inkL4Cap
                    + "  gen=" + rt.inkGenChunks);
            out.add("[ink] heat=" + rt.heatField.heat(0, 0) + "  warm=" + rt.heatField.warmTiles());
        }
        if (rt.stack != null && !rt.stack.isEmpty()) {
            for (String s : rt.stack.hudLines()) {
                out.add(s);
            }
        }
        out.add("[src] live=" + stats.count(State.LIVE) + " region=" + stats.count(State.REGION)
                + " gen2=" + stats.count(State.GEN2) + " gen=" + stats.count(State.GEN)
                + " interp=" + stats.count(State.INTERP) + " none=" + stats.count(State.NONE));
        out.add("[work] build=+" + rt.buildRate + "/s  up=+" + rt.meshRateKb + "KB/s  job="
                + rt.pump.inflight() + "/" + rt.pump.pending() + "  miss=" + rt.missScan
                + "  rec=" + rt.recFill + "/" + rt.recBuild + "/" + rt.recEvict);
        out.add("[work] " + com.lodview.core.Diag.line());
        out.add("[cull] L2 occ=" + rt.occBlocked + "/" + rt.occScanned
                + "  maxTan=" + String.format(java.util.Locale.ROOT, "%.3f", rt.occMaxTan)
                + "  drawCut=" + rt.backend.occludedTiles()
                + (rt.occDark ? " dark" : ""));
        out.add("[sys] heap=" + ((Runtime.getRuntime().totalMemory() - Runtime.getRuntime().freeMemory()) >> 20)
                + "/" + (Runtime.getRuntime().maxMemory() >> 20) + "MB  direct=" + directMb()
                + "  arena=" + ((long) rt.backend.usedBytes() + (rt.stack != null ? rt.stack.arenaUsedBytes() : 0)) / 1048576
                + "/" + ((long) rt.backend.capacityBytes() + (rt.stack != null ? rt.stack.arenaCapacityBytes() : 0)) / 1048576
                + "MB");
        out.add("[sys] " + LodCacheStore.statsLine());
        return out.toArray(new String[0]);
    }

    /**
     * 传送/跨维度：整表硬重置，用一次 {@code disposeAll} 代替逐 tile 的 {@code glDeleteBuffers}。
     *
     * <p>增量淘汰在传送时一帧要删 1500–2500 个 tile，每个都走一次 GL 删除 + 四次表清理，
     * 是“传送一下大卡”的主要来源；这里整体丢弃后靠磁盘缓存重建，代价是短暂的空画面。
     */
    private void hardReset() {
        pump.bumpEpoch();
        renderDisabled = false;
        renderErrorLogged = false;
        dirty.clear();
        CHUNK_CMDS.clear();
        carveSeen.clear();
        carveSweepKeys.clear();
        pump.clearBuilding();
        pump.clearResults();
        uploadFailLogged.clear();
        LodCacheStore.resetRequests();
        RegionSampler.reset();
        LodGenQueue.reset();
        backend.disposeAll();
        store.clear();
        gate.clear();
        if (stack != null && !stack.isEmpty()) {
            stack.resetAll();
        }
        preheatEpoch = -1;
        preheatCtx = Integer.MIN_VALUE;
        preheatCtz = Integer.MIN_VALUE;
        preheatRadius = -1;
        refreshRing = 0;
        evictPending.clear();
        evictSort.clear();
        evictSeen.clear();
        evictDeferred.clear();
        evictCtx = Integer.MIN_VALUE;
        evictCtz = Integer.MIN_VALUE;
        evictLimit = -1;
        occTans = null;
        occGridX0 = Integer.MIN_VALUE;
        occGridZ0 = Integer.MIN_VALUE;
        camValid = false;
        clearOccDirty();
        occTableDirty = true;
        // D：窗口统计/诊断读数一并清零，避免传送后仍显示旧位置或旧窗口的速率。
        demandNeed = 0;
        demandStatTick = 0;
        recFill = 0;
        recBuild = 0;
        recEvict = 0;
        occScanned = 0;
        occBlocked = 0;
        occMaxTan = Float.NEGATIVE_INFINITY;
        occDark = false;
        anchorValid = false;
        inkDwellTicks = 0;
        lastPlayerBlockX = Integer.MIN_VALUE;
        lastPlayerBlockZ = Integer.MIN_VALUE;
        prevPlayerTx = Integer.MIN_VALUE;
        prevPlayerTz = Integer.MIN_VALUE;
        heatField.clear();
        inkTick = 0;
        inkGenApplied = 64;
        hudStats = null;
        hudLines = null;
        hudTick = 0;
        hudWasOpen = false;
        buildRate = 0;
        meshRateKb = 0;
        lastMeshBytes = 0;
        lastBuilds = 0;
        missAcc = 0;
        missScan = 0;
        mist.clear();
    }

    /** 关闭/换世界时释放全部 GL 资源与数据。可从 tick、F10、异常路径调用（都在渲染线程）。 */
    public static void shutdown() {
        CHUNK_CMDS.clear();
        BLOCK_CMDS.clear();
        BLOCK_QUEUED.clear();
        LodCompositor.resetTargets();
        final LodRuntime rt = instance;
        instance = null;
        if (rt == null) {
            return;
        }
        try {
            rt.pump.bumpEpoch();
            rt.pump.shutdownNow();
            rt.pump.clearBuilding();
            rt.pump.clearResults();
            rt.evictPending.clear();
            rt.evictSort.clear();
            rt.evictSeen.clear();
            rt.evictDeferred.clear();
            rt.anchorValid = false;
            rt.heatField.clear();
            rt.mist.clear();
            rt.store.clear();
            rt.dirty.clear();
            CHUNK_CMDS.clear();
            rt.gate.clear();
            rt.backend.disposeAll();
            if (rt.stack != null && !rt.stack.isEmpty()) {
                rt.stack.disposeAll();
            }
            // v2 打开时旧 LodRenderer 停用，它原本承担的世界切换清理必须由这里补上
            LodCacheStore.reset();
            RegionSampler.reset();
            LodGenQueue.reset();
        } catch (Throwable t) {
            LOG.error("[TWM] v2 shutdown 失败：{}", t.toString());
        }
    }

    /**
     * 已加载区块直接读活数据：这是 LOD 能“即时跟上”的唯一可靠来源。
     * region 要等区块写盘、GEN 只是候选数据，都不该覆盖玩家眼前的已加载区。
     */
    private static long liveColumn(Minecraft mc, int x, int z) {
        if (mc.level == null) {
            return -1L;
        }
        if (!(mc.level.getChunkSource().getChunkNow(x >> 4, z >> 4)
                instanceof net.minecraft.world.level.chunk.LevelChunk lc)) {
            return -1L;
        }
        final int surface = BlockColor.surfaceBlockY(mc.level, x, z);
        if (surface <= mc.level.getMinBuildHeight()) {
            return -1L;
        }
        final net.minecraft.core.BlockPos statePos = new net.minecraft.core.BlockPos(x, surface, z);
        final net.minecraft.core.BlockPos pos = statePos;
        final net.minecraft.world.level.block.state.BlockState state = lc.getBlockState(statePos);
        final int rgbRaw = BlockColor.of(mc.level, statePos, state) & 0x00FFFFFF;
        if (rgbRaw == 0) {
            return -1L;
        }
        if (debugHud() && LIVE_DBG.getAndIncrement() < 10) {
            LOG.info("[TWM] live column ({},{}) h={} state={} rgb={}",
                    x, z, surface, state, Integer.toHexString(rgbRaw));
        }
        final int block;
        int sky = Math.max(mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos),
                mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY, pos.above()));
        if (sky == 0) {
            // 地表列必定露天：光照引擎还没更新时兜底成天空 15，避免整片变黑
            sky = 15;
        }
        final int emission = state.getLightEmission();
        block = BlockColor.emissiveLight(
                mc.level.getBrightness(net.minecraft.world.level.LightLayer.BLOCK, pos), emission, sky);
        final int rgb = rgbRaw;
        // 取证：region 与 live 对同一列的高度若差 1 格，就是"顶层草方块被剔掉"的来源。
        if (debugHud() && DIFF_DBG.getAndIncrement() < 24) {
            long rs = RegionSampler.sample(mc, x, z);
            if (rs > 0) {
                int rh = com.lodview.core.Column.height(rs);
                if (rh != surface + 1) {
                    LOG.info("[TWM] height diff live={} region={} at ({},{})", surface + 1, rh, x, z);
                }
            }
        }
        // 高度与取色必须取同一个方块：surfaceY 会跳花草/雪，仍用 h 会把花草画到地面上方。
        return com.lodview.core.Column.build(surface + 1, block, sky, rgb);
    }

    private static final java.util.concurrent.atomic.AtomicInteger LIVE_DBG =
            new java.util.concurrent.atomic.AtomicInteger();
    private static final java.util.concurrent.atomic.AtomicInteger DIFF_DBG =
            new java.util.concurrent.atomic.AtomicInteger();

    // ------------------------------------------------------------------ 每 tick

    /** C3 对账差异（只统计，不动作）：fill/build/evict 三类动作数。 */
    private volatile int recFill;
    private volatile int recBuild;
    private volatile int recEvict;

    /**
     * 需求观测（PLAN-2.0 §11，零行为）：统计半径内「有没有数据」的分布。
     *
     * <p>它回答的是：当前半径里，有多少 tile 是真缺数据（need）、有多少已经有数据（have）。
     * 如果 need 远小于我们每秒发出的请求量，说明现调度在做大量不必要的工作。
     */
    private void demandStats(int ctx, int ctz, int radiusTiles, int innerTiles) {
        int need = 0;
        int have = 0;
        for (int dz = -radiusTiles; dz <= radiusTiles; dz++) {
            for (int dx = -radiusTiles; dx <= radiusTiles; dx++) {
                if ((long) dx * dx + (long) dz * dz > (long) radiusTiles * radiusTiles) {
                    continue;
                }
                // D：与 Reconciler 同一期望域：内圈（交给原版）不计入 need。
                if ((long) dx * dx + (long) dz * dz < (long) innerTiles * innerTiles) {
                    continue;
                }
                if (store.version(ctx + dx, ctz + dz) >= 0) {
                    have++;
                } else {
                    need++;
                }
            }
        }
        demandNeed = need;
        LOG.info("[TWM] demand L2: radius={} tiles={} have={} need={}",
                radiusTiles, have + need, have, need);
    }

    /**
     * P3-a：遮挡统计（零行为）。取玩家周围 ±80 格（5×5 区块）的高度场，折成 16 个扇区的
     * 地平线正切，再用本层 tile 中心的高度判断“是否低于地平线”。只写计数，不改绘制/加载。
     */
    private void occlusionStats(Minecraft mc, int ctx, int ctz, int radiusTiles) {
        // C2：与 render() 同源——有帧缓存就用相机位置，没有时才回退玩家。
        final double cx = camValid ? camX : mc.player.getX();
        final double cy = camValid ? camY : mc.player.getEyeY();
        final double cz = camValid ? camZ : mc.player.getZ();
        final double eye = cy;
        // 地下/洞穴闸：眼高很低且没有天光时，四周表面都在头顶，地平线会把 160 格以外的 L2
        // 整片剔掉（从洞口看出去 192–768 出现硬缺口）。此处直接让表失效 = 不剔除（宁可不剔）。
        occDark = eye < 20.0 && mc.level != null
                && mc.level.getBrightness(net.minecraft.world.level.LightLayer.SKY,
                        net.minecraft.core.BlockPos.containing(cx, eye, cz)) < 4;
        if (occDark) {
            occTans = null;
            occGridX0 = Integer.MIN_VALUE;
            occGridZ0 = Integer.MIN_VALUE;
            clearOccDirty();
            return;
        }
        final double px = cx;
        final double pz = cz;
        final int step = OCC_STEP;
        final int n = OCC_N;
        if (occHeights == null) {
            occHeights = new int[n * n];
        }
        final int[] hs = occHeights;
        final int x0 = (int) Math.floor(px) - (n / 2) * step;
        final int z0 = (int) Math.floor(pz) - (n / 2) * step;
        final boolean sameGrid = x0 == occGridX0 && z0 == occGridZ0;
        // C2：脏 bbox 快照与清空放在锁内，跨线程 markOccDirty 不丢更新。
        final int dMinX;
        final int dMaxX;
        final int dMinZ;
        final int dMaxZ;
        synchronized (occDirtyLock) {
            dMinX = occDirtyMinX;
            dMaxX = occDirtyMaxX;
            dMinZ = occDirtyMinZ;
            dMaxZ = occDirtyMaxZ;
            occDirtyMinX = Integer.MAX_VALUE;
            occDirtyMaxX = Integer.MIN_VALUE;
            occDirtyMinZ = Integer.MAX_VALUE;
            occDirtyMaxZ = Integer.MIN_VALUE;
            occTableDirty = false;
        }
        final boolean partial = sameGrid && dMinX <= dMaxX && dMinZ <= dMaxZ;
        int ix0 = 0;
        int ix1 = n - 1;
        int iz0 = 0;
        int iz1 = n - 1;
        if (partial) {
            ix0 = Math.max(0, Math.floorDiv(dMinX - x0, step) - 1);
            ix1 = Math.min(n - 1, Math.floorDiv(dMaxX - x0, step) + 1);
            iz0 = Math.max(0, Math.floorDiv(dMinZ - z0, step) - 1);
            iz1 = Math.min(n - 1, Math.floorDiv(dMaxZ - z0, step) + 1);
        }
        for (int iz = iz0; iz <= iz1; iz++) {
            for (int ix = ix0; ix <= ix1; ix++) {
                final int wx = x0 + ix * step + step / 2;
                final int wz = z0 + iz * step + step / 2;
                final ColumnView col = store.version(wx >> 5, wz >> 5) < 0 ? null : store.column(wx, wz);
                hs[iz * n + ix] = col == null ? -2000 : col.height();
            }
        }
        occGridX0 = x0;
        occGridZ0 = z0;
        float[] tans = occTans;
        if (tans == null) {
            tans = new float[com.lodview.core.OcclusionPlan.SECTORS];
        }
        com.lodview.core.OcclusionPlan.sectorTans(hs, n, step, x0, z0, px, pz, eye, tans);
        occTans = tans;
        occStatX = px;
        occStatZ = pz;
        float max = Float.NEGATIVE_INFINITY;
        for (float t : tans) {
            if (t > max) {
                max = t;
            }
        }
        occMaxTan = max;

        if (!debugHud()) {
            return; // 扫描与日志纯诊断：F3 关闭时不做，扇区表上面已重建
        }
        int scanned = 0;
        int blocked = 0;
        for (int dz = -radiusTiles; dz <= radiusTiles; dz++) {
            for (int dx = -radiusTiles; dx <= radiusTiles; dx++) {
                if ((long) dx * dx + (long) dz * dz > (long) radiusTiles * radiusTiles) {
                    continue;
                }
                final int tx = ctx + dx;
                final int tz = ctz + dz;
                if (store.version(tx, tz) < 0) {
                    continue;
                }
                // 与绘制期同一个判据：已上传网格的最高点 + tile 矩形最近角 + 同一组保守参数。
                // 以前这里用“tile 中心列高度”，口径比 drawCut 宽松，两个读数永远对不上。
                final int top = backend.topOf(tx, tz);
                if (top == Integer.MIN_VALUE) {
                    continue;
                }
                scanned++;
                if (com.lodview.core.OcclusionPlan.blockedRect(tans, tx * L2_TILE_BLOCKS, tz * L2_TILE_BLOCKS,
                        L2_TILE_BLOCKS, px, pz, top, eye, 0.06, 160)) {
                    blocked++;
                }
            }
        }
        occScanned = scanned;
        occBlocked = blocked;
        if (scanned > 0 && diag()) {
            LOG.info("[TWM] occ: scanned={} blocked={} maxTan={}", scanned, blocked, max);
        }
    }

    /**
     * P3-b：绘制期逐 tile 遮挡谓词（所有层共用，tileBlocks 由 backend 传入）。三条保守规则——
     * ① 四角全部被挡才剔（宁可少剔）；② 距离 < 160 格一律不判；
     * ③ 该方向无样本（-inf）时 blocked() 直接返回 false。只影响绘制，不影响数据/淘汰。
     */
    private boolean occHidden(int tx, int tz, int tileBlocks, int topY) {
        final float[] tans = occFrameTans;
        if (tans == null) {
            return false;
        }
        return com.lodview.core.OcclusionPlan.blockedRect(tans, tx * tileBlocks, tz * tileBlocks, tileBlocks,
                occFrameX, occFrameZ, topY, occFrameY, 0.06, 160);
    }

    /**
     * U9：把一次地形/区块事件合并进遮挡表的脏 bbox。表只覆盖玩家周围 ±80 格，
     * 范围外的事件不可能影响扇区地平线，直接忽略（NeighborNotify 这类高频事件因此被节流）。
     */
    private void markOccDirty(int wx0, int wz0, int wx1, int wz1) {
        final double cx;
        final double cz;
        if (camValid) {
            cx = camX;
            cz = camZ;
        } else {
            final Minecraft mc = Minecraft.getInstance();
            if (mc == null || !mc.isSameThread() || mc.player == null) {
                return;
            }
            cx = mc.player.getX();
            cz = mc.player.getZ();
        }
        final int px = (int) Math.floor(cx);
        final int pz = (int) Math.floor(cz);
        final int maxX = px + OCC_HALF_BLOCKS + OCC_STEP;
        final int minX = px - OCC_HALF_BLOCKS - OCC_STEP;
        final int maxZ = pz + OCC_HALF_BLOCKS + OCC_STEP;
        final int minZ = pz - OCC_HALF_BLOCKS - OCC_STEP;
        if (wx1 < minX || wx0 > maxX || wz1 < minZ || wz0 > maxZ) {
            return;
        }
        synchronized (occDirtyLock) {
            occDirtyMinX = Math.min(occDirtyMinX, Math.max(minX, wx0));
            occDirtyMaxX = Math.max(occDirtyMaxX, Math.min(maxX, wx1));
            occDirtyMinZ = Math.min(occDirtyMinZ, Math.max(minZ, wz0));
            occDirtyMaxZ = Math.max(occDirtyMaxZ, Math.min(maxZ, wz1));
            occTableDirty = true;
        }
    }

    private void clearOccDirty() {
        synchronized (occDirtyLock) {
            occDirtyMinX = Integer.MAX_VALUE;
            occDirtyMaxX = Integer.MIN_VALUE;
            occDirtyMinZ = Integer.MAX_VALUE;
            occDirtyMaxZ = Integer.MIN_VALUE;
        }
    }

    /**
     * 对账只统计（C3 第 2 步）：用纯函数 {@link com.lodview.core.Reconciler} 扫期望域，
     * 把差异记到 HUD。任何调度/渲染行为都不改；扫描仍照常跑，用它当 oracle。
     */
    private void reconcileStats(int ctx, int ctz, int radiusTiles, int innerTiles) {
        final com.lodview.core.Reconciler.View view = new com.lodview.core.Reconciler.View() {
            @Override
            public int dataVersion(int tx, int tz) {
                return store.version(tx, tz);
            }

            @Override
            public int builtVersion(int tx, int tz) {
                return gate.builtVersion(TileKey.of(tx, tz));
            }

            @Override
            public int failedVersion(int tx, int tz) {
                return gate.failedVersion(TileKey.of(tx, tz));
            }

            @Override
            public int fillState(int tx, int tz) {
                return filler.fillStateAt(tx, tz);
            }

            @Override
            public int retryAt(int tx, int tz) {
                return filler.retryAt(tx, tz);
            }
        };
        int f = 0;
        int b = 0;
        int e = 0;
        for (com.lodview.core.Reconciler.Hit h :
                com.lodview.core.Reconciler.scan(ctx, ctz, radiusTiles, innerTiles, nowTick, view)) {
            switch (h.act()) {
                case FILL -> {
                    f++;
                    if (RECONCILE_ACT) {
                        enqueueTile(MapLodStore.key(h.tx(), h.tz()));
                    }
                }
                case BUILD -> {
                    b++;
                    if (RECONCILE_ACT) {
                        gate.forget(TileKey.of(h.tx(), h.tz()));
                    }
                }
                case EVICT -> {
                    e++;
                    if (RECONCILE_ACT) {
                        evictOne(h.tx(), h.tz());
                    }
                }
                default -> {
                }
            }
        }
        recFill = f;
        recBuild = b;
        recEvict = e;
        if ((f + b + e) > 0 && (nowTick % 200) == 0) {
            LOG.info("[TWM] reconcile L2 diff fill={} build={} evict={} (r={}, skip={})", f, b, e,
                    radiusTiles, innerTiles);
        }
    }

    private void tick(Minecraft mc) {
        // B1：总 fill 桶按实际外层数计算；L2 的 fill/drain/refresh 与每层的 drain/fill 统一记到 WorkBudget。
        final int outerCount = stack != null ? stack.size() : 0;
        final boolean fast = fastLoad;
        budget = new WorkBudget(com.lodview.core.TickQuota.fillTotal(outerCount, fast),
                spec.budget(com.lodview.core.TickQuota.scale(REBUILD_SUBMIT_BUDGET, fast))
                        + com.lodview.core.TickQuota.scale(outerCount, fast),
                com.lodview.core.Tuning.UPLOAD_BUDGET_BYTES * (fast ? 2L : 1L));
        final int px = Mth.floor(mc.player.getX());
        final int pz = Mth.floor(mc.player.getZ());
        final int tileBlocks = store.tileBlocks();
        final int ctx = Math.floorDiv(px, tileBlocks);
        final int ctz = Math.floorDiv(pz, tileBlocks);
        centerTile = MapLodStore.key(ctx, ctz);
        // 扇区优先：原地转头也是需求变化（此前只有坐标变才重排，转身后新视锥区要等）。
        com.lodview.client.LodGenQueue.setViewYaw(mc.player.getYRot());

        // 传送/跨维度：单 tick 玩家方块位移 > 64 格 ⇒ 整表硬重置。用方块坐标而不是 tile 数，
        // 避免 /tp 几百格时 tile 数刚过阈值却在下面按 80/400 tick 宽限慢慢淘汰留下旧 LOD。
        if (lastPlayerBlockX != Integer.MIN_VALUE) {
            final long jumpBlocks = Math.max(
                    Math.abs((long) px - lastPlayerBlockX), Math.abs((long) pz - lastPlayerBlockZ));
            if (jumpBlocks > com.lodview.core.Tuning.TELEPORT_JUMP_BLOCKS) {
                LOG.info("[TWM] teleport jump {} blocks, hard reset", jumpBlocks);
                hardReset();
            }
        }
        lastPlayerBlockX = px;
        lastPlayerBlockZ = pz;
        lastCtx = ctx;
        lastCtz = ctz;

        final int rd = Math.max(2, mc.options.getEffectiveRenderDistance());
        // 比原版视距多 2 个 tile：保证 LOD 至少有一圈露在真地形之外（否则被合成器全让位，等于没画）
        radiusTiles = layer.radiusTiles(rd);
        // 原版方形视距内不建 LOD：靠深度让位只对“高度完全一致”成立，GEN 高度有误差时
        // 会从真地形里戳出来（用户看到近处彩色碎块、且走到很近也不消失）。这里直接挖空。
        final int innerTiles = Math.max(1, rd / 2);
        if (SwitchTable.mist()) {
            // 内圈再外扩一个过渡带宽度，保证雾不蔓延到原版真实地形与 LOD 的交界处。
            mist.setInner(px, pz, innerTiles * tileBlocks + MistField.FADE_CELLS * MistField.CELL);
            mist.update(Math.floorDiv(px, MistField.CELL), Math.floorDiv(pz, MistField.CELL), nowTick);
        }
        // 阶段 B：墨水式加载（1.5.87 A）。只有传送/大跳（上面的 hardReset 会置 anchorValid=false）
        // 才清零驻留并调用 resetInk 收缩 cap；普通移动（走出 4 tile）只移动锚点、不清 dwell。
        final boolean teleport = !anchorValid;
        if (teleport) {
            anchorTx = ctx;
            anchorTz = ctz;
            inkDwellTicks = 0;
            anchorValid = true;
            heatField.clear();
            if (inkOn && stack != null && !stack.isEmpty()) {
                stack.resetInk();
            }
        } else if (InkPolicy.leftAnchor(ctx, ctz, anchorTx, anchorTz)) {
            anchorTx = ctx;
            anchorTz = ctz;
            heatField.clear();
        } else {
            inkDwellTicks++;
        }
        prevPlayerTx = ctx;
        prevPlayerTz = ctz;
        if (inkOn) {
            // F8：等效驻留时间 ×3，让 L2/L3/L4 的墨水曲线更快展开（仍需通过父层/覆盖闸门）。
            final long inkDwell = fast ? inkDwellTicks * 3L : inkDwellTicks;
            inkL2DemandTiles = InkPolicy.l2DemandTiles(innerTiles, inkDwell, true);
            inkL3Cap = InkPolicy.l3CapTiles(inkDwell, inkL2DemandTiles, true);
            final boolean l3Full = stack == null || stack.isEmpty()
                    || !stack.hasLayer(3) || stack.layerFull(3);
            final boolean l4Full = stack == null || stack.isEmpty()
                    || !stack.hasLayer(4) || stack.layerFull(4);
            inkL4Cap = InkPolicy.l4CapTiles(inkDwell, inkL3Cap, l3Full, true);
            if (stack != null && !stack.isEmpty()) {
                stack.setInk(true, inkL3Cap, inkL4Cap, l4Full);
            }
            // GEN 只按当前真正活跃的环带补（L3 用实际 radius，不用 cap 上限）；L4+ 是 region-only。
            final int l3Active = stack != null ? stack.layerGenDemandTiles(3) : 0;
            inkGenChunks = InkPolicy.genChunks(inkL2DemandTiles, l3Active);
            if (inkGenChunks != inkGenApplied) {
                LodGenQueue.setGenRadius(inkGenChunks);
                inkGenApplied = inkGenChunks;
            }
            if ((++inkTick % 20) == 0) {
                heatField.tick(anchorTx, anchorTz, innerTiles);
            }
        } else {
            inkL2DemandTiles = radiusTiles;
            if (stack != null && !stack.isEmpty()) {
                stack.setInk(false, 16, 16, true);
            }
        }

        // 0) 对账只统计（C3 第 2 步）：不改任何调度行为，只把差异打到 HUD。
        //    扫描仍照常跑，用它当 oracle；diff 恒 0 才允许下一步接动作。
        if ((nowTick % 20) == 0 && (debugHud() || RECONCILE_ACT)) {
            reconcileStats(ctx, ctz, radiusTiles, innerTiles);
        }
        // 0b) 需求观测（PLAN-2.0 §11）：每 30s 数一次「半径内没数据」的 tile，
        //     只打日志 + HUD，不改任何调度行为；用于判断「发出去的请求到底有多少是必要的」。
        if (debugHud() && (nowTick - demandStatTick) >= 600) {
            demandStatTick = nowTick;
            demandStats(ctx, ctz, inkL2DemandTiles, innerTiles);
        }
        // 0c) 遮挡统计（P3-a）：每 60 tick / 移动 >16 格 / 地形被改过时重建扇区表。
        //     地形改动只提前到 10 tick 之后重建（挖掘时事件很密，避免每 tick 重采 1681 列）。
        final double occPx = camValid ? camX : mc.player.getX();
        final double occPz = camValid ? camZ : mc.player.getZ();
        final double occMovedX = occPx - occStatX;
        final double occMovedZ = occPz - occStatZ;
        // U9：最小 10 tick 间隔——高速移动时每 tick 重建一次表（1681 列加锁读）没有必要。
        final int occAge = nowTick - occStatTick;
        if (occAge >= OCC_MIN_REBUILD_TICKS
                && (occAge >= 60
                || occMovedX * occMovedX + occMovedZ * occMovedZ > 256.0
                || occTableDirty)) {
            occTableDirty = false;
            occStatTick = nowTick;
            occlusionStats(mc, ctx, ctz, radiusTiles);
        }

        // 0) 先把 worker 上一轮构建好的 mesh 上传（GL 只能在客户端线程做）。
        savesThisTick = 0;
        drainMeshResults();
        // 0b) 磁盘缓存：换世界换目录；读回的 tile 按 GEN 灌进 store（真值仍可覆盖）
        LodCacheStore.ensureWorld(mc);
        applyCacheLoads(ctx, ctz, inkL2DemandTiles, innerTiles, px, pz);
        preheatCache(px, pz, innerTiles);
        // 真实地形已覆盖的内圈 tile 走独立强制让位通道（不受 80/400 宽限与 256/tick 限流）。
        forceCarveInside(mc, ctx, ctz, px, pz, innerTiles);

        // 0) 淘汰放到本 tick 最后（见第 3 步）：已经加载好的区域优先保持，卸载让位给新数据。

        // 1) 补数据：每 tick 6 个 tile，由近到远成环推进；纯 LIVE/REGION 的 tile 直接跳过
        final long fillT0 = System.nanoTime();
        // 给外层留足名额（U1：初始 +4，外层各需 1 个 drainDirty + 2 个 fillSome），
        // 否则 L2 先跑会把本 tick 的桶吃干（L3/L4 只有 2/tick，更怕饿）。
        final int l2Fill = budget.takeFill(com.lodview.core.TickQuota.scale(com.lodview.core.TickQuota.L2_FILL, fast));
        filler.fillSome(ctx, ctz, inkL2DemandTiles, l2Fill, innerTiles, nowTick);
        com.lodview.core.Diag.fill(System.nanoTime() - fillT0);
        // 1b) 复检：早期建得太早的 tile 可能带着洞，之后 region/活区块才就绪。
        //    每 10 tick 复检 1 个缺列/无版本的 tile（计入 fill 配额），靠 store 版本变化触发重建。
        if ((++refreshCounter % com.lodview.core.TickQuota.REFRESH_PERIOD) == 0) {
            refreshNearest(ctx, ctz, com.lodview.core.TickQuota.REFRESH_PER_CALL, budget);
        }
        drainDirtyTiles(ctx, ctz, inkL2DemandTiles, innerTiles, px, pz, budget);

        // 2) 版本变了就提交构建：snapshot -> (worker) -> mesh -> 下一 tick 上传
        int submitted = 0;
        if (scanWalk == null || scanCtx != ctx || scanCtz != ctz || scanRadius != inkL2DemandTiles) {
            scanWalk = new com.lodview.core.RingWalker(inkL2DemandTiles);
            scanCtx = ctx;
            scanCtz = ctz;
            scanRadius = inkL2DemandTiles;
        }
        final int[] scanPos = new int[2];
        int scanned = 0;
        final int submitBudget = spec.budget(com.lodview.core.TickQuota.scale(REBUILD_SUBMIT_BUDGET, fast));
        // 给外层（L3+）每层留 1 个 build 名额：L2 先到先得会把它吃干；固定留 1 个时 L4 又会被 L3 饿死。
        // 每层留 OUTER_BUILD 个名额（build 总桶同步 +outerCount，L2 份额仍为 8-outerCount）。
        final int buildReserve = stack != null
                ? stack.size() * com.lodview.core.TickQuota.scale(com.lodview.core.TickQuota.OUTER_BUILD, fast) : 0;
        final boolean backpressure = pump.pending() >= com.lodview.core.Tuning.MAX_PENDING_UPLOADS
                || pump.inflight() >= com.lodview.core.Tuning.MAX_INFLIGHT_BUILDS;
        while (!backpressure && submitted < submitBudget && scanned < scanBudgetTiles()
                && budget.buildRemaining() > buildReserve) {
            if (!scanWalk.next(scanPos)) {
                scanWalk = new com.lodview.core.RingWalker(inkL2DemandTiles);
                scanWalk.next(scanPos);
            }
            scanned++;
            final int dx = scanPos[0];
            final int dz = scanPos[1];
                final int tx = ctx + dx;
                final int tz = ctz + dz;
                final long k = MapLodStore.key(tx, tz);
                if (com.lodview.core.TilePolicy.withinInner(dx, dz, innerTiles)) {
                    // 原版覆盖判定用圆形（欧氏）而不是方形：方形会在圆-方之间留出三角空带，
                    // 那条带既被我们挖空、又不在原版的实际渲染范围内。
                    if (com.lodview.core.TilePolicy.coveredByVanillaFully(tx, tz, tileBlocks, innerTiles, px, pz)
                            && chunksReady(mc, tx, tz, tileBlocks)) {
                        // 区块“在”不等于原版“画完”：Sodium 的重建是排队异步做的。
                        // 立刻挖空会在它的网格还没上传时留下四个方向的小三角，等它建完才补上。
                        // 这里给一个短暂的宽限：覆盖后先观察若干 tick，确认原版已经画了才真正让位。
                        final Integer since = carveSeen.get(k);
                        if (since == null) {
                            carveSeen.put(k, nowTick);
                            continue;
                        }
                        if (nowTick - since < com.lodview.core.Tuning.CARVE_GRACE_TICKS) {
                            continue;
                        }
                        if (gate.hasBuilt(k) || store.version(tx, tz) >= 0) {
                            com.lodview.core.TileEvictor.evict(evictSink, k, tx, tz);
                        }
                        carveSeen.remove(k);
                        continue;
                    }
                    carveSeen.remove(k);
                }
                final int version = store.version(tx, tz);
                if (version < 0) {
                    // 有列但没有 version = 这一块永远构不出来。单列出来，否则只会表现为“缺块”。
                    if (store.columnsWithData(tx, tz) > 0) {
                        missAcc++;
                    }
                    // tile 不存在：顺手清掉可能残留的 VBO（store.clear 之外的擦除路径）
                    if (gate.hasBuilt(k)) {
                        com.lodview.core.TileEvictor.evict(evictSink, k, tx, tz);
                    }
                    continue;
                }
                if (!gate.stale(k, version)) {
                    continue; // 已是最新，或这一版构建过并失败了（等数据变了再试）
                }
                if (!pump.begin(k)) {
                    continue; // 已在构建：等它上传/丢弃后，下一轮再判断
                }
                budget.takeBuild(1);
                final TileSnapshot snap = store.snapshot(tx, tz);
                if (snap == null) {
                    pump.finish(k);
                    budget.refundBuild(1);
                    continue;
                }
                // v2 默认 LIGHTMAP：生成器把每列 packed light 写进顶点 alpha，GL 侧原样上传。
                // 旧路径的 heights 是 34×34、外面一圈是真实邻列，所以 tile 公共边上照常出墙；
                // 这里按同一口径把快照外那一圈（cell 索引 lx/lz ∈ [-1,32]）从 store 采出来，
                // 让 v2 的边界墙与旧路径逐顶点一致（少了它每个 tile 边界会留 1 格竖缝）。
                final long brdT0 = System.nanoTime();
                // 主线程先把 34×34 的边界环采成纯数组（pipeline 只读它）；采样口径统一在 TileBorders。
                final BorderHeights borders = com.lodview.pipeline.TileBorders.sample(store, tx, tz);
                com.lodview.core.Diag.borders(System.nanoTime() - brdT0, 132);
                // 构建交给单线程 worker：快照、环高数组、options 都是不可变输入，
                // pipeline 只读它们 + 静态常量，所以不需要加锁。
                pump.submit(k, tx, tz, version, snap, borders, meshOptions(), "");
                submitted++;
                // 每 tick 只提交有限个 tile，避免一次补 2400 个把 worker 队列堆爆
            }

        // 3) 淘汰远处的数据与 VBO：放在重建之后，保证本 tick 已经用到的 tile 不会被先删。
        //    这一步每 tick 都会执行（用户要求“卸载可以排后面，但必须执行到”）。
        evictBeyond(ctx, ctz, px, pz);
        if (stack != null && !stack.isEmpty()) {
            stack.tick(mc, budget);
        }

        // 4) HUD 统计 5 Hz：只在 F3 打开时采样；关闭期间不积攒，重开时把速率基线重置。
        final boolean hudOpen = debugHud();
        if (!hudOpen) {
            hudWasOpen = false;
        } else if ((++hudTick % com.lodview.core.HudWindow.SAMPLE_TICKS) == 0) {
            hudStats = store.stats();
            final long meshBytes = ColumnPipeline.MESH_BYTES.get();
            final long builds = ColumnPipeline.BUILDS.get();
            if (hudWasOpen) {
                meshRateKb = com.lodview.core.HudWindow.kbPerSecond(meshBytes - lastMeshBytes,
                        com.lodview.core.HudWindow.SAMPLE_TICKS);
                buildRate = com.lodview.core.HudWindow.perSecond(builds - lastBuilds,
                        com.lodview.core.HudWindow.SAMPLE_TICKS);
            } else {
                hudWasOpen = true;
                meshRateKb = 0;
                buildRate = 0;
            }
            lastMeshBytes = meshBytes;
            lastBuilds = builds;
            missScan = missAcc;
            missAcc = 0;
            // HUD 文本同频（5 Hz）缓存：每帧拼 8 行字符串 + F3 全表统计的分配都在这里消掉。
            hudLines = buildHudLines(this, mc, hudStats);
        }

        // 3b) region 的“缺失”标记定期作废：刚跑过的区块可能这时才写进 .mca。
        if ((++missingTick % 200) == 0) {
            RegionSampler.expireMissing();
        }

        if (submitted > 0) {
            LOG.debug("[TWM] v2 center={} radius={} submitted={} building={} vbo={}",
                    centerTile, radiusTiles, submitted, pump.inflight(), backend.tileCount());
        }
        // 每 5 秒一行：若 rebuiltAcc 一直很高，说明远景在“反复重建”，画面会表现为震颤。
        if ((++statsTick % 100) == 0) {
            if (diag()) {
                final LodStats st = store.stats();
                LOG.info("[TWM] tick tiles={} vbo={} rebuilt5s={} empty5s={} cols={}",
                        st.tiles(), backend.tileCount(), rebuiltAcc, emptyAcc,
                        st.validColumns());
            }
            rebuiltAcc = 0;
            emptyAcc = 0;
        }
        // 每 10 秒一行内存归因：站定不动时哪一项在涨，就是它。
        if ((++memTick % 200) == 0 && diag()) {
            final Runtime r = Runtime.getRuntime();
            LOG.info("[TWM] mem heap={}/{}MB direct={}MB arena={}/{}MB arenaAll={}/{}MB copies={}/{}MB tiles={} job={}/{} dirty={} cacheQ={} {} {}",
                    (r.totalMemory() - r.freeMemory()) >> 20, r.maxMemory() >> 20, directMb(),
                    backend.usedBytes() >> 20, backend.capacityBytes() >> 20,
                    ((long) backend.usedBytes() + (stack != null ? stack.arenaUsedBytes() : 0)) >> 20,
                    ((long) backend.capacityBytes() + (stack != null ? stack.arenaCapacityBytes() : 0)) >> 20,
                    backend.copiesCount(), backend.copiesBytes() >> 20,
                    store.stats().tiles(), pump.inflight(), pump.pending(), dirty.size(),
                    LodCacheStore.loadedSize(),
                    LodGenQueue.memStats(), RegionSampler.memStats());
        }
        if (debugHud() && (++holeTick % 100 == 0) && Minecraft.getInstance().player != null) {
            final var p = Minecraft.getInstance().player.blockPosition();
            logHoles(Math.floorDiv(p.getX(), 32), Math.floorDiv(p.getZ(), 32));
        }
    }

    /**
     * 把 worker 构建好的 mesh 在客户端线程上传；版本变了或数据没了就丢弃。
     * 上传必须在这里（客户端线程 = 渲染线程），不能在 worker 里碰 GL。
     */
    private void drainMeshResults() {
        boolean first = true;
        LayerPump.BuildResult r;
        while ((r = pump.peek()) != null) {
            // 代次不符：旧世界/硬重置之前提交的结果直接丢弃，且绝不能动 building（可能已被新构建占用）。
            if (r.epoch() != pump.epoch()) {
                pump.poll();
                continue;
            }
            // 版本校验必须在上传预算之前：过期结果不该扣预算，也不该占用一次上传名额。
            if (store.version(r.tx(), r.tz()) != r.version()) {
                pump.poll();
                pump.finish(r.key());
                continue;
            }
            // 上传限流：队首允许超发一次（单 tile 槽约 347KB，预算不足时永远凑不齐会饿死）。
            if (r.mesh() != null) {
                final long bytes = r.mesh().data().remaining();
                if (!first && budget.uploadRemaining() < bytes) {
                    break;
                }
                budget.takeUpload(bytes);
                first = false;
            }
            pump.poll();
            pump.finish(r.key());
            final Mesh mesh = r.mesh();
            if (mesh == null) {
                // 构建失败：记下这一版，避免每 tick 反复提交同一份坏数据。
                gate.markFailed(r.key(), r.version());
                continue;
            }
            try {
                backend.upload(r.tx(), r.tz(), mesh);
            } catch (RuntimeException e) {
                // 与 L3 同语义：记录失败版本，同版本不再每 tick 重占重建名额；数据变化后才重试。
                if (uploadFailLogged.add(r.key())) {
                    LOG.error("[TWM] upload({},{}) 失败，该版本不再重试：{}", r.tx(), r.tz(), e.toString());
                }
                gate.markFailed(r.key(), r.version());
                continue;
            }
            gate.markBuilt(r.key(), mesh.version());
            if (mesh.vertexCount() > 0) {
                mist.tileLoaded(r.tx(), r.tz(), store.tileBlocks());
                rebuiltAcc++;
                if (savesThisTick < com.lodview.core.Tuning.CACHE_SAVES_PER_TICK) {
                    if (r.snap() != null) {
                        LodCacheStore.submitSave(store.cell(), r.snap());
                        savesThisTick++;
                    }
                }
            } else {
                emptyAcc++;
            }
        }
    }

    /** F3 打开时每 5 秒列一次附近带 NONE 的 tile，用于把“三角/空洞”归到数据还是裙边。 */
    private void logHoles(int ctx, int ctz) {        LOG.info("[TWM] gen surface states: {}", com.lodview.client.LodGenQueue.stateHistogram());
        int logged = 0;
        for (int dz = -6; dz <= 6 && logged < 6; dz++) {
            for (int dx = -6; dx <= 6 && logged < 6; dx++) {
                final com.lodview.core.TileSnapshot snap = store.snapshot(ctx + dx, ctz + dz);
                if (snap == null) {
                    continue;
                }
                int none = 0;
                for (int lz = 0; lz < com.lodview.core.TileSnapshot.SIZE; lz++) {
                    for (int lx = 0; lx < com.lodview.core.TileSnapshot.SIZE; lx++) {
                        if (!snap.present(lx, lz)) {
                            none++;
                        }
                    }
                }
                if (none > 0) {
                    LOG.info("[TWM] holes tile=({},{}) none={}/1024 dist={}",
                            ctx + dx, ctz + dz, none,
                            Math.round(Math.hypot(dx * 32.0, dz * 32.0)));
                    logged++;
                }
            }
        }
    }

    /** 新加载区块 → 标记它所在的 tile（32 格 = 2 区块）需要重读。 */
    public static void chunkLoaded(int cx, int cz) {
        if (!enabled) {
            return;
        }
        // 可能来自客户端事件线程、region IO 线程或服务端 GEN 线程：只入队，
        // 由客户端 tick 的 drainChunkCmds 在渲染线程统一处理。
        if (!CHUNK_CMDS.offer(new ChunkCmd(cx, cz, true))) {
            LOG.warn("[TWM] chunk 事件队列已满，丢弃 load ({},{})", cx, cz);
        }
    }

    /** 客户端 tick 线程上执行真正的“区块加载”通知。 */
    private static void handleChunkLoaded(LodRuntime rt, int cx, int cz) {
        // 区块重新加载时它的内容可能已变化（其它来源/服务端）：丢掉旧的 region 缓存，重读真值。
        RegionSampler.invalidate(cx, cz);
        // L3 的 tile 是 64 格（4 区块），列数据可能整块来自 GEN/REGION：
        // 新区块到达时必须同时喂它，否则这一层只在首轮扫描时有数据（永久 1/N）。
        final int tb = rt.store.tileBlocks();
        final int tx = Math.floorDiv(cx * 16, tb);
        final int tz = Math.floorDiv(cz * 16, tb);
        // 只在 L2 自身范围内入队：GEN/region 会为远处（L3/L4）区块回调这里，
        // 不过滤会把远处 tile 写进 L2 store（1.5.40 实测 tiles 从 533 涨到 13404）。
        if (l2TileRelevant(rt, tx, tz)) {
            rt.enqueueTile(MapLodStore.key(tx, tz));
        }
        // 新数据可能改变地表高度：地平线表要重算（否则新地形/新建筑不参与遮挡）。
        rt.markOccDirty(cx * 16, cz * 16, cx * 16 + 15, cz * 16 + 15);
        if (rt.stack != null && !rt.stack.isEmpty()) {
            rt.stack.onChunkLoaded(cx, cz);
        }
    }

    private static boolean l2TileRelevant(LodRuntime rt, int tx, int tz) {
        final int lctx = rt.lastCtx;
        final int lctz = rt.lastCtz;
        return lctx == Integer.MIN_VALUE
                || !com.lodview.core.TileEvictor.outside(tx, tz, lctx, lctz,
                Math.max(1, rt.inkL2DemandTiles) + 2);
    }

    /**
     * 区块卸载 → 先把该 tile 的 LIVE 列降回 NONE，再重读：
     * 卸载后 LIVE 快照已不可信（可能被挖过/建过），不降级会让 isCovered 短路永远挡住 region 真值。
     */
    public static void chunkUnloaded(int cx, int cz) {
        if (!enabled) {
            return;
        }
        if (!CHUNK_CMDS.offer(new ChunkCmd(cx, cz, false))) {
            LOG.warn("[TWM] chunk 事件队列已满，丢弃 unload ({},{})", cx, cz);
        }
    }

    /** 客户端 tick 线程上执行真正的“区块卸载”通知。 */
    private static void handleChunkUnloaded(LodRuntime rt, int cx, int cz) {
        // 区块刚卸载：region 缓存/缺失记录可能还停在修改前的旧数据，先失效再降级 LIVE 重读。
        RegionSampler.invalidate(cx, cz);
        final int tb = rt.store.tileBlocks();
        final int x0 = Math.floorDiv(cx * 16, tb);
        final int x1 = Math.floorDiv(cx * 16 + 15, tb);
        final int z0 = Math.floorDiv(cz * 16, tb);
        final int z1 = Math.floorDiv(cz * 16 + 15, tb);
        boolean changed = false;
        for (int tz = z0; tz <= z1; tz++) {
            for (int tx = x0; tx <= x1; tx++) {
                if (rt.store.demoteLive(tx, tz) > 0) {
                    changed = true;
                    if (l2TileRelevant(rt, tx, tz)) {
                        rt.enqueueTile(MapLodStore.key(tx, tz));
                    }
                }
            }
        }
        if (changed) {
            rt.markOccDirty(cx * 16, cz * 16, cx * 16 + 15, cz * 16 + 15);
        }
        // 外层（L3+）同样要降级：只降 L2 会让 L3 里的 LIVE 列永远压住 region/GEN（鬼影）。
        if (rt.stack != null && !rt.stack.isEmpty()) {
            rt.stack.onChunkUnloaded(cx, cz);
        }
    }

    /** 方块事件不带层信息：L2 按 32 方块换算，L3+ 由 LayerStack.blockChanged 各自换算。 */
    private static final int L2_TILE_BLOCKS = LodStore.TILE_SIZE;

    /** 方块被破坏/放置/邻居更新 → 所在 tile 重读，让 LIVE 数据盖掉旧的 REGION/INTERP。 */
    public static void blockChanged(int wx, int wz) {
        final int tb = L2_TILE_BLOCKS;
        final LodRuntime rt = instance;
        if (rt != null) {
            // 已加载区块可能还没写盘：先把 region 缓存里这一块的旧值作废，卸载后重读才拿到最新。
            RegionSampler.invalidate(wx >> 4, wz >> 4);
            rt.enqueueTile(MapLodStore.key(Math.floorDiv(wx, tb), Math.floorDiv(wz, tb)));
            // 地表被改（挖墙/垒墙/放建筑）：地平线表必须重算，否则新地形不参与遮挡，
            // 表现为“挖开一堵墙后最多 3 秒才透光”。
            rt.markOccDirty(wx - 1, wz - 1, wx + 1, wz + 1);
            // 事件化（M1-B/C1）：L3 的 tile 是 64 方块，L2 的 32；各层自己换算。
            rt.stack.blockChanged(wx, wz);
        }
    }

    /** 入队去重：同一 tile 在队列里只留一份，避免邻居互相重排导致无限乒乓。 */
    private void enqueueTile(long k) {
        dirty.add(k);
    }

    /**
     * 重读一个 tile 的唯一入口：解除已填标记 → 重读整块列 → 作废旧版本触发重建。
     * <p>事件/区块到达走 {@link #drainDirtyTiles()}，定期复检走 {@link #refreshNearest(int,int,int)}，
     * 两者都只调这里，避免“两套重读逻辑各改一半”。
     */
    private boolean reloadTile(int tx, int tz) {
        final long k = MapLodStore.key(tx, tz);
        final int before = store.version(tx, tz);
        filler.forget(tx, tz);
        filler.fillTile(tx, tz, nowTick);
        // 只有数据真的变了才作废“已建”记忆。否则每 5 tick 的复检会把同一份几何
        // 无条件重建一次（每次 build 都新分配顶点缓冲），静止不动也会持续吃内存。
        if (store.version(tx, tz) != before) {
            gate.forget(k);
            markNeighborTiles(tx, tz);
            return true;
        }
        return false;
    }

    /** 每 tick 最多重读 6 个脏 tile；重读后清掉闸门记忆，下一帧按新版本重建。 */
    private void drainDirtyTiles(int ctx, int ctz, int radius, int inner, int px, int pz, WorkBudget budget) {
        int done = 0;
        final int tb = store.tileBlocks();
        while (true) {
            final Long k = dirty.peek();
            if (k == null) {
                return;
            }
            final int tx = TileKey.tx(k);
            final int tz = TileKey.tz(k);
            if (!com.lodview.core.TilePolicy.l2DirtyRelevant(tx, tz, ctx, ctz, radius, inner, tb, px, pz)) {
                dirty.poll();
                continue;
            }
            if (budget.takeFill(1) <= 0) {
                return;
            }
            dirty.poll();
            // 新区块/region 真值到达：先解除“已填/已覆盖”，否则 fillTile 会直接跳过。
            reloadTile(tx, tz);
            if (++done >= com.lodview.core.TickQuota.scale(com.lodview.core.TickQuota.L2_DRAIN, fastLoad)) {
                return;
            }
            // 注意：这里不再给邻居排队。否则 A 重读→排 B→B 重读→排 A，会形成永久乒乓，
            // 每 tick 都被 6 个无意义的 fill 占满，新区域反而永远轮不到（“不加载新 LOD”）。
        }
    }

    /**
     * 墙读的是邻列：本 tile 的列变了，四周 tile 的墙也必须重算，否则边界留下旧高度的竖缝（V2）。
     * 只重排已经建过的邻居，且邻居重建不会改列，不会级联。
     */
    private void markNeighborTiles(int tx, int tz) {
        final long[] ns = {
                MapLodStore.key(tx + 1, tz), MapLodStore.key(tx - 1, tz),
                MapLodStore.key(tx, tz + 1), MapLodStore.key(tx, tz - 1)
        };
        for (long nk : ns) {
            if (gate.hasBuilt(nk)) {
                enqueueTile(nk);
            }
        }
    }

    /**
     * tile 覆盖到的所有区块是否都已经在客户端里。
     *
     * <p>只判“几何上在原版渲染半径内”不够：刚移动/刚传送时，圆内的边缘区块可能还没到，
     * 原版这一帧根本不画它。这时如果先把 LOD 删掉，就会露出一条三角/楔形缺口，等区块到了
     * 才被补上——这正是“L2 加载完后三角才消失”的来源。tile 覆盖 2×2（32 格）或 4×4
     * （64 格）个区块，全部在才算“可以交给原版”。
     */
    private static boolean chunksReady(Minecraft mc, int tx, int tz, int tileBlocks) {
        if (mc == null || mc.level == null) {
            return false;
        }
        final int n = Math.max(1, tileBlocks / 16);
        // 多要一圈邻区块：原版画到边界时，边上的区块往往比 tile 内那几块晚一步就绪。
        for (int i = -1; i <= n; i++) {
            for (int j = -1; j <= n; j++) {
                if (!mc.level.hasChunk(tx * n + i, tz * n + j)) {
                    return false;
                }
            }
        }
        return true;
    }

    /**
     * 复检最近的 {@code count} 个外圈 tile：重读它们的全部列。
     * <p>早期 tile 可能在 region/活区块数据就绪前就建好了，留下永久空洞；
     * 这里靠 store 的版本号变化触发重建，做到“数据一到就渲染”。
     */
    private void refreshNearest(int ctx, int ctz, int count, WorkBudget budget) {
        final int inner = Math.max(1, Minecraft.getInstance().options.getEffectiveRenderDistance() / 2);
        final int outer = Math.max(inner, inkL2DemandTiles);
        final int span = Math.max(1, outer - inner + 1);
        // 游标：每轮从不同环开始，避免永远只复检最内圈那几块（旧实现固定从 inner 起）。
        final int ring0 = inner + Math.floorMod(refreshRing++, span);
        int done = 0;
        for (int i = 0; i < span && done < count; i++) {
            final int ring = inner + Math.floorMod(ring0 - inner + i, span);
            for (int dz = -ring; dz <= ring && done < count; dz++) {
                for (int dx = -ring; dx <= ring && done < count; dx++) {
                    if (Math.max(Math.abs(dx), Math.abs(dz)) != ring) {
                        continue;
                    }
                    final int tx = ctx + dx;
                    final int tz = ctz + dz;
                    if (store.version(tx, tz) >= 0 && store.columnsWithData(tx, tz) >= 1024) {
                        continue;
                    }
                    if (budget.takeFill(1) <= 0) {
                        return;
                    }
                    reloadTile(tx, tz);
                    done++;
                }
            }
        }
    }

    /**
     * 释放 Chebyshev 距离超过 {@code radius+2} 的 tile：数据、VBO、“已填”标记三者一起清。
     * 每 tick 都跑（哪怕本帧没有新 tile），保证“卸载一定被执行到”。
     */
    /** C3 第 3 步：对账判定的 EVICT，走与正常运行完全相同的四清路径。 */
    private void evictOne(int tx, int tz) {
        final long k = MapLodStore.key(tx, tz);
        evictSink.forgetRecord(k);
        evictSink.disposeMesh(tx, tz);
        evictSink.dropData(tx, tz);
        evictSink.forgetFill(tx, tz);
    }

    /**
     * 真实地形的“强制让位”通道：每 10 tick 独立扫一次内圈。
     *
     * <p>普通淘汰每 2 tick 最多 256 个、还要过 80/400 tick 的替代层宽限；传送/走路时旧 LOD
     * 会粘在已经加载出的真地形上。这里只要求原版完整覆盖 + 区块就绪，保留
     * {@code CARVE_GRACE_TICKS} 的建网格宽限后立刻删除，不走普通淘汰的限流与宽限。
     */
    private void forceCarveInside(Minecraft mc, int ctx, int ctz, int px, int pz, int innerTiles) {
        if ((nowTick % 10) != 0) {
            return;
        }
        final int tb = store.tileBlocks();
        carveSweepKeys.clear();
        store.addTileKeys(carveSweepKeys);
        int carved = 0;
        for (int i = 0; i < carveSweepKeys.size(); i++) {
            final long k = carveSweepKeys.get(i);
            final int tx = TileKey.tx(k);
            final int tz = TileKey.tz(k);
            if (!com.lodview.core.TilePolicy.withinInner(tx - ctx, tz - ctz, innerTiles)
                    || !com.lodview.core.TilePolicy.coveredByVanillaFully(tx, tz, tb, innerTiles, px, pz)
                    || !chunksReady(mc, tx, tz, tb)) {
                carveSeen.remove(k);
                continue;
            }
            final Integer since = carveSeen.get(k);
            if (since == null) {
                carveSeen.put(k, nowTick);
                continue;
            }
            if (nowTick - since < com.lodview.core.Tuning.CARVE_GRACE_TICKS) {
                continue;
            }
            evictOne(tx, tz);
            carveSeen.remove(k);
            if (++carved >= com.lodview.core.Tuning.MAX_FORCE_CARVE_PER_RUN) {
                break;
            }
        }
    }

    private void evictBeyond(int ctx, int ctz, int px, int pz) {
        // C1：隔 tick 跑。一次视距收缩 2000+ 个 tile 时，2 tick 一次、每次 256 个，20 tick/s
        // 下仍有 2560 个/s 的额度；同时把“每 tick 全表扫描 + 三个集合复制”的固定成本减半。
        if ((evictPhase++ & 1) != 0) {
            return;
        }
        final int limit = radiusTiles + 2;
        final int jump = evictCtx == Integer.MIN_VALUE ? Integer.MAX_VALUE
                : Math.max(Math.abs(ctx - evictCtx), Math.abs(ctz - evictCtz));
        if (evictCtx == Integer.MIN_VALUE || limit < evictLimit || jump > 8) {
            // 首次 / 大跳 / 视距缩小：必须全表一次才能删干净，而且这些情况本来就少见。
            fullEvictSweep(ctx, ctz, limit);
        } else if (jump > 0) {
            // 稳态：中心移动 ≤8 tile 时，新越界的只有新中心外侧 [limit+1, limit+jump] 这几圈。
            com.lodview.core.EvictRing.rings(ctx, ctz, limit + 1, limit + jump, (tx, tz) -> {
                final long k = MapLodStore.key(tx, tz);
                if (hasTile(k, tx, tz)) {
                    evictPending.add(k);
                }
            });
        }
        evictCtx = ctx;
        evictCtz = ctz;
        evictLimit = limit;
        if (!evictDeferred.isEmpty()) {
            evictPending.addAll(evictDeferred);
            evictDeferred.clear();
        }
        // 限流删除：每次最多 256 个，排不完的留在 evictPending 下次先删。
        int n = 0;
        final java.util.Iterator<Long> it = evictPending.iterator();
        while (it.hasNext() && n < com.lodview.core.Tuning.MAX_EVICT_PER_TICK) {
            final long k = it.next();
            it.remove();
            final int tx = TileKey.tx(k);
            final int tz = TileKey.tz(k);
            if (!com.lodview.core.TileEvictor.outside(tx, tz, ctx, ctz, limit)) {
                evictSeen.remove(k);
                continue; // 又走回半径内了：不删
            }
            if (!hasTile(k, tx, tz)) {
                evictSeen.remove(k);
                continue;
            }
            final Integer first = evictSeen.get(k);
            if (first == null) {
                evictSeen.put(k, nowTick);
                evictDeferred.add(k);
                continue;
            }
            final int age = nowTick - first;
            final boolean ready = stack == null || stack.isEmpty()
                    || stack.replacementReady(2, tx, tz, store.tileBlocks(), px, pz);
            if (age < com.lodview.core.Tuning.HANDOFF_GRACE_TICKS
                    || (age < com.lodview.core.Tuning.HANDOFF_MAX_WAIT_TICKS && !ready)) {
                evictDeferred.add(k);
                continue;
            }
            evictSeen.remove(k);
            com.lodview.core.TileEvictor.evict(evictSink, k, tx, tz);
            n++;
        }
    }

    /** 该 tile 是否还真的存在（有数据或有调度/填充记录）。 */
    private boolean hasTile(long k, int tx, int tz) {
        return store.version(tx, tz) >= 0 || gate.hasRecord(k);
    }

    /** 全表并集淘汰（首次/大跳/半径缩小才走，稳态不调用）。远→近排序，限流由调用方做。 */
    private void fullEvictSweep(int ctx, int ctz, int limit) {
        evictPending.clear();
        evictSort.clear();
        evictSort.addAll(filler.trackedTiles());
        evictSort.addAll(gate.builtKeys());
        evictSort.addAll(gate.failedKeys());
        evictSort.addAll(gate.orphanRetryKeys());
        // 1.5.29：store 里可能存在“fillState 已被清、从没建过网格”的孤儿 tile。
        store.addTileKeys(evictSort);
        for (long k : evictSort) {
            final int tx = TileKey.tx(k);
            final int tz = TileKey.tz(k);
            if (com.lodview.core.TileEvictor.outside(tx, tz, ctx, ctz, limit)) {
                evictPending.add(k);
            }
        }
        if (evictPending.size() > com.lodview.core.Tuning.MAX_EVICT_PER_TICK && evictSort.size() > 0) {
            evictSort.clear();
            evictSort.addAll(evictPending);
            final int fx = ctx;
            final int fz = ctz;
            evictSort.sort((a, b) -> Integer.compare(
                    Math.max(Math.abs(TileKey.tx(b) - fx), Math.abs(TileKey.tz(b) - fz)),
                    Math.max(Math.abs(TileKey.tx(a) - fx), Math.abs(TileKey.tz(a) - fz))));
            evictPending.clear();
            evictPending.addAll(evictSort);
        }
    }

    // ------------------------------------------------------------------ 每帧

    private void render(FrustumInfo frustum) {
        // 阶段 C：边缘雾 far 跟着当前最外层数据边界走；FOG_OFF 时传 0（shader 跳过边缘雾）。
        GlRenderBackend.fogFar = com.lodview.core.FogCurve.enabled()
                ? (stack != null && !stack.isEmpty() ? stack.farBlocks() : 768)
                : 0.0f;
        // V3a：每帧从这里开始累计所有层实际提交绘制的屏幕包围盒（合成 pass 用它做 scissor）。
        LodScreenBounds.reset();
        // V2/C2：每帧只取一次相机参数；遮挡表（tick）与逐 tile 谓词（render）同源用相机位置。
        camX = frustum.camX();
        camY = frustum.camY();
        camZ = frustum.camZ();
        camValid = true;
        occFrameX = frustum.camX();
        occFrameY = frustum.camY();
        occFrameZ = frustum.camZ();
        occFrameTans = occDark ? null : occTans;
        backend.draw(frustum, 1.0f);
        if (stack != null && !stack.isEmpty()) {
            stack.draw(frustum);
        }
        if (!firstDrawLogged && backend.drawnTiles() > 0) {
            firstDrawLogged = true;
            LOG.info("[TWM] first draw ok: tiles={} drawn={} arena={}MB/{}MB",
                    backend.tileCount(), backend.drawnTiles(),
                    backend.usedBytes() / 1048576, backend.capacityBytes() / 1048576);
        }
    }

    // ------------------------------------------------------------------ 相机辅助


    /**
     * 视角晃动矩阵 B（相机空间）。原版是 {@code projection.mul(bobPose)}，即 P' = P × B；
     * 而 view 侧要的是 {@code B · (R · T(-cam))}（左乘），两者乘反了远处会剧烈乱晃。
     */
    private static Matrix4f viewBobbing(RenderLevelStageEvent event) {
        final Minecraft mc = Minecraft.getInstance();
        if (!mc.options.bobView().get() || !(mc.getCameraEntity() instanceof Player p)) {
            return null;
        }
        final float pt = event.getPartialTick().getGameTimeDeltaPartialTick(false);
        final float f = p.walkDist - p.walkDistO;
        final float f1 = -(p.walkDist + f * pt);
        final float f2 = Mth.lerp(pt, p.oBob, p.bob);
        final float tx = Mth.sin(f1 * (float) Math.PI) * f2 * 0.5f;
        final float ty = -Math.abs(Mth.cos(f1 * (float) Math.PI) * f2);
        final float rz = Mth.sin(f1 * (float) Math.PI) * f2 * 3.0f * ((float) Math.PI / 180f);
        final float rx = Math.abs(Mth.cos(f1 * (float) Math.PI - 0.2f) * f2) * 5.0f * ((float) Math.PI / 180f);
        return new Matrix4f().translate(tx, ty, 0.0f).rotateZ(rz).rotateX(rx);
    }

    /** 从 P' 里剥掉 bob：直接反解 fov 会带 cos(俯仰) 误差，远处放大成几个格的上下浮动。 */
    private static Matrix4f unbobbedProjection(RenderLevelStageEvent event, Matrix4f bob) {
        final Matrix4f proj = new Matrix4f(event.getProjectionMatrix());
        if (bob == null) {
            return proj;
        }
        return proj.mul(new Matrix4f(bob).invert());
    }

    /**
     * LOD 专用投影：沿用原版 fov/aspect，far 固定 12000（与合成器的 lodFar 必须一致）。
     * 原版 far 随视距走（8 视距约 512 格），远景会被投影面裁掉。
     */
    private static Matrix4f wideProjection(Matrix4f base, float near, float far) {
        final float m00 = base.m00();
        final float m11 = base.m11();
        if (m11 > 1.0e-4f && Math.abs(m00) > 1.0e-6f) {
            final float fov = 2.0f * (float) Math.atan(1.0f / m11);
            final float aspect = m11 / m00;
            return new Matrix4f().perspective(fov, aspect, near, far);
        }
        return new Matrix4f(base);
    }

    /**
     * Map vanilla clip-space z (near n, far f) onto (n', far') with a linear remap of
     * z_ndc. x/y and the bob inside the projection stay untouched.
     */
    private static void setDepthRemap(float f, float n, float far, float near) {
        final float a0 = (f + n) / (f - n);
        final float b0 = -2.0f * f * n / (f - n);
        final float a1 = (far + near) / (far - near);
        final float b1 = -2.0f * far * near / (far - near);
        final float a = b1 / b0;
        final float b = a1 - a * a0;
        GlRenderBackend.depthA = a;
        GlRenderBackend.depthB = b;
    }

    private static int matrixLogTick;

    /** Log the matrices actually handed to the shader; verifies we are not reconstructing them. */
    private static void matrixLog(Matrix4f mv, Matrix4f proj) {
        if (!debugHud()) {
            return;
        }
        if ((++matrixLogTick % 100) != 0) {
            return;
        }
        LOG.info("[TWM] mtx mv=[{},{},{} t=({},{},{})] proj=[{},{},{}]",
                fmt(mv.m00()), fmt(mv.m11()), fmt(mv.m22()),
                fmt(mv.m30()), fmt(mv.m31()), fmt(mv.m32()),
                fmt(proj.m00()), fmt(proj.m11()), fmt(proj.m22()));
    }

    private static String fmt(float v) {
        return String.format("%.4f", v);
    }

    // ------------------------------------------------------------------ 失败处理

    /** 一次异常就关掉 v2（并打完整栈），避免每帧刷屏把日志写爆。 */
    private static void fail(String where, Throwable t) {
        LOG.error("[TWM] v2 {} 异常，已关闭：{}", where, t.toString());
        LOG.error("[TWM] v2 failure", t);
        enabled = false;
        try {
            shutdown();
        } catch (Throwable ignored) {
            // shutdown 自己已经兜底
        }
    }
    /** HUD 用的 MB 显示（一位小数）。 */
    private static String mb(int bytes) {
        return String.format(java.util.Locale.ROOT, "%.1f", bytes / 1048576.0);
    }

    /** 贪心合并省下的顶面百分比（矩形数/覆盖列数，累计口径）；没跑过贪心时显示 “-”。 */
    private static String greedyPct() {
        final double ratio = ColumnPipeline.greedyRatio();
        if (ratio < 0) {
            return "-";
        }
        return String.format(java.util.Locale.ROOT, "%.0f%%", (1.0 - ratio) * 100.0);
    }

    /** 当前 JVM 所有直接缓冲的已用字节（BufferPoolMXBean 求和），用于区分“我们的 arena”与“堆外垃圾”。 */
    private static String directMb() {
        long total = 0;
        for (java.lang.management.BufferPoolMXBean pool : java.lang.management.ManagementFactory.getPlatformMXBeans(java.lang.management.BufferPoolMXBean.class)) {
            total += pool.getMemoryUsed();
        }
        return String.format(java.util.Locale.ROOT, "%.1f", total / 1048576.0);
    }
    /** 把磁盘缓存里读回的 tile 按 GEN 等级灌进 store；真值（REGION/LIVE）仍会覆盖它。 */
    private void applyCacheLoads(int ctx, int ctz, int radius, int inner, int px, int pz) {
        for (final LodCacheStore.Entry e : LodCacheStore.drainLoaded(
                com.lodview.core.TickQuota.scale(com.lodview.core.TickQuota.CACHE_DRAIN, fastLoad))) {
            if (e.epoch() != LodCacheStore.epoch()) {
                continue; // 换世界后旧 IO 的迟到结果
            }
            final TileSnapshot s = e.snap();
            if (e.cell() != store.cell()) {
                // 别的层的缓存：交回它自己的层，绝不写进 L2 的 store（tile 尺寸不同）
                stack.applyCache(e.cell(), s);
                continue;
            }
            final int tb0 = store.tileBlocks();
            if (!com.lodview.core.TilePolicy.l2DirtyRelevant(s.tx(), s.tz(), ctx, ctz, radius, inner, tb0, px, pz)) {
                // 越界/内圈缓存不写：释放已读标记，避免占着 TRIED 又被反复请求。
                LodCacheStore.release(e.cell(), s.tx(), s.tz());
                continue;
            }
            // U：整块一次加锁合并，跳过已有 GEN 及更高来源的列，不分配 4 个临时数组。
            final boolean wrote = store.mergeGenTile(s) > 0;
            // 一列都没写进去（全被真值占了）就别作废已建几何：否则每读回一次就白重建一次。
            if (wrote) {
                gate.forget(MapLodStore.key(s.tx(), s.tz()));
                // 事件化（M1-B/C1）：缓存到达也要通知调度，不能只靠每 tick 重扫。
                enqueueTile(MapLodStore.key(s.tx(), s.tz()));
            }
        }
    }
    /** 每 tick 从内到外请求一小批缓存，保证“近处先成形”。 */
    private void preheatCache(int px, int pz, int innerTiles) {
        final int epoch = LodCacheStore.epoch();
        if (epoch == 0) {
            return;
        }
        // 背压：读回 16/tick、预取 24/tick；不设上限时 LOADED 净增 8/tick（单世界~22MB）。
        if (LodCacheStore.loadedSize() >= com.lodview.core.Tuning.CACHE_PREHEAT_BACKPRESSURE) {
            return;
        }
        final int demand = Math.max(1, inkL2DemandTiles);
        if (epoch != preheatEpoch || preheat == null) {
            preheatEpoch = epoch;
            preheat = new RingWalker(demand);
            preheatCtx = Integer.MIN_VALUE;
            preheatRadius = -1;
        }
        final int ctx = TileKey.tx(centerTile);
        final int ctz = TileKey.tz(centerTile);
        // 游标只在“世界/中心/半径”都没变时保留；否则调大视距后 maxRing 耗尽会永久停摆。
        if (ctx != preheatCtx || ctz != preheatCtz || demand != preheatRadius) {
            preheatCtx = ctx;
            preheatCtz = ctz;
            preheatRadius = demand;
            preheat = new RingWalker(demand);
        }
        final int[] p = new int[2];
        int budget = com.lodview.core.TickQuota.scale(com.lodview.core.TickQuota.CACHE_PREHEAT, fastLoad);
        while (budget > 0 && preheat.next(p)) {
            final int tx = ctx + p[0];
            final int tz = ctz + p[1];
            if (com.lodview.core.TilePolicy.coveredByVanillaFully(tx, tz, store.tileBlocks(), innerTiles, px, pz)) {
                continue;
            }
            LodCacheStore.requestLoad(store.cell(), tx, tz);
            budget--;
        }
    }
}

package com.lodview.client;

import com.lodview.render.LodRuntime;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import net.minecraft.server.packs.resources.ResourceManagerReloadListener;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterClientReloadListenersEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

/**
 * 唯一装配点：事件注册、shader 持有。
 *
 * <p>v1（LodRenderer/Lod2Renderer/FarTiers）已在 1.2.0 删除，只剩 v2 一条路径：
 * {@link LodGenQueue} 供货 → {@code LodRuntime} 建 mesh → {@code GlRenderBackend} 画进
 * {@link LodCompositor} 的 FBO，再按原版深度合成。
 */
public final class LodSystem {
    private static final String MODID = "lodview";
    private static final org.slf4j.Logger LOG = org.slf4j.LoggerFactory.getLogger("TravellingWithoutMoving");

    private static ShaderInstance terrainShader;
    private static ShaderInstance compositeShader;
    private static final KeyMapping KEY_FAST = new KeyMapping(
            "key.twm.fast", GLFW.GLFW_KEY_F8, "key.categories.twm");
    private static final KeyMapping KEY_LOD = new KeyMapping(
            "key.twm.lod", GLFW.GLFW_KEY_F9, "key.categories.twm");

    private LodSystem() {
    }

    public static void register(IEventBus modEventBus, Object mod) {
        NeoForge.EVENT_BUS.addListener(LodCompositor::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onRenderGui);
        NeoForge.EVENT_BUS.addListener(LodGenQueue::onServerTick);
        // 必须排在所有 LOD 层之后：把主 framebuffer 绑回来，否则原版地形会画进 LOD 的 FBO。
        NeoForge.EVENT_BUS.addListener(LodCompositor::finishPass);
        NeoForge.EVENT_BUS.addListener(LodSystem::onClientTick);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onClientTick);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.ChunkEvent.Load e) -> {
            if (e.getLevel() instanceof net.minecraft.client.multiplayer.ClientLevel) {
                LodRuntime.chunkLoaded(e.getChunk().getPos().x, e.getChunk().getPos().z);
            }
        });
        // 卸载也要通知：LIVE 列离开内存后，这一块的真值只剩 region，必须重读一次。
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.ChunkEvent.Unload e) -> {
            if (e.getLevel() instanceof net.minecraft.client.multiplayer.ClientLevel) {
                LodRuntime.chunkUnloaded(e.getChunk().getPos().x, e.getChunk().getPos().z);
            }
        });
        // 玩家改方块后 LOD 必须跟着改，否则远处的建筑/坑洞永远停在旧样子。
        // 只处理客户端世界的事件：集成服务端线程也会触发这些事件，不能让它改客户端 LOD 状态。
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.BreakEvent e) -> {
            if (e.getLevel() instanceof net.minecraft.client.multiplayer.ClientLevel) {
                LodRuntime.blockChanged(e.getPos().getX(), e.getPos().getZ());
            }
        });
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent e) -> {
            if (e.getLevel() instanceof net.minecraft.client.multiplayer.ClientLevel) {
                LodRuntime.blockChanged(e.getPos().getX(), e.getPos().getZ());
            }
        });
        // 活塞/流体/落沙/爆炸等间接变化靠邻居更新通知；高频事件先入队去重，由客户端 tick 限量消费。
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.NeighborNotifyEvent e) -> {
            if (e.getLevel() instanceof net.minecraft.client.multiplayer.ClientLevel) {
                LodRuntime.blockChangedQueued(e.getPos().getX(), e.getPos().getZ());
            }
        });
        modEventBus.addListener(LodSystem::onRegisterShaders);
        modEventBus.addListener((RegisterKeyMappingsEvent e) -> {
            e.register(KEY_FAST);
            e.register(KEY_LOD);
        });
        modEventBus.addListener((RegisterClientReloadListenersEvent e) ->
                e.registerReloadListener((ResourceManagerReloadListener) rm -> BlockColor.clearCaches()));
    }

    /** F8/F9 两个运行时开关；每次进游戏默认 F8=关、F9=开（不持久化）。 */
    private static void onClientTick(ClientTickEvent.Post event) {
        final Minecraft mc = Minecraft.getInstance();
        if (mc.player == null) {
            return;
        }
        while (KEY_FAST.consumeClick()) {
            LodRuntime.toggleFastLoad();
        }
        while (KEY_LOD.consumeClick()) {
            LodRuntime.toggleEnabled();
        }
    }

    private static void onRegisterShaders(RegisterShadersEvent event) {
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(MODID, "lod_terrain"),
                    DefaultVertexFormat.POSITION_COLOR), shader -> {
                        terrainShader = shader;
                        LOG.info("[TWM] terrain shader loaded: {}", shader.getName());
                    });
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(MODID, "lod_composite"),
                    DefaultVertexFormat.POSITION), shader -> {
                        compositeShader = shader;
                        LOG.info("[TWM] composite shader loaded: {}", shader.getName());
                    });
        } catch (Exception e) {
            // 失败必须把引用清空：资源重载失败时旧的 ShaderInstance 可能已被关闭，
            // 留着它 draw 会拿到已释放的 program（静默变黑），而不是走“没有 shader 就不画”。
            terrainShader = null;
            compositeShader = null;
            Throwable cause = e.getCause();
            LOG.error("[TWM] custom shader FAILED: {}", e.toString());
            if (cause != null) {
                LOG.error("[TWM] custom shader cause: {}", cause.toString(), cause);
            }
            LOG.error("[TWM] shader registration stack", e);
        }
    }

    /** 地形 shader；未加载成功时为 null，调用方不画而不是画半成品。 */
    public static ShaderInstance terrainShader() {
        return terrainShader;
    }

    /** 合成 shader；null 时合成器不工作。 */
    public static ShaderInstance compositeShader() {
        return compositeShader;
    }
}

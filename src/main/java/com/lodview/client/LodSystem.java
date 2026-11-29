package com.lodview.client;

import com.lodview.render.LodRuntime;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import net.minecraft.client.KeyMapping;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

/**
 * 鍞竴瑁呴厤鐐癸細浜嬩欢娉ㄥ唽銆乻hader 鎸佹湁銆佸敮涓€鐨?F12 璋冭瘯 HUD 寮€鍏炽€? *
 * <p>v1锛圠odRenderer/Lod2Renderer/FarTiers锛夊凡鍦?1.2.0 鍒犻櫎锛屽彧鍓?v2 涓€鏉¤矾寰勶細
 * {@link LodGenQueue} 渚涜揣 鈫?{@code LodRuntime} 寤?mesh 鈫?{@code GlRenderBackend} 鐢昏繘
 * {@link LodCompositor} 鐨?FBO锛屽啀鎸夊師鐗堟繁搴﹀悎鎴愩€? */
public final class LodSystem {
    private static final String MODID = "lodview";

    private static ShaderInstance terrainShader;
    private static ShaderInstance compositeShader;
    private static KeyMapping debugKey;
    private static KeyMapping lightKey;

    private LodSystem() {
    }

    public static void register(IEventBus modEventBus, Object mod) {
        NeoForge.EVENT_BUS.addListener(LodCompositor::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onRenderGui);
        NeoForge.EVENT_BUS.addListener(LodGenQueue::onServerTick);
        // 蹇呴』鎺掑湪鎵€鏈?LOD 灞備箣鍚庯細鎶婁富 framebuffer 缁戝洖鏉ワ紝鍚﹀垯鍘熺増鍦板舰浼氱敾杩?LOD 鐨?FBO銆?        NeoForge.EVENT_BUS.addListener(LodCompositor::finishPass);
        NeoForge.EVENT_BUS.addListener(LodSystem::onClientTick);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onClientTick);
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.ChunkEvent.Load e) -> {
            if (e.getLevel() instanceof net.minecraft.client.multiplayer.ClientLevel) {
                LodRuntime.chunkLoaded(e.getChunk().getPos().x, e.getChunk().getPos().z);
            }
        });
        // 鐜╁鏀规柟鍧楀悗 LOD 蹇呴』璺熺潃鏀癸紝鍚﹀垯杩滃鐨勫缓绛?鍧戞礊姘歌繙鍋滃湪鏃ф牱瀛愩€?        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.BreakEvent e) ->
                LodRuntime.blockChanged(e.getPos().getX(), e.getPos().getZ()));
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.EntityPlaceEvent e) ->
                LodRuntime.blockChanged(e.getPos().getX(), e.getPos().getZ()));
        NeoForge.EVENT_BUS.addListener((net.neoforged.neoforge.event.level.BlockEvent.NeighborNotifyEvent e) ->
                LodRuntime.blockChanged(e.getPos().getX(), e.getPos().getZ()));
        modEventBus.addListener(LodSystem::onRegisterShaders);
        modEventBus.addListener(LodSystem::onRegisterKeys);
    }

    private static void onRegisterKeys(RegisterKeyMappingsEvent event) {
        // 鍞竴淇濈暀鐨勬寜閿細F12 鏄鹃殣璋冭瘯 HUD銆傚畠涓嶆敼鍙樹换浣曟覆鏌撹涓猴紝鍙槸鐪嬪緱瑙?鐪嬩笉瑙併€?        debugKey = new KeyMapping("key.lodview.debug", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F12, "key.categories.lodview");
        event.register(debugKey);
        // F11锛氶噰鏍峰垪鐨勫ぉ鍏夎ˉ鍋匡紙澶滈噷杩滄櫙澶粦鏃舵墜鍔ㄥ姞浜紝0/2/4/6 寰幆锛夈€?        lightKey = new KeyMapping("key.lodview.light", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F6, "key.categories.lodview");
        event.register(lightKey);
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        if (debugKey != null) {
            while (debugKey.consumeClick()) {
                LodRuntime.debugHud = !LodRuntime.debugHud;
            }
        }
        if (lightKey != null) {
            while (lightKey.consumeClick()) {
                LodRuntime.cycleLightBoost();
            }
        }
    }

    private static void onRegisterShaders(RegisterShadersEvent event) {
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(MODID, "lod_terrain"),
                    DefaultVertexFormat.POSITION_COLOR), shader -> {
                        terrainShader = shader;
                        System.out.println("[LodView] terrain shader loaded: " + shader.getName());
                    });
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(MODID, "lod_composite"),
                    DefaultVertexFormat.POSITION), shader -> {
                        compositeShader = shader;
                        System.out.println("[LodView] composite shader loaded: " + shader.getName());
                    });
        } catch (Exception e) {
            Throwable cause = e.getCause();
            System.out.println("[LodView] custom shader FAILED: " + e);
            System.out.println("[LodView] custom shader cause: " + cause);
            if (cause != null) {
                cause.printStackTrace(System.out);
            }
            e.printStackTrace(System.out);
        }
    }

    /** 鍦板舰 shader锛涙湭鍔犺浇鎴愬姛鏃朵负 null锛岃皟鐢ㄦ柟涓嶇敾鑰屼笉鏄敾鍗婃垚鍝併€?*/
    public static ShaderInstance terrainShader() {
        return terrainShader;
    }

    /** 鍚堟垚 shader锛沶ull 鏃跺悎鎴愬櫒涓嶅伐浣溿€?*/
    public static ShaderInstance compositeShader() {
        return compositeShader;
    }
}


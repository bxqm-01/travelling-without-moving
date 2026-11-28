package com.lodview.client;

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
 * 唯一装配点（0.4.0 S4）：谁注册什么、F8 怎么切、三个 shader 归谁持有。
 * LodView 只剩 mod 入口与版本常量。
 */
public final class LodSystem {
    private static final String MODID = "lodview";

    private static ShaderInstance terrainShader;
    private static ShaderInstance texShader;
    private static ShaderInstance compositeShader;

    /** F8 诊断：0 全开 / 1 关 L2 / 2 关 L3 / 3 关 L2+L3 / 4 关合成。 */
    public static int mode = 0;
    private static KeyMapping cycleKey;

    /** P0：L2 贴图层暂时停用（片元成本 ~2.3ms，且是 bug 主要来源）。 */
    private static final boolean ENABLE_L2 = false;

    private LodSystem() {
    }

    public static void register(IEventBus modEventBus, Object mod) {
        NeoForge.EVENT_BUS.addListener(LodRenderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRenderer::onRenderGui);
        NeoForge.EVENT_BUS.addListener(Lod2Renderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(Lod2Renderer::onRenderGui);
        NeoForge.EVENT_BUS.addListener(LodCompositor::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(FarTiers::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodGenQueue::onServerTick);
        // 必须排在所有 LOD 层之后：把主 framebuffer 绑回来，否则原版地形会画进 LOD 的 FBO。
        NeoForge.EVENT_BUS.addListener(LodCompositor::finishPass);
        NeoForge.EVENT_BUS.addListener(LodSystem::onClientTick);
        modEventBus.addListener(LodSystem::onRegisterShaders);
        modEventBus.addListener(LodSystem::onRegisterKeys);
        applyMode();
    }

    private static void onRegisterKeys(RegisterKeyMappingsEvent event) {
        cycleKey = new KeyMapping("key.lodview.cycle", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F8, "key.categories.lodview");
        event.register(cycleKey);
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        if (cycleKey == null) {
            return;
        }
        while (cycleKey.consumeClick()) {
            mode = (mode + 1) % 5;
            applyMode();
            System.out.println("[LodView] diagnostic mode = " + mode);
        }
    }

    private static void applyMode() {
        Lod2Renderer.enabled = ENABLE_L2 && mode != 1 && mode != 3;
        LodRenderer.enabled = mode != 2 && mode != 3;
        LodCompositor.enabled = mode != 4;
    }

    private static void onRegisterShaders(RegisterShadersEvent event) {
        try {
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(MODID, "lod_terrain"),
                    DefaultVertexFormat.POSITION_COLOR), shader -> {
                        terrainShader = shader;
                        System.out.println("[LodView] custom shader loaded: " + shader.getName());
                    });
            event.registerShader(new ShaderInstance(event.getResourceProvider(),
                    ResourceLocation.fromNamespaceAndPath(MODID, "lod_terrain_tex"),
                    Lod2Renderer.FMT), shader -> {
                        texShader = shader;
                        System.out.println("[LodView] tex shader loaded: " + shader.getName());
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

    /** 自定义地形 shader；未加载成功时为 null，调用方回退原版 position_color。 */
    public static ShaderInstance terrainShader() {
        return terrainShader;
    }

    /** L2 贴图层 shader；null 时 L2 层不画。 */
    public static ShaderInstance texShader() {
        return texShader;
    }

    /** B 方案合成 shader；null 时回退旧路径。 */
    public static ShaderInstance compositeShader() {
        return compositeShader;
    }
}

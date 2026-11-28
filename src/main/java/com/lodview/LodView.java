package com.lodview;

import java.io.IOException;

import com.lodview.client.FarTiers;
import com.lodview.client.Lod2Renderer;
import com.lodview.client.LodCompositor;
import com.lodview.client.LodGenQueue;
import com.lodview.client.LodRenderer;
import com.mojang.blaze3d.platform.InputConstants;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;

import net.minecraft.client.KeyMapping;
import net.minecraft.client.renderer.ShaderInstance;
import net.minecraft.resources.ResourceLocation;
import net.neoforged.api.distmarker.Dist;
import net.neoforged.bus.api.IEventBus;
import net.neoforged.fml.common.Mod;
import net.neoforged.neoforge.client.event.ClientTickEvent;
import net.neoforged.neoforge.client.event.RegisterKeyMappingsEvent;
import net.neoforged.neoforge.client.event.RegisterShadersEvent;
import net.neoforged.neoforge.common.NeoForge;
import org.lwjgl.glfw.GLFW;

@Mod(value = LodView.MODID, dist = Dist.CLIENT)
public final class LodView {

    public static final String MODID = "lodview";

    private static ShaderInstance terrainShader;
    private static ShaderInstance texShader;
    private static ShaderInstance compositeShader;

    /** F8 诊断模式：0 全开 / 1 关 L2 / 2 关 L3 / 3 关 L2+L3 / 4 关合成。 */
    public static int mode = 0;
    private static KeyMapping cycleKey;

    public LodView(IEventBus modEventBus) {
        NeoForge.EVENT_BUS.addListener(LodRenderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRenderer::onRenderGui);
        NeoForge.EVENT_BUS.addListener(Lod2Renderer::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(Lod2Renderer::onRenderGui);
        NeoForge.EVENT_BUS.addListener(LodCompositor::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(FarTiers::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodGenQueue::onServerTick);
        // 必须排在所有 LOD 层之后：把主 framebuffer 绑回来，否则原版地形会画进 LOD 的 FBO。
        NeoForge.EVENT_BUS.addListener(LodCompositor::finishPass);
        NeoForge.EVENT_BUS.addListener(LodView::onClientTick);
        modEventBus.addListener(this::onRegisterShaders);
        modEventBus.addListener(this::onRegisterKeys);
        applyMode();
        System.out.println("[LodView] renderer registered");
    }

    private void onRegisterKeys(RegisterKeyMappingsEvent event) {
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

    /** P0：L2 贴图层暂时停用（片元成本 ~2.3ms，且是目前 bug 的主要来源）。 */
    private static final boolean ENABLE_L2 = false;

    private static void applyMode() {
        Lod2Renderer.enabled = ENABLE_L2 && mode != 1 && mode != 3;
        LodRenderer.enabled = mode != 2 && mode != 3;
        LodCompositor.enabled = mode != 4;
    }

    private void onRegisterShaders(RegisterShadersEvent event) {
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
    public static ShaderInstance getTerrainShader() {
        return terrainShader;
    }

    /** L2 贴图层 shader；未加载成功时为 null（L2 层就不画，L3 层照常）。 */
    public static ShaderInstance getTexShader() {
        return texShader;
    }

    /** B 方案合成 shader；null 时 LOD 回到旧路径（直接画主 framebuffer）。 */
    public static ShaderInstance getCompositeShader() {
        return compositeShader;
    }
}

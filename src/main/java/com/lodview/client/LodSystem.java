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
    private static KeyMapping v2Key;
    private static KeyMapping compositorKey;
    private static KeyMapping viewKey;

    /**
     * P4 新执行层总开关（F10 切换；F9 被整合包小地图占用）。默认 false：旧 L2/L3/FarTiers 路径行为与 0.4.8 完全一致。
     * 打开后 {@link LodRenderer#enabled} 被置 false，旧路径与 FarTiers 一起停，v2 接管。
     */
    public static boolean USE_V2 = false;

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
        // P4：v2 只在 USE_V2 时做事；必须排在 finishPass 之前（它复用合成器的 pass）。
        NeoForge.EVENT_BUS.addListener(LodRuntime::onRenderLevelStage);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onRenderGui);
        NeoForge.EVENT_BUS.addListener(LodGenQueue::onServerTick);
        // 必须排在所有 LOD 层之后：把主 framebuffer 绑回来，否则原版地形会画进 LOD 的 FBO。
        NeoForge.EVENT_BUS.addListener(LodCompositor::finishPass);
        NeoForge.EVENT_BUS.addListener(LodSystem::onClientTick);
        NeoForge.EVENT_BUS.addListener(LodRuntime::onClientTick);
        modEventBus.addListener(LodSystem::onRegisterShaders);
        modEventBus.addListener(LodSystem::onRegisterKeys);
        applyMode();
    }

    private static void onRegisterKeys(RegisterKeyMappingsEvent event) {
        cycleKey = new KeyMapping("key.lodview.cycle", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F8, "key.categories.lodview");
        event.register(cycleKey);
        // 换一个全新的翻译键：options.txt 里旧的 key.lodview.v2=f9 会永久覆盖新默认值，
        // 只有换键名才能让默认 G 生效（老玩家不会被历史绑定锁死）。
        v2Key = new KeyMapping("key.lodview.v2toggle", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_G, "key.categories.lodview");
        event.register(v2Key);
        // F6/F7：视角诊断——绕过合成、切换视图源，用于定位“摊平/镜像”。
        compositorKey = new KeyMapping("key.lodview.compositor", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F6, "key.categories.lodview");
        event.register(compositorKey);
        viewKey = new KeyMapping("key.lodview.viewmode", InputConstants.Type.KEYSYM,
                GLFW.GLFW_KEY_F7, "key.categories.lodview");
        event.register(viewKey);
    }

    private static void onClientTick(ClientTickEvent.Post event) {
        if (compositorKey != null) {
            while (compositorKey.consumeClick()) {
                LodCompositor.enabled = !LodCompositor.enabled;
                System.out.println("[LodView] compositor = " + (LodCompositor.enabled ? "ON" : "OFF(F6)"));
            }
        }
        if (viewKey != null) {
            while (viewKey.consumeClick()) {
                com.lodview.render.LodRuntime.cycleViewMode();
            }
        }
        if (v2Key != null) {
            while (v2Key.consumeClick()) {
                USE_V2 = !USE_V2;
                com.lodview.render.LodRuntime.shutdown();
                applyMode();
                System.out.println("[LodView] v2 execution layer = " + (USE_V2 ? "ON" : "OFF"));
            }
        }
        if (cycleKey == null) {
            return;
        }
        while (cycleKey.consumeClick()) {
            mode = (mode + 1) % 5;
            applyMode();
            System.out.println("[LodView] diagnostic mode = " + mode);
        }
    }

    /**
     * 由 mode 与 {@link #USE_V2} 推导各层开关。USE_V2=false 时前两行与 0.4.8 完全一致
     * （仅多了 {@code !USE_V2} 这个恒真因子）；USE_V2=true 时旧 L2/L3 与 FarTiers 全停。
     *
     * <p>public 的唯一理由是回退：v2 出异常时 {@code LodRuntime} 会关掉 USE_V2，需要在那边
     * 重新推导一遍，否则旧路径会一直停在 enabled=false（等于两层一起消失）。
     */
    public static void applyMode() {
        Lod2Renderer.enabled = !USE_V2 && ENABLE_L2 && mode != 1 && mode != 3;
        LodRenderer.enabled = !USE_V2 && mode != 2 && mode != 3;
        LodCompositor.enabled = mode != 4; // v2 复用同一套 FBO 合成，不因 USE_V2 关闭
        // v2 顶替的就是 L2/L3 两层的活：mode=2（关 L3）与 mode=3（全关）时同样不画
        LodRuntime.enabled = USE_V2 && mode != 2 && mode != 3;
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

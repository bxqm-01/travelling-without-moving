package com.lodview.client;

import com.lodview.LodView;
import com.lodview.render.LodScreenBounds;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.VertexBuffer;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

import org.lwjgl.opengl.GL11;

/**
 * B 方案合成器：LOD 先画进自己的颜色+深度 FBO，原版地形照常画进主 framebuffer；
 * 到 AFTER_CUTOUT_BLOCKS 再逐像素比较「LOD 视空间距离」与「原版深度还原出的视空间距离」，
 * LOD 更远就让位给真地形。
 *
 * <p>FBO/深度 scratch/全屏三角形由 {@link LodRenderTargets} 持有；本类只做编排与合成 draw。
 */
public final class LodCompositor {

    /** 关掉就回到旧路径：LOD 直接画主 framebuffer（深度会压盖地形，仅用于回退）。 */
    public static boolean enabled = true;

    private LodCompositor() {
    }

    /** L3/L2 的 handler 都会调；只有第一次真正绑 FBO 并清屏。 */
    public static boolean beginIfNeeded(Minecraft mc) {
        if (!enabled) {
            return false;
        }
        return LodRenderTargets.beginIfNeeded(mc);
    }

    public static void markDrew() {
        LodRenderTargets.markDrew();
    }

    public static boolean isPassOpen() {
        return LodRenderTargets.isPassOpen();
    }

    /** L2 handler 的 finally 里调：把主 framebuffer 绑回去。 */
    public static void endPass(Minecraft mc) {
        LodRenderTargets.endPass(mc);
    }

    /** 所有 LOD 层都画完后（AFTER_SKY 的最后一个监听器）必须把主 framebuffer 绑回来，
     * 否则原版实心/切边地形会画进 lodTarget，屏幕上只剩天空和水。 */
    public static void finishPass(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        LodRenderTargets.endPass(Minecraft.getInstance());
    }

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            return;
        }
        if (!enabled || !LodRenderTargets.hasDrew() || LodRenderTargets.isPassOpen()) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        if (main == null || !LodRenderTargets.matches(main.width, main.height)) {
            return;
        }
        ShaderInstance shader = LodView.getCompositeShader();
        if (shader == null) {
            return;
        }
        LodRenderTargets.clearDrew();
        final int w = LodRenderTargets.width();
        final int h = LodRenderTargets.height();
        final LodScreenBounds.Rect rect = LodScreenBounds.pixelRect(main.width, main.height, 2);
        if (rect == null) {
            return;
        }

        // 原版深度：只拷 LodScreenBounds 这一块到独立 depth-only FBO，
        // 避免在绑定主 FB 时采样自己的深度附件（也省掉全屏深度带宽）。
        LodRenderTargets.copyDepthScissored(main, rect, w, h);
        main.bindWrite(true);

        float lodNear = com.lodview.render.GlRenderBackend.viewNear;
        float lodFar = com.lodview.render.GlRenderBackend.viewFar;
        // 原版投影 far = rd(区块) × 64；直接用常量，避免从 P×B 反解（会被 bob 污染）。
        int rdChunks = Minecraft.getInstance().options.getEffectiveRenderDistance();
        float vanNear = 0.05f;
        float vanFar = Math.max(64.0f, rdChunks * 64.0f);

        final VertexBuffer fullscreen = LodRenderTargets.fullscreen();

        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.setShaderTexture(0, LodRenderTargets.colorTextureId());
        RenderSystem.setShaderTexture(1, LodRenderTargets.depthTextureId());
        RenderSystem.setShaderTexture(2, LodRenderTargets.vanillaDepthTextureId());
        shader.safeGetUniform("LodNear").set(lodNear);
        shader.safeGetUniform("LodFar").set(lodFar);
        shader.safeGetUniform("VanNear").set(vanNear);
        shader.safeGetUniform("VanFar").set(vanFar);

        fullscreen.bind();
        final boolean useScissor = LodRenderTargets.scissorEnabled();
        final boolean scissorWas;
        final int[] prevScissor = LodRenderTargets.scissorBox();
        if (useScissor) {
            scissorWas = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissor);
            RenderSystem.enableScissor(rect.x(), rect.y(), rect.w(), rect.h());
        } else {
            scissorWas = false;
        }
        try {
            fullscreen.drawWithShader(LodRenderTargets.IDENTITY, LodRenderTargets.IDENTITY, shader);
        } finally {
            if (useScissor) {
                if (scissorWas) {
                    RenderSystem.enableScissor(prevScissor[0], prevScissor[1], prevScissor[2], prevScissor[3]);
                } else {
                    RenderSystem.disableScissor();
                }
            }
        }
        VertexBuffer.unbind();

        RenderSystem.depthMask(true);
        RenderSystem.enableDepthTest();
        RenderSystem.enableBlend();
        RenderSystem.enableCull();
    }
}

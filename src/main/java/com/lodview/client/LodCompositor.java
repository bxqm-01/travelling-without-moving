package com.lodview.client;

import com.lodview.LodView;
import com.lodview.render.LodScreenBounds;
import com.mojang.blaze3d.pipeline.RenderTarget;
import com.mojang.blaze3d.pipeline.TextureTarget;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.Tesselator;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import net.neoforged.neoforge.client.event.RenderLevelStageEvent;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;

/**
 * B 方案合成器：
 * L2/L3 先画进自己的颜色+深度 FBO（两层的内部遮挡正常，且不受原版 far 裁剪）；
 * 原版地形照常画进主 framebuffer；到 AFTER_CUTOUT_BLOCKS 再逐像素比较
 * 「LOD 视空间距离」与「原版深度还原出的视空间距离」，LOD 更远就让位给真地形。
 *
 * 这样 LOD 与真地形不共享深度缓冲，far 不同也不会出现「LOD 恒压地形」。
 */
public final class LodCompositor {

    /** 关掉就回到旧路径：LOD 直接画主 framebuffer（深度会压盖地形，仅用于回退）。 */
    public static boolean enabled = true;
    /** V3a 回退开关：关闭后合成 pass 仍整屏跑（等价 1.5.44）。 */
    private static final boolean SCISSOR = !Boolean.getBoolean("lodview.noscissor");

    private static TextureTarget lodTarget;
    private static TextureTarget depthScratch;
    private static VertexBuffer fullscreen;
    private static boolean passOpen;
    private static boolean drew;
    private static int w = -1;
    private static int h = -1;

    private LodCompositor() {
    }

    /** L3/L2 的 handler 都会调；只有第一次真正绑 FBO 并清屏。 */
    public static boolean beginIfNeeded(Minecraft mc) {
        if (!enabled || mc.level == null) {
            return false;
        }
        if (passOpen) {
            return true;
        }
        RenderTarget main = mc.getMainRenderTarget();
        if (main == null || main.width <= 0 || main.height <= 0) {
            return false;
        }
        if (lodTarget == null || w != main.width || h != main.height) {
            if (lodTarget != null) {
                lodTarget.destroyBuffers();
            }
            if (depthScratch != null) {
                depthScratch.destroyBuffers();
            }
            lodTarget = new TextureTarget(main.width, main.height, true, true);
            depthScratch = new TextureTarget(main.width, main.height, true, true);
            w = main.width;
            h = main.height;
        }
        lodTarget.setClearColor(0.0f, 0.0f, 0.0f, 0.0f);
        lodTarget.clear(true);
        lodTarget.bindWrite(true);
        passOpen = true;
        drew = false;
        return true;
    }

    public static void markDrew() {
        drew = true;
    }

    public static boolean isPassOpen() {
        return passOpen;
    }

    /** L2 handler 的 finally 里调：把主 framebuffer 绑回去。 */
    public static void endPass(Minecraft mc) {
        if (!passOpen) {
            return;
        }
        passOpen = false;
        RenderTarget main = mc.getMainRenderTarget();
        if (main != null) {
            main.bindWrite(true);
        }
    }

    /** 所有 LOD 层都画完后（AFTER_SKY 的最后一个监听器）必须把主 framebuffer 绑回来，
     * 否则原版实心/切边地形会画进 lodTarget，屏幕上只剩天空和水。 */
    public static void finishPass(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_SKY) {
            return;
        }
        if (passOpen) {
            endPass(Minecraft.getInstance());
        }
    }

    public static void onRenderLevelStage(RenderLevelStageEvent event) {
        if (event.getStage() != RenderLevelStageEvent.Stage.AFTER_CUTOUT_BLOCKS) {
            return;
        }
        if (!enabled || !drew || lodTarget == null || depthScratch == null || passOpen) {
            return;
        }
        Minecraft mc = Minecraft.getInstance();
        RenderTarget main = mc.getMainRenderTarget();
        if (main == null || main.width != w || main.height != h) {
            return;
        }
        ShaderInstance shader = LodView.getCompositeShader();
        if (shader == null) {
            return;
        }
        drew = false;
        final LodScreenBounds.Rect rect = LodScreenBounds.pixelRect(main.width, main.height, 2);
        if (rect == null) {
            return;
        }

        // 原版深度：拷到 scratch，避免在绑定主 FB 时采样自己的深度附件
        depthScratch.copyDepthFrom(main);
        main.bindWrite(true);

        Matrix4f identity = new Matrix4f();
        float lodNear = com.lodview.render.GlRenderBackend.viewNear;
        float lodFar = com.lodview.render.GlRenderBackend.viewFar;
        // 原版投影 far = rd(区块) × 64；直接用常量，避免从 P×B 反解（会被 bob 污染）。
        int rdChunks = Minecraft.getInstance().options.getEffectiveRenderDistance();
        float vanNear = 0.05f;
        float vanFar = Math.max(64.0f, rdChunks * 64.0f);

        if (fullscreen == null) {
            fullscreen = buildFullscreenTriangle();
        }

        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(false);
        RenderSystem.disableBlend();
        RenderSystem.disableCull();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        RenderSystem.setShaderTexture(0, lodTarget.getColorTextureId());
        RenderSystem.setShaderTexture(1, lodTarget.getDepthTextureId());
        RenderSystem.setShaderTexture(2, depthScratch.getDepthTextureId());
        shader.safeGetUniform("LodNear").set(lodNear);
        shader.safeGetUniform("LodFar").set(lodFar);
        shader.safeGetUniform("VanNear").set(vanNear);
        shader.safeGetUniform("VanFar").set(vanFar);

        fullscreen.bind();
        final boolean useScissor = SCISSOR;
        final boolean scissorWas;
        final int[] prevScissor = new int[4];
        if (useScissor) {
            scissorWas = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissor);
            RenderSystem.enableScissor(rect.x(), rect.y(), rect.w(), rect.h());
        } else {
            scissorWas = false;
        }
        try {
            fullscreen.drawWithShader(identity, identity, shader);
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

    private static VertexBuffer buildFullscreenTriangle() {
        BufferBuilder b = Tesselator.getInstance().begin(VertexFormat.Mode.TRIANGLES, DefaultVertexFormat.POSITION);
        b.addVertex(-1.0f, -1.0f, 0.0f);
        b.addVertex(3.0f, -1.0f, 0.0f);
        b.addVertex(-1.0f, 3.0f, 0.0f);
        MeshData mesh = b.build();
        VertexBuffer vb = new VertexBuffer(VertexBuffer.Usage.STATIC);
        vb.bind();
        try {
            vb.upload(mesh);
        } finally {
            mesh.close();
        }
        VertexBuffer.unbind();
        return vb;
    }
}

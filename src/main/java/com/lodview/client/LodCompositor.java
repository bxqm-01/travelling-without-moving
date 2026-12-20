package com.lodview.client;

import com.lodview.LodView;
import com.lodview.render.LodScreenBounds;
import com.mojang.blaze3d.platform.GlStateManager;
import com.mojang.blaze3d.platform.TextureUtil;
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

import java.nio.IntBuffer;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL30;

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
    private static int depthFbo = -1;
    private static int depthTex = -1;
    private static VertexBuffer fullscreen;
    private static boolean passOpen;
    private static boolean drew;
    private static int w = -1;
    private static int h = -1;
    private static final Matrix4f IDENTITY = new Matrix4f();
    private static final int[] SCISSOR_BOX = new int[4];
    private static final int[] DEPTH_SCISSOR_BOX = new int[4];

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
            destroyDepthTarget();
            lodTarget = new TextureTarget(main.width, main.height, true, true);
            createDepthTarget(main.width, main.height);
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
        if (!enabled || !drew || lodTarget == null || depthFbo < 0 || depthTex < 0 || passOpen) {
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

        // 原版深度：只拷 LodScreenBounds 这一块到独立 depth-only FBO，
        // 避免在绑定主 FB 时采样自己的深度附件（也省掉全屏深度带宽）。
        copyDepthScissored(main, rect, w, h);
        main.bindWrite(true);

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
        RenderSystem.setShaderTexture(2, depthTex);
        shader.safeGetUniform("LodNear").set(lodNear);
        shader.safeGetUniform("LodFar").set(lodFar);
        shader.safeGetUniform("VanNear").set(vanNear);
        shader.safeGetUniform("VanFar").set(vanFar);

        fullscreen.bind();
        final boolean useScissor = SCISSOR;
        final boolean scissorWas;
        final int[] prevScissor = SCISSOR_BOX;
        if (useScissor) {
            scissorWas = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
            GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prevScissor);
            RenderSystem.enableScissor(rect.x(), rect.y(), rect.w(), rect.h());
        } else {
            scissorWas = false;
        }
        try {
            fullscreen.drawWithShader(IDENTITY, IDENTITY, shader);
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

    /** 仅深度附件 FBO：不再为 depth scratch 分配一份无用的全尺寸颜色纹理。 */
    private static void createDepthTarget(int width, int height) {
        final int prevUnit = GlStateManager._getActiveTexture();
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        final int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            depthTex = TextureUtil.generateTextureId();
            GlStateManager._bindTexture(depthTex);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL11.GL_CLAMP);
            GlStateManager._texParameter(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL11.GL_CLAMP);
            // 与 Minecraft RenderTarget 的主深度纹理格式一致（GL_DEPTH_COMPONENT + GL_FLOAT），
            // glBlitFramebuffer 要求源/目标深度格式匹配。
            GlStateManager._texImage2D(GL11.GL_TEXTURE_2D, 0, GL11.GL_DEPTH_COMPONENT, width, height, 0,
                    GL11.GL_DEPTH_COMPONENT, GL11.GL_FLOAT, (IntBuffer) null);
            depthFbo = GlStateManager.glGenFramebuffers();
            GlStateManager._glBindFramebuffer(GL30.GL_FRAMEBUFFER, depthFbo);
            GlStateManager._glFramebufferTexture2D(GL30.GL_FRAMEBUFFER, GL30.GL_DEPTH_ATTACHMENT,
                    GL11.GL_TEXTURE_2D, depthTex, 0);
            GL11.glDrawBuffer(GL11.GL_NONE);
            GL11.glReadBuffer(GL11.GL_NONE);
            final int status = GlStateManager.glCheckFramebufferStatus(GL30.GL_FRAMEBUFFER);
            if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
                destroyDepthTarget();
                throw new IllegalStateException("TWM depth scratch FBO incomplete: 0x" + Integer.toHexString(status));
            }
        } finally {
            GlStateManager._bindTexture(prevTex);
            GlStateManager._activeTexture(prevUnit);
        }
    }

    private static void destroyDepthTarget() {
        if (depthFbo >= 0) {
            GlStateManager._glDeleteFramebuffers(depthFbo);
            depthFbo = -1;
        }
        if (depthTex >= 0) {
            TextureUtil.releaseTextureId(depthTex);
            depthTex = -1;
        }
    }

    /** 主 FB 深度 → depth scratch，只拷贝 scissor 区域（与合成 pass 同一矩形）。 */
    private static void copyDepthScissored(RenderTarget main, LodScreenBounds.Rect rect, int dstW, int dstH) {
        final boolean scissorWas = GL11.glIsEnabled(GL11.GL_SCISSOR_TEST);
        final int[] prev = DEPTH_SCISSOR_BOX;
        GL11.glGetIntegerv(GL11.GL_SCISSOR_BOX, prev);
        if (SCISSOR) {
            RenderSystem.enableScissor(rect.x(), rect.y(), rect.w(), rect.h());
        } else {
            RenderSystem.disableScissor();
        }
        try {
            GlStateManager._glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, main.frameBufferId);
            GlStateManager._glBindFramebuffer(GL30.GL_DRAW_FRAMEBUFFER, depthFbo);
            GlStateManager._glBlitFrameBuffer(0, 0, main.width, main.height, 0, 0, dstW, dstH,
                    GL11.GL_DEPTH_BUFFER_BIT, GL11.GL_NEAREST);
        } finally {
            if (scissorWas) {
                RenderSystem.enableScissor(prev[0], prev[1], prev[2], prev[3]);
            } else {
                RenderSystem.disableScissor();
            }
        }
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

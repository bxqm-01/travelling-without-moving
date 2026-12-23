package com.lodview.client;

import com.lodview.core.SwitchTable;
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

import java.nio.IntBuffer;

import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL30;

/**
 * LOD 的离屏渲染目标与深度暂存（纯 GL 资源，不参与合成逻辑）。
 *
 * <p>职责：LOD 颜色+深度 FBO（{@link TextureTarget}）、原版深度副本的 depth-only FBO、
 * 全屏三角形 VBO、pass 生命周期标记，以及 scissored 深度拷贝。
 * 合成判断、shader uniform 与 draw 留在 {@link LodCompositor}。
 */
final class LodRenderTargets {

    private static final boolean SCISSOR = SwitchTable.scissor();
    static final Matrix4f IDENTITY = new Matrix4f();

    private static TextureTarget lodTarget;
    private static int depthFbo = -1;
    private static int depthTex = -1;
    private static VertexBuffer fullscreen;
    private static boolean passOpen;
    private static boolean drew;
    private static int w = -1;
    private static int h = -1;
    private static final int[] SCISSOR_BOX = new int[4];
    private static final int[] DEPTH_SCISSOR_BOX = new int[4];

    private LodRenderTargets() {
    }

    /** L3/L2 的 handler 都会调；只有第一次真正绑 FBO 并清屏。 */
    static boolean beginIfNeeded(Minecraft mc) {
        if (mc.level == null) {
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

    static void markDrew() {
        drew = true;
    }

    static boolean isPassOpen() {
        return passOpen;
    }

    static boolean hasDrew() {
        return drew;
    }

    static void clearDrew() {
        drew = false;
    }

    static boolean matches(int width, int height) {
        return lodTarget != null && depthFbo >= 0 && depthTex >= 0 && w == width && h == height;
    }

    static int width() {
        return w;
    }

    static int height() {
        return h;
    }

    static int colorTextureId() {
        return lodTarget.getColorTextureId();
    }

    static int depthTextureId() {
        return lodTarget.getDepthTextureId();
    }

    static int vanillaDepthTextureId() {
        return depthTex;
    }

    static void endPass(Minecraft mc) {
        if (!passOpen) {
            return;
        }
        passOpen = false;
        RenderTarget main = mc.getMainRenderTarget();
        if (main != null) {
            main.bindWrite(true);
        }
    }

    /** 光影探针：shader.apply() 之后把 LOD 离屏目标重新绑回来（不清屏）。 */
    static void rebindOpen() {
        if (passOpen && lodTarget != null) {
            lodTarget.bindWrite(false);
        }
    }

    static VertexBuffer fullscreen() {
        if (fullscreen == null) {
            fullscreen = buildFullscreenTriangle();
        }
        return fullscreen;
    }

    /** 主 FB 深度 → depth scratch，只拷贝 scissor 区域（与合成 pass 同一矩形）。 */
    static void copyDepthScissored(RenderTarget main, LodScreenBounds.Rect rect, int dstW, int dstH) {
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

    static boolean scissorEnabled() {
        return SCISSOR;
    }

    static int[] scissorBox() {
        return SCISSOR_BOX;
    }

    /** 关闭 LOD / 换世界：丢弃离屏 FBO、深度暂存与全屏三角形，下一次 begin 重新创建。 */
    static void dispose() {
        passOpen = false;
        drew = false;
        if (fullscreen != null) {
            fullscreen.close();
            fullscreen = null;
        }
        destroyDepthTarget();
        if (lodTarget != null) {
            lodTarget.destroyBuffers();
            lodTarget = null;
        }
        w = -1;
        h = -1;
    }
}

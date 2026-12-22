package com.lodview.render;

import com.lodview.core.MistField;
import com.mojang.blaze3d.platform.GlStateManager;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL13;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** mist 字段的 512×512 R8 纹理（渲染线程懒创建/按 version 上传）。 */
final class MistTexture {
    private static int id;
    private static int lastVersion = -1;
    /**
     * 常驻的直缓像素缓冲：避免每次上传都分配一段新的 DirectByteBuffer 交给 GC/Cleaner。
     * （1.5.80 仍崩在同一处，说明仅靠常驻缓冲不够；1.5.81 起还重点防范其它模组残留的
     * UNPACK_* / 像素解包 PBO 状态，见 ensure() 中的保存/重置/恢复。）
     */
    private static ByteBuffer pixels;

    private MistTexture() {
    }

    static int ensure(MistField field) {
        if (field == null || !field.ready()) {
            return 0;
        }
        // Fast path: texture already uploaded for this field version. Do NOT touch GL state
        // (glGetInteger / activeTexture / bindTexture) here; this runs once per active layer
        // per frame and synchronous queries were a measurable steady-frame cost.
        if (id != 0 && lastVersion == field.version()) {
            return id;
        }
        // 必须走 GlStateManager 的绑定缓存：裸 glBindTexture 会让缓存与实际绑定不一致，
        // 后续原版/其它模组用 _bindTexture 时可能跳过真正的绑定，出现皮肤/贴图错乱。
        final int prevUnit = GlStateManager._getActiveTexture();
        GlStateManager._activeTexture(GL13.GL_TEXTURE0);
        final int prevTex = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
        try {
            if (id == 0) {
                id = GlStateManager._genTexture();
                GlStateManager._bindTexture(id);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
                GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
                lastVersion = -1;
            }
            if (lastVersion != field.version()) {
                final byte[] data = field.density();
                if (pixels == null || pixels.capacity() < data.length) {
                    pixels = ByteBuffer.allocateDirect(data.length).order(ByteOrder.nativeOrder());
                }
                final ByteBuffer buf = pixels;
                buf.clear();
                buf.put(data);
                buf.flip();
                GlStateManager._bindTexture(id);
                // 其他模组可能留下“像素解包 PBO”或非默认的 UNPACK_* 状态：
                // 一旦 GL_PIXEL_UNPACK_BUFFER 非 0，glTex(Sub)Image2D 会把 ByteBuffer 指针当 PBO 偏移，
                // 或按残留的 ROW_LENGTH/SKIP_* 越界读取客户端内存 ⇒ nvoglv64 里随机访问违例。
                // 上传前完整保存并重置这些状态，上传后原样恢复，不污染其它模组。
                final int prevPbo = GL11.glGetInteger(GL21.GL_PIXEL_UNPACK_BUFFER_BINDING);
                final int prevSwap = GL11.glGetInteger(GL11.GL_UNPACK_SWAP_BYTES);
                final int prevLsb = GL11.glGetInteger(GL11.GL_UNPACK_LSB_FIRST);
                final int prevRow = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
                final int prevSkipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
                final int prevSkipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
                final int prevAlign = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
                final int prevImageHeight = GL11.glGetInteger(GL12.GL_UNPACK_IMAGE_HEIGHT);
                final int prevSkipImages = GL11.glGetInteger(GL12.GL_UNPACK_SKIP_IMAGES);
                GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SWAP_BYTES, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_LSB_FIRST, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
                GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 1);
                GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, 0);
                GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, 0);
                try {
                    if (lastVersion < 0) {
                        GL30.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, MistField.SIZE, MistField.SIZE, 0,
                                GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf);
                    } else {
                        GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, MistField.SIZE, MistField.SIZE,
                                GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf);
                    }
                } finally {
                    GL11.glPixelStorei(GL11.GL_UNPACK_SWAP_BYTES, prevSwap);
                    GL11.glPixelStorei(GL11.GL_UNPACK_LSB_FIRST, prevLsb);
                    GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, prevRow);
                    GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, prevSkipRows);
                    GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, prevSkipPixels);
                    GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, prevAlign);
                    GL11.glPixelStorei(GL12.GL_UNPACK_IMAGE_HEIGHT, prevImageHeight);
                    GL11.glPixelStorei(GL12.GL_UNPACK_SKIP_IMAGES, prevSkipImages);
                    GL15.glBindBuffer(GL21.GL_PIXEL_UNPACK_BUFFER, prevPbo);
                }
                lastVersion = field.version();
            }
        } finally {
            GlStateManager._bindTexture(prevTex);
            GlStateManager._activeTexture(prevUnit);
        }
        return id;
    }

    static void dispose() {
        if (id != 0) {
            GlStateManager._deleteTexture(id);
            id = 0;
            lastVersion = -1;
        }
    }
}

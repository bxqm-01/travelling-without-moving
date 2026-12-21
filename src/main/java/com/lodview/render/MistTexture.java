package com.lodview.render;

import com.lodview.core.MistField;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL30;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;

/** mist 字段的 512×512 R8 纹理（渲染线程懒创建/按 version 上传）。 */
final class MistTexture {
    private static int id;
    private static int lastVersion = -1;

    private MistTexture() {
    }

    static int ensure(MistField field) {
        if (field == null || !field.ready()) {
            return 0;
        }
        if (id == 0) {
            id = GL11.glGenTextures();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_LINEAR);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_S, GL12.GL_CLAMP_TO_EDGE);
            GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_WRAP_T, GL12.GL_CLAMP_TO_EDGE);
            lastVersion = -1;
        }
        if (lastVersion != field.version()) {
            final byte[] data = field.density();
            final ByteBuffer buf = ByteBuffer.allocateDirect(data.length).order(ByteOrder.nativeOrder());
            buf.put(data);
            buf.flip();
            GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
            if (lastVersion < 0) {
                GL30.glTexImage2D(GL11.GL_TEXTURE_2D, 0, GL30.GL_R8, MistField.SIZE, MistField.SIZE, 0,
                        GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf);
            } else {
                GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, MistField.SIZE, MistField.SIZE,
                        GL11.GL_RED, GL11.GL_UNSIGNED_BYTE, buf);
            }
            lastVersion = field.version();
        }
        GL11.glBindTexture(GL11.GL_TEXTURE_2D, 0);
        return id;
    }

    static void dispose() {
        if (id != 0) {
            GL11.glDeleteTextures(id);
            id = 0;
            lastVersion = -1;
        }
    }
}

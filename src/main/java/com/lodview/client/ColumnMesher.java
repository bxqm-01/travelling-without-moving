package com.lodview.client;

import com.mojang.blaze3d.vertex.BufferBuilder;

/**
 * 列式 LOD 的唯一 mesh 生成器（0.4.0 S3）：平顶 + 四向侧壁，邻居更低时补墙。
 * L3（1 格）与 FarTiers（4/8/128 格）共用；差异只通过 cell / yOffset / skirtDepth 表达。
 */
public final class ColumnMesher {
    private ColumnMesher() {
    }

    public static void emit(BufferBuilder buffer, int[] heights, int[] colors, int width, int cells,
                            int wx0, int wz0, int cell, float yOffset, int skirtDepth) {
        for (int z = 0; z < cells; z++) {
            for (int x = 0; x < cells; x++) {
                int center = (z + 1) * width + (x + 1);
                int h = heights[center];
                if (h == Integer.MIN_VALUE) {
                    continue;
                }
                int color = colors[center];
                float y = h + yOffset;
                int wx = wx0 + x * cell;
                int wz = wz0 + z * cell;

                buffer.addVertex(wx, y, wz).setColor(color);
                buffer.addVertex(wx, y, wz + cell).setColor(color);
                buffer.addVertex(wx + cell, y, wz + cell).setColor(color);
                buffer.addVertex(wx + cell, y, wz).setColor(color);

                wall(buffer, heights[center - width], h, wx, wz, wx + cell, wz, y, color, 0.8f, yOffset, skirtDepth);
                wall(buffer, heights[center + width], h, wx + cell, wz + cell, wx, wz + cell, y, color, 0.8f, yOffset, skirtDepth);
                wall(buffer, heights[center - 1], h, wx, wz + cell, wx, wz, y, color, 0.6f, yOffset, skirtDepth);
                wall(buffer, heights[center + 1], h, wx + cell, wz, wx + cell, wz + cell, y, color, 0.6f, yOffset, skirtDepth);
            }
        }
    }

    private static void wall(BufferBuilder buffer, int neighborHeight, int h,
                             float x1, float z1, float x2, float z2, float topY, int color,
                             float faceShade, float yOffset, int skirtDepth) {
        int base = neighborHeight;
        if (base == Integer.MIN_VALUE) {
            base = h - skirtDepth;
        }
        float bottom = base + yOffset;
        if (bottom >= topY) {
            return;
        }
        int shaded = shade(color, faceShade);
        buffer.addVertex(x1, bottom, z1).setColor(shaded);
        buffer.addVertex(x1, topY, z1).setColor(shaded);
        buffer.addVertex(x2, topY, z2).setColor(shaded);
        buffer.addVertex(x2, bottom, z2).setColor(shaded);
    }

    private static int shade(int color, float f) {
        int a = (color >>> 24) & 0xFF;
        int r = (int) (((color >> 16) & 0xFF) * f);
        int g = (int) (((color >> 8) & 0xFF) * f);
        int b = (int) ((color & 0xFF) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}

import java.util.List;

/**
 * 基准：旧 {@code client.ColumnMesher} 的逐行拷贝（唯一改动：把 BufferBuilder 换成 {@link Sink}）。
 *
 * <p>旧类依赖 Minecraft 的 {@code BufferBuilder}，scratch 里跑不起来，所以按任务允许的方式
 * 复制到本文件作为“已验证正确”的基准。除写入目标外，循环顺序、顶点顺序、墙端点、shade 全部逐字保留。
 */
final class ParityBaseline {

    private ParityBaseline() {
    }

    /** 一个顶点：3 个坐标 + 打包颜色（alpha 位 = packed light）。 */
    record Vert(float x, float y, float z, int argb) {
    }

    @FunctionalInterface
    interface Sink {
        void add(float x, float y, float z, int argb);
    }

    static void emit(List<Vert> out, int[] heights, int[] colors, int width, int cells,
                     int wx0, int wz0, int cell, float yOffset, int skirtDepth) {
        Sink s = (x, y, z, c) -> out.add(new Vert(x, y, z, c));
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

                s.add(wx, y, wz, color);
                s.add(wx, y, wz + cell, color);
                s.add(wx + cell, y, wz + cell, color);
                s.add(wx + cell, y, wz, color);

                wall(s, heights[center - width], h, wx, wz, wx + cell, wz, y, color, 0.8f, yOffset, skirtDepth);
                wall(s, heights[center + width], h, wx + cell, wz + cell, wx, wz + cell, y, color, 0.8f, yOffset, skirtDepth);
                wall(s, heights[center - 1], h, wx, wz + cell, wx, wz, y, color, 0.6f, yOffset, skirtDepth);
                wall(s, heights[center + 1], h, wx + cell, wz, wx + cell, wz + cell, y, color, 0.6f, yOffset, skirtDepth);
            }
        }
    }

    private static void wall(Sink s, int neighborHeight, int h,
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
        s.add(x1, bottom, z1, shaded);
        s.add(x1, topY, z1, shaded);
        s.add(x2, topY, z2, shaded);
        s.add(x2, bottom, z2, shaded);
    }

    private static int shade(int color, float f) {
        int a = (color >>> 24) & 0xFF;
        int r = (int) (((color >> 16) & 0xFF) * f);
        int g = (int) (((color >> 8) & 0xFF) * f);
        int b = (int) ((color & 0xFF) * f);
        return (a << 24) | (r << 16) | (g << 8) | b;
    }
}

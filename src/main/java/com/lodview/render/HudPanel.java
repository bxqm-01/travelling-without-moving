package com.lodview.render;

import net.minecraft.client.Minecraft;
import net.minecraft.client.gui.GuiGraphics;

/**
 * F3 用的分层诊断面板。
 *
 * <p>设计约束（来自实机反馈）：
 * <ul>
 *   <li>一行一个类别，不把不相关的量拼在一行；</li>
 *   <li>宽度必须按 {@code guiWidth} 截断——GUI scale 3 时一行 130 字符会画出屏幕；</li>
 *   <li>从右下角往上排，暗底白字，盖在天空/雪地上也能读。</li>
 * </ul>
 */
final class HudPanel {

    private static final int MARGIN = 6;
    /** 底部让位：快捷栏 + 手持物品 + tooltip 都会占底部，面板贴底会看不见。 */
    private static final int BOTTOM_MARGIN = 46;
    private static final int LINE_H = 11;
    private static final int PAD = 3;

    private HudPanel() {
    }

    /**
     * 把一行裁到不超过 {@code maxWidth} 像素（超出加省略号），并把最终像素宽度写入
     * {@code widthOut[0]} —— 调用方不再用 {@code font.width} 量第二遍。
     */
    static String fit(Minecraft mc, String line, int maxWidth, int[] widthOut) {
        final int full = mc.font.width(line);
        if (full <= maxWidth) {
            widthOut[0] = full;
            return line;
        }
        final String ellipsis = "…";
        int lo = 0;
        int hi = line.length();
        int bestW = mc.font.width(ellipsis);
        while (lo < hi) {
            final int mid = (lo + hi + 1) >>> 1;
            final int w = mc.font.width(line.substring(0, mid) + ellipsis);
            if (w <= maxWidth) {
                lo = mid;
                bestW = w;
            } else {
                hi = mid - 1;
            }
        }
        widthOut[0] = bestW;
        return line.substring(0, lo) + ellipsis;
    }

    static void draw(GuiGraphics g, Minecraft mc, String[] lines) {
        final int maxWidth = Math.max(40, g.guiWidth() - MARGIN * 2);
        int y = g.guiHeight() - MARGIN - BOTTOM_MARGIN;
        final int[] width = new int[1];
        for (int i = lines.length - 1; i >= 0; i--) {
            final String line = fit(mc, lines[i], maxWidth, width);
            final int w = width[0];
            final int x = Math.max(MARGIN, g.guiWidth() - MARGIN - w);
            g.fill(x - PAD, y - 2, x + w + PAD, y + 9, 0xB0000000);
            g.drawString(mc.font, line, x, y, 0xFFFFFFFF, true);
            y -= LINE_H;
        }
    }
}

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

    /** 把一行裁到不超过 {@code maxWidth} 像素（超出加省略号）。 */
    static String fit(Minecraft mc, String line, int maxWidth) {
        if (mc.font.width(line) <= maxWidth) {
            return line;
        }
        final String ellipsis = "…";
        int lo = 0;
        int hi = line.length();
        while (lo < hi) {
            final int mid = (lo + hi + 1) >>> 1;
            if (mc.font.width(line.substring(0, mid) + ellipsis) <= maxWidth) {
                lo = mid;
            } else {
                hi = mid - 1;
            }
        }
        return line.substring(0, lo) + ellipsis;
    }

    static void draw(GuiGraphics g, Minecraft mc, String[] lines) {
        final int maxWidth = Math.max(40, g.guiWidth() - MARGIN * 2);
        int y = g.guiHeight() - MARGIN - BOTTOM_MARGIN;
        for (int i = lines.length - 1; i >= 0; i--) {
            final String line = fit(mc, lines[i], maxWidth);
            final int w = mc.font.width(line);
            final int x = Math.max(MARGIN, g.guiWidth() - MARGIN - w);
            g.fill(x - PAD, y - 2, x + w + PAD, y + 9, 0xB0000000);
            g.drawString(mc.font, line, x, y, 0xFFFFFFFF, true);
            y -= LINE_H;
        }
    }
}

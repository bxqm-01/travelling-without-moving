package com.lodview.client;

import net.minecraft.client.Minecraft;

/**
 * 一列 LOD 数据的唯一抽象（不碰 GL）。
 * 返回 (h&lt;&lt;32)|rgb；h 为绝对高度，-1L 表示这一列没有任何来源的数据。
 */
public interface LodSource {
    long column(Minecraft mc, int x, int z);
}

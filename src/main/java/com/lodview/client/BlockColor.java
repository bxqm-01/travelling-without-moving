package com.lodview.client;

import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.block.BlockModelShaper;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.client.resources.model.BakedModel;
import net.minecraft.core.BlockPos;
import net.minecraft.core.Direction;
import net.minecraft.nbt.CompoundTag;
import net.minecraft.util.RandomSource;
import net.minecraft.world.level.Level;
import net.minecraft.world.level.block.Block;
import net.minecraft.world.level.block.state.BlockState;
import net.minecraft.world.level.material.Fluids;
import net.minecraft.client.renderer.block.model.BakedQuad;

/**
 * LOD 取色：方块顶面贴图「不透明像素平均色」× 生物群系 tint。
 *
 * <p>为什么不用 {@code getMapColor}：地图色是给地图用的低饱和平涂，草/树叶/水都不对，
 * 远处会出现刺眼的亮绿色块。地图色只作为“没有顶面贴图”时的兜底。
 */
public final class BlockColor {

    private static final Map<TextureAtlasSprite, Integer> SPRITE_AVG = new ConcurrentHashMap<>();

    private BlockColor() {
    }

    /** 世界内取色（草/树叶会带群系 tint）。可能被生成线程调用，调用方要 catch。 */
    public static int of(Level level, BlockPos pos, BlockState state) {
        if (state.getFluidState().is(Fluids.WATER)) {
            return 0x3F76E4;
        }
        Minecraft mc = Minecraft.getInstance();
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        List<BakedQuad> quads = model.getQuads(state, Direction.UP, RandomSource.create(42));
        if (quads.isEmpty()) {
            return fallback(level, pos, state);
        }
        BakedQuad quad = quads.get(0);
        int rgb = averageSprite(quad.getSprite());
        int tintIndex = quad.getTintIndex();
        if (tintIndex >= 0) {
            try {
                int tint = mc.getBlockColors().getColor(state, level, pos, tintIndex);
                if (tint != -1) {
                    rgb = multiply(rgb, tint);
                }
            } catch (Throwable ignored) {
                // 拿不到 tint 就用贴图原色
            }
        }
        return rgb;
    }

    /** 没有世界/群系时取色（region 路径）：用默认 tint。 */
    public static int region(BlockState state) {
        if (state.getFluidState().is(Fluids.WATER)) {
            return 0x3F76E4;
        }
        Minecraft mc = Minecraft.getInstance();
        BakedModel model = mc.getBlockRenderer().getBlockModel(state);
        List<BakedQuad> quads = model.getQuads(state, Direction.UP, RandomSource.create(42));
        if (quads.isEmpty()) {
            return fallback(null, null, state);
        }
        BakedQuad quad = quads.get(0);
        int rgb = averageSprite(quad.getSprite());
        int tintIndex = quad.getTintIndex();
        if (tintIndex >= 0) {
            try {
                int tint = mc.getBlockColors().getColor(state, null, null, tintIndex);
                if (tint != -1) {
                    rgb = multiply(rgb, tint);
                }
            } catch (Throwable ignored) {
                // 无默认 tint 时保留贴图原色
            }
        }
        return rgb;
    }

    private static int fallback(Level level, BlockPos pos, BlockState state) {
        try {
            int c = state.getMapColor(level, pos).col;
            return c == 0 ? 0x6A8F5A : c;
        } catch (Throwable t) {
            return 0x6A8F5A;
        }
    }

    private static int multiply(int rgb, int tint) {
        int r = ((rgb >> 16) & 0xFF) * ((tint >> 16) & 0xFF) / 255;
        int g = ((rgb >> 8) & 0xFF) * ((tint >> 8) & 0xFF) / 255;
        int b = (rgb & 0xFF) * (tint & 0xFF) / 255;
        return (r << 16) | (g << 8) | b;
    }

    private static int averageSprite(TextureAtlasSprite sprite) {
        return SPRITE_AVG.computeIfAbsent(sprite, s -> {
            var img = s.contents().getOriginalImage();
            int w = img.getWidth();
            int h = img.getHeight();
            long r = 0;
            long g = 0;
            long b = 0;
            int n = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    int px = img.getPixelRGBA(x, y);
                    if (((px >>> 24) & 0xFF) < 32) {
                        continue;
                    }
                    r += px & 0xFF;
                    g += (px >>> 8) & 0xFF;
                    b += (px >>> 16) & 0xFF;
                    n++;
                }
            }
            if (n == 0) {
                return 0x808080;
            }
            return (int) ((r / n) << 16 | (g / n) << 8 | (b / n));
        });
    }
}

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
            return water(depthAt(level, pos));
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
            // region 路径的水在 RegionSampler 里按深度单独算；这里只作兜底。
            return water(3);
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
                if (tint == -1) {
                    // 无坐标时草/树叶拿不到群系色，用主世界默认值，避免整片发灰
                    tint = defaultTint(state);
                }
                if (tint != -1) {
                    rgb = multiply(rgb, tint);
                }
            } catch (Throwable ignored) {
                // 无默认 tint 时保留贴图原色
            }
        }
        return rgb;
    }

    /** region 无群系时的默认 tint：主世界平原草色 / 橡树叶色。 */
    private static int defaultTint(BlockState state) {
        var block = state.getBlock();
        if (block == net.minecraft.world.level.block.Blocks.GRASS_BLOCK
                || block == net.minecraft.world.level.block.Blocks.TALL_GRASS
                || block == net.minecraft.world.level.block.Blocks.SHORT_GRASS
                || block == net.minecraft.world.level.block.Blocks.FERN
                || block == net.minecraft.world.level.block.Blocks.LARGE_FERN) {
            return 0x91BD59;
        }
        if (block instanceof net.minecraft.world.level.block.LeavesBlock
                || block == net.minecraft.world.level.block.Blocks.VINE) {
            return 0x77AB2F;
        }
        return -1;
    }

    /** 水深（水面格数）：水面方块高度 − OCEAN_FLOOR 高度 + 1；拿不到按 3 格。 */
    private static int depthAt(Level level, BlockPos pos) {
        try {
            if (level != null && pos != null) {
                int floorY = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.OCEAN_FLOOR,
                        pos.getX(), pos.getZ());
                return Math.max(1, pos.getY() - floorY + 1);
            }
        } catch (Throwable ignored) {
            // 无世界时退回默认深度
        }
        return 3;
    }

    /** 全路径统一的水色：基准 0x3F76E4 按水深压暗，公式与 RegionSampler 完全一致。 */
    public static int water(int depth) {
        float f = 0.45f + 0.15f * (float) Math.exp(-Math.max(1, depth) / 10.0);
        int r = (int) (0x3F * f);
        int g = (int) (0x76 * f);
        int b = (int) (0xE4 * f);
        return (r << 16) | (g << 8) | b;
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
            // getOriginalImage() 返回的是整张图集，必须按 sprite 在图集里的归一化 UV 偏移到它自己的区域，
            // 否则取到的是图集左上角那块贴图（表现为草方块变棕、随机色块）。
            final int atlasW = img.getWidth();
            final int atlasH = img.getHeight();
            final int sw = Math.max(1, s.contents().width());
            final int sh = Math.max(1, s.contents().height());
            final int ox = Math.min(atlasW - 1, Math.max(0, Math.round(s.getU0() * atlasW)));
            final int oy = Math.min(atlasH - 1, Math.max(0, Math.round(s.getV0() * atlasH)));
            long r = 0;
            long g = 0;
            long b = 0;
            int n = 0;
            for (int y = 0; y < sh && oy + y < atlasH; y++) {
                for (int x = 0; x < sw && ox + x < atlasW; x++) {
                    int px = img.getPixelRGBA(ox + x, oy + y);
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

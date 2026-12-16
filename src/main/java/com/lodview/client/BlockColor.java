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
    /** U2：BlockState 的顶面基础色/色调索引（与坐标无关），LIVE 再乘位置 tint。 */
    private static final Map<BlockState, Base> BASE_CACHE = new ConcurrentHashMap<>();
    /** U2：region 路径的最终色（无群系，只用默认 tint）。 */
    private static final Map<BlockState, Integer> REGION_CACHE = new ConcurrentHashMap<>();

    private static final class Base {
        final int rgb;
        final int tintIndex;
        final boolean hasTop;

        Base(int rgb, int tintIndex, boolean hasTop) {
            this.rgb = rgb;
            this.tintIndex = tintIndex;
            this.hasTop = hasTop;
        }
    }

    private static final Base NO_TOP = new Base(0, -1, false);

    /** 资源重载/换世界时清空取色缓存（SPRITE_AVG 按贴图对象缓存，重载后旧 sprite 无效）。 */
    public static void clearCaches() {
        SPRITE_AVG.clear();
        BASE_CACHE.clear();
        REGION_CACHE.clear();
    }

    private static Base base(BlockState state) {
        return BASE_CACHE.computeIfAbsent(state, s -> {
            Minecraft mc = Minecraft.getInstance();
            BakedModel model = mc.getBlockRenderer().getBlockModel(s);
            List<BakedQuad> quads = model.getQuads(s, Direction.UP, RandomSource.create(42));
            if (quads.isEmpty()) {
                return NO_TOP;
            }
            BakedQuad quad = quads.get(0);
            return new Base(averageSprite(quad.getSprite()), quad.getTintIndex(), true);
        });
    }

    private BlockColor() {
    }

    /** 世界内取色（草/树叶会带群系 tint）。可能被生成线程调用，调用方要 catch。 */
    public static int of(Level level, BlockPos pos, BlockState state) {
        if (state.getFluidState().is(Fluids.WATER)) {
            return water(depthAt(level, pos));
        }
        final Base b = base(state);
        if (!b.hasTop) {
            return fallback(level, pos, state);
        }
        int rgb = b.rgb;
        if (b.tintIndex >= 0) {
            try {
                int tint = Minecraft.getInstance().getBlockColors().getColor(state, level, pos, b.tintIndex);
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
        Integer cached = REGION_CACHE.get(state);
        if (cached != null) {
            return cached;
        }
        final int rgb = regionUncached(state);
        REGION_CACHE.put(state, rgb);
        return rgb;
    }

    private static int regionUncached(BlockState state) {
        Minecraft mc = Minecraft.getInstance();
        final Base b = base(state);
        if (!b.hasTop) {
            return fallback(null, null, state);
        }
        int rgb = b.rgb;
        if (b.tintIndex >= 0) {
            try {
                int tint = mc.getBlockColors().getColor(state, null, null, b.tintIndex);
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

    /**
     * 地表方块 y：直接用原版高度图，不再自己下探。
     * MOTION_BLOCKING = “站得住的方块”（跳过花草/雪层/水），WORLD_SURFACE 只用来保雪顶。
     */
    public static int surfaceBlockY(Level level, int x, int z) {
        int world = level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.WORLD_SURFACE, x, z) - 1;
        if (level.getBlockState(new BlockPos(x, world, z)).is(net.minecraft.world.level.block.Blocks.SNOW)) {
            return world;
        }
        return Math.max(level.getMinBuildHeight(),
                level.getHeight(net.minecraft.world.level.levelgen.Heightmap.Types.MOTION_BLOCKING, x, z) - 1);
    }

    /** 粗采样（GEN）专用：粗采样跳过草方块常采到土，按草色画避免大片土色；真数据路径不替换。 */
    public static BlockState grassIfDirt(BlockState s) {
        return s.is(net.minecraft.world.level.block.Blocks.DIRT)
                ? net.minecraft.world.level.block.Blocks.GRASS_BLOCK.defaultBlockState() : s;
    }

    /** 环境光阈值：天光达到这个值就算“白天够亮”，不再给自发光列追加光源强度。 */
    public static final int EMISSION_AMBIENT_CUTOFF = 12;

    /** 自发光列的光照：环境越亮越不加，天黑才让它亮起来。 */
    public static int emissiveLight(int realBlock, int emission, int sky) {
        if (emission <= 0 || sky >= EMISSION_AMBIENT_CUTOFF) {
            return realBlock;
        }
        return Math.max(realBlock, Math.min(emission, 12));
    }

    /** 按比例压暗颜色（自发光方块在白天过亮时用）。 */
    public static int dim(int rgb, int num, int den) {
        int r = ((rgb >> 16) & 0xFF) * num / den;
        int g = ((rgb >> 8) & 0xFF) * num / den;
        int b = (rgb & 0xFF) * num / den;
        return (r << 16) | (g << 8) | b;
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
                    // 在线性空间求平均再转回 sRGB：直接对 sRGB 值求平均会整体偏暗，
                    // 草地/树叶乘上 tint 后会发黑发棕（远景“土色”的主要来源之一）。
                    r += srgbToLinear(px & 0xFF);
                    g += srgbToLinear((px >>> 8) & 0xFF);
                    b += srgbToLinear((px >>> 16) & 0xFF);
                    n++;
                }
            }
            if (n == 0) {
                return 0x808080;
            }
            int ar = linearToSrgb((int) (r / n));
            int ag = linearToSrgb((int) (g / n));
            int ab = linearToSrgb((int) (b / n));
            return (ar << 16) | (ag << 8) | ab;
        });
    }

    private static final int[] SRGB_TO_LINEAR_CACHE = new int[256];

    static {
        for (int i = 0; i < 256; i++) {
            double c = i / 255.0;
            double l = c <= 0.04045 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
            SRGB_TO_LINEAR_CACHE[i] = (int) Math.round(l * 65535.0);
        }
    }

    private static int srgbToLinear(int v) {
        return SRGB_TO_LINEAR_CACHE[v & 0xFF];
    }

    private static int linearToSrgb(int l) {
        double c = (l & 0xFFFF) / 65535.0;
        double s = c <= 0.0031308 ? c * 12.92 : 1.055 * Math.pow(c, 1.0 / 2.4) - 0.055;
        return (int) Math.max(0, Math.min(255, Math.round(s * 255.0)));
    }
}

package com.lodview.client;

import com.lodview.core.SwitchTable;
import com.mojang.blaze3d.platform.GlStateManager;

import net.minecraft.client.Minecraft;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * 光影兼容探针（可选，不编译期依赖 Iris）。
 *
 * <p>只读取 Iris 的公开 API 与内部帧缓冲对象，所有调用都走反射；Iris 未安装或
 * 调用失败时全部静默返回 false，不影响无光影路径。
 *
 * <p>为什么需要它：Iris 的 {@code MixinShaderInstance} 会改写所有 {@code ShaderInstance.apply()}：
 * 未知 shader 在光影开启时要么被关掉 color/depth 写入，要么把 FBO 绑回 Iris 的默认帧缓冲。
 * 因此光影下不能沿用无光影的 {@code AFTER_SOLID_BLOCKS → 自建 FBO → AFTER_CUTOUT_BLOCKS 合成}，
 * 必须（1）在 terrain {@code apply()} 之后恢复写入并重绑回自建 FBO，（2）把合成推迟到
 * {@code AFTER_LEVEL}（Iris 最终 pass 之后）、直接读 Iris 的深度纹理画在主 framebuffer 上。
 *
 * <p>{@code -Dlodview.irisbgoff=true} 时退回最保守策略：检测到光影正在使用就直接不画 LOD（A 退让）。
 */
public final class IrisCompat {

    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");
    private static final long CACHE_NANOS = 250_000_000L;

    private static final boolean HAS_API;
    private static final Method API_INSTANCE;
    private static final Method API_SHADER_PACK_IN_USE;

    private static final Method PIPELINE_MANAGER;
    private static final Method PIPELINE_NULLABLE;
    private static final Method GET_RENDER_TARGETS;
    private static final Field RENDER_TARGETS_FIELD;
    private static final Method GET_DEPTH_TEXTURE;
    private static final Method GET_DEPTH_NO_TRANSLUCENTS;
    private static final Method DEPTH_TEXTURE_ID;
    private static final Method CURRENT_WIDTH;
    private static final Method CURRENT_HEIGHT;
    private static final Method DEPTH_COLOR_LOCKED;
    private static final Method UNLOCK_DEPTH_COLOR;

    private static boolean activeCache;
    private static long activeCacheUntil;
    private static boolean lastPackActive;
    private static boolean packStateKnown;

    private static boolean probeCache;
    private static long probeCacheUntil;
    private static int lastMode = -1;

    static {
        boolean api = false;
        Method apiInstance = null;
        Method apiInUse = null;
        Method pipelineManager = null;
        Method pipelineNullable = null;
        Method getRenderTargets = null;
        Field renderTargetsField = null;
        Method getDepthTexture = null;
        Method getDepthNoTranslucents = null;
        Method depthTextureId = null;
        Method currentWidth = null;
        Method currentHeight = null;
        Method depthColorLocked = null;
        Method unlockDepthColor = null;
        try {
            Class<?> apiClass = loadClass("net.irisshaders.iris.api.v0.IrisApi");
            apiInstance = apiClass.getMethod("getInstance");
            apiInUse = apiClass.getMethod("isShaderPackInUse");
            api = true;
        } catch (Throwable ignored) {
            // Iris 未安装：保持全部为 null，活动检测永远 false。
        }
        try {
            Class<?> irisClass = loadClass("net.irisshaders.iris.Iris");
            pipelineManager = irisClass.getMethod("getPipelineManager");
            Class<?> pmClass = pipelineManager.getReturnType();
            pipelineNullable = pmClass.getMethod("getPipelineNullable");
            Class<?> pipelineClass = loadClass("net.irisshaders.iris.pipeline.IrisRenderingPipeline");
            try {
                getRenderTargets = pipelineClass.getMethod("getRenderTargets");
            } catch (Throwable ignored) {
                // 该版本没有 getter，下面改用私有字段。
            }
            try {
                renderTargetsField = pipelineClass.getDeclaredField("renderTargets");
                renderTargetsField.setAccessible(true);
            } catch (Throwable ignored) {
                // 版本差异：没有该字段时探针直接退回 A 退让。
            }
            Class<?> targetsClass = loadClass("net.irisshaders.iris.targets.RenderTargets");
            getDepthTexture = targetsClass.getMethod("getDepthTexture");
            getDepthNoTranslucents = targetsClass.getMethod("getDepthTextureNoTranslucents");
            currentWidth = targetsClass.getMethod("getCurrentWidth");
            currentHeight = targetsClass.getMethod("getCurrentHeight");
            Class<?> depthTextureClass = loadClass("net.irisshaders.iris.targets.DepthTexture");
            depthTextureId = depthTextureClass.getMethod("getTextureId");
            Class<?> depthColorClass = loadClass("net.irisshaders.iris.gl.blending.DepthColorStorage");
            depthColorLocked = depthColorClass.getMethod("isDepthColorLocked");
            unlockDepthColor = depthColorClass.getMethod("unlockDepthColor");
        } catch (Throwable t) {
            // 仅 API 可用、内部反射不可用时，active() 仍可工作，probe 会自动退让。
        }
        HAS_API = api;
        API_INSTANCE = apiInstance;
        API_SHADER_PACK_IN_USE = apiInUse;
        PIPELINE_MANAGER = pipelineManager;
        PIPELINE_NULLABLE = pipelineNullable;
        GET_RENDER_TARGETS = getRenderTargets;
        RENDER_TARGETS_FIELD = renderTargetsField;
        GET_DEPTH_TEXTURE = getDepthTexture;
        GET_DEPTH_NO_TRANSLUCENTS = getDepthNoTranslucents;
        DEPTH_TEXTURE_ID = depthTextureId;
        CURRENT_WIDTH = currentWidth;
        CURRENT_HEIGHT = currentHeight;
        DEPTH_COLOR_LOCKED = depthColorLocked;
        UNLOCK_DEPTH_COLOR = unlockDepthColor;
    }

    private IrisCompat() {
    }

    private static Class<?> loadClass(String name) throws Throwable {
        try {
            return Class.forName(name);
        } catch (Throwable first) {
            ClassLoader loader = IrisCompat.class.getClassLoader();
            if (loader != null) {
                try {
                    return Class.forName(name, false, loader);
                } catch (Throwable second) {
                    // fall through
                }
            }
            throw first;
        }
    }

    /** 当前是否处于 Iris 光影包启用状态（反射调用，250ms 缓存）。 */
    public static boolean active() {
        if (!HAS_API || API_INSTANCE == null || API_SHADER_PACK_IN_USE == null) {
            return false;
        }
        final long now = System.nanoTime();
        if (now < activeCacheUntil) {
            return activeCache;
        }
        boolean inUse = false;
        try {
            Object api = API_INSTANCE.invoke(null);
            inUse = api != null && Boolean.TRUE.equals(API_SHADER_PACK_IN_USE.invoke(api));
        } catch (Throwable t) {
            inUse = false;
        }
        activeCache = inUse;
        activeCacheUntil = now + CACHE_NANOS;
        if (!packStateKnown || inUse != lastPackActive) {
            packStateKnown = true;
            lastPackActive = inUse;
            if (inUse) {
                LOG.info("[TWM] Iris shader pack is in use; background probe={}",
                        SwitchTable.irisBg() ? "on" : "off (LOD hidden under shaders)");
            } else {
                LOG.info("[TWM] Iris shader pack is not in use; normal LOD path");
            }
        }
        return inUse;
    }

    /**
     * 光影下是否可行背景叠加探针。on 时 LOD 改在 AFTER_LEVEL 读取 Iris 深度合成；
     * off（Iris 未装 / 无光影 / 探针不可用 / irisbgoff 开关）时调用方走 A 退让。
     */
    public static boolean probeReady() {
        if (!active()) {
            return false;
        }
        final long now = System.nanoTime();
        if (now < probeCacheUntil) {
            return probeCache;
        }
        boolean ready = false;
        if (SwitchTable.irisBg()) {
            if (PIPELINE_MANAGER == null || PIPELINE_NULLABLE == null
                    || (GET_RENDER_TARGETS == null && RENDER_TARGETS_FIELD == null)
                    || GET_DEPTH_TEXTURE == null || DEPTH_TEXTURE_ID == null) {
                ready = false;
            } else {
                ready = depthTextureId(-1, -1) > 0;
            }
        }
        probeCache = ready;
        probeCacheUntil = now + CACHE_NANOS;
        final int mode = ready ? 2 : 1;
        if (mode != lastMode) {
            lastMode = mode;
            if (ready) {
                LOG.info("[TWM] Iris background probe ready: depth={}", depthTextureId(-1, -1));
            } else {
                LOG.info("[TWM] Iris background probe unavailable; LOD hidden under shaders");
            }
        }
        return ready;
    }

    /**
     * 取 Iris 当前深度纹理。width/height > 0 时要求与 Iris 渲染目标同尺寸；
     * 优先 {@code getDepthTextureNoTranslucents()}（与无光影路径的 AFTER_CUTOUT_BLOCKS 语义一致），
     * 失败再退回 {@code getDepthTexture()}。失败返回 0。
     */
    public static int depthTextureId(int width, int height) {
        if (!active()) {
            return 0;
        }
        try {
            Object pm = PIPELINE_MANAGER.invoke(null);
            if (pm == null) {
                return 0;
            }
            Object pipeline = PIPELINE_NULLABLE.invoke(pm);
            if (pipeline == null) {
                return 0;
            }
            Object targets = null;
            if (GET_RENDER_TARGETS != null) {
                try {
                    targets = GET_RENDER_TARGETS.invoke(pipeline);
                } catch (Throwable ignored) {
                    targets = null;
                }
            }
            if (targets == null && RENDER_TARGETS_FIELD != null) {
                targets = RENDER_TARGETS_FIELD.get(pipeline);
            }
            if (targets == null) {
                return 0;
            }
            if (width > 0 && height > 0) {
                if (CURRENT_WIDTH != null && CURRENT_HEIGHT != null) {
                    int iw = ((Number) CURRENT_WIDTH.invoke(targets)).intValue();
                    int ih = ((Number) CURRENT_HEIGHT.invoke(targets)).intValue();
                    if (iw != width || ih != height) {
                        return 0;
                    }
                }
            }
            int id = 0;
            if (GET_DEPTH_NO_TRANSLUCENTS != null) {
                try {
                    Object depth = GET_DEPTH_NO_TRANSLUCENTS.invoke(targets);
                    if (depth != null) {
                        id = ((Number) DEPTH_TEXTURE_ID.invoke(depth)).intValue();
                    }
                } catch (Throwable ignored) {
                    id = 0;
                }
            }
            if (id <= 0) {
                Object raw = GET_DEPTH_TEXTURE.invoke(targets);
                if (raw instanceof Number) {
                    id = ((Number) raw).intValue();
                }
            }
            return id > 0 ? id : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    /**
     * terrain {@code shader.apply()} 之后调用：解开 Iris 的深度/颜色锁并重绑回 LOD 自己的 FBO，
     * 否则几何会被写屏蔽或画到 Iris 默认帧缓冲，画面表现为整片远景消失。
     */
    public static void afterLodShaderApply() {
        if (!active()) {
            return;
        }
        unlockDepthColor();
        GlStateManager._colorMask(true, true, true, true);
        GlStateManager._depthMask(true);
        LodCompositor.rebindTarget();
    }

    /**
     * composite {@code shader.apply()} 之后调用：确保写入主帧缓冲、颜色可写、深度测试不写深度。
     */
    public static void afterCompositeShaderApply() {
        if (!active()) {
            return;
        }
        unlockDepthColor();
        GlStateManager._colorMask(true, true, true, true);
        GlStateManager._depthMask(false);
        Minecraft mc = Minecraft.getInstance();
        if (mc != null && mc.getMainRenderTarget() != null) {
            mc.getMainRenderTarget().bindWrite(false);
        }
    }

    private static void unlockDepthColor() {
        if (UNLOCK_DEPTH_COLOR == null) {
            return;
        }
        try {
            if (DEPTH_COLOR_LOCKED != null
                    && !Boolean.TRUE.equals(DEPTH_COLOR_LOCKED.invoke(null))) {
                return;
            }
            UNLOCK_DEPTH_COLOR.invoke(null);
        } catch (Throwable ignored) {
            // Iris 版本差异：不阻断绘制。
        }
    }

    public static int mode() {
        if (!active()) {
            return 0;
        }
        return probeReady() ? 2 : 1;
    }
}

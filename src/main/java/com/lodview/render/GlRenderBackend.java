package com.lodview.render;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.HashMap;
import java.util.Map;

import com.lodview.LodView;
import com.lodview.core.FrustumInfo;
import com.lodview.core.Mesh;
import com.lodview.core.RenderBackend;
import com.lodview.store.MapLodStore;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.blaze3d.vertex.BufferBuilder;
import com.mojang.blaze3d.vertex.ByteBufferBuilder;
import com.mojang.blaze3d.vertex.DefaultVertexFormat;
import com.mojang.blaze3d.vertex.MeshData;
import com.mojang.blaze3d.vertex.VertexBuffer;
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P4 执行层：{@link Mesh} → 每 tile 一个静态 VBO，用自定义地形 shader 画。
 *
 * <p>职责边界：
 * <ul>
 *   <li>只做 GL：读 {@link Mesh#data()}、建/传/画/删 VBO；不查世界、不碰 store、不做剔除以外的逻辑；</li>
 *   <li>全部方法都必须在渲染线程调用（{@link RenderSystem#isOnRenderThread()}），
 *       从别的线程进来直接丢弃并只警告一次，不抛异常打断客户端 tick；</li>
 *   <li>{@link Mesh#indexCount()} 在本期恒为 0（非索引 QUADS），所以 VBO 用
 *       {@link VertexBuffer#drawWithShader} 全量画。</li>
 * </ul>
 *
 * <h2>为什么必须 bind 再 upload</h2>
 * {@code VertexBuffer.upload} 内部是 {@code glBufferData}，作用于“当前绑定的 VAO”。
 * 旧实现曾经漏了 {@code bind()}，于是把顶点写进了上一个还绑着的 VAO——表现为别的 tile
 * 变形、或上传后什么都画不出来。这里严格 {@code bind() → upload() → unbind()}。
 *
 * <h2>每帧成本</h2>
 * draw 里对每个 tile 走一次 {@code drawWithShader}：它会设置 ModelViewMat/ProjMat、
 * apply/clear program。旧 L2 路径为了省 CPU 是“apply 一次 + 每个 tile draw()”，
 * 本期按任务书先对齐语义（每 tile drawWithShader），性能优化留给后续。
 */
public final class GlRenderBackend implements RenderBackend {

    private static final Logger LOG = LoggerFactory.getLogger("LodView");

    /** {@code ColumnPipeline} 的顶点格式：3×float + 4×ubyte。 */
    private static final int VERTEX_BYTES = 16;

    /**
     * 径向剔除探针高度（格）：tile 网格是地形表面，y=80 是地表代表高度。
     * 判据只用水平半视角，且对垂直偏移只会「多留少剔」——见 {@link RadialCull}。
     */
    private static final float TILE_PROBE_Y = 80.0f;

    private final Map<Long, VertexBuffer> buffers = new HashMap<>();
    /** 已经处理过的 mesh 版本；-1 不记录。空网格也记录，避免每帧重建“什么都不画”的 tile。 */
    private final Map<Long, Integer> versions = new HashMap<>();

    private int drawnTiles;
    private int skippedTiles;
    private boolean warnedThread;

    // ------------------------------------------------------------------ 上传

    @Override
    public void upload(int tx, int tz, Mesh mesh) {
        if (!requireRenderThread("upload")) {
            return;
        }
        final long k = MapLodStore.key(tx, tz);
        if (mesh == null) {
            release(k);
            return;
        }
        final int version = mesh.version();
        final Integer prev = versions.get(k);
        if (prev != null && prev.intValue() == version) {
            return; // 这一版已经处理过（可能是空网格，本来就没有 VBO）
        }
        release(k);

        final ByteBuffer src = decodeSource(mesh);
        final int vertices = src == null ? 0 : Math.min(mesh.vertexCount(), src.remaining() / VERTEX_BYTES);
        if (src != null && vertices < mesh.vertexCount()) {
            LOG.warn("[LodView] mesh({},{}) 声明 {} 顶点但缓冲只有 {}，按 {} 处理",
                    tx, tz, mesh.vertexCount(), src.remaining() / VERTEX_BYTES, vertices);
        }
        if (vertices <= 0) {
            versions.put(k, version); // 空网格：记版本，下一帧不再重建
            return;
        }

        final int capacity = Math.max(1024, vertices * VERTEX_BYTES);
        // 1.21.1 的 BufferBuilder 没有 close()，只有 ByteBufferBuilder 需要显式关闭
        final ByteBufferBuilder bytes = new ByteBufferBuilder(capacity);
        try {
            // 必须是 TRIANGLES：ColumnPipeline 每个四边形展开成 2 个三角形共 6 个顶点、indexCount=0
            // （见 ColumnPipeline.VERTS_PER_QUAD）。若用 QUADS，1.21.1 会按「4 顶点一个四边形」
            // 重算 indexCount（vertices/4*6）并用四边形的顺序索引缓冲，几何会全乱。
            final BufferBuilder builder = new BufferBuilder(bytes, VertexFormat.Mode.TRIANGLES,
                    DefaultVertexFormat.POSITION_COLOR);
            for (int i = 0; i < vertices; i++) {
                final float x = src.getFloat();
                final float y = src.getFloat();
                final float z = src.getFloat();
                final int r = src.get() & 0xFF;
                final int g = src.get() & 0xFF;
                final int b = src.get() & 0xFF;
                // 流水线写入的 alpha：LIGHTMAP 下是逐列 packed light，FLAT 下是 255。
                final int a = src.get() & 0xFF;
                // lod_terrain 把 alpha 当 packed light 查 lightmap（block 高 4 位 / sky 低 4 位）。
                builder.addVertex(x, y, z).setColor(r, g, b, a);
            }
            final MeshData data = builder.build();
            if (data == null) {
                // build() 在 vertices==0 时返回 null；上面已挡掉 0 顶点，这里只是兜底
                versions.put(k, version);
                return;
            }
            final VertexBuffer vb = new VertexBuffer(VertexBuffer.Usage.STATIC);
            boolean uploaded = false;
            try {
                vb.bind();
                vb.upload(data);
                uploaded = true;
            } finally {
                VertexBuffer.unbind();
                data.close();
                if (!uploaded) {
                    vb.close();
                }
            }
            buffers.put(k, vb);
            versions.put(k, version);
        } catch (RuntimeException e) {
            // 记录版本，避免这一版每帧重试、把日志写爆；真要重试得等 store 版本再变
            versions.put(k, version);
            LOG.error("[LodView] upload({},{}) 失败（该版本不再重试）：{}", tx, tz, e.toString());
            LOG.error("[LodView] upload error", e);
        } finally {
            bytes.close();
        }
    }

    /** 取一份可以顺序读的句柄：不改动 {@link Mesh} 自己的 position，强制 native 字节序（流水线就是这么写的）。 */
    private static ByteBuffer decodeSource(Mesh mesh) {
        final ByteBuffer raw = mesh.data();
        if (raw == null) {
            return null;
        }
        final ByteBuffer copy = raw.duplicate().order(ByteOrder.nativeOrder());
        copy.rewind();
        return copy.remaining() >= VERTEX_BYTES ? copy : null;
    }

    // ------------------------------------------------------------------ 绘制

    /** Clip-space z remap: vanilla far -> LOD far, computed by LodRuntime. */
    public static volatile float depthA = 1.0f;
    public static volatile float depthB = 0.0f;

    @Override
    public void draw(FrustumInfo frustum, float partialTick) {
        drawnTiles = 0;
        skippedTiles = 0;
        if (frustum == null || !requireRenderThread("draw")) {
            return;
        }
        final ShaderInstance shader = LodView.getTerrainShader();
        if (shader == null || buffers.isEmpty()) {
            return; // shader 未加载成功：让旧路径/原版兜底，不画半成品
        }
        final Minecraft mc = Minecraft.getInstance();
        if (mc.level == null) {
            return;
        }
        final Matrix4f view = frustum.view();
        final Matrix4f proj = frustum.projection();
        final float camX = (float) frustum.camX();
        final float camY = (float) frustum.camY();
        final float camZ = (float) frustum.camZ();
        if (shader.getUniform("DepthA") != null) {
            shader.getUniform("DepthA").set(depthA);
        }
        if (shader.getUniform("DepthB") != null) {
            shader.getUniform("DepthB").set(depthB);
        }

        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        // 把原版 lightmap 绑到 unit 2：lod_terrain.fsh 的 Sampler2 直接采它，
        // 昼夜/天气/失明/亮度设置与近处真方块同步
        mc.gameRenderer.lightTexture().turnOnLightLayer();
        try {
            for (Map.Entry<Long, VertexBuffer> entry : buffers.entrySet()) {
                final long key = entry.getKey();
                final int tx = (int) (key >> 32);
                final int tz = (int) key;
                // P5e：径向视锥剔除（保守）。近处/背后以外只剔明显偏离视线的 tile。
                if (RadialCull.culls(tx * 32.0f + 16.0f, TILE_PROBE_Y, tz * 32.0f + 16.0f,
                        view, proj, camX, camY, camZ)) {
                    skippedTiles++;
                    continue;
                }
                final VertexBuffer vb = entry.getValue();
                vb.bind();
                vb.drawWithShader(view, proj, shader);
                drawnTiles++;
            }
        } finally {
            VertexBuffer.unbind();
            mc.gameRenderer.lightTexture().turnOffLightLayer();
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            RenderSystem.enableBlend();
        }
    }

    /** 本帧实际提交的 tile 数（合成器用来判断“有没有东西需要合成”）。 */
    public int drawnTiles() {
        return drawnTiles;
    }

    /** 本帧被径向剔除跳过的 tile 数（HUD 诊断用）。 */
    public int skippedTiles() {
        return skippedTiles;
    }

    /** 当前持有的 VBO 数（诊断/HUD 用）。 */
    public int tileCount() {
        return buffers.size();
    }

    // ------------------------------------------------------------------ 释放

    @Override
    public void dispose(int tx, int tz) {
        if (!requireRenderThread("dispose")) {
            return;
        }
        release(MapLodStore.key(tx, tz));
    }

    /** 立即释放该 tile 的 VBO；下一帧 tick 发现 version 变了会重建。 */
    @Override
    public void invalidate(int tx, int tz, int version) {
        if (!requireRenderThread("invalidate")) {
            return;
        }
        release(MapLodStore.key(tx, tz));
    }

    /** 释放全部 VBO（换世界/关闭 v2 时用）。 */
    public void disposeAll() {
        if (!requireRenderThread("disposeAll")) {
            return;
        }
        for (VertexBuffer vb : buffers.values()) {
            vb.close();
        }
        buffers.clear();
        versions.clear();
    }

    private void release(long key) {
        final VertexBuffer old = buffers.remove(key);
        versions.remove(key);
        if (old != null) {
            old.close();
        }
    }

    /**
     * GL 只能在本线程做。这里只“丢弃 + 警告一次”，不抛异常：
     * 抛出去会打断客户端 tick，比少画一帧糟得多。
     */
    private boolean requireRenderThread(String what) {
        if (RenderSystem.isOnRenderThread()) {
            return true;
        }
        if (!warnedThread) {
            warnedThread = true;
            LOG.warn("[LodView] GlRenderBackend.{} 在非渲染线程被调用，已忽略（后续同类调用不再提示）", what);
        }
        return false;
    }
}

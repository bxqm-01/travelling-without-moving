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

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P4 执行层：所有 tile 的顶点写进**同一块 arena VBO**，绘制时只设一次 uniform、
 * 只切一次 VAO，然后逐 tile {@code glDrawArrays(first,count)}。
 *
 * <p>相比 v1.2.40 的“每 tile 一个 VertexBuffer”：
 * <ul>
 *   <li>draw 前不再每 tile 一次 {@code drawWithShader}（那是 390 次 program/uniform 设置）；</li>
 *   <li>顶点上传仍是“一块一块追加”，格式不变（3×float + 4×ubyte，16 B/顶点，
 *       与 {@code DefaultVertexFormat.POSITION_COLOR} 完全一致），所以 shader 不用改；</li>
 *   <li>淘汰只摘掉区间、不搬动其它 tile（空洞留着，下次 arena 扩容时自然重排）。</li>
 * </ul>
 *
 * <p>边界：全部方法必须在本线程（渲染线程）调用；非渲染线程只丢一次警告，不抛异常。
 */
public final class GlRenderBackend implements RenderBackend {

    private static final Logger LOG = LoggerFactory.getLogger("LodView");

    /** ColumnPipeline 的顶点格式：3×float + 4×ubyte。 */
    private static final int VERTEX_BYTES = 16;
    private static final int INITIAL_BYTES = 1 << 20; // 1 MiB

    /** tile 判定用的采样高度（径向剔除探针）。 */
    private static final float TILE_PROBE_Y = 80.0f;

    private int vao;
    private int vbo;
    private int capacity;
    private int used;

    /** key → {offsetBytes, vertexCount}。 */
    private final Map<Long, int[]> ranges = new HashMap<>();
    /** 已处理的 mesh 版本；空网格也记，避免每帧重建“什么都不画”的 tile。 */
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
            return;
        }
        final ByteBuffer src = decodeSource(mesh);
        final int vertices = src == null ? 0 : Math.min(mesh.vertexCount(), src.remaining() / VERTEX_BYTES);
        if (src != null && vertices < mesh.vertexCount()) {
            LOG.warn("[LodView] mesh({},{}) 声明 {} 顶点但缓冲只有 {}，按 {} 处理",
                    tx, tz, mesh.vertexCount(), src.remaining() / VERTEX_BYTES, vertices);
        }
        if (vertices <= 0) {
            release(k);
            versions.put(k, version);
            return;
        }
        final int bytes = vertices * VERTEX_BYTES;
        try {
            ensureCapacity(used + bytes);
            GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
            GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, used, src);
        } catch (RuntimeException e) {
            versions.put(k, version);
            LOG.error("[LodView] arena upload({},{}) 失败（该版本不再重试）：{}", tx, tz, e.toString());
            return;
        }
        final int[] old = ranges.put(k, new int[] {used, vertices});
        if (old != null) {
            used -= old[1] * VERTEX_BYTES;
        }
        used += bytes;
        versions.put(k, version);
    }

    private static ByteBuffer decodeSource(Mesh mesh) {
        final ByteBuffer raw = mesh.data();
        if (raw == null) {
            return null;
        }
        final ByteBuffer copy = raw.duplicate().order(ByteOrder.nativeOrder());
        copy.rewind();
        return copy.remaining() >= VERTEX_BYTES ? copy : null;
    }

    private void ensureCapacity(int need) {
        if (vao == 0) {
            createObjects();
        }
        if (need <= capacity) {
            return;
        }
        int next = Math.max(INITIAL_BYTES, capacity);
        while (next < need) {
            next = next * 2;
        }
        final int oldVbo = vbo;
        final int nextVbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, nextVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, next, GL15.GL_DYNAMIC_DRAW);
        if (oldVbo != 0 && used > 0) {
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, oldVbo);
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, nextVbo);
            GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER, 0, 0, used);
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, 0);
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, 0);
        }
        if (oldVbo != 0) {
            GL15.glDeleteBuffers(oldVbo);
        }
        vbo = nextVbo;
        capacity = next;
        bindAttributes();
    }

    private void createObjects() {
        vao = GL30.glGenVertexArrays();
        vbo = GL15.glGenBuffers();
        capacity = INITIAL_BYTES;
        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, capacity, GL15.GL_DYNAMIC_DRAW);
        bindAttributes();
        GL30.glBindVertexArray(0);
    }

    /** Position → attrib 0（3×float），Color → attrib 1（4×ubyte normalized），stride 16。 */
    private void bindAttributes() {
        GL30.glBindVertexArray(vao);
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL20.glEnableVertexAttribArray(0);
        GL20.glVertexAttribPointer(0, 3, GL11.GL_FLOAT, false, VERTEX_BYTES, 0L);
        GL20.glEnableVertexAttribArray(1);
        GL20.glVertexAttribPointer(1, 4, GL11.GL_UNSIGNED_BYTE, true, VERTEX_BYTES, 12L);
        GL30.glBindVertexArray(0);
    }

    // ------------------------------------------------------------------ 绘制

    /** 合成器做深度重映射用的系数（LodRuntime 每帧写）。 */
    public static volatile float depthA = 1.0f;
    public static volatile float depthB = 0.0f;

    @Override
    public void draw(FrustumInfo frustum, float partialTick) {
        drawnTiles = 0;
        skippedTiles = 0;
        if (frustum == null || !requireRenderThread("draw") || ranges.isEmpty()) {
            return;
        }
        final ShaderInstance shader = LodView.getTerrainShader();
        if (shader == null) {
            return;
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

        RenderSystem.enableDepthTest();
        RenderSystem.depthMask(true);
        RenderSystem.disableCull();
        RenderSystem.disableBlend();
        RenderSystem.setShaderColor(1.0f, 1.0f, 1.0f, 1.0f);
        // 原版 lightmap 绑到 unit 2；shader 的 Sampler2 直接采它（昼夜/天气/亮度同步）
        mc.gameRenderer.lightTexture().turnOnLightLayer();
        try {
            RenderSystem.setShader(() -> shader);
            shader.getUniform("ModelViewMat").set(view);
            shader.getUniform("ProjMat").set(proj);
            if (shader.getUniform("ColorModulator") != null) {
                shader.getUniform("ColorModulator").set(1.0f, 1.0f, 1.0f, 1.0f);
            }
            if (shader.getUniform("DepthA") != null) {
                shader.getUniform("DepthA").set(depthA);
            }
            if (shader.getUniform("DepthB") != null) {
                shader.getUniform("DepthB").set(depthB);
            }
            shader.apply();

            GL30.glBindVertexArray(vao);
            try {
                for (Map.Entry<Long, int[]> entry : ranges.entrySet()) {
                    final long key = entry.getKey();
                    final int tx = (int) (key >> 32);
                    final int tz = (int) key;
                    if (RadialCull.culls(tx * 32.0f + 16.0f, TILE_PROBE_Y, tz * 32.0f + 16.0f,
                            view, proj, camX, camY, camZ)) {
                        skippedTiles++;
                        continue;
                    }
                    final int[] range = entry.getValue();
                    GL11.glDrawArrays(GL11.GL_TRIANGLES, range[0] / VERTEX_BYTES, range[1]);
                    drawnTiles++;
                }
            } finally {
                GL30.glBindVertexArray(0);
            }
        } finally {
            mc.gameRenderer.lightTexture().turnOffLightLayer();
            RenderSystem.depthMask(true);
            RenderSystem.enableCull();
            RenderSystem.enableBlend();
        }
    }

    public int drawnTiles() {
        return drawnTiles;
    }

    public int skippedTiles() {
        return skippedTiles;
    }

    /** 当前持有的 tile 数（诊断/HUD 用）。 */
    public int tileCount() {
        return ranges.size();
    }

    /** arena 已用/总量（字节），HUD 诊断用。 */
    public int usedBytes() {
        return used;
    }

    public int capacityBytes() {
        return capacity;
    }

    // ------------------------------------------------------------------ 释放

    @Override
    public void dispose(int tx, int tz) {
        if (!requireRenderThread("dispose")) {
            return;
        }
        release(MapLodStore.key(tx, tz));
    }

    @Override
    public void invalidate(int tx, int tz, int version) {
        if (!requireRenderThread("invalidate")) {
            return;
        }
        release(MapLodStore.key(tx, tz));
    }

    /** 释放整个 arena（换世界/关闭 v2 时用）。 */
    public void disposeAll() {
        if (!requireRenderThread("disposeAll")) {
            return;
        }
        if (vbo != 0) {
            GL15.glDeleteBuffers(vbo);
            vbo = 0;
        }
        if (vao != 0) {
            GL30.glDeleteVertexArrays(vao);
            vao = 0;
        }
        capacity = 0;
        used = 0;
        ranges.clear();
        versions.clear();
    }

    private void release(long key) {
        final int[] range = ranges.remove(key);
        versions.remove(key);
        if (range != null) {
            used -= range[1] * VERTEX_BYTES;
        }
    }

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

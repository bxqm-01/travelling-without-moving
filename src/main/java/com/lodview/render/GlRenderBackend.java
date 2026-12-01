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
import com.mojang.blaze3d.vertex.VertexFormat;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.ShaderInstance;
import org.joml.Matrix4f;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * P4 执行层：所有 tile 的顶点写进**同一块 arena VBO**，绘制时只设一次 uniform、
 * 只切一次 VAO，然后逐 tile {@code glDrawArrays(first,count)}。
 *
 * <p>内存管理：arena 只追加、不回收空洞；扩容时把仍然有效的 tile 重排（compact）进新 buffer。
 * 为此保留每 tile 的 CPU 副本（≈24 KB/tile，933 tile ≈ 22 MB），否则无法重排。
 *
 * <p>注意（踩过的坑）：替换同一 tile 时**不能**把旧区间还回 used——旧字节还在 buffer 里，
 * 还回去会让下一次追加覆盖别的 tile 的数据（表现为远景变黑/错位）。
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
    /** 仍活着的槽位字节总和；{@code used - liveBytes} 就是可以靠一次重排收回的空洞。 */
    private long liveBytes;

    /** key → {offsetBytes, vertexCount}。 */
    private final Map<Long, int[]> ranges = new HashMap<>();
    /** key → 该 tile 的顶点原始字节（直接缓冲，用于扩容重排；堆数组不能直接传给 GL）。 */
    private final Map<Long, ByteBuffer> copies = new HashMap<>();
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
        // 必须是直接缓冲（heap 数组没有 native 地址，glBufferSubData 会读到野指针直接崩驱动）。
        // 但**复用**该 tile 上一次的缓冲：每次 upload 都 allocateDirect，会让“站在原地反复重建”
        // 持续产生堆外垃圾（DirectByteBuffer 要等 GC 才还），表现就是不动也在涨。
        ByteBuffer copy = copies.get(k);
        if (copy == null || copy.capacity() < bytes) {
            copy = ByteBuffer.allocateDirect(bytes).order(ByteOrder.nativeOrder());
        }
        copy.clear();
        src.limit(bytes);
        copy.put(src);
        copy.flip();

        // 失败直接向上抛：让调度层 markFailed 后重试。这里吞掉会把“没画上去”记成成功。
        // 1.3.0 的内存修复：重建时若新数据能塞进旧槽位，就原地覆盖（offset 不变、used 不涨）。
        // 1.3.3 起槽位额外留 25% 余量：站着不动时近处 tile 会反复重建，顶点数上下抖几格，
        // 没有余量就会“长 1 个顶点 ⇒ 整块重新追加”，used 于是持续上涨。
        final int[] old = ranges.get(k);
        if (old != null && bytes <= old[2] * VERTEX_BYTES) {
            write(old[0], copy);
            ranges.put(k, new int[] {old[0], vertices, old[2]});
            copies.put(k, copy);
            versions.put(k, version);
            return;
        }
        final int slotBytes = Math.max(bytes, (bytes + bytes / 4 + 255) & ~255);
        ensureCapacity(used + slotBytes);
        write(used, copy);
        // 旧区间作废（字节留在 buffer 里，等扩容/重排时清掉）。
        if (old != null) {
            liveBytes -= (long) old[2] * VERTEX_BYTES;
        }
        ranges.put(k, new int[] {used, vertices, slotBytes / VERTEX_BYTES});
        copies.put(k, copy);
        used += slotBytes;
        liveBytes += slotBytes;
        versions.put(k, version);
        // 源头治理：used 只增会让“飞过的路”永久占着显存（跨图旅行时表现为缓慢泄漏）。
        // 一旦空洞超过活数据的一半，就在下一次上传时做一次重排，把 used 拉回 liveBytes。
        if (used > (long) liveBytes * 3 / 2 + (16 << 20)) {
            compact();
        }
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

    private void write(int offset, ByteBuffer data) {
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, vbo);
        GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, offset, data.duplicate().rewind());
    }

    private void ensureCapacity(int need) {
        if (vao == 0) {
            createObjects();
        }
        if (need <= capacity) {
            return;
        }
        // 只预留“活数据的两倍”或“本次需求的 1.25 倍”，不做无脑翻倍：
        // 翻倍会让一次上传瞬时多占 256MB，而实际活数据往往远小于容量。
        final long want = Math.max((long) liveBytes * 2, (long) need + need / 4);
        int next = (int) Math.min(Integer.MAX_VALUE, Math.max(want, INITIAL_BYTES));
        final int oldVbo = vbo;
        final int oldCapacity = capacity;
        final int newVbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, newVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, next, GL15.GL_DYNAMIC_DRAW);

        // 重排：把仍然有效的 tile 依次写进新 buffer，顺手丢掉旧空洞。
        // 失败时必须整体回滚（旧 vbo/旧偏移原样保留），否则会留下“容量已变大、偏移已改、
        // 数据只搬了一半”的状态，后续 upload 直接覆盖活数据（H1，吃异常不报）。
        try {
            int cursor = 0;
            for (Map.Entry<Long, int[]> entry : ranges.entrySet()) {
                final ByteBuffer copy = copies.get(entry.getKey());
                if (copy == null) {
                    continue;
                }
                GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, cursor, copy.duplicate().rewind());
                entry.getValue()[0] = cursor;
                // 重排后按实际字节紧凑排列：槽容量必须同步收缩，否则下一块会压到邻居身上。
                entry.getValue()[2] = entry.getValue()[1];
                cursor += copy.capacity();
            }
            used = cursor;
            liveBytes = cursor;
        } catch (RuntimeException e) {
            GL15.glDeleteBuffers(newVbo);
            vbo = oldVbo;
            capacity = oldCapacity;
            bindAttributes();
            throw e;
        }
        vbo = newVbo;
        capacity = next;
        if (oldVbo != 0) {
            GL15.glDeleteBuffers(oldVbo);
        }
        bindAttributes();
    }

    private void createObjects() {
        vao = GL30.glGenVertexArrays();
        vbo = GL15.glGenBuffers();
        capacity = INITIAL_BYTES;
        used = 0;
        liveBytes = 0;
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
            // 关键：必须走原版的 setDefaultUniforms —— 它会把 Sampler0..11 逐个设成
            // RenderSystem.getShaderTexture(i)（lightmap 在 unit 2）。只手动设 ModelViewMat/ProjMat
            // 会让 Sampler2 停在默认 0，光照查错纹理 ⇒ 整片远景发黑（1.2.41–43 的黑屏根因）。
            shader.setDefaultUniforms(VertexFormat.Mode.TRIANGLES, view, proj, mc.getWindow());
            if (shader.getUniform("DepthA") != null) {
                shader.getUniform("DepthA").set(depthA);
            }
            if (shader.getUniform("DepthB") != null) {
                shader.getUniform("DepthB").set(depthB);
            }
            shader.apply();

            GL30.glBindVertexArray(vao);
            try {
                // 每帧一次：atan/cos/sqrt 与相机位置都与 tile 无关，逐 tile 只剩点乘。
                final RadialCull.Frame cull = RadialCull.frame(view, proj, camX, camY, camZ);
                for (Map.Entry<Long, int[]> entry : ranges.entrySet()) {
                    final long key = entry.getKey();
                    final int tx = (int) (key >> 32);
                    final int tz = (int) key;
                    if (RadialCull.culls(cull, tx * 32.0f + 16.0f, TILE_PROBE_Y, tz * 32.0f + 16.0f)) {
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

    /** 活数据字节（HUD 用来判断 used 里有多少是能收回的空洞）。 */
    /** Diagnostic: retained per-tile direct copies (count). */
    public int copiesCount() {
        return copies.size();
    }

    /** Diagnostic: total capacity of the retained copies (bytes). */
    public long copiesBytes() {
        long n = 0;
        for (ByteBuffer b : copies.values()) {
            n += b.capacity();
        }
        return n;
    }

    public long liveBytes() {
        return liveBytes;
    }

    // ------------------------------------------------------------------ 释放

    @Override
    public void dispose(int tx, int tz) {
        if (!requireRenderThread("dispose")) {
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
        liveBytes = 0;
        ranges.clear();
        copies.clear();
        versions.clear();
    }

    private void release(long key) {
        final int[] old = ranges.remove(key);
        if (old != null) {
            liveBytes -= (long) old[2] * VERTEX_BYTES;
        }
        copies.remove(key);
        versions.remove(key);
        // 不立刻回收 used：留在 buffer 里，等 compact()/扩容时统一清掉。
    }

    /**
     * 把仍然活着的 tile 紧凑重排到新 VBO，回收“走过就丢下”的空洞。
     *
     * <p>这是“源头治理”：{@code used} 只增（避免覆盖邻居）是必须的，但**不能没有回收**——
     * 否则玩家跨图旅行时，每个曾经的 tile 都永久占着一段显存，表现就是慢速泄漏。
     * 触发条件在 {@link #upload} 里：空洞超过活数据的 50% + 16MB 才做，代价被摊薄。
     */
    private void compact() {
        if (ranges.isEmpty()) {
            used = 0;
            liveBytes = 0;
            return;
        }
        final int target = Math.max(INITIAL_BYTES, (int) Math.min(Integer.MAX_VALUE, liveBytes * 2));
        final int oldVbo = vbo;
        final int newVbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, newVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, target, GL15.GL_DYNAMIC_DRAW);
        int cursor = 0;
        try {
            for (Map.Entry<Long, int[]> entry : ranges.entrySet()) {
                final ByteBuffer copy = copies.get(entry.getKey());
                if (copy == null) {
                    continue;
                }
                GL15.glBufferSubData(GL15.GL_ARRAY_BUFFER, cursor, copy.duplicate().rewind());
                entry.getValue()[0] = cursor;
                entry.getValue()[2] = entry.getValue()[1];
                cursor += copy.capacity();
            }
        } catch (RuntimeException e) {
            GL15.glDeleteBuffers(newVbo);
            bindAttributes();
            throw e;
        }
        vbo = newVbo;
        capacity = target;
        used = cursor;
        liveBytes = cursor;
        if (oldVbo != 0) {
            GL15.glDeleteBuffers(oldVbo);
        }
        bindAttributes();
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

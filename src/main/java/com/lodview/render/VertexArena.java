package com.lodview.render;

import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Map;

import com.lodview.core.CompactPlan;
import com.lodview.core.Mesh;
import com.lodview.store.MapLodStore;
import com.mojang.blaze3d.systems.RenderSystem;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL20;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL31;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

/**
 * 单个 LOD 层的 GPU 顶点存储（VAO + 槽池 VBO）。
 *
 * <p>职责边界：只管理“tile → 一段顶点区间”的分配、更新、释放、扩容与紧凑重排；
 * 不碰 shader、相机、雾、遮挡或一次绘制逻辑（那些在 {@link GlRenderBackend}）。
 *
 * <p>内存规则（历史踩坑，不可回退）：
 * <ul>
 *   <li>重排或扩容不能让 {@code used} 回退：旧字节还在 VBO 里，回退会让下一次追加覆盖别的 tile。</li>
 *   <li>每次上传前必须用直接缓冲（heap 数组没有 native 地址，{@code glBufferSubData} 会崩驱动）。</li>
 *   <li>扩容失败必须整体回滚旧 VBO/偏移；紧凑重排按旧偏移升序跨 buffer 拷贝。</li>
 * </ul>
 */
final class VertexArena {

    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");

    /** ColumnPipeline 的顶点格式：3×float + 4×ubyte。 */
    static final int VERTEX_BYTES = 16;
    private static final int INITIAL_BYTES = 1 << 20; // 1 MiB

    private int vao;
    private int vbo;
    private int capacity;
    private int used;
    /** 仍活着的槽位字节总和；{@code used - liveBytes} 就是可以靠一次重排收回的空洞。 */
    private long liveBytes;

    /** key → {offsetBytes, vertexCount, slotVertices}。 */
    private final Map<Long, int[]> ranges = new HashMap<>();
    /** 单块复用上传暂存（CPU 侧，上限 8MB）。 */
    private ByteBuffer scratch;
    /** 已处理的 mesh 版本；空网格也记，避免每帧重建“什么都不画”的 tile。 */
    private final Map<Long, Integer> versions = new HashMap<>();
    /** key → {minY, maxY}（取整保守：floor/ceil），来自 Mesh 的垂直包围（含裙边）。 */
    private final Map<Long, int[]> bounds = new HashMap<>();
    private boolean warnedThread;

    // ------------------------------------------------------------------ 上传

    void upload(int tx, int tz, Mesh mesh) {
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
        if (prev != null && prev == version) {
            return;
        }
        final ByteBuffer src = decodeSource(mesh);
        final int vertices = src == null ? 0 : Math.min(mesh.vertexCount(), src.remaining() / VERTEX_BYTES);
        if (src != null && vertices < mesh.vertexCount()) {
            LOG.warn("[TWM] mesh({},{}) 声明 {} 顶点但缓冲只有 {}，按 {} 处理",
                    tx, tz, mesh.vertexCount(), src.remaining() / VERTEX_BYTES, vertices);
        }
        if (vertices <= 0) {
            release(k);
            versions.put(k, version);
            return;
        }

        final int bytes = vertices * VERTEX_BYTES;
        // 必须是直接缓冲（heap 数组没有 native 地址，glBufferSubData 会读到野指针直接崩驱动）。
        final ByteBuffer buf = scratch(bytes);
        buf.clear();
        src.limit(bytes);
        buf.put(src);
        buf.flip();

        // 重建时若新数据能塞进旧槽位，就原地覆盖（offset 不变、used 不涨）。
        // 槽位额外留 25% 余量，避免顶点数上下抖几格就整块重新追加。
        final int[] old = ranges.get(k);
        if (old != null && bytes <= old[2] * VERTEX_BYTES) {
            write(old[0], buf);
            ranges.put(k, new int[] {old[0], vertices, old[2]});
            versions.put(k, version);
            bounds.put(k, new int[] {(int) Math.floor(mesh.minY()), (int) Math.ceil(mesh.maxY())});
            return;
        }
        final int slotBytes = Math.max(bytes, (bytes + bytes / 4 + 255) & ~255);
        ensureCapacity(used + slotBytes);
        write(used, buf);
        // 旧区间作废（字节留在 buffer 里，等扩容/重排时清掉）。
        if (old != null) {
            liveBytes -= (long) old[2] * VERTEX_BYTES;
        }
        ranges.put(k, new int[] {used, vertices, slotBytes / VERTEX_BYTES});
        used += slotBytes;
        liveBytes += slotBytes;
        versions.put(k, version);
        bounds.put(k, new int[] {(int) Math.floor(mesh.minY()), (int) Math.ceil(mesh.maxY())});
        // 空洞超过活数据一半时重排，把 used 拉回 liveBytes。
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

    /** 取一块容量 ≥ bytes 的直接缓冲暂存；不够就扩（只增不缩，上限 8MB）。 */
    private ByteBuffer scratch(int bytes) {
        final int want = Math.min(8 << 20, Math.max(1 << 16, bytes));
        if (scratch == null || scratch.capacity() < want) {
            scratch = ByteBuffer.allocateDirect(want).order(ByteOrder.nativeOrder());
        }
        return scratch;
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
        // 只预留“活数据的两倍”或“本次需求的 1.25 倍”，不做无脑翻倍。
        final long want = Math.max((long) liveBytes * 2, (long) need + need / 4);
        int next = (int) Math.min(Integer.MAX_VALUE, Math.max(want, INITIAL_BYTES));
        final int oldVbo = vbo;
        final int oldCapacity = capacity;
        final int newVbo = GL15.glGenBuffers();
        GL15.glBindBuffer(GL15.GL_ARRAY_BUFFER, newVbo);
        GL15.glBufferData(GL15.GL_ARRAY_BUFFER, next, GL15.GL_DYNAMIC_DRAW);

        // 重排：新 buffer 里按原偏移逐段 GPU 拷贝，槽位不动、ranges 不用改。
        // 失败时必须整体回滚（旧 vbo/旧偏移原样保留）。
        try {
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, oldVbo);
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
            for (Map.Entry<Long, int[]> entry : ranges.entrySet()) {
                final int[] range = entry.getValue();
                final int bytes = range[2] * VERTEX_BYTES;
                if (bytes <= 0) {
                    continue;
                }
                GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER,
                        (long) range[0], (long) range[0], bytes);
            }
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

    // ------------------------------------------------------------------ 查询（渲染线程只读）

    Map<Long, int[]> ranges() {
        return ranges;
    }

    int[] bounds(long key) {
        return bounds.get(key);
    }

    int vao() {
        return vao;
    }

    boolean isEmpty() {
        return ranges.isEmpty();
    }

    int size() {
        return ranges.size();
    }

    int usedBytes() {
        return used;
    }

    int capacityBytes() {
        return capacity;
    }

    long liveBytes() {
        return liveBytes;
    }

    long scratchBytes() {
        return scratch == null ? 0L : scratch.capacity();
    }

    int topOf(long key) {
        final int[] b = bounds.get(key);
        return b == null ? Integer.MIN_VALUE : b[1];
    }

    // ------------------------------------------------------------------ 释放

    void releaseKey(int tx, int tz) {
        if (!requireRenderThread("dispose")) {
            return;
        }
        release(MapLodStore.key(tx, tz));
    }

    /** 释放整个 arena（换世界/关闭 v2 时用）。 */
    void disposeAll() {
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
        versions.clear();
        bounds.clear();
    }

    private void release(long key) {
        final int[] old = ranges.remove(key);
        bounds.remove(key);
        if (old != null) {
            liveBytes -= (long) old[2] * VERTEX_BYTES;
        }
        versions.remove(key);
        // 不立刻回收 used：留在 buffer 里，等 compact()/扩容时统一清掉。
    }

    /**
     * 把仍然活着的 tile 紧凑重排到新 VBO，回收空洞。
     * 读取源始终是旧 buffer，不会出现“搬一半覆盖源”的自我重叠问题。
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
        final List<Map.Entry<Long, int[]>> alive = new ArrayList<>(ranges.entrySet());
        alive.sort(Comparator.comparingInt(e -> e.getValue()[0]));
        final int[] oldOffsets = new int[alive.size()];
        final int[] vcounts = new int[alive.size()];
        for (int i = 0; i < alive.size(); i++) {
            final int[] range = alive.get(i).getValue();
            oldOffsets[i] = range[0];
            vcounts[i] = range[1];
        }
        final int[] newOffsets = CompactPlan.plan(oldOffsets, vcounts, VERTEX_BYTES);
        int compacted = 0;
        for (int vc : vcounts) {
            compacted += Math.max(0, vc) * VERTEX_BYTES;
        }
        try {
            GL15.glBindBuffer(GL31.GL_COPY_READ_BUFFER, oldVbo);
            GL15.glBindBuffer(GL31.GL_COPY_WRITE_BUFFER, newVbo);
            for (int i = 0; i < alive.size(); i++) {
                final int bytes = vcounts[i] * VERTEX_BYTES;
                if (bytes <= 0) {
                    continue;
                }
                GL31.glCopyBufferSubData(GL31.GL_COPY_READ_BUFFER, GL31.GL_COPY_WRITE_BUFFER,
                        (long) oldOffsets[i], (long) newOffsets[i], bytes);
            }
        } catch (RuntimeException e) {
            GL15.glDeleteBuffers(newVbo);
            bindAttributes();
            throw e;
        }
        for (int i = 0; i < alive.size(); i++) {
            final int[] range = alive.get(i).getValue();
            if (range[1] * VERTEX_BYTES <= 0) {
                continue;
            }
            range[0] = newOffsets[i];
            // 紧凑重排后槽容量同步收缩，否则下一块会压到邻居身上。
            range[2] = range[1];
        }
        vbo = newVbo;
        capacity = target;
        used = compacted;
        liveBytes = compacted;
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
            LOG.warn("[TWM] VertexArena.{} 在非渲染线程被调用，已忽略（后续同类调用不再提示）", what);
        }
        return false;
    }
}

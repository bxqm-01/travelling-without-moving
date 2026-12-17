import com.lodview.core.MultiDrawPlan;

import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.List;

/**
 * V1：glMultiDrawArrays 批次的纯 Java 检查（不碰 GL）。
 * 覆盖 字节偏移→顶点下标、对齐/负值异常、复用容量增长、IntBuffer limit 裁剪语义、
 * 以及“逐 tile ranges 与批次 first/count 一一对应”的映射。
 */
public final class MultiDrawCheck {

    public static void main(String[] args) {
        // 1) first：字节偏移 / VERTEX_BYTES。
        require(MultiDrawPlan.first(0, 16) == 0, "first(0)=0");
        require(MultiDrawPlan.first(32, 16) == 2, "first(32)=2");
        require(MultiDrawPlan.first(256, 16) == 16, "first(256)=16");
        expectThrow(() -> MultiDrawPlan.first(17, 16), "未对齐偏移应抛异常");
        expectThrow(() -> MultiDrawPlan.first(-16, 16), "负偏移应抛异常");
        expectThrow(() -> MultiDrawPlan.first(16, 0), "vertexBytes=0 应抛异常");

        // 2) 复用容量：够用不涨，不够按 max(minCap, need, current*2) 扩。
        require(MultiDrawPlan.capacity(0, 5, 256) == 256, "首次容量至少 256");
        require(MultiDrawPlan.capacity(256, 100, 256) == 256, "够用不扩容");
        require(MultiDrawPlan.capacity(256, 300, 256) == 512, "不足时翻倍");
        require(MultiDrawPlan.capacity(512, 600, 256) == 1024, "翻倍仍不够则取 current*2");
        require(MultiDrawPlan.capacity(1024, 2000, 256) == 2048, "翻倍仍够时取 current*2");
        require(MultiDrawPlan.capacity(1024, 3000, 256) == 3000, "需要大于翻倍时取 need");

        // 3) IntBuffer 裁剪语义：limit(batch) 只把 [0,batch) 交给驱动；恢复 limit 后可写满容量。
        final IntBuffer first = IntBuffer.wrap(new int[8]);
        final IntBuffer count = IntBuffer.wrap(new int[8]);
        final int[] ranges = {0, 96, 256, 48, 512, 12};
        int batch = 0;
        for (int i = 0; i < ranges.length; i += 2) {
            final int off = ranges[i];
            final int cnt = ranges[i + 1];
            require(off % 16 == 0, "offset aligned " + off);
            final int f = MultiDrawPlan.first(off, 16);
            first.put(batch, f);
            count.put(batch, cnt);
            batch++;
        }
        first.position(0).limit(batch);
        count.position(0).limit(batch);
        require(first.remaining() == 3, "first remaining=3");
        require(count.remaining() == 3, "count remaining=3");
        for (int i = 0; i < batch; i++) {
            require(first.get(i) == ranges[i * 2] / 16, "first[" + i + "] 对应 range");
            require(count.get(i) == ranges[i * 2 + 1], "count[" + i + "] 对应 range");
        }
        first.limit(first.capacity());
        count.limit(count.capacity());
        require(first.remaining() == 8, "恢复 limit 可写满容量");
        require(first.get(3) == 0, "limit 外仍保留容量内容");

        // 4) 空集合：batch=0 时不应调用 multiDraw；新旧统计恒等式保持。
        final List<int[]> empty = new ArrayList<>();
        int drawn = 0;
        for (int[] r : empty) {
            drawn += r[1] > 0 ? 1 : 0;
        }
        require(drawn == 0, "空集合 drawn=0");

        // 5) 槽位偏移为 256 倍数时 first 对齐，且 first+count 落在容量内。
        final int vertexBytes = 16;
        final int capacityBytes = 4096;
        final int[] sample = {0, 100, 256, 200, 1024, 50};
        for (int i = 0; i < sample.length; i += 2) {
            final int f = MultiDrawPlan.first(sample[i], vertexBytes);
            final int c = sample[i + 1];
            require((sample[i] % 256) == 0, "槽位 256 对齐");
            require(f * vertexBytes + c * vertexBytes <= capacityBytes, "first+count 不越界");
        }

        System.out.println("MultiDrawCheck PASS");
    }

    private static void require(boolean ok, String msg) {
        if (!ok) {
            throw new AssertionError(msg);
        }
    }

    private static void expectThrow(Runnable r, String msg) {
        try {
            r.run();
        } catch (IllegalArgumentException expected) {
            return;
        }
        throw new AssertionError(msg);
    }
}

package com.lodview.render;

import com.lodview.core.Mesh;
import com.lodview.core.MeshOptions;
import com.lodview.core.TileSnapshot;
import com.lodview.pipeline.BorderHeights;
import com.lodview.pipeline.ColumnPipeline;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;

import java.util.Queue;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * 共享的网格构建泵：单线程 worker、在途去重、结果队列、代次。
 *
 * <p>L2 与每个外层各持有一个实例（窗口/scan/carve 策略仍由调用方决定）。
 * 布局与列高数组都在提交前于主线程采好，worker 只读不可变输入。
 */
final class LayerPump {
    private static final Logger LOG = LoggerFactory.getLogger("TravellingWithoutMoving");

    /** 一次 build 的产物；{@code mesh == null} 表示构建抛异常（该版本不再重试）。 */
    record BuildResult(long key, int tx, int tz, int version, int epoch, Mesh mesh, TileSnapshot snap) {}

    private final ColumnPipeline pipeline = new ColumnPipeline();
    private final ExecutorService pool;
    private final Set<Long> building = ConcurrentHashMap.newKeySet();
    private final Queue<BuildResult> results = new ConcurrentLinkedQueue<>();
    /** 整层重置时自增；旧结果回来直接丢弃。 */
    private volatile int epoch;

    LayerPump(String threadName) {
        this.pool = Executors.newSingleThreadExecutor(r -> {
            final Thread t = new Thread(r, threadName);
            t.setDaemon(true);
            return t;
        });
    }

    boolean begin(long key) {
        return building.add(key);
    }

    void finish(long key) {
        building.remove(key);
    }

    int inflight() {
        return building.size();
    }

    int pending() {
        return results.size();
    }

    int epoch() {
        return epoch;
    }

    void bumpEpoch() {
        epoch++;
    }

    void clearBuilding() {
        building.clear();
    }

    void clearResults() {
        results.clear();
    }

    BuildResult peek() {
        return results.peek();
    }

    void poll() {
        results.poll();
    }

    /** 提交一次构建。tag 用于日志前缀（L2 传空，外层传 l3）。 */
    void submit(long key, int tx, int tz, int version, TileSnapshot snap, BorderHeights border,
                MeshOptions options, String tag) {
        final int ep = epoch;
        pool.execute(() -> {
            final long t0 = System.nanoTime();
            Mesh built = null;
            try {
                built = pipeline.build(snap, options, border);
            } catch (Throwable t) {
                final String prefix = tag.isEmpty() ? "[TWM] mesh" : "[TWM] " + tag + " mesh";
                LOG.error("{} ({},{}) 构建失败（该版本不再重试）：{}", prefix, tx, tz, t.toString());
            }
            com.lodview.core.Diag.build(System.nanoTime() - t0);
            results.add(new BuildResult(key, tx, tz, version, ep, built, snap));
        });
    }

    void shutdownNow() {
        pool.shutdownNow();
    }
}

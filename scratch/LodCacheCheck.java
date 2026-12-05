import java.util.Arrays;

import com.lodview.core.LodCache;
import com.lodview.core.LodStore;
import com.lodview.core.State;
import com.lodview.core.TileSnapshot;

/**
 * 磁盘缓存编解码的离线检查（纯逻辑）。
 *
 * javac -cp build\classes -d scratch\out scratch\LodCacheCheck.java
 * java -cp "scratch\out;build\classes" LodCacheCheck
 */
public final class LodCacheCheck {

    private static int checks;
    private static final int N = LodStore.TILE_SIZE * LodStore.TILE_SIZE;

    public static void main(String[] args) {
        final long world = 0x1234ABCDL;
        final TileSnapshot snap = sample();

        final byte[] data = LodCache.encode(world, 1, snap);
        check("encode non-null", data != null);
        check("size matches sizeOf", data.length == LodCache.sizeOf(snap));

        final TileSnapshot back = LodCache.decode(data, world, 1);
        check("decode ok", back != null);
        check("tx/tz", back.tx() == snap.tx() && back.tz() == snap.tz());
        check("valid", back.valid() == snap.valid());
        check("heights", Arrays.equals(back.heights(), snap.heights()));
        check("rgbs", Arrays.equals(back.rgb(), snap.rgb()));
        check("lights", Arrays.equals(back.light(), snap.light()));
        check("states", Arrays.equals(back.state(), snap.state()));

        // 负高度不能被读成 65000 多（short 有符号）
        check("negative height survives", back.heightAt(1, 1) == -12);

        // 世界不匹配 → 当作没有缓存
        check("wrong world rejected", LodCache.decode(data, world + 1, 1) == null);
        // 截断 → null
        check("truncated rejected", LodCache.decode(Arrays.copyOf(data, data.length - 3), world, 1) == null);
        // 篡改魔数 → null
        final byte[] bad = data.clone();
        bad[0] = 'X';
        check("bad magic rejected", LodCache.decode(bad, world, 1) == null);
        // bitmap 与 count 不一致 → null（count 在文件偏移 28..31）
        final byte[] badCount = data.clone();
        badCount[32] = (byte) (badCount[32] + 1);
        check("bitmap/count mismatch rejected", LodCache.decode(badCount, world, 1) == null);
        // 取色逻辑版本变了 → 老缓存必须整体失效（LOGIC 在偏移 8..11）
        final byte[] oldLogic = data.clone();
        oldLogic[8] = (byte) (LodCache.LOGIC + 1);
        check("old logic version rejected", LodCache.decode(oldLogic, world, 1) == null);
        // 空快照不产生文件
        final TileSnapshot empty = new TileSnapshot(0, 0, 0, 0, new short[N], new int[N],
                new byte[N], new byte[N]);
        check("empty encodes null", LodCache.encode(world, 1, empty) == null);

        System.out.println(checks + " checks");
        System.out.println("LOD CACHE CHECK: PASS");
    }

    private static TileSnapshot sample() {
        final short[] heights = new short[N];
        final int[] rgbs = new int[N];
        final byte[] lights = new byte[N];
        final byte[] states = new byte[N];
        Arrays.fill(states, (byte) State.NONE.ordinal());
        int valid = 0;
        for (int lz = 0; lz < LodStore.TILE_SIZE; lz++) {
            for (int lx = 0; lx < LodStore.TILE_SIZE; lx++) {
                if ((lx + lz) % 7 == 0) {
                    continue; // 留一些洞
                }
                final int i = lz * LodStore.TILE_SIZE + lx;
                heights[i] = (short) (60 + lx - lz);
                rgbs[i] = 0x335577 + (lx << 8) + lz;
                lights[i] = (byte) ((3 << 4) | 15);
                states[i] = (byte) ((lx % 3 == 0) ? State.GEN.ordinal() : State.REGION.ordinal());
                valid++;
            }
        }
        // 一个负高度的列，专门测符号
        heights[LodStore.TILE_SIZE + 1] = -12;
        states[LodStore.TILE_SIZE + 1] = (byte) State.GEN.ordinal();
        if (states[LodStore.TILE_SIZE + 1] != (byte) State.NONE.ordinal()) {
            // 若上面跳过（(1+1)%7!=0），这里不会重复计数
        }
        return new TileSnapshot(7, -9, 42, valid, heights, rgbs, lights, states);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) {
            throw new IllegalStateException("FAIL: " + name);
        }
    }
}

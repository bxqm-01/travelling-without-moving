package com.lodview.core;

import java.util.Arrays;

/**
 * 磁盘 LOD 缓存的编解码（纯函数，无 IO、无 GL，便于离线验证）。
 *
 * <p>文件格式（小端）：
 * <pre>
 *   magic   int   'T' 'W' 'M' '1'
 *   format  int   = 2
 *   logic   int   取色/高度/光照规则版本
 *   cell    int   采样粒度（1=L2，2=L3…）
 *   world   long  世界身份（维度 + 存档名 的 hash）
 *   tx,tz   int   瓦片坐标（按各自的 cell 解释）
 *   count   int   有效列数
 *   bitmap  byte[128]  1024 位，1 = 该列存在
 *   cols    count × 7B  short height + rgb(3B) + byte light + byte state
 * </pre>
 *
 * <p>为什么必须存 cell：同一 tx/tz 在 cell=1 与 cell=2 下覆盖的世界范围差一倍，
 * 不分层会在 L2/L3 之间串味（L3 的 64 格 tile 被当成 32 格读回）。
 *
 * <p>为什么存 state：缓存只是“候选数据”，读回时按 GEN 等级提交给 store，
 * 遇到 LIVE/REGION 会被写入口的等级守卫挡住——所以缓存永远盖不过真值。
 */
public final class LodCache {

    public static final int MAGIC = 0x54574D31; // 'TWM1'
    /** 格式版本：2 起头部含 cell（1 是 cell-blind 的旧版，读到即当没有）。 */
    public static final int FORMAT = 2;
    /**
     * 取色/高度/光照规则版本：规则一改就 +1，老缓存整体失效（否则旧规则的颜色会一直留在
     * 没有 region 覆盖的地方）。1.2.36 地表、1.2.45 光补偿、1.2.47 缓存首版。
     */
    public static final int LOGIC = 3;
    private static final int HEADER = 4 + 4 + 4 + 4 + 8 + 4 + 4 + 4; // 36
    private static final int BITMAP = LodStore.TILE_SIZE * LodStore.TILE_SIZE / 8; // 128
    private static final int COLUMN_BYTES = 7;
    /** State.byOrdinal 的合法上界；每次 values() 都会 clone，缓存一份。 */
    private static final int STATE_COUNT = State.values().length;

    private LodCache() {
    }

    /** 估算一个 tile 的缓存文件大小（用于容量控制）。 */
    public static int sizeOf(TileSnapshot snap) {
        return HEADER + BITMAP + snap.valid() * COLUMN_BYTES;
    }

    /** 编码；valid == 0 时返回 null（没有可缓存内容）。 */
    public static byte[] encode(long world, int cell, TileSnapshot snap) {
        if (snap == null || snap.valid() <= 0) {
            return null;
        }
        final byte[] out = new byte[sizeOf(snap)];
        final java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(out).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        b.putInt(MAGIC);
        b.putInt(FORMAT);
        b.putInt(LOGIC);
        b.putInt(cell);
        b.putLong(world);
        b.putInt(snap.tx());
        b.putInt(snap.tz());
        b.putInt(snap.valid());
        final int bitmapAt = b.position();
        for (int i = 0; i < LodStore.TILE_SIZE * LodStore.TILE_SIZE; i++) {
            if (snap.present(i % LodStore.TILE_SIZE, i / LodStore.TILE_SIZE)) {
                out[bitmapAt + (i >> 3)] |= (byte) (1 << (i & 7));
            }
        }
        b.position(bitmapAt + BITMAP);
        for (int lz = 0; lz < LodStore.TILE_SIZE; lz++) {
            for (int lx = 0; lx < LodStore.TILE_SIZE; lx++) {
                if (!snap.present(lx, lz)) {
                    continue;
                }
                final int rgb = snap.rgbAt(lx, lz);
                b.putShort((short) snap.heightAt(lx, lz));
                b.put((byte) (rgb >> 16));
                b.put((byte) (rgb >> 8));
                b.put((byte) rgb);
                b.put((byte) snap.lightAt(lx, lz));
                b.put((byte) snap.stateAt(lx, lz).ordinal());
            }
        }
        return out;
    }

    /**
     * 解码；格式/逻辑版本/世界/cell 不符、越界、列数与 bitmap 不符时返回 null
     * （一律当作“没有缓存”，绝不把坏数据喂给渲染）。
     */
    public static TileSnapshot decode(byte[] data, long world, int cell) {
        if (data == null || data.length < HEADER + BITMAP) {
            return null;
        }
        final java.nio.ByteBuffer b = java.nio.ByteBuffer.wrap(data).order(java.nio.ByteOrder.LITTLE_ENDIAN);
        if (b.getInt() != MAGIC
                || b.getInt() != FORMAT
                || b.getInt() != LOGIC
                || b.getInt() != cell
                || b.getLong() != world) {
            return null;
        }
        final int tx = b.getInt();
        final int tz = b.getInt();
        final int count = b.getInt();
        if (count < 0 || count > LodStore.TILE_SIZE * LodStore.TILE_SIZE) {
            return null;
        }
        if (data.length < sizeOf(new TileSnapshot(tx, tz, 0, count, null, null, null, null))) {
            return null; // 截断
        }
        final int bitmapAt = HEADER;
        int seen = 0;
        for (int i = 0; i < LodStore.TILE_SIZE * LodStore.TILE_SIZE; i++) {
            if ((data[bitmapAt + (i >> 3)] & (1 << (i & 7))) != 0) {
                seen++;
            }
        }
        if (seen != count) {
            return null;
        }

        final short[] heights = new short[LodStore.TILE_SIZE * LodStore.TILE_SIZE];
        final int[] rgbs = new int[LodStore.TILE_SIZE * LodStore.TILE_SIZE];
        final byte[] lights = new byte[LodStore.TILE_SIZE * LodStore.TILE_SIZE];
        final byte[] states = new byte[LodStore.TILE_SIZE * LodStore.TILE_SIZE];
        Arrays.fill(states, (byte) State.NONE.ordinal());

        b.position(bitmapAt + BITMAP);
        for (int lz = 0; lz < LodStore.TILE_SIZE; lz++) {
            for (int lx = 0; lx < LodStore.TILE_SIZE; lx++) {
                if (!has(data, bitmapAt, lz * LodStore.TILE_SIZE + lx)) {
                    continue;
                }
                if (b.remaining() < COLUMN_BYTES) {
                    return null;
                }
                final int i = lz * LodStore.TILE_SIZE + lx;
                heights[i] = b.getShort();
                final int r = b.get() & 0xFF;
                final int g = b.get() & 0xFF;
                final int bl = b.get() & 0xFF;
                lights[i] = b.get();
                final int st = b.get() & 0xFF;
                if (st >= STATE_COUNT) {
                    return null;
                }
                rgbs[i] = (r << 16) | (g << 8) | bl;
                states[i] = (byte) st;
            }
        }
        return new TileSnapshot(tx, tz, 0, count, heights, rgbs, lights, states);
    }

    private static boolean has(byte[] data, int bitmapAt, int index) {
        return (data[bitmapAt + (index >> 3)] & (1 << (index & 7))) != 0;
    }
}

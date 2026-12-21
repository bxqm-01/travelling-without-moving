import com.lodview.core.MistField;

public class MistBench {
    public static void main(String[] args) {
        MistField f = new MistField();
        // L2 tiles: 32 blocks, cells=1, within ~23 tiles
        for (int tx = -23; tx <= 23; tx++) {
            for (int tz = -23; tz <= 23; tz++) {
                f.tileLoaded(tx, tz, 32);
            }
        }
        // L3 tiles: 64 blocks, cells=2, ring 12..16
        for (int tx = -16; tx <= 16; tx++) {
            for (int tz = -16; tz <= 16; tz++) {
                if (Math.max(Math.abs(tx), Math.abs(tz)) >= 12) f.tileLoaded(tx, tz, 64);
            }
        }
        // L4 tiles: 128 blocks, cells=4, ring 8..16
        for (int tx = -16; tx <= 16; tx++) {
            for (int tz = -16; tz <= 16; tz++) {
                if (Math.max(Math.abs(tx), Math.abs(tz)) >= 8) f.tileLoaded(tx, tz, 128);
            }
        }
        f.setInner(0, 0, 512 + 256);
        f.update(0, 0, 0);
        long t = System.nanoTime();
        int n = 20;
        for (int i = 0; i < n; i++) {
            long s = System.nanoTime();
            f.setInner(i * 32L, 0, 512 + 256);
            f.update(0, 0, (i + 1) * 10);
            if (i < 12) {
                System.out.println("step " + i + " = " + ((System.nanoTime() - s) / 1000.0) + " us");
            }
        }
        long dt = System.nanoTime() - t;
        System.out.println("avg per compute = " + (dt / n / 1000.0) + " us, per frame at 2/s = " + (dt / n / 1e6 * 2) + " ms/s");
    }
}

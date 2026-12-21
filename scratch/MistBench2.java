import com.lodview.core.MistField;

public class MistBench2 {
    public static void main(String[] args) {
        MistField f = new MistField();
        for (int tx = -23; tx <= 23; tx++) {
            for (int tz = -23; tz <= 23; tz++) {
                f.tileLoaded(tx, tz, 32);
            }
        }
        for (int tx = -16; tx <= 16; tx++) {
            for (int tz = -16; tz <= 16; tz++) {
                if (Math.max(Math.abs(tx), Math.abs(tz)) >= 12) f.tileLoaded(tx, tz, 64);
            }
        }
        for (int tx = -16; tx <= 16; tx++) {
            for (int tz = -16; tz <= 16; tz++) {
                if (Math.max(Math.abs(tx), Math.abs(tz)) >= 8) f.tileLoaded(tx, tz, 128);
            }
        }
        f.setInner(0, 0, 512 + 256);
        int tick = 0;
        // warm up both paths (full compute after tile toggle + inner-only after settle)
        for (int i = 0; i < 60; i++) {
            f.tileLoaded(30 + (i & 1), 30, 32);
            f.setInner((i & 7) * 32L, 0, 512 + 256);
            f.update(0, 0, tick);
            tick += 10;
        }
        for (int i = 0; i < 40; i++) {
            f.setInner(i * 8L, 0, 512 + 256);
            f.update(0, 0, tick);
            tick += 10;
        }
        long t = System.nanoTime();
        int n = 20;
        for (int i = 0; i < n; i++) {
            f.tileUnloaded(30, 31, 32);
            f.update(0, 0, tick);
            tick += 10;
            f.tileLoaded(30, 31, 32);
            f.update(0, 0, tick);
            tick += 10;
        }
        System.out.println("full compute avg = " + ((System.nanoTime() - t) / (n * 2) / 1000.0) + " us");
        for (int i = 0; i < 20; i++) {
            f.setInner(i * 8L, 0, 512 + 256);
            f.update(0, 0, tick);
            tick += 10;
        }
        t = System.nanoTime();
        for (int i = 0; i < n; i++) {
            f.setInner(i * 8L, 0, 512 + 256);
            f.update(0, 0, tick);
            tick += 10;
        }
        System.out.println("inner-only avg = " + ((System.nanoTime() - t) / n / 1000.0) + " us");
    }
}

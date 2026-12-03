package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.codec.CompactDrawing;
import gallery.drawing.VectorDrawing;
import gallery.ui.ThumbnailCache;

import java.awt.image.BufferedImage;
import java.util.Arrays;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.LongAdder;

/**
 * Checks that the thumbnails' compact form ({@link CompactDrawing}) draws exactly what the full decoder draws: renders
 * both at 64, 128 and 256 px and compares every pixel.  Each compact drawing is recycled after use, so later ones are
 * built in reused (dirty) pool arrays, which this checks too.  Runs on every processor.  Also reports the memory per
 * drawing against the layout used before delta encoding.  Exits with status 1 when any file mismatches.
 * <p>
 * Args: [files, or "all"; default 3000] [seed, default 42].  {@code ./gradlew thumbnailCheckAll} checks every CCX file.
 */
public final class ThumbnailCheck {
    /** One thread's working state: a reusable decoder scratch. */
    private record State(CcxDecoder.Scratch scratch) implements AutoCloseable {
        @Override public void close() { scratch.close(); }
    }

    public static void main(String[] args) throws Exception {
        Catalog cat = ToolSupport.catalog();
        List<ClipartItem> items = ToolSupport.ccxSample(cat, args.length > 0 ? args[0] : "3000", args.length > 1 ? Long.parseLong(args[1]) : 42);
        AtomicInteger tested = new AtomicInteger(), mismatches = new AtomicInteger(), failed = new AtomicInteger();
        LongAdder oldBytes = new LongAdder(), held = new LongAdder(), used = new LongAdder(), coords = new LongAdder(), coordBytes = new LongAdder();
        int errors = ToolSupport.parallel(items, () -> new State(new CcxDecoder.Scratch(true)), (st, it, i) -> {
            byte[] d = cat.read(it);
            VectorDrawing v;
            try { v = CcxDecoder.decode(d); } catch (Exception e) { failed.incrementAndGet(); return; }
            CompactDrawing c = CcxDecoder.decodeCompact(d, d.length, st.scratch());
            long[] s = c.stats();   // held, coordinates, segments, data bytes used, shapes
            long shapes = s[4];
            // the layout before: short xy, byte seg, int segStart (n+1), int xyStart, Paint and Color refs,
            // double width, boolean behind; 9 arrays
            oldBytes.add(2 * s[1] + s[2] + 4 * (shapes + 1) + 4 * shapes + 8 * shapes + 8 * shapes + shapes + 9 * 16);
            held.add(s[0] + 3 * 16);
            used.add(s[3] + 4 * (2 * shapes + 1) + 8 * shapes + 3 * 16);
            coords.add(s[1]);
            coordBytes.add(s[3] - (s[2] + 3) / 4);
            for (int size : new int[]{64, 128, 256}) {
                BufferedImage a = ThumbnailCache.render(v, size), b = ThumbnailCache.render(c, size);
                if (!Arrays.equals(a.getRGB(0, 0, size, size, null, 0, size), b.getRGB(0, 0, size, size, null, 0, size))) {
                    mismatches.incrementAndGet();
                    System.out.println("MISMATCH " + ToolSupport.name(it) + " at " + size + " px");
                }
            }
            c.recycle();
            tested.incrementAndGet();
        });
        int n = Math.max(1, tested.get());
        System.out.printf("%d files (%d undecodable skipped): %d pixel mismatches, %d errors%n", tested.get(), failed.get(), mismatches.get(), errors);
        System.out.printf("per drawing: old layout %.1f KB, now %.1f KB used, %.1f KB held with pool size-class slack%n",
                oldBytes.sum() / 1024.0 / n, used.sum() / 1024.0 / n, held.sum() / 1024.0 / n);
        System.out.printf("coordinates: %.2f bytes each (2.00 before)%n", coordBytes.sum() / (double) coords.sum());
        System.exit(mismatches.get() == 0 && errors == 0 ? 0 : 1);
    }
}

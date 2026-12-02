package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.codec.CompactDrawing;
import gallery.drawing.VectorDrawing;
import gallery.source.Source;
import gallery.ui.ThumbnailCache;

import java.awt.image.BufferedImage;
import java.util.Arrays;

/**
 * Checks that the thumbnails' compact form ({@link CompactDrawing}) draws exactly what the full decoder draws: renders
 * both at 64, 128 and 256 px and compares every pixel.  Each compact drawing is recycled after use, so later ones are
 * built in reused (dirty) pool arrays, which this checks too.  Also reports the memory per drawing against the layout
 * used before delta encoding.
 * <p>
 * Args: [files, default 3000] [seed, default 42]
 */
public final class ThumbnailCheck {
    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 3000;
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 42;
        Catalog cat = ToolSupport.catalog();
        Source.Buffer buf = new Source.Buffer();
        int tested = 0, mismatches = 0, failed = 0;
        long oldBytes = 0, held = 0, used = 0, coords = 0, coordBytes = 0;
        try (CcxDecoder.Scratch sc = new CcxDecoder.Scratch(true)) {
            for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
                if (tested >= n) break;
                VectorDrawing v;
                try { v = CcxDecoder.decode(cat.read(it)); } catch (Exception e) { failed++; continue; }
                cat.read(it, buf);
                CompactDrawing c = CcxDecoder.decodeCompact(buf.data, buf.length, sc);
                long[] st = c.stats();   // held, coordinates, segments, data bytes used, shapes
                long shapes = st[4];
                // the layout before: short xy, byte seg, int segStart (n+1), int xyStart, Paint and Color refs,
                // double width, boolean behind; 9 arrays
                oldBytes += 2 * st[1] + st[2] + 4 * (shapes + 1) + 4 * shapes + 8 * shapes + 8 * shapes + shapes + 9 * 16;
                held += st[0] + 4 * 16;
                used += st[3] + 4 * (2 * shapes + 1) + 8 * shapes + 4 * shapes + 4 * 16;
                coords += st[1];
                coordBytes += st[3] - (st[2] + 3) / 4;
                for (int size : new int[]{64, 128, 256}) {
                    BufferedImage a = ThumbnailCache.render(v, size), b = ThumbnailCache.render(c, size);
                    if (!Arrays.equals(a.getRGB(0, 0, size, size, null, 0, size), b.getRGB(0, 0, size, size, null, 0, size))) {
                        mismatches++;
                        System.out.println("MISMATCH " + ToolSupport.name(it) + " at " + size + " px");
                    }
                }
                c.recycle();
                tested++;
            }
        }
        System.out.printf("%d files (%d undecodable skipped): %d pixel mismatches%n", tested, failed, mismatches);
        System.out.printf("per drawing: old layout %.1f KB, now %.1f KB used, %.1f KB held with pool size-class slack%n",
                oldBytes / 1024.0 / tested, used / 1024.0 / tested, held / 1024.0 / tested);
        System.out.printf("coordinates: %.2f bytes each (2.00 before)%n", coordBytes / (double) coords);
        System.exit(mismatches == 0 ? 0 : 1);
    }
}

package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Measures the Pantone colours (CMX colour model 1) from the previews Corel embedded in each file, and prints them in
 * the format of {@code src/main/resources/gallery/codec/pantone.tsv}.  CorelDRAW numbers its Pantone palette
 * differently from libcdr's table (whose entries sit at unrelated numbers), and the discs carry only the Hexachrome
 * palette, so the colours are taken from what Corel drew.
 * <p>
 * Each file's colours are measured by {@link PreviewColours}; for every Pantone colour of tint 30% or more the tint is
 * undone (a tint mixes the colour with white) and the result averaged per Pantone number over all files, weighted by
 * pixels.  Interior pixels are used; a number with fewer than 4 falls back to all its pixels, edges included (marked
 * -1 in the last column).
 * <p>
 * Args: none.  Takes a few minutes (it reads every CCX file's colour table).
 */
public final class PantoneTable {
    public static void main(String[] args) throws Exception {
        Catalog cat = ToolSupport.catalog();
        Map<Integer, double[]> inner = new TreeMap<>(), edge = new TreeMap<>();   // number -> r, g, b, pixels, files
        int files = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, 3)) {
            byte[] d;
            List<int[]> table;
            try { d = cat.read(it); table = RawCmx.colourTable(RawCmx.unpack(d)); } catch (Exception e) { continue; }
            if (table.stream().noneMatch(c -> c[0] == 1)) continue;
            files++;
            for (var e : PreviewColours.measure(d).entrySet()) {
                int[] c = e.getKey() < table.size() ? table.get(e.getKey()) : null;
                if (c == null || c[0] != 1 || c[3] < 30) continue;
                add(inner, c[2], Math.min(100, c[3]) / 100.0, e.getValue().inner);
                add(edge, c[2], Math.min(100, c[3]) / 100.0, e.getValue().edge);
            }
        }
        for (var e : edge.entrySet())
            if (!inner.containsKey(e.getKey()) || inner.get(e.getKey())[3] < 4) { e.getValue()[4] = -1; inner.put(e.getKey(), e.getValue()); }
        System.out.println("# " + files + " files use Pantone colours");
        for (var e : inner.entrySet()) {
            double[] s = e.getValue();
            if (s[3] < (s[4] < 0 ? 2 : 4)) continue;
            System.out.printf("%d\t%02x%02x%02x\t%d\t%d%n", e.getKey(), c(s[0] / s[3]), c(s[1] / s[3]), c(s[2] / s[3]), (int) s[3], (int) s[4]);
        }
        System.exit(0);
    }

    /** Adds pixel sums {@code s} of a colour at tint {@code t}, the tint undone, to {@code number}'s total. */
    private static void add(Map<Integer, double[]> into, int number, double t, double[] s) {
        if (s[3] == 0) return;
        double[] a = into.computeIfAbsent(number, z -> new double[5]);
        for (int ch = 0; ch < 3; ch++) a[ch] += (s[ch] - 255 * (1 - t) * s[3]) / t;
        a[3] += s[3];
        a[4]++;
    }

    private static int c(double v) { return (int) Math.max(0, Math.min(255, Math.round(v))); }
}

package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;

import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Samples how Corel's previews show the file colours: for each distinct colour (model, values) over a sample of files,
 * the mean preview colour of the interior pixels of shapes filled or outlined with it ({@link PreviewColours}).  Used
 * to compare CMYK conversions with what Corel drew on screen; RGB colours (model 5) show how faithful the previews are
 * in the first place.
 * <p>
 * Output, one line per colour with at least 20 pixels: model, values (CMYK as percent; models 2 and 3), preview RGB
 * hex, pixels, files.
 * <p>
 * Args: [files, default 6000] [seed, default 11]
 */
public final class ColourSamples {
    public static void main(String[] args) throws Exception {
        int max = args.length > 0 ? Integer.parseInt(args[0]) : 6000;
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 11;
        Catalog cat = ToolSupport.catalog();
        Map<String, double[]> acc = new TreeMap<>();   // key -> r, g, b, pixels, files
        int n = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
            if (n++ >= max) break;
            byte[] d;
            List<int[]> table;
            try { d = cat.read(it); table = RawCmx.colourTable(RawCmx.unpack(d)); } catch (Exception e) { continue; }
            for (var e : PreviewColours.measure(d).entrySet()) {
                double[] s = e.getValue().inner;
                if (s[3] == 0 || e.getKey() >= table.size()) continue;
                String key = key(table.get(e.getKey()));
                if (key == null) continue;
                double[] a = acc.computeIfAbsent(key, z -> new double[5]);
                for (int i = 0; i < 4; i++) a[i] += s[i];
                a[4]++;
            }
        }
        for (var e : acc.entrySet()) {
            double[] a = e.getValue();
            if (a[3] < 20) continue;
            System.out.printf("%s %02x%02x%02x %d %d%n", e.getKey(), (int) Math.round(a[0] / a[3]), (int) Math.round(a[1] / a[3]),
                    (int) Math.round(a[2] / a[3]), (int) a[3], (int) a[4]);
        }
        System.exit(0);
    }

    /** "model v1 v2 ..." with CMYK as percent, or null for models not sampled. */
    private static String key(int[] c) {
        return switch (c[0]) {
            case 5 -> "5 " + c[2] + " " + c[3] + " " + c[4];
            case 2 -> "2 " + c[2] + " " + c[3] + " " + c[4] + " " + c[5];
            case 3 -> "2 " + Math.round(c[2] / 2.55) + " " + Math.round(c[3] / 2.55) + " " + Math.round(c[4] / 2.55) + " " + Math.round(c[5] / 2.55);
            default -> null;
        };
    }
}

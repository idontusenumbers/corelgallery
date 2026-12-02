package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Counts what a sample of CCX files contains: every instruction code (records and files using it, with examples of
 * codes the decoder skips), and the fields of every fountain fill header (type, screen, edge pad, centre offset, blend
 * mode, stop positions).  This is how the misread fountain header and the text/clipping records were found.
 * <p>
 * Args: [files to sample, default 20000] [random seed, default 11]
 */
public final class RecordCensus {
    /** Codes the decoder draws or deliberately ignores (page, layer, group); everything else is reported as skipped. */
    private static final Set<Integer> KNOWN = Set.of(-9, -10, -11, -12, -13, -14, -67);

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 20000;
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 11;
        Catalog cat = ToolSupport.catalog();
        Map<Integer, int[]> codes = new TreeMap<>();               // code -> {records, files}
        Map<Integer, List<String>> examples = new TreeMap<>();
        Map<String, Integer> fields = new TreeMap<>();
        int done = 0, unreadable = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
            if (done >= n) break;
            byte[] page;
            try { page = RawCmx.unpack(cat.read(it)); } catch (Exception e) { unreadable++; continue; }
            done++;
            Set<Integer> seen = new HashSet<>();
            RawCmx.walk(page, (code, d, p, end) -> {
                codes.computeIfAbsent(code, k -> new int[2])[0]++;
                seen.add(code);
            });
            for (int c : seen) {
                codes.get(c)[1]++;
                if (!KNOWN.contains(c)) {
                    List<String> ex = examples.computeIfAbsent(c, k -> new ArrayList<>());
                    if (ex.size() < 3) ex.add(ToolSupport.name(it));
                }
            }
            for (RawCmx.Fountain f : RawCmx.fountains(page)) {
                fields.merge("type " + f.type() + " (0 linear, 1 radial, 2 conical, 3 square)", 1, Integer::sum);
                fields.merge("screen " + f.screen(), 1, Integer::sum);
                fields.merge(f.pad() == 0 ? "edge pad 0" : "edge pad > 0", 1, Integer::sum);
                fields.merge(f.centreX() == 0 && f.centreY() == 0 ? "centre offset 0" : "centre offset != 0", 1, Integer::sum);
                fields.merge("blend mode " + f.mode(), 1, Integer::sum);
                fields.merge("steps " + f.steps(), 1, Integer::sum);
                StringBuilder pos = new StringBuilder("stops ").append(f.stopPos().length);
                if (f.stopPos().length <= 3) for (int p : f.stopPos()) pos.append(' ').append(p);
                fields.merge(pos.toString(), 1, Integer::sum);
            }
        }
        System.out.printf("%d files read (%d unreadable)%n%ncode: records / files   (examples of codes the decoder skips)%n", done, unreadable);
        codes.forEach((c, k) -> {
            if (k[1] < 2 && !KNOWN.contains(c)) return;   // one-off codes are almost always damaged records
            System.out.printf("  %6d: %8d / %6d   %s%n", c, k[0], k[1], examples.getOrDefault(c, List.of()));
        });
        System.out.println("\nfountain fill fields (count):");
        fields.entrySet().stream().sorted((a, b) -> b.getValue() - a.getValue()).limit(60)
                .forEach(e -> System.out.printf("  %7d  %s%n", e.getValue(), e.getKey()));
        System.exit(0);
    }
}

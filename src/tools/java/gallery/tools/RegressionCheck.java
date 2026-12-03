package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;
import gallery.export.Exporter;
import gallery.ui.ThumbnailCache;

import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.security.MessageDigest;
import java.util.ArrayList;
import java.util.HexFormat;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/**
 * Regression check: whether a change to the decoder, renderer or exporters altered any output.  {@code record} stores,
 * per file, a checksum of each output (the drawing rendered at 256 px, the thumbnail form at 128 px, and the SVG, PDF,
 * EPS and WMF exports); {@code check} works them out again and lists every file and output that changed.  Record
 * before a change, check after it: a change meant to alter nothing must report nothing, and one meant to alter
 * something shows exactly which files it touched.  The baseline is made from your discs, so it lives in the catalog
 * folder ({@code ~/.corelgallery/regression-baseline.tsv}), not in the repository.  Runs on every processor.
 * <p>
 * Args: record [files, or "all"; default 3000] [seed, default 21] | check.  Gradle: {@code ./gradlew regressionRecord}
 * (-Pfiles=all for every file), {@code ./gradlew regressionCheck}.  {@code check} exits with status 1 on any change.
 */
public final class RegressionCheck {
    private static final String[] OUTPUTS = {"render", "thumbnail", "svg", "pdf", "eps", "wmf"};
    private static final Exporter.Format[] FORMATS = {Exporter.Format.SVG, Exporter.Format.PDF, Exporter.Format.EPS, Exporter.Format.WMF};

    /** One thread's working state: decoder scratch and a temporary file for exports. */
    private record State(CcxDecoder.Scratch scratch, Path tmp) implements AutoCloseable {
        @Override public void close() throws Exception {
            scratch.close();
            Files.deleteIfExists(tmp);
        }
    }

    public static void main(String[] args) throws Exception {
        String mode = args.length > 0 ? args[0] : "check";
        Catalog cat = ToolSupport.catalog();
        Path baseline = cat.homeDir().resolve("regression-baseline.tsv");
        if (mode.equals("record")) {
            List<ClipartItem> items = ToolSupport.ccxSample(cat, args.length > 1 ? args[1] : "3000", args.length > 2 ? Long.parseLong(args[2]) : 21);
            String[] rows = new String[items.size()];
            int errors = ToolSupport.parallel(items, RegressionCheck::state, (st, it, i) -> rows[i] = ToolSupport.name(it) + "\t" + String.join("\t", sums(cat, it, st)));
            List<String> lines = new ArrayList<>();
            lines.add("# file\t" + String.join("\t", OUTPUTS));
            for (String r : rows) if (r != null) lines.add(r);
            Files.write(baseline, lines);
            System.out.printf("Recorded %,d files (%d errors) in %s%n", lines.size() - 1, errors, baseline);
            System.exit(errors == 0 ? 0 : 1);
        }
        if (!mode.equals("check")) throw new IllegalArgumentException("record or check, not " + mode);
        if (!Files.isRegularFile(baseline)) throw new IllegalStateException("No baseline: run regressionRecord first (" + baseline + ")");
        Map<String, String[]> expected = new LinkedHashMap<>();
        for (String line : Files.readAllLines(baseline))
            if (!line.startsWith("#")) {
                String[] f = line.split("\t");
                expected.put(f[0], java.util.Arrays.copyOfRange(f, 1, f.length));
            }
        Map<String, ClipartItem> byName = new java.util.HashMap<>();
        for (ClipartItem it : cat.search("", Catalog.Filter.VECTOR)) byName.put(ToolSupport.name(it), it);
        List<ClipartItem> items = new ArrayList<>();
        int missing = 0;
        for (String name : expected.keySet()) {
            ClipartItem it = byName.get(name);
            if (it == null) { System.out.println("MISSING " + name); missing++; } else items.add(it);
        }
        Map<String, List<String>> changed = new TreeMap<>();   // output -> files
        int errors = ToolSupport.parallel(items, RegressionCheck::state, (st, it, i) -> {
            String[] now = sums(cat, it, st), was = expected.get(ToolSupport.name(it));
            for (int k = 0; k < OUTPUTS.length; k++)
                if (k >= was.length || !now[k].equals(was[k]))
                    synchronized (changed) { changed.computeIfAbsent(OUTPUTS[k], z -> new ArrayList<>()).add(ToolSupport.name(it)); }
        });
        changed.forEach((output, files) -> {
            files.sort(null);
            System.out.printf("%s changed in %,d files:%n", output, files.size());
            for (String f : files.subList(0, Math.min(20, files.size()))) System.out.println("  " + f);
            if (files.size() > 20) System.out.printf("  ... and %,d more%n", files.size() - 20);
        });
        System.out.printf("Checked %,d files: %s%s%s%n", items.size(), changed.isEmpty() ? "no output changed" : changed.size() + " outputs changed",
                missing > 0 ? ", " + missing + " missing" : "", errors > 0 ? ", " + errors + " errors" : "");
        System.exit(changed.isEmpty() && missing == 0 && errors == 0 ? 0 : 1);
    }

    private static State state() {
        try {
            return new State(new CcxDecoder.Scratch(true), Files.createTempFile("regression", ".out"));
        } catch (java.io.IOException e) {
            throw new java.io.UncheckedIOException(e);
        }
    }

    /** The checksums of each output for one file, in {@link #OUTPUTS} order ("error: ..." where one fails). */
    private static String[] sums(Catalog cat, ClipartItem it, State st) throws Exception {
        String[] out = new String[OUTPUTS.length];
        byte[] d = cat.read(it);
        VectorDrawing v;
        try {
            v = CcxDecoder.decode(d);
        } catch (Exception e) {
            java.util.Arrays.fill(out, "undecodable");
            return out;
        }
        out[0] = sum(ThumbnailCache.render(v, 256));
        try {
            var c = CcxDecoder.decodeCompact(d, d.length, st.scratch());
            out[1] = sum(ThumbnailCache.render(c, 128));
            c.recycle();
        } catch (Exception e) {
            out[1] = "error: " + e;
        }
        for (int k = 0; k < FORMATS.length; k++) {
            try {
                Exporter.export(v, FORMATS[k], st.tmp(), FORMATS[k].defaultSize());
                out[2 + k] = sum(Files.readAllBytes(st.tmp()));
            } catch (Exception e) {
                out[2 + k] = "error: " + e.getClass().getSimpleName();
            }
        }
        return out;
    }

    private static String sum(BufferedImage img) throws Exception {
        int[] px = img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth());
        java.nio.ByteBuffer b = java.nio.ByteBuffer.allocate(4 * px.length);
        b.asIntBuffer().put(px);
        return sum(b.array());
    }

    private static String sum(byte[] data) throws Exception {
        return HexFormat.of().formatHex(MessageDigest.getInstance("SHA-256").digest(data), 0, 12);
    }
}

package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/**
 * Flags files that may draw wrongly: compares each CCX file's own preview (the 96 px bitmap CorelDRAW stored in it
 * when it was saved) with our render of it, framed as Corel framed its previews.  Two scores per file:
 * <ul>
 * <li><b>shape</b>: of the pixels with ink (not near white) in either image, the share with no ink at or next to the same
 *     place in the other (a pixel's slack, so Corel's hard one-pixel lines match our smooth ones): extra,
 *     missing or misplaced shapes (BORD10_'s mitred spikes, a fill drawn where there is none);</li>
 * <li><b>colour</b>: the mean difference per channel (0-255) over all pixels, after a 3x3 blur that evens out the previews'
 *     dithering: wrong fills and gradients.</li>
 * </ul>
 * Many previews are themselves wrong (stale, palette-shifted, objects drawn as solid navy), so a high score means "look
 * at this", not "this is broken".  Differences already looked at are listed in {@code preview-differences.tsv} (beside
 * this class: a file or folder, matched as part of "disc:path", and why); line art (the "line art" or "black and
 * white" style keyword: Corel's previews drop thin lines, colouring pages keep only their outline) is set aside too,
 * and so are sparse drawings (under a quarter of the pixels inked) whose preview has under 70% of our ink: thin
 * coloured lines the preview dropped.  Missing shapes on our side would give the preview more ink, not less.  Also
 * previews drawn as navy silhouettes (over a tenth of the pixels navy where ours are light): a known fault of
 * Corel's previews.  Both are marked in the output and left off the sheet, so new
 * problems come first.  Writes every file's scores, unexplained and worst shape first, to
 * {@code ~/.corelgallery/preview-check.tsv} and a contact sheet of the worst unexplained (Corel's preview left, ours
 * right) to {@code preview-check.png} beside it.  Runs on every processor; always exits 0 (a list to look through, not a test).
 * <p>
 * Args: [files, or "all"; default all] [files on the sheet, default 60] [seed, default 5].
 * Gradle: {@code ./gradlew previewCheckAll}.
 */
public final class PreviewCheck {
    private static final int SIZE = 96, INK = 12;

    /** {@code known}: why the preview differs, when that is already known (else null). */
    private record Score(ClipartItem item, double shape, double colour, String known) {}

    public static void main(String[] args) throws Exception {
        Catalog cat = ToolSupport.catalog();
        cat.computePictureKeywords((phase, done, total) -> {});   // for the "line art" style keyword (cached)
        List<String[]> differences = gallery.Tsv.rows(PreviewCheck.class, "preview-differences.tsv");
        List<ClipartItem> items = ToolSupport.ccxSample(cat, args.length > 0 ? args[0] : "all", args.length > 2 ? Long.parseLong(args[2]) : 5);
        int sheetFiles = args.length > 1 ? Integer.parseInt(args[1]) : 60;
        Score[] scores = new Score[items.size()];
        java.util.concurrent.atomic.AtomicInteger undecodable = new java.util.concurrent.atomic.AtomicInteger();
        int errors = ToolSupport.parallel(items, () -> null, (st, it, i) -> {
            byte[] d = cat.read(it);
            BufferedImage preview;
            gallery.drawing.VectorDrawing v;
            try {
                preview = CcxDecoder.preview(d);
                v = CcxDecoder.decode(d);
            } catch (java.io.IOException e) {
                undecodable.incrementAndGet();
                return;
            }
            if (preview == null || preview.getWidth() != SIZE || preview.getHeight() != SIZE) return;
            scores[i] = score(it, preview, ToolSupport.previewFrame(v, SIZE, SIZE), known(cat, it, differences));
        });
        List<Score> ranked = new ArrayList<>();
        for (Score s : scores) if (s != null) ranked.add(s);
        ranked.sort(Comparator.comparing((Score s) -> s.known() != null).thenComparing(Comparator.comparingDouble(Score::shape).reversed()));
        List<Score> unexplained = ranked.stream().filter(s -> s.known() == null).toList();

        Path dir = cat.homeDir();
        List<String> lines = new ArrayList<>();
        lines.add("# shape (share of inked pixels inked in one image only)\tcolour (mean difference 0-255)\tfile\tknown difference");
        for (Score s : ranked)
            lines.add(String.format("%.3f\t%.1f\t%s\t%s", s.shape(), s.colour(), ToolSupport.name(s.item()), s.known() == null ? "" : s.known()));
        Files.write(dir.resolve("preview-check.tsv"), lines);
        sheet(cat, unexplained.subList(0, Math.min(sheetFiles, unexplained.size())), dir.resolve("preview-check.png"));

        int[] bands = new int[5];   // shape < 0.1, < 0.2, < 0.3, < 0.5, more
        for (Score s : unexplained) bands[s.shape() < 0.1 ? 0 : s.shape() < 0.2 ? 1 : s.shape() < 0.3 ? 2 : s.shape() < 0.5 ? 3 : 4]++;
        System.out.printf("%,d files compared (%,d undecodable, %,d without a usable preview, %d errors)%n", ranked.size(), undecodable.get(),
                items.size() - ranked.size() - undecodable.get() - errors, errors);
        System.out.printf("%,d with a known difference (%,d line art); the rest:%n", ranked.size() - unexplained.size(),
                ranked.stream().filter(s -> "line art".equals(s.known())).count());
        System.out.printf("shape differences: under 0.1 %,d, 0.1-0.2 %,d, 0.2-0.3 %,d, 0.3-0.5 %,d, over 0.5 %,d%n", bands[0], bands[1], bands[2], bands[3], bands[4]);
        System.out.println("worst shape, unexplained:");
        for (Score s : unexplained.subList(0, Math.min(15, unexplained.size())))
            System.out.printf("  %.3f  %5.1f  %s%n", s.shape(), s.colour(), ToolSupport.name(s.item()));
        System.out.println("Every file: " + dir.resolve("preview-check.tsv") + "; sheet of the worst " + Math.min(sheetFiles, unexplained.size())
                + ": " + dir.resolve("preview-check.png"));
        System.exit(0);   // a report, not a pass/fail check
    }

    /** Why {@code it}'s preview differs, if known: its preview-differences.tsv entry, or line art. */
    private static String known(Catalog cat, ClipartItem it, List<String[]> differences) {
        String name = ToolSupport.name(it);
        for (String[] d : differences) if (name.contains(d[0])) return d.length > 1 ? d[1] : "listed";
        List<String> style = cat.pictureKeywordsOf(it).get(Catalog.KeywordSource.STYLE);
        return style != null && (style.contains("line art") || style.contains("black and white")) ? "line art" : null;
    }

    private static Score score(ClipartItem it, BufferedImage preview, BufferedImage ours, String known) {
        double[] p = ToolSupport.blur(preview), o = ToolSupport.blur(ours);
        double colour = 0;
        for (int i = 0; i < p.length; i++) colour += Math.abs(p[i] - o[i]);
        boolean[] inkP = ink(preview), inkO = ink(ours);
        int inked = 0, unmatched = 0, onlyP = 0, onlyO = 0;
        for (int y = 0; y < SIZE; y++)
            for (int x = 0; x < SIZE; x++) {
                int i = y * SIZE + x;
                if (inkP[i]) onlyP++;
                if (inkO[i]) onlyO++;
                if (!inkP[i] && !inkO[i]) continue;
                inked++;
                if (inkP[i] && !near(inkO, x, y) || inkO[i] && !near(inkP, x, y)) unmatched++;
            }
        // a sparse drawing whose preview has clearly less ink: thin lines the preview dropped (were we missing shapes,
        // the preview would have more)
        if (known == null && onlyO < 0.25 * SIZE * SIZE && onlyP < 0.7 * onlyO) known = "thin lines the preview dropped";
        if (known == null && navyOverLight(preview, ours) > 0.1) known = "navy-silhouette preview";
        return new Score(it, inked == 0 ? 0 : unmatched / (double) inked, colour / p.length, known);
    }

    /**
     * The share of pixels where the preview is Corel's navy (the dark blue broken previews draw whole shapes in) and
     * our render is light: a shape the preview drew as a silhouette.
     */
    private static double navyOverLight(BufferedImage preview, BufferedImage ours) {
        int n = 0;
        for (int y = 0; y < SIZE; y++)
            for (int x = 0; x < SIZE; x++) {
                int p = preview.getRGB(x, y), o = ours.getRGB(x, y);
                boolean navy = (p >> 16 & 255) < 40 && (p >> 8 & 255) < 40 && (p & 255) >= 40 && (p & 255) < 150;
                if (navy && ((o >> 16 & 255) + (o >> 8 & 255) + (o & 255)) > 3 * 128) n++;
            }
        return n / (double) (SIZE * SIZE);
    }

    /** Pixels not near white (any channel more than {@value #INK} below 255). */
    private static boolean[] ink(BufferedImage im) {
        boolean[] out = new boolean[SIZE * SIZE];
        for (int y = 0; y < SIZE; y++)
            for (int x = 0; x < SIZE; x++) {
                int rgb = im.getRGB(x, y);
                out[y * SIZE + x] = Math.min((rgb >> 16) & 255, Math.min((rgb >> 8) & 255, rgb & 255)) < 255 - INK;
            }
        return out;
    }

    /** Whether {@code mask} has ink at (x, y) or a pixel next to it: lines a pixel apart still match. */
    private static boolean near(boolean[] mask, int x, int y) {
        for (int j = Math.max(0, y - 1); j <= Math.min(SIZE - 1, y + 1); j++)
            for (int i = Math.max(0, x - 1); i <= Math.min(SIZE - 1, x + 1); i++) if (mask[j * SIZE + i]) return true;
        return false;
    }

    /** Corel's preview beside ours at 2x, four pairs a row, each labelled with its scores and file name. */
    private static void sheet(Catalog cat, List<Score> worst, Path out) throws Exception {
        int cols = 4, cell = 2 * SIZE, w = 2 * cell + 12, h = cell + 18, rows = Math.max(1, (worst.size() + cols - 1) / cols);
        BufferedImage sheet = new BufferedImage(cols * w, rows * h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setColor(Color.GRAY);
        g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
        g.setFont(g.getFont().deriveFont(10f));
        for (int k = 0; k < worst.size(); k++) {
            Score s = worst.get(k);
            byte[] d = cat.read(s.item());
            int x = (k % cols) * w, y = (k / cols) * h;
            g.drawImage(CcxDecoder.preview(d), x, y, cell, cell, null);
            g.drawImage(ToolSupport.previewFrame(CcxDecoder.decode(d), SIZE, SIZE), x + cell, y, cell, cell, null);
            g.setColor(Color.WHITE);
            g.drawString(String.format("%.2f %.0f %s", s.shape(), s.colour(), s.item().sourceName().replace(".iso", "") + ":" + s.item().baseName()), x + 2, y + cell + 13);
        }
        g.dispose();
        ImageIO.write(sheet, "png", out.toFile());
    }
}

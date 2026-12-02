package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.Map;
import java.util.TreeMap;

/**
 * Scores the decoder's gradients against the previews Corel embedded in each file: the mean absolute error (0-255 per
 * channel, after a 3x3 blur) over pixels well inside gradient-filled shapes.  Only files whose preview matches our
 * render elsewhere (below the trust limit) count, since many previews are broken.  Lower is better; run it before and
 * after a change to the gradient code.  Reference figures (2026-12-02, 2,500 files, limit 12): 30.1 before the fountain
 * header fix, 29.2 after.
 * <p>
 * Args: [files with gradients to look at, default 2500] [trust limit, default 12] [seed, default 23]
 */
public final class PreviewScore {
    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 2500;
        double limit = args.length > 1 ? Double.parseDouble(args[1]) : 12;
        long seed = args.length > 2 ? Long.parseLong(args[2]) : 23;
        Catalog cat = ToolSupport.catalog();
        Map<String, double[]> byKind = new TreeMap<>();   // kinds present -> {sum, count}
        int seen = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
            if (seen >= n) break;
            byte[] d = cat.read(it);
            VectorDrawing v;
            BufferedImage pv;
            try { v = CcxDecoder.decode(d); pv = CcxDecoder.preview(d); } catch (Exception e) { continue; }
            if (v.items().stream().noneMatch(x -> x.fill().isGradient())) continue;
            seen++;
            double[] s = score(v, pv);
            if (s == null || s[1] > limit) continue;
            String kinds = v.items().stream().filter(x -> x.fill().isGradient()).map(x -> x.fill().kind().name().toLowerCase())
                    .distinct().sorted().reduce((a, b) -> a + "+" + b).orElse("");
            for (String k : new String[]{"all", kinds}) {
                double[] acc = byKind.computeIfAbsent(k, x -> new double[2]);
                acc[0] += s[0];
                acc[1]++;
            }
        }
        System.out.printf("%d files with gradients looked at; scored where the preview is trustworthy (error elsewhere <= %.0f)%n", seen, limit);
        byKind.forEach((k, a) -> System.out.printf("  %-24s %6.2f  (%d files)%n", k, a[0] / a[1], (int) a[1]));
        System.exit(0);
    }

    /** {mean error on gradient pixels, mean error elsewhere}, or null if too few gradient pixels. */
    static double[] score(VectorDrawing v, BufferedImage preview) {
        boolean[] in = gradientPixels(v, preview.getWidth(), preview.getHeight());
        double[] p = ToolSupport.blur(preview), r = ToolSupport.blur(ToolSupport.previewFrame(v, preview.getWidth(), preview.getHeight()));
        double gs = 0, os = 0;
        int gn = 0, on = 0;
        for (int i = 0; i < in.length; i++) {
            double e = 0;
            for (int c = 0; c < 3; c++) e += Math.abs(r[3 * i + c] - p[3 * i + c]);
            if (in[i]) { gs += e; gn += 3; } else { os += e; on += 3; }
        }
        return gn < 120 ? null : new double[]{gs / gn, os / Math.max(1, on)};
    }

    /** Pixels whose whole 3x3 neighbourhood shows a gradient fill (not covered by later shapes or outlines). */
    static boolean[] gradientPixels(VectorDrawing v, int w, int h) {
        BufferedImage m = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = m.createGraphics();
        Rectangle2D b = v.bounds();
        double s = Math.min(w / b.getWidth(), h / b.getHeight());
        g.translate(w / 2.0, h / 2.0);
        g.scale(s, s);
        g.translate(-b.getCenterX(), -b.getCenterY());
        for (VectorDrawing.Item it : v.items()) {
            BasicStroke pen = it.pen() == null ? null : new BasicStroke((float) Math.max(it.pen().width(), 0.8 / s));
            if (pen != null && it.pen().behind()) { g.setColor(Color.BLACK); g.setStroke(pen); g.draw(it.path()); }
            if (it.fill().kind() != VectorDrawing.Fill.Kind.NONE) {
                g.setColor(it.fill().isGradient() ? Color.WHITE : Color.BLACK);
                g.fill(it.path());
            }
            if (pen != null && !it.pen().behind()) { g.setColor(Color.BLACK); g.setStroke(pen); g.draw(it.path()); }
        }
        g.dispose();
        boolean[] in = new boolean[w * h];
        for (int y = 1; y < h - 1; y++)
            for (int x = 1; x < w - 1; x++) {
                boolean all = true;
                for (int j = -1; j <= 1 && all; j++)
                    for (int i = -1; i <= 1; i++) if ((m.getRGB(x + i, y + j) & 0xFFFFFF) == 0) { all = false; break; }
                in[y * w + x] = all;
            }
        return in;
    }
}

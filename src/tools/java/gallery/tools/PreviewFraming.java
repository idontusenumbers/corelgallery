package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.Map;
import java.util.TreeMap;

/**
 * Works out how Corel framed the 96x96 previews: renders gradient-free drawings at a range of scales and offsets and
 * reports which matches the previews best.  (Result: the drawing fitted to the preview and centred, no margin, as
 * {@link ToolSupport#previewFrame} draws it.)
 * <p>
 * Args: [files, default 150] [seed, default 3]
 */
public final class PreviewFraming {
    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 150;
        long seed = args.length > 1 ? Long.parseLong(args[1]) : 3;
        Catalog cat = ToolSupport.catalog();
        Map<String, Double> score = new TreeMap<>();
        int k = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
            if (k >= n) break;
            byte[] d = cat.read(it);
            VectorDrawing v;
            BufferedImage pv;
            try { v = CcxDecoder.decode(d); pv = CcxDecoder.preview(d); } catch (Exception e) { continue; }
            if (v.items().stream().anyMatch(x -> x.fill().isGradient())) continue;
            double[] p = ToolSupport.blur(pv);
            for (int fi = 0; fi <= 10; fi++)
                for (int dx = -3; dx <= 3; dx++)
                    for (int dy = -3; dy <= 3; dy++) {
                        double f = 0.80 + 0.025 * fi;
                        double[] r = ToolSupport.blur(render(v, pv.getWidth(), pv.getHeight(), f, dx, dy));
                        double s = 0;
                        for (int i = 0; i < r.length; i++) s += Math.abs(r[i] - p[i]);
                        score.merge(String.format("scale %.3f, offset %+d,%+d px", f, dx, dy), s / r.length, Double::sum);
                    }
            k++;
        }
        int files = k;
        System.out.println(files + " gradient-free files; best framings (mean error):");
        score.entrySet().stream().sorted(Map.Entry.comparingByValue()).limit(6)
                .forEach(e -> System.out.printf("  %-32s %.2f%n", e.getKey(), e.getValue() / files));
        System.exit(0);
    }

    private static BufferedImage render(VectorDrawing v, int w, int h, double f, int dx, int dy) {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Rectangle2D b = v.bounds();
        double s = Math.min(w / b.getWidth(), h / b.getHeight()) * f;
        g.translate(w / 2.0 + dx, h / 2.0 + dy);
        g.scale(s, s);
        g.translate(-b.getCenterX(), -b.getCenterY());
        v.draw(g);
        g.dispose();
        return im;
    }
}

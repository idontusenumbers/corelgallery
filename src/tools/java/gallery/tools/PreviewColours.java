package gallery.tools;

import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.HashMap;
import java.util.Map;

/**
 * How Corel drew each colour of one file, read from the preview embedded in it.  The drawing is decoded with
 * {@link CcxDecoder#setColourProbe} on, so every colour carries its colour-table index, and rendered as an ID map (no
 * anti-aliasing) at the preview's size and framing: each solid, opaque fill and each solid outline at least 2.5 px wide
 * gets its own ID; gradients, patterns, pictures and thin outlines are drawn over in a blocking colour.  The preview's
 * pixels under each ID are summed per colour-table index, separately for interior pixels (the 3x3 neighbourhood has
 * the same ID) and edge pixels.  Dithering in the previews averages out over many pixels.
 */
final class PreviewColours {
    private PreviewColours() {}

    /** Sums for one colour: r, g, b, pixels. */
    static final class Sum {
        final double[] inner = new double[4], edge = new double[4];
    }

    /** Colour-table index (0-based) -> preview pixel sums, or an empty map if the file cannot be read. */
    static Map<Integer, Sum> measure(byte[] ccx) {
        Map<Integer, Sum> out = new HashMap<>();
        VectorDrawing v;
        BufferedImage pv;
        CcxDecoder.setColourProbe(true);
        try {
            v = CcxDecoder.decode(ccx);
            pv = CcxDecoder.preview(ccx);
        } catch (Exception e) {
            return out;
        } finally {
            CcxDecoder.setColourProbe(false);
        }
        if (pv == null) return out;
        int w = pv.getWidth(), h = pv.getHeight();
        BufferedImage id = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = id.createGraphics();
        g.setColor(Color.BLACK);
        g.fillRect(0, 0, w, h);
        Rectangle2D b = v.bounds();
        double sc = Math.min(w / b.getWidth(), h / b.getHeight());   // framed as ToolSupport.previewFrame
        g.translate(w / 2.0, h / 2.0);
        g.scale(sc, sc);
        g.translate(-b.getCenterX(), -b.getCenterY());
        Map<Integer, Integer> index = new HashMap<>();   // ID colour -> colour-table index
        int[] next = {0};
        draw(g, v, sc, index, next);
        g.dispose();
        for (int y = 1; y < h - 1; y++)
            for (int x = 1; x < w - 1; x++) {
                int k = id.getRGB(x, y) & 0xFFFFFF;
                Integer ci = index.get(k);
                if (ci == null) continue;
                boolean in = true;
                for (int dy = -1; dy <= 1 && in; dy++)
                    for (int dx = -1; dx <= 1; dx++)
                        if ((id.getRGB(x + dx, y + dy) & 0xFFFFFF) != k) { in = false; break; }
                int p = pv.getRGB(x, y);
                double[] s = in ? out.computeIfAbsent(ci, z -> new Sum()).inner : out.computeIfAbsent(ci, z -> new Sum()).edge;
                s[0] += p >> 16 & 255;
                s[1] += p >> 8 & 255;
                s[2] += p & 255;
                s[3]++;
            }
        return out;
    }

    private static boolean marked(int rgb) { return (rgb & CcxDecoder.COLOUR_PROBE) != 0; }

    private static void draw(Graphics2D g, VectorDrawing v, double sc, Map<Integer, Integer> index, int[] next) {
        for (VectorDrawing.Item x : v.items()) {
            if (x.clip() != null) {   // PowerClip contents: not measured, drawn as blocking
                g.setColor(Color.WHITE);
                g.fill(x.clip().path());
                continue;
            }
            if (x.path() == null) {
                if (x.picture() != null) { g.setColor(Color.WHITE); g.fill(x.picture().bounds()); }
                continue;
            }
            VectorDrawing.Fill f = x.fill();
            VectorDrawing.Pen pen = x.pen();
            int penId = 0xFFFFFF;
            if (pen != null && marked(pen.rgb()) && pen.width() * sc >= 2.5 && pen.dash() == null && !pen.calligraphic()) {
                penId = ++next[0];
                index.put(penId, pen.rgb() & 0xFFFFF);
            }
            if (pen != null && pen.behind()) stroke(g, x, penId, sc);
            if (f.kind() != VectorDrawing.Fill.Kind.NONE) {
                int fillId = 0xFFFFFF;
                if (f.kind() == VectorDrawing.Fill.Kind.SOLID && f.opacity() >= 1 && marked(f.rgb())) {
                    fillId = ++next[0];
                    index.put(fillId, f.rgb() & 0xFFFFF);
                }
                g.setColor(new Color(fillId));
                g.fill(x.path());
            }
            if (pen != null && !pen.behind()) stroke(g, x, penId, sc);
        }
    }

    private static void stroke(Graphics2D g, VectorDrawing.Item x, int idColour, double sc) {
        g.setColor(new Color(idColour));
        g.setStroke(new BasicStroke((float) Math.max(x.pen().width(), 1 / sc)));
        g.draw(x.path());
    }
}

package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.Paint;
import java.awt.PaintContext;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Transparency;
import java.awt.geom.AffineTransform;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;

/**
 * Tests rules for drawing fountain fills against Corel's own previews: every gradient is drawn per pixel from its raw
 * header under each rule, and scored like {@link PreviewScore}.  This settled the rules the decoder now uses (libcdr's
 * header reading, pad on both ends, offset centre, farthest-corner radius, mirrored conical without pad); see STATUS.md
 * for the figures.  To test a new idea, add a dimension to {@link Rule} and a line to {@link #RULES}.
 * <p>
 * Args: [files, default 1500] [trust limit, default 12] [only files with this fountain type (0-3), default all]
 * [seed, default 17]
 */
public final class GradientHypotheses {
    /**
     * One way of drawing fountain fills.
     * typeWord: "libcdr" (first header word: 0 linear, 1 radial, 2 conical, 3 square) or "old" (the decoder before
     * 2026-12-02: the second and third words as one number, radial when 2 or 4, else linear);
     * pad: "none", "both" ends, "start", "end";  centre: "middle" or "offset";  radius: "halfDiagonal" or "farCorner";
     * conical: "linear", "mirror" (last colour along the angle), "mirrorReversed", "ccw", "cw";  conicalPad: apply the
     * edge pad to conical fills.
     */
    record Rule(String typeWord, String pad, String centre, String radius, String conical, boolean conicalPad) {
        Rule with(String key, String value) {
            return new Rule(key.equals("typeWord") ? value : typeWord, key.equals("pad") ? value : pad,
                    key.equals("centre") ? value : centre, key.equals("radius") ? value : radius,
                    key.equals("conical") ? value : conical, key.equals("conicalPad") ? Boolean.parseBoolean(value) : conicalPad);
        }
    }

    static final Rule OLD = new Rule("old", "none", "middle", "halfDiagonal", "linear", false);
    static final Rule CURRENT = new Rule("libcdr", "both", "offset", "farCorner", "mirror", false);
    static final Map<String, Rule> RULES = new LinkedHashMap<>();
    static {
        RULES.put("old decoder", OLD);
        RULES.put("current decoder", CURRENT);
        RULES.put("  pad none", CURRENT.with("pad", "none"));
        RULES.put("  pad start", CURRENT.with("pad", "start"));
        RULES.put("  pad end", CURRENT.with("pad", "end"));
        RULES.put("  centre middle", CURRENT.with("centre", "middle"));
        RULES.put("  radius halfDiagonal", CURRENT.with("radius", "halfDiagonal"));
        RULES.put("  conical linear", CURRENT.with("conical", "linear"));
        RULES.put("  conical mirrorReversed", CURRENT.with("conical", "mirrorReversed"));
        RULES.put("  conical ccw", CURRENT.with("conical", "ccw"));
        RULES.put("  conical cw", CURRENT.with("conical", "cw"));
        RULES.put("  conical with pad", CURRENT.with("conicalPad", "true"));
    }

    private record Case(VectorDrawing v, List<RawCmx.Fountain> fs, double[] preview, boolean[] mask, String groups) {}

    public static void main(String[] args) throws Exception {
        int n = args.length > 0 ? Integer.parseInt(args[0]) : 1500;
        double limit = args.length > 1 ? Double.parseDouble(args[1]) : 12;
        Integer only = args.length > 2 && !args[2].equals("all") ? Integer.valueOf(args[2]) : null;
        long seed = args.length > 3 ? Long.parseLong(args[3]) : 17;
        Catalog cat = ToolSupport.catalog();
        List<Case> cases = new ArrayList<>();
        int looked = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
            if (looked >= n) break;
            byte[] d = cat.read(it);
            List<RawCmx.Fountain> fs;
            VectorDrawing v;
            BufferedImage pv;
            try { fs = RawCmx.fountains(RawCmx.unpack(d)); v = CcxDecoder.decode(d); pv = CcxDecoder.preview(d); } catch (Exception e) { continue; }
            if (fs.isEmpty() || only != null && fs.stream().noneMatch(f -> f.type() == only)) continue;
            if (v.items().stream().filter(x -> x.fill().isGradient()).count() != fs.size()) continue;   // can't pair them up
            looked++;
            double[] s = PreviewScore.score(v, pv);
            if (s == null || s[1] > limit) continue;
            StringBuilder g = new StringBuilder(" all ");
            String[] names = {"linear", "radial", "conical", "square"};
            for (RawCmx.Fountain f : fs) {
                if (f.type() < 4 && g.indexOf(" " + names[f.type()] + " ") < 0) g.append(names[f.type()]).append(' ');
                if (f.pad() > 0 && g.indexOf(" pad ") < 0) g.append("pad ");
                if ((f.centreX() != 0 || f.centreY() != 0) && f.type() != 0 && g.indexOf(" offset ") < 0) g.append("offset ");
            }
            cases.add(new Case(v, fs, ToolSupport.blur(pv), PreviewScore.gradientPixels(v, pv.getWidth(), pv.getHeight()), g.toString()));
        }
        String[] groups = {"all", "linear", "radial", "conical", "pad", "offset"};
        System.out.printf("%d files looked at, %d with trustworthy previews. Mean error on gradient pixels (files):%n%-26s", looked, cases.size(), "");
        for (String g : groups) System.out.printf("%16s", g);
        System.out.println();
        for (Map.Entry<String, Rule> e : RULES.entrySet()) {
            double[] sum = new double[groups.length];
            int[] cnt = new int[groups.length];
            for (Case c : cases) {
                double[] r = ToolSupport.blur(render(c, e.getValue(), 96, 96));
                double s = 0;
                int k = 0;
                for (int i = 0; i < c.mask.length; i++) if (c.mask[i]) { for (int ch = 0; ch < 3; ch++) s += Math.abs(r[3 * i + ch] - c.preview[3 * i + ch]); k += 3; }
                for (int g = 0; g < groups.length; g++) if (c.groups.contains(" " + groups[g] + " ")) { sum[g] += s / k; cnt[g]++; }
            }
            System.out.printf("%-26s", e.getKey());
            for (int g = 0; g < groups.length; g++) System.out.printf("%10.2f(%4d)", cnt[g] == 0 ? 0 : sum[g] / cnt[g], cnt[g]);
            System.out.println();
        }
        System.exit(0);
    }

    /** The drawing with each gradient painted per pixel under {@code rule}; everything else as the app draws it. */
    private static BufferedImage render(Case c, Rule rule, int w, int h) {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Rectangle2D b = c.v.bounds();
        double s = Math.min(w / b.getWidth(), h / b.getHeight());
        g.translate(w / 2.0, h / 2.0);
        g.scale(s, s);
        g.translate(-b.getCenterX(), -b.getCenterY());
        int gi = 0;
        for (VectorDrawing.Item it : c.v.items()) {
            VectorDrawing.Fill f = it.fill();
            BasicStroke pen = it.pen() == null ? null : new BasicStroke((float) Math.max(it.pen().width(), 0.8 / s), BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND);
            if (pen != null && it.pen().behind()) { g.setColor(new Color(it.pen().rgb())); g.setStroke(pen); g.draw(it.path()); }
            if (f.kind() != VectorDrawing.Fill.Kind.NONE) {
                if (f.isGradient()) {
                    RawCmx.Fountain raw = c.fs.get(gi++);
                    List<VectorDrawing.Stop> st = VectorDrawing.normalizedStops(f);
                    Rectangle2D pb = it.path().getBounds2D();
                    g.setPaint(new PixelPaint((x, y) -> VectorDrawing.colourAt(st, pos(raw, rule, pb, x, y))));
                } else g.setColor(new Color(f.rgb()));
                g.fill(it.path());
            }
            if (pen != null && !it.pen().behind()) { g.setColor(new Color(it.pen().rgb())); g.setStroke(pen); g.draw(it.path()); }
        }
        g.dispose();
        return im;
    }

    /** Blend position (0 = first stop, 1 = last) at model point (x, y; y down) of a fill over box {@code b}. */
    static double pos(RawCmx.Fountain f, Rule r, Rectangle2D b, double x, double y) {
        int type = r.typeWord.equals("libcdr") ? f.type()
                : ((f.screen() | f.pad() << 16) == 2 || (f.screen() | f.pad() << 16) == 4 ? 1 : 0);
        double p = r.pad.equals("none") ? 0 : f.pad() / 100.0;
        boolean off = r.centre.equals("offset");
        double cx = b.getMinX() + (off ? 0.5 + f.centreX() / 100.0 : 0.5) * b.getWidth();
        double cy = b.getMinY() + (off ? 0.5 - f.centreY() / 100.0 : 0.5) * b.getHeight();
        if (type == 1 || type == 3) {   // radial (square drawn as radial)
            double R = r.radius.equals("farCorner")
                    ? Math.hypot(Math.max(cx - b.getMinX(), b.getMaxX() - cx), Math.max(cy - b.getMinY(), b.getMaxY() - cy))
                    : Math.hypot(b.getWidth(), b.getHeight()) / 2;
            R = Math.max(1e-9, R * (1 - 2 * p));
            return 1 - Math.hypot(x - cx, y - cy) / R;
        }
        if (type == 2 && !r.conical.equals("linear")) {
            double deg = Math.toDegrees(Math.atan2(-(y - cy), x - cx));
            double dlt = ((deg - f.angle()) % 360 + 540) % 360 - 180;   // -180..180 from the angle
            double t = switch (r.conical) {
                case "mirror" -> 1 - Math.abs(dlt) / 180;
                case "mirrorReversed" -> Math.abs(dlt) / 180;
                case "ccw" -> (dlt + 360) % 360 / 360;
                default -> (360 - (dlt + 360) % 360) / 360;   // cw
            };
            return r.conicalPad ? (t - p) / Math.max(1e-9, 1 - 2 * p) : t;
        }
        // linear: along the angle, over the box's extent in that direction
        double a = Math.toRadians(f.angle()), dx = Math.cos(a), dy = -Math.sin(a);
        double half = (Math.abs(b.getWidth() * dx) + Math.abs(b.getHeight() * dy)) / 2;
        double t = ((x - b.getCenterX()) * dx + (y - b.getCenterY()) * dy) / (2 * Math.max(half, 1e-9)) + 0.5;
        return switch (r.pad) {
            case "both" -> (t - p) / Math.max(1e-9, 1 - 2 * p);
            case "start" -> (t - p) / Math.max(1e-9, 1 - p);
            case "end" -> t / Math.max(1e-9, 1 - p);
            default -> t;
        };
    }

    interface ColourAt { int at(double x, double y); }

    /** A Paint computed per pixel from a function of user-space coordinates. */
    private record PixelPaint(ColourAt fn) implements Paint {
        @Override public int getTransparency() { return Transparency.OPAQUE; }
        @Override public PaintContext createContext(ColorModel cm, Rectangle r, Rectangle2D ub, AffineTransform xf, RenderingHints hints) {
            AffineTransform inv;
            try { inv = xf.createInverse(); } catch (Exception e) { inv = new AffineTransform(); }
            AffineTransform toUser = inv;
            return new PaintContext() {
                @Override public void dispose() {}
                @Override public ColorModel getColorModel() { return ColorModel.getRGBdefault(); }
                @Override public Raster getRaster(int x0, int y0, int w, int h) {
                    WritableRaster wr = getColorModel().createCompatibleWritableRaster(w, h);
                    int[] px = new int[w * h];
                    Point2D.Double p = new Point2D.Double();
                    for (int y = 0; y < h; y++)
                        for (int x = 0; x < w; x++) {
                            p.setLocation(x0 + x + 0.5, y0 + y + 0.5);
                            toUser.transform(p, p);
                            px[y * w + x] = 0xFF000000 | fn.at(p.x, p.y);
                        }
                    wr.setDataElements(0, 0, w, h, px);
                    return wr;
                }
            };
        }
    }
}

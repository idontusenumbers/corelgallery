package gallery.export;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.catalog.DrawingLoader;
import gallery.drawing.Drawing;
import gallery.drawing.VectorDrawing;

import javax.imageio.ImageIO;
import java.awt.BasicStroke;
import java.awt.Graphics2D;
import java.awt.geom.AffineTransform;
import java.awt.geom.PathIterator;
import java.awt.geom.Path2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.zip.DeflaterOutputStream;

/**
 * Writes a {@link Drawing} out as SVG, PDF, EPS, Adobe Illustrator (all true vector: curves and gradients kept), WMF
 * (vector; curves flattened and gradients banded, as the format requires), PNG, or copies the original disc file.
 */
public final class Exporter {
    private Exporter() {}

    public enum Format {
        SVG("SVG", "svg", true),
        PDF("PDF", "pdf", true),
        EPS("EPS", "eps", true),
        AI("Adobe Illustrator", "ai", true),
        WMF("WMF (lossy)", "wmf", true),
        PNG("PNG", "png", false),
        ORIGINAL("Original file from disc", "", false);

        public final String label, ext;
        /** Needs vector art: not available for bitmaps. */
        public final boolean vector;
        Format(String label, String ext, boolean vector) { this.label = label; this.ext = ext; this.vector = vector; }
        /** The heading this format is listed under in menus ("Vector" or "Raster"); null for the original file. */
        public String group() { return this == ORIGINAL ? null : vector ? "Vector" : "Raster"; }
        /** Formats whose size is a physical length in points rather than pixels. */
        public boolean physical() { return this == PDF || this == EPS || this == AI || this == WMF; }
        /** The longest side exports get unless asked otherwise: 8 inches (576 pt) for physical formats, else 1024 px. */
        public int defaultSize() { return physical() ? 576 : 1024; }
        /** The file extension for {@code item} in this format (the original keeps its own). */
        public String extFor(ClipartItem item) { return this == ORIGINAL ? item.ext() : ext; }
        @Override public String toString() { return label; }
    }

    /** Export one catalog item. {@code size} = length of the longest side (px for SVG/PNG, pt for the others). */
    public static void exportItem(Catalog catalog, ClipartItem item, Format f, Path out, int size) throws Exception {
        if (f == Format.ORIGINAL) {
            Files.write(out, catalog.read(item));
            return;
        }
        export(DrawingLoader.load(catalog, item), f, out, size);
    }

    public static void export(Drawing d, Format f, Path out, int size) throws Exception {
        if (f == Format.PNG) { png(d, out, size); return; }
        VectorDrawing v = d.asVector();
        if (v == null) throw new IOException("This item is a bitmap, so it can only be exported as PNG or as the original file");
        switch (f) {
            case SVG -> Files.writeString(out, svg(v, size), StandardCharsets.UTF_8);
            case PDF -> Files.write(out, pdf(v, size));
            // Illustrator files have been PDF files since Illustrator 9; Illustrator, Affinity and Inkscape open them
            case AI -> Files.write(out, pdf(v, size));
            case WMF -> Files.write(out, WmfWriter.write(v, size));
            case EPS -> Files.writeString(out, eps(v, size), StandardCharsets.ISO_8859_1);
            default -> throw new IllegalArgumentException("Unsupported format " + f);
        }
    }

    // ------------------------------------------------------------------ PNG

    private static void png(Drawing d, Path out, int size) throws IOException {
        ImageIO.write(render(d, size), "png", out.toFile());
    }

    /** Renders onto a transparent canvas whose longest side is {@code size} pixels. */
    public static BufferedImage render(Drawing d, int size) {
        Rectangle2D b = d.bounds();
        double scale = size / Math.max(b.getWidth(), b.getHeight());
        int w = Math.max(1, (int) Math.round(b.getWidth() * scale));
        int h = Math.max(1, (int) Math.round(b.getHeight() * scale));
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = img.createGraphics();
        Drawing.smooth(g);
        g.scale(scale, scale);
        g.translate(-b.getX(), -b.getY());
        d.draw(g);
        g.dispose();
        return img;
    }

    // ------------------------------------------------------------------ shared helpers

    private static String num(double v) {
        if (Math.abs(v - Math.rint(v)) < 0.005) return Long.toString(Math.round(v));
        String s = String.format(Locale.ROOT, "%.2f", v);
        if (s.indexOf('.') >= 0) s = s.replaceAll("0+$", "").replaceAll("\\.$", "");
        return s;
    }

    /**
     * A number written exactly enough for a transform (10 significant digits).  {@link #num}'s two decimals suit
     * coordinates in drawing units, but not a scale factor such as 0.1152, which it would turn into 0.12.
     */
    private static String exact(double v) {
        if (v == 0) return "0";
        return new java.math.BigDecimal(v).round(new java.math.MathContext(10)).stripTrailingZeros().toPlainString();
    }

    private static String hex(int rgb) { return String.format("#%06x", rgb & 0xFFFFFF); }

    /** Colour as 0..1 components, with 4 decimals so every 8-bit level survives the round trip. */
    private static String rgb01(int rgb) {
        return String.format(Locale.ROOT, "%.4f %.4f %.4f", ((rgb >> 16) & 255) / 255.0, ((rgb >> 8) & 255) / 255.0, (rgb & 255) / 255.0);
    }

    /** Path as svg 'd' data (M/L/C/Z). */
    private static String svgPath(Path2D p) {
        StringBuilder sb = new StringBuilder();
        double[] c = new double[6];
        for (PathIterator it = p.getPathIterator(null); !it.isDone(); it.next()) {
            switch (it.currentSegment(c)) {
                case PathIterator.SEG_MOVETO -> sb.append('M').append(num(c[0])).append(' ').append(num(c[1]));
                case PathIterator.SEG_LINETO -> sb.append('L').append(num(c[0])).append(' ').append(num(c[1]));
                case PathIterator.SEG_CUBICTO -> sb.append('C').append(num(c[0])).append(' ').append(num(c[1])).append(' ')
                        .append(num(c[2])).append(' ').append(num(c[3])).append(' ').append(num(c[4])).append(' ').append(num(c[5]));
                case PathIterator.SEG_CLOSE -> sb.append('Z');
                default -> { }
            }
        }
        return sb.toString();
    }

    // ------------------------------------------------------------------ SVG

    static String svg(VectorDrawing v, int size) {
        Rectangle2D b = v.bounds();
        double s = size / Math.max(b.getWidth(), b.getHeight());
        StringBuilder defs = new StringBuilder(), body = new StringBuilder();
        svgItems(v, defs, body, new int[1]);
        return "<?xml version=\"1.0\" encoding=\"UTF-8\"?>\n"
                + "<svg xmlns=\"http://www.w3.org/2000/svg\" xmlns:xlink=\"http://www.w3.org/1999/xlink\" width=\"" + num(b.getWidth() * s) + "\" height=\"" + num(b.getHeight() * s)
                + "\" viewBox=\"" + num(b.getX()) + " " + num(b.getY()) + " " + num(b.getWidth()) + " " + num(b.getHeight()) + "\">\n"
                + (defs.length() > 0 ? "<defs>\n" + defs + "</defs>\n" : "")
                + body + "</svg>\n";
    }

    /**
     * SVG elements for {@code v}'s items into {@code body}, each of CorelDRAW's groups as a {@code <g>}; gradients,
     * patterns and clip paths into {@code defs}, ids from gid[0].
     */
    private static void svgItems(VectorDrawing v, StringBuilder defs, StringBuilder body, int[] gid) {
        List<VectorDrawing.Item> items = v.items();
        for (int i = 0; i < items.size(); i++) {
            for (int k = v.groupsOpening(i); k > 0; k--) body.append("<g>\n");
            svgItem(items.get(i), defs, body, gid);
            for (int k = v.groupsClosing(i); k > 0; k--) body.append("</g>\n");
        }
    }

    private static void svgItem(VectorDrawing.Item it, StringBuilder defs, StringBuilder body, int[] gid) {
        if (it.picture() != null) {
            // the bitmap as lossless PNG data, placed by its transform
            VectorDrawing.Picture pic = it.picture();
            String data = pngData(pic.image());
            body.append("<image width=\"").append(pic.image().getWidth()).append("\" height=\"").append(pic.image().getHeight())
                    .append("\" preserveAspectRatio=\"none\" transform=\"matrix(").append(matrix(pic.toModel()))
                    .append(")\" href=\"").append(data).append("\" xlink:href=\"").append(data).append("\"/>\n");
            return;
        }
        if (it.clip() != null) {
            // a PowerClip: the contents in a group clipped to the container
            String id = "c" + (++gid[0]);
            defs.append("<clipPath id=\"").append(id).append("\"><path d=\"").append(svgPath(it.clip().path()))
                    .append("\" clip-rule=\"evenodd\"/></clipPath>\n");
            body.append("<g clip-path=\"url(#").append(id).append(")\">\n");
            svgItems(it.clip().contents(), defs, body, gid);
            body.append("</g>\n");
            return;
        }
        VectorDrawing.Fill f = it.fill();
        String fillAttr = "none", conical = null;
        if (f.kind() == VectorDrawing.Fill.Kind.SOLID) {
            fillAttr = hex(f.rgb());
            if (f.opacity() < 1) fillAttr += "\" fill-opacity=\"" + exact(Math.max(0, f.opacity()));   // a lens
        } else if (f.kind() == VectorDrawing.Fill.Kind.PATTERN) {
            String id = "p" + (++gid[0]);
            defs.append(svgPattern(id, f.tile(), f.tile().anchor(f.boxFor(it.path())), defs, gid));
            fillAttr = "url(#" + id + ")";
        } else if (f.kind() != VectorDrawing.Fill.Kind.NONE) {
            List<VectorDrawing.Stop> st = VectorDrawing.normalizedStops(f);
            Rectangle2D pb = f.boxFor(it.path());
            if (st.size() < 2) {
                fillAttr = hex(st.isEmpty() ? f.rgb() : st.get(0).rgb());
            } else {
                String id = "g" + (++gid[0]);
                if (f.isBanded()) {
                    // no conical gradient in SVG: wedges clipped to the shape
                    defs.append("<clipPath id=\"").append(id).append("\"><path d=\"").append(svgPath(it.path()))
                            .append("\" clip-rule=\"").append(nonZero(it.path()) ? "nonzero" : "evenodd").append("\"/></clipPath>\n");
                    StringBuilder g = new StringBuilder("<g clip-path=\"url(#").append(id).append(")\">\n");
                    for (Wedge w : bandShapes(f, pb))
                        g.append("<path d=\"").append(svgPath(w.path())).append("\" fill=\"").append(hex(w.rgb())).append("\"/>\n");
                    conical = g.append("</g>\n").toString();
                } else if (f.kind() == VectorDrawing.Fill.Kind.RADIAL) {
                    double[] c = VectorDrawing.radialCircle(f, pb);
                    defs.append("<radialGradient id=\"").append(id).append("\" gradientUnits=\"userSpaceOnUse\" cx=\"")
                            .append(num(c[0])).append("\" cy=\"").append(num(c[1])).append("\" r=\"").append(num(c[2])).append("\">");
                    // Corel's first stop is the outer edge; SVG's is the centre
                    for (int i = st.size() - 1; i >= 0; i--)
                        defs.append("<stop offset=\"").append(num((1 - st.get(i).pos()) * 100)).append("%\" stop-color=\"")
                                .append(hex(st.get(i).rgb())).append("\"/>");
                    defs.append("</radialGradient>\n");
                } else {
                    double[] a = VectorDrawing.linearAxis(f, pb);
                    defs.append("<linearGradient id=\"").append(id).append("\" gradientUnits=\"userSpaceOnUse\" x1=\"")
                            .append(num(a[0])).append("\" y1=\"").append(num(a[1])).append("\" x2=\"")
                            .append(num(a[2])).append("\" y2=\"").append(num(a[3])).append("\">");
                    for (VectorDrawing.Stop sp : st)
                        defs.append("<stop offset=\"").append(num(sp.pos() * 100)).append("%\" stop-color=\"")
                                .append(hex(sp.rgb())).append("\"/>");
                    defs.append("</linearGradient>\n");
                }
                fillAttr = "url(#" + id + ")";
            }
        }
        String d = svgPath(it.path());
        VectorDrawing.Pen pen = it.pen();
        // an outline behind its fill, or a calligraphic one (the area its nib sweeps, filled), is its own element
        boolean apart = pen != null && (pen.behind() || pen.calligraphic() || conical != null);
        String strokeAttrs = pen == null || apart ? "" : svgStroke(pen);
        String outline = apart ? svgOutline(pen, it.path(), d) : "";
        if (pen != null && pen.behind()) { body.append(outline); outline = ""; }
        if (conical != null) {
            body.append(conical).append(outline);
            return;
        }
        body.append("<path d=\"").append(d).append("\" fill=\"").append(fillAttr).append('"');
        if (f.kind() != VectorDrawing.Fill.Kind.NONE && !nonZero(it.path())) body.append(" fill-rule=\"evenodd\"");
        body.append(strokeAttrs).append("/>\n").append(outline);
    }

    /** The SVG stroke attributes for {@code pen} (not calligraphic). */
    private static String svgStroke(VectorDrawing.Pen pen) {
        double w = Math.max(pen.width(), 0.01);
        // a hairline (width 0) is the thinnest line the output can show, as in CorelDRAW: one pixel at any zoom
        StringBuilder sb = new StringBuilder(" stroke=\"").append(hex(pen.rgb())).append("\" stroke-width=\"")
                .append(pen.width() > 0 ? num(w) : "1\" vector-effect=\"non-scaling-stroke")
                .append("\" stroke-linejoin=\"").append(switch (pen.join()) { case BasicStroke.JOIN_ROUND -> "round"; case BasicStroke.JOIN_BEVEL -> "bevel"; default -> "miter"; })
                .append("\" stroke-linecap=\"").append(switch (pen.cap()) { case BasicStroke.CAP_ROUND -> "round"; case BasicStroke.CAP_SQUARE -> "square"; default -> "butt"; }).append('"');
        if (pen.join() == BasicStroke.JOIN_MITER) sb.append(" stroke-miterlimit=\"").append(num(VectorDrawing.Pen.MITER_LIMIT)).append('"');
        float[] da = pen.dashArray(w);
        if (da != null) {
            sb.append(" stroke-dasharray=\"");
            for (int i = 0; i < da.length; i++) sb.append(i > 0 ? " " : "").append(num(da[i]));
            sb.append('"');
        }
        return sb.toString();
    }

    /** {@code pen}'s outline of {@code path} (SVG data {@code d}) as an element of its own. */
    private static String svgOutline(VectorDrawing.Pen pen, Path2D path, String d) {
        if (pen.calligraphic())
            return "<path d=\"" + svgPath(calligraphy(pen, path)) + "\" fill=\"" + hex(pen.rgb()) + "\"/>\n";
        return "<path d=\"" + d + "\" fill=\"none\"" + svgStroke(pen) + "/>\n";
    }

    /** The area a calligraphic pen's nib sweeps along {@code path}, to be filled (non-zero). */
    private static Path2D calligraphy(VectorDrawing.Pen pen, Path2D path) {
        return new Path2D.Double(pen.stroke(0).createStrokedShape(path));
    }

    /** PDF ({@code ps} false) or PostScript operators that draw {@code pen}'s outline of {@code p} ({@code path}: its operators). */
    private static String strokeOps(VectorDrawing.Pen pen, Path2D p, String path, boolean ps) {
        if (pen == null) return "";
        if (pen.calligraphic()) {
            String o = pdfPath(calligraphy(pen, p), ps);
            return rgb01(pen.rgb()) + (ps ? " setrgbcolor\nnewpath\n" + o + "fill\n" : " rg\n" + o + "f\n");
        }
        double w = Math.max(pen.width(), 0.01);
        float[] da = pen.dashArray(w);
        StringBuilder sb = new StringBuilder(rgb01(pen.rgb())).append(ps ? " setrgbcolor " : " RG ").append(pen.width() > 0 ? num(w) : "0")   // 0: the thinnest line the device draws
                .append(ps ? " setlinewidth " : " w ").append(pen.cap()).append(ps ? " setlinecap " : " J ")   // Java2D's cap and join numbers are PostScript's
                .append(pen.join()).append(ps ? " setlinejoin [" : " j [");
        if (da != null) for (int i = 0; i < da.length; i++) sb.append(i > 0 ? " " : "").append(num(da[i]));
        sb.append(ps ? "] 0 setdash\nnewpath\n" : "] 0 d\n").append(path).append(ps ? "stroke\n" : "S\n");
        return sb.toString();
    }

    /** A {@code <pattern>} repeating a tile from {@code a}: a bitmap as PNG data, vector art as its own SVG elements. */
    private static String svgPattern(String id, VectorDrawing.Tile t, Rectangle2D a, StringBuilder defs, int[] gid) {
        StringBuilder sb = new StringBuilder("<pattern id=\"").append(id).append("\" patternUnits=\"userSpaceOnUse\" x=\"").append(num(a.getX()))
                .append("\" y=\"").append(num(a.getY())).append("\" width=\"").append(num(a.getWidth())).append("\" height=\"").append(num(a.getHeight())).append("\">");
        if (t.image() != null) {
            String data = pngData(t.image());
            sb.append("<image width=\"").append(num(a.getWidth())).append("\" height=\"").append(num(a.getHeight()))
                    .append("\" preserveAspectRatio=\"none\" href=\"").append(data).append("\" xlink:href=\"").append(data).append("\"/>");
        } else {
            StringBuilder inner = new StringBuilder();
            svgItems(t.art(), defs, inner, gid);
            Rectangle2D src = t.source();
            sb.append("<svg width=\"").append(num(a.getWidth())).append("\" height=\"").append(num(a.getHeight())).append("\" viewBox=\"")
                    .append(num(src.getX())).append(' ').append(num(src.getY())).append(' ').append(num(src.getWidth())).append(' ').append(num(src.getHeight()))
                    .append("\" preserveAspectRatio=\"none\" overflow=\"hidden\">\n").append(inner).append("</svg>");
        }
        return sb.append("</pattern>\n").toString();
    }

    private static String pngData(BufferedImage img) {
        ByteArrayOutputStream png = new ByteArrayOutputStream();
        try { ImageIO.write(img, "png", png); } catch (IOException e) { throw new java.io.UncheckedIOException(e); }
        return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(png.toByteArray());
    }

    // ------------------------------------------------------------------ PDF / EPS shared path + function builders

    private static String pdfPath(Path2D p, boolean ps) {
        StringBuilder sb = new StringBuilder();
        double[] c = new double[6];
        for (PathIterator it = p.getPathIterator(null); !it.isDone(); it.next()) {
            switch (it.currentSegment(c)) {
                case PathIterator.SEG_MOVETO -> sb.append(num(c[0])).append(' ').append(num(c[1])).append(ps ? " moveto\n" : " m\n");
                case PathIterator.SEG_LINETO -> sb.append(num(c[0])).append(' ').append(num(c[1])).append(ps ? " lineto\n" : " l\n");
                case PathIterator.SEG_CUBICTO -> sb.append(num(c[0])).append(' ').append(num(c[1])).append(' ')
                        .append(num(c[2])).append(' ').append(num(c[3])).append(' ').append(num(c[4])).append(' ').append(num(c[5]))
                        .append(ps ? " curveto\n" : " c\n");
                case PathIterator.SEG_CLOSE -> sb.append(ps ? "closepath\n" : "h\n");
                default -> { }
            }
        }
        return sb.toString();
    }

    /** PDF/PostScript function (type 2 for two stops, type 3 stitching otherwise) mapping 0..1 to RGB. */
    private static String functionDict(List<VectorDrawing.Stop> st, boolean reverse) {
        List<VectorDrawing.Stop> s = new ArrayList<>();
        for (VectorDrawing.Stop x : st) s.add(new VectorDrawing.Stop(reverse ? 1 - x.pos() : x.pos(), x.rgb()));
        if (reverse) java.util.Collections.reverse(s);
        if (s.get(0).pos() > 0) s.add(0, new VectorDrawing.Stop(0, s.get(0).rgb()));
        if (s.get(s.size() - 1).pos() < 1) s.add(new VectorDrawing.Stop(1, s.get(s.size() - 1).rgb()));
        if (s.size() == 2) {
            return "<< /FunctionType 2 /Domain [0 1] /C0 [" + rgb01(s.get(0).rgb()) + "] /C1 [" + rgb01(s.get(1).rgb()) + "] /N 1 >>";
        }
        StringBuilder fns = new StringBuilder(), bounds = new StringBuilder(), enc = new StringBuilder();
        for (int i = 0; i + 1 < s.size(); i++) {
            fns.append("<< /FunctionType 2 /Domain [0 1] /C0 [").append(rgb01(s.get(i).rgb())).append("] /C1 [")
                    .append(rgb01(s.get(i + 1).rgb())).append("] /N 1 >> ");
            if (i > 0) bounds.append(String.format(Locale.ROOT, "%.4f ", s.get(i).pos()));
            enc.append("0 1 ");
        }
        return "<< /FunctionType 3 /Domain [0 1] /Functions [" + fns + "] /Bounds [" + bounds + "] /Encode [" + enc + "] >>";
    }

    private static String shadingDict(VectorDrawing.Fill f, Rectangle2D pb, boolean level3Inline) {
        List<VectorDrawing.Stop> st = VectorDrawing.normalizedStops(f);
        if (f.kind() == VectorDrawing.Fill.Kind.RADIAL) {
            double[] c = VectorDrawing.radialCircle(f, pb);
            return "<< /ShadingType 3 /ColorSpace /DeviceRGB /Coords [" + num(c[0]) + " " + num(c[1]) + " 0 " + num(c[0]) + " " + num(c[1]) + " " + num(c[2])
                    + "] /Function " + functionDict(st, true) + " /Extend [true true] >>";
        }
        double[] a = VectorDrawing.linearAxis(f, pb);
        return "<< /ShadingType 2 /ColorSpace /DeviceRGB /Coords [" + num(a[0]) + " " + num(a[1]) + " " + num(a[2]) + " " + num(a[3])
                + "] /Function " + functionDict(st, false) + " /Extend [true true] >>";
    }

    /** Text is filled non-zero (glyph contours may overlap); every other shape even-odd. */
    private static boolean nonZero(Path2D p) { return p.getWindingRule() == Path2D.WIND_NON_ZERO; }

    private static boolean isGradient(VectorDrawing.Fill f) {
        return f.isGradient() && VectorDrawing.normalizedStops(f).size() >= 2;
    }

    record Wedge(Path2D path, int rgb) {}

    // ------------------------------------------------------------------ pattern tiles (PDF, EPS)

    /**
     * Vector tile art as PDF ({@code ps} false) or PostScript operators, in its own coordinates.  Fills inside a tile
     * are drawn flat (a gradient as its first colour, a nested pattern as its average); pictures through
     * {@code picture}, which returns the operators that draw one.
     */
    private static String tileOps(List<VectorDrawing.Item> items, boolean ps, java.util.function.Function<VectorDrawing.Picture, String> picture) {
        StringBuilder sb = new StringBuilder();
        for (VectorDrawing.Item it : items) {
            if (it.picture() != null) { sb.append(picture.apply(it.picture())); continue; }
            String path = pdfPath(it.path(), ps);
            VectorDrawing.Pen pen = it.pen();
            String stroke = strokeOps(pen, it.path(), path, ps);
            boolean behind = pen != null && pen.behind();
            if (behind) sb.append(stroke);
            if (it.fill().kind() != VectorDrawing.Fill.Kind.NONE)
                sb.append(rgb01(flatColour(it.fill()))).append(ps ? " setrgbcolor\nnewpath\n" : " rg\n").append(path).append(nonZero(it.path()) ? (ps ? "fill\n" : "f\n") : (ps ? "eofill\n" : "f*\n"));
            if (!behind) sb.append(stroke);
        }
        return sb.toString();
    }

    /** The tile's art transform: its source region onto the tile rectangle {@code a}. */
    private static AffineTransform artToTile(VectorDrawing.Tile t, Rectangle2D a) {
        Rectangle2D src = t.source();
        double sx = a.getWidth() / src.getWidth(), sy = a.getHeight() / src.getHeight();
        return new AffineTransform(sx, 0, 0, sy, a.getX() - src.getX() * sx, a.getY() - src.getY() * sy);
    }

    // ------------------------------------------------------------------ embedded pictures (all formats)

    /** The six numbers of a transform as "a b c d e f", exactly. */
    private static String matrix(AffineTransform t) {
        return exact(t.getScaleX()) + " " + exact(t.getShearY()) + " " + exact(t.getShearX()) + " " + exact(t.getScaleY())
                + " " + exact(t.getTranslateX()) + " " + exact(t.getTranslateY());
    }

    /** The picture's transform from the unit square (y up, as PDF and PostScript place images) to the drawing. */
    private static AffineTransform unitToModel(VectorDrawing.Picture p) {
        AffineTransform t = new AffineTransform(p.toModel());
        t.concatenate(new AffineTransform(p.image().getWidth(), 0, 0, -p.image().getHeight(), 0, p.image().getHeight()));
        return t;
    }

    /** A 1-bit picture's two colours as ARGB (index 0 = clear bits, 1 = set bits), or null for any other picture. */
    static int[] twoColours(BufferedImage img) {
        if (img.getType() != BufferedImage.TYPE_BYTE_BINARY || !(img.getColorModel() instanceof java.awt.image.IndexColorModel cm)
                || cm.getMapSize() != 2) return null;
        return new int[]{cm.getRGB(0), cm.getRGB(1)};
    }

    /** A 1-bit picture's packed rows, top first ((width + 7) / 8 bytes each, first pixel in the top bit). */
    static byte[] bits(BufferedImage img) {
        return ((java.awt.image.DataBufferByte) img.getRaster().getDataBuffer()).getData();
    }

    /** An image's pixels as R, G, B bytes, rows top first (alpha dropped). */
    private static byte[] rgbBytes(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight();
        byte[] rgb = new byte[w * h * 3];
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0, k = 3 * y * w; x < w; x++, k += 3) { rgb[k] = (byte) (row[x] >> 16); rgb[k + 1] = (byte) (row[x] >> 8); rgb[k + 2] = (byte) row[x]; }
        }
        return rgb;
    }

    private static String hexBytes(byte[] b) {
        StringBuilder sb = new StringBuilder(b.length * 2 + b.length / 36);
        for (int i = 0; i < b.length; i++) {
            sb.append(Character.forDigit((b[i] >> 4) & 15, 16)).append(Character.forDigit(b[i] & 15, 16));
            if (i % 36 == 35) sb.append('\n');
        }
        return sb.toString();
    }

    private static byte[] deflate(byte[] b) throws IOException {
        ByteArrayOutputStream z = new ByteArrayOutputStream();
        try (DeflaterOutputStream dz = new DeflaterOutputStream(z)) { dz.write(b); }
        return z.toByteArray();
    }

    /**
     * A conical or square fill (which no output format has) as colour bands (wedges or squares), one per 8-bit colour
     * step, to be clipped to the shape and drawn in order: each covers everything from its blend position on, over the
     * ones before, so no seams show between them.
     */
    static List<Wedge> bandShapes(VectorDrawing.Fill f, Rectangle2D pb) {
        double[] c = VectorDrawing.centre(f, pb);
        double reach = 1 + Math.max(Math.hypot(Math.max(c[0] - pb.getMinX(), pb.getMaxX() - c[0]),
                Math.max(c[1] - pb.getMinY(), pb.getMaxY() - c[1])), 1);
        List<Wedge> out = new ArrayList<>();
        for (VectorDrawing.Band band : VectorDrawing.bands(VectorDrawing.normalizedStops(f), 1e-3)) {
            Path2D w = VectorDrawing.bandRegion(f, pb, Math.max(0, band.pos()), reach);
            if (w != null) out.add(new Wedge(w, band.rgb()));
        }
        return out;
    }

    /**
     * A fill's colour for formats with no transparency (EPS, WMF): a partly transparent solid fill (a lens) mixed toward
     * white by its opacity, which is right over white and close over light colours.
     */
    static int opaqueColour(VectorDrawing.Fill f) {
        int c = flatColour(f);
        if (f.kind() != VectorDrawing.Fill.Kind.SOLID || f.opacity() >= 1) return c;
        return VectorDrawing.mix(0xFFFFFF, c, Math.max(0, f.opacity()));
    }

    static int flatColour(VectorDrawing.Fill f) {
        if (f.kind() == VectorDrawing.Fill.Kind.SOLID) return f.rgb();
        List<VectorDrawing.Stop> st = VectorDrawing.normalizedStops(f);
        return st.isEmpty() ? f.rgb() : st.get(0).rgb();
    }

    // ------------------------------------------------------------------ PDF

    static byte[] pdf(VectorDrawing v, int size) throws IOException {
        Rectangle2D b = v.bounds();
        double s = size / Math.max(b.getWidth(), b.getHeight());
        double pw = b.getWidth() * s, ph = b.getHeight() * s;

        StringBuilder content = new StringBuilder();
        List<String> shadings = new ArrayList<>();
        // model is y-down: PDF y = (bottom - y) * s
        content.append("q\n").append(exact(s)).append(" 0 0 ").append(exact(-s)).append(' ')
                .append(exact(-b.getX() * s)).append(' ').append(exact((b.getY() + b.getHeight()) * s)).append(" cm\n");
        content.append(num(VectorDrawing.Pen.MITER_LIMIT)).append(" M\n");
        List<VectorDrawing.Picture> pictures = new ArrayList<>();
        List<Object[]> patterns = new ArrayList<>();   // {Tile, anchor, used inside a group's form}
        List<String> forms = new ArrayList<>();          // the groups' operators
        pdfItems(v, content, shadings, pictures, patterns, forms, false);
        content.append("Q\n");

        byte[] stream = deflate(content.toString().getBytes(StandardCharsets.ISO_8859_1));

        ByteArrayOutputStream out = new ByteArrayOutputStream();
        List<Integer> offsets = new ArrayList<>();
        out.write("%PDF-1.4\n%âãÏÓ\n".getBytes(StandardCharsets.ISO_8859_1));
        StringBuilder res = new StringBuilder();
        if (!shadings.isEmpty()) {
            res.append("/Shading << ");
            for (int i = 0; i < shadings.size(); i++) res.append("/Sh").append(i + 1).append(' ').append(5 + i).append(" 0 R ");
            res.append(">>");
        }
        // pictures: RGB samples (and an alpha soft mask when any pixel is not opaque), Flate compressed, lossless
        List<byte[]> pictureObjects = new ArrayList<>();
        int nextObj = 5 + shadings.size();
        StringBuilder xobjects = new StringBuilder();   // pictures, then the groups (once numbered)
        for (int i = 0; i < pictures.size(); i++) {
            int[] nums = pdfImageObjects(pictures.get(i).image(), pictureObjects, nextObj);
            nextObj = nums[1];
            xobjects.append("/Im").append(i + 1).append(' ').append(nums[0]).append(" 0 R ");
        }
        // patterns: tiling patterns whose cell draws the tile (in drawing units, y down); the matrix maps it to the page
        if (!patterns.isEmpty()) {
            AffineTransform page = new AffineTransform(s, 0, 0, -s, -b.getX() * s, (b.getY() + b.getHeight()) * s);
            StringBuilder pres = new StringBuilder(" /Pattern << ");
            for (int i = 0; i < patterns.size(); i++) {
                VectorDrawing.Tile t = (VectorDrawing.Tile) patterns.get(i)[0];
                Rectangle2D a = (Rectangle2D) patterns.get(i)[1];
                List<VectorDrawing.Picture> imgs = new ArrayList<>();
                String cell;
                if (t.image() != null) {
                    imgs.add(new VectorDrawing.Picture(t.image(), new AffineTransform(a.getWidth() / t.image().getWidth(), 0, 0,
                            a.getHeight() / t.image().getHeight(), 0, 0)));
                    cell = "q " + exact(a.getWidth()) + " 0 0 " + exact(-a.getHeight()) + " 0 " + exact(a.getHeight()) + " cm /T1 Do Q\n";
                } else {
                    AffineTransform m = artToTile(t, new Rectangle2D.Double(0, 0, a.getWidth(), a.getHeight()));
                    cell = "q " + matrix(m) + " cm\n" + num(VectorDrawing.Pen.MITER_LIMIT) + " M\n" + tileOps(t.art().items(), false, pic -> {
                        imgs.add(pic);
                        return "q " + matrix(unitToModel(pic)) + " cm /T" + imgs.size() + " Do Q\n";
                    }) + "Q\n";
                }
                StringBuilder xres = new StringBuilder();
                for (int k = 0; k < imgs.size(); k++) {
                    int[] nums = pdfImageObjects(imgs.get(k).image(), pictureObjects, nextObj);
                    nextObj = nums[1];
                    xres.append("/T").append(k + 1).append(' ').append(nums[0]).append(" 0 R ");
                }
                // a pattern's matrix maps to the space of the content using it: a group's form is in drawing units
                AffineTransform pm = Boolean.TRUE.equals(patterns.get(i)[2]) ? new AffineTransform() : new AffineTransform(page);
                pm.translate(a.getX(), a.getY());
                byte[] cellData = deflate(cell.getBytes(StandardCharsets.ISO_8859_1));
                pictureObjects.add(streamObject("<< /Type /Pattern /PatternType 1 /PaintType 1 /TilingType 1 /BBox [0 0 " + exact(a.getWidth())
                        + " " + exact(a.getHeight()) + "] /XStep " + exact(a.getWidth()) + " /YStep " + exact(a.getHeight()) + " /Matrix [" + matrix(pm)
                        + "] /Resources << /XObject << " + xres + ">> >> /Filter /FlateDecode /Length " + cellData.length + " >>", cellData));
                pres.append("/P").append(i + 1).append(' ').append(nextObj++).append(" 0 R ");
            }
            res.append(pres).append(">>");
        }
        // graphics states for partly transparent fills (lenses), named /A<alpha> in the content
        java.util.TreeSet<String> alphas = new java.util.TreeSet<>();
        for (CharSequence ops : forms.isEmpty() ? List.<CharSequence>of(content) : concat(content, forms)) {
            java.util.regex.Matcher am = java.util.regex.Pattern.compile("/A([0-9_]+) gs").matcher(ops);
            while (am.find()) alphas.add(am.group(1));
        }
        if (!alphas.isEmpty()) {
            res.append(" /ExtGState << ");
            for (String a : alphas) res.append("/A").append(a).append(" << /ca ").append(a.replace('_', '.')).append(" >> ");
            res.append(">>");
        }
        // groups: form XObjects sharing the page's resources (one dictionary object, which lists them too)
        String resources = "<< " + res + " >>";
        if (!forms.isEmpty()) {
            int resObj = nextObj + forms.size();
            Rectangle2D fb = b.getBounds2D();   // a box holding everything: forms clip to theirs
            double grow = Math.max(fb.getWidth(), fb.getHeight());
            fb.setRect(fb.getX() - grow, fb.getY() - grow, fb.getWidth() + 2 * grow, fb.getHeight() + 2 * grow);
            for (int i = 0; i < forms.size(); i++) {
                byte[] data = deflate(forms.get(i).getBytes(StandardCharsets.ISO_8859_1));
                pictureObjects.add(streamObject("<< /Type /XObject /Subtype /Form /BBox [" + num(fb.getMinX()) + " " + num(fb.getMinY()) + " "
                        + num(fb.getMaxX()) + " " + num(fb.getMaxY()) + "] /Resources " + resObj + " 0 R /Filter /FlateDecode /Length "
                        + data.length + " >>", data));
                xobjects.append("/F").append(i + 1).append(' ').append(nextObj++).append(" 0 R ");
            }
            res.append(" /XObject << ").append(xobjects).append(">>");
            pictureObjects.add(("<< " + res + " >>").getBytes(StandardCharsets.ISO_8859_1));
            resources = (nextObj++) + " 0 R";
        } else if (xobjects.length() > 0) {
            res.append(" /XObject << ").append(xobjects).append(">>");
            resources = "<< " + res + " >>";
        }
        writeObj(out, offsets, "<< /Type /Catalog /Pages 2 0 R >>");
        writeObj(out, offsets, "<< /Type /Pages /Kids [3 0 R] /Count 1 >>");
        writeObj(out, offsets, "<< /Type /Page /Parent 2 0 R /MediaBox [0 0 " + num(pw) + " " + num(ph)
                + "] /Contents 4 0 R /Resources " + resources + " >>");
        offsets.add(out.size());
        out.write(("4 0 obj\n<< /Length " + stream.length + " /Filter /FlateDecode >>\nstream\n").getBytes(StandardCharsets.ISO_8859_1));
        out.write(stream);
        out.write("\nendstream\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        for (String sh : shadings) writeObj(out, offsets, sh);
        for (byte[] o : pictureObjects) {
            offsets.add(out.size());
            out.write((offsets.size() + " 0 obj\n").getBytes(StandardCharsets.ISO_8859_1));
            out.write(o);
            out.write("\nendobj\n".getBytes(StandardCharsets.ISO_8859_1));
        }
        int xref = out.size();
        StringBuilder x = new StringBuilder("xref\n0 " + (offsets.size() + 1) + "\n0000000000 65535 f \n");
        for (int o : offsets) x.append(String.format(Locale.ROOT, "%010d 00000 n \n", o));
        x.append("trailer\n<< /Size ").append(offsets.size() + 1).append(" /Root 1 0 R >>\nstartxref\n").append(xref).append("\n%%EOF\n");
        out.write(x.toString().getBytes(StandardCharsets.ISO_8859_1));
        return out.toByteArray();
    }

    /** Content stream operators for {@code items}; shadings, pictures and patterns they use are collected for the resources. */
    /**
     * Content stream operators for {@code v}'s items; shadings, pictures and patterns they use are collected for the
     * resources.  Each of CorelDRAW's groups becomes a form XObject ({@code forms}, its operators; drawn as /F<n>):
     * PDF's own group, which editors open as one (Inkscape does).
     */
    private static void pdfItems(VectorDrawing v, StringBuilder content, List<String> shadings,
                                 List<VectorDrawing.Picture> pictures, List<Object[]> patterns, List<String> forms, boolean inForm) {
        java.util.ArrayDeque<StringBuilder> outer = new java.util.ArrayDeque<>();
        StringBuilder out = content;
        List<VectorDrawing.Item> items = v.items();
        for (int i = 0; i < items.size(); i++) {
            for (int k = v.groupsOpening(i); k > 0; k--) { outer.push(out); out = new StringBuilder(); }
            pdfItem(items.get(i), out, shadings, pictures, patterns, forms, inForm || !outer.isEmpty());
            for (int k = v.groupsClosing(i); k > 0; k--) {
                forms.add(out.toString());
                out = outer.pop();
                out.append("/F").append(forms.size()).append(" Do\n");
            }
        }
    }

    /** One item's operators; {@code inForm}: they go in a group's form XObject (whose space is the drawing's, not the page's). */
    private static void pdfItem(VectorDrawing.Item it, StringBuilder content, List<String> shadings,
                                List<VectorDrawing.Picture> pictures, List<Object[]> patterns, List<String> forms, boolean inForm) {
        if (it.clip() != null) {   // a PowerClip: clip to the container, draw the contents
            content.append("q\n").append(pdfPath(it.clip().path(), false)).append("W* n\n");
            pdfItems(it.clip().contents(), content, shadings, pictures, patterns, forms, inForm);
            content.append("Q\n");
            return;
        }
        if (it.picture() != null) {
            pictures.add(it.picture());
            content.append("q\n").append(matrix(unitToModel(it.picture()))).append(" cm\n/Im").append(pictures.size()).append(" Do\nQ\n");
            return;
        }
        String path = pdfPath(it.path(), false);
        String fillOp = nonZero(it.path()) ? "f\n" : "f*\n", clipOp = nonZero(it.path()) ? "W n\n" : "W* n\n";
        VectorDrawing.Fill f = it.fill();
        VectorDrawing.Pen pen = it.pen();
        String strokeOps = strokeOps(pen, it.path(), path, false);
        boolean behind = pen != null && pen.behind();
        if (behind) content.append(strokeOps);
        if (f.kind() != VectorDrawing.Fill.Kind.NONE) {
            if (f.kind() == VectorDrawing.Fill.Kind.PATTERN) {
                patterns.add(new Object[]{f.tile(), f.tile().anchor(f.boxFor(it.path())), inForm});
                content.append("/Pattern cs /P").append(patterns.size()).append(" scn\n").append(path).append(fillOp);
            } else if (isGradient(f) && f.isBanded()) {
                content.append("q\n").append(path).append(clipOp);
                for (Wedge w : bandShapes(f, f.boxFor(it.path())))
                    content.append(rgb01(w.rgb())).append(" rg\n").append(pdfPath(w.path(), false)).append("f\n");
                content.append("Q\n");
            } else if (isGradient(f)) {
                shadings.add(shadingDict(f, f.boxFor(it.path()), false));
                content.append("q\n").append(path).append(clipOp).append("/Sh").append(shadings.size()).append(" sh\nQ\n");
            } else if (f.kind() == VectorDrawing.Fill.Kind.SOLID && f.opacity() < 1) {
                // a lens: the fill partly transparent, through a graphics state named after its alpha
                String a = exact(Math.max(0, f.opacity()));
                content.append("q /A").append(a.replace('.', '_')).append(" gs ").append(rgb01(f.rgb())).append(" rg\n").append(path).append(fillOp).append("Q\n");
            } else {
                content.append(rgb01(flatColour(f))).append(" rg\n").append(path).append(fillOp);
            }
        }
        if (!behind) content.append(strokeOps);
    }

    private static List<CharSequence> concat(CharSequence first, List<String> rest) {
        List<CharSequence> all = new ArrayList<>();
        all.add(first);
        all.addAll(rest);
        return all;
    }

    /**
     * Adds an image as RGB samples (and an alpha soft mask when any pixel is not opaque), Flate compressed, lossless.
     * Objects are numbered from {@code next}; returns {image object number, next free number}.
     */
    private static int[] pdfImageObjects(BufferedImage img, List<byte[]> objects, int next) throws IOException {
        int w = img.getWidth(), h = img.getHeight();
        byte[] rgb = rgbBytes(img), alpha = new byte[w * h];
        boolean transparent = false;
        int[] row = new int[w];
        for (int y = 0; y < h; y++) {
            img.getRGB(0, y, w, 1, row, 0, w);
            for (int x = 0, k = y * w; x < w; x++, k++) {
                alpha[k] = (byte) (row[x] >>> 24);
                transparent |= (row[x] >>> 24) != 255;
            }
        }
        String smask = "";
        if (transparent) {
            byte[] a = deflate(alpha);
            objects.add(streamObject("<< /Type /XObject /Subtype /Image /Width " + w + " /Height " + h
                    + " /ColorSpace /DeviceGray /BitsPerComponent 8 /Filter /FlateDecode /Length " + a.length + " >>", a));
            smask = " /SMask " + (next++) + " 0 R";
        }
        byte[] samples = deflate(rgb);
        objects.add(streamObject("<< /Type /XObject /Subtype /Image /Width " + w + " /Height " + h
                + " /ColorSpace /DeviceRGB /BitsPerComponent 8 /Filter /FlateDecode" + smask + " /Length " + samples.length + " >>", samples));
        return new int[]{next, next + 1};
    }

    /** A stream object's body: its dictionary, then the data. */
    private static byte[] streamObject(String dict, byte[] data) {
        ByteArrayOutputStream o = new ByteArrayOutputStream(data.length + dict.length() + 32);
        o.writeBytes((dict + "\nstream\n").getBytes(StandardCharsets.ISO_8859_1));
        o.writeBytes(data);
        o.writeBytes("\nendstream".getBytes(StandardCharsets.ISO_8859_1));
        return o.toByteArray();
    }

    private static void writeObj(ByteArrayOutputStream out, List<Integer> offsets, String body) throws IOException {
        offsets.add(out.size());
        out.write(((offsets.size()) + " 0 obj\n" + body + "\nendobj\n").getBytes(StandardCharsets.ISO_8859_1));
    }

    // ------------------------------------------------------------------ EPS (PostScript Level 3 shading)

    /** PostScript for {@code items}; data ids for tiles and images from dataId[0]. */
    private static void epsItems(List<VectorDrawing.Item> items, StringBuilder sb, int[] dataId) {
        for (VectorDrawing.Item it : items) {
            if (it.picture() != null) { epsPicture(sb, it.picture(), dataId); continue; }
            if (it.clip() != null) {   // a PowerClip: clip to the container, draw the contents
                sb.append("gsave newpath\n").append(pdfPath(it.clip().path(), true)).append("eoclip newpath\n");
                epsItems(it.clip().contents().items(), sb, dataId);
                sb.append("grestore\n");
                continue;
            }
            String path = pdfPath(it.path(), true);
            String fillOp = nonZero(it.path()) ? "fill\n" : "eofill\n", clipOp = nonZero(it.path()) ? "clip newpath\n" : "eoclip newpath\n";
            VectorDrawing.Fill f = it.fill();
            VectorDrawing.Pen pen = it.pen();
            String strokeOps = strokeOps(pen, it.path(), path, true);
            boolean behind = pen != null && pen.behind();
            if (behind) sb.append(strokeOps);
            if (f.kind() != VectorDrawing.Fill.Kind.NONE) {
                if (f.kind() == VectorDrawing.Fill.Kind.PATTERN) {
                    epsPattern(sb, path + clipOp.substring(0, clipOp.indexOf(' ')), f.tile(), f.boxFor(it.path()), dataId);
                } else if (isGradient(f) && f.isBanded()) {
                    sb.append("gsave newpath\n").append(path).append(clipOp);
                    for (Wedge w : bandShapes(f, f.boxFor(it.path())))
                        sb.append(rgb01(w.rgb())).append(" setrgbcolor\nnewpath\n").append(pdfPath(w.path(), true)).append("fill\n");
                    sb.append("grestore\n");
                } else if (isGradient(f)) {
                    sb.append("gsave newpath\n").append(path).append(clipOp)
                            .append(shadingDict(f, f.boxFor(it.path()), true)).append(" shfill\ngrestore\n");
                } else {
                    sb.append(rgb01(opaqueColour(f))).append(" setrgbcolor\nnewpath\n").append(path).append(fillOp);
                }
            }
            if (!behind) sb.append(strokeOps);
        }
    }

    /**
     * A pattern fill in PostScript: the tile defined once as a procedure (its image data as an array of strings, since
     * one string holds at most 64 KB), then drawn once per tile position, clipped to the shape.
     */
    private static void epsPattern(StringBuilder sb, String path, VectorDrawing.Tile t, Rectangle2D box, int[] dataId) {
        Rectangle2D a = t.anchor(box);
        String proc = "/Tile" + (++dataId[0]);
        StringBuilder body = new StringBuilder();
        if (t.image() != null) {
            body.append(epsImageFromData(sb, t.image(), dataId));   // drawn in the unit square
        } else {
            body.append("[").append(matrix(artToTile(t, new Rectangle2D.Double(0, 0, 1, 1)))).append("] concat\n")
                    .append(tileOps(t.art().items(), true, pic -> "gsave [" + matrix(unitToModel(pic)) + "] concat\n" + epsImageFromData(sb, pic.image(), dataId) + "grestore\n"));
        }
        // each copy is clipped to its own cell (tile art may reach beyond its region, as PDF and SVG patterns clip it)
        sb.append(proc).append(" {\n0 0 1 1 rectclip\n").append(body).append("} bind def\n");
        sb.append("gsave newpath\n").append(path).append(" newpath\n");   // path ends with its clip operator
        int x0 = (int) Math.floor((box.getMinX() - a.getX()) / a.getWidth()), x1 = (int) Math.ceil((box.getMaxX() - a.getX()) / a.getWidth());
        int y0 = (int) Math.floor((box.getMinY() - a.getY()) / a.getHeight()), y1 = (int) Math.ceil((box.getMaxY() - a.getY()) / a.getHeight());
        for (int j = y0; j < y1; j++)
            for (int i = x0; i < x1; i++) {
                double x = a.getX() + i * a.getWidth(), y = a.getY() + j * a.getHeight();
                // the procedure draws in a unit square, y up for images (row 0 at the top), y down for vector art
                sb.append("gsave [").append(exact(a.getWidth())).append(" 0 0 ").append(t.image() != null ? exact(-a.getHeight()) : exact(a.getHeight()))
                        .append(' ').append(exact(x)).append(' ').append(exact(t.image() != null ? y + a.getHeight() : y)).append("] concat ")
                        .append(proc.substring(1)).append(" grestore\n");   // call it (proc is "/TileN")
            }
        sb.append("grestore\n");
    }

    /**
     * Defines an image's data as an array of hex strings (written to {@code sb} before use) and returns operators that
     * draw it in the unit square, y up: a 1-bit image as an imagemask per opaque colour, any other as RGB.
     */
    private static String epsImageFromData(StringBuilder sb, BufferedImage img, int[] dataId) {
        int w = img.getWidth(), h = img.getHeight();
        int[] two = twoColours(img);
        byte[] data = two != null ? bits(img) : rgbBytes(img);
        String name = "D" + (++dataId[0]), idx = name + "i";
        sb.append("/").append(name).append(" [\n");
        for (int o = 0; o < data.length; o += 30000)
            sb.append('<').append(hexBytes(java.util.Arrays.copyOfRange(data, o, Math.min(data.length, o + 30000)))).append(">\n");
        sb.append("] def\n");
        String source = "{ " + name + " " + idx + " get /" + idx + " " + idx + " 1 add def }";
        String matrix = "[" + w + " 0 0 " + (-h) + " 0 " + h + "]";
        StringBuilder ops = new StringBuilder();
        if (two != null) {
            for (int bit = 0; bit < 2; bit++) {
                if ((two[bit] >>> 24) == 0) continue;
                ops.append("/").append(idx).append(" 0 def ").append(rgb01(two[bit])).append(" setrgbcolor ").append(w).append(' ').append(h)
                        .append(bit == 1 ? " true " : " false ").append(matrix).append(' ').append(source).append(" imagemask\n");
            }
        } else {
            ops.append("/").append(idx).append(" 0 def /DeviceRGB setcolorspace << /ImageType 1 /Width ").append(w).append(" /Height ").append(h)
                    .append(" /BitsPerComponent 8 /Decode [0 1 0 1 0 1] /ImageMatrix ").append(matrix).append(" /DataSource ").append(source).append(" >> image\n");
        }
        return ops.toString();
    }

    /** A picture in PostScript: its data defined first, then drawn by {@link #epsImageFromData} under its transform. */
    private static void epsPicture(StringBuilder sb, VectorDrawing.Picture p, int[] dataId) {
        String draw = epsImageFromData(sb, p.image(), dataId);
        sb.append("gsave\n[").append(matrix(unitToModel(p))).append("] concat\n").append(draw).append("grestore\n");
    }

    static String eps(VectorDrawing v, int size) {
        Rectangle2D b = v.bounds();
        double s = size / Math.max(b.getWidth(), b.getHeight());
        int pw = (int) Math.ceil(b.getWidth() * s), ph = (int) Math.ceil(b.getHeight() * s);
        StringBuilder sb = new StringBuilder();
        sb.append("%!PS-Adobe-3.0 EPSF-3.0\n%%BoundingBox: 0 0 ").append(pw).append(' ').append(ph).append('\n')
                .append("%%HiResBoundingBox: 0 0 ").append(num(b.getWidth() * s)).append(' ').append(num(b.getHeight() * s)).append('\n')
                .append("%%LanguageLevel: 3\n%%Creator: Corel Gallery\n%%EndComments\n");
        sb.append("gsave\n[").append(exact(s)).append(" 0 0 ").append(exact(-s)).append(' ').append(exact(-b.getX() * s)).append(' ')
                .append(exact((b.getY() + b.getHeight()) * s)).append("] concat\n" + num(VectorDrawing.Pen.MITER_LIMIT) + " setmiterlimit\n");
        epsItems(v.items(), sb, new int[1]);
        sb.append("grestore\nshowpage\n%%EOF\n");
        return sb.toString();
    }
}

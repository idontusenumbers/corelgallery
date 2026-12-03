package gallery.export;

import gallery.drawing.VectorDrawing;

import java.awt.Shape;
import java.awt.geom.AffineTransform;
import java.awt.geom.Area;
import java.awt.geom.Ellipse2D;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * Writes a {@link VectorDrawing} as a placeable Windows Metafile (16-bit WMF), as accurately as the format allows.
 * <ul>
 * <li>The drawing is mapped onto a grid of {@link #GRID} logical units along its longest side, the most 16-bit
 *     coordinates comfortably hold.</li>
 * <li>WMF has no curves: Béziers are flattened to within {@link #FLATNESS} of a unit.</li>
 * <li>WMF has no gradients: a gradient is cut into bands, one per 8-bit colour step (so no colour level is skipped).
 *     Bands are drawn in order, each covering the shape from where it starts to the far end of the gradient (a
 *     half-plane for linear, a disc for radial), so each is painted over the one before.  Abutting bands would let
 *     the background show through the seams in anti-aliasing viewers; overlapping ones cannot.</li>
 * <li>Fills use the even-odd rule, as everywhere else; outlines have round joins and caps, and are drawn before or
 *     after the fill as the drawing says.</li>
 * </ul>
 */
final class WmfWriter {
    private static final int GRID = 30000;
    private static final double FLATNESS = 0.25;
    private static final int PS_SOLID = 0, PS_NULL = 5, BS_SOLID = 0;
    private static final int PS_ENDCAP_SQUARE = 0x100, PS_ENDCAP_FLAT = 0x200, PS_JOIN_BEVEL = 0x1000, PS_JOIN_MITER = 0x2000;

    private final ByteArrayOutputStream body = new ByteArrayOutputStream();
    private int maxRecord, words;
    private final List<Boolean> slots = new ArrayList<>();   // object table: true = in use
    private int maxObjects;
    private long penKey = -1, brushKey = -1;
    private int penSlot = -1, brushSlot = -1;

    private WmfWriter() {}

    /** {@code size}: the longest side's physical length in points (1/72 inch). */
    static byte[] write(VectorDrawing v, int size) throws IOException {
        return new WmfWriter().run(v, size);
    }

    private byte[] run(VectorDrawing v, int size) throws IOException {
        Rectangle2D b = v.bounds();
        double longest = Math.max(b.getWidth(), b.getHeight());
        if (!(longest > 0)) throw new IOException("This drawing is empty");
        double s = GRID / longest;
        int w = (int) Math.max(1, Math.ceil(b.getWidth() * s)), h = (int) Math.max(1, Math.ceil(b.getHeight() * s));
        AffineTransform t = new AffineTransform(s, 0, 0, s, -b.getX() * s, -b.getY() * s);   // both y-down

        rec(0x0103, 8);            // SETMAPMODE MM_ANISOTROPIC
        rec(0x020B, 0, 0);         // SETWINDOWORG y, x
        rec(0x020C, h, w);         // SETWINDOWEXT y, x
        rec(0x0102, 1);            // SETBKMODE TRANSPARENT
        rec(0x0106, 1);            // SETPOLYFILLMODE ALTERNATE (even-odd)

        items(v.items(), t, s);
        rec(0x0000);               // EOF
        return finish(w, h, size);
    }

    /**
     * The area PowerClip contents are clipped to (in WMF units), or null.  WMF has no clip paths, so each shape drawn
     * inside one is intersected with it, outlines as the area they cover; pictures are not clipped.
     */
    private Area clip;

    private void items(List<VectorDrawing.Item> items, AffineTransform t, double s) throws IOException {
        for (VectorDrawing.Item it : items) {
            if (it.picture() != null) { picture(it.picture(), t); continue; }
            if (it.clip() != null) {
                Area saved = clip, a = new Area(t.createTransformedShape(it.clip().path()));
                if (saved != null) a.intersect(saved);
                clip = a;
                try { items(it.clip().contents().items(), t, s); } finally { clip = saved; }
                continue;
            }
            Path2D path = (Path2D) t.createTransformedShape(it.path());
            VectorDrawing.Fill f = it.fill();
            VectorDrawing.Pen pen = it.pen();
            boolean behind = pen != null && pen.behind();
            if (behind) stroke(path, it.path(), pen, t, s);
            if (f.kind() != VectorDrawing.Fill.Kind.NONE) {
                List<VectorDrawing.Stop> st = VectorDrawing.normalizedStops(f);
                if (f.isGradient() && st.size() >= 2) {
                    gradient(path, f, st, it.path().getBounds2D(), t);
                } else {
                    fill(path, f.kind() == VectorDrawing.Fill.Kind.SOLID ? Exporter.opaqueColour(f) : st.isEmpty() ? f.rgb() : st.get(0).rgb());
                }
            }
            if (!behind) stroke(path, it.path(), pen, t, s);
        }
    }

    private byte[] finish(int w, int h, int size) throws IOException {

        // headers
        ByteArrayOutputStream out = new ByteArrayOutputStream(body.size() + 40);
        int inch = (int) Math.max(1, Math.min(65535, Math.round(GRID / (Math.max(size, 1) / 72.0))));
        int[] ph = {0xCDD7, 0x9AC6, 0, 0, 0, w, h, inch, 0, 0};   // key, hmf, bbox l t r b, units per inch, reserved
        int sum = 0;
        for (int x : ph) { le16(out, x); sum ^= x; }
        le16(out, sum);
        int total = 9 + words;
        le16(out, 1); le16(out, 9); le16(out, 0x0300);                // memory metafile, header words, Windows 3.0
        le16(out, total & 0xFFFF); le16(out, total >>> 16);           // file size in words
        le16(out, Math.max(maxObjects, 1));
        le16(out, maxRecord & 0xFFFF); le16(out, maxRecord >>> 16);
        le16(out, 0);
        body.writeTo(out);
        return out.toByteArray();
    }

    // ------------------------------------------------------------ drawing

    private int fillMode = 1;   // ALTERNATE, as set at the start

    private void fill(Shape shape, int rgb) throws IOException {
        // text is non-zero (glyph contours overlap); everything else, and every Area (already resolved), even-odd
        int mode = shape instanceof Path2D p && p.getWindingRule() == Path2D.WIND_NON_ZERO ? 2 : 1;
        if (mode != fillMode && !(clip != null)) { rec(0x0106, mode); fillMode = mode; }
        if (clip != null) {   // inside a PowerClip
            Area a = new Area(shape);
            a.intersect(clip);
            if (a.isEmpty()) return;
            shape = a;
        }
        List<int[]> polys = polygons(shape, true);
        if (polys.isEmpty()) return;
        usePen(PS_NULL, 0, 0);
        useBrush(rgb);
        int n = 0;
        for (int[] p : polys) n += p.length / 2;
        int[] params = new int[1 + polys.size() + 2 * n];
        int k = 0;
        params[k++] = polys.size();
        for (int[] p : polys) params[k++] = p.length / 2;
        for (int[] p : polys) for (int c : p) params[k++] = c;
        rec(0x0538, params);   // POLYPOLYGON
    }

    /**
     * {@code pen}'s outline of {@code shape} ({@code model} in WMF units by {@code t}, scale {@code s}).  Plain outlines
     * are geometric pens with the outline's caps and joins; dashed and calligraphic ones, and outlines inside a
     * PowerClip, are drawn as the area they cover.
     */
    private void stroke(Shape shape, Path2D model, VectorDrawing.Pen pen, AffineTransform t, double s) throws IOException {
        if (pen == null) return;
        if (clip != null || pen.calligraphic() || pen.dash() != null && pen.dash().length > 0) {
            Path2D area = new Path2D.Double(pen.stroke(1 / s).createStrokedShape(model), t);
            area.setWindingRule(Path2D.WIND_NON_ZERO);
            fill(area, pen.rgb());
            return;
        }
        int style = PS_SOLID
                | switch (pen.cap()) { case java.awt.BasicStroke.CAP_SQUARE -> PS_ENDCAP_SQUARE; case java.awt.BasicStroke.CAP_BUTT -> PS_ENDCAP_FLAT; default -> 0; }
                | switch (pen.join()) { case java.awt.BasicStroke.JOIN_BEVEL -> PS_JOIN_BEVEL; case java.awt.BasicStroke.JOIN_MITER -> PS_JOIN_MITER; default -> 0; };
        usePen(style, (int) Math.max(1, Math.min(32767, Math.round(pen.width() * s))), pen.rgb());
        for (int[] p : polygons(shape, false)) {
            // POLYLINE holds at most 65535 points: split long lines, sharing a point so they join up
            int pts = p.length / 2;
            for (int start = 0; start < pts - 1; start += 65534) {
                int cnt = Math.min(65535, pts - start);
                int[] params = new int[1 + 2 * cnt];
                params[0] = cnt;
                System.arraycopy(p, 2 * start, params, 1, 2 * cnt);
                rec(0x0325, params);   // POLYLINE
            }
        }
    }

    /** The gradient as bands, each the shape intersected with everything from the band's start onwards. */
    private void gradient(Path2D shape, VectorDrawing.Fill f, List<VectorDrawing.Stop> st, Rectangle2D modelBounds,
                          AffineTransform t) throws IOException {
        Area area = new Area(shape);
        if (clip != null) area.intersect(clip);
        if (area.isEmpty()) return;
        if (f.isBanded()) {   // wedges, each over the ones before
            double[] c = VectorDrawing.centre(f, modelBounds);
            double reach = 1 + Math.max(1, Math.hypot(Math.max(c[0] - modelBounds.getMinX(), modelBounds.getMaxX() - c[0]),
                    Math.max(c[1] - modelBounds.getMinY(), modelBounds.getMaxY() - c[1])));
            for (VectorDrawing.Band band : VectorDrawing.bands(st, 1e-3)) {
                Path2D w = VectorDrawing.bandRegion(f, modelBounds, Math.max(0, band.pos()), reach);
                if (w == null) continue;
                Area region = new Area(t.createTransformedShape(w));
                region.intersect(area);
                if (!region.isEmpty()) fill(region, band.rgb());
            }
            return;
        }
        Rectangle2D cb = area.getBounds2D();
        boolean radial = f.kind() == VectorDrawing.Fill.Kind.RADIAL;
        double[] g;   // linear: x0 y0 x1 y1 (pos 0 -> 1); radial: cx cy r (pos 0 = outer edge, 1 = centre)
        if (radial) {
            double[] c = VectorDrawing.radialCircle(f, modelBounds);
            Point2D p = t.transform(new Point2D.Double(c[0], c[1]), null);
            g = new double[]{p.getX(), p.getY(), c[2] * t.getScaleX()};
        } else {
            double[] a = VectorDrawing.linearAxis(f, modelBounds);
            Point2D p0 = t.transform(new Point2D.Double(a[0], a[1]), null), p1 = t.transform(new Point2D.Double(a[2], a[3]), null);
            g = new double[]{p0.getX(), p0.getY(), p1.getX(), p1.getY()};
        }
        double span = radial ? g[2] : Math.hypot(g[2] - g[0], g[3] - g[1]);   // units per unit of pos
        if (span < 1e-6) { fill(area, st.get(0).rgb()); return; }

        // bands in pos order: (lo, hi, colour); ±infinity = beyond the first / last stop
        List<double[]> bands = new ArrayList<>();
        bands.add(new double[]{Double.NEGATIVE_INFINITY, st.get(0).pos(), st.get(0).rgb()});
        for (int i = 0; i + 1 < st.size(); i++) {
            double p0 = st.get(i).pos(), p1 = st.get(i + 1).pos();
            int c0 = st.get(i).rgb(), c1 = st.get(i + 1).rgb();
            int steps = Math.max(Math.abs(ch(c0, 16) - ch(c1, 16)), Math.max(Math.abs(ch(c0, 8) - ch(c1, 8)), Math.abs(ch(c0, 0) - ch(c1, 0))));
            steps = (int) Math.max(1, Math.min(steps, (p1 - p0) * span / 2));   // bands at least 2 units wide
            for (int k = 0; k < steps; k++)
                bands.add(new double[]{p0 + (p1 - p0) * k / steps, p0 + (p1 - p0) * (k + 1) / steps, lerp(c0, c1, (k + 0.5) / steps)});
        }
        VectorDrawing.Stop last = st.get(st.size() - 1);
        bands.add(new double[]{last.pos(), Double.POSITIVE_INFINITY, last.rgb()});
        // merge neighbours of the same colour
        List<double[]> merged = new ArrayList<>();
        for (double[] bd : bands) {
            double[] prev = merged.isEmpty() ? null : merged.get(merged.size() - 1);
            if (prev != null && prev[2] == bd[2]) prev[1] = bd[1];
            else merged.add(bd);
        }

        double reach = Math.hypot(cb.getWidth(), cb.getHeight()) + Math.hypot(cb.getCenterX() - g[0], cb.getCenterY() - g[1]) + span;
        for (double[] bd : merged) {
            double lo = bd[0], hi = Double.POSITIVE_INFINITY;   // to the far end: later bands paint over the rest
            Area region = new Area(radial ? ring(g, lo, hi, reach) : strip(g, lo, hi, reach));
            if (!region.getBounds2D().intersects(cb)) continue;
            region.intersect(area);
            if (!region.isEmpty()) fill(region, (int) bd[2]);
        }
    }

    /** Linear: the part of the plane whose pos along the axis is in [lo, hi]. */
    private static Shape strip(double[] g, double lo, double hi, double reach) {
        double dx = g[2] - g[0], dy = g[3] - g[1], len = Math.hypot(dx, dy);
        double ux = dx / len, uy = dy / len, nx = -uy * reach, ny = ux * reach;
        double far = reach / len + 1;
        lo = Math.max(lo, -far);
        hi = Math.min(hi, 1 + far);
        double ax = g[0] + dx * lo, ay = g[1] + dy * lo, bx = g[0] + dx * hi, by = g[1] + dy * hi;
        Path2D.Double p = new Path2D.Double();
        p.moveTo(ax + nx, ay + ny);
        p.lineTo(bx + nx, by + ny);
        p.lineTo(bx - nx, by - ny);
        p.lineTo(ax - nx, ay - ny);
        p.closePath();
        return p;
    }

    /** Radial: the ring whose pos is in [lo, hi], i.e. distance from the centre in [r(1 - hi), r(1 - lo)]. */
    private static Shape ring(double[] g, double lo, double hi, double reach) {
        double r = g[2];
        double outer = lo == Double.NEGATIVE_INFINITY ? reach + r : r * (1 - lo);
        double inner = hi == Double.POSITIVE_INFINITY ? 0 : Math.max(0, r * (1 - hi));
        Area a = new Area(new Ellipse2D.Double(g[0] - outer, g[1] - outer, 2 * outer, 2 * outer));
        if (inner > 0) a.subtract(new Area(new Ellipse2D.Double(g[0] - inner, g[1] - inner, 2 * inner, 2 * inner)));
        return a;
    }

    private static int ch(int rgb, int shift) { return (rgb >> shift) & 255; }

    private static int lerp(int c0, int c1, double u) {
        int r = (int) Math.round(ch(c0, 16) + (ch(c1, 16) - ch(c0, 16)) * u);
        int gr = (int) Math.round(ch(c0, 8) + (ch(c1, 8) - ch(c0, 8)) * u);
        int b = (int) Math.round(ch(c0, 0) + (ch(c1, 0) - ch(c0, 0)) * u);
        return r << 16 | gr << 8 | b;
    }

    /**
     * The shape's sub-paths, flattened, as integer x,y arrays.  {@code forFill}: sub-paths with fewer than 3 points are
     * dropped (they enclose nothing); otherwise closed sub-paths repeat their first point so a polyline closes them.
     */
    private static List<int[]> polygons(Shape shape, boolean forFill) throws IOException {
        List<int[]> out = new ArrayList<>();
        int[] cur = new int[64];
        int n = 0;
        double[] c = new double[6];
        for (PathIterator it = shape.getPathIterator(null, FLATNESS); ; it.next()) {
            boolean done = it.isDone();
            int type = done ? PathIterator.SEG_MOVETO : it.currentSegment(c);
            if (type == PathIterator.SEG_MOVETO || type == PathIterator.SEG_CLOSE) {
                if (type == PathIterator.SEG_CLOSE && !forFill && n >= 2 && (cur[0] != cur[n - 2] || cur[1] != cur[n - 1])) {
                    if (n + 2 > cur.length) cur = java.util.Arrays.copyOf(cur, cur.length * 2);
                    cur[n++] = cur[0];
                    cur[n++] = cur[1];
                }
                if (n >= (forFill ? 6 : 4)) {
                    if (forFill && n / 2 > 65535) throw new IOException("A shape has too many points for WMF");
                    out.add(java.util.Arrays.copyOf(cur, n));
                }
                if (type == PathIterator.SEG_CLOSE) {
                    // the next segment, if not a move, starts again at the sub-path's first point
                    int x0 = cur[0], y0 = cur[1];
                    n = 0;
                    cur[n++] = x0;
                    cur[n++] = y0;
                    continue;
                }
                n = 0;
                if (done) break;
            }
            int x = clamp(c[0]), y = clamp(c[1]);
            if (n >= 2 && cur[n - 2] == x && cur[n - 1] == y) continue;   // repeated after rounding
            if (n + 2 > cur.length) cur = java.util.Arrays.copyOf(cur, cur.length * 2);
            cur[n++] = x;
            cur[n++] = y;
        }
        return out;
    }

    private static int clamp(double v) { return (int) Math.max(-32768, Math.min(32767, Math.round(v))); }

    /**
     * A picture as STRETCHDIB: a 1-bit picture as a 1-bit DIB with its two colours, any other as 24-bit.  WMF places
     * bitmaps in an upright rectangle (from the picture's corners) and has no transparency (transparent pixels, which no
     * picture on the discs has, become white).
     */
    private void picture(VectorDrawing.Picture p, AffineTransform t) {
        java.awt.image.BufferedImage img = p.image();
        int w = img.getWidth(), h = img.getHeight();
        AffineTransform m = new AffineTransform(t);
        m.concatenate(p.toModel());
        Point2D a = m.transform(new Point2D.Double(0, 0), null), b = m.transform(new Point2D.Double(w, h), null);
        int x0 = clamp(a.getX()), y0 = clamp(a.getY()), dw = clamp(b.getX()) - x0, dh = clamp(b.getY()) - y0;
        if (dw == 0 || dh == 0) return;
        boolean mono = img.getType() == java.awt.image.BufferedImage.TYPE_BYTE_BINARY
                && img.getColorModel() instanceof java.awt.image.IndexColorModel icm && icm.getMapSize() == 2;
        int bpp = mono ? 1 : 24, stride = ((w * bpp + 31) / 32) * 4;
        ByteArrayOutputStream dib = new ByteArrayOutputStream(40 + 8 + stride * h);
        int[] header = {40, w, h};
        for (int v : header) le32(dib, v);
        le16(dib, 1);
        le16(dib, bpp);
        le32(dib, 0);                      // BI_RGB
        le32(dib, stride * h);
        le32(dib, 0); le32(dib, 0);        // resolution
        le32(dib, mono ? 2 : 0); le32(dib, 0);
        if (mono) {
            java.awt.image.IndexColorModel icm = (java.awt.image.IndexColorModel) img.getColorModel();
            for (int i = 0; i < 2; i++) {
                int c = (icm.getRGB(i) >>> 24) == 0 ? 0xFFFFFF : icm.getRGB(i);
                dib.write(c & 0xff); dib.write((c >> 8) & 0xff); dib.write((c >> 16) & 0xff); dib.write(0);
            }
            byte[] bits = ((java.awt.image.DataBufferByte) img.getRaster().getDataBuffer()).getData();
            int rowBytes = (w + 7) / 8;
            byte[] row = new byte[stride];
            for (int y = h - 1; y >= 0; y--) {     // DIB rows bottom first
                System.arraycopy(bits, y * rowBytes, row, 0, rowBytes);
                dib.write(row, 0, stride);
            }
        } else {
            int[] px = new int[w];
            byte[] row = new byte[stride];
            for (int y = h - 1; y >= 0; y--) {
                img.getRGB(0, y, w, 1, px, 0, w);
                for (int x = 0; x < w; x++) {
                    int c = (px[x] >>> 24) == 0 ? 0xFFFFFF : px[x];
                    row[3 * x] = (byte) c; row[3 * x + 1] = (byte) (c >> 8); row[3 * x + 2] = (byte) (c >> 16);
                }
                dib.write(row, 0, stride);
            }
        }
        byte[] bytes = dib.toByteArray();
        int[] params = new int[11 + (bytes.length + 1) / 2];
        int k = 0;
        params[k++] = 0x0020; params[k++] = 0x00CC;   // SRCCOPY
        params[k++] = 0;                              // DIB_RGB_COLORS
        params[k++] = h; params[k++] = w; params[k++] = 0; params[k++] = 0;   // source height, width, y, x
        params[k++] = dh & 0xFFFF; params[k++] = dw & 0xFFFF; params[k++] = y0 & 0xFFFF; params[k++] = x0 & 0xFFFF;
        for (int i = 0; i < bytes.length; i += 2) params[k++] = (bytes[i] & 0xff) | (i + 1 < bytes.length ? (bytes[i + 1] & 0xff) << 8 : 0);
        rec(0x0F43, params);                          // STRETCHDIB
    }

    private static void le32(ByteArrayOutputStream o, int v) { le16(o, v & 0xFFFF); le16(o, v >>> 16); }

    // ------------------------------------------------------------ GDI objects

    private void usePen(int style, int width, int rgb) throws IOException {
        long key = (long) style << 48 | (long) width << 24 | (style == PS_NULL ? 0 : rgb & 0xFFFFFF);
        if (key == penKey) return;
        int slot = alloc();
        rec(0x02FA, style, width, 0, colorLo(rgb), colorHi(rgb));   // CREATEPENINDIRECT
        rec(0x012D, slot);                                           // SELECTOBJECT
        if (penSlot >= 0) free(penSlot);
        penSlot = slot;
        penKey = key;
    }

    private void useBrush(int rgb) throws IOException {
        long key = rgb & 0xFFFFFF;
        if (key == brushKey) return;
        int slot = alloc();
        rec(0x02FC, BS_SOLID, colorLo(rgb), colorHi(rgb), 0);       // CREATEBRUSHINDIRECT
        rec(0x012D, slot);
        if (brushSlot >= 0) free(brushSlot);
        brushSlot = slot;
        brushKey = key;
    }

    /** COLORREF 0x00BBGGRR, as two words. */
    private static int colorLo(int rgb) { return ch(rgb, 8) << 8 | ch(rgb, 16); }
    private static int colorHi(int rgb) { return ch(rgb, 0); }

    /** The lowest free slot in the object table, as GDI assigns them. */
    private int alloc() {
        int i = slots.indexOf(false);
        if (i < 0) { i = slots.size(); slots.add(true); } else slots.set(i, true);
        maxObjects = Math.max(maxObjects, slots.size());
        return i;
    }

    private void free(int slot) throws IOException {
        rec(0x01F0, slot);   // DELETEOBJECT (it is no longer selected)
        slots.set(slot, false);
    }

    // ------------------------------------------------------------ records

    private void rec(int function, int... params) {
        long size = 3L + params.length;
        if (size > 0x7FFFFFFFL) throw new IllegalStateException("record too large");
        le16(body, (int) (size & 0xFFFF));
        le16(body, (int) (size >>> 16));
        le16(body, function);
        for (int p : params) le16(body, p);
        maxRecord = (int) Math.max(maxRecord, size);
        words += (int) size;
    }

    private static void le16(ByteArrayOutputStream o, int v) {
        o.write(v & 0xFF);
        o.write((v >>> 8) & 0xFF);
    }
}

package gallery.codec;

import gallery.drawing.VectorDrawing;

import java.awt.BasicStroke;
import java.awt.Color;
import java.awt.Font;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.util.*;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Decoder for Corel Gallery .CCX files: a RIFF "CDRX" container holding a zlib-compressed 16-bit
 * CMX ("Corel Binary Meta File") page stream plus resource tables, and a 96x96 8-bit preview bitmap.
 * Layouts were worked out from the discs themselves (validated against ~900 files: every record
 * length computed from these layouts matches the declared length).
 *
 * <pre>
 * RIFF 'CDRX'
 *   cont  header (file id, bounding box, instruction count)
 *   ccmm  index offsets
 *   DISP  preview: u32 tag, BITMAPINFOHEADER, 256 x BGRA palette, 8-bit rows bottom-up
 *   pack  u32 uncompressedSize, 'CPng', u32 flags, zlib stream  ->  page chunk + resource tables
 * page chunk: 'page' u32 size, then instructions
 *   instruction: u16 size, s16 code, payload  (size 0xFFFF => u32 size follows, then s16 code)
 *     -9 BeginPage (bbox)   -67 PolyCurve   -111 JumpAbsolute (u32 file offset)
 *     -69 DrawImage, -72/-73 text group, -85 SetCharStyle, -65 DrawChars  (-11/-12 layer: ignored, -13/-14 group: kept for exports)
 *   PolyCurve payload: u8 mask (1=fill, 2=outline)
 *     fill:    u16 type; 1 uniform = u16 colour, u16 screen; 2 fountain = 18 header bytes, u16 n, n x (u16 colour, u16 pos%)
 *              fountain header (as libcdr reads it): u16 type (0 linear, 1 radial, 2 conical, 3 square), u16 screen,
 *              u16 edge pad %, s16 angle (tenths of a degree), 2 bytes, s16 centre x %, s16 centre y % (of the box,
 *              y up), u16 steps, u16 blend mode (0 two-colour, 1/2 rainbow, 3 custom)
 *     outline: u16 outline index
 *     u16 n, n x (s16 x, s16 y), n x u8 node type, 4 x s16 bbox   (record padded to even length)
 *     node type: bits 0xC0 = 00 move, 40 line, 80 cubic start (+ two 0xC0 points), 08 = closed subpath
 * resource tables after the page chunk: rclr (colours), rpen (pens), rotl (outlines), ...
 * </pre>
 */
public final class CcxDecoder {
    private CcxDecoder() {}

    private static int u16(byte[] d, int o) { return (d[o] & 0xff) | (d[o + 1] & 0xff) << 8; }
    private static int s16(byte[] d, int o) { return (short) u16(d, o); }
    private static long u32(byte[] d, int o) { return u16(d, o) | (long) u16(d, o + 2) << 16; }
    private static int s32(byte[] d, int o) { return (int) u32(d, o); }

    private record Chunk(String tag, int dataOff, int len) {}

    private static List<Chunk> chunks(byte[] d, int pos, int end) {
        List<Chunk> out = new ArrayList<>();
        while (pos + 8 <= end) {
            String tag = tag(d, pos);
            long len = u32(d, pos + 4);
            if (len < 0 || pos + 8 + len > end) { out.add(new Chunk(tag, pos + 8, (int) Math.max(0, end - pos - 8))); break; }
            out.add(new Chunk(tag, pos + 8, (int) len));
            pos += 8 + (int) len + ((int) len & 1);
        }
        return out;
    }

    private static final String[] TAGS = {"cont", "ccmm", "DISP", "pack", "page", "rclr", "rpen", "rotl", "rdot", "rarr", "rscr", "rott", "indx", "LIST"};

    /** A chunk's four-character tag (the common ones without allocating). */
    private static String tag(byte[] d, int p) {
        for (String t : TAGS)
            if (d[p] == t.charAt(0) && d[p + 1] == t.charAt(1) && d[p + 2] == t.charAt(2) && d[p + 3] == t.charAt(3)) return t;
        return new String(d, p, 4, java.nio.charset.StandardCharsets.ISO_8859_1);
    }

    /** Whether a 'proc' chunk (a procedure: a group of records, or a fill's tile art) starts at {@code p}. */
    private static boolean isProc(byte[] d, int p) {
        return p + 4 <= d.length && d[p] == 'p' && d[p + 1] == 'r' && d[p + 2] == 'o' && d[p + 3] == 'c';
    }

    /**
     * A matrix at {@code q} (u16 type; if > 1, six little-endian doubles a, b, c, d, tx, ty: x' = a x + c y + tx,
     * y' = b x + d y + ty), or the identity; null when truncated.
     */
    private static AffineTransform matrix(byte[] d, int q, int end) {
        if (u16(d, q) <= 1) return new AffineTransform();
        if (q + 50 > end) return null;
        return new AffineTransform(dbl(d, q + 2), dbl(d, q + 10), dbl(d, q + 18), dbl(d, q + 26), dbl(d, q + 34), dbl(d, q + 42));
    }

    private static boolean isRiff(byte[] d, int len) {
        return len > 12 && d[0] == 'R' && d[1] == 'I' && d[2] == 'F' && d[3] == 'F';
    }

    private static Map<String, Chunk> topLevel(byte[] d, int len) throws IOException {
        if (!isRiff(d, len)) throw new IOException("Not a RIFF file");
        Map<String, Chunk> m = new LinkedHashMap<>();
        for (Chunk c : chunks(d, 12, len)) m.putIfAbsent(c.tag(), c);
        return m;
    }

    /**
     * Working buffers for decoding: a reusable Inflater and page buffer.  Keep one per thread to decode many files
     * without garbage; {@link #close()} it when done.
     */
    public static final class Scratch implements AutoCloseable {
        private final Inflater inflater = new Inflater();
        private byte[] page;
        private final CompactDrawing.Builder builder = new CompactDrawing.Builder();

        /** {@code reusable}: keep a buffer that grows to fit (for many files); otherwise size it to each file. */
        public Scratch(boolean reusable) { page = new byte[reusable ? 1 << 16 : 0]; }

        private void ensure(int n) { if (page.length < n) page = Arrays.copyOf(page, Math.max(n, page.length + (page.length >> 1))); }

        @Override public void close() { inflater.end(); }
    }

    /** Receives the decoded shapes in painter's order.  Raw CMX coordinates: y points up. */
    interface Sink {
        /** A shape with up to {@code nodes} nodes starts. */
        void begin(VectorDrawing.Fill fill, VectorDrawing.Pen pen, int nodes);
        void moveTo(int x, int y);
        void lineTo(int x, int y);
        void curveTo(int x1, int y1, int x2, int y2, int x3, int y3);
        void closePath();
        void end();
        /** An embedded bitmap, in drawing order with the shapes. */
        void image(VectorDrawing.Picture picture);
        /** A PowerClip's contents, clipped to its container's outline. */
        void clip(VectorDrawing.Clip clip);
        /** A shape given as a path in drawing coordinates (y down): text, whose outlines need more than whole units. */
        void shape(Path2D path, VectorDrawing.Fill fill, VectorDrawing.Pen pen);
        /** Union of the shapes' bounds (y down), or null if there are none. */
        Rectangle2D contentBounds();
        /** A group (CorelDRAW's BeginGroup, or a text object) starts: what follows until its {@link #endGroup} belongs to it. */
        default void beginGroup() {}
        default void endGroup() {}
    }

    /**
     * What {@code n} shapes show, as one box, so nothing is cropped and there is no margin: each shape's exact box
     * grown by half its outline's width, then, for mitred, square-ended and calligraphic outlines at the edge (whose
     * corners, ends and nib reach further: THERM_CD by 7%), the exact outline.  Exact curve bounds are costly, so a
     * shape is measured exactly only when its control-point box ({@code hull}, which holds the curve) is not already
     * inside the box so far; the biggest goes first.  {@code shape(i)} may reuse one path object between calls.
     */
    static Rectangle2D shown(int n, java.util.function.IntFunction<Rectangle2D> hull, java.util.function.IntFunction<java.awt.Shape> shape,
                             java.util.function.IntFunction<VectorDrawing.Pen> pen) {
        Rectangle2D[] box = new Rectangle2D[n];
        int big = 0;   // the biggest goes first: most others then lie inside it
        for (int i = 0; i < n; i++) {
            box[i] = grown(hull.apply(i), pen.apply(i));
            if (box[i].getWidth() * box[i].getHeight() > box[big].getWidth() * box[big].getHeight()) big = i;
        }
        Rectangle2D u = null;
        for (int k = -1; k < n; k++) {
            int i = k < 0 ? big : k;
            if (n == 0 || k == big || u != null && inside(box[i], u)) continue;
            box[i] = grown(shape.apply(i).getBounds2D(), pen.apply(i));
            u = u == null ? box[i] : u.createUnion(box[i]);
        }
        if (u == null) return null;
        Rectangle2D all = (Rectangle2D) u.clone();
        for (int i = 0; i < n; i++) {
            VectorDrawing.Pen p = pen.apply(i);
            if (p == null || p.join() != BasicStroke.JOIN_MITER && p.cap() != BasicStroke.CAP_SQUARE && !p.calligraphic()) continue;
            double reach = p.drawnWidth() * VectorDrawing.Pen.MITER_LIMIT / 2;   // how far a corner may stick out
            Rectangle2D b = box[i];
            if (b.getMinX() - reach < all.getMinX() || b.getMaxX() + reach > all.getMaxX() || b.getMinY() - reach < all.getMinY()
                    || b.getMaxY() + reach > all.getMaxY())
                u.add(p.stroke(0).createStrokedShape(shape.apply(i)).getBounds2D());
        }
        // out to whole units: the two path forms (full and compact) stroke a hair apart, and thumbnails must match
        double x0 = Math.floor(u.getMinX()), y0 = Math.floor(u.getMinY());
        return new Rectangle2D.Double(x0, y0, Math.ceil(u.getMaxX()) - x0, Math.ceil(u.getMaxY()) - y0);
    }

    private static Rectangle2D grown(Rectangle2D b, VectorDrawing.Pen pen) {
        double h = pen == null ? 0 : pen.drawnWidth() / 2;
        return new Rectangle2D.Double(b.getX() - h, b.getY() - h, b.getWidth() + 2 * h, b.getHeight() + 2 * h);
    }

    /** Whether {@code a} lies within {@code b}, edges included (flat boxes too). */
    private static boolean inside(Rectangle2D a, Rectangle2D b) {
        return a.getMinX() >= b.getMinX() && a.getMaxX() <= b.getMaxX() && a.getMinY() >= b.getMinY() && a.getMaxY() <= b.getMaxY();
    }

    /** The box of a path's points, control points included: holds the path, and is cheap. */
    static Rectangle2D hull(java.awt.Shape s) {
        double[] c = new double[6];
        double x0 = Double.MAX_VALUE, y0 = Double.MAX_VALUE, x1 = -Double.MAX_VALUE, y1 = -Double.MAX_VALUE;
        for (java.awt.geom.PathIterator it = s.getPathIterator(null); !it.isDone(); it.next()) {
            int t = it.currentSegment(c), k = t == java.awt.geom.PathIterator.SEG_CUBICTO ? 3 : t == java.awt.geom.PathIterator.SEG_QUADTO ? 2
                    : t == java.awt.geom.PathIterator.SEG_CLOSE ? 0 : 1;
            for (int j = 0; j < k; j++) {
                x0 = Math.min(x0, c[2 * j]); x1 = Math.max(x1, c[2 * j]);
                y0 = Math.min(y0, c[2 * j + 1]); y1 = Math.max(y1, c[2 * j + 1]);
            }
        }
        return x0 > x1 ? new Rectangle2D.Double() : new Rectangle2D.Double(x0, y0, x1 - x0, y1 - y0);
    }

    /** Builds a VectorDrawing: one Path2D per shape. */
    private static final class PathSink implements Sink {
        final List<VectorDrawing.Item> items = new ArrayList<>();
        /** Closed groups, and where the open ones start (innermost last). */
        private final List<VectorDrawing.Group> groups = new ArrayList<>();
        private final java.util.ArrayDeque<Integer> open = new java.util.ArrayDeque<>();
        private Path2D.Double path;
        private VectorDrawing.Fill fill;
        private VectorDrawing.Pen pen;

        @Override public void begin(VectorDrawing.Fill f, VectorDrawing.Pen p, int nodes) {
            fill = f;
            pen = p;
            path = new Path2D.Double(Path2D.WIND_EVEN_ODD, nodes + 8);   // sized up front: no regrowing
        }
        @Override public void moveTo(int x, int y) { path.moveTo(x, -y); }
        @Override public void lineTo(int x, int y) { path.lineTo(x, -y); }
        @Override public void curveTo(int x1, int y1, int x2, int y2, int x3, int y3) { path.curveTo(x1, -y1, x2, -y2, x3, -y3); }
        @Override public void closePath() { path.closePath(); }
        @Override public void end() { items.add(new VectorDrawing.Item(path, fill, pen)); }
        @Override public void image(VectorDrawing.Picture picture) { items.add(VectorDrawing.Item.of(picture)); }
        @Override public void clip(VectorDrawing.Clip clip) { items.add(VectorDrawing.Item.of(clip)); }
        @Override public void shape(Path2D path, VectorDrawing.Fill fill, VectorDrawing.Pen pen) { items.add(new VectorDrawing.Item(path, fill, pen)); }
        @Override public Rectangle2D contentBounds() {
            return shown(items.size(), i -> hull(items.get(i).path()), i -> items.get(i).path(), i -> items.get(i).pen());
        }
        @Override public void beginGroup() { open.push(items.size()); }
        @Override public void endGroup() {
            if (open.isEmpty()) return;   // an end without a start: ignored
            int from = open.pop();
            if (items.size() > from) groups.add(new VectorDrawing.Group(from, items.size()));
        }

        /** The drawing so far, its groups included (any still open end with the last item). */
        VectorDrawing drawing(Rectangle2D bounds) {
            while (!open.isEmpty()) endGroup();
            // outer before inner where two start together, as the writers open them
            List<VectorDrawing.Group> g = new ArrayList<>(groups);
            g.sort(java.util.Comparator.comparingInt(VectorDrawing.Group::from).thenComparing(x -> -x.to()));
            return new VectorDrawing(bounds, items, g);
        }
    }

    /** Decompresses the page chunk (with the resource tables following it) into {@code s.page}; returns its length. */
    private static int pageBlock(byte[] d, int len, Map<String, Chunk> top, Scratch s) throws IOException {
        Chunk pack = top.get("pack");
        if (pack != null) {
            if (pack.len() < 13) throw new IOException("Truncated pack chunk");
            Inflater inf = s.inflater;
            inf.reset();
            inf.setInput(d, pack.dataOff() + 12, pack.len() - 12);
            long expect = u32(d, pack.dataOff());
            s.ensure((int) Math.min(Math.max(expect, 1024), 1 << 26));
            int n = 0;
            try {
                while (!inf.finished()) {
                    if (n == s.page.length) {
                        if (n > (1 << 27)) throw new IOException("Page data too large");
                        s.ensure(n * 2);
                    }
                    int k = inf.inflate(s.page, n, s.page.length - n);
                    if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                    n += k;
                }
            } catch (DataFormatException e) {
                throw new IOException("Corrupt compressed page data", e);
            }
            return n;
        }
        Chunk page = top.get("page");
        if (page != null) {
            int from = page.dataOff() - 8, n = len - from;
            s.ensure(n);
            System.arraycopy(d, from, s.page, 0, n);
            return n;
        }
        throw new IOException("No page data in file");
    }

    // ------------------------------------------------------------------ resource tables

    private static int rgb(double r, double g, double b) {
        return (int) Math.round(r) << 16 | (int) Math.round(g) << 8 | (int) Math.round(b);
    }

    private static int[] pantones;

    /**
     * A Pantone colour: its number's RGB from the table measured from Corel's previews (resource pantone.tsv; a number
     * not in it takes a listed one at most 2 away, as neighbouring numbers are similar colours, else grey), mixed with
     * white by the tint (percent).  CorelDRAW numbers its Pantone palette differently from libcdr's table, and the
     * discs carry only the Hexachrome palette, so the colours were measured: see STATUS.md.
     */
    private static int pantone(int number, int tint) {
        int[] table = pantoneTable();
        int rgb = 0x808080;
        for (int d = 0; d <= 2; d++) {
            if (number - d >= 0 && number - d < table.length && table[number - d] >= 0) { rgb = table[number - d]; break; }
            if (number + d < table.length && table[number + d] >= 0) { rgb = table[number + d]; break; }
        }
        return VectorDrawing.mix(0xFFFFFF, rgb, Math.min(100, tint) / 100.0);
    }

    /** Pantone number -> RGB, -1 where the table has none. */
    private static synchronized int[] pantoneTable() {
        if (pantones != null) return pantones;
        List<Integer> table = new ArrayList<>();   // without the resource: every Pantone colour grey at its tint
        for (String[] f : gallery.Tsv.rows(CcxDecoder.class, "pantone.tsv")) {
            int number = Integer.parseInt(f[0]);
            while (table.size() <= number) table.add(-1);
            table.set(number, Integer.parseInt(f[1], 16));
        }
        return pantones = table.stream().mapToInt(Integer::intValue).toArray();
    }

    /** How CMYK colours become RGB: two looks of Corel's own, which disagree (see STATUS.md, Colour models). */
    public enum CmykLook {
        /** As the Gallery viewer drew them: R = 255 * (1 - C - K), bright and saturated (Corel's exports agree). */
        VIEWER,
        /** As CorelDRAW drew them, simulating SWOP print: more muted (100C 100M is deep purple, not pure blue). */
        CORELDRAW
    }

    private static volatile CmykLook cmykLook = CmykLook.VIEWER;
    private static int[] corelCmyk;   // CorelDRAW's look: a 9^4 grid, C slowest, from cmyk-coreldraw.tsv

    /** Sets the CMYK look for every decode from now on (drawings already decoded keep theirs). */
    public static void setCmykLook(CmykLook look) { cmykLook = look == null ? CmykLook.VIEWER : look; }

    public static CmykLook cmykLook() { return cmykLook; }

    private static synchronized int[] corelCmykTable() {
        if (corelCmyk != null) return corelCmyk;
        int[] t = gallery.Tsv.rows(CcxDecoder.class, "cmyk-coreldraw.tsv").stream().flatMap(Arrays::stream)
                .mapToInt(v -> Integer.parseInt(v, 16)).toArray();
        return corelCmyk = t.length == 9 * 9 * 9 * 9 ? t : new int[0];
    }

    /** CorelDRAW's look: the grid interpolated multilinearly at (c, m, y, k), each 0..1; -1 without the table. */
    private static int corelCmyk(double c, double m, double y, double k) {
        int[] t = corelCmykTable();
        if (t.length == 0) return -1;
        double[] v = {c, m, y, k};
        int[] i0 = new int[4];
        double[] fr = new double[4];
        for (int a = 0; a < 4; a++) {
            double p = Math.min(1, Math.max(0, v[a])) * 8;
            i0[a] = Math.min(7, (int) p);
            fr[a] = p - i0[a];
        }
        double r = 0, g = 0, b = 0;
        for (int corner = 0; corner < 16; corner++) {
            double w = 1;
            int node = 0;
            for (int a = 0; a < 4; a++) {
                int bit = corner >> (3 - a) & 1;
                w *= bit == 1 ? fr[a] : 1 - fr[a];
                node = node * 9 + i0[a] + bit;
            }
            if (w == 0) continue;
            int rgb = t[node];
            r += w * (rgb >> 16 & 255);
            g += w * (rgb >> 8 & 255);
            b += w * (rgb & 255);
        }
        return rgb(r, g, b);
    }

    /**
     * A rainbow blend from {@code a} to {@code b}: the hue turns round the colour wheel ({@code increasing} hue, or
     * decreasing), saturation and brightness blend straight, as 37 stops.
     */
    private static List<VectorDrawing.Stop> rainbow(int a, int b, boolean increasing) {
        float[] ha = Color.RGBtoHSB(a >> 16 & 255, a >> 8 & 255, a & 255, null), hb = Color.RGBtoHSB(b >> 16 & 255, b >> 8 & 255, b & 255, null);
        double turn = hb[0] - ha[0];
        if (increasing && turn < 0) turn += 1;
        if (!increasing && turn > 0) turn -= 1;
        List<VectorDrawing.Stop> out = new ArrayList<>();
        for (int i = 0; i <= 36; i++) {
            double t = i / 36.0;
            double h = ha[0] + turn * t;
            out.add(new VectorDrawing.Stop((int) Math.round(100 * t), Color.HSBtoRGB((float) (h - Math.floor(h)),
                    (float) (ha[1] + (hb[1] - ha[1]) * t), (float) (ha[2] + (hb[2] - ha[2]) * t)) & 0xFFFFFF));
        }
        return out;
    }

    /** An HSB colour (9 on the discs), as libcdr converts it: hue in degrees, saturation and brightness 0..255. */
    private static int hsb(int hue, int sat, int bri) {
        double h = hue % 360, s = sat / 255.0, v = bri / 255.0;
        double r, g, b;   // each channel's share of the pure hue
        if (h < 120) { r = (120 - h) / 60; g = h / 60; b = 0; }
        else if (h < 240) { r = 0; g = (240 - h) / 60; b = (h - 120) / 60; }
        else { r = (h - 240) / 60; g = 0; b = (360 - h) / 60; }
        return rgb(Math.min(255, 255 * (1 - s + s * Math.min(1, r)) * v), Math.min(255, 255 * (1 - s + s * Math.min(1, g)) * v),
                Math.min(255, 255 * (1 - s + s * Math.min(1, b)) * v));
    }

    private static int cmyk(int c, int m, int y, int k, int max) {
        double cc = Math.min(1, (double) c / max), mm = Math.min(1, (double) m / max);
        double yy = Math.min(1, (double) y / max), kk = Math.min(1, (double) k / max);
        if (cmykLook == CmykLook.CORELDRAW) {
            int rgb = corelCmyk(cc, mm, yy, kk);
            if (rgb >= 0) return rgb;
        }
        // Corel's own conversion adds the black instead of multiplying: R = 255 * (1 - C - K), verified against its exports
        return rgb(255 * Math.max(0, 1 - cc - kk), 255 * Math.max(0, 1 - mm - kk), 255 * Math.max(0, 1 - yy - kk));
    }

    private static int[] colours(byte[] t, Chunk tc) throws IOException {
        if (tc == null || tc.len() < 2) return new int[0];
        int end = tc.dataOff() + tc.len();
        int n = u16(t, tc.dataOff()), q = tc.dataOff() + 2;
        int[] out = new int[n];
        // model 3 is CMYK 0..255, but a few files hold percentages under it (Tako: black outlines would be 39% grey);
        // only a value over 100 proves the 0..255 scale, so a file with none is read as percent
        boolean scale255 = false;
        for (int i = 0, p = q; i < n && p + 6 <= end; i++, p += 2 + colourSize(t[p] & 0xff))
            if ((t[p] & 0xff) == 3) for (int j = 0; j < 4; j++) scale255 |= (t[p + 2 + j] & 0xff) > 100;
        for (int i = 0; i < n; i++) {
            if (q + 2 > end) throw new IOException("Truncated colour table");
            int model = t[q] & 0xff;
            q += 2;                                      // model, palette
            if (q + colourSize(model) > end) throw new IOException("Truncated colour table");
            out[i] = switch (model) {
                case 5 -> (t[q] & 0xff) << 16 | (t[q + 1] & 0xff) << 8 | (t[q + 2] & 0xff);   // RGB
                case 1 -> pantone(u16(t, q), u16(t, q + 2));                                   // u16 number, u16 tint (%)
                case 6 -> hsb(u16(t, q), t[q + 2] & 0xff, t[q + 3] & 0xff);                    // u16 hue (degrees), u8 s, u8 b
                default -> cmyk(t[q] & 0xff, t[q + 1] & 0xff, t[q + 2] & 0xff, t[q + 3] & 0xff,   // 2: percent; 3: 0..255
                        model == 3 && scale255 ? 255 : 100);
            };
            q += colourSize(model);
        }
        if (colourProbe) for (int i = 0; i < n; i++) out[i] = COLOUR_PROBE | Math.min(i, 0xFFFFF);
        return out;
    }

    /** A colour's value bytes after its model and palette bytes: 3 for RGB, else 4. */
    private static int colourSize(int model) { return model == 5 ? 3 : 4; }

    /** The marker bit set on every colour while {@link #setColourProbe} is on; the low 20 bits are the 'rclr' index (0-based). */
    public static final int COLOUR_PROBE = 0x1000000;
    private static volatile boolean colourProbe;

    /**
     * For the colour-measuring tools only: while on, every colour decodes as {@link #COLOUR_PROBE} | its index in the
     * file's colour table, so a tool can tell which shapes carry which table entry (and read the entry itself).
     * Rendering such a drawing is meaningless; read the markers from the items.
     */
    public static void setColourProbe(boolean on) { colourProbe = on; }

    private static double dbl(byte[] d, int o) {
        return Double.longBitsToDouble(u32(d, o) | u32(d, o + 4) << 32);
    }

    /** An arrowhead ('rarw'): its outline in arrow units (tip at the origin pointing along +x, y down), and how far the line stops short of the tip. */
    private record Arrow(Path2D shape, BitSet closed, int pullback) {}

    /**
     * The outlines ('rotl', six u16 refs each, as libcdr reads them: line style, screen, colour, arrowheads, pen, dash),
     * each as a Pen, 0-based.  Line styles ('rott', 2 bytes): u8 spec (1 none, 2 solid, 4 dashed; 0x20 scales with the
     * object), u8 caps (low nibble: 0 butt, 1 round, 2 square) and joins (high nibble: 0 miter, 1 round, 2 bevel).
     * Dashes ('rdot'): u16 n, n x u16 lengths in line widths, dash and gap alternately.  Pens ('rpen'): u16 width,
     * u16 aspect (%), s16 angle (0.1 degree), 2 bytes, matrix (u16 type; if > 1, six LE doubles) for pens that scale
     * with the object, whose outline is also drawn behind the fill.  Arrowheads ('rota', u16 start and end arrow per
     * entry) refer to arrows ('rarw': u16 n, n x (s16 x, s16 y), n node types, u16 pullback).
     */
    private static VectorDrawing.Pen[] pens(byte[] t, Map<String, Chunk> tab, int[] cols, Map<VectorDrawing.Pen, Arrow[]> arrowsOut,
                                            Map<Integer, Integer> widthFixes) throws IOException {
        Chunk rotl = tab.get("rotl");
        if (rotl == null || rotl.len() < 2) return new VectorDrawing.Pen[0];
        // line styles
        Chunk rott = tab.get("rott");
        int nStyles = rott == null || rott.len() < 2 ? 0 : Math.min(u16(t, rott.dataOff()), (rott.len() - 2) / 2);
        // dashes
        List<float[]> dashes = new ArrayList<>();
        Chunk rdot = tab.get("rdot");
        if (rdot != null && rdot.len() >= 2) {
            int q = rdot.dataOff() + 2, end = rdot.dataOff() + rdot.len();
            for (int i = 0, n = u16(t, rdot.dataOff()); i < n && q + 2 <= end; i++) {
                int k = u16(t, q);
                if (q + 2 + 2L * k > end) break;
                float[] d = new float[k];
                for (int j = 0; j < k; j++) d[j] = u16(t, q + 2 + 2 * j);
                dashes.add(d);
                q += 2 + 2 * k;
            }
        }
        // pens: {width, aspect, angle, matrix a b c d (CMX, y up), has matrix}
        List<double[]> pens = new ArrayList<>();
        Chunk rpen = tab.get("rpen");
        if (rpen != null && rpen.len() >= 2) {
            int q = rpen.dataOff() + 2, end = rpen.dataOff() + rpen.len();
            for (int i = 0, n = u16(t, rpen.dataOff()); i < n; i++) {
                if (q + 10 > end) throw new IOException("Truncated pen table");
                double[] pn = {widthFixes.getOrDefault(u16(t, q), u16(t, q)), u16(t, q + 2), s16(t, q + 4), 1, 0, 0, 1, 0};
                if (u16(t, q + 8) > 1) {
                    if (q + 58 > end) throw new IOException("Truncated pen table");
                    pn[3] = dbl(t, q + 10); pn[4] = dbl(t, q + 18); pn[5] = dbl(t, q + 26); pn[6] = dbl(t, q + 34);
                    pn[7] = 1;
                    q += 48;
                }
                q += 10;
                pens.add(pn);
            }
        }
        // arrowheads
        List<int[]> heads = new ArrayList<>();
        Chunk rota = tab.get("rota");
        if (rota != null && rota.len() >= 2)
            for (int i = 0, n = Math.min(u16(t, rota.dataOff()), (rota.len() - 2) / 4); i < n; i++)
                heads.add(new int[]{u16(t, rota.dataOff() + 2 + 4 * i), u16(t, rota.dataOff() + 4 + 4 * i)});
        List<Arrow> shapes = new ArrayList<>();
        Chunk rarw = tab.get("rarw");
        if (rarw != null)
            for (int q = rarw.dataOff(), end = rarw.dataOff() + rarw.len(); q + 2 <= end; ) {
                int k = u16(t, q);
                if (k == 0 || q + 4 + 5L * k > end) break;
                shapes.add(arrow(t, q + 2, k, u16(t, q + 2 + 5 * k)));
                q += 4 + 5 * k;
            }
        int o = rotl.dataOff(), n = Math.min(u16(t, o), (rotl.len() - 2) / 12);
        VectorDrawing.Pen[] out = new VectorDrawing.Pen[n];
        for (int i = 0; i < n; i++) {
            int e = o + 2 + 12 * i;
            int ls = u16(t, e), col = u16(t, e + 4), ah = u16(t, e + 6), pr = u16(t, e + 8), dr = u16(t, e + 10);
            int spec = 2, cj = 0x11;
            if (ls >= 1 && ls <= nStyles) { spec = t[rott.dataOff() + 2 + 2 * (ls - 1)] & 0xff; cj = t[rott.dataOff() + 3 + 2 * (ls - 1)] & 0xff; }
            if ((spec & 1) != 0) continue;                        // no outline
            int cap = switch (cj & 0xf) { case 1 -> BasicStroke.CAP_ROUND; case 2 -> BasicStroke.CAP_SQUARE; default -> BasicStroke.CAP_BUTT; };
            int join = switch (cj >> 4) { case 1 -> BasicStroke.JOIN_ROUND; case 2 -> BasicStroke.JOIN_BEVEL; default -> BasicStroke.JOIN_MITER; };
            float[] dash = (spec & 4) != 0 && dr >= 1 && dr <= dashes.size() && dashes.get(dr - 1).length > 0 ? dashes.get(dr - 1) : null;
            double[] pn = pr >= 1 && pr <= pens.size() ? pens.get(pr - 1) : new double[]{0, 100, 0, 1, 0, 0, 1, 0};
            // the nib: a round pen mapped by the pen's matrix, turned by its angle, squashed by its aspect (drawing
            // coordinates, y down: the CMX matrix and angle are mirrored)
            AffineTransform nib = new AffineTransform(pn[3], -pn[4], -pn[5], pn[6], 0, 0);
            nib.rotate(Math.toRadians(-pn[2] / 10));
            nib.scale(1, Math.max(0.01, (pn[1] == 0 ? 100 : pn[1]) / 100));
            double width = pn[0];
            // round nibs (most pens) are just a width: the nib's two scales agree
            double a = nib.getScaleX(), b = nib.getShearY(), c = nib.getShearX(), d = nib.getScaleY();
            double tr = a * a + b * b + c * c + d * d, det = Math.abs(a * d - b * c);
            double disc = Math.sqrt(Math.max(0, tr * tr / 4 - det * det));
            double s1 = Math.sqrt(tr / 2 + disc), s2 = Math.sqrt(Math.max(0, tr / 2 - disc));
            if (s2 > 0 && s1 / s2 < 1.001 || width == 0) {
                if (det > 0 && det < 1e6) width *= Math.sqrt(det);
                nib = null;
            }
            out[i] = new VectorDrawing.Pen(colour(cols, col), width, pn[7] > 0, cap, join, dash, nib);
            if (ah >= 1 && ah <= heads.size()) {
                int[] h = heads.get(ah - 1);
                Arrow start = h[0] >= 1 && h[0] <= shapes.size() ? shapes.get(h[0] - 1) : null;
                Arrow end = h[1] >= 1 && h[1] <= shapes.size() ? shapes.get(h[1] - 1) : null;
                if (start != null || end != null) arrowsOut.put(out[i], new Arrow[]{start, end});
            }
        }
        return out;
    }

    /** An arrow's outline from its points and node types (as a PolyCurve's), y down; null when it has none. */
    private static Arrow arrow(byte[] t, int px, int k, int pullback) {
        PathSink s = new PathSink();
        emitPath(t, px, px + 4 * k, k, VectorDrawing.Fill.NONE, null, s);
        if (s.items.isEmpty()) return null;
        Path2D p = s.items.get(0).path();
        BitSet closed = new BitSet();
        int sub = -1;
        for (PathIterator it = p.getPathIterator(null); !it.isDone(); it.next()) {
            int ty = it.currentSegment(new double[6]);
            if (ty == PathIterator.SEG_MOVETO) sub++;
            else if (ty == PathIterator.SEG_CLOSE) closed.set(Math.max(0, sub));
        }
        return new Arrow(p, closed, pullback);
    }

    private static int colour(int[] cols, int idx1) {
        return idx1 >= 1 && idx1 <= cols.length ? cols[idx1 - 1] : 0;
    }

    // ------------------------------------------------------------------ corrections

    /** corrections.tsv's rows ({length, crc32, correction}), by file length. */
    private static final Map<Integer, List<String[]>> CORRECTIONS = new HashMap<>();
    static {
        for (String[] r : gallery.Tsv.rows(CcxDecoder.class, "corrections.tsv"))
            if (r.length >= 3) CORRECTIONS.computeIfAbsent(Integer.parseInt(r[0].trim()), k -> new ArrayList<>()).add(r);
    }

    /**
     * The corrections listed for this file (the first {@code len} bytes of {@code d}) of {@code kind}, e.g.
     * "pen-width": each one's argument ("" for none).
     */
    private static List<String> corrections(byte[] d, int len, String kind) {
        List<String[]> rows = CORRECTIONS.get(len);
        if (rows == null) return List.of();
        java.util.zip.CRC32 crc = new java.util.zip.CRC32();
        crc.update(d, 0, len);
        String hex = String.format("%08x", crc.getValue());
        List<String> out = new ArrayList<>();
        for (String[] r : rows)
            if (r[1].trim().equalsIgnoreCase(hex) && (r[2].trim().equals(kind) || r[2].startsWith(kind + " ")))
                out.add(r[2].trim().substring(kind.length()).trim());
        return out;
    }

    /** Whether a file of {@code length} bytes may be one corrections.tsv hides (then {@link #hidden} tells). */
    public static boolean mayHide(long length) {
        List<String[]> rows = length > Integer.MAX_VALUE ? null : CORRECTIONS.get((int) length);
        return rows != null && rows.stream().anyMatch(r -> r[2].trim().equals("hide"));
    }

    /** Whether corrections.tsv hides file {@code d}: broken beyond repair, so left out of the catalog. */
    public static boolean hidden(byte[] d) { return !corrections(d, d.length, "hide").isEmpty(); }

    /** Pen widths to replace in this file: stored width -> corrected width. */
    private static Map<Integer, Integer> penWidthFixes(byte[] d, int len) {
        Map<Integer, Integer> m = new HashMap<>();
        for (String c : corrections(d, len, "pen-width")) {
            String[] kv = c.split("=");
            m.put(Integer.parseInt(kv[0].trim()), Integer.parseInt(kv[1].trim()));
        }
        return m;
    }

    // ------------------------------------------------------------------ decode

    public static VectorDrawing decode(byte[] d) throws IOException { return decode(d, null); }

    /** As {@link #decode(byte[])}, also appending the drawing's text (its runs separated by spaces) to {@code text}. */
    public static VectorDrawing decode(byte[] d, StringBuilder text) throws IOException {
        try (Scratch s = new Scratch(false)) {
            PathSink sink = new PathSink();
            Rectangle2D bounds = decode(d, d.length, s, sink, text);
            return sink.drawing(bounds);
        }
    }

    /**
     * The compact form used for thumbnails, from the first {@code len} bytes of {@code d}.  Uses (and reuses)
     * {@code s}'s buffers, so decoding many files this way makes little garbage.
     */
    public static CompactDrawing decodeCompact(byte[] d, int len, Scratch s) throws IOException {
        s.builder.reset();
        Rectangle2D bounds = decode(d, len, s, s.builder, null);
        return s.builder.build(bounds);
    }

    /**
     * Decodes into {@code sink} and returns the drawing's frame: what it shows (fills and outlines with their width,
     * nothing invisible), so it fills its frame with no margin and nothing cropped, as clipart placed in another
     * document should.  The page box CorelDRAW stored is used only for a drawing that shows nothing: it is often the
     * artwork's own box anyway (cards, calendars, character sets: within a few percent), but sometimes a whole sheet
     * the artwork sits in a corner of, or a stale box smaller than the artwork.
     */
    private static Rectangle2D decode(byte[] d, int len, Scratch s, Sink sink, StringBuilder text) throws IOException {
        Map<String, Chunk> top = topLevel(d, len);
        int plen = pageBlock(d, len, top, s);
        byte[] page = s.page;
        if (plen < 8 || page[0] != 'p' || page[1] != 'a' || page[2] != 'g' || page[3] != 'e')
            throw new IOException("Unexpected page data");
        int psz = (int) Math.min(plen, u32(page, 4) + 8);

        Map<String, Chunk> tab = new HashMap<>();
        for (Chunk c : chunks(page, psz, plen)) tab.putIfAbsent(c.tag(), c);
        int[] cols = colours(page, tab.get("rclr"));
        // one Pen per outline, made once per file rather than once per shape
        Map<VectorDrawing.Pen, Arrow[]> arrows = new IdentityHashMap<>();
        VectorDrawing.Pen[] outlinePens = pens(page, tab, cols, arrows, penWidthFixes(d, len));

        Rectangle2D[] pageBox = new Rectangle2D[1];   // the stored page box, from BeginPage
        Ctx ctx = new Ctx(page, psz, plen, jumpBase(top), cols, outlinePens);
        ctx.arrows.putAll(arrows);
        ctx.text = text;
        records(ctx, 8, psz, sink, pageBox, 0);
        ctx.flushText();
        Rectangle2D shown = sink.contentBounds(), box = pageBox[0];
        if (shown != null) return shown;
        if (box != null && box.getWidth() > 0 && box.getHeight() > 0) return box;
        throw new IOException("Drawing is empty");
    }

    /**
     * File offset that JumpAbsolute targets count from: where the page block would start in an uncompressed CMX file,
     * i.e. the 'pack' chunk's own header (checked on all 187 jumps over bitmaps on the discs).
     */
    private static long jumpBase(Map<String, Chunk> top) {
        Chunk pack = top.get("pack");
        if (pack != null) return pack.dataOff() - 8L;   // the unpacked block stands where a 'page' chunk would
        Chunk page = top.get("page");
        return page == null ? 0 : page.dataOff() - 8L;
    }

    // ------------------------------------------------------------------ text

    /** Finds a font by the name CorelDRAW stored ('rfnt') and its style; returns null when it has none. */
    public interface Fonts {
        Font find(String name, boolean bold, boolean italic);
    }

    private static volatile Fonts fonts = CcxDecoder::systemFont;

    /** Where text finds its fonts (the app sets a lookup that reads the fonts on the user's discs, then the system's). */
    public static void setFonts(Fonts f) { fonts = f == null ? CcxDecoder::systemFont : f; }

    /** A font installed on this computer with that family name, else Java's serif, monospaced or sans-serif. */
    public static Font systemFont(String name, boolean bold, boolean italic) {
        int style = (bold ? Font.BOLD : 0) | (italic ? Font.ITALIC : 0);
        if (SystemFonts.FAMILIES.contains(name.toLowerCase(Locale.ROOT))) return new java.awt.Font(name, style, 1);
        String n = name.toLowerCase(Locale.ROOT);
        String logical = n.contains("courier") || n.contains("mono") ? Font.MONOSPACED
                : n.contains("times") || n.contains("roman") || n.contains("serif") && !n.contains("sans") || n.contains("goudy")
                  || n.contains("bookman") || n.contains("garamond") || n.contains("souvenir") ? Font.SERIF : Font.SANS_SERIF;
        return new java.awt.Font(logical, style, 1);
    }

    private static final class SystemFonts {
        static final Set<String> FAMILIES = new HashSet<>();
        static {
            try {
                for (String f : java.awt.GraphicsEnvironment.getLocalGraphicsEnvironment().getAvailableFontFamilyNames(Locale.ROOT))
                    FAMILIES.add(f.toLowerCase(Locale.ROOT));
            } catch (Throwable ignored) { }
        }
    }

    /** An 'rfnt' entry: u16 name length, the name (NUL-terminated), u16, u16 style, 10 bytes PANOSE. */
    private record FontRef(String name, int style) {
        /** Style codes come in regular/italic pairs by weight: 0x10/0x20, 0x40/0x80 (book), 0x100/0x200, 0x400/0x800 (bold). */
        boolean italic() { return (style & 0xAAA) != 0; }
        boolean bold() { return (style & 0xC00) != 0; }
    }

    /**
     * What the record walk needs: the page block, its colour and outline tables, and the index tables ('ixtl' bitmaps,
     * 'ixpc' procedures, 'ixef' embedded files) through which pattern and texture fills find their tiles.  Offsets in the
     * index tables are file offsets, counted from {@code base} as JumpAbsolute targets are.
     */
    private static final class Ctx {
        final byte[] page;
        final int psz, plen;
        final long base;
        final int[] cols;
        final VectorDrawing.Pen[] pens;
        long[] bitmaps = {}, procs = {}, files = {};
        /** Tiles' places in the page block: the procs (and bitmaps inside procs) that pattern fills use, not drawn in place. */
        final List<Integer> claimed = new ArrayList<>();
        /** Arrowheads of the outlines that have them. */
        final Map<VectorDrawing.Pen, Arrow[]> arrows = new IdentityHashMap<>();

        /** The font table ('rfnt'), 1-based in SetCharStyle; fonts found for it, by index. */
        final List<FontRef> fontRefs = new ArrayList<>();
        final Map<Integer, Font> fontCache = new HashMap<>();

        Font font(int index) {
            return fontCache.computeIfAbsent(index, i -> {
                if (i < 1 || i > fontRefs.size()) return systemFont("", false, false);
                FontRef f = fontRefs.get(i - 1);
                Font found = null;
                try { found = fonts.find(f.name(), f.bold(), f.italic()); } catch (RuntimeException ignored) { }
                return found != null ? found : systemFont(f.name(), f.bold(), f.italic());
            });
        }

        /** Above 0 while a vector tile's or PowerClip's own art is read: bitmaps in it are part of that art. */
        int tileArt;
        /** Where the drawing's text goes, or null; its characters as drawn, {x, y, em size (CMX units), char}. */
        StringBuilder text;
        final List<double[]> chars = new ArrayList<>();

        /**
         * Writes one text object's characters to {@link #text} in reading order: lines by baseline (top first), each left
         * to right, a space where a line or a wide gap breaks it.  Runs are stored by style, not by position (a map's
         * small capitals are one run, the lower case another), so the characters' places put them back together.
         */
        void flushText() {
            if (text == null || chars.isEmpty()) return;
            chars.sort((a, b) -> Double.compare(b[1], a[1]));
            List<List<double[]>> lines = new ArrayList<>();
            for (double[] ch : chars) {
                List<double[]> line = lines.isEmpty() ? null : lines.get(lines.size() - 1);
                if (line == null || Math.abs(line.get(0)[1] - ch[1]) > 0.4 * Math.max(ch[2], line.get(0)[2])) lines.add(line = new ArrayList<>());
                line.add(ch);
            }
            for (List<double[]> line : lines) {
                line.sort((a, b) -> Double.compare(a[0], b[0]));
                if (!text.isEmpty()) text.append(' ');
                for (int i = 0; i < line.size(); i++) {
                    if (i > 0 && line.get(i)[0] - line.get(i - 1)[0] > 1.5 * Math.max(line.get(i)[2], line.get(i - 1)[2])) text.append(' ');
                    text.append((char) line.get(i)[3]);
                }
            }
            chars.clear();
        }

        Ctx(byte[] page, int psz, int plen, long base, int[] cols, VectorDrawing.Pen[] pens) {
            this.page = page;
            this.psz = psz;
            this.plen = plen;
            this.base = base;
            this.cols = cols;
            this.pens = pens;
            for (Chunk c : chunks(page, psz + (psz & 1), plen)) {
                int o = c.dataOff();
                if (c.tag().equals("rfnt")) {
                    for (int q = o, e = o + c.len(); q + 2 < e; ) {
                        int n = u16(page, q);
                        if (n <= 0 || q + 2 + n + 14 > e) break;
                        fontRefs.add(new FontRef(new String(page, q + 2, Math.max(0, n - 1), java.nio.charset.StandardCharsets.ISO_8859_1).trim(),
                                u16(page, q + 2 + n + 2)));
                        q += 2 + n + 14;
                    }
                    continue;
                }
                if (!c.tag().equals("LIST") || c.len() < 4 || page[o] != 'i' || page[o + 1] != 'n' || page[o + 2] != 'd' || page[o + 3] != 'x') continue;
                for (Chunk t : chunks(page, o + 4, o + c.len())) {
                    int b = t.dataOff(), n = t.len() >= 2 ? u16(page, b) : 0;
                    switch (t.tag()) {
                        case "ixtl" -> {   // u16 n, u16 type, n x u32 offset; type 5 = bitmaps
                            if (t.len() >= 4 + 4L * n && u16(page, b + 2) == 5) bitmaps = offsets(b + 4, n, 4, 0);
                        }
                        case "ixpc" -> { if (t.len() >= 2 + 8L * n) procs = offsets(b + 2, n, 8, 4); }   // n x (u32, u32 offset)
                        case "ixef" -> { if (t.len() >= 2 + 6L * n) files = offsets(b + 2, n, 6, 0); }   // n x (u32 offset, u16 type)
                        default -> { }
                    }
                }
            }
        }

        private long[] offsets(int from, int n, int stride, int at) {
            long[] o = new long[n];
            for (int i = 0; i < n; i++) o[i] = u32(page, from + stride * i + at);
            return o;
        }

        /** Where entry {@code id} (1-based) of an index table is in the page block, or -1. */
        int at(long[] table, int id) {
            if (id < 1 || id > table.length) return -1;
            long p = table[id - 1] - base;
            return p >= 0 && p + 8 <= plen ? (int) p : -1;
        }

        /** True when a pattern fill uses something in page[from, to). */
        boolean claims(int from, int to) {
            for (int t : claimed) if (t >= from && t < to) return true;
            return false;
        }

        /**
         * A PowerClip container's contents: procedure {@code id} ('ixpc'), read like the drawing (bitmaps included) and
         * claimed so it is not also drawn in place.  Null when it cannot be found or holds nothing.
         */
        VectorDrawing container(int id, int depth) {
            if (depth > 6) return null;
            try {
                PathSink inner = procArt(id, depth);
                Rectangle2D u = inner == null ? null : inner.contentBounds();
                return u == null ? null : inner.drawing(u);
            } catch (RuntimeException e) {
                return null;
            }
        }

        /** The shapes of procedure {@code id} ('ixpc'), claimed so it is not also drawn in place; null if not found. */
        private PathSink procArt(int id, int depth) {
            int p = at(procs, id);
            if (p < 0 || !isProc(page, p)) return null;
            claimed.add(p);
            PathSink art = new PathSink();
            tileArt++;
            try { records(this, p + 8, (int) Math.min(plen, p + 8 + u32(page, p + 4)), art, new Rectangle2D[2], depth + 1); }
            finally { tileArt--; }
            return art;
        }

        /**
         * The tile of a pattern or texture fill, or null.  7/8: a 1-bit bitmap ('ixtl'), clear bits {@code fg}, set
         * bits {@code bg} (as libcdr); 9/11: a bitmap ('ixef'); 10: vector art, a procedure ('ixpc') cut to {@code src}.
         */
        VectorDrawing.Tile tile(int type, int id, int w, int h, double ox, double oy, int fg, int bg, Rectangle2D src, int depth) {
            if (w < 0 || h < 0 || depth > 3) return null;   // 0 x 0: one tile stretched over the shape
            try {
                if (type == 7 || type == 8) {
                    BufferedImage img = riImage(page, at(bitmaps, id), plen, bg, fg);
                    return img == null ? null : new VectorDrawing.Tile(img, null, null, w, h, ox, oy);
                }
                if (type == 10) {
                    if (src == null || src.getWidth() <= 0 || src.getHeight() <= 0) return null;
                    PathSink art = procArt(id, depth);
                    return art == null || art.items.isEmpty() ? null : new VectorDrawing.Tile(null, art.drawing(src), src, w, h, ox, oy);
                }
                int p = at(files, id);
                if (p < 0) return null;
                claimed.add(p);
                BufferedImage img = riImage(page, p, plen, -1, -1);
                return img == null ? null : new VectorDrawing.Tile(img, null, null, w, h, ox, oy);
            } catch (RuntimeException e) {
                return null;
            }
        }
    }

    /** Walks a record stream; nested 'proc' chunks (drawing procedures/groups) are expanded in place. */
    private static void records(Ctx c, int p, int psz, Sink sink, Rectangle2D[] pageBox, int depth) {
        byte[] page = c.page;
        TextState text = null;   // inside a text group (BeginTextGroup .. EndTextGroup)
        while (p + 4 <= psz) {
            if (isProc(page, p) && p + 8 <= psz) {
                long len = u32(page, p + 4);
                int end = (int) Math.min(psz, p + 8 + len);
                if (!c.claims(p, end)) {   // a pattern's tile is drawn by its fill, not here
                    if (depth < 8) records(c, p + 8, end, sink, pageBox, depth + 1);
                }
                p = end + (int) (len & 1);
                continue;
            }
            int size = u16(page, p), hdr = 4, code = s16(page, p + 2);
            if (size == 0xFFFF) {
                if (p + 8 > psz) break;
                size = (int) u32(page, p + 2);
                code = s16(page, p + 6);
                hdr = 8;
            }
            if (size < hdr || p + size > psz + 1) break;
            int end = Math.min(p + size, psz);
            if (code == -9 && p + hdr + 14 <= end) {
                int x1 = s16(page, p + hdr + 6), y1 = s16(page, p + hdr + 8);
                int x2 = s16(page, p + hdr + 10), y2 = s16(page, p + hdr + 12);
                if (pageBox[0] == null) pageBox[0] = box(x1, -y1, x2, -y2);
            } else if (code == -67) {
                polyCurve(c, p + hdr, end, sink, depth);
            } else if (code == -13) {
                sink.beginGroup();
            } else if (code == -14) {
                sink.endGroup();
            } else if (code == -72) {
                text = textGroup(c, p + hdr, end, depth);
                sink.beginGroup();   // a text object is one object: its letters are kept together
            } else if (code == -73) {
                text = null;
                c.flushText();   // each text object read on its own (a shadow copy must not interleave with its text)
                sink.endGroup();
            } else if (code == -85 && text != null) {
                text.style(page, p + hdr, end);
            } else if (code == -65 && text != null) {
                text.draw(c, page, p + hdr, end, sink);
            } else if (code == -69 && (depth == 0 || c.tileArt > 0)) {
                // inside a 'proc' an image is a texture tile for a fill (all 10 such on the discs: water, wood, paper,
                // pebbles), not a picture: drawn as one it covers the drawing
                drawImage(c, p + hdr, end, p + size, sink);
            } else if (code == -111 && p + hdr + 4 <= end) {
                // JumpAbsolute: skips data that is not records, here the LIST chunk of an embedded bitmap (read as
                // records it ends the walk).  Jumps over a 'proc' are not taken: its shapes are the drawing, as
                // Corel's own previews show.
                long target = u32(page, p + hdr) - c.base;
                int q = p + size;
                boolean overProc = q + 4 <= psz && isProc(page, q);
                if (!overProc && target > q && target <= psz) { p = (int) target; continue; }
            }
            p += size;
        }
    }


    // ------------------------------------------------------------------ embedded bitmaps


    /**
     * -69 DrawImage: an embedded bitmap (as libcdr reads it).  Payload: rendering attributes (fill, outline: they colour
     * 1-bit images), a box and a crop box (4 s16 each, CMX units, y up), a matrix, u16 image type, u16 image index.  The image
     * itself is the LIST 'imag' chunk that follows the record (after a JumpAbsolute that skips it).
     */
    private static void drawImage(Ctx c, int q, int end, int after, Sink sink) {
        byte[] d = c.page;
        if (q >= end || (d[q] & 0xFC) != 0) return;               // fill and outline only
        Attrs at = attributes(c, q, end, 0);
        if (at == null || at.fill().kind() == VectorDrawing.Fill.Kind.PATTERN) return;
        int fill = at.fill().kind() == VectorDrawing.Fill.Kind.SOLID ? at.fill().rgb() : -1;   // -1: none
        int pen = at.pen() == null ? -1 : at.pen().rgb() & 0xFFFFFF;
        q = at.next();
        if (q + 18 > end) return;
        int x0 = s16(d, q), y0 = s16(d, q + 2), x1 = s16(d, q + 4), y1 = s16(d, q + 6);
        q += 16;                                                  // box, then the crop box (unused, as in libcdr)
        AffineTransform m = matrix(d, q, end);
        if (m == null) return;
        int psz = c.psz;
        int p = after;                                            // the image: LIST 'imag', maybe after a jump
        if (p + 4 <= psz && s16(d, p + 2) == -111) p += u16(d, p);
        BufferedImage img;
        try { img = riImage(d, p, psz, fill, pen); } catch (RuntimeException e) { return; }
        if (img == null) return;
        int w = img.getWidth(), h = img.getHeight();
        // The box holds the image's size cut down to whole units, at 254 pixels a unit (true of all 131 coarse boxes
        // on the discs); use the exact size whenever it agrees with the box.  Fine boxes are used as they are.
        double bw = Math.abs(x1 - x0), bh = Math.abs(y1 - y0);
        if (Math.floor(w / 254.0) == bw && Math.floor(h / 254.0) == bh) {
            bw = w / 254.0;
            bh = h / 254.0;
        }
        if (!(bw > 0) || !(bh > 0)) return;
        // pixels -> box (y up, the first row at the top) -> matrix -> drawing (y down)
        AffineTransform t = new AffineTransform(1, 0, 0, -1, 0, 0);
        t.concatenate(m);
        t.concatenate(new AffineTransform(bw / w, 0, 0, -bh / h, Math.min(x0, x1), Math.max(y0, y1)));
        sink.image(new VectorDrawing.Picture(img, t));
    }

    /**
     * The bitmap in a LIST 'imag' chunk at {@code p} (records 'info', 'data'), or null.  'data' holds Corel's RI image
     * (as libcdr's readRImage reads it): u32 colour model, 4 bytes, u32 width, u32 height, 4 bytes, u32 bits per pixel,
     * 4 bytes, u32 pixel bytes, 32 bytes, [a palette when under 24 bits and not grey or 1-bit: 2 bytes, u16 count, B G R
     * each], then rows bottom-up.  1-bit images (model 6) take the object's colours as libcdr does: set bits the fill
     * (transparent without one), clear bits the outline (black without one).
     */
    private static BufferedImage riImage(byte[] d, int p, int end, int fill, int pen) {
        if (p + 12 > end || d[p] != 'L' || d[p + 1] != 'I' || d[p + 2] != 'S' || d[p + 3] != 'T'
                || d[p + 8] != 'i' || d[p + 9] != 'm' || d[p + 10] != 'a' || d[p + 11] != 'g') return null;
        int listEnd = (int) Math.min(end, p + 8 + u32(d, p + 4));
        for (int c = p + 12; c + 8 <= listEnd; ) {
            long len = u32(d, c + 4);
            if (d[c] == 'd' && d[c + 1] == 'a' && d[c + 2] == 't' && d[c + 3] == 'a') {
                int r = c + 8, rEnd = (int) Math.min(listEnd, r + len);
                if (r + 2 <= rEnd && d[r] == 'B' && d[r + 1] == 'M') {
                    BufferedImage bm;
                    try { bm = javax.imageio.ImageIO.read(new java.io.ByteArrayInputStream(d, r, rEnd - r)); } catch (IOException e) { return null; }
                    if (bm == null || bm.getType() != BufferedImage.TYPE_BYTE_BINARY || bm.getColorModel().getPixelSize() != 1 || (fill < 0 && pen < 0)) return bm;
                    // a 1-bit tile takes the object's colours, from its bits (not the file's palette)
                    return new BufferedImage(twoColours(fill, pen), bm.getRaster(), false, null);
                }
                if (r + 2 > rEnd || d[r] != 'R' || d[r + 1] != 'I' || r + 14 + 64 > rEnd) return null;
                int h = r + 14;
                int model = (int) u32(d, h), w = (int) u32(d, h + 8), ht = (int) u32(d, h + 12), bpp = (int) u32(d, h + 20);
                long size = u32(d, h + 28);
                if (w <= 0 || ht <= 0 || w > 20000 || ht > 20000) return null;
                int px = h + 64;
                int[] pal = null;
                if (bpp < 24 && model != 5 && model != 6) {
                    int n = u16(d, px + 2);
                    px += 4;
                    if (px + 3L * n > rEnd) return null;
                    pal = new int[n];
                    for (int i = 0; i < n; i++) pal[i] = (d[px + 3 * i + 2] & 0xff) << 16 | (d[px + 3 * i + 1] & 0xff) << 8 | (d[px + 3 * i] & 0xff);
                    px += 3 * n;
                }
                if (size <= 0 || px + size > rEnd) return null;
                int stride = (int) (size / ht);
                BufferedImage img;
                if (model == 6 || bpp == 1) {
                    img = new BufferedImage(w, ht, BufferedImage.TYPE_BYTE_BINARY, twoColours(fill, pen));
                    byte[] dst = ((java.awt.image.DataBufferByte) img.getRaster().getDataBuffer()).getData();
                    int rowBytes = (w + 7) / 8;
                    for (int y = 0; y < ht; y++)
                        System.arraycopy(d, px + (ht - 1 - y) * stride, dst, y * rowBytes, Math.min(rowBytes, stride));
                    return img;
                }
                img = new BufferedImage(w, ht, BufferedImage.TYPE_INT_RGB);
                int[] row = new int[w];
                for (int y = 0; y < ht; y++) {
                    int s = px + (ht - 1 - y) * stride;
                    for (int x = 0; x < w; x++) {
                        int v;
                        if (bpp >= 24) {
                            int o = s + x * (bpp / 8);
                            v = (d[o + 2] & 0xff) << 16 | (d[o + 1] & 0xff) << 8 | (d[o] & 0xff);   // B, G, R (checked against Corel's previews of texture fills)
                        } else if (pal != null) {
                            int i = d[s + x] & 0xff;
                            v = pal.length == 0 ? 0 : pal[Math.min(i, pal.length - 1)];
                        } else {
                            int g = d[s + x] & 0xff;                  // grey
                            v = g << 16 | g << 8 | g;
                        }
                        row[x] = v;
                    }
                    img.setRGB(0, y, w, 1, row, 0, w);
                }
                return img;
            }
            c += 8 + (int) len + (int) (len & 1);
        }
        return null;
    }

    /** A 1-bit image's colours from its object: clear bits the outline (black without one), set bits the fill (else clear). */
    private static java.awt.image.IndexColorModel twoColours(int fill, int pen) {
        int[] two = {pen < 0 ? 0xFF000000 : 0xFF000000 | pen, fill < 0 ? 0 : 0xFF000000 | fill};
        return new java.awt.image.IndexColorModel(1, 2, two, 0, true, -1, java.awt.image.DataBuffer.TYPE_BYTE);
    }

    private static Rectangle2D box(double xa, double ya, double xb, double yb) {
        return new Rectangle2D.Double(Math.min(xa, xb), Math.min(ya, yb), Math.abs(xb - xa), Math.abs(yb - ya));
    }

    /** A record's rendering attributes: its fill, outline, PowerClip contents (or null), and where its data continues. */
    private record Attrs(VectorDrawing.Fill fill, VectorDrawing.Pen pen, VectorDrawing contents, int next) {}

    /**
     * Reads rendering attributes at {@code q} (as libcdr's readRenderingAttributes): u8 mask (1 fill, 2 outline, 4 lens,
     * 8 canvas, 16 container), then each part present.  Null when the object cannot be drawn and must be skipped.
     */
    private static Attrs attributes(Ctx c, int q, int end, int depth) {
        byte[] d = c.page;
        int[] cols = c.cols;
        VectorDrawing.Pen[] outlinePens = c.pens;
        if (q >= end) return null;
        int mask = d[q++] & 0xff;
        if ((mask & 0xE8) != 0) return null;             // canvas: not drawn (lens 0x04 and container 0x10 are below)
        VectorDrawing.Fill fill = VectorDrawing.Fill.NONE;
        VectorDrawing.Pen pen = null;
        if ((mask & 1) != 0) {
            if (q + 2 > end) return null;
            int ft = u16(d, q);
            q += 2;
            switch (ft) {
                case 0 -> { }
                case 1 -> {
                    if (q + 4 > end) return null;
                    fill = VectorDrawing.Fill.solid(colour(cols, u16(d, q)));
                    q += 4;
                }
                case 2 -> {
                    if (q + 20 > end) return null;
                    int type = u16(d, q) & 0xFF;
                    double pad = Math.min(45, u16(d, q + 4)) / 100.0;
                    double angle = s16(d, q + 6) / 10.0;
                    double centreX = 0.5 + s16(d, q + 10) / 100.0, centreY = 0.5 - s16(d, q + 12) / 100.0;
                    int blend = u16(d, q + 16);   // 0 two-colour (direct), 1/2 rainbow, 3 custom
                    q += 18;
                    int ns = u16(d, q);
                    q += 2;
                    if (q + 4 * ns > end) return null;
                    List<VectorDrawing.Stop> stops = new ArrayList<>();
                    for (int i = 0; i < ns; i++)
                        stops.add(new VectorDrawing.Stop(u16(d, q + 4 * i + 2), colour(cols, u16(d, q + 4 * i))));
                    q += 4 * ns;
                    // a two-colour blend can keep the stops of an earlier custom one: only its ends count (CELPHON2)
                    if (blend != 3 && ns > 2) {
                        VectorDrawing.Stop first = stops.get(0), last = stops.get(ns - 1);
                        stops.clear();
                        stops.add(new VectorDrawing.Stop(0, first.rgb()));
                        stops.add(new VectorDrawing.Stop(100, last.rgb()));
                        ns = 2;
                    }
                    // rainbow blends turn the hue round the colour wheel: 1 down (COLOPHN3's red to yellow runs through
                    // magenta, blue, cyan and green, as its preview shows), 2 up
                    if ((blend == 1 || blend == 2) && ns >= 2) stops = rainbow(stops.get(0).rgb(), stops.get(ns - 1).rgb(), blend == 2);
                    // a few two-colour blends store both positions as 0: the blend runs from one colour to the other
                    if (ns == 2 && stops.get(1).pos() <= stops.get(0).pos())
                        stops.set(1, new VectorDrawing.Stop(100, stops.get(1).rgb()));
                    if (ns == 2 && stops.get(0).pos() >= 100) stops.set(0, new VectorDrawing.Stop(0, stops.get(0).rgb()));
                    VectorDrawing.Fill.Kind k = switch (type) {
                        case 1 -> VectorDrawing.Fill.Kind.RADIAL;
                        case 3 -> VectorDrawing.Fill.Kind.SQUARE;
                        case 2 -> VectorDrawing.Fill.Kind.CONICAL;
                        default -> VectorDrawing.Fill.Kind.LINEAR;
                    };
                    if (k == VectorDrawing.Fill.Kind.CONICAL) pad = 0;   // CorelDRAW has no edge pad for conical fills
                    fill = stops.isEmpty() ? VectorDrawing.Fill.NONE
                            : new VectorDrawing.Fill(k, stops.get(0).rgb(), angle, stops, pad, centreX, centreY);
                }
                case 6 -> {   // PostScript fill: u32, u16 n, n x u16, a named PostScript procedure; not drawn (outline only)
                    if (q + 6 > end) return null;
                    q += 6 + 2 * u16(d, q + 4);
                    if (q + 2 > end) return null;
                    q += 2 + u16(d, q);
                }
                case 7, 8, 9, 10, 11 -> {
                    // pattern / texture (libcdr's readFill): u16 tile id, u16 width, u16 height (1/1000 inch, i.e.
                    // drawing units), u16 x and y offsets (% of a tile), u16 row/column offset %, u16 flags; then
                    // 7/8: u16 foreground and background colours, u16 screen; 9-11: a box (4 s16, the tile's region of
                    // a vector tile); 11 also: u8, u32 resolution, u16 maximum edge, 3 strings (u16 length), u16 n,
                    // n x 8 bytes (the texture's library, name and parameters)
                    if (q + 14 > end) return null;
                    int id = u16(d, q), tw = u16(d, q + 2), th = u16(d, q + 4);
                    double ox = u16(d, q + 6) / 100.0, oy = u16(d, q + 8) / 100.0;
                    q += 14;
                    int fg = 0, bg = 0xFFFFFF;
                    Rectangle2D src = null;
                    if (ft <= 8) {
                        if (q + 6 > end) return null;
                        fg = colour(cols, u16(d, q));
                        bg = colour(cols, u16(d, q + 2));
                        q += 6;
                    } else {
                        if (q + 8 > end) return null;
                        src = box(s16(d, q), -s16(d, q + 2), s16(d, q + 4), -s16(d, q + 6));
                        q += 8;
                        if (ft == 11) {
                            q += 7;
                            for (int i = 0; i < 3; i++) { if (q + 2 > end) return null; q += 2 + u16(d, q); }
                            if (q + 2 > end) return null;
                            q += 2 + 8 * u16(d, q);
                        }
                    }
                    if (q > end) return null;
                    VectorDrawing.Tile tile = c.tile(ft, id, tw, th, ox, oy, fg, bg, src, depth);
                    fill = tile == null ? VectorDrawing.Fill.NONE : VectorDrawing.Fill.pattern(tile);
                }
                default -> { return null; }                       // unknown fill type: skip the shape
            }
        }
        if ((mask & 2) != 0) {
            if (q + 2 > end) return null;
            int oi = u16(d, q);
            q += 2;
            if (oi >= 1 && oi <= outlinePens.length) pen = outlinePens[oi - 1];
        }
        if ((mask & 4) != 0) {
            // lens (libcdr's readLens): u8 type; 1 glass: u8 tint method, u16 rate (0.1 %), u16 colour, u16 range
            // procedure; 2 magnify, 3 fisheye: u16, u16; 4 wireframe: u8, u16, u8, u16, u16.  Only glass occurs on the
            // discs (58 shapes, colour = the shape's own solid fill): the fill drawn partly transparent.
            if (q >= end) return null;
            int type = d[q] & 0xff;
            int len = switch (type) { case 1 -> 8; case 2, 3 -> 5; case 4 -> 9; default -> -1; };
            if (len < 0 || q + len > end) return null;
            if (type == 1 && fill.kind() != VectorDrawing.Fill.Kind.NONE) {
                double rate = Math.min(1000, u16(d, q + 2)) / 1000.0;
                // the rate is the opacity, as libcdr reads it: Okyou's rate 1000 is drawn fully opaque in Corel's preview
                fill = fill.withOpacity(rate);
            }
            q += len;
        }
        VectorDrawing contents = null;
        if ((mask & 0x10) != 0) {
            // PowerClip container: u16 procedure ('ixpc'), u8 (always 1); the procedure is the 'proc' after this record
            if (q + 3 > end) return null;
            contents = c.container(u16(d, q), depth);
            q += 3;
        }
        return new Attrs(fill, pen, contents, q);
    }

    /** Sends one PolyCurve record to the sink, unless it is invisible or malformed. */
    private static void polyCurve(Ctx c, int q, int end, Sink sink, int depth) {
        byte[] d = c.page;
        Attrs at = attributes(c, q, end, depth);
        if (at == null) return;
        VectorDrawing.Fill fill = at.fill();
        VectorDrawing.Pen pen = at.pen();
        VectorDrawing contents = at.contents();
        q = at.next();
        if (fill.kind() == VectorDrawing.Fill.Kind.NONE && pen == null && contents == null) return;   // invisible (page frames etc.)
        if (q + 2 > end) return;
        int n = u16(d, q);
        q += 2;
        if (n == 0 || q + 5 * n > end) return;
        int px = q, tp = q + 4 * n;
        // fills are laid out in the box stored after the node types (4 x s16), not the points' bounds: they differ for
        // shapes split off a larger one, and the points' bounds include control points
        if (fill.isGradient() && tp + n + 8 <= end) {
            int x0 = s16(d, tp + n), y0 = s16(d, tp + n + 2), x1 = s16(d, tp + n + 4), y1 = s16(d, tp + n + 6);
            if (x1 != x0 && y1 != y0) fill = fill.withBox(box(x0, -y0, x1, -y1));
        }
        if (contents == null) {
            if (pen == null && flat(d, px, n)) {   // a filled shape with no area: a hairline in its colour, as Windows drew it
                int rgb = fill.tile() != null ? fill.tile().averageRgb() : fill.stops().isEmpty() ? fill.rgb() : fill.stops().get(fill.stops().size() / 2).rgb();
                pen = new VectorDrawing.Pen(rgb, 0, false);
                fill = VectorDrawing.Fill.NONE;
            }
            Arrow[] ar = pen == null ? null : c.arrows.get(pen);
            byte[] clean = pen == null ? withoutSpurs(d, px, tp, n) : null;
            if (clean != null) emitPath(clean, 0, clean.length / 5 * 4, clean.length / 5, fill, null, sink);
            else if (ar == null) emitPath(d, px, tp, n, fill, pen, sink);
            else withArrows(d, px, tp, n, fill, pen, ar, sink);
            return;
        }
        // a container: its fill, then its contents clipped to it, then its outline (behind: outline first)
        boolean behind = pen != null && pen.behind();
        if (behind) emitPath(d, px, tp, n, VectorDrawing.Fill.NONE, pen, sink);
        if (fill.kind() != VectorDrawing.Fill.Kind.NONE) emitPath(d, px, tp, n, fill, null, sink);
        PathSink outline = new PathSink();
        emitPath(d, px, tp, n, VectorDrawing.Fill.NONE, null, outline);
        if (!outline.items.isEmpty()) sink.clip(new VectorDrawing.Clip(outline.items.get(0).path(), contents));
        if (pen != null && !behind) emitPath(d, px, tp, n, VectorDrawing.Fill.NONE, pen, sink);
    }

    /**
     * The drawable text of a text object (libcdr does not read text).  BeginTextGroup (-72): rendering attributes, a
     * matrix (u16 type; if > 1, six LE doubles), a box.  SetCharStyle (-85): u8 flags; if flags & 1, 6 bytes; if
     * flags & 2, 2 bytes (the run's offset in the text); then u16 font (1-based in 'rfnt'), u16 size (text units), s32
     * character angle (0.1 degree), u8.  DrawChars (-65): u16 n, n UTF-16 characters, n x (s16 x, s16 y) origins in
     * text units (y up).  The same text is also stored as a text stream (-20..-21, -98..-102) for editing: ignored.
     */
    private static TextState textGroup(Ctx c, int q, int end, int depth) {
        Attrs at = attributes(c, q, end, depth);
        if (at == null || at.next() + 2 > end) return null;
        AffineTransform t = matrix(c.page, at.next(), end);
        if (t == null || at.fill().kind() == VectorDrawing.Fill.Kind.NONE && at.pen() == null) return null;
        return new TextState(at.fill(), at.pen(), t);
    }

    private static final class TextState {
        final VectorDrawing.Fill fill;
        final VectorDrawing.Pen pen;
        final AffineTransform toCmx;   // text units -> CMX units (y up)
        int font = 1, size;
        double angle;

        TextState(VectorDrawing.Fill fill, VectorDrawing.Pen pen, AffineTransform toCmx) {
            this.fill = fill;
            this.pen = pen;
            this.toCmx = toCmx;
        }

        void style(byte[] d, int q, int end) {
            if (q >= end) return;
            int flags = d[q] & 0xff, b = q + 1 + ((flags & 1) != 0 ? 6 : 0) + ((flags & 2) != 0 ? 2 : 0);
            if (b + 8 > end) return;
            font = u16(d, b);
            size = u16(d, b + 2);
            angle = (int) u32(d, b + 4) / 10.0;
        }

        /** The characters as glyph outlines, one shape for the run. */
        void draw(Ctx c, byte[] d, int q, int end, Sink sink) {
            if (q + 2 > end || size <= 0) return;
            int n = u16(d, q);
            if (q + 2 + 6L * n > end) return;
            Font f = c.font(font).deriveFont((float) size);
            java.awt.font.FontRenderContext frc = new java.awt.font.FontRenderContext(null, true, true);
            Path2D.Double all = new Path2D.Double(Path2D.WIND_NON_ZERO);
            double em = size * Math.sqrt(Math.abs(toCmx.getDeterminant()));
            for (int i = 0; i < n; i++) {
                char ch = windows1252((char) u16(d, q + 2 + 2 * i));
                if (c.text != null) {
                    java.awt.geom.Point2D at = toCmx.transform(new java.awt.geom.Point2D.Double(s16(d, q + 2 + 2 * n + 4 * i), s16(d, q + 4 + 2 * n + 4 * i)), null);
                    c.chars.add(new double[]{at.getX(), at.getY(), em, ch == 0 ? ' ' : ch});
                }
                if (Character.isWhitespace(ch) || ch == 0) continue;
                int o = q + 2 + 2 * n + 4 * i;
                java.awt.Shape glyph = f.createGlyphVector(frc, new char[]{ch}).getOutline();
                AffineTransform g = new AffineTransform(1, 0, 0, -1, 0, 0);   // CMX (y up) -> drawing (y down)
                g.concatenate(toCmx);
                g.translate(s16(d, o), s16(d, o + 2));
                if (angle != 0) g.rotate(Math.toRadians(angle));
                g.scale(1, -1);                                               // glyphs are y down, text units y up
                all.append(g.createTransformedShape(glyph), false);
            }
            // glyph contours may overlap: the path is non-zero, and the writers fill it so
            if (all.getCurrentPoint() != null) sink.shape(cubic(all, Path2D.WIND_NON_ZERO), fill, pen);
        }
    }

    /**
     * Characters are 8-bit codes in Windows-1252 widened to 16 bits (accented letters are right as Unicode, but 0x80-0x9F
     * are Windows' quotes, dashes and so on: 0x91/0x92 quotes appear ~300 times).  Five Mac-made files (PERRYS,
     * MTHRSDY, FTHR_DAY, STORK_B, STORK_G) use Mac Roman's 0xD5 for an apostrophe, and nothing on the discs uses it as Õ.
     */
    private static char windows1252(char c) {
        if (c == 0xD5) return '\u2019';   // Mac Roman's apostrophe: the only use of 0xD5 on the discs (5 files), never a real Õ
        if (c < 0x80 || c > 0x9F) return c;
        String s = new String(new byte[]{(byte) c}, java.nio.charset.Charset.forName("windows-1252"));
        return s.length() == 1 && s.charAt(0) != '\uFFFD' ? s.charAt(0) : c;
    }

    /** A shape's outline as a path of lines and cubic curves only (quadratic segments raised to cubics). */
    private static Path2D cubic(java.awt.Shape s, int windingRule) {
        Path2D.Double p = new Path2D.Double(windingRule);
        double[] c = new double[6];
        double x = 0, y = 0;
        for (PathIterator it = s.getPathIterator(null); !it.isDone(); it.next()) {
            switch (it.currentSegment(c)) {
                case PathIterator.SEG_MOVETO -> { p.moveTo(c[0], c[1]); x = c[0]; y = c[1]; }
                case PathIterator.SEG_LINETO -> { p.lineTo(c[0], c[1]); x = c[0]; y = c[1]; }
                case PathIterator.SEG_QUADTO -> {
                    p.curveTo(x + 2 * (c[0] - x) / 3, y + 2 * (c[1] - y) / 3, c[2] + 2 * (c[0] - c[2]) / 3, c[3] + 2 * (c[1] - c[3]) / 3, c[2], c[3]);
                    x = c[2]; y = c[3];
                }
                case PathIterator.SEG_CUBICTO -> { p.curveTo(c[0], c[1], c[2], c[3], c[4], c[5]); x = c[4]; y = c[5]; }
                default -> p.closePath();
            }
        }
        return p;
    }

    /**
     * A shape whose outline has arrowheads at its open ends, pointing on along the line (where, see below).  Arrow
     * units: 1000 is twice the line's width, at least 0.028 inch (libcdr's reading of CorelDRAW's exports).  Closed
     * parts of an arrow are filled, open ones stroked, in the outline's colour.
     */
    private static void withArrows(byte[] d, int px, int tp, int n, VectorDrawing.Fill fill, VectorDrawing.Pen pen, Arrow[] ar, Sink sink) {
        PathSink shape = new PathSink();
        emitPath(d, px, tp, n, fill, pen, shape);
        if (shape.items.isEmpty()) return;
        Path2D whole = shape.items.get(0).path();
        List<double[]> segs = segments(whole);
        if (segs.size() < 2) { sink.shape(whole, fill, pen); return; }
        double w = pen.drawnWidth();
        double k = 2 * Math.max(w, 14) / 1000;
        // CorelDRAW shortens the line by sliding each arrowed end node back along its direction, the arrow's tip at the
        // old node; when an end has not that much room (its neighbouring point is nearer than the pullback, or the two
        // pullbacks of a single segment overlap), the line is kept whole and the arrows are pushed out by the pullback
        // instead (checked against the Corel Gallery viewer's WMF exports of BPX, MASK01 and PUPPETS)
        double ps = ar[0] == null ? 0 : ar[0].pullback() * k, pe = ar[1] == null ? 0 : ar[1].pullback() * k;
        double[] es = ar[0] == null ? null : end(segs, true), ee = ar[1] == null ? null : end(segs, false);
        if (es == null && ee == null) { sink.shape(whole, fill, pen); return; }
        boolean shorten = (es == null || es[4] >= ps) && (ee == null || ee[4] >= pe)
                && !(segs.size() == 2 && segs.get(1)[0] == PathIterator.SEG_LINETO && es != null && ee != null && es[4] < ps + pe);
        double[][] startTip = es == null ? null : tip(segs, true, es, ps, shorten), endTip = ee == null ? null : tip(segs, false, ee, pe, shorten);
        sink.shape(path(segs), fill, pen);
        VectorDrawing.Pen line = new VectorDrawing.Pen(pen.rgb(), pen.width(), false);
        if (startTip != null) placeArrow(ar[0], startTip, k, pen, line, sink);
        if (endTip != null) placeArrow(ar[1], endTip, k, pen, line, sink);
    }

    /** A path's segments as {type, x0, y0, x1, y1, x2, y2} (PathIterator types and coordinates). */
    private static List<double[]> segments(Path2D p) {
        List<double[]> out = new ArrayList<>();
        double[] c = new double[6];
        for (PathIterator it = p.getPathIterator(null); !it.isDone(); it.next()) {
            int ty = it.currentSegment(c);
            out.add(new double[]{ty, c[0], c[1], c[2], c[3], c[4], c[5]});
        }
        return out;
    }

    private static Path2D path(List<double[]> segs) {
        Path2D.Double p = new Path2D.Double(Path2D.WIND_EVEN_ODD);
        for (double[] s : segs)
            switch ((int) s[0]) {
                case PathIterator.SEG_MOVETO -> p.moveTo(s[1], s[2]);
                case PathIterator.SEG_LINETO -> p.lineTo(s[1], s[2]);
                case PathIterator.SEG_CUBICTO -> p.curveTo(s[1], s[2], s[3], s[4], s[5], s[6]);
                case PathIterator.SEG_QUADTO -> p.quadTo(s[1], s[2], s[3], s[4]);
                default -> p.closePath();
            }
        return p;
    }

    /**
     * The path's first ({@code start}) or last end: {x, y, outward direction x, y, room}, room being how far the end node
     * can slide back along that direction (the distance to its neighbouring point); null for a closed path.
     */
    private static double[] end(List<double[]> segs, boolean start) {
        if (segs.size() < 2 || segs.get(segs.size() - 1)[0] == PathIterator.SEG_CLOSE) return null;
        double ex, ey, px, py;
        if (start) {
            double[] m = segs.get(0), s = segs.get(1);
            ex = m[1]; ey = m[2]; px = s[1]; py = s[2];   // the first control point, or the line's end
            if (s[0] == PathIterator.SEG_CUBICTO && px == ex && py == ey) { px = s[3]; py = s[4]; }
        } else {
            double[] s = segs.get(segs.size() - 1), prev = segs.get(segs.size() - 2);
            if (s[0] == PathIterator.SEG_CUBICTO) {
                ex = s[5]; ey = s[6]; px = s[3]; py = s[4];
                if (px == ex && py == ey) { px = s[1]; py = s[2]; }
            } else if (s[0] == PathIterator.SEG_LINETO) {
                ex = s[1]; ey = s[2];
                boolean cubic = prev[0] == PathIterator.SEG_CUBICTO;
                px = cubic ? prev[5] : prev[1]; py = cubic ? prev[6] : prev[2];
            } else return null;
        }
        double dx = ex - px, dy = ey - py, len = Math.hypot(dx, dy);
        return len < 1e-9 ? null : new double[]{ex, ey, dx / len, dy / len, len};
    }

    /**
     * The arrow's {tip, direction} at end {@code e}: at the end node, which slides back by {@code dist} when
     * {@code shorten}; else {@code dist} beyond it.
     */
    private static double[][] tip(List<double[]> segs, boolean start, double[] e, double dist, boolean shorten) {
        double ux = e[2], uy = e[3];
        if (!shorten) return new double[][]{{e[0] + ux * dist, e[1] + uy * dist}, {ux, uy}};
        double bx = ux * dist, by = uy * dist;
        if (start) {
            double[] m = segs.get(0), s = segs.get(1);
            m[1] -= bx; m[2] -= by;
            if (s[0] == PathIterator.SEG_CUBICTO) { s[1] -= bx; s[2] -= by; }
        } else {
            double[] s = segs.get(segs.size() - 1);
            if (s[0] == PathIterator.SEG_CUBICTO) { s[5] -= bx; s[6] -= by; s[3] -= bx; s[4] -= by; }
            else { s[1] -= bx; s[2] -= by; }
        }
        return new double[][]{{e[0], e[1]}, {ux, uy}};
    }

    private static void placeArrow(Arrow a, double[][] tip, double k, VectorDrawing.Pen pen, VectorDrawing.Pen line, Sink sink) {
        AffineTransform t = new AffineTransform(tip[1][0], tip[1][1], -tip[1][1], tip[1][0], tip[0][0], tip[0][1]);   // +x along the line
        t.scale(k, k);                                                                                              // arrow units
        Path2D.Double fillPart = new Path2D.Double(Path2D.WIND_NON_ZERO), linePart = new Path2D.Double();
        int sub = -1;
        double[] c = new double[6];
        for (PathIterator it = a.shape().getPathIterator(t); !it.isDone(); it.next()) {
            int ty = it.currentSegment(c);
            if (ty == PathIterator.SEG_MOVETO) sub++;
            Path2D.Double into = a.closed().get(sub) ? fillPart : linePart;
            switch (ty) {
                case PathIterator.SEG_MOVETO -> into.moveTo(c[0], c[1]);
                case PathIterator.SEG_LINETO -> into.lineTo(c[0], c[1]);
                case PathIterator.SEG_CUBICTO -> into.curveTo(c[0], c[1], c[2], c[3], c[4], c[5]);
                default -> into.closePath();
            }
        }
        if (fillPart.getCurrentPoint() != null) sink.shape(fillPart, VectorDrawing.Fill.solid(pen.rgb()), null);
        if (linePart.getCurrentPoint() != null) sink.shape(linePart, VectorDrawing.Fill.NONE, line);
    }

    /**
     * A filled shape's points without the zero-width spurs that stick out of it, or null if it has none.  A spur runs
     * out to a point and straight back along the same line (A, V, A): it covers nothing, but one that sticks out
     * stretches the drawing's bounds (spurs inside the shape are left alone: they change nothing).  The blend
     * steps of 39 alphabet letters (A3, X3, Y3, K1...) each have one running to the page's corner, which shrank the
     * letter into a corner of its thumbnail; Corel's previews show them as a streak (Windows fills a zero-width
     * polygon as a one-pixel line).  Only closed subpaths of straight lines are cleaned, and only for shapes without
     * an outline, where a spur draws nothing.  Returns points (s16 x, y) then node types, as the record stores them.
     */
    private static byte[] withoutSpurs(byte[] d, int px, int tp, int n) {
        if (!maySpur(d, px, tp, n)) return null;
        List<int[]> out = new ArrayList<>();   // {x, y, type}
        boolean changed = false;
        for (int i = 0; i < n; ) {
            int j = subpathEnd(d, tp, n, i);
            boolean lines = closedLines(d, tp, i, j);
            List<int[]> pts = new ArrayList<>();
            for (int k = i; k < j; k++) pts.add(new int[]{s16(d, px + 4 * k), s16(d, px + 4 * k + 2), d[tp + k] & 0xff});
            if (lines) {
                List<int[]> ring = new ArrayList<>();
                for (int[] p : pts) if (ring.isEmpty() || !same(ring.get(ring.size() - 1), p)) ring.add(p);
                while (ring.size() > 1 && same(ring.get(0), ring.get(ring.size() - 1))) ring.remove(ring.size() - 1);
                boolean spur = ring.size() < 3;   // a line out and back with nothing else (K2's blend steps): covers nothing
                for (boolean found = true; found && ring.size() >= 3; ) {   // drop A, V, A down to A, cyclically
                    found = false;
                    for (int k = 0; k < ring.size() && ring.size() >= 3; k++) {
                        int m = ring.size();
                        if (same(ring.get((k + m - 1) % m), ring.get((k + 1) % m)) && sticksOut(ring, k)) {
                            int v = k, back = (k + 1) % m;
                            ring.remove(Math.max(v, back));
                            ring.remove(Math.min(v, back));
                            found = spur = true;
                        }
                    }
                }
                if (spur) {   // what is left: a move, lines, and a closing line back to the start
                    changed = true;
                    pts = new ArrayList<>();
                    for (int k = 0; k < ring.size() && ring.size() >= 3; k++) pts.add(new int[]{ring.get(k)[0], ring.get(k)[1], k == 0 ? 0 : 0x40});
                    if (!pts.isEmpty()) pts.add(new int[]{pts.get(0)[0], pts.get(0)[1], 0x48});
                }
            }
            out.addAll(pts);
            i = j;
        }
        if (!changed) return null;
        byte[] b = new byte[5 * out.size()];
        for (int k = 0; k < out.size(); k++) {
            int[] p = out.get(k);
            b[4 * k] = (byte) p[0]; b[4 * k + 1] = (byte) (p[0] >> 8);
            b[4 * k + 2] = (byte) p[1]; b[4 * k + 3] = (byte) (p[1] >> 8);
            b[4 * out.size() + k] = (byte) p[2];
        }
        return b;
    }


    /**
     * Whether a shape's points all lie on one horizontal or vertical line: filled, it covers nothing, but Windows (and so
     * CorelDRAW and its previews) drew such a polygon as a one-pixel line.  GOLF1's sky is hundreds of them, a blend
     * of flat lines that CorelDRAW showed as a gradient.
     */
    private static boolean flat(byte[] d, int px, int n) {
        boolean sameX = true, sameY = true;
        for (int i = 1; i < n && (sameX || sameY); i++) {
            sameX &= s16(d, px + 4 * i) == s16(d, px);
            sameY &= s16(d, px + 4 * i + 2) == s16(d, px + 2);
        }
        return n > 1 && (sameX || sameY);
    }

    /**
     * A quick test, without allocating, that passes every shape {@link #withoutSpurs} could change (and some more): a
     * closed subpath of lines with fewer than three distinct points, or one that turns straight back (A, V, A) at a
     * point on its outer edge (a spur that sticks out must end there).
     */
    private static boolean maySpur(byte[] d, int px, int tp, int n) {
        for (int i = 0; i < n; ) {
            int j = subpathEnd(d, tp, n, i);
            if (closedLines(d, tp, i, j)) {
                int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
                for (int k = i; k < j; k++) {
                    int x = s16(d, px + 4 * k), y = s16(d, px + 4 * k + 2);
                    x0 = Math.min(x0, x); x1 = Math.max(x1, x); y0 = Math.min(y0, y); y1 = Math.max(y1, y);
                }
                long a = Long.MIN_VALUE, b = Long.MIN_VALUE, first = Long.MIN_VALUE;   // the last two distinct points
                int distinct = 0, past = 0;
                for (int k = i; k < 2 * j - i && past < 2; k++) {   // past the end, round to two new points from the start
                    int q = i + (k - i) % (j - i);
                    long p = (long) s16(d, px + 4 * q) << 32 | (s16(d, px + 4 * q + 2) & 0xFFFFFFFFL);
                    if (p == b) continue;
                    if (k >= j) past++;
                    int bx = (int) (b >> 32), by = (int) b;
                    if (p == a && (bx == x0 || bx == x1 || by == y0 || by == y1)) return true;
                    if (k < j && p != first) distinct++;
                    if (k == i) first = p;
                    a = b;
                    b = p;
                }
                if (distinct < 3) return true;
            }
            i = j;
        }
        return false;
    }

    /** Where the subpath starting at node {@code i} ends: the next move, or {@code n}. */
    private static int subpathEnd(byte[] d, int tp, int n, int i) {
        int j = i + 1;
        while (j < n && (d[tp + j] & 0xC0) != 0) j++;
        return j;
    }

    /** Whether nodes {@code i} to {@code j} are a closed subpath of straight lines (a move, lines, the closing flag). */
    private static boolean closedLines(byte[] d, int tp, int i, int j) {
        if ((d[tp + i] & 0xC0) != 0 || j - i < 3 || (d[tp + j - 1] & 8) == 0) return false;
        for (int k = i + 1; k < j; k++) if ((d[tp + k] & 0xC0) != 0x40) return false;
        return true;
    }

    private static boolean same(int[] a, int[] b) { return a[0] == b[0] && a[1] == b[1]; }

    /**
     * Whether point {@code k} lies far outside the box of the ring's other points (further than the box is big): a
     * spur that stretches the bounds, not one a unit or two past the shape's edge.
     */
    private static boolean sticksOut(List<int[]> ring, int k) {
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
        for (int i = 0; i < ring.size(); i++)
            if (i != k) { int[] p = ring.get(i); x0 = Math.min(x0, p[0]); x1 = Math.max(x1, p[0]); y0 = Math.min(y0, p[1]); y1 = Math.max(y1, p[1]); }
        int[] v = ring.get(k);
        int size = Math.max(x1 - x0, y1 - y0);
        return v[0] < x0 - size || v[0] > x1 + size || v[1] < y0 - size || v[1] > y1 + size;
    }

    /** Sends a PolyCurve's points (n points at {@code px}, node types at {@code tp}) to the sink as one shape. */
    private static void emitPath(byte[] d, int px, int tp, int n, VectorDrawing.Fill fill, VectorDrawing.Pen pen, Sink sink) {
        // a move is passed on only when a segment follows it: text converted to curves ends each letter with a lone
        // move to the text's origin, which would otherwise stretch the shape's bounds; a shape with no segment at
        // all is not passed on
        pen = cornersFor(pen, d, px, n);
        boolean begun = false, open = false, moved = false;
        int mx = 0, my = 0;
        for (int i = 0; i < n; ) {
            int t = d[tp + i] & 0xff, kind = t & 0xC0;
            int x = s16(d, px + 4 * i), y = s16(d, px + 4 * i + 2);
            boolean cubic = kind == 0xC0 && i + 2 < n && (d[tp + i + 1] & 0xC0) == 0xC0 && (d[tp + i + 2] & 0xC0) == 0x80;
            if (kind == 0) {                                // move
                mx = x;
                my = y;
                open = moved = true;
                i++;
                continue;
            }
            // a line, a cubic (two control points 0xC0, then the end node 0x80), or a stray end node (as a line)
            if (!open || kind != 0x40 && kind != 0x80 && !cubic) { i++; continue; }
            if (!begun) { sink.begin(fill, pen, n); begun = true; }
            if (moved) { sink.moveTo(mx, my); moved = false; }
            int last = cubic ? i + 2 : i;
            if (cubic) sink.curveTo(x, y, s16(d, px + 4 * (i + 1)), s16(d, px + 4 * (i + 1) + 2), s16(d, px + 4 * last), s16(d, px + 4 * last + 2));
            else sink.lineTo(x, y);
            if ((d[tp + last] & 8) != 0 && nextIsMoveOrEnd(d, tp, n, last)) sink.closePath();
            i = last + 1;
        }
        if (begun) sink.end();
    }

    /**
     * {@code pen} with round corners where mitred ones make no sense: an outline wider than the shape it outlines
     * (BORD10_'s 74-unit outlines on 30-unit squiggles).  There every sharp turn, mostly the turns inside tiny curve
     * segments, mitres into a long spike; Corel's own renderers draw those spikes, each a little differently, but the
     * artist plainly never meant them.  The shape's size is the box around its points, control points included.
     */
    private static VectorDrawing.Pen cornersFor(VectorDrawing.Pen pen, byte[] d, int px, int n) {
        if (pen == null || pen.join() != java.awt.BasicStroke.JOIN_MITER || n <= 2) return pen;   // one segment: no corners
        int x0 = Integer.MAX_VALUE, y0 = Integer.MAX_VALUE, x1 = Integer.MIN_VALUE, y1 = Integer.MIN_VALUE;
        for (int i = 0; i < n; i++) {
            int x = s16(d, px + 4 * i), y = s16(d, px + 4 * i + 2);
            x0 = Math.min(x0, x); x1 = Math.max(x1, x);
            y0 = Math.min(y0, y); y1 = Math.max(y1, y);
        }
        int side = Math.min(x1 - x0, y1 - y0);   // 0: a straight line, which has no corners to spike
        return side > 0 && pen.drawnWidth() > side ? pen.withJoin(java.awt.BasicStroke.JOIN_ROUND) : pen;
    }

    /** A closed subpath carries its 0x08 flag on its last segment; close only there. */
    private static boolean nextIsMoveOrEnd(byte[] d, int tp, int n, int i) {
        return i + 1 >= n || (d[tp + i + 1] & 0xC0) == 0;
    }

    // ------------------------------------------------------------------ preview bitmap

    /** The embedded 96x96 preview (dithered, low quality): used only if the vector data cannot be decoded. */
    public static BufferedImage preview(byte[] d) throws IOException {
        Chunk c = topLevel(d, d.length).get("DISP");
        if (c == null || c.len() < 4 + 40 + 1024) throw new IOException("No preview");
        int o = c.dataOff() + 4;
        int w = s32(d, o + 4), h = s32(d, o + 8), bpp = u16(d, o + 14);
        if (bpp != 8 || w <= 0 || h <= 0 || w > 1024 || h > 1024) throw new IOException("Unsupported preview");
        int pal = o + 40, px = pal + 1024;
        if (px + w * h > c.dataOff() + c.len()) throw new IOException("Truncated preview");
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int idx = d[px + (h - 1 - y) * w + x] & 0xff;
                img.setRGB(x, y, (d[pal + 4 * idx + 2] & 0xff) << 16 | (d[pal + 4 * idx + 1] & 0xff) << 8 | (d[pal + 4 * idx] & 0xff));
            }
        }
        return img;
    }
}

package gallery.codec;

import gallery.drawing.Drawing;
import gallery.drawing.VectorDrawing;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.PathIterator;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayDeque;
import java.util.Arrays;
import java.util.List;
import java.util.HashMap;
import java.util.function.IntFunction;
import java.util.function.ToIntFunction;

/**
 * A read-only {@link VectorDrawing} packed into four primitive arrays, for the thumbnail cache only (exports always
 * decode the file again into a full {@link VectorDrawing}).  Coordinates are CMX's own 16-bit integers, stored
 * losslessly as zigzag varint deltas: most points are near the previous one, so they take one byte instead of two.
 * Fills are turned into {@link Paint}s once, when the drawing is built.  Drawing it allocates almost nothing (one
 * reusable {@link Shape} decodes the arrays as it walks them), so thumbnails can be redrawn as often as needed
 * without making garbage.  It paints exactly what the equivalent VectorDrawing paints.
 * <p>
 * The arrays come from a shared pool and go back to it through {@link #recycle()}, so scrolling through thousands of
 * thumbnails reuses the same memory instead of making garbage.
 */
public final class CompactDrawing implements Drawing {
    private static final int MOVE = 0, LINE = 1, CUBIC = 2, CLOSE = 3;

    private final Rectangle2D bounds;
    private final int n;              // number of shapes; the arrays are pooled, so may be longer than needed
    private final int xyBase;         // where the coordinates start in data
    /**
     * Segment types, 2 bits each (4 per byte, lowest bits first), then from {@code xyBase} the coordinates: per shape,
     * x and y alternately, each a zigzag varint of the difference from the shape's previous x (or y), starting at 0.
     */
    private byte[] data;
    /** Per shape i: [2i] = first segment; [2i+1] = (first coordinate byte, relative to xyBase) << 1 | outline behind fill. [2n] = end. */
    private int[] index;
    private Object[] paint;           // per shape i: [2i] = fill Paint (or a VectorDrawing.Picture / Clip), [2i+1] = VectorDrawing.Pen; null = none
    private float[] penWidth;         // per shape

    private CompactDrawing(Rectangle2D bounds, int n, int xyBase, byte[] data, int[] index, Object[] paint, float[] penWidth) {
        this.bounds = bounds;
        this.n = n;
        this.xyBase = xyBase;
        this.data = data;
        this.index = index;
        this.paint = paint;
        this.penWidth = penWidth;
    }

    @Override public Rectangle2D bounds() { return bounds; }

    /**
     * Returns the arrays to the pool.  The caller guarantees no thread is drawing it or will draw it again; using it
     * afterwards fails.  Calling it twice does nothing.
     */
    public void recycle() {
        if (data == null) return;
        Arrays.fill(paint, 0, 2 * n, null);   // don't keep gradients alive from the pool
        BYTES.give(data);
        INTS.give(index);
        OBJECTS.give(paint);
        FLOATS.give(penWidth);
        data = null;
        index = null;
        paint = null;
        penWidth = null;
    }

    /** Same as {@link VectorDrawing#draw}: hairlines kept at least ~0.8 device pixels wide. */
    @Override public void draw(Graphics2D g) {
        AffineTransform t = g.getTransform();
        double scale = Math.sqrt(Math.abs(t.getDeterminant()));
        if (scale <= 0) scale = 1;
        double minWidth = 0.8 / scale;
        Paint oldPaint = g.getPaint();
        Stroke oldStroke = g.getStroke();
        ShapeView shape = new ShapeView();
        Stroke stroke = null;
        VectorDrawing.Pen strokePen = null;   // the pen stroke was made for (pens are shared per outline)
        for (int i = 0; i < n; i++) {
            shape.item = i;
            if (paint[2 * i] instanceof VectorDrawing.Picture pic) { pic.draw(g); continue; }
            if (paint[2 * i] instanceof VectorDrawing.Clip clip) { clip.draw(g); continue; }
            if (paint[2 * i] instanceof VectorDrawing text) { text.draw(g); continue; }   // text, at full precision
            Paint fill = (Paint) paint[2 * i];
            VectorDrawing.Pen pen = (VectorDrawing.Pen) paint[2 * i + 1];
            boolean under = pen != null && (index[2 * i + 1] & 1) != 0;
            for (int pass = 0; pass < 3; pass++) {
                if (pass == 1) {
                    if (fill != null) { g.setPaint(fill); g.fill(shape); }
                } else if (pen != null && (pass == 0) == under) {
                    if (pen != strokePen) { stroke = pen.stroke(minWidth); strokePen = pen; }
                    g.setPaint(VectorDrawing.color(pen.rgb()));
                    g.setStroke(stroke);
                    g.draw(shape);
                }
            }
        }
        g.setPaint(oldPaint);
        g.setStroke(oldStroke);
    }

    /** One shape of the drawing as a java.awt.Shape.  Reuses a single iterator: one iteration at a time, one thread. */
    private final class ShapeView implements Shape {
        int item;
        private final Iter iter = new Iter();

        @Override public PathIterator getPathIterator(AffineTransform at) { iter.start(item, at); return iter; }
        @Override public PathIterator getPathIterator(AffineTransform at, double flatness) {
            return toPath(item).getPathIterator(at, flatness);
        }
        // rarely used by Java2D: answer them from an ordinary path
        @Override public Rectangle getBounds() { return toPath(item).getBounds(); }
        @Override public Rectangle2D getBounds2D() { return toPath(item).getBounds2D(); }
        @Override public boolean contains(double x, double y) { return toPath(item).contains(x, y); }
        @Override public boolean contains(Point2D p) { return toPath(item).contains(p); }
        @Override public boolean intersects(double x, double y, double w, double h) { return toPath(item).intersects(x, y, w, h); }
        @Override public boolean intersects(Rectangle2D r) { return toPath(item).intersects(r); }
        @Override public boolean contains(double x, double y, double w, double h) { return toPath(item).contains(x, y, w, h); }
        @Override public boolean contains(Rectangle2D r) { return toPath(item).contains(r); }
    }

    /** Walks one shape, decoding each segment's points as it moves onto it. */
    private final class Iter implements PathIterator {
        private int s, end, p, x, y, type;
        private AffineTransform at;
        private final double[] pts = new double[6], tmp = new double[6];

        void start(int item, AffineTransform at) {
            s = index[2 * item];
            end = index[2 * item + 2];
            p = xyBase + (index[2 * item + 1] >>> 1);
            x = y = 0;
            this.at = at == null || at.isIdentity() ? null : at;
            load();
        }

        private void load() {
            if (s >= end) return;
            type = (data[s >> 2] >>> ((s & 3) << 1)) & 3;
            for (int k = 0, np = points(type); k < np; k++) {
                x += readZigzag();
                y += readZigzag();
                pts[2 * k] = (short) x;   // deltas were taken between 16-bit values: wrap back into range
                pts[2 * k + 1] = -(short) y;
            }
        }

        private int readZigzag() {
            int v = 0, shift = 0, b;
            do {
                b = data[p++];
                v |= (b & 0x7F) << shift;
                shift += 7;
            } while (b < 0);
            return (v >>> 1) ^ -(v & 1);
        }

        @Override public int getWindingRule() { return WIND_EVEN_ODD; }
        @Override public boolean isDone() { return s >= end; }
        @Override public void next() { s++; load(); }

        @Override public int currentSegment(double[] c) {
            int np = points(type);
            System.arraycopy(pts, 0, c, 0, 2 * np);
            if (at != null && np > 0) at.transform(c, 0, c, 0, np);
            return pathType(type);
        }

        @Override public int currentSegment(float[] c) {
            int t = currentSegment(tmp);
            for (int k = 0; k < 6; k++) c[k] = (float) tmp[k];
            return t;
        }
    }

    private static int points(int t) { return t == CUBIC ? 3 : t == CLOSE ? 0 : 1; }

    private static int pathType(int t) {
        return switch (t) {
            case MOVE -> PathIterator.SEG_MOVETO;
            case LINE -> PathIterator.SEG_LINETO;
            case CUBIC -> PathIterator.SEG_CUBICTO;
            default -> PathIterator.SEG_CLOSE;
        };
    }

    /** Shape i as an ordinary path (for the rarely used Shape methods). */
    private Path2D.Double toPath(int i) {
        Iter it = new Iter();
        it.start(i, null);
        Path2D.Double path = new Path2D.Double(Path2D.WIND_EVEN_ODD);
        path.append(it, false);
        return path;
    }

    /**
     * For the tools in {@code gallery.tools}: {bytes held in the arrays (refs counted as 4), coordinates, segments, bytes
     * of data used, shapes}.
     */
    public long[] stats() {
        int segs = index[2 * n];
        int coordBytes = 0;
        if (n > 0) {
            // the last shape's end is not stored: decode it
            Iter it = new Iter();
            it.start(n - 1, null);
            while (!it.isDone()) it.next();
            coordBytes = it.p - xyBase;
        }
        long coords = 0;
        for (int s = 0; s < segs; s++) coords += 2L * points((data[s >> 2] >>> ((s & 3) << 1)) & 3);
        long held = data.length + 4L * index.length + 4L * paint.length + 4L * penWidth.length;
        return new long[]{held, coords, segs, xyBase + coordBytes, n};
    }

    // ------------------------------------------------------------ array pool

    /** Spare arrays kept for reuse, all types together (object references counted as 4 bytes). */
    private static final long POOL_BYTES = 32L << 20;
    private static long pooledBytes;   // guarded by POOL_LOCK
    private static final Object POOL_LOCK = new Object();
    private static final Pool<byte[]> BYTES = new Pool<>(byte[]::new, a -> a.length, 1);
    private static final Pool<int[]> INTS = new Pool<>(int[]::new, a -> a.length, 4);
    private static final Pool<Object[]> OBJECTS = new Pool<>(Object[]::new, a -> a.length, 4);
    private static final Pool<float[]> FLOATS = new Pool<>(float[]::new, a -> a.length, 4);

    /**
     * Rounds a length up to its size class: 16 and up, multiples of a quarter of a power of two (16, 20, 24, 28, 32,
     * 40, ...), so an array wastes at most 25% and few sizes are needed.
     */
    static int sizeClass(int len) {
        if (len <= 16) return 16;
        int base = Integer.highestOneBit(len - 1), step = base >> 2;
        return base + (len - base + step - 1) / step * step;
    }

    private static final class Pool<A> {
        private final HashMap<Integer, ArrayDeque<A>> free = new HashMap<>();
        private final IntFunction<A> make;
        private final ToIntFunction<A> length;
        private final int elementBytes;

        Pool(IntFunction<A> make, ToIntFunction<A> length, int elementBytes) {
            this.make = make;
            this.length = length;
            this.elementBytes = elementBytes;
        }

        /** An array of at least {@code len} elements, whose contents are undefined. */
        A take(int len) {
            int c = sizeClass(len);
            synchronized (POOL_LOCK) {
                ArrayDeque<A> q = free.get(c);
                A a = q == null ? null : q.pollFirst();
                if (a != null) {
                    pooledBytes -= (long) c * elementBytes;
                    return a;
                }
            }
            return make.apply(c);
        }

        void give(A a) {
            int c = length.applyAsInt(a);
            long bytes = (long) c * elementBytes;
            synchronized (POOL_LOCK) {
                if (pooledBytes + bytes > POOL_BYTES) return;   // full: let the GC have it
                free.computeIfAbsent(c, k -> new ArrayDeque<>()).addFirst(a);
                pooledBytes += bytes;
            }
        }
    }

    // ------------------------------------------------------------ building

    /**
     * Builds CompactDrawings from the decoder's shapes.  Reusable (one per thread): its working arrays only grow, and
     * the finished drawing's arrays come from the pool, so after warming up, building a drawing makes little garbage.
     */
    static final class Builder implements CcxDecoder.Sink {
        // working form: plain 16-bit coordinates and one byte per segment, encoded by build()
        private short[] xy = new short[8192];
        private byte[] seg = new byte[4096];
        private int nxy, nseg, n;
        private int[] segStart = new int[256], xyStart = new int[256];
        private Object[] fill = new Object[256];   // Paint, or a Picture
        private VectorDrawing.Pen[] pen = new VectorDrawing.Pen[256];
        private float[] penWidth = new float[256];
        private boolean[] behind = new boolean[256];
        private byte[] enc = new byte[16384];
        private VectorDrawing.Fill curFill;
        private final Path2D.Double tmp = new Path2D.Double(Path2D.WIND_EVEN_ODD, 1024);
        // colours already made for this drawing (most drawings use a few dozen)
        private final int[] rgbs = new int[64];
        private final Color[] colors = new Color[64];
        private int ncol;

        void reset() {
            Arrays.fill(fill, 0, n, null);   // don't keep the last drawing's gradients alive
            nxy = nseg = n = ncol = 0;
            Arrays.fill(colors, null);
        }

        @Override public void begin(VectorDrawing.Fill f, VectorDrawing.Pen p, int nodes) {
            if (n + 1 >= segStart.length) {
                int c = segStart.length * 2;
                segStart = Arrays.copyOf(segStart, c);
                xyStart = Arrays.copyOf(xyStart, c);
                fill = Arrays.copyOf(fill, c);
                pen = Arrays.copyOf(pen, c);
                penWidth = Arrays.copyOf(penWidth, c);
                behind = Arrays.copyOf(behind, c);
            }
            // each node adds at most 2 coordinates, and at most one segment plus a close
            if (nxy + 2 * nodes > xy.length) xy = Arrays.copyOf(xy, Math.max(xy.length * 2, nxy + 2 * nodes));
            if (nseg + 2 * nodes > seg.length) seg = Arrays.copyOf(seg, Math.max(seg.length * 2, nseg + 2 * nodes));
            segStart[n] = nseg;
            xyStart[n] = nxy;
            curFill = f;
            pen[n] = p;
            penWidth[n] = p == null ? 0 : (float) p.width();
            behind[n] = p != null && p.behind();
        }

        @Override public void moveTo(int x, int y) { seg[nseg++] = MOVE; xy[nxy++] = (short) x; xy[nxy++] = (short) y; }
        @Override public void lineTo(int x, int y) { seg[nseg++] = LINE; xy[nxy++] = (short) x; xy[nxy++] = (short) y; }
        @Override public void curveTo(int x1, int y1, int x2, int y2, int x3, int y3) {
            seg[nseg++] = CUBIC;
            xy[nxy++] = (short) x1; xy[nxy++] = (short) y1;
            xy[nxy++] = (short) x2; xy[nxy++] = (short) y2;
            xy[nxy++] = (short) x3; xy[nxy++] = (short) y3;
        }
        @Override public void closePath() { seg[nseg++] = CLOSE; }

        /** A picture: a shape with no segments, whose fill slot holds the picture. */
        @Override public void image(VectorDrawing.Picture picture) {
            begin(VectorDrawing.Fill.NONE, null, 0);
            segStart[n + 1] = nseg;
            xyStart[n + 1] = nxy;
            fill[n] = picture;
            n++;
        }

        /** A full-precision shape (text): kept as a one-item VectorDrawing in the fill slot, drawn the same way. */
        @Override public void shape(Path2D path, VectorDrawing.Fill f, VectorDrawing.Pen p) {
            begin(VectorDrawing.Fill.NONE, null, 0);
            segStart[n + 1] = nseg;
            xyStart[n + 1] = nxy;
            fill[n] = new VectorDrawing(path.getBounds2D(), List.of(new VectorDrawing.Item(path, f, p)));
            n++;
        }

        /** A PowerClip's contents: like a picture, a shape with no segments holding the clip in its fill slot. */
        @Override public void clip(VectorDrawing.Clip clip) {
            begin(VectorDrawing.Fill.NONE, null, 0);
            segStart[n + 1] = nseg;
            xyStart[n + 1] = nxy;
            fill[n] = clip;
            n++;
        }

        @Override public void end() {
            VectorDrawing.Fill f = curFill;
            segStart[n + 1] = nseg;
            xyStart[n + 1] = nxy;
            fill[n] = switch (f.kind()) {
                case NONE -> null;
                case SOLID -> f.opacity() < 1 ? VectorDrawing.paint(f, null) : color(f.rgb());   // a lens: partly transparent
                // gradients depend on the shape's bounds, exactly as VectorDrawing works them out when it draws
                default -> VectorDrawing.paint(f, f.box() != null ? f.box() : itemBounds(n));
            };
            n++;
        }

        private Rectangle2D itemBounds(int i) {
            // as VectorDrawing.Item.of: the bounds of the picture's outline
            if (fill[i] instanceof VectorDrawing.Picture p) return new Path2D.Double(p.toModel().createTransformedShape(
                    new Rectangle2D.Double(0, 0, p.image().getWidth(), p.image().getHeight()))).getBounds2D();
            if (fill[i] instanceof VectorDrawing.Clip c) return c.path().getBounds2D();
            if (fill[i] instanceof VectorDrawing vd) return vd.items().get(0).path().getBounds2D();
            tmp.reset();
            int p = xyStart[i];
            for (int s = segStart[i]; s < segStart[i + 1]; s++) {
                switch (seg[s]) {
                    case MOVE -> tmp.moveTo(xy[p], -xy[p + 1]);
                    case LINE -> tmp.lineTo(xy[p], -xy[p + 1]);
                    case CUBIC -> tmp.curveTo(xy[p], -xy[p + 1], xy[p + 2], -xy[p + 3], xy[p + 4], -xy[p + 5]);
                    default -> tmp.closePath();
                }
                p += points(seg[s]) * 2;
            }
            return tmp.getBounds2D();
        }

        @Override public Rectangle2D contentBounds() {
            Rectangle2D u = null;
            for (int i = 0; i < n; i++) {
                Rectangle2D b = itemBounds(i);
                u = u == null ? b : u.createUnion(b);
            }
            return u;
        }

        private Color color(int rgb) {
            for (int i = 0; i < ncol; i++) if (rgbs[i] == rgb) return colors[i];
            Color c = VectorDrawing.color(rgb);
            if (ncol < rgbs.length) { rgbs[ncol] = rgb; colors[ncol++] = c; }
            return c;
        }

        CompactDrawing build(Rectangle2D bounds) {
            // coordinates: each shape's deltas start from 0, so a shape can be decoded on its own
            if (enc.length < 3 * nxy) enc = new byte[Math.max(enc.length * 2, 3 * nxy)];   // ≤ 3 bytes a coordinate
            int[] index = INTS.take(2 * n + 1);
            int e = 0;
            for (int i = 0; i < n; i++) {
                index[2 * i] = segStart[i];
                index[2 * i + 1] = e << 1 | (behind[i] ? 1 : 0);
                int px = 0, py = 0;
                for (int k = xyStart[i]; k < xyStart[i + 1]; k += 2) {
                    e = writeZigzag(enc, e, xy[k] - px);
                    e = writeZigzag(enc, e, xy[k + 1] - py);
                    px = xy[k];
                    py = xy[k + 1];
                }
            }
            index[2 * n] = nseg;
            int segBytes = (nseg + 3) >> 2;
            byte[] data = BYTES.take(segBytes + e);
            Arrays.fill(data, 0, segBytes, (byte) 0);
            for (int s = 0; s < nseg; s++) data[s >> 2] |= (byte) (seg[s] << ((s & 3) << 1));
            System.arraycopy(enc, 0, data, segBytes, e);
            Object[] paint = OBJECTS.take(2 * n);
            for (int i = 0; i < n; i++) {
                paint[2 * i] = fill[i];
                paint[2 * i + 1] = pen[i];
            }
            float[] widths = FLOATS.take(n);
            System.arraycopy(penWidth, 0, widths, 0, n);
            return new CompactDrawing(bounds, n, segBytes, data, index, paint, widths);
        }

        private static int writeZigzag(byte[] b, int p, int v) {
            int z = (v << 1) ^ (v >> 31);
            while ((z & ~0x7F) != 0) {
                b[p++] = (byte) (z & 0x7F | 0x80);
                z >>>= 7;
            }
            b[p++] = (byte) z;
            return p;
        }
    }
}

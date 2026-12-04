package gallery.drawing;

import java.awt.*;
import java.awt.geom.AffineTransform;
import java.awt.geom.Path2D;
import java.awt.geom.Point2D;
import java.awt.geom.Rectangle2D;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;

/** Format-neutral vector model: filled/stroked paths in painter's order. Coordinates have y pointing down. */
public final class VectorDrawing implements Drawing {

    public record Stop(double pos, int rgb) {}

    /**
     * A fill.  For gradients (CorelDRAW's fountain fills): {@code angleDeg} is counter-clockwise from "left to right";
     * {@code pad} is the edge pad as a share (0..0.45) of the gradient at each end that stays the end colour (linear
     * and radial only); {@code centreX}, {@code centreY} place the centre of a radial or conical fill as a share of the
     * shape's bounding box (0.5, 0.5 = its middle; y down).  {@code box}, when set, is the box the fill is laid out in
     * instead of the shape's bounds: the box CorelDRAW stored with the shape (see {@link #boxFor}).
     */
    public record Fill(Kind kind, int rgb, double angleDeg, List<Stop> stops, double pad, double centreX, double centreY, Tile tile,
                       double opacity, Rectangle2D box) {
        /**
         * CONICAL: the colour depends on the direction from the centre (see {@link #conicalPos}).  SQUARE: on the
         * distance from the centre along the fill's rotated axes, the larger of the two (concentric squares; see
         * {@link #squarePos}).  PATTERN: the shape is
         * tiled with {@code tile}; {@code rgb} is then the tile's average colour, for formats that cannot tile.
         */
        public enum Kind { NONE, SOLID, LINEAR, RADIAL, CONICAL, SQUARE, PATTERN }
        public static final Fill NONE = new Fill(Kind.NONE, 0, 0, List.of());
        public Fill(Kind kind, int rgb, double angleDeg, List<Stop> stops) { this(kind, rgb, angleDeg, stops, 0, 0.5, 0.5, null, 1, null); }
        public Fill(Kind kind, int rgb, double angleDeg, List<Stop> stops, double pad, double centreX, double centreY) {
            this(kind, rgb, angleDeg, stops, pad, centreX, centreY, null, 1, null);
        }
        /**
         * This fill drawn {@code opacity} opaque (0..1), as CorelDRAW's transparency lens draws a shape.  Honoured for solid
         * fills, the only kind lenses use on the discs.
         */
        public Fill withOpacity(double opacity) { return new Fill(kind, rgb, angleDeg, stops, pad, centreX, centreY, tile, opacity, box); }
        /** This fill laid out in {@code box} rather than in its shape's bounds. */
        public Fill withBox(Rectangle2D box) { return new Fill(kind, rgb, angleDeg, stops, pad, centreX, centreY, tile, opacity, box); }
        /**
         * The box this fill is laid out in on {@code shape}: its own {@link #box} if it has one, else the shape's bounds.
         * CorelDRAW lays fills out in the box it stored with each shape, which is the shape's extent except for shapes
         * split off a larger one (text broken into letters keeps the whole text's box: COLOPHN3's rainbow letters).
         */
        public Rectangle2D boxFor(java.awt.Shape shape) { return box != null ? box : shape.getBounds2D(); }
        public static Fill pattern(Tile tile) { return new Fill(Kind.PATTERN, tile.averageRgb(), 0, List.of(), 0, 0.5, 0.5, tile, 1, null); }
        public boolean isGradient() { return kind == Kind.LINEAR || kind == Kind.RADIAL || kind == Kind.CONICAL || kind == Kind.SQUARE; }
        /** Gradients no output format has, written as bands of flat colour (see {@link VectorDrawing#bandRegion}). */
        public boolean isBanded() { return kind == Kind.CONICAL || kind == Kind.SQUARE; }
        private static final Fill[] SOLID = new Fill[4096];   // recently used solid fills (immutable: sharing is safe)
        public static Fill solid(int rgb) {
            int h = (rgb ^ rgb >>> 12) & (SOLID.length - 1);
            Fill f = SOLID[h];
            if (f == null || f.rgb != rgb) SOLID[h] = f = new Fill(Kind.SOLID, rgb, 0, List.of());
            return f;
        }
    }

    /**
     * The repeating tile of a pattern or texture fill: either a bitmap ({@code image}, stretched over one tile) or vector
     * art ({@code art}, whose region {@code source} is stretched over one tile).  Tiles are {@code width} x {@code height}
     * drawing units; the first sits at the shape's bottom-left corner, moved by {@code offsetX}, {@code offsetY} (shares
     * of a tile, y up), as libcdr places CorelDRAW's tiles.  A size of 0 (texture fills) stretches one tile over the
     * shape's box.
     */
    public record Tile(java.awt.image.BufferedImage image, VectorDrawing art, Rectangle2D source,
                       double width, double height, double offsetX, double offsetY) {
        /** One tile's rectangle for a shape with bounds {@code b}: tiles repeat from there in every direction. */
        public Rectangle2D anchor(Rectangle2D b) {
            if (!(width > 0) || !(height > 0)) return new Rectangle2D.Double(b.getX(), b.getY(), Math.max(b.getWidth(), 1e-6), Math.max(b.getHeight(), 1e-6));
            return new Rectangle2D.Double(b.getMinX() + offsetX * width, b.getMaxY() - height - offsetY * height, width, height);
        }

        /** The tile drawn into an image of {@code w} x {@code h} pixels (transparent where it has no paint). */
        public java.awt.image.BufferedImage raster(int w, int h) {
            java.awt.image.BufferedImage img = new java.awt.image.BufferedImage(w, h, java.awt.image.BufferedImage.TYPE_INT_ARGB_PRE);
            Graphics2D g = img.createGraphics();
            g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
            g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
            if (image != null) g.drawImage(image, 0, 0, w, h, null);
            else {
                g.scale(w / source.getWidth(), h / source.getHeight());
                g.translate(-source.getX(), -source.getY());
                art.draw(g);
            }
            g.dispose();
            return img;
        }

        /** The tile's mean colour (opaque), for formats that cannot repeat it. */
        public int averageRgb() {
            java.awt.image.BufferedImage r = raster(16, 16);
            long[] sum = new long[4];
            for (int y = 0; y < 16; y++)
                for (int x = 0; x < 16; x++) {
                    int c = r.getRGB(x, y), a = c >>> 24;
                    sum[0] += a; sum[1] += ((c >> 16) & 255) * a; sum[2] += ((c >> 8) & 255) * a; sum[3] += (c & 255) * a;
                }
            if (sum[0] == 0) return 0xFFFFFF;
            return (int) (sum[1] / sum[0]) << 16 | (int) (sum[2] / sum[0]) << 8 | (int) (sum[3] / sum[0]);
        }
    }

    /** {@code behind}: the outline is painted underneath the fill, so only its outer half shows. */
    public record Pen(int rgb, double width, boolean behind, int cap, int join, float[] dash, AffineTransform nib) {
        /**
         * Corners sharper than this are bevelled, as Java2D's ratio (1 / sin(angle / 2)).  Measured against the Gallery
         * viewer's WMF exports: COLOPHN3's mouth corner (ratio 22.5) is bevelled there, so the limit is below 22.5;
         * COLOPHN3's face scores worse below 19, SYMBL92 and RecycleA below 15.  5.5 degrees (20.8) sits in between;
         * the 5 degrees (22.9) used before drew a spike from COLOPHN3's mouth.
         */
        public static final float MITER_LIMIT = (float) (1 / Math.sin(Math.toRadians(2.75)));

        public Pen(int rgb, double width, boolean behind) {
            this(rgb, width, behind, BasicStroke.CAP_ROUND, BasicStroke.JOIN_ROUND, null, null);
        }

        /** A calligraphic pen: its nib is not round (see {@link #nib}). */
        public boolean calligraphic() { return nib != null; }

        /** The line's width in drawing units, a calligraphic nib's scaling included. */
        public double drawnWidth() { return width * (nib == null ? 1 : Math.sqrt(Math.abs(nib.getDeterminant()))); }

        /** This pen with corners drawn as {@code join} instead. */
        public Pen withJoin(int join) { return join == this.join ? this : new Pen(rgb, width, behind, cap, join, dash, nib); }

        /** Dash and gap lengths in drawing units for a line {@code w} wide (an even count), or null for a solid line. */
        public float[] dashArray(double w) {
            if (dash == null || dash.length == 0) return null;
            float[] d = new float[dash.length % 2 == 0 ? dash.length : dash.length * 2];
            for (int i = 0; i < d.length; i++) d[i] = (float) Math.max(1e-3, dash[i % dash.length] * w);
            return d;
        }

        /**
         * The Java2D stroke: {@code width} (at least {@code minWidth}) with this pen's caps, joins and dashes ({@code dash}
         * in multiples of the width, as CorelDRAW stores them).  A calligraphic pen strokes in its nib's space: the
         * outline of a round pen of that width, mapped by {@code nib}, is the outline the nib sweeps.
         */
        public Stroke stroke(double minWidth) {
            float w = (float) Math.max(width, minWidth);
            float[] d = dashArray(w);
            // a line widened to the thinnest visible width is a hairline: its ends and corners are a pixel at most,
            // drawn round as Corel's (and Windows') one-pixel pens draw them
            boolean hair = width < minWidth;
            BasicStroke base = new BasicStroke(w, hair ? BasicStroke.CAP_ROUND : cap, hair ? BasicStroke.JOIN_ROUND : join, MITER_LIMIT, d, 0);
            if (nib == null) return base;
            try {
                AffineTransform inv = nib.createInverse();
                return s -> nib.createTransformedShape(base.createStrokedShape(inv.createTransformedShape(s)));
            } catch (java.awt.geom.NoninvertibleTransformException e) {
                return base;
            }
        }
    }

    /**
     * A bitmap embedded in the drawing: {@code toModel} maps the image's pixel space (x right, y down, the image
     * covering 0..width x 0..height) into drawing coordinates.  Pixels may be transparent.
     */
    public record Picture(java.awt.image.BufferedImage image, AffineTransform toModel) {
        /** The outline of the area the picture covers, in drawing coordinates. */
        public Path2D outline() {
            return new Path2D.Double(toModel.createTransformedShape(new Rectangle2D.Double(0, 0, image.getWidth(), image.getHeight())));
        }

        public Rectangle2D bounds() { return outline().getBounds2D(); }

        public void draw(Graphics2D g) { g.drawImage(image, toModel, null); }
    }

    /**
     * CorelDRAW's PowerClip: {@code contents} drawn only inside {@code path} (even-odd).  The container's own fill and
     * outline are separate items around it.
     */
    public record Clip(Path2D path, VectorDrawing contents) {
        public void draw(Graphics2D g) {
            Shape old = g.getClip();
            g.clip(path);
            contents.draw(g);
            g.setClip(old);
        }
    }

    /**
     * A shape (fill and outline), a picture ({@code picture} set) or a PowerClip's contents ({@code clip} set); for the
     * last two the path is their outline and is not drawn.
     */
    public record Item(Path2D path, Fill fill, Pen pen, Picture picture, Clip clip) {
        public Item(Path2D path, Fill fill, Pen pen) { this(path, fill, pen, null, null); }

        public static Item of(Picture p) { return new Item(p.outline(), Fill.NONE, null, p, null); }

        public static Item of(Clip c) { return new Item(c.path(), Fill.NONE, null, null, c); }
    }

    /**
     * A group of objects as CorelDRAW grouped them: items {@code from} (inclusive) to {@code to} (exclusive).  Groups
     * nest (a group inside another lies within its range) and never partly overlap.  Drawing ignores them; exports
     * that can hold groups keep them.
     */
    public record Group(int from, int to) {}

    private final Rectangle2D bounds;
    private final List<Item> items;
    private final List<Group> groups;
    /** How many groups open before item i, and close after item i (indexed by i). */
    private final int[] opening, closing;

    public VectorDrawing(Rectangle2D bounds, List<Item> items) { this(bounds, items, List.of()); }

    public VectorDrawing(Rectangle2D bounds, List<Item> items, List<Group> groups) {
        this.bounds = bounds;
        this.items = List.copyOf(items);
        List<Group> ok = new ArrayList<>();
        for (Group g : groups) if (g.from() >= 0 && g.to() <= this.items.size() && g.from() < g.to()) ok.add(g);
        this.groups = List.copyOf(ok);
        int n = this.items.size();
        opening = new int[n];
        closing = new int[n];
        for (Group g : this.groups) {
            opening[g.from()]++;
            closing[g.to() - 1]++;
        }
    }

    @Override public Rectangle2D bounds() { return bounds; }
    @Override public VectorDrawing asVector() { return this; }
    public List<Item> items() { return items; }
    /** The drawing's groups (see {@link Group}), outer before inner where they start together. */
    public List<Group> groups() { return groups; }
    /** How many groups start at item {@code i}: an export opens that many groups before writing it. */
    public int groupsOpening(int i) { return opening[i]; }
    /** How many groups end with item {@code i}: an export closes that many after writing it. */
    public int groupsClosing(int i) { return closing[i]; }

    private static final Color[] COLORS = new Color[4096];   // recently used colours (immutable: sharing is safe)

    /** The opaque colour {@code rgb}. */
    public static Color color(int rgb) {
        int h = (rgb ^ rgb >>> 12) & (COLORS.length - 1);
        Color c = COLORS[h];
        if (c == null || (c.getRGB() & 0xFFFFFF) != (rgb & 0xFFFFFF)) COLORS[h] = c = new Color(rgb);
        return c;
    }

    // ---------------------------------------------------------------- gradient geometry (shared by all writers)

    /*
     * Geometry as CorelDRAW draws fountain fills, from libcdr (LibreOffice's Corel importer) and checked against the
     * previews Corel embedded in ~1,000 files: the edge pad trims both ends of a linear or radial blend; a radial or
     * conical centre is offset as a share of the box; a radial blend reaches the box's farthest corner from its centre.
     */

    /** Linear gradient axis for a shape: {x0, y0, x1, y1}: the first stop at (x0, y0), the last at (x1, y1). */
    public static double[] linearAxis(Fill f, Rectangle2D b) {
        double a = Math.toRadians(f.angleDeg());
        double dx = Math.cos(a), dy = -Math.sin(a);               // y-up angle -> y-down vector
        double cx = b.getCenterX(), cy = b.getCenterY();
        double half = (Math.abs(b.getWidth() * dx) + Math.abs(b.getHeight() * dy)) / 2 * Math.max(1e-6, 1 - 2 * f.pad());
        return new double[]{cx - dx * half, cy - dy * half, cx + dx * half, cy + dy * half};
    }

    /** Radial gradient: {cx, cy, r}.  The first stop is at the circle, the last at the centre. */
    public static double[] radialCircle(Fill f, Rectangle2D b) {
        double[] c = centre(f, b);
        double dx = Math.max(c[0] - b.getMinX(), b.getMaxX() - c[0]), dy = Math.max(c[1] - b.getMinY(), b.getMaxY() - c[1]);
        return new double[]{c[0], c[1], Math.max(1, Math.hypot(dx, dy) * Math.max(1e-6, 1 - 2 * f.pad()))};
    }

    /** Centre of a radial or conical fill: {cx, cy}. */
    public static double[] centre(Fill f, Rectangle2D b) {
        return new double[]{b.getMinX() + f.centreX() * b.getWidth(), b.getMinY() + f.centreY() * b.getHeight()};
    }

    /**
     * Conical fill: the blend position (0 = first stop, 1 = last) at a point seen from the centre at {@code deg}
     * degrees (counter-clockwise, y up).  The last colour lies along the fill's angle, the first directly opposite, and
     * the blend runs symmetrically down both sides.
     */
    public static double conicalPos(Fill f, double deg) {
        double d = ((deg - f.angleDeg()) % 360 + 540) % 360 - 180;   // -180..180 from the fill's angle
        return 1 - Math.abs(d) / 180;
    }

    /** A square fill's (x, y) in its own frame: from the centre, turned back by the fill's angle (y up). */
    private static double[] squareAxes(Fill f, double[] c, double x, double y) {
        double a = Math.toRadians(f.angleDeg());
        double dx = x - c[0], dy = -(y - c[1]);
        return new double[]{dx * Math.cos(a) + dy * Math.sin(a), -dx * Math.sin(a) + dy * Math.cos(a)};
    }

    /**
     * A square fill's half-size: the smallest square (in the fill's turned frame) reaching the box's corners from the
     * centre, shrunk by the edge pad at both ends as radial fills are.  Of the sizes tried against Corel's previews this
     * fits best (30 files: 11.67 vs 11.76 for the radial fill's farthest-corner distance, 11.72 drawn radial).
     */
    private static double squareRadius(Fill f, Rectangle2D b) {
        double[] c = centre(f, b);
        double r = 0;
        for (double[] k : new double[][]{{b.getMinX(), b.getMinY()}, {b.getMaxX(), b.getMinY()}, {b.getMinX(), b.getMaxY()}, {b.getMaxX(), b.getMaxY()}}) {
            double[] u = squareAxes(f, c, k[0], k[1]);
            r = Math.max(r, Math.max(Math.abs(u[0]), Math.abs(u[1])));
        }
        return Math.max(1, r * Math.max(1e-6, 1 - 2 * f.pad()));
    }

    /** Square fill: the blend position at (x, y): 1 at the centre, 0 at the square of half-size {@code r}. */
    private static double squarePos(Fill f, double[] c, double r, double x, double y) {
        double[] u = squareAxes(f, c, x, y);
        return 1 - Math.max(Math.abs(u[0]), Math.abs(u[1])) / r;
    }

    /**
     * The region of a conical or square fill whose blend position is at least {@code pos}, reaching {@code reach} from
     * the centre: a wedge (conical) or a square (square).  Null when empty.
     */
    public static Path2D bandRegion(Fill f, Rectangle2D b, double pos, double reach) {
        if (f.kind() == Fill.Kind.CONICAL) return conicalWedge(f, b, pos, reach);
        double[] c = centre(f, b);
        double h = pos <= 0 ? Math.max(reach, squareRadius(f, b)) * 2 : squareRadius(f, b) * (1 - pos);
        if (h <= 0) return null;
        double a = Math.toRadians(f.angleDeg());
        double ux = Math.cos(a) * h, uy = -Math.sin(a) * h, vx = Math.sin(a) * h, vy = Math.cos(a) * h;   // y down
        Path2D.Double p = new Path2D.Double();
        p.moveTo(c[0] + ux + vx, c[1] + uy + vy);
        p.lineTo(c[0] - ux + vx, c[1] - uy + vy);
        p.lineTo(c[0] - ux - vx, c[1] - uy - vy);
        p.lineTo(c[0] + ux - vx, c[1] + uy - vy);
        p.closePath();
        return p;
    }

    /** The colour at blend position {@code pos} of the (normalized) stops: linear in RGB, the end colours beyond. */
    public static int colourAt(List<Stop> st, double pos) {
        if (pos <= st.get(0).pos()) return st.get(0).rgb();
        for (int i = 0; i + 1 < st.size(); i++) {
            Stop a = st.get(i), b = st.get(i + 1);
            if (pos <= b.pos()) return mix(a.rgb(), b.rgb(), (pos - a.pos()) / Math.max(1e-9, b.pos() - a.pos()));
        }
        return st.get(st.size() - 1).rgb();
    }

    /** {@code c0} blended towards {@code c1} by {@code u} (0..1), per RGB channel, rounded. */
    public static int mix(int c0, int c1, double u) {
        int r = (int) Math.round(((c0 >> 16) & 255) + (((c1 >> 16) & 255) - ((c0 >> 16) & 255)) * u);
        int g = (int) Math.round(((c0 >> 8) & 255) + (((c1 >> 8) & 255) - ((c0 >> 8) & 255)) * u);
        int b = (int) Math.round((c0 & 255) + ((c1 & 255) - (c0 & 255)) * u);
        return r << 16 | g << 8 | b;
    }

    /** A colour band of a gradient drawn as flat shapes: everything from {@code pos} on is at least this far along. */
    public record Band(double pos, int rgb) {}

    /**
     * A gradient as flat colour bands, for formats without that kind of gradient: one band per 8-bit colour step (so no
     * colour level is skipped).  The first band starts at -infinity (the first stop's colour, beyond the blend); each
     * later band is drawn over the earlier ones and covers everything from its {@code pos} onwards.
     */
    public static List<Band> bands(List<Stop> st, double minWidth) {
        List<Band> out = new ArrayList<>();
        out.add(new Band(Double.NEGATIVE_INFINITY, st.get(0).rgb()));
        for (int i = 0; i + 1 < st.size(); i++) {
            double p0 = st.get(i).pos(), p1 = st.get(i + 1).pos();
            int c0 = st.get(i).rgb(), c1 = st.get(i + 1).rgb();
            int steps = 0;
            for (int sh = 0; sh <= 16; sh += 8) steps = Math.max(steps, Math.abs(((c0 >> sh) & 255) - ((c1 >> sh) & 255)));
            steps = (int) Math.max(1, Math.min(steps, (p1 - p0) / Math.max(minWidth, 1e-9)));
            for (int k = 0; k < steps; k++) {
                int c = mix(c0, c1, (k + 0.5) / steps);
                if (c != out.get(out.size() - 1).rgb()) out.add(new Band(p0 + (p1 - p0) * k / steps, c));
            }
        }
        Stop last = st.get(st.size() - 1);
        if (last.rgb() != out.get(out.size() - 1).rgb()) out.add(new Band(last.pos(), last.rgb()));
        return out;
    }

    /**
     * The region of a conical fill whose blend position is at least {@code pos}: a wedge around the fill's angle,
     * reaching {@code radius} from the centre (so make it reach past the shape).  Null when empty.
     */
    private static Path2D conicalWedge(Fill f, Rectangle2D b, double pos, double radius) {
        double half = 180 * (1 - pos);                          // half the wedge's angle
        if (half <= 0) return null;
        double[] c = centre(f, b);
        Path2D.Double p = new Path2D.Double();
        if (half >= 180) {                                      // everything: a square round the centre
            p.moveTo(c[0] - radius, c[1] - radius); p.lineTo(c[0] + radius, c[1] - radius);
            p.lineTo(c[0] + radius, c[1] + radius); p.lineTo(c[0] - radius, c[1] + radius); p.closePath();
            return p;
        }
        int n = Math.max(1, (int) Math.ceil(2 * half / 10));    // outer edge in <= 10 degree steps, outside the radius
        double r = radius / Math.cos(Math.toRadians(2 * half / n / 2));
        p.moveTo(c[0], c[1]);
        for (int i = 0; i <= n; i++) {
            double a = Math.toRadians(f.angleDeg() - half + 2 * half * i / n);
            p.lineTo(c[0] + r * Math.cos(a), c[1] - r * Math.sin(a));
        }
        p.closePath();
        return p;
    }

    /** Stops sorted, positions as 0..1 and strictly increasing (required by Java2D). */
    public static List<Stop> normalizedStops(Fill f) {
        List<Stop> s = new ArrayList<>(f.stops());
        s.sort(Comparator.comparingDouble(Stop::pos));
        List<Stop> out = new ArrayList<>();
        double last = -1;
        for (Stop st : s) {
            double p = Math.max(0, Math.min(1, st.pos() / 100.0));
            if (p <= last) p = Math.min(1, last + 1e-4);
            out.add(new Stop(p, st.rgb()));
            last = p;
        }
        return out;
    }

    /** The Java2D paint for a fill over a shape with bounds {@code b}. */
    public static Paint paint(Fill f, Rectangle2D b) {
        if (f.kind() == Fill.Kind.SOLID) {
            if (f.opacity() >= 1) return color(f.rgb());
            int a = (int) Math.round(Math.max(0, Math.min(1, f.opacity())) * 255);
            return new Color((f.rgb() >> 16) & 255, (f.rgb() >> 8) & 255, f.rgb() & 255, a);
        }
        if (f.kind() == Fill.Kind.PATTERN) return new PatternPaint(f.tile(), f.tile().anchor(b));
        List<Stop> st = normalizedStops(f);
        if (st.size() < 2 || b.getWidth() < 1e-6 && b.getHeight() < 1e-6) {
            return color(st.isEmpty() ? f.rgb() : st.get(0).rgb());
        }
        if (f.kind() == Fill.Kind.CONICAL) {
            double[] c = centre(f, b);
            return new PositionPaint(st, (x, y) -> conicalPos(f, Math.toDegrees(Math.atan2(-(y - c[1]), x - c[0]))));
        }
        if (f.kind() == Fill.Kind.SQUARE) {
            double[] c = centre(f, b);
            double r = squareRadius(f, b);
            return new PositionPaint(st, (x, y) -> squarePos(f, c, r, x, y));
        }
        // Java2D wants fractions to start at 0 and end at 1
        List<Stop> s = new ArrayList<>(st);
        if (s.get(0).pos() > 0) s.add(0, new Stop(0, s.get(0).rgb()));
        if (s.get(s.size() - 1).pos() < 1) s.add(new Stop(1, s.get(s.size() - 1).rgb()));
        float[] fr = new float[s.size()];
        Color[] cl = new Color[s.size()];
        for (int i = 0; i < fr.length; i++) { fr[i] = (float) s.get(i).pos(); cl[i] = color(s.get(i).rgb()); }
        for (int i = 1; i < fr.length; i++) if (fr[i] <= fr[i - 1]) fr[i] = Math.min(1f, fr[i - 1] + 1e-4f);
        try {
            if (f.kind() == Fill.Kind.RADIAL) {
                double[] c = radialCircle(f, b);
                // Corel's first stop is the outer edge for radial fills; Java2D's is the centre
                Color[] rev = new Color[cl.length];
                float[] rf = new float[fr.length];
                for (int i = 0; i < cl.length; i++) { rev[i] = cl[cl.length - 1 - i]; rf[i] = 1f - fr[fr.length - 1 - i]; }
                return new RadialGradientPaint(new Point2D.Double(c[0], c[1]), (float) c[2], rf, rev);
            }
            double[] a = linearAxis(f, b);
            if (Math.hypot(a[2] - a[0], a[3] - a[1]) < 1e-6) return cl[0];
            return new LinearGradientPaint(new Point2D.Double(a[0], a[1]), new Point2D.Double(a[2], a[3]), fr, cl);
        } catch (IllegalArgumentException e) {
            return cl[0];
        }
    }

    /** Lines are drawn at least this many device pixels wide, so thin outlines stay visible. */
    public static final double MIN_LINE_PX = 0.8;

    private static void stroke(Graphics2D g, Item it, double scale) {
        if (it.pen() == null) return;
        g.setPaint(color(it.pen().rgb()));
        g.setStroke(it.pen().stroke(MIN_LINE_PX / scale));
        g.draw(it.path());
    }

    @Override public void draw(Graphics2D g) {
        AffineTransform t = g.getTransform();
        double scale = Math.sqrt(Math.abs(t.getDeterminant()));
        if (scale <= 0) scale = 1;
        Paint oldPaint = g.getPaint();
        Stroke oldStroke = g.getStroke();
        for (Item it : items) {
            if (it.picture() != null) { it.picture().draw(g); continue; }
            if (it.clip() != null) { it.clip().draw(g); continue; }
            boolean behind = it.pen() != null && it.pen().behind();
            if (behind) stroke(g, it, scale);
            if (it.fill().kind() != Fill.Kind.NONE) {
                Rectangle2D pb = it.fill().boxFor(it.path());
                g.setPaint(paint(it.fill(), pb));
                g.fill(it.path());
            }
            if (!behind) stroke(g, it, scale);
        }
        g.setPaint(oldPaint);
        g.setStroke(oldStroke);
    }
}

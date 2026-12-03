package gallery.drawing;

import java.awt.Paint;
import java.awt.PaintContext;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.Transparency;
import java.awt.geom.AffineTransform;
import java.awt.geom.NoninvertibleTransformException;
import java.awt.geom.Rectangle2D;
import java.awt.image.ColorModel;
import java.awt.image.Raster;
import java.awt.image.WritableRaster;
import java.util.List;

/**
 * A fountain fill Java2D has no gradient for (CorelDRAW's conical and square fills): each pixel's colour comes from its
 * blend position, worked out by {@code position} from the pixel's drawing coordinates.  Colours come from a table of
 * {@link #STEPS} blend positions, finer than 8-bit colour can show.
 */
final class PositionPaint implements Paint {
    /** Blend position (0 = first stop, 1 = last) at drawing coordinates (x, y). */
    interface Position { double at(double x, double y); }

    private static final int STEPS = 1024;
    private final Position position;
    private final int[] table = new int[STEPS + 1];

    PositionPaint(List<VectorDrawing.Stop> stops, Position position) {
        this.position = position;
        for (int i = 0; i <= STEPS; i++) table[i] = 0xFF000000 | VectorDrawing.colourAt(stops, (double) i / STEPS);
    }

    @Override public int getTransparency() { return Transparency.OPAQUE; }

    @Override
    public PaintContext createContext(ColorModel cm, Rectangle deviceBounds, Rectangle2D userBounds, AffineTransform xform,
                                      RenderingHints hints) {
        AffineTransform inv;
        try { inv = xform.createInverse(); } catch (NoninvertibleTransformException e) { inv = new AffineTransform(); }
        AffineTransform toUser = inv;
        return new PaintContext() {
            private WritableRaster cached;

            @Override public void dispose() {}
            @Override public ColorModel getColorModel() { return ColorModel.getRGBdefault(); }

            @Override public Raster getRaster(int x, int y, int w, int h) {
                WritableRaster r = cached;
                if (r == null || r.getWidth() < w || r.getHeight() < h) cached = r = getColorModel().createCompatibleWritableRaster(w, h);
                int[] row = new int[w];
                double[] p = new double[2 * w];
                for (int j = 0; j < h; j++) {
                    for (int i = 0; i < w; i++) { p[2 * i] = x + i + 0.5; p[2 * i + 1] = y + j + 0.5; }
                    toUser.transform(p, 0, p, 0, w);
                    for (int i = 0; i < w; i++) {
                        double pos = Math.max(0, Math.min(1, position.at(p[2 * i], p[2 * i + 1])));
                        row[i] = table[(int) Math.round(pos * STEPS)];
                    }
                    r.setDataElements(0, j, w, 1, row);
                }
                return r;
            }
        };
    }
}

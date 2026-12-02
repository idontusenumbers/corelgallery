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
 * CorelDRAW's conical fountain fill for Java2D, which has no such gradient: each pixel's colour follows its direction
 * from the fill's centre ({@link VectorDrawing#conicalPos}).  Colours come from a table of {@link #STEPS} blend
 * positions, finer than 8-bit colour can show.
 */
final class ConicalPaint implements Paint {
    private static final int STEPS = 1024;
    private final double cx, cy;
    private final VectorDrawing.Fill fill;
    private final int[] table = new int[STEPS + 1];

    ConicalPaint(VectorDrawing.Fill f, Rectangle2D b, List<VectorDrawing.Stop> stops) {
        double[] c = VectorDrawing.centre(f, b);
        cx = c[0];
        cy = c[1];
        fill = f;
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
                        double deg = Math.toDegrees(Math.atan2(-(p[2 * i + 1] - cy), p[2 * i] - cx));   // y up
                        row[i] = table[(int) Math.round(VectorDrawing.conicalPos(fill, deg) * STEPS)];
                    }
                    r.setDataElements(0, j, w, 1, row);
                }
                return r;
            }
        };
    }
}

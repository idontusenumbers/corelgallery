package gallery.drawing;

import java.awt.Paint;
import java.awt.PaintContext;
import java.awt.Rectangle;
import java.awt.RenderingHints;
import java.awt.TexturePaint;
import java.awt.Transparency;
import java.awt.geom.AffineTransform;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.awt.image.ColorModel;

/**
 * A pattern or texture fill for Java2D: the tile repeated from {@code anchor}.  Bitmap tiles are used as they are;
 * vector tiles are drawn at the resolution they are shown at (so they stay sharp when zoomed), and that raster is
 * kept for the next paint at the same size.
 */
final class PatternPaint implements Paint {
    private final VectorDrawing.Tile tile;
    private final Rectangle2D anchor;
    private BufferedImage raster;   // vector tiles: last raster made, and its size
    private int rasterW, rasterH;

    PatternPaint(VectorDrawing.Tile tile, Rectangle2D anchor) {
        this.tile = tile;
        this.anchor = anchor;
    }

    @Override public int getTransparency() { return Transparency.TRANSLUCENT; }

    @Override
    public PaintContext createContext(ColorModel cm, Rectangle deviceBounds, Rectangle2D userBounds, AffineTransform xform,
                                      RenderingHints hints) {
        BufferedImage img = tile.image();
        if (img == null) {
            double scale = Math.sqrt(Math.abs(xform.getDeterminant()));
            int w = (int) Math.max(1, Math.min(2048, Math.ceil(anchor.getWidth() * scale)));
            int h = (int) Math.max(1, Math.min(2048, Math.ceil(anchor.getHeight() * scale)));
            synchronized (this) {
                if (raster == null || rasterW != w || rasterH != h) { raster = tile.raster(w, h); rasterW = w; rasterH = h; }
                img = raster;
            }
        }
        return new TexturePaint(img, anchor).createContext(cm, deviceBounds, userBounds, xform, hints);
    }
}

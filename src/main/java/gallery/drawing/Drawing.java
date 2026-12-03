package gallery.drawing;

import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Rectangle2D;

/** A loaded piece of clipart that can paint itself into any Graphics2D. */
public interface Drawing {
    /** Extent in the drawing's native coordinate space (y grows downward). */
    Rectangle2D bounds();

    /** Paint in native coordinates (caller applies translate/scale). */
    void draw(Graphics2D g);

    /** The resolution-independent model, or null for bitmaps. Only these can be exported as SVG/PDF/EPS. */
    default VectorDrawing asVector() { return null; }

    /** Paints scaled by {@code s} and centred in a {@code w} x {@code h} area at the origin, smoothly (see {@link #smooth}). */
    default void drawCentred(Graphics2D g, double w, double h, double s) {
        smooth(g);
        Rectangle2D b = bounds();
        g.translate(w / 2, h / 2);
        g.scale(s, s);
        g.translate(-b.getCenterX(), -b.getCenterY());
        draw(g);
    }

    /** Rendering hints for drawing clipart well: anti-aliased, bicubic image scaling, exact (pure) strokes. */
    static void smooth(Graphics2D g) {
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_STROKE_CONTROL, RenderingHints.VALUE_STROKE_PURE);
    }
}

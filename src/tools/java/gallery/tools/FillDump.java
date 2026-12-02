package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import java.awt.geom.Rectangle2D;

/**
 * Prints one file's shapes as the decoder sees them (fill kind, pad, centre, angle, box, stops) and, beside them, the
 * raw fountain headers, for checking a single drawing that looks wrong.
 * <p>
 * Args: path suffix, e.g. Clipart/Char_set/Pool/POOL0012.ccx
 */
public final class FillDump {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("Give a path suffix, e.g. Clipart/Char_set/Pool/POOL0012.ccx");
        Catalog cat = ToolSupport.catalog();
        ClipartItem it = ToolSupport.find(cat, args[0]);
        byte[] d = cat.read(it);
        VectorDrawing v = CcxDecoder.decode(d);
        System.out.println(ToolSupport.name(it) + ": " + v.items().size() + " shapes, bounds " + v.bounds());
        int i = 0;
        for (VectorDrawing.Item x : v.items()) {
            VectorDrawing.Fill f = x.fill();
            Rectangle2D b = x.path().getBounds2D();
            StringBuilder stops = new StringBuilder();
            for (VectorDrawing.Stop s : f.stops()) stops.append(String.format(" %.0f%%:%06x", s.pos(), s.rgb() & 0xFFFFFF));
            System.out.printf("%4d %-8s %s pad %.2f centre (%.2f, %.2f) angle %.1f box %.0fx%.0f%s%s%n", i++, f.kind(),
                    f.kind() == VectorDrawing.Fill.Kind.SOLID ? String.format("%06x", f.rgb() & 0xFFFFFF) : "      ",
                    f.pad(), f.centreX(), f.centreY(), f.angleDeg(), b.getWidth(), b.getHeight(), stops,
                    x.pen() == null ? "" : String.format("  pen %06x w %.1f%s", x.pen().rgb() & 0xFFFFFF, x.pen().width(), x.pen().behind() ? " behind" : ""));
        }
        System.out.println("\nraw fountain headers, in order:");
        for (RawCmx.Fountain f : RawCmx.fountains(RawCmx.unpack(d))) System.out.println("  " + f);
        System.exit(0);
    }
}

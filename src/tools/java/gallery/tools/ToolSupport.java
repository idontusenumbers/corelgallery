package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.drawing.Drawing;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.RenderingHints;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Random;

/**
 * Shared by the tools: the user's catalog (~/.corelgallery, discs as added in the app), sampling, and rendering the way
 * Corel framed the 96x96 previews embedded in every CCX file (the drawing fitted and centred, no margin; checked on 150
 * gradient-free files: any other scale or offset matches worse).
 */
final class ToolSupport {
    private ToolSupport() {}

    static Catalog catalog() {
        Catalog cat = new Catalog();
        cat.load();
        if (cat.isEmpty()) throw new IllegalStateException("No discs in the catalog: add them in the app first");
        gallery.codec.CcxDecoder.setFonts(new gallery.catalog.DiscFonts(cat));   // as the app does
        return cat;
    }

    /** The CCX files in a reproducible random order. */
    static List<ClipartItem> shuffledCcx(Catalog cat, long seed) {
        List<ClipartItem> all = new ArrayList<>();
        for (ClipartItem it : cat.search("", Catalog.Filter.VECTOR)) if (it.ext().equals("ccx")) all.add(it);
        Collections.shuffle(all, new Random(seed));
        return all;
    }

    /** The item whose "disc:path" ends with {@code suffix} (e.g. "Clipart/Char_set/Pool/POOL0012.ccx"). */
    static ClipartItem find(Catalog cat, String suffix) {
        for (ClipartItem it : cat.search("", Catalog.Filter.VECTOR))
            if ((it.sourceName() + ":" + it.path()).toLowerCase().endsWith(suffix.toLowerCase())) return it;
        throw new IllegalArgumentException("Not in the catalog: " + suffix);
    }

    static String name(ClipartItem it) { return it.sourceName() + ":" + it.path(); }

    /** {@code d} drawn as Corel drew its previews, on white, anti-aliased. */
    static BufferedImage previewFrame(Drawing d, int w, int h) {
        BufferedImage im = new BufferedImage(w, h, BufferedImage.TYPE_INT_RGB);
        Graphics2D g = im.createGraphics();
        g.setColor(Color.WHITE);
        g.fillRect(0, 0, w, h);
        g.setRenderingHint(RenderingHints.KEY_ANTIALIASING, RenderingHints.VALUE_ANTIALIAS_ON);
        Rectangle2D b = d.bounds();
        double s = Math.min(w / b.getWidth(), h / b.getHeight());
        g.translate(w / 2.0, h / 2.0);
        g.scale(s, s);
        g.translate(-b.getCenterX(), -b.getCenterY());
        d.draw(g);
        g.dispose();
        return im;
    }

    /** RGB per pixel after a 3x3 box blur, which evens out the previews' palette dithering. */
    static double[] blur(BufferedImage im) {
        int w = im.getWidth(), h = im.getHeight();
        double[] o = new double[w * h * 3];
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++)
                for (int c = 0; c < 3; c++) {
                    double s = 0;
                    int n = 0;
                    for (int j = -1; j <= 1; j++)
                        for (int i = -1; i <= 1; i++) {
                            int xx = x + i, yy = y + j;
                            if (xx < 0 || yy < 0 || xx >= w || yy >= h) continue;
                            s += (im.getRGB(xx, yy) >> (16 - 8 * c)) & 255;
                            n++;
                        }
                    o[3 * (y * w + x) + c] = s / n;
                }
        return o;
    }
}

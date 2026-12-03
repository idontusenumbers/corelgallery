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
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.Supplier;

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

    /** The first {@code n} CCX files in a reproducible random order, or all of them when {@code n} is "all". */
    static List<ClipartItem> ccxSample(Catalog cat, String n, long seed) {
        List<ClipartItem> all = shuffledCcx(cat, seed);
        return n.equalsIgnoreCase("all") ? all : all.subList(0, Math.min(all.size(), Integer.parseInt(n)));
    }

    /** Work on one file, with its thread's own state (buffers and the like), and its index in the list. */
    interface Job<S> { void run(S state, ClipartItem item, int index) throws Exception; }

    /**
     * Runs {@code job} on every item, on all processors; each thread gets its own state from {@code perThread}.
     * Progress goes to stderr.  An exception from one item is reported and the rest carry on; returns how many threw.
     */
    static <S> int parallel(List<ClipartItem> items, Supplier<S> perThread, Job<S> job) throws InterruptedException {
        int threads = Runtime.getRuntime().availableProcessors();
        AtomicInteger next = new AtomicInteger(), done = new AtomicInteger(), errors = new AtomicInteger();
        long start = System.nanoTime();
        ExecutorService pool = Executors.newFixedThreadPool(threads);
        for (int t = 0; t < threads; t++)
            pool.execute(() -> {
                S state = perThread.get();
                for (int i; (i = next.getAndIncrement()) < items.size(); ) {
                    try {
                        job.run(state, items.get(i), i);
                    } catch (Exception | Error e) {
                        errors.incrementAndGet();
                        System.out.println("ERROR " + name(items.get(i)) + ": " + e);
                    }
                    int d = done.incrementAndGet();
                    if (d % Math.max(1, items.size() / 100) == 0 || d == items.size()) {
                        double secs = (System.nanoTime() - start) / 1e9;
                        System.err.printf("%,d / %,d files, %.0f s, about %.0f s left%n", d, items.size(), secs,
                                secs / d * (items.size() - d));
                    }
                }
                if (state instanceof AutoCloseable c) try { c.close(); } catch (Exception ignored) { }
            });
        pool.shutdown();
        pool.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS);
        System.err.printf("%d threads, %.0f s%n", threads, (System.nanoTime() - start) / 1e9);
        return errors.get();
    }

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

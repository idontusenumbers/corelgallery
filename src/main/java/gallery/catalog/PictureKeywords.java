package gallery.catalog;

import gallery.codec.CcxDecoder;
import gallery.drawing.Drawing;
import gallery.drawing.VectorDrawing;
import gallery.vision.Embedder;

import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.geom.Rectangle2D;
import java.awt.image.BufferedImage;
import java.io.Serializable;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.EnumMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.BlockingQueue;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Future;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;

/**
 * Keywords worked out from the pictures themselves, by {@link Catalog.KeywordSource}: the text in a drawing, its colours,
 * its style, and what CLIP sees in it.  Kept in the catalog's caches; see {@link Catalog#computePictureKeywords} and
 * {@link Catalog#computeVisualKeywords}.
 */
final class PictureKeywords {
    private PictureKeywords() {}

    /**
     * A cache file's contents: keywords per source and item, valid for the catalog with that signature, and the
     * fingerprint of each drawing's render ({@link #fingerprint}) the keywords were made from; null in files written
     * before fingerprints were kept (a record reads them as null).
     */
    record Store(int version, String signature, Map<Catalog.KeywordSource, Map<ClipartItem, String[]>> words,
                 Map<ClipartItem, Integer> renders) implements Serializable {
        Store {
            words = new EnumMap<>(words);
        }
    }

    /** A drawing's render as a number: equal renders, equal numbers; a changed render almost surely a new one. */
    static int fingerprint(BufferedImage img) {
        return Arrays.hashCode(img.getRGB(0, 0, img.getWidth(), img.getHeight(), null, 0, img.getWidth()));
    }

    static final int VERSION = 1;

    /**
     * How a word is put to CLIP: the mean of these prompts.  One prompt ("a clipart illustration of ...") pulled every
     * word towards generic cartoon looks; the mean of five matched pictures' own Corel keywords more often (640
     * drawings: 47.0% to 51.9% with at least one label among them, with the 10-file vocabulary).
     */
    static final List<String> PROMPTS = List.of("a clipart illustration of %s", "a drawing of %s", "a cartoon of %s", "an icon of %s", "a picture of %s");

    /** Changes whenever the way visual keywords are worked out changes: their cache is then dropped and rebuilt. */
    static final int VISUAL_METHOD = 3;

    /** The fewest files a Corel keyword must be given to, to be in the visual vocabulary (rarer words were mostly noise). */
    static final int VISUAL_MIN_FILES = 10;

    // ---------------------------------------------------------------- text, colour, style (vector drawings)

    /**
     * Text, colour and style keywords of every drawing in {@code items}, on every processor; each drawing's render
     * fingerprint goes into {@code renders}.
     */
    static Map<Catalog.KeywordSource, Map<ClipartItem, String[]>> fromDrawings(Catalog cat, List<ClipartItem> items, Map<ClipartItem, Integer> renders,
                                                                            Catalog.Progress progress) throws InterruptedException {
        Map<ClipartItem, String[]> text = new ConcurrentHashMap<>(), colour = new ConcurrentHashMap<>(), style = new ConcurrentHashMap<>();
        AtomicInteger next = new AtomicInteger(), done = new AtomicInteger();
        runOnAllProcessors(() -> {
            for (int i; (i = next.getAndIncrement()) < items.size(); ) {
                ClipartItem it = items.get(i);
                try {
                    StringBuilder sb = new StringBuilder();
                    VectorDrawing v = CcxDecoder.decode(cat.read(it), sb);
                    BufferedImage img = render(v, 64, null);
                    renders.put(it, fingerprint(img));
                    String[] cw = colours(img);
                    String[] tw = Arrays.stream(Catalog.tokens(sb.toString())).filter(w -> w.length() > 1).distinct().limit(300).toArray(String[]::new);
                    if (tw.length > 0) text.put(it, tw);
                    if (cw.length > 0) colour.put(it, cw);
                    String[] sw = style(v, img, cw, tw.length > 0);
                    if (sw.length > 0) style.put(it, sw);
                } catch (Exception | Error ignored) {
                    // undecodable: no keywords
                }
                int d = done.incrementAndGet();
                if (d % 200 == 0 || d == items.size()) progress.update("Reading drawings", d, items.size());
            }
        });
        Map<Catalog.KeywordSource, Map<ClipartItem, String[]>> out = new EnumMap<>(Catalog.KeywordSource.class);
        out.put(Catalog.KeywordSource.TEXT, Map.copyOf(text));
        out.put(Catalog.KeywordSource.COLOUR, Map.copyOf(colour));
        out.put(Catalog.KeywordSource.STYLE, Map.copyOf(style));
        return out;
    }

    /** {@code d} fitted into a {@code size}-pixel square (with a small margin), transparent or on {@code background}. */
    static BufferedImage render(Drawing d, int size, Color background) {
        BufferedImage img = new BufferedImage(size, size, background == null ? BufferedImage.TYPE_INT_ARGB : BufferedImage.TYPE_INT_RGB);
        Graphics2D g = img.createGraphics();
        try {
            if (background != null) {
                g.setColor(background);
                g.fillRect(0, 0, size, size);
            }
            Rectangle2D b = d.bounds();
            d.drawCentred(g, size, size, size * 0.93 / Math.max(1e-9, Math.max(b.getWidth(), b.getHeight())));
        } finally {
            g.dispose();
        }
        return img;
    }

    /** Colour names by hue, saturation and brightness; the order is the order they are reported in. */
    private static final String[] COLOURS = {"black", "white", "grey", "red", "orange", "yellow", "green", "turquoise", "blue", "purple", "pink", "brown"};

    private static int colourOf(int rgb) {
        float[] h = Color.RGBtoHSB(rgb >> 16 & 255, rgb >> 8 & 255, rgb & 255, null);
        float hue = h[0] * 360, s = h[1], v = h[2];
        if (v < 0.18f) return 0;
        if (s < 0.15f) return v > 0.88f ? 1 : v < 0.3f ? 0 : 2;
        if (hue < 50 && v < 0.6f && s > 0.3f) return 11;   // dark orange or red: brown
        if (hue < 15 || hue >= 345) return 3;
        if (hue < 40) return 4;
        if (hue < 70) return 5;
        if (hue < 165) return 6;
        if (hue < 195) return 7;
        if (hue < 255) return 8;
        if (hue < 290) return 9;
        return 10;
    }

    /** The colours covering a fair share of the drawn pixels (white needs more: most clipart has some). */
    static String[] colours(BufferedImage img) {
        int[] count = new int[COLOURS.length];
        int ink = 0;
        for (int y = 0; y < img.getHeight(); y++)
            for (int x = 0; x < img.getWidth(); x++) {
                int p = img.getRGB(x, y);
                if ((p >>> 24) < 128) continue;
                count[colourOf(p)]++;
                ink++;
            }
        List<String> out = new ArrayList<>();
        for (int c = 0; c < COLOURS.length; c++) {
            double share = count[c] / (double) Math.max(1, ink);
            if (share >= (c == 1 ? 0.25 : 0.07)) {
                out.add(COLOURS[c]);
                if (c == 2) out.add("gray");
            }
        }
        return out.toArray(new String[0]);
    }

    /** Style words from the drawing's make-up and its small render {@code img}. */
    static String[] style(VectorDrawing v, BufferedImage img, String[] colours, boolean hasText) {
        Set<String> out = new LinkedHashSet<>();
        int shapes = 0;
        boolean gradient = false, pattern = false, picture = false;
        for (VectorDrawing.Item it : v.items()) {
            if (it.picture() != null) { picture = true; continue; }
            shapes++;
            gradient |= it.fill().isGradient();
            pattern |= it.fill().kind() == VectorDrawing.Fill.Kind.PATTERN;
        }
        Set<String> cs = Set.of(colours);
        boolean mono = !cs.isEmpty() && cs.stream().allMatch(c -> c.equals("black") || c.equals("white") || c.equals("grey") || c.equals("gray"));
        int w = img.getWidth(), h = img.getHeight(), ink = 0, centre = 0, centreInk = 0, dark = 0;
        for (int y = 0; y < h; y++)
            for (int x = 0; x < w; x++) {
                int p = img.getRGB(x, y);
                boolean on = (p >>> 24) >= 128;
                boolean inner = x > w / 4 && x < 3 * w / 4 && y > h / 4 && y < 3 * h / 4;
                if (inner) centre++;
                if (!on) continue;
                ink++;
                if (inner) centreInk++;
                if (Color.RGBtoHSB(p >> 16 & 255, p >> 8 & 255, p & 255, null)[2] < 0.25f) dark++;
            }
        if (mono) out.add("black and white");
        if (mono && ink < 0.35 * w * h) out.add("line art");
        if (ink > 0 && dark > 0.85 * ink && !mono) out.add("silhouette");
        if (ink > 0 && dark > 0.9 * ink && colours.length <= 2) out.add("silhouette");
        if (colours.length >= 5) { out.add("colourful"); out.add("colorful"); }
        if (gradient) out.add("gradient");
        if (pattern) out.add("pattern");
        if (picture) out.add("bitmap");
        if (hasText) { out.add("text"); out.add("lettering"); }
        if (shapes <= 15) out.add("simple");
        if (shapes >= 600) out.add("detailed");
        if (centre > 0 && centreInk < 0.08 * centre && ink > 0.15 * w * h) { out.add("border"); out.add("frame"); }
        Rectangle2D b = v.bounds();
        double aspect = b.getWidth() / Math.max(1e-9, b.getHeight());
        if (aspect >= 2.2) { out.add("wide"); out.add("banner"); }
        if (aspect <= 0.45) out.add("tall");
        return out.toArray(new String[0]);
    }

    // ---------------------------------------------------------------- visual (CLIP)

    private static final int BATCH = 32, LABELS = 12;
    private static final double MARGIN = 0.05, FLOOR = 0.2;

    /**
     * The visual keywords of {@code items}: each picture's best-matching words of {@code vocabulary}, by {@code model}.
     * Pictures are rendered and prepared for the model on half the processors, the model embeds them in batches (as
     * many at once as it has chips: {@link Embedder#imageParallelism}), and scoring against the vocabulary runs beside
     * them on a quarter of the processors.  Where the text and picture models run
     * on different hardware ({@link Embedder#textAlongside}) the vocabulary is embedded at the same time as the first
     * pictures, scoring waiting for it; on the CPU path it comes first.  Items already in
     * {@code into} are skipped, so a scan can be resumed; {@code checkpoint} runs every few thousand pictures and at
     * the end, and the scan stops early when {@code cancelled} says so.
     */
    static void visual(Catalog cat, List<ClipartItem> items, List<String> vocabulary, Embedder model, Map<ClipartItem, String[]> into,
                       Catalog.Progress progress, BooleanSupplier cancelled, Runnable checkpoint) throws Exception {
        List<ClipartItem> todo = new ArrayList<>();
        for (ClipartItem it : items) if (!into.containsKey(it)) todo.add(it);
        if (todo.isEmpty()) return;
        ExecutorService side = Executors.newFixedThreadPool(2);   // the vocabulary, then scoring one batch at a time
        Future<float[][]> words = model.textAlongside() ? side.submit(() -> vocabulary(model, vocabulary, cancelled))
                : java.util.concurrent.CompletableFuture.completedFuture(vocabulary(model, vocabulary, cancelled));
        // scoring against the vocabulary, on a quarter of the processors (rendering has half)
        ExecutorService scorer = Executors.newFixedThreadPool(Math.max(1, Runtime.getRuntime().availableProcessors() / 4));
        java.util.concurrent.Phaser scoring = new java.util.concurrent.Phaser(1);   // batches being scored, and this thread
        // render and prepare on several threads into a queue; the model takes them in batches
        record Rendered(ClipartItem item, Object prepared) {}
        BlockingQueue<Rendered> queue = new ArrayBlockingQueue<>(4 * BATCH);
        Rendered last = new Rendered(null, null);
        AtomicInteger next = new AtomicInteger();
        int renderers = Math.max(1, Runtime.getRuntime().availableProcessors() / 2);
        ExecutorService pool = Executors.newFixedThreadPool(renderers);
        AtomicInteger running = new AtomicInteger(renderers);
        for (int t = 0; t < renderers; t++)
            pool.execute(() -> {
                try {
                    for (int i; (i = next.getAndIncrement()) < todo.size() && !cancelled.getAsBoolean(); ) {
                        ClipartItem it = todo.get(i);
                        Object prepared;
                        try {
                            prepared = model.prepare(render(DrawingLoader.load(cat, it), model.imageSize(), Color.WHITE));
                        } catch (Exception | Error e) {
                            prepared = null;
                        }
                        queue.put(new Rendered(it, prepared));
                    }
                } catch (InterruptedException ignored) {
                } finally {
                    if (running.decrementAndGet() == 0) try { queue.put(last); } catch (InterruptedException ignored) { }
                }
            });
        // batches go to the model on as many threads as it has chips (MobileCLIP: Neural Engine and GPU), one each
        int lanes = Math.max(1, model.imageParallelism());
        ExecutorService embedders = Executors.newFixedThreadPool(lanes);
        java.util.concurrent.Semaphore free = new java.util.concurrent.Semaphore(lanes);
        java.util.concurrent.atomic.AtomicReference<Exception> failure = new java.util.concurrent.atomic.AtomicReference<>();
        AtomicInteger done = new AtomicInteger();
        int sinceCheckpoint = 0;
        List<Rendered> batch = new ArrayList<>();
        try {
            for (boolean end = false; !end && failure.get() == null; ) {
                Rendered r = queue.take();
                end = r == last;
                if (!end) {
                    if (r.prepared() != null) batch.add(r);
                    else into.put(r.item(), new String[0]);
                }
                if (batch.size() == BATCH || end && !batch.isEmpty()) {
                    List<Rendered> b = List.copyOf(batch);
                    batch.clear();
                    free.acquire();
                    embedders.execute(() -> {
                        try {
                            float[][] e = model.embedImages(b.stream().map(Rendered::prepared).toList());
                            scoring.register();
                            scorer.execute(() -> {
                                try {
                                    float[][] w = words.get();
                                    if (w != null) for (int k = 0; k < b.size(); k++) into.put(b.get(k).item(), labels(e[k], w, vocabulary));
                                } catch (Exception ignored) {   // the vocabulary failed or was cancelled: these stay to do
                                } finally {
                                    scoring.arriveAndDeregister();
                                }
                            });
                            progress.update("Visually tagging images", done.addAndGet(b.size()), todo.size());
                        } catch (Exception ex) {
                            failure.compareAndSet(null, ex);
                        } finally {
                            free.release();
                        }
                    });
                    sinceCheckpoint += b.size();
                    if (sinceCheckpoint >= 2000) {   // everything sent so far embedded and scored, then saved
                        free.acquire(lanes);
                        free.release(lanes);
                        scoring.arriveAndAwaitAdvance();
                        checkpoint.run();
                        sinceCheckpoint = 0;
                    }
                }
                if (cancelled.getAsBoolean()) break;
            }
            free.acquire(lanes);   // the last batches
            free.release(lanes);
            scoring.arriveAndAwaitAdvance();
            if (failure.get() != null) throw failure.get();
            words.get();   // a failed vocabulary is this scan's failure
        } finally {
            pool.shutdownNow();
            pool.awaitTermination(1, TimeUnit.MINUTES);
            embedders.shutdown();
            embedders.awaitTermination(1, TimeUnit.MINUTES);
            scorer.shutdown();
            scorer.awaitTermination(1, TimeUnit.MINUTES);
            side.shutdownNow();
            checkpoint.run();
        }
    }

    /** Each word of {@code vocabulary} as the mean of its {@link #PROMPTS}, unit length; null if cancelled. */
    private static float[][] vocabulary(Embedder model, List<String> vocabulary, BooleanSupplier cancelled) throws Exception {
        float[][] words = new float[vocabulary.size()][];
        for (int i = 0; i < vocabulary.size(); i += 256) {
            List<String> batch = vocabulary.subList(i, Math.min(vocabulary.size(), i + 256));
            for (String template : PROMPTS) {
                float[][] e = model.embedTexts(batch.stream().map(w -> template.formatted(w)).toList());
                for (int k = 0; k < e.length; k++) {
                    if (words[i + k] == null) words[i + k] = new float[e[k].length];
                    for (int c = 0; c < e[k].length; c++) words[i + k][c] += e[k][c];
                }
            }
            if (cancelled.getAsBoolean()) return null;
        }
        return Embedder.unit(words);
    }

    /**
     * The dot product of two equally long vectors, in eight separate sums: one running sum makes every step wait for
     * the last, eight let the processor work on several at once (scoring was the scan's bottleneck once the model ran
     * on the Neural Engine).
     */
    static float dot(float[] a, float[] b) {
        float s0 = 0, s1 = 0, s2 = 0, s3 = 0, s4 = 0, s5 = 0, s6 = 0, s7 = 0;
        int j = 0, n = a.length;
        for (; j + 7 < n; j += 8) {
            s0 += a[j] * b[j]; s1 += a[j + 1] * b[j + 1]; s2 += a[j + 2] * b[j + 2]; s3 += a[j + 3] * b[j + 3];
            s4 += a[j + 4] * b[j + 4]; s5 += a[j + 5] * b[j + 5]; s6 += a[j + 6] * b[j + 6]; s7 += a[j + 7] * b[j + 7];
        }
        for (; j < n; j++) s0 += a[j] * b[j];
        return ((s0 + s1) + (s2 + s3)) + ((s4 + s5) + (s6 + s7));
    }

    private static String[] labels(float[] image, float[][] words, List<String> vocabulary) {
        double[] s = new double[words.length];
        double best = -1;
        for (int i = 0; i < words.length; i++) {
            s[i] = dot(image, words[i]);
            best = Math.max(best, s[i]);
        }
        // only words within the margin of the best can be chosen: sort just those
        double cut = Math.max(FLOOR, best - MARGIN);
        List<Integer> order = new ArrayList<>();
        for (int i = 0; i < s.length; i++) if (s[i] >= cut) order.add(i);
        order.sort((a, b) -> Double.compare(s[b], s[a]));
        List<String> out = new ArrayList<>();
        for (int k = 0; k < order.size() && out.size() < LABELS; k++) {
            String w = vocabulary.get(order.get(k));
            // one of a plural pair is enough ("square", "squares")
            if (!out.contains(w + "s") && !(w.endsWith("s") && out.contains(w.substring(0, w.length() - 1)))) out.add(w);
        }
        return out.toArray(new String[0]);
    }

    private static void runOnAllProcessors(Runnable work) throws InterruptedException {
        int n = Runtime.getRuntime().availableProcessors();
        ExecutorService pool = Executors.newFixedThreadPool(n);
        for (int i = 0; i < n; i++) pool.execute(work);
        pool.shutdown();
        pool.awaitTermination(Long.MAX_VALUE, TimeUnit.DAYS);
    }
}

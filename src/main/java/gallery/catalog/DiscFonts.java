package gallery.catalog;

import gallery.codec.CcxDecoder;

import java.awt.Font;
import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.ObjectInputStream;
import java.io.ObjectOutputStream;
import java.io.Serializable;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;

/**
 * The TrueType fonts on the user's discs (1,125 on Corel Gallery's, among them every Bitstream font its clipart text
 * uses), for drawing that text.  Indexed once by family and full name (cached in fonts.ser) and read from the disc
 * when first used; never bundled.  Fonts it does not have (Windows fonts such as Times New Roman or Arial) are left
 * to the system fonts.
 */
public final class DiscFonts implements CcxDecoder.Fonts {
    /** One font file: where it is, its names, and its style as its full name tells it. */
    record Entry(String source, String path, String family, String fullName, boolean bold, boolean italic) implements Serializable {}

    private static final int VERSION = 1;
    private final Catalog catalog;
    private volatile Map<String, List<Entry>> index;   // lower-case family and full names -> fonts
    private final Map<String, Font> loaded = new ConcurrentHashMap<>();

    public DiscFonts(Catalog catalog) { this.catalog = catalog; }

    @Override public Font find(String name, boolean bold, boolean italic) {
        List<Entry> fonts = index().get(name.toLowerCase(Locale.ROOT));
        if (fonts == null || fonts.isEmpty()) return null;
        Entry best = null;
        int bestScore = -1;
        for (Entry e : fonts) {
            int score = (e.bold() == bold ? 2 : 0) + (e.italic() == italic ? 1 : 0);
            if (score > bestScore) { best = e; bestScore = score; }
        }
        Entry chosen = best;
        return loaded.computeIfAbsent(chosen.source() + "|" + chosen.path(), k -> {
            try {
                return Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(catalog.readFile(chosen.source(), chosen.path())));
            } catch (Exception e) {
                return null;
            }
        });
    }

    private Map<String, List<Entry>> index() {
        Map<String, List<Entry>> i = index;
        if (i != null) return i;
        synchronized (this) {
            if (index == null) index = build(entries());
            return index;
        }
    }

    private static Map<String, List<Entry>> build(List<Entry> entries) {
        Map<String, List<Entry>> m = new HashMap<>();
        for (Entry e : entries) {
            m.computeIfAbsent(e.family().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(e);
            m.computeIfAbsent(e.fullName().toLowerCase(Locale.ROOT), k -> new ArrayList<>()).add(e);
        }
        return m;
    }

    /** The cached list when it is for the same discs, else a fresh scan (a few seconds), saved for next time. */
    @SuppressWarnings("unchecked")
    private List<Entry> entries() {
        Path cache = catalog.homeDir().resolve("fonts.ser");
        List<String> sources = catalog.sourceIds();
        if (Files.isRegularFile(cache)) {
            try (ObjectInputStream in = new ObjectInputStream(Files.newInputStream(cache))) {
                if (in.readInt() == VERSION && sources.equals(in.readObject())) return (List<Entry>) in.readObject();
            } catch (Exception ignored) {
                // unreadable or old: scan again
            }
        }
        List<Entry> out = new ArrayList<>();
        for (String[] f : catalog.listFiles(".ttf")) {
            try {
                Font font = Font.createFont(Font.TRUETYPE_FONT, new ByteArrayInputStream(catalog.readFile(f[0], f[1])));
                String full = font.getFontName(Locale.ROOT), lower = full.toLowerCase(Locale.ROOT);
                boolean italic = lower.contains("italic") || lower.contains("oblique");
                boolean bold = lower.contains("bold") || lower.contains("heavy") || lower.contains("black");
                out.add(new Entry(f[0], f[1], font.getFamily(Locale.ROOT), full, bold, italic));
            } catch (Exception ignored) {
                // not a usable TrueType font
            }
        }
        try {
            Files.createDirectories(cache.getParent());
            try (ObjectOutputStream o = new ObjectOutputStream(Files.newOutputStream(cache))) {
                o.writeInt(VERSION);
                o.writeObject(new ArrayList<>(sources));
                o.writeObject(out);
            }
        } catch (IOException ignored) {
            // no cache: scan again next time
        }
        return out;
    }
}

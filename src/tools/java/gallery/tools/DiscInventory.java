package gallery.tools;

import gallery.source.IsoSource;
import gallery.source.Source;

import java.nio.file.DirectoryStream;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.TreeMap;

/**
 * Lists what is on the disc images, including folders the catalog skips: file counts by extension per disc, and every
 * file in another vector format (WMF, EMF, CMX, CDR, EPS, AI), which would be reference renderings to check the decoder
 * against.  (On the 14 Corel Gallery discs there are none.)
 * <p>
 * Args: folder holding the .iso files
 */
public final class DiscInventory {
    private static final Set<String> VECTOR = Set.of("wmf", "emf", "cmx", "cdr", "eps", "ai");

    public static void main(String[] args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("Give the folder holding the .iso files");
        Map<String, Integer> total = new TreeMap<>();
        List<String> vector = new ArrayList<>();
        try (DirectoryStream<Path> isos = Files.newDirectoryStream(Path.of(args[0]), "*.iso")) {
            for (Path iso : isos) {
                Map<String, Integer> disc = new TreeMap<>();
                try (IsoSource s = new IsoSource(iso)) {
                    for (Source.Entry e : s.list()) {
                        String n = e.path().toLowerCase();
                        int dot = n.lastIndexOf('.');
                        String ext = dot < 0 || n.length() - dot > 5 ? "(none)" : n.substring(dot + 1);
                        disc.merge(ext, 1, Integer::sum);
                        total.merge(ext, 1, Integer::sum);
                        if (VECTOR.contains(ext)) vector.add(iso.getFileName() + ":" + e.path());
                    }
                }
                System.out.println(iso.getFileName() + ": " + disc);
            }
        }
        System.out.println("\nall discs: " + total);
        System.out.println("other vector files: " + vector.size());
        vector.forEach(v -> System.out.println("  " + v));
    }
}

package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.function.Predicate;

/**
 * Prints the feature table in STATUS.md: every drawing feature found on the discs (and a few looked for but absent),
 * whether the app handles it, how many files use it, and example files from different folders.  Reads every CCX file
 * (a few minutes); rerun it after decoder changes and paste the output over the table.
 * <p>
 * Args: [examples per feature, default 5]
 */
public final class FeatureIndex {
    /** What one CCX file contains, as far as the features go. */
    static final class Facts {
        final Set<Integer> codes = new HashSet<>(), fillTypes = new HashSet<>();
        final List<RawCmx.Fountain> fountains = new ArrayList<>();
        boolean outline, otherAttributes, container, lens, proc, jumpOverList, jumpOverProc, behind, undecodable;
        boolean buttCap, squareCap, miterJoin, bevelJoin, dashed, calligraphic, arrows, pantone;
        final Set<String> images = new HashSet<>();   // "1-bit", "24-bit", "8-bit palette", "in proc"
    }

    record Feature(String name, String status, Predicate<Facts> test) {}

    static final List<Feature> FEATURES = List.of(
            new Feature("Solid fill", "Done", f -> f.fillTypes.contains(1)),
            new Feature("Outline", "Done", f -> f.outline),
            new Feature("Outline drawn behind its fill", "Done", f -> f.behind),
            new Feature("Pantone colour (colour model 1)", "Done (colours measured from the previews)", f -> f.pantone),
            new Feature("Outline with butt (flat) ends", "Done (thinner than a pixel: round)", f -> f.buttCap),
            new Feature("Outline with square ends", "Done", f -> f.squareCap),
            new Feature("Outline with mitred corners", "Done (5.5 degree miter limit, from the viewer's exports)", f -> f.miterJoin),
            new Feature("Outline with bevelled corners", "Done", f -> f.bevelJoin),
            new Feature("Dashed outline", "Done", f -> f.dashed),
            new Feature("Calligraphic pen (nib stretched or turned)", "Done (exports: the outline as a filled shape)", f -> f.calligraphic),
            new Feature("Arrowheads", "Done (checked against Corel Gallery exports)", f -> f.arrows),
            new Feature("Linear fountain fill", "Done", f -> any(f, x -> x.type() == 0)),
            new Feature("Linear fountain with edge pad", "Done", f -> any(f, x -> x.type() == 0 && x.pad() > 0)),
            new Feature("Radial fountain fill", "Done", f -> any(f, x -> x.type() == 1)),
            new Feature("Radial with centre offset", "Done", f -> any(f, x -> x.type() == 1 && (x.centreX() != 0 || x.centreY() != 0))),
            new Feature("Radial with edge pad", "Done", f -> any(f, x -> x.type() == 1 && x.pad() > 0)),
            new Feature("Conical fountain fill", "Done (checked against the viewer's exports)", f -> any(f, x -> x.type() == 2)),
            new Feature("Square fountain fill", "Done (rotated squares: size open)", f -> any(f, x -> x.type() == 3)),
            new Feature("Custom fountain, 3+ colours", "Done", f -> any(f, x -> x.stopPos().length >= 3)),
            new Feature("Two-colour fountain storing both stops at 0", "Done (blends fully)",
                    f -> any(f, x -> x.stopPos().length == 2 && x.stopPos()[1] <= x.stopPos()[0])),
            new Feature("Shapes inside 'proc' chunks", "Done (drawn in place)", f -> f.proc),
            new Feature("JumpAbsolute over an embedded bitmap", "Done (followed)", f -> f.jumpOverList),
            new Feature("JumpAbsolute over a 'proc'", "Done (not followed)", f -> f.jumpOverProc),
            new Feature("Embedded bitmap, 1-bit", "Done", f -> f.images.contains("1-bit")),
            new Feature("Embedded bitmap, 24-bit RGB", "Done", f -> f.images.contains("24-bit")),
            new Feature("Embedded bitmap, 8-bit palette", "Done", f -> f.images.contains("8-bit palette")),
            new Feature("Bitmap inside a 'proc' (a fill's tile)", "Done: used by the fill, not drawn in place", f -> f.images.contains("in proc")),
            new Feature("Texture / pattern fill (fill types 6, 7, 10, 11)", "Done (PostScript fill, 1 shape: outline only, as Corel's WMF export leaves it out)",
                    f -> f.fillTypes.stream().anyMatch(t -> t > 2)),
            new Feature("Text (codes -20/-21, -65, -70..-73, -85, -98..-102)", "Done (as outlines; disc and system fonts)", f -> f.codes.contains(-102) || f.codes.contains(-65)),
            new Feature("Embedded object (codes -22/-23)", "Done (a pattern tile's art, drawn in the tile)", f -> f.codes.contains(-22)),
            new Feature("BeginProcedure / EndSection (codes -17/-18)", "Ignored", f -> f.codes.contains(-17)),
            new Feature("PowerClip container", "Done (contents clipped)", f -> f.container),
            new Feature("Lens (glass: partly transparent fill)", "Done (EPS, WMF: mixed toward white)", f -> f.lens),
            new Feature("Ellipse / Rectangle records (codes -66/-68)", "Not done", f -> f.codes.contains(-66) || f.codes.contains(-68)),
            new Feature("Clipping regions (codes -88..-90)", "Not done", f -> f.codes.contains(-88) || f.codes.contains(-89)),
            new Feature("Undecodable (embedded preview shown instead)", "Fallback", f -> f.undecodable));

    private static boolean any(Facts f, Predicate<RawCmx.Fountain> p) { return f.fountains.stream().anyMatch(p); }

    public static void main(String[] args) throws Exception {
        int per = args.length > 0 ? Integer.parseInt(args[0]) : 5;
        Catalog cat = ToolSupport.catalog();
        Map<Feature, int[]> counts = new LinkedHashMap<>();
        Map<Feature, List<String>> examples = new LinkedHashMap<>();
        Map<Feature, Set<String>> folders = new LinkedHashMap<>();
        for (Feature f : FEATURES) { counts.put(f, new int[1]); examples.put(f, new ArrayList<>()); folders.put(f, new HashSet<>()); }
        List<ClipartItem> items = ToolSupport.shuffledCcx(cat, 7);
        for (ClipartItem it : items) {
            byte[] d;
            Facts facts;
            try { d = cat.read(it); facts = facts(d); } catch (Exception e) { continue; }
            for (Feature f : FEATURES) {
                if (!f.test.test(facts)) continue;
                counts.get(f)[0]++;
                String folder = it.path().contains("/") ? it.path().substring(0, it.path().lastIndexOf('/')) : "";
                if (examples.get(f).size() < per && folders.get(f).add(folder)) examples.get(f).add(it.sourceName().replace(".iso", "") + ":" + it.path());
            }
        }
        // a second pass fills up features with fewer distinct folders than examples wanted
        for (ClipartItem it : items) {
            boolean need = false;
            for (Feature f : FEATURES) if (examples.get(f).size() < Math.min(per, counts.get(f)[0])) need = true;
            if (!need) break;
            Facts facts;
            try { facts = facts(cat.read(it)); } catch (Exception e) { continue; }
            String name = it.sourceName().replace(".iso", "") + ":" + it.path();
            for (Feature f : FEATURES)
                if (examples.get(f).size() < per && f.test.test(facts) && !examples.get(f).contains(name)) examples.get(f).add(name);
        }
        System.out.println("| Feature | Status | CCX files | Examples |");
        System.out.println("|---|---|---|---|");
        for (Feature f : FEATURES)
            System.out.printf("| %s | %s | %,d | %s |%n", f.name, f.status, counts.get(f)[0],
                    examples.get(f).isEmpty() ? "none on the discs" : "`" + String.join("`<br>`", examples.get(f)) + "`");
        // other formats
        Map<String, List<String>> other = new LinkedHashMap<>();
        other.put(".WI photo (Java port of swi32.dll; the DLL in the x86 interpreter for anything else) | Done", new ArrayList<>());
        other.put("TIFF / BMP bitmap | Done", new ArrayList<>());
        other.put("JPEG photo | Done", new ArrayList<>());
        for (ClipartItem it : cat.search("", Catalog.Filter.ALL)) {
            String key = switch (it.ext()) { case "wi" -> ".WI photo (Java port of swi32.dll; the DLL in the x86 interpreter for anything else) | Done"; case "tif", "bmp" -> "TIFF / BMP bitmap | Done"; case "jpg" -> "JPEG photo | Done"; default -> null; };
            if (key != null && other.get(key).size() < per && other.get(key).stream().noneMatch(e -> e.substring(0, e.lastIndexOf('/')).equals(
                    (it.sourceName().replace(".iso", "") + ":" + it.path()).substring(0, (it.sourceName().replace(".iso", "") + ":" + it.path()).lastIndexOf('/')))))
                other.get(key).add(it.sourceName().replace(".iso", "") + ":" + it.path());
        }
        List<String> gifs = new ArrayList<>();
        for (ClipartItem it : cat.search("animated", Catalog.Filter.WEBART)) {
            if (gifs.size() >= per) break;
            gifs.add(it.sourceName().replace(".iso", "") + ":" + it.path());
        }
        other.put("Animated GIF web art | Done (plays in preview and Quick Look)", gifs);
        System.out.println();
        System.out.println("| Other formats | Status | Examples |");
        System.out.println("|---|---|---|");
        other.forEach((k, v) -> System.out.printf("| %s | %s |%n", k, v.isEmpty() ? "none found" : "`" + String.join("`<br>`", v) + "`"));
        System.exit(0);
    }

    /** Reads what the features need from one CCX file. */
    static Facts facts(byte[] d) throws Exception {
        Facts f = new Facts();
        byte[] pg = RawCmx.unpack(d);
        int end = (int) Math.min(pg.length, RawCmx.u32(pg, 4) + 8);
        walk(pg, 8, end, 0, f);
        f.fountains.addAll(RawCmx.fountains(pg));
        try {
            VectorDrawing v = CcxDecoder.decode(d);
            pens(v.items(), f);
        } catch (Exception e) {
            f.undecodable = true;
        }
        f.arrows = arrows(pg, end);
        int rclr = chunk(pg, end, "rclr");
        if (rclr >= 0)
            for (int i = 0, n = RawCmx.u16(pg, rclr + 8), q = rclr + 10; i < n && q + 2 <= pg.length; i++) {
                int model = pg[q] & 0xff;
                if (model == 1) { f.pantone = true; break; }
                q += 2 + (model == 5 ? 3 : 4);
            }
        return f;
    }

    private static void pens(List<VectorDrawing.Item> items, Facts f) {
        for (VectorDrawing.Item it : items) {
            if (it.clip() != null) pens(it.clip().contents().items(), f);
            VectorDrawing.Pen p = it.pen();
            if (p == null) continue;
            f.behind |= p.behind();
            f.buttCap |= p.cap() == java.awt.BasicStroke.CAP_BUTT;
            f.squareCap |= p.cap() == java.awt.BasicStroke.CAP_SQUARE;
            f.miterJoin |= p.join() == java.awt.BasicStroke.JOIN_MITER;
            f.bevelJoin |= p.join() == java.awt.BasicStroke.JOIN_BEVEL;
            f.dashed |= p.dash() != null;
            f.calligraphic |= p.calligraphic();
        }
    }

    /** Whether an outline ('rotl', 12-byte entries, arrowheads at +6) refers to an arrowhead pair ('rota') with an arrow in it. */
    private static boolean arrows(byte[] pg, int from) {
        int rotl = chunk(pg, from, "rotl"), rota = chunk(pg, from, "rota");
        if (rotl < 0 || rota < 0) return false;
        int na = RawCmx.u16(pg, rota + 8);
        for (int i = 0, n = RawCmx.u16(pg, rotl + 8); i < n && rotl + 10 + 12 * i + 12 <= pg.length; i++) {
            int ah = RawCmx.u16(pg, rotl + 10 + 12 * i + 6);
            if (ah < 1 || ah > na || rota + 10 + 4 * ah > pg.length) continue;
            if (RawCmx.u16(pg, rota + 6 + 4 * ah) != 0 || RawCmx.u16(pg, rota + 8 + 4 * ah) != 0) return true;
        }
        return false;
    }

    /** The offset of the resource chunk {@code id} after the page block, or -1. */
    private static int chunk(byte[] pg, int from, String id) {
        for (int p = from; p + 8 <= pg.length; ) {
            long len = RawCmx.u32(pg, p + 4);
            if (pg[p] == id.charAt(0) && pg[p + 1] == id.charAt(1) && pg[p + 2] == id.charAt(2) && pg[p + 3] == id.charAt(3)) return p;
            if (pg[p] == 'L' && pg[p + 1] == 'I' && pg[p + 2] == 'S' && pg[p + 3] == 'T') { p += 12; continue; }   // descend
            p += 8 + (int) (len + (len & 1));
        }
        return -1;
    }

    private static void walk(byte[] pg, int p, int end, int depth, Facts f) {
        while (p + 4 <= end) {
            if (pg[p] == 'p' && pg[p + 1] == 'r' && pg[p + 2] == 'o' && pg[p + 3] == 'c' && p + 8 <= end) {
                long len = RawCmx.u32(pg, p + 4);
                int e = (int) Math.min(end, p + 8 + len);
                f.proc = true;
                if (depth < 8) walk(pg, p + 8, e, depth + 1, f);
                p = e + (int) (len & 1);
                continue;
            }
            int size = RawCmx.u16(pg, p), hdr = 4, code = RawCmx.s16(pg, p + 2);
            if (size == 0xFFFF) { if (p + 8 > end) break; size = (int) RawCmx.u32(pg, p + 2); code = RawCmx.s16(pg, p + 6); hdr = 8; }
            if (size < hdr || p + size > end + 1) break;
            f.codes.add(code);
            int q = p + hdr;
            if (code == -67 && q < end) {
                int mask = pg[q] & 0xff;
                if ((mask & 0xFC) != 0) f.otherAttributes = true;
                if ((mask & 0x10) != 0) f.container = true;
                if ((mask & 0x04) != 0) f.lens = true;
                if ((mask & 2) != 0) f.outline = true;
                if ((mask & 1) != 0 && q + 3 <= end) f.fillTypes.add(RawCmx.u16(pg, q + 1));
            }
            if (code == -69) image(pg, p + size, end, depth, f);
            if (code == -111) {
                int n = p + size;
                if (n + 4 <= end && pg[n] == 'L' && pg[n + 1] == 'I' && pg[n + 2] == 'S' && pg[n + 3] == 'T') {
                    f.jumpOverList = true;
                    long len = RawCmx.u32(pg, n + 4);
                    p = (int) (n + 8 + len + (len & 1));   // as the decoder does
                    continue;
                }
                if (n + 4 <= end && pg[n] == 'p' && pg[n + 1] == 'r') f.jumpOverProc = true;
            }
            p += size;
        }
    }

    /** Notes the kind of the RI bitmap after a DrawImage record. */
    private static void image(byte[] pg, int p, int end, int depth, Facts f) {
        if (depth > 0) { f.images.add("in proc"); return; }
        if (p + 4 <= end && RawCmx.s16(pg, p + 2) == -111) p += RawCmx.u16(pg, p);
        if (p + 20 > end || pg[p] != 'L') return;
        long il = RawCmx.u32(pg, p + 16);
        int ri = p + 12 + 8 + (int) il + (int) (il & 1) + 8;
        if (ri + 40 > pg.length || pg[ri] != 'R' || pg[ri + 1] != 'I') return;
        int h = ri + 14, model = (int) RawCmx.u32(pg, h), bpp = (int) RawCmx.u32(pg, h + 20);
        f.images.add(model == 6 || bpp == 1 ? "1-bit" : bpp >= 24 ? "24-bit" : "8-bit palette");
    }
}

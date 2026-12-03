package gallery.tools;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;
import java.util.zip.DataFormatException;
import java.util.zip.Inflater;

/**
 * Reads a CCX file's records directly, independently of {@code CcxDecoder}, for tools that look at fields the decoder
 * ignores.  Layout notes are in {@code CcxDecoder}'s class comment and in STATUS.md.
 */
final class RawCmx {
    private RawCmx() {}

    static int u16(byte[] d, int o) { return (d[o] & 0xff) | (d[o + 1] & 0xff) << 8; }
    static int s16(byte[] d, int o) { return (short) u16(d, o); }
    static long u32(byte[] d, int o) { return u16(d, o) | (long) u16(d, o + 2) << 16; }

    /** Bytes [from, to) as hex. */
    static String hexTail(byte[] d, int from, int to) {
        StringBuilder s = new StringBuilder();
        for (int i = from; i < to && i < d.length; i++) s.append(String.format("%02x ", d[i] & 0xff));
        return s.toString().trim();
    }

    /** The unpacked block ('page' chunk, then resource tables rlst, rotl, rott, rpen, rclr, ...) of a CCX file. */
    static byte[] unpack(byte[] ccx) throws IOException {
        int p = 12;
        while (p + 8 <= ccx.length) {
            long len = u32(ccx, p + 4);
            if (ccx[p] == 'p' && ccx[p + 1] == 'a' && ccx[p + 2] == 'c' && ccx[p + 3] == 'k') {
                int size = (int) u32(ccx, p + 8);   // then 'CPng', u32 flags, zlib stream
                Inflater inf = new Inflater();
                try {
                    inf.setInput(ccx, p + 20, (int) Math.min(len - 12, ccx.length - p - 20));
                    byte[] out = new byte[size];
                    int n = 0;
                    while (n < size && !inf.finished()) {
                        int k = inf.inflate(out, n, size - n);
                        if (k == 0 && (inf.needsInput() || inf.needsDictionary())) break;
                        n += k;
                    }
                    if (n < 8 || out[0] != 'p' || out[1] != 'a' || out[2] != 'g' || out[3] != 'e') throw new IOException("No page chunk");
                    return out;
                } catch (DataFormatException e) {
                    throw new IOException(e);
                } finally {
                    inf.end();
                }
            }
            p += 8 + (int) len + (int) (len & 1);
        }
        throw new IOException("No pack chunk");
    }

    /** Receives each instruction: its code and the payload's range in {@code d}. */
    interface Visitor { void record(int code, byte[] d, int payload, int end); }

    /** Walks the page chunk's instructions, expanding nested 'proc' chunks in place (as the decoder does). */
    static void walk(byte[] page, Visitor v) {
        walk(page, 8, (int) Math.min(page.length, u32(page, 4) + 8), v, 0);
    }

    private static void walk(byte[] pg, int p, int end, Visitor v, int depth) {
        while (p + 4 <= end) {
            if (pg[p] == 'p' && pg[p + 1] == 'r' && pg[p + 2] == 'o' && pg[p + 3] == 'c' && p + 8 <= end) {
                long len = u32(pg, p + 4);
                int e = (int) Math.min(end, p + 8 + len);
                if (depth < 8) walk(pg, p + 8, e, v, depth + 1);
                p = e + (int) (len & 1);
                continue;
            }
            int size = u16(pg, p), hdr = 4, code = s16(pg, p + 2);
            if (size == 0xFFFF) {
                if (p + 8 > end) break;
                size = (int) u32(pg, p + 2);
                code = s16(pg, p + 6);
                hdr = 8;
            }
            if (size < hdr || p + size > end + 1) break;
            v.record(code, pg, p + hdr, Math.min(p + size, end));
            p += size;
        }
    }

    /**
     * A fountain fill's raw header (libcdr's reading): type 0 linear, 1 radial, 2 conical, 3 square; screen (a halftone
     * screen index, which the decoder once took for the type); edge pad %; angle in degrees; centre offsets in % of
     * the box (y up); steps; blend mode (0 two-colour, 3 custom); stop positions in %.
     */
    record Fountain(int type, int screen, int pad, double angle, int centreX, int centreY, int steps, int mode, int[] stopPos) {
        @Override public String toString() {
            return "type " + type + " screen " + screen + " pad " + pad + "% angle " + angle + " centre " + centreX + "%," + centreY
                    + "% steps " + steps + " mode " + mode + " stops at " + java.util.Arrays.toString(stopPos);
        }
    }

    /**
     * The colour table ('rclr', after the page block): per colour {model, palette, values...}, the values as stored
     * (model 5 RGB: 3 bytes; 1 Pantone: u16 number, u16 tint; others: 4 bytes, CMYK for models 2 and 3).  Empty if
     * there is none.
     */
    static List<int[]> colourTable(byte[] page) {
        List<int[]> out = new ArrayList<>();
        int from = (int) Math.min(page.length, u32(page, 4) + 8);
        for (int p = from; p + 10 <= page.length; ) {
            long len = u32(page, p + 4);
            boolean list = page[p] == 'L' && page[p + 1] == 'I' && page[p + 2] == 'S' && page[p + 3] == 'T';
            if (page[p] == 'r' && page[p + 1] == 'c' && page[p + 2] == 'l' && page[p + 3] == 'r') {
                int n = u16(page, p + 8), q = p + 10;
                for (int i = 0; i < n && q + 2 <= page.length; i++) {
                    int model = page[q] & 0xff, pal = page[q + 1] & 0xff;
                    if (model == 5 && q + 5 <= page.length) out.add(new int[]{model, pal, page[q + 2] & 0xff, page[q + 3] & 0xff, page[q + 4] & 0xff});
                    else if (model == 1 && q + 6 <= page.length) out.add(new int[]{model, pal, u16(page, q + 2), u16(page, q + 4)});
                    else if (q + 6 <= page.length) out.add(new int[]{model, pal, page[q + 2] & 0xff, page[q + 3] & 0xff, page[q + 4] & 0xff, page[q + 5] & 0xff});
                    q += 2 + (model == 5 ? 3 : 4);
                }
                return out;
            }
            p += list ? 12 : 8 + (int) (len + (len & 1));
        }
        return out;
    }

    /** The fountain fills of the page's PolyCurve records (code -67), in drawing order. */
    static List<Fountain> fountains(byte[] page) {
        List<Fountain> out = new ArrayList<>();
        walk(page, (code, d, q, end) -> {
            if (code != -67 || q + 3 > end) return;
            int mask = d[q] & 0xff;
            if ((mask & 0xFC) != 0 || (mask & 1) == 0 || u16(d, q + 1) != 2) return;
            int h = q + 3;
            if (h + 20 > end) return;
            int n = u16(d, h + 18);
            if (n == 0 || h + 20 + 4 * n > end) return;
            int[] pos = new int[n];
            for (int i = 0; i < n; i++) pos[i] = u16(d, h + 20 + 4 * i + 2);
            out.add(new Fountain(u16(d, h) & 0xff, u16(d, h + 2), u16(d, h + 4), s16(d, h + 6) / 10.0,
                    s16(d, h + 10), s16(d, h + 12), u16(d, h + 14), u16(d, h + 16), pos));
        });
        return out;
    }
}

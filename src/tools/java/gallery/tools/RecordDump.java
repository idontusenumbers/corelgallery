package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;

/**
 * Lists one file's page records in order: offset in the page block, size, code and the first payload bytes, marking
 * where the record stream stops making sense.  For working out records the decoder does not understand.
 * <p>
 * Args: path suffix, [first record to show, default 0], [records to show, default 60]
 */
public final class RecordDump {
    public static void main(String[] args) throws Exception {
        if (args.length < 1) throw new IllegalArgumentException("Args: path-suffix [first] [count]");
        int first = args.length > 1 ? Integer.parseInt(args[1]) : 0, count = args.length > 2 ? Integer.parseInt(args[2]) : 60;
        Catalog cat = ToolSupport.catalog();
        ClipartItem it = ToolSupport.find(cat, args[0]);
        byte[] pg = RawCmx.unpack(cat.read(it));
        int end = (int) Math.min(pg.length, RawCmx.u32(pg, 4) + 8);
        System.out.printf("%s: page block %d bytes, page chunk ends at %d%n", ToolSupport.name(it), pg.length, end);
        int p = 8, n = 0;
        while (p + 4 <= end && n < first + count) {
            if (pg[p] == 'p' && pg[p + 1] == 'r' && pg[p + 2] == 'o' && pg[p + 3] == 'c') {
                if (n >= first) System.out.printf("%6d  proc chunk, %d bytes (records inside follow)%n", p, RawCmx.u32(pg, p + 4));
                p += 8;
                n++;
                continue;
            }
            int size = RawCmx.u16(pg, p), hdr = 4, code = RawCmx.s16(pg, p + 2);
            if (size == 0xFFFF) { size = (int) RawCmx.u32(pg, p + 2); code = RawCmx.s16(pg, p + 6); hdr = 8; }
            boolean bad = size < hdr || p + size > end + 1;
            if (n >= first) {
                StringBuilder hex = new StringBuilder();
                for (int i = p + hdr; i < Math.min(p + hdr + 24, end); i++) hex.append(String.format("%02x ", pg[i] & 0xff));
                System.out.printf("%6d  size %6d  code %6d  %s%s%n", p, size, code, hex, bad ? "  <- not a valid record" : "");
            }
            if (bad) break;
            p += size;
            n++;
        }
        System.exit(0);
    }
}

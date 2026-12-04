package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.WiDecoder;

import java.awt.image.BufferedImage;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Checks the Java .WI decoder against swi32.dll itself (in the emulator): every photo, pixel for pixel.
 * Lists any photo the Java decoder turns down or decodes differently.  Gradle: {@code ./gradlew wiCheckAll}.
 * Argument: "all" or how many photos (the first N in catalog order).
 */
public final class WiCheck {
    public static void main(String[] args) throws Exception {
        Catalog cat = ToolSupport.catalog();
        byte[] dll = cat.wiCodec();
        List<ClipartItem> items = new ArrayList<>();
        for (ClipartItem it : cat.search("", Catalog.Filter.ALL)) if (it.ext().equals("wi")) items.add(it);
        if (args.length > 0 && !args[0].equalsIgnoreCase("all")) items = items.subList(0, Math.min(items.size(), Integer.parseInt(args[0])));
        AtomicInteger same = new AtomicInteger(), differ = new AtomicInteger(), declined = new AtomicInteger(), dllFailed = new AtomicInteger();
        AtomicLong nativeNanos = new AtomicLong(), dllNanos = new AtomicLong();
        int errors = ToolSupport.parallel(items, () -> null, (st, it, i) -> {
            byte[] d = cat.read(it);
            long t0 = System.nanoTime();
            BufferedImage mine = WiDecoder.decodeNative(d);
            long t1 = System.nanoTime();
            BufferedImage want;
            try {
                want = WiDecoder.decodeEmulated(d, dll);
            } catch (java.io.IOException e) {
                dllFailed.incrementAndGet();
                System.out.println("DLL FAILS " + ToolSupport.name(it) + ": " + e.getMessage() + (mine == null ? "" : " (Java decodes it)"));
                return;
            }
            long t2 = System.nanoTime();
            nativeNanos.addAndGet(t1 - t0);
            dllNanos.addAndGet(t2 - t1);
            if (mine == null) {
                declined.incrementAndGet();
                System.out.println("DECLINED " + ToolSupport.name(it));
                return;
            }
            int n = 0;
            if (mine.getWidth() != want.getWidth() || mine.getHeight() != want.getHeight()) n = -1;
            else for (int y = 0; y < want.getHeight(); y++)
                for (int x = 0; x < want.getWidth(); x++) if (mine.getRGB(x, y) != want.getRGB(x, y)) n++;
            if (n == 0) same.incrementAndGet();
            else {
                differ.incrementAndGet();
                System.out.println("DIFFERS " + ToolSupport.name(it) + ": " + (n < 0 ? "size" : n + " pixels"));
            }
        });
        int timed = same.get() + differ.get() + declined.get();
        System.out.printf("%,d photos: %,d identical, %,d differ, %,d declined (DLL used), %,d the DLL cannot decode, %d errors%n",
                items.size(), same.get(), differ.get(), declined.get(), dllFailed.get(), errors);
        if (timed > 0) System.out.printf("per photo: Java %.1f ms, DLL in the emulator %.0f ms (one thread each)%n",
                nativeNanos.get() / 1e6 / timed, dllNanos.get() / 1e6 / timed);
    }
}

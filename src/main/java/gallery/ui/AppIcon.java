package gallery.ui;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The application icon: Corel Gallery's own icon (the 16 and 32 px images of Gallery/Programs/Gallery.exe on disc 1,
 * carried as resources), plus the 32 px one enlarged with hard pixel edges for the Dock and taskbar.
 * The packaged apps use the same icon: src/dist/CorelGallery.ico, and an .icns the build makes from icon-32.png.
 */
final class AppIcon {
    private static final int CANVAS = 512, SCALE = 14;   // 32 px icon -> 448 px, with a margin like other Dock icons

    private AppIcon() {}

    /** Sets the window icons and, where the platform allows it, the Dock / taskbar icon. */
    static void apply(Window w) {
        BufferedImage small = read("icon-16.png"), icon = read("icon-32.png");
        if (icon == null) return;
        BufferedImage big = enlarge(icon);
        List<Image> all = new ArrayList<>();
        if (small != null) all.add(small);
        all.add(icon);
        all.add(big);
        w.setIconImages(all);
        try {
            if (Taskbar.isTaskbarSupported() && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE))
                Taskbar.getTaskbar().setIconImage(big);
        } catch (RuntimeException ignored) {
        }
    }

    private static BufferedImage read(String name) {
        try (InputStream in = AppIcon.class.getResourceAsStream(name)) {
            return in == null ? null : ImageIO.read(in);
        } catch (IOException e) {
            return null;
        }
    }

    private static BufferedImage enlarge(BufferedImage src) {
        int s = Math.min(SCALE, CANVAS / Math.max(src.getWidth(), src.getHeight()));
        int w = src.getWidth() * s, h = src.getHeight() * s;
        BufferedImage out = new BufferedImage(CANVAS, CANVAS, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(src, (CANVAS - w) / 2, (CANVAS - h) / 2, w, h, null);
        g.dispose();
        return out;
    }
}

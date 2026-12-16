package gallery.ui;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.List;

/**
 * The application icon, from the resource icon.png (1024 px). The packaged apps use the same picture: the build
 * makes their .icns and .ico from it (gallery.tools.AppIcons).
 */
final class AppIcon {
    private AppIcon() {}

    /** Sets the window icons and, where the platform allows it, the Dock / taskbar icon. */
    static void apply(Window w) {
        BufferedImage icon;
        try (InputStream in = AppIcon.class.getResourceAsStream("icon.png")) {
            icon = in == null ? null : ImageIO.read(in);
        } catch (IOException e) {
            return;
        }
        if (icon == null) return;
        List<Image> all = new ArrayList<>();
        for (int size : new int[]{16, 32, 64, 256}) all.add(scaled(icon, size));
        w.setIconImages(all);
        try {
            if (Taskbar.isTaskbarSupported() && Taskbar.getTaskbar().isSupported(Taskbar.Feature.ICON_IMAGE))
                Taskbar.getTaskbar().setIconImage(icon);
        } catch (RuntimeException ignored) {
        }
    }

    /** The image at size x size, halved step by step so small sizes stay smooth. */
    static BufferedImage scaled(BufferedImage src, int size) {
        BufferedImage img = src;
        while (img.getWidth() / 2 >= size) img = draw(img, img.getWidth() / 2);
        return img.getWidth() == size ? img : draw(img, size);
    }

    private static BufferedImage draw(BufferedImage src, int size) {
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_BICUBIC);
        g.setRenderingHint(RenderingHints.KEY_RENDERING, RenderingHints.VALUE_RENDER_QUALITY);
        g.drawImage(src, 0, 0, size, size, null);
        g.dispose();
        return out;
    }
}

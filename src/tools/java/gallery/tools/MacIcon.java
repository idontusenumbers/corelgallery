package gallery.tools;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;

/**
 * Writes the Mac app's .iconset (for iconutil) from the app's 16 and 32 px icons: Corel Gallery's own icon from disc 1.
 * Bigger sizes are the 32 px icon enlarged with hard pixel edges. Used by the macApp build task.
 * Usage: MacIcon &lt;iconset folder&gt;
 */
public final class MacIcon {
    public static void main(String[] args) throws IOException {
        File dir = new File(args[0]);
        dir.mkdirs();
        BufferedImage i16 = read("icon-16.png"), i32 = read("icon-32.png");
        for (int size : new int[]{16, 32, 128, 256, 512}) {
            write(i16, i32, size, new File(dir, "icon_" + size + "x" + size + ".png"));
            write(i16, i32, size * 2, new File(dir, "icon_" + size + "x" + size + "@2x.png"));
        }
    }

    private static BufferedImage read(String name) throws IOException {
        try (InputStream in = gallery.Main.class.getResourceAsStream("ui/" + name)) {
            if (in == null) throw new IOException("missing resource gallery/ui/" + name);
            return ImageIO.read(in);
        }
    }

    private static void write(BufferedImage i16, BufferedImage i32, int size, File f) throws IOException {
        BufferedImage src = size == 16 ? i16 : i32;
        // small sizes fill the square; 128 px and up keep a margin like other Dock icons (448 of 512, as in AppIcon)
        int scale = size <= 64 ? size / src.getWidth() : size * 7 / 8 / src.getWidth();
        int w = src.getWidth() * scale, at = (size - w) / 2;
        BufferedImage out = new BufferedImage(size, size, BufferedImage.TYPE_INT_ARGB);
        Graphics2D g = out.createGraphics();
        g.setRenderingHint(RenderingHints.KEY_INTERPOLATION, RenderingHints.VALUE_INTERPOLATION_NEAREST_NEIGHBOR);
        g.drawImage(src, at, at, w, w, null);
        g.dispose();
        ImageIO.write(out, "png", f);
    }
}

package gallery.tools;

import javax.imageio.ImageIO;
import java.awt.*;
import java.awt.image.BufferedImage;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.List;

/**
 * Makes the packaged apps' icons from the app's icon.png (gallery/ui, 1024 px): the Mac app's .iconset (for iconutil)
 * and the Windows .ico. Used by the appIcons build task.
 * Usage: AppIcons &lt;iconset folder&gt; &lt;ico file&gt;
 */
public final class AppIcons {
    public static void main(String[] args) throws IOException {
        BufferedImage icon;
        try (InputStream in = gallery.Main.class.getResourceAsStream("ui/icon.png")) {
            if (in == null) throw new IOException("missing resource gallery/ui/icon.png");
            icon = ImageIO.read(in);
        }
        File dir = new File(args[0]);
        dir.mkdirs();
        for (int size : new int[]{16, 32, 128, 256, 512}) {
            ImageIO.write(scaled(icon, size), "png", new File(dir, "icon_" + size + "x" + size + ".png"));
            ImageIO.write(scaled(icon, size * 2), "png", new File(dir, "icon_" + size + "x" + size + "@2x.png"));
        }
        writeIco(icon, new File(args[1]));
    }

    /** A Windows icon: 32-bit bitmaps up to 128 px (what every Windows draws), and 256 px as PNG (Vista and later). */
    private static void writeIco(BufferedImage icon, File f) throws IOException {
        int[] sizes = {16, 24, 32, 48, 64, 128, 256};
        List<byte[]> images = new ArrayList<>();
        for (int size : sizes) images.add(size == 256 ? png(scaled(icon, size)) : dib(scaled(icon, size)));
        int total = 6 + 16 * sizes.length;
        for (byte[] d : images) total += d.length;
        ByteBuffer b = ByteBuffer.allocate(total).order(ByteOrder.LITTLE_ENDIAN);
        b.putShort((short) 0).putShort((short) 1).putShort((short) sizes.length);
        int offset = 6 + 16 * sizes.length;
        for (int i = 0; i < sizes.length; i++) {
            int s = sizes[i] == 256 ? 0 : sizes[i];   // 0 means 256
            b.put((byte) s).put((byte) s).put((byte) 0).put((byte) 0).putShort((short) 1).putShort((short) 32);
            b.putInt(images.get(i).length).putInt(offset);
            offset += images.get(i).length;
        }
        for (byte[] d : images) b.put(d);
        f.getParentFile().mkdirs();
        Files.write(f.toPath(), b.array());
    }

    private static byte[] png(BufferedImage img) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        ImageIO.write(img, "png", out);
        return out.toByteArray();
    }

    /** BITMAPINFOHEADER (height doubled), bottom-up BGRA pixels, then an all-zero AND mask (the alpha says it all). */
    private static byte[] dib(BufferedImage img) {
        int w = img.getWidth(), h = img.getHeight(), maskStride = ((w + 31) / 32) * 4;
        ByteBuffer b = ByteBuffer.allocate(40 + w * h * 4 + maskStride * h).order(ByteOrder.LITTLE_ENDIAN);
        b.putInt(40).putInt(w).putInt(h * 2).putShort((short) 1).putShort((short) 32).putInt(0).putInt(w * h * 4)
                .putInt(0).putInt(0).putInt(0).putInt(0);
        for (int y = h - 1; y >= 0; y--)
            for (int x = 0; x < w; x++) b.putInt(img.getRGB(x, y));   // ARGB as a little-endian int is B, G, R, A
        return b.array();   // the mask is the zeros left at the end
    }

    /** The image at size x size, halved step by step so small sizes stay smooth. */
    private static BufferedImage scaled(BufferedImage src, int size) {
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

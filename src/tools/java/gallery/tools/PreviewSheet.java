package gallery.tools;

import gallery.catalog.Catalog;
import gallery.catalog.ClipartItem;
import gallery.codec.CcxDecoder;
import gallery.drawing.VectorDrawing;

import javax.imageio.ImageIO;
import java.awt.Color;
import java.awt.Graphics2D;
import java.awt.image.BufferedImage;
import java.io.File;
import java.util.List;

/**
 * A contact sheet for eyeballing the decoder against Corel: each file's own 96x96 preview beside our render of it, at
 * 3x, labelled with its raw fountain header.  Many previews are themselves wrong (palette shifts, objects drawn as solid
 * navy), so compare several.
 * <p>
 * Args: fountain type to look for (0 linear, 1 radial, 2 conical, 3 square, or "any"), output PNG, [cells, default 12],
 * [seed, default 17]
 */
public final class PreviewSheet {
    public static void main(String[] args) throws Exception {
        if (args.length < 2) throw new IllegalArgumentException("Args: type|any out.png [cells] [seed]");
        Integer want = args[0].equals("any") ? null : Integer.valueOf(args[0]);
        int cells = args.length > 2 ? Integer.parseInt(args[2]) : 12;
        long seed = args.length > 3 ? Long.parseLong(args[3]) : 17;
        Catalog cat = ToolSupport.catalog();
        int cols = 3, rows = (cells + cols - 1) / cols, cell = 96 * 3;
        BufferedImage sheet = new BufferedImage(cols * (2 * cell + 10), rows * (cell + 20), BufferedImage.TYPE_INT_RGB);
        Graphics2D g = sheet.createGraphics();
        g.setColor(Color.GRAY);
        g.fillRect(0, 0, sheet.getWidth(), sheet.getHeight());
        int k = 0;
        for (ClipartItem it : ToolSupport.shuffledCcx(cat, seed)) {
            if (k >= cells) break;
            byte[] d = cat.read(it);
            List<RawCmx.Fountain> fs;
            VectorDrawing v;
            BufferedImage pv;
            try {
                fs = RawCmx.fountains(RawCmx.unpack(d));
                v = CcxDecoder.decode(d);
                pv = CcxDecoder.preview(d);
            } catch (Exception e) { continue; }
            RawCmx.Fountain shown = fs.stream().filter(f -> want == null || f.type() == want).findFirst().orElse(null);
            if (shown == null || fs.size() > 3) continue;   // a few gradients per file keeps the effect visible
            int x = (k % cols) * (2 * cell + 10), y = (k / cols) * (cell + 20);
            g.drawImage(pv, x, y, cell, cell, null);
            g.drawImage(ToolSupport.previewFrame(v, 96, 96), x + cell, y, cell, cell, null);
            g.setColor(Color.WHITE);
            g.drawString(it.baseName() + "  type " + shown.type() + " pad " + shown.pad() + " centre " + shown.centreX() + "," + shown.centreY()
                    + " angle " + shown.angle() + " mode " + shown.mode(), x + 2, y + cell + 14);
            k++;
        }
        ImageIO.write(sheet, "png", new File(args[1]));
        System.out.println(k + " files: Corel's preview (left) and ours (right) -> " + args[1]);
        System.exit(0);
    }
}

package gallery.vision;

import java.awt.image.BufferedImage;
import java.io.BufferedInputStream;
import java.io.BufferedOutputStream;
import java.io.DataInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.Arrays;
import java.util.List;

/**
 * Apple's MobileCLIP-S0 on the Neural Engine ({@link VisualModel#NEURAL_ENGINE}).  Java cannot call Core ML, so a
 * small Swift helper (src/main/swift/mobileclip-helper.swift, built by Gradle on macOS and carried in the jar) runs the
 * models: one helper process for the picture model and one for the text model, so the two run at the same time.
 * Pictures go as 256 px BGRA, texts as CLIP's tokens padded with zeros; each comes back as 512 numbers.
 */
final class MobileClip implements Embedder {
    private static final String HELPER = "mobileclip-helper";

    private final VisualModel model;
    private final Helper images, texts;
    private final Tokenizer tokenizer;

    MobileClip(VisualModel model, Path dir, Tokenizer tokenizer) throws IOException {
        this.model = model;
        this.tokenizer = tokenizer;
        Path helper = helper(dir);
        images = new Helper(helper, dir.resolve("mobileclip_s0_image.mlpackage"), 1);
        try {
            texts = new Helper(helper, dir.resolve("mobileclip_s0_text.mlpackage"), 2);
        } catch (IOException e) {
            images.close();
            throw e;
        }
    }

    /** Whether this computer can take this path: a Mac with Apple silicon, and an app built with the helper. */
    static boolean supported() {
        return System.getProperty("os.name", "").startsWith("Mac") && System.getProperty("os.arch", "").equals("aarch64")
                && MobileClip.class.getResource(HELPER) != null;
    }

    /** The helper, copied out of the jar into {@code dir} (again whenever the jar's copy differs). */
    private static Path helper(Path dir) throws IOException {
        Path out = dir.resolve(HELPER);
        byte[] bytes;
        try (InputStream in = MobileClip.class.getResourceAsStream(HELPER)) {
            if (in == null) throw new IOException("This build has no Neural Engine helper");
            bytes = in.readAllBytes();
        }
        if (!Files.isRegularFile(out) || !Arrays.equals(Files.readAllBytes(out), bytes)) {
            Path tmp = dir.resolve(HELPER + ".part");
            Files.write(tmp, bytes);
            Files.move(tmp, out, StandardCopyOption.REPLACE_EXISTING);
        }
        if (!out.toFile().setExecutable(true)) throw new IOException("Cannot make " + out + " executable");
        return out;
    }

    @Override public VisualModel model() { return model; }

    @Override public int imageSize() { return images.size; }

    @Override public boolean textAlongside() { return true; }

    /** The picture as the helper's input: BGRA bytes, row by row. */
    @Override public byte[] prepare(BufferedImage img) {
        int s = images.size;
        if (img.getWidth() != s || img.getHeight() != s) throw new IllegalArgumentException("images must be " + s + " px");
        int[] argb = img.getRGB(0, 0, s, s, null, 0, s);
        byte[] out = new byte[4 * argb.length];
        for (int i = 0; i < argb.length; i++) {
            int p = argb[i];
            out[4 * i] = (byte) p;
            out[4 * i + 1] = (byte) (p >> 8);
            out[4 * i + 2] = (byte) (p >> 16);
            out[4 * i + 3] = (byte) (p >> 24);
        }
        return out;
    }

    @Override public float[][] embedImages(List<Object> prepared) throws IOException {
        return images.run(prepared.stream().map(p -> (byte[]) p).toList());
    }

    @Override public float[][] embedTexts(List<String> list) throws IOException {
        return texts.run(list.stream().map(s -> {
            int[] ids = tokenizer.encode(s);   // padded with zeros, as MobileCLIP was trained
            ByteBuffer b = ByteBuffer.allocate(4 * texts.size).order(ByteOrder.LITTLE_ENDIAN);
            for (int i = 0; i < texts.size; i++) b.putInt(i < ids.length ? ids[i] : 0);
            return b.array();
        }).toList());
    }

    @Override public void close() {
        images.close();
        texts.close();
    }

    /** One helper process with one model: requests and answers over its standard input and output. */
    private static final class Helper implements AutoCloseable {
        private final Process process;
        private final OutputStream in;
        private final DataInputStream out;
        /** The picture side in pixels, or the tokens per text. */
        final int size;

        Helper(Path helper, Path model, int kind) throws IOException {
            process = new ProcessBuilder(helper.toString(), model.toString()).redirectError(ProcessBuilder.Redirect.INHERIT).start();
            in = new BufferedOutputStream(process.getOutputStream(), 1 << 20);
            out = new DataInputStream(new BufferedInputStream(process.getInputStream(), 1 << 20));
            int k, s;
            try {
                k = Integer.reverseBytes(out.readInt());
                s = Integer.reverseBytes(out.readInt());
            } catch (IOException e) {
                process.destroy();
                throw new IOException("The Neural Engine helper did not start for " + model.getFileName(), e);
            }
            if (k != kind) {
                process.destroy();
                throw new IOException(model.getFileName() + " is not the expected model");
            }
            size = s;
        }

        /** The embeddings of {@code items}, each already in the helper's input form. */
        synchronized float[][] run(List<byte[]> items) throws IOException {
            in.write(ByteBuffer.allocate(4).order(ByteOrder.LITTLE_ENDIAN).putInt(items.size()).array());
            for (byte[] b : items) in.write(b);
            in.flush();
            byte[] answer = new byte[items.size() * 512 * 4];
            out.readFully(answer);
            ByteBuffer b = ByteBuffer.wrap(answer).order(ByteOrder.LITTLE_ENDIAN);
            float[][] v = new float[items.size()][512];
            for (float[] e : v) for (int j = 0; j < 512; j++) e[j] = b.getFloat();
            return Embedder.unit(v);
        }

        @Override public void close() {
            try {
                in.close();
            } catch (IOException ignored) {
            }
            process.destroy();
        }
    }
}

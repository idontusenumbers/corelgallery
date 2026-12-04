package gallery.vision;

import ai.onnxruntime.OnnxJavaType;
import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.awt.image.BufferedImage;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;

/**
 * OpenAI's CLIP (ViT-B/32, MIT licence) through ONNX Runtime, from the ONNX export on Hugging Face
 * (Xenova/clip-vit-base-patch32): the {@link VisualModel#CPU} path (quantized picture model) and the
 * {@link VisualModel#GPU} path (the picture model in half precision on WebGPU).  The text model, quantized, always runs
 * on the CPU, beside the picture model.  Inputs: pixel_values [n, 3, 224, 224] (RGB scaled to 0..1, then CLIP's mean
 * and deviation; float16 for the half-precision model), input_ids [n, length] (padded with the end token); outputs
 * image_embeds, text_embeds.
 */
final class Clip implements Embedder {
    static final int SIZE = 224;
    private static final float[] MEAN = {0.48145466f, 0.4578275f, 0.40821073f}, STD = {0.26862954f, 0.26130258f, 0.27577711f};

    private final VisualModel model;
    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession vision, text;
    private final Tokenizer tokenizer;
    /** The picture model takes float16 (the half-precision export). */
    private final boolean half, gpu;

    Clip(VisualModel model, Path visionFile, Path textFile, Tokenizer tokenizer, boolean gpu) throws OrtException {
        this.model = model;
        this.tokenizer = tokenizer;
        this.gpu = gpu;
        OrtSession.SessionOptions cpu = new OrtSession.SessionOptions();
        cpu.setIntraOpNumThreads(threads());
        OrtSession.SessionOptions options = cpu;
        if (gpu) {
            options = new OrtSession.SessionOptions();
            options.addWebGPU(Map.of());
        }
        vision = env.createSession(visionFile.toString(), options);
        text = env.createSession(textFile.toString(), cpu);
        half = vision.getInputInfo().get("pixel_values").getInfo().toString().contains("FLOAT16");
    }

    /**
     * Threads for the CPU: the performance cores where the processor says (Apple silicon), else every processor.
     * The model's threads wait for each other at every step, so one on an efficiency core holds the rest back: on an
     * M4 Pro (10 + 4 cores) 10 threads label 241 drawings a second, 14 threads 151.
     */
    static int threads() {
        int all = Runtime.getRuntime().availableProcessors();
        if (!System.getProperty("os.name", "").startsWith("Mac")) return all;
        try {
            Process p = new ProcessBuilder("sysctl", "-n", "hw.perflevel0.physicalcpu").redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes(), StandardCharsets.US_ASCII).trim();
            int n = p.waitFor() == 0 ? Integer.parseInt(out) : 0;
            return n > 0 && n <= all ? n : all;
        } catch (Exception e) {
            return all;   // no such key (Intel Macs) or no sysctl
        }
    }

    @Override public VisualModel model() { return model; }

    @Override public int imageSize() { return SIZE; }

    @Override public boolean textAlongside() { return gpu; }

    /** The picture as CLIP's input: RGB planes, each value scaled to 0..1 and then by CLIP's mean and deviation. */
    @Override public float[] prepare(BufferedImage img) {
        if (img.getWidth() != SIZE || img.getHeight() != SIZE) throw new IllegalArgumentException("images must be " + SIZE + " px");
        int plane = SIZE * SIZE;
        float[] px = new float[3 * plane];
        int[] row = new int[SIZE];
        for (int y = 0; y < SIZE; y++) {
            img.getRGB(0, y, SIZE, 1, row, 0, SIZE);
            for (int x = 0; x < SIZE; x++)
                for (int c = 0; c < 3; c++)
                    px[c * plane + y * SIZE + x] = (((row[x] >> (16 - 8 * c)) & 255) / 255f - MEAN[c]) / STD[c];
        }
        return px;
    }

    @Override public float[][] embedImages(List<Object> prepared) throws OrtException {
        int n = prepared.size(), each = 3 * SIZE * SIZE;
        long[] shape = {n, 3, SIZE, SIZE};
        OnnxTensor t;
        if (half) {
            ByteBuffer b = ByteBuffer.allocateDirect(2 * n * each).order(ByteOrder.nativeOrder());
            for (Object p : prepared) for (float v : (float[]) p) b.putShort(half(v));
            t = OnnxTensor.createTensor(env, b.rewind(), shape, OnnxJavaType.FLOAT16);
        } else {
            float[] all = new float[n * each];
            for (int i = 0; i < n; i++) System.arraycopy((float[]) prepared.get(i), 0, all, i * each, each);
            t = OnnxTensor.createTensor(env, FloatBuffer.wrap(all), shape);
        }
        try (t; OrtSession.Result r = vision.run(Map.of("pixel_values", t))) {
            return Embedder.unit((float[][]) r.get(0).getValue());
        }
    }

    /** {@code f} in IEEE half precision, rounded to nearest, ties to even (Float.floatToFloat16 is Java 20). */
    static short half(float f) {
        int b = Float.floatToRawIntBits(f), sign = b >>> 16 & 0x8000, exp = (b >>> 23 & 0xFF) - 112, man = b & 0x7FFFFF;
        if ((b & 0x7FFFFFFF) >= 0x7F800000) return (short) (sign | 0x7C00 | (man != 0 ? 0x200 : 0));   // infinity, NaN
        int shift = 13, h;
        if (exp <= 0) {   // subnormal (or zero) in half precision
            if (exp < -10) return (short) sign;
            man |= 0x800000;
            shift = 14 - exp;
            h = man >> shift;
        } else h = exp << 10 | man >> 13;
        int rest = man & ((1 << shift) - 1), halfway = 1 << (shift - 1);
        if (rest > halfway || rest == halfway && (h & 1) == 1) h++;   // a carry may round up to the next exponent, or to infinity
        return (short) (sign | Math.min(h, 0x7C00));
    }

    @Override public float[][] embedTexts(List<String> texts) throws OrtException {
        List<int[]> ids = new ArrayList<>();
        int len = 0;
        for (String s : texts) {
            int[] t = tokenizer.encode(s);
            ids.add(t);
            len = Math.max(len, t.length);
        }
        long[] flat = new long[texts.size() * len];
        Arrays.fill(flat, Tokenizer.END);
        for (int i = 0; i < ids.size(); i++) for (int k = 0; k < ids.get(i).length; k++) flat[i * len + k] = ids.get(i)[k];
        try (OnnxTensor t = OnnxTensor.createTensor(env, LongBuffer.wrap(flat), new long[]{texts.size(), len});
             OrtSession.Result r = text.run(Map.of("input_ids", t))) {
            return Embedder.unit((float[][]) r.get(0).getValue());
        }
    }

    @Override public void close() {
        try {
            vision.close();
            text.close();
        } catch (OrtException ignored) {
        }
    }
}

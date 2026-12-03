package gallery.vision;

import ai.onnxruntime.OnnxTensor;
import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtException;
import ai.onnxruntime.OrtSession;

import java.awt.image.BufferedImage;
import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.FloatBuffer;
import java.nio.LongBuffer;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.function.LongConsumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * OpenAI's CLIP (ViT-B/32, MIT licence) through ONNX Runtime: images and texts as 512-number embeddings, unit length,
 * so a dot product is their similarity.  The model files are not bundled: {@link #download} fetches the quantized
 * ONNX export (Xenova/clip-vit-base-patch32 on Hugging Face, about 155 MB) once, into a folder of the user's.
 * Inputs: pixel_values [n, 3, 224, 224] (RGB scaled to 0..1, then CLIP's mean and deviation), input_ids [n, length]
 * (byte-pair tokens between start and end tokens, padded with the end token); outputs image_embeds, text_embeds.
 */
public final class Clip implements AutoCloseable {
    public static final int SIZE = 224;
    private static final String BASE = "https://huggingface.co/Xenova/clip-vit-base-patch32/resolve/main/";
    private static final String[] FILES = {"onnx/vision_model_quantized.onnx", "onnx/text_model_quantized.onnx", "vocab.json", "merges.txt"};
    private static final float[] MEAN = {0.48145466f, 0.4578275f, 0.40821073f}, STD = {0.26862954f, 0.26130258f, 0.27577711f};
    private static final int START = 49406, END = 49407, MAX_TOKENS = 77;

    private final OrtEnvironment env = OrtEnvironment.getEnvironment();
    private final OrtSession vision, text;
    private final Tokenizer tokenizer;

    /** Loads the model from {@code dir} (see {@link #download}). */
    public Clip(Path dir) throws IOException, OrtException {
        OrtSession.SessionOptions o = new OrtSession.SessionOptions();
        o.setIntraOpNumThreads(Runtime.getRuntime().availableProcessors());
        vision = env.createSession(dir.resolve(name(FILES[0])).toString(), o);
        text = env.createSession(dir.resolve(name(FILES[1])).toString(), o);
        tokenizer = new Tokenizer(dir.resolve("vocab.json"), dir.resolve("merges.txt"));
    }

    private static String name(String file) { return file.substring(file.lastIndexOf('/') + 1); }

    /** Whether {@code dir} has every model file. */
    public static boolean available(Path dir) {
        for (String f : FILES) if (!Files.isRegularFile(dir.resolve(name(f)))) return false;
        return true;
    }

    /** Downloads the model files missing from {@code dir}; {@code bytes} hears the running total. */
    public static void download(Path dir, LongConsumer bytes) throws IOException {
        Files.createDirectories(dir);
        long total = 0;
        for (String f : FILES) {
            Path out = dir.resolve(name(f));
            if (Files.isRegularFile(out)) continue;
            Path part = dir.resolve(name(f) + ".part");
            try (InputStream in = URI.create(BASE + f).toURL().openStream();
                 var os = Files.newOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    os.write(buf, 0, n);
                    bytes.accept(total += n);
                }
            }
            Files.move(part, out, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Embeddings of square images (any size; drawn at {@value #SIZE} px on white beforehand is best). */
    public float[][] embedImages(List<BufferedImage> images) throws OrtException {
        int n = images.size(), plane = SIZE * SIZE;
        float[] px = new float[n * 3 * plane];
        int[] row = new int[SIZE];
        for (int i = 0; i < n; i++) {
            BufferedImage img = images.get(i);
            if (img.getWidth() != SIZE || img.getHeight() != SIZE) throw new IllegalArgumentException("images must be " + SIZE + " px");
            for (int y = 0; y < SIZE; y++) {
                img.getRGB(0, y, SIZE, 1, row, 0, SIZE);
                for (int x = 0; x < SIZE; x++)
                    for (int c = 0; c < 3; c++)
                        px[i * 3 * plane + c * plane + y * SIZE + x] = (((row[x] >> (16 - 8 * c)) & 255) / 255f - MEAN[c]) / STD[c];
            }
        }
        try (OnnxTensor t = OnnxTensor.createTensor(env, FloatBuffer.wrap(px), new long[]{n, 3, SIZE, SIZE});
             OrtSession.Result r = vision.run(Map.of("pixel_values", t))) {
            return unit((float[][]) r.get(0).getValue());
        }
    }

    /** Embeddings of texts (each cut to CLIP's 77 tokens). */
    public float[][] embedTexts(List<String> texts) throws OrtException {
        List<int[]> ids = new ArrayList<>();
        int len = 0;
        for (String s : texts) {
            int[] t = tokenizer.encode(s);
            ids.add(t);
            len = Math.max(len, t.length);
        }
        long[] flat = new long[texts.size() * len];
        java.util.Arrays.fill(flat, END);
        for (int i = 0; i < ids.size(); i++) for (int k = 0; k < ids.get(i).length; k++) flat[i * len + k] = ids.get(i)[k];
        try (OnnxTensor t = OnnxTensor.createTensor(env, LongBuffer.wrap(flat), new long[]{texts.size(), len});
             OrtSession.Result r = text.run(Map.of("input_ids", t))) {
            return unit((float[][]) r.get(0).getValue());
        }
    }

    private static float[][] unit(float[][] v) {
        for (float[] e : v) {
            double s = 0;
            for (float x : e) s += x * x;
            float k = (float) (1 / Math.sqrt(Math.max(s, 1e-12)));
            for (int i = 0; i < e.length; i++) e[i] *= k;
        }
        return v;
    }

    @Override public void close() throws OrtException {
        vision.close();
        text.close();
    }

    /** CLIP's byte-pair tokenizer: lower case, words split as CLIP splits them, each word's last piece marked "</w>". */
    private static final class Tokenizer {
        private static final Pattern WORDS = Pattern.compile("'s|'t|'re|'ve|'m|'ll|'d|\\p{L}+|\\p{N}|[^\\s\\p{L}\\p{N}]+");
        private final Map<String, Integer> vocab = new HashMap<>(), ranks = new HashMap<>();
        private final Map<String, int[]> cache = new HashMap<>();
        private final char[] byteChar = new char[256];

        Tokenizer(Path vocabJson, Path merges) throws IOException {
            // GPT-2's bytes-to-characters table: printable bytes stand for themselves, the rest move above 255
            for (int b = 0, extra = 0; b < 256; b++)
                byteChar[b] = (char) ((b >= '!' && b <= '~') || (b >= 0xA1 && b <= 0xAC) || (b >= 0xAE) ? b : 256 + extra++);
            String json = Files.readString(vocabJson, StandardCharsets.UTF_8);
            Matcher m = Pattern.compile("\"((?:[^\"\\\\]|\\\\.)*)\"\\s*:\\s*(\\d+)").matcher(json);
            while (m.find()) vocab.put(unescape(m.group(1)), Integer.parseInt(m.group(2)));
            List<String> lines = Files.readAllLines(merges, StandardCharsets.UTF_8);
            for (int i = 1; i < lines.size(); i++) if (!lines.get(i).isBlank()) ranks.put(lines.get(i), i);   // line 0: version
        }

        private static String unescape(String s) {
            StringBuilder b = new StringBuilder();
            for (int i = 0; i < s.length(); i++) {
                char c = s.charAt(i);
                if (c != '\\') { b.append(c); continue; }
                char n = s.charAt(++i);
                switch (n) {
                    case 'u' -> { b.append((char) Integer.parseInt(s.substring(i + 1, i + 5), 16)); i += 4; }
                    case 'n' -> b.append('\n');
                    case 't' -> b.append('\t');
                    default -> b.append(n);
                }
            }
            return b.toString();
        }

        int[] encode(String text) {
            List<Integer> out = new ArrayList<>();
            out.add(START);
            Matcher m = WORDS.matcher(text.toLowerCase(java.util.Locale.ROOT).replaceAll("\\s+", " ").trim());
            while (m.find() && out.size() < MAX_TOKENS - 1)
                for (int id : word(m.group())) if (out.size() < MAX_TOKENS - 1) out.add(id);
            out.add(END);
            return out.stream().mapToInt(Integer::intValue).toArray();
        }

        private int[] word(String w) {
            return cache.computeIfAbsent(w, k -> {
                StringBuilder chars = new StringBuilder();
                for (byte b : k.getBytes(StandardCharsets.UTF_8)) chars.append(byteChar[b & 255]);
                List<String> parts = new ArrayList<>();
                for (int i = 0; i < chars.length(); i++) parts.add(String.valueOf(chars.charAt(i)));
                parts.set(parts.size() - 1, parts.get(parts.size() - 1) + "</w>");
                while (parts.size() > 1) {   // merge the best-ranked neighbouring pair until none is known
                    int best = -1, bestRank = Integer.MAX_VALUE;
                    for (int i = 0; i + 1 < parts.size(); i++) {
                        Integer r = ranks.get(parts.get(i) + " " + parts.get(i + 1));
                        if (r != null && r < bestRank) { bestRank = r; best = i; }
                    }
                    if (best < 0) break;
                    parts.set(best, parts.get(best) + parts.remove(best + 1));
                }
                return parts.stream().mapToInt(p -> vocab.getOrDefault(p, 0)).toArray();
            });
        }
    }
}

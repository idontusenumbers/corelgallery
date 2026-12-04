package gallery.vision;

import ai.onnxruntime.OrtEnvironment;
import ai.onnxruntime.OrtProvider;

import java.io.IOException;
import java.io.InputStream;
import java.net.URI;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.List;
import java.util.function.LongConsumer;

/**
 * The three ways visual keywords are worked out, best first; {@link #best} picks one for the hardware at hand.  Each
 * downloads its model files at runtime, into its own folder, never bundled.  Measured on an M4 Pro, 640 drawings with
 * their own Corel keywords (share whose top 6 words include one) and pictures a second for the model alone:
 * MobileCLIP-S0 on the Neural Engine 65.8%, 1,650; CLIP half precision on the GPU 53.8%, 383; CLIP quantized on the
 * CPU 51.3%, 230 (and its labels shift with the other pictures in a batch, as quantization scales each batch).
 */
public enum VisualModel {
    /** Apple's MobileCLIP-S0 (Core ML, Apple Sample Code License) on the Neural Engine, through a Swift helper. */
    NEURAL_ENGINE("mobileclip-s0", "MobileCLIP-S0 on the Neural Engine", 116, List.of(
            "https://huggingface.co/apple/coreml-mobileclip/resolve/main/mobileclip_s0_image.mlpackage/Manifest.json",
            "https://huggingface.co/apple/coreml-mobileclip/resolve/main/mobileclip_s0_image.mlpackage/Data/com.apple.CoreML/model.mlmodel",
            "https://huggingface.co/apple/coreml-mobileclip/resolve/main/mobileclip_s0_image.mlpackage/Data/com.apple.CoreML/weights/weight.bin",
            "https://huggingface.co/apple/coreml-mobileclip/resolve/main/mobileclip_s0_text.mlpackage/Manifest.json",
            "https://huggingface.co/apple/coreml-mobileclip/resolve/main/mobileclip_s0_text.mlpackage/Data/com.apple.CoreML/model.mlmodel",
            "https://huggingface.co/apple/coreml-mobileclip/resolve/main/mobileclip_s0_text.mlpackage/Data/com.apple.CoreML/weights/weight.bin",
            Xenova.TOKENS, Xenova.MERGES)),
    /** OpenAI's CLIP ViT-B/32 (MIT), the picture model in half precision on the GPU (WebGPU), text on the CPU. */
    GPU("clip-vit-b32-fp16", "CLIP on the GPU", 243, List.of(Xenova.BASE + "onnx/vision_model_fp16.onnx", Xenova.TEXT, Xenova.TOKENS, Xenova.MERGES)),
    /** CLIP ViT-B/32, quantized, on the CPU's performance cores: runs anywhere. */
    CPU("clip", "CLIP on the CPU", 155, List.of(Xenova.BASE + "onnx/vision_model_quantized.onnx", Xenova.TEXT, Xenova.TOKENS, Xenova.MERGES));

    /** The ONNX export of CLIP ViT-B/32 on Hugging Face, and the tokenizer files MobileCLIP shares. */
    private static final class Xenova {
        static final String BASE = "https://huggingface.co/Xenova/clip-vit-base-patch32/resolve/main/";
        static final String TEXT = BASE + "onnx/text_model_quantized.onnx", TOKENS = BASE + "vocab.json", MERGES = BASE + "merges.txt";
    }

    /** The folder its files go in (under the catalog's), and what the cache records as the model. */
    public final String folder;
    public final String label;
    /** About how many megabytes it downloads. */
    public final int megabytes;
    private final List<String> urls;

    VisualModel(String folder, String label, int megabytes, List<String> urls) {
        this.folder = folder;
        this.label = label;
        this.megabytes = megabytes;
        this.urls = urls;
    }

    /**
     * The best path this computer can take: the Neural Engine on Apple silicon (when the app was built with its
     * helper), else the GPU where ONNX Runtime offers WebGPU, else the CPU.  The system property
     * {@code gallery.visualModel} (NEURAL_ENGINE, GPU or CPU) overrides it.
     */
    public static VisualModel best() {
        String forced = System.getProperty("gallery.visualModel");
        if (forced != null) return valueOf(forced.trim().toUpperCase());
        if (MobileClip.supported()) return NEURAL_ENGINE;
        try {
            if (OrtEnvironment.getAvailableProviders().contains(OrtProvider.WEBGPU)) return GPU;
        } catch (Exception | LinkageError ignored) {
        }
        return CPU;
    }

    /** The next path to try if this one fails to start (the CPU has none). */
    public VisualModel fallback() { return this == CPU ? null : values()[ordinal() + 1]; }

    /** Where file {@code url} goes in {@code dir}: its path after the repository's "main/", flattened for ONNX. */
    private static Path local(Path dir, String url) {
        String rel = url.substring(url.indexOf("/main/") + 6);
        return dir.resolve(rel.startsWith("onnx/") ? rel.substring(5) : rel);
    }

    /** Whether {@code dir} has every file. */
    public boolean available(Path dir) {
        return urls.stream().allMatch(u -> Files.isRegularFile(local(dir, u)));
    }

    /** Downloads the files missing from {@code dir}; {@code bytes} hears the running total. */
    public void download(Path dir, LongConsumer bytes) throws IOException {
        long total = 0;
        for (String u : urls) {
            Path out = local(dir, u);
            if (Files.isRegularFile(out)) continue;
            Files.createDirectories(out.getParent());
            Path part = out.resolveSibling(out.getFileName() + ".part");
            try (InputStream in = URI.create(u).toURL().openStream(); var os = Files.newOutputStream(part)) {
                byte[] buf = new byte[1 << 16];
                for (int n; (n = in.read(buf)) > 0; ) {
                    os.write(buf, 0, n);
                    bytes.accept(total += n);
                }
            }
            Files.move(part, out, StandardCopyOption.REPLACE_EXISTING);
        }
    }

    /** Opens the model from {@code dir} (see {@link #download}). */
    public Embedder open(Path dir) throws Exception {
        Tokenizer tokens = new Tokenizer(dir.resolve("vocab.json"), dir.resolve("merges.txt"));
        return switch (this) {
            case NEURAL_ENGINE -> new MobileClip(this, dir, tokens);
            case GPU -> new Clip(this, dir.resolve("vision_model_fp16.onnx"), dir.resolve("text_model_quantized.onnx"), tokens, true);
            case CPU -> new Clip(this, dir.resolve("vision_model_quantized.onnx"), dir.resolve("text_model_quantized.onnx"), tokens, false);
        };
    }
}

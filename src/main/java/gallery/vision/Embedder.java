package gallery.vision;

import java.awt.image.BufferedImage;
import java.util.List;

/**
 * A model that places pictures and texts in one space as 512-number embeddings of unit length, so a dot product is
 * their similarity: the visual keywords' engine.  Opened for one of the {@link VisualModel} paths.
 */
public interface Embedder extends AutoCloseable {
    /** Which model made the embeddings (different models' labels differ, so the cache records it). */
    VisualModel model();

    /** The side, in pixels, of the square pictures it takes (drawn on white). */
    int imageSize();

    /** A picture made ready for {@link #embedImages}: work the caller's own threads do while the model runs. */
    Object prepare(BufferedImage image);

    /** Embeddings of pictures given as {@link #prepare} made them. */
    float[][] embedImages(List<Object> prepared) throws Exception;

    /** Embeddings of texts.  May run at the same time as {@link #embedImages}: the two are separate models. */
    float[][] embedTexts(List<String> texts) throws Exception;

    /**
     * Whether texts are best embedded at the same time as pictures: the two models run on different hardware (CLIP's
     * text on the CPU beside its picture model on the GPU; MobileCLIP's two helpers).  On the CPU path both would
     * compete for the same cores.
     */
    boolean textAlongside();

    @Override void close();

    /** {@code v}'s rows scaled to unit length, in place. */
    static float[][] unit(float[][] v) {
        for (float[] e : v) {
            double s = 0;
            for (float x : e) s += x * x;
            float k = (float) (1 / Math.sqrt(Math.max(s, 1e-12)));
            for (int i = 0; i < e.length; i++) e[i] *= k;
        }
        return v;
    }
}

package gallery;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

/** Our tables in src/main/resources: tab-separated UTF-8 text, one row per line, blank lines and # comments left out. */
public final class Tsv {
    private Tsv() { }

    /** The rows of resource {@code name} next to {@code owner}, each split at tabs; empty if the resource is missing. */
    public static List<String[]> rows(Class<?> owner, String name) {
        List<String[]> rows = new ArrayList<>();
        try (InputStream in = owner.getResourceAsStream(name)) {
            if (in != null)
                for (String line : new String(in.readAllBytes(), StandardCharsets.UTF_8).split("\\r?\\n"))
                    if (!line.isBlank() && !line.startsWith("#")) rows.add(line.split("\t", -1));
        } catch (IOException e) {
            rows.clear();
        }
        return rows;
    }
}

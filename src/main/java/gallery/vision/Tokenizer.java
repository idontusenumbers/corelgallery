package gallery.vision;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/** CLIP's byte-pair tokenizer: lower case, words split as CLIP splits them, each word's last piece marked "</w>". */
final class Tokenizer {
    /** The start and end tokens, and the most tokens a text has (CLIP's 77, shared by MobileCLIP). */
    static final int START = 49406, END = 49407, MAX_TOKENS = 77;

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

    synchronized int[] encode(String text) {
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

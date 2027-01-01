package app.stremioorigin.phone;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/* Finds the same channel at a lower quality by its name, for phones whose decoder cannot play 4K. Every provider names
   its channels its own way, so only a clear match is taken (a wrong channel is worse than a message). Pure Java. */
final class Quality4k {
    private Quality4k() { }
    private static final Pattern Q4K = Pattern.compile("\\b(4K|8K|UHD|2160P?|3840P?)\\b");
    private static final Pattern FHD = Pattern.compile("\\b(FHD|FULL ?HD|1080P?)\\b");
    private static final Pattern HD = Pattern.compile("\\b(HD|720P?)\\b");
    private static final Pattern SD = Pattern.compile("\\b(SD|480P?|576P?|LQ)\\b");
    private static final Pattern NOISE = Pattern.compile("\\b(4K|8K|UHD|2160P?|3840P?|FHD|FULL ?HD|1080P?|HD|720P?|HEVC|H ?265|H ?264|RAW|HDR10|HDR|SDR|10 ?BIT|(50|60) ?FPS|DOLBY( VISION| ATMOS)?)\\b");

    private static String fold(String s) { return Normalizer.normalize(s == null ? "" : s, Normalizer.Form.NFKC).toUpperCase(Locale.ROOT).replace('.', ' ').replace('_', ' '); }
    static boolean is4k(String name) { return Q4K.matcher(fold(name)).find(); }
    private static String words(String s) {
        StringBuilder b = new StringBuilder();
        for (String w : NOISE.matcher(s).replaceAll(" ").split("[^\\p{L}\\p{N}+]+")) {
            if (w.isEmpty()) continue;
            if (w.length() > 3 && w.endsWith("S")) w = w.substring(0, w.length() - 1);   /* (EVENT / EVENTS) */
            if (b.length() > 0) b.append(' ');
            b.append(w); }
        return b.toString();
    }
    /* {country or group prefix ("" none), the channel's own words} */
    private static String[] split(String name) {
        String s = fold(name), region = "";
        Matcher m = Pattern.compile("^\\s*[|\\[(]?\\s*([^:|\\])]{1,8}?)\\s*[:|\\])]\\s*").matcher(s);
        if (m.find()) { region = words(m.group(1)); s = s.substring(m.end()); }
        return new String[] { region, words(s) };
    }
    private static int rank(String name) { String s = fold(name); if (Q4K.matcher(s).find() || SD.matcher(s).find()) return 0; return FHD.matcher(s).find() ? 3 : HD.matcher(s).find() ? 2 : 1; }

    /* the index of the best lower-quality copy of names.get(self), -1 when there is none or it is not certain */
    static int twin(List<String> names, int self) {
        String[] me = split(names.get(self)); if (me[1].isEmpty()) return -1;
        int best = -1, bestScore = 0; String bestRegion = null; boolean unsure = false;
        for (int i = 0; i < names.size(); i++) {
            if (i == self) continue;
            int r = rank(names.get(i)); if (r == 0) continue;
            String[] o = split(names.get(i)); if (!o[1].equals(me[1])) continue;
            boolean same = o[0].equals(me[0]); if (!same && !o[0].isEmpty() && !me[0].isEmpty()) continue;
            int score = (same ? 10 : 0) + r;
            if (score > bestScore) { best = i; bestScore = score; bestRegion = o[0]; unsure = false; }
            else if (score == bestScore && !o[0].equals(bestRegion)) unsure = true;   /* (two countries' copies: never a guess) */
        }
        return unsure ? -1 : best;
    }
}

package ui;

import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Local history/bookmark ranking. One lowercase/host parse per candidate,
 *  one score per candidate, and no shared mutable state. Runs off the SWT
 *  thread in production; pure and deterministic for tests. */
final class OmniboxSuggestions {
    record Item(String title, String url, long time, boolean bookmark) {}
    record Result(String title, String url, boolean bookmark) {}
    private record Ranked(Result result, int score, long time) {}

    private OmniboxSuggestions() {}

    static List<Result> rank(String query, List<Item> items, int limit) {
        if (query == null || query.isBlank() || items == null || items.isEmpty() || limit <= 0)
            return List.of();
        String q = query.trim().toLowerCase(Locale.ROOT);
        Map<String,Ranked> best = new HashMap<>();
        for (Item item : items) {
            if (item == null || item.url() == null) continue;
            String url = item.url().trim();
            if (!(url.startsWith("http://") || url.startsWith("https://"))) continue;
            String title = item.title() == null || item.title().isBlank() ? url : item.title().trim();
            int score = score(q, title.toLowerCase(Locale.ROOT).trim(),
                    url.toLowerCase(Locale.ROOT), item.bookmark());
            if (score <= 0) continue;
            Ranked candidate = new Ranked(new Result(title, url, item.bookmark()), score, item.time());
            Ranked previous = best.get(url);
            if (previous == null || score > previous.score()
                    || (score == previous.score() && item.time() > previous.time())) best.put(url, candidate);
        }
        List<Ranked> ranked = new ArrayList<>(best.values());
        ranked.sort(Comparator.comparingInt(Ranked::score).reversed()
                .thenComparing((Ranked a, Ranked b) -> Long.compare(b.time(), a.time()))
                .thenComparing(r -> r.result().title(), String.CASE_INSENSITIVE_ORDER));
        int count = Math.min(limit, ranked.size());
        List<Result> results = new ArrayList<>(count);
        for (int i = 0; i < count; i++) results.add(ranked.get(i).result());
        return List.copyOf(results);
    }

    private static int score(String q, String title, String url, boolean bookmark) {
        String host = host(url);
        String bareHost = host.startsWith("www.") ? host.substring(4) : host;
        int score = bookmark ? 40 : 0;
        if (bareHost.equals(q)) score += 190;
        else if (bareHost.startsWith(q)) score += 145;
        else if (title.startsWith(q)) score += 120;
        else if (url.startsWith(q)) score += 105;
        else if (host.startsWith(q)) score += 95;
        else if (title.contains(q)) score += 70;
        else if (host.contains(q)) score += 60;
        else if (url.contains(q)) score += 35;
        return score;
    }

    /** Cheap http(s) host extraction; avoids allocating java.net.URI for every
     *  keystroke candidate. Rigel only supplies http(s) history/bookmarks. */
    private static String host(String url) {
        int scheme = url.indexOf("://");
        if (scheme < 0) return "";
        int start = scheme + 3;
        int end = url.length();
        for (int i = start; i < end; i++) {
            char c = url.charAt(i);
            if (c == '/' || c == '?' || c == '#') { end = i; break; }
        }
        int at = url.lastIndexOf('@', end - 1);
        if (at >= start) start = at + 1;
        int colon = url.indexOf(':', start);
        if (colon >= start && colon < end) end = colon;
        return start < end ? url.substring(start, end) : "";
    }
}

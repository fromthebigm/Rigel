package ui;

import java.net.URI;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/** Local history/bookmark ranking for the omnibox. No network, no implicit
 *  navigation: this only orders candidates shown below the editable field. */
final class OmniboxSuggestions {
    record Item(String title, String url, long time, boolean bookmark) {}
    record Result(String title, String url, boolean bookmark) {}

    private OmniboxSuggestions() {}

    static synchronized List<Result> rank(String query, List<Item> items, int limit) {
        if (query == null || query.isBlank() || items == null || items.isEmpty() || limit <= 0)
            return List.of();
        String q = query.trim().toLowerCase(Locale.ROOT);
        Map<String,Item> best = new HashMap<>();
        for (Item item : items) {
            if (item == null || item.url() == null) continue;
            String url = item.url().trim();
            if (!(url.startsWith("http://") || url.startsWith("https://"))) continue;
            int score = score(q, item.title(), url, item.bookmark());
            if (score <= 0) continue;
            Item previous = best.get(url);
            if (previous == null || score > score(q, previous.title(), url, previous.bookmark())
                    || item.time() > previous.time()) best.put(url, item);
        }
        List<Result> results = new ArrayList<>();
        Map<String,Integer> scores = new HashMap<>();
        Map<String,Long> times = new HashMap<>();
        for (Item item : best.values()) {
            String title = item.title() == null || item.title().isBlank() ? item.url() : item.title().trim();
            String url = item.url().trim();
            scores.put(url, score(q, title, url, item.bookmark()));
            times.put(url, item.time());
            results.add(new Result(title, url, item.bookmark()));
        }
        results.sort(Comparator.comparingInt((Result r) -> scores.get(r.url())).reversed()
                .thenComparing((Result a, Result b) -> Long.compare(times.get(a.url), times.get(b.url)))
                .thenComparing(Result::title, String.CASE_INSENSITIVE_ORDER));
        if (results.size() > limit) return List.copyOf(results.subList(0, limit));
        return List.copyOf(results);
    }

    private static int score(String q, String title, String url, boolean bookmark) {
        String t = title == null ? "" : title.toLowerCase(Locale.ROOT).trim();
        String u = url.toLowerCase(Locale.ROOT);
        String host = host(url);
        String bareHost = host.startsWith("www.") ? host.substring(4) : host;
        int score = bookmark ? 40 : 0;
        if (bareHost.equals(q)) score += 190;
        else if (bareHost.startsWith(q)) score += 145;
        else if (t.startsWith(q)) score += 120;
        else if (u.startsWith(q)) score += 105;
        else if (host.startsWith(q)) score += 95;
        else if (t.contains(q)) score += 70;
        else if (host.contains(q)) score += 60;
        else if (u.contains(q)) score += 35;
        return score;
    }

    private static String host(String url) {
        try {
            String host = new URI(url).getHost();
            return host == null ? "" : host.toLowerCase(Locale.ROOT);
        } catch (Exception ignored) { return ""; }
    }
}

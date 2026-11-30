package ui;

import java.util.ArrayList;
import java.util.List;

/** Pure aggregation of the windows that are open at application quit. */
final class SessionRestore {
    record WindowState(List<String> urls, int activeIndex, boolean activeWindow,
                       List<Integer> pinnedIndexes) {}
    record Snapshot(List<String> urls, int activeIndex, List<Integer> pinnedIndexes) {}

    private SessionRestore() {}

    static Snapshot aggregate(List<WindowState> windows) {
        List<String> urls = new ArrayList<>();
        int active = 0;
        List<Integer> pinned = new ArrayList<>();
        if (windows != null) {
            for (WindowState window : windows) {
                if (window == null) continue;
                List<String> own = window.urls() == null ? List.of() : window.urls();
                int base = urls.size();
                if (window.activeWindow()) active = base
                        + Math.max(0, Math.min(window.activeIndex(), Math.max(0, own.size() - 1)));
                if (window.pinnedIndexes() != null) for (int index : window.pinnedIndexes()) {
                    if (index >= 0 && index < own.size()) pinned.add(base + index);
                }
                urls.addAll(own);
            }
        }
        if (urls.isEmpty()) active = 0;
        else active = Math.max(0, Math.min(active, urls.size() - 1));
        return new Snapshot(List.copyOf(urls), active, List.copyOf(pinned));
    }
}

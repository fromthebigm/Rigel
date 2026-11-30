package ui;

import java.util.List;

public final class SessionRestoreTest {
    public static void main(String[] args) {
        SessionRestore.Snapshot two = SessionRestore.aggregate(List.of(
                new SessionRestore.WindowState(List.of("https://a", "https://b"), 1, false, List.of(0)),
                new SessionRestore.WindowState(List.of("https://c", "https://d"), 0, true, List.of(1))));
        require(two.urls().equals(List.of("https://a", "https://b", "https://c", "https://d")),
                "window URLs were not aggregated");
        require(two.activeIndex() == 2, "active second-window tab did not map globally");
        require(two.pinnedIndexes().equals(List.of(0, 3)), "pinned indexes did not map globally");

        SessionRestore.Snapshot first = SessionRestore.aggregate(List.of(
                new SessionRestore.WindowState(List.of("https://a"), 0, true, List.of()),
                new SessionRestore.WindowState(List.of("https://c"), 0, false, List.of())));
        require(first.activeIndex() == 0, "active first-window index wrong");

        SessionRestore.Snapshot empty = SessionRestore.aggregate(List.of());
        require(empty.urls().isEmpty() && empty.activeIndex() == 0, "empty session not normalized");
        System.out.println("Session restore aggregation passed: multi-window order and active index");
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import java.util.List;
import java.util.concurrent.atomic.AtomicReference;

public final class OmniboxInteractionTest {
    public static void main(String[] args) throws Exception {
        modelChecks();
        performanceChecks();
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setSize(680, 190);
        Text address = new Text(shell, SWT.SEARCH | SWT.ICON_SEARCH | SWT.ICON_CANCEL);
        address.setBounds(20, 20, 620, 34);
        AtomicReference<OmniboxPopup.Choice> picked = new AtomicReference<>();
        OmniboxPopup[] popupRef = new OmniboxPopup[1];
        OmniboxPopup popup = new OmniboxPopup(address, choice -> {
            picked.set(choice);
            popupRef[0].hide();
        });
        popupRef[0] = popup;
        try {
            shell.open();
            shell.forceActive();
            address.setFocus();
            address.setText("chat");
            address.setSelection(4);
            pumpUntil(display, address::isFocusControl, 2_000);
            require(address.isFocusControl(), "address field did not gain initial focus");
            List<OmniboxSuggestions.Result> results = OmniboxSuggestions.rank("chat", items(), 8);
            popup.show("chat", "Google", results);
            pump(display, 120);
            require(popup.isVisible(), "popup did not open");
            require(address.isFocusControl(), "suggestion surface stole keyboard focus");
            require(popup.selectedChoice() == null, "mere popup opening made Enter choose history");
            require(popup.rowCountForTesting() == 1 + results.size(), "search row/results missing");

            address.setText("chatgpt");
            address.setSelection(7);
            require(address.getText().equals("chatgpt"), "typing was interrupted");
            popup.show(address.getText(), "Google",
                    OmniboxSuggestions.rank(address.getText(), items(), 8));
            pump(display, 80);
            require(address.isFocusControl(), "typing update stole focus");
            require(address.getCaretPosition() == 7,
                    "caret moved when suggestions updated: " + address.getCaretPosition());
            require(popup.selectedChoice() == null, "typing retained an explicit stale selection");

            popup.moveSelection(1);
            require(popup.selectedChoice() != null && popup.selectedChoice().search(),
                    "first Down should select the literal search action");
            popup.moveSelection(1);
            OmniboxPopup.Choice keyboard = popup.selectedChoice();
            require(keyboard != null && !keyboard.search() && keyboard.url().contains("chat"),
                    "second Down did not select a history result");

            picked.set(null);
            popup.clickRowForTesting(1);
            require(picked.get() != null && !picked.get().search()
                            && picked.get().url().contains("chat"),
                    "mouse row did not dispatch its actual URL");
            require(!popup.isVisible(), "picked popup did not dismiss");

            popup.show("chat", "Google", results);
            popup.clickRowForTesting(0);
            require(picked.get() != null && picked.get().search(),
                    "search row did not dispatch the literal-search action");
            System.out.println("Omnibox interaction passed: focus preserved, typing/caret preserved, "
                    + "literal Enter default, keyboard selection, mouse URL pick, search-row pick");
        } finally {
            popup.dispose();
            shell.dispose();
            display.dispose();
        }
    }

    private static void modelChecks() {
        var ranked = OmniboxSuggestions.rank("chat", items(), 8);
        require(!ranked.isEmpty(), "no chat suggestions ranked");
        require(ranked.stream().anyMatch(r -> r.url().contains("chatgpt.com")),
                "ChatGPT result missing");
        require(ranked.stream().filter(r -> r.url().equals("https://chatgpt.com/")).count() == 1,
                "duplicate URL was not deduped");
        require(ranked.stream().anyMatch(r -> r.bookmark()), "bookmark was not ranked");
        require(OmniboxSuggestions.rank("chat", items(), 1).size() == 1, "limit ignored");
        require(OmniboxSuggestions.rank("chat", items(), 8).stream()
                        .noneMatch(r -> r.url().contains("unrelated.example")),
                "unrelated URL leaked into suggestions");
    }

    private static void performanceChecks() {
        List<OmniboxSuggestions.Item> many = new java.util.ArrayList<>();
        for (int i = 0; i < 4000; i++)
            many.add(new OmniboxSuggestions.Item("Chat result " + i,
                    "https://chat" + i + ".example/conversation/" + i, i, (i % 100) == 0));
        long start = System.nanoTime();
        var ranked = OmniboxSuggestions.rank("chat", many, 6);
        long elapsedMs = (System.nanoTime() - start) / 1_000_000;
        require(ranked.size() == 6, "performance ranking returned wrong count");
        require(elapsedMs < 500, "4000-item ranking too slow: " + elapsedMs + "ms");
        System.out.println("Omnibox ranking performance: 4000 candidates in " + elapsedMs + "ms (off UI thread)");
    }

    private static List<OmniboxSuggestions.Item> items() {
        return List.of(
                new OmniboxSuggestions.Item("Older conversation", "https://chatgpt.com/", 10, false),
                new OmniboxSuggestions.Item("Newer conversation", "https://chatgpt.com/", 20, false),
                new OmniboxSuggestions.Item("ChatGPT bookmark", "https://chatgpt.com/c/123", 30, true),
                new OmniboxSuggestions.Item("Google", "https://www.google.com/", 40, false),
                new OmniboxSuggestions.Item("Nothing", "https://unrelated.example/", 50, false));
    }

    private static void pumpUntil(Display display, java.util.function.BooleanSupplier condition,
                                  long timeoutMs) throws InterruptedException {
        long end = System.nanoTime() + timeoutMs * 1_000_000L;
        while (!condition.getAsBoolean() && System.nanoTime() < end) {
            while (display.readAndDispatch()) {}
            Thread.sleep(5);
        }
    }

    private static void pump(Display display, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < end) {
            while (display.readAndDispatch()) {}
            Thread.sleep(5);
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

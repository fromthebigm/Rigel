package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

public final class TabReorderModelTest {
    public static void main(String[] args) {
        Display display = new Display();
        Shell shell = new Shell(display);
        Composite content = new Composite(shell, SWT.NONE);
        TabManager manager = new TabManager(content, null, new BrowserUI());
        try {
            TabManager.TabData a = tab("A"), b = tab("B"), c = tab("C");
            manager.getTabs().add(a); manager.getTabs().add(b); manager.getTabs().add(c);
            manager.moveTab(a, 3);
            require(order(manager).equals("BCA"), "rightmost drop order wrong: " + order(manager));
            manager.moveTab(a, 0);
            require(order(manager).equals("ABC"), "leftmost drop order wrong: " + order(manager));
            manager.moveTab(c, 1);
            require(order(manager).equals("ACB"), "middle insertion order wrong: " + order(manager));
            manager.moveTab(c, 1); // same effective destination: no corruption/no-op
            require(order(manager).equals("ACB"), "no-op reorder changed order: " + order(manager));
            manager.toggleTabMuted(a);
            require(a.muted, "mute did not set per-tab state");
            manager.toggleTabMuted(a);
            require(!a.muted, "unmute did not clear per-tab state");
            manager.toggleTabPinned(a);
            manager.toggleTabPinned(c);
            require(order(manager).equals("ACB"), "pinned tabs did not move left: " + order(manager));
            require(manager.getPinnedIndexes().equals(java.util.List.of(0, 1)), "pin indexes wrong");
            manager.moveTab(b, 0);
            require(order(manager).equals("ACB"), "ordinary tab entered pinned group: " + order(manager));
            manager.moveTab(c, 0);
            require(order(manager).equals("CAB"), "pinned tab could not move within pinned group: " + order(manager));
            manager.moveTab(c, 3);
            require(order(manager).equals("ACB"), "pinned tab escaped pinned group: " + order(manager));
            manager.toggleTabPinned(c);
            require(manager.getPinnedIndexes().equals(java.util.List.of(0)), "unpin state wrong");
            System.out.println("Tab reorder model passed: left/middle/right/no-op destinations preserve model order");
        } finally {
            manager.shutdown();
            content.dispose(); shell.dispose(); display.dispose();
        }
    }

    private static TabManager.TabData tab(String title) {
        return new TabManager.TabData(null, null, title, "https://" + title + ".example");
    }
    private static String order(TabManager manager) {
        StringBuilder actual = new StringBuilder();
        for (TabManager.TabData tab : manager.getTabs()) actual.append(tab.title);
        return actual.toString();
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

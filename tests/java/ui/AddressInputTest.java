package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

public final class AddressInputTest {
    public static void main(String[] args) {
        Display display = new Display();
        Shell shell = new Shell(display);
        Composite content = new Composite(shell, SWT.NONE);
        TabManager manager = new TabManager(content, null, new BrowserUI());
        try {
            require(manager.resolveAddressInput("about:blank").equals("about:blank"), "about:blank");
            require(manager.resolveAddressInput("file:///tmp/test.html").equals("file:///tmp/test.html"), "file URL");
            require(manager.resolveAddressInput("https://example.com").equals("https://example.com"), "https URL");
            require(manager.resolveAddressInput("example.com").equals("https://example.com"), "host scheme");
            require(manager.resolveAddressInput("localhost:8888").equals("http://localhost:8888"), "local scheme");
            require(manager.resolveAddressInput("chatgpt").startsWith("https://www.google.com/search?q=chatgpt"), "literal search");
            require(manager.resolveAddressInput("javascript://alert(1)").contains("javascript%3A%2F%2Falert%281%29"), "javascript scheme not searched safely");
            require(manager.resolveAddressInput("data://text/html,hello").contains("data%3A%2F%2Ftext%2Fhtml"), "data scheme not searched safely");
            System.out.println("Address input passed: about/file/http(s)/host/search and unsafe-scheme fallback");
        } finally {
            manager.shutdown(); content.dispose(); shell.dispose(); display.dispose();
        }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

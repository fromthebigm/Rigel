package ui.wk;

import com.sun.net.httpserver.HttpServer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import proxy.Blocklist;
import proxy.ProxyServer;
import ui.RigelBrowser;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class CookiePersistenceTest {
    public static void main(String[] args) throws Exception {
        System.setProperty("rigel.browser.backend", "wk");
        HttpServer origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8);
        origin.createContext("/", exchange -> {
            byte[] body = "<!doctype html><title>cookie-roundtrip</title>ok".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        origin.start();
        Path snapshot = Files.createTempFile("rigel-cookie-roundtrip", ".store");
        Files.delete(snapshot);
        ProxyServer proxy = new ProxyServer(new Blocklist(false));
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setLayout(new FillLayout());
        try {
            proxy.start();
            RigelBrowser.configureProxy(proxy.getBrowserProxyPort(), 2 /* PROXY_SOCKS5 */);
            RigelBrowser browser = new RigelBrowser(shell, SWT.NONE);
            shell.open();
            browser.setUrl("http://127.0.0.1:" + origin.getAddress().getPort() + "/");
            pump(display, 700);
            String name = "rigel_test_" + System.nanoTime();
            browser.execute("document.cookie='" + name + "=present; path=/; SameSite=Lax'");
            pump(display, 400);
            require(CookieBridge.saveOnMainForQuit(snapshot.toString(), 3000) == 1,
                    "bounded final cookie flush failed");
            require(Files.isRegularFile(snapshot), "cookie snapshot missing");
            require(CookieBridge.lastWriteChanged(), "first snapshot was not marked changed");
            require(CookieBridge.saveOnMainForQuit(snapshot.toString(), 1000) == 1,
                    "unchanged snapshot save failed");
            require(!CookieBridge.lastWriteChanged(), "unchanged snapshot was rewritten unnecessarily");
            browser.execute("document.cookie='" + name + "=; Max-Age=0; path=/'");
            pump(display, 300);
            int restored = CookieBridge.restore(snapshot.toString());
            require(restored > 0, "snapshot restore replayed zero cookies");
            pump(display, 400);
            final String[] cookies = {""};
            browser.evaluateAsync("return document.cookie;", (value, error) -> cookies[0] = String.valueOf(value));
            pump(display, 300);
            require(cookies[0].contains(name + "=present"), "session cookie did not survive save/delete/restore");
            Path newer = Files.createTempFile("rigel-cookie-newer", ".store");
            Files.writeString(newer, Files.readString(snapshot).replace("present", "latest"));
            require(CookieBridge.restoreMerged(snapshot.toString(), newer.toString()) > 0,
                    "merged snapshot replay failed");
            pump(display, 300);
            browser.evaluateAsync("return document.cookie;", (value, error) -> cookies[0] = String.valueOf(value));
            pump(display, 250);
            require(cookies[0].contains(name + "=latest"),
                    "portable snapshot did not win merged cookie conflict");
            Files.deleteIfExists(newer);
            System.out.println("Cookie persistence passed: bounded flush + session-cookie save/delete/restore round trip");
        } finally {
            shell.dispose(); display.dispose(); proxy.stop(); origin.stop(0);
            Files.deleteIfExists(snapshot);
            Files.deleteIfExists(Path.of(snapshot + ".manifest.json"));
        }
    }
    private static void pump(Display display, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < end) { while (display.readAndDispatch()) {} Thread.sleep(5); }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

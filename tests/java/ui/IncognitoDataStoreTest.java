package ui;

import com.sun.net.httpserver.HttpServer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import proxy.Blocklist;
import proxy.ProxyServer;
import ui.wk.CookieBridge;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;

public final class IncognitoDataStoreTest {
    public static void main(String[] args) throws Exception {
        System.setProperty("rigel.browser.backend", "wk");
        HttpServer origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8);
        origin.createContext("/", exchange -> {
            byte[] body = "<!doctype html><title>incognito</title>ok".getBytes(StandardCharsets.UTF_8);
            exchange.getResponseHeaders().set("Content-Type", "text/html");
            exchange.sendResponseHeaders(200, body.length);
            exchange.getResponseBody().write(body); exchange.close();
        });
        origin.start();
        Path snapshot = Files.createTempFile("rigel-incognito-cookies", ".store");
        Files.delete(snapshot);
        ProxyServer proxy = new ProxyServer(new Blocklist(false));
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setLayout(new FillLayout());
        try {
            proxy.start();
            RigelBrowser.configureProxy(proxy.getBrowserProxyPort(), RigelBrowser.PROXY_SOCKS5);
            RigelBrowser normal = new RigelBrowser(shell, SWT.NONE);
            RigelBrowser.configureIncognito(true);
            RigelBrowser incognito = new RigelBrowser(shell, SWT.NONE);
            RigelBrowser.configureIncognito(false);
            require(!normal.isIncognito(), "normal browser marked incognito");
            require(incognito.isIncognito(), "incognito browser uses persistent store");
            shell.open();
            String url = "http://127.0.0.1:" + origin.getAddress().getPort() + "/";
            normal.setUrl(url); incognito.setUrl(url);
            pump(display, 500);
            String normalName = "normal_" + System.nanoTime();
            String privateName = "private_" + System.nanoTime();
            normal.execute("document.cookie='" + normalName + "=normal; path=/'");
            incognito.execute("document.cookie='" + privateName + "=private; path=/'");
            pump(display, 350);
            final String[] before = {"", ""};
            normal.evaluateAsync("return document.cookie;", (v, e) -> before[0] = String.valueOf(v));
            incognito.evaluateAsync("return document.cookie;", (v, e) -> before[1] = String.valueOf(v));
            pump(display, 250);
            require(before[0].contains(normalName), "normal page cookie was not set before snapshot: " + before[0]);
            require(before[1].contains(privateName), "incognito page cookie was not set before snapshot: " + before[1]);
            require(CookieBridge.saveOnMainForQuit(snapshot.toString(), 1000) == 1,
                    "normal cookie snapshot failed");
            String saved = Files.readString(snapshot);
            require(saved.contains(normalName), "normal cookie missing from persistent snapshot");
            require(!saved.contains(privateName), "incognito cookie leaked into persistent snapshot");

            incognito.dispose();
            RigelBrowser.clearIncognitoDataStore();
            RigelBrowser.configureIncognito(true);
            RigelBrowser next = new RigelBrowser(shell, SWT.NONE);
            RigelBrowser.configureIncognito(false);
            next.setUrl(url);
            pump(display, 450);
            final String[] privateCookies = {""};
            next.evaluateAsync("return document.cookie;", (value, error) -> privateCookies[0] = String.valueOf(value));
            pump(display, 250);
            require(!privateCookies[0].contains(privateName), "incognito cookie survived store teardown");
            final String[] normalCookies = {""};
            normal.evaluateAsync("return document.cookie;", (value, error) -> normalCookies[0] = String.valueOf(value));
            pump(display, 250);
            require(normalCookies[0].contains(normalName), "normal cookie was cleared with incognito store");
            next.dispose();
            RigelBrowser.clearIncognitoDataStore();
            System.out.println("Incognito data-store isolation passed: normal persistence, private non-persistence, clean teardown");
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

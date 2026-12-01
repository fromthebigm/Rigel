package ui;

import com.sun.net.httpserver.HttpServer;
import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import proxy.Blocklist;
import proxy.ProxyServer;

import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.concurrent.CopyOnWriteArrayList;

public final class DownloadResponseTest {
    public static void main(String[] argv) throws Exception {
        System.setProperty("rigel.browser.backend", "wk");
        byte[] payload = "RIGEL_DOWNLOAD_BODY".getBytes(StandardCharsets.UTF_8);
        HttpServer origin = HttpServer.create(new InetSocketAddress(InetAddress.getLoopbackAddress(), 0), 8);
        origin.createContext("/attachment", exchange -> {
            exchange.getResponseHeaders().set("Content-Type", "application/octet-stream");
            exchange.getResponseHeaders().set("Content-Disposition", "attachment; filename=\"hello.txt\"");
            exchange.sendResponseHeaders(200, payload.length);
            exchange.getResponseBody().write(payload); exchange.close();
        });
        origin.start();
        Path downloads = Files.createTempDirectory("rigel-download-response");
        ProxyServer proxy = new ProxyServer(new Blocklist(false));
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setLayout(new FillLayout());
        List<String> events = new CopyOnWriteArrayList<>();
        try {
            proxy.start();
            RigelBrowser.configureProxy(proxy.getBrowserProxyPort(), RigelBrowser.PROXY_SOCKS5);
            RigelBrowser browser = new RigelBrowser(shell, SWT.NONE);
            browser.configureDownloads(downloads.toString(), false);
            browser.addScriptFunction("rigelDownloadEvent", args -> {
                if (args != null && args.length > 0) events.add(args[0].toString());
                return null;
            });
            shell.open();
            browser.setUrl("http://127.0.0.1:" + origin.getAddress().getPort() + "/attachment");
            long deadline = System.nanoTime() + 15_000_000_000L;
            while (!events.contains("finished") && System.nanoTime() < deadline) pump(display, 50);
            require(events.contains("started"), "attachment did not start a native download: " + events);
            require(events.contains("finished"), "attachment did not finish: " + events);
            Path file = downloads.resolve("hello.txt");
            require(Files.isRegularFile(file), "download file missing: " + file);
            require(java.util.Arrays.equals(payload, Files.readAllBytes(file)), "download bytes differ");
            System.out.println("Navigation-response attachment download passed: started/finished + exact file bytes");
        } finally {
            shell.dispose(); display.dispose(); proxy.stop(); origin.stop(0);
            try (var paths = Files.walk(downloads)) {
                for (Path p : paths.sorted(java.util.Comparator.reverseOrder()).toList()) Files.deleteIfExists(p);
            }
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

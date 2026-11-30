package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import proxy.Blocklist;
import proxy.ProxyServer;

/** Anonymous login-page smoke only: no credentials, account cookies, or page
 *  text/cookie values are read or printed. */
public final class TikTokLoginSmoke {
    public static void main(String[] args) throws Exception {
        System.setProperty("rigel.browser.backend", "wk");
        ProxyServer proxy = new ProxyServer(new Blocklist(false));
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setLayout(new FillLayout());
        shell.setSize(1100, 760);
        try {
            proxy.start();
            RigelBrowser.configureProxy(proxy.getBrowserProxyPort(), RigelBrowser.PROXY_SOCKS5);
            RigelBrowser browser = new RigelBrowser(shell, SWT.NONE);
            shell.open();
            browser.setUrl("https://www.tiktok.com/login");
            final String[] state = {""};
            long deadline = System.nanoTime() + 25_000_000_000L;
            while (System.nanoTime() < deadline) {
                browser.evaluateAsync("return document.readyState+'|'+document.title.replace(/[|]/g,' ')+'|'"
                        + "+document.body.innerText.length+'|'+document.querySelectorAll('input').length+'|'"
                        + "+document.querySelectorAll('button,a').length+'|'+document.querySelectorAll('iframe').length"
                        + "+'|'+location.hostname+'|'+(window.__rigelTikTokCompatibility?1:0);",
                        (value, error) -> state[0] = String.valueOf(value));
                pump(display, 700);
                if (state[0].startsWith("complete|") && !state[0].startsWith("complete||")) break;
            }
            String[] p = state[0].split("\\|", -1);
            System.out.println("TikTok anonymous login smoke: state=" + state[0].replace("|", " | "));
            require(p.length >= 8, "no TikTok document response: " + state[0]);
            require(p[0].equals("complete") || p[0].equals("interactive"), "document did not load: " + p[0]);
            require(!p[1].isBlank(), "blank TikTok title");
            require(Integer.parseInt(p[2]) > 50, "empty/blocked document body");
            require(Integer.parseInt(p[3]) + Integer.parseInt(p[4]) + Integer.parseInt(p[5]) > 0,
                    "no login controls or captcha frames rendered");
            require(p[6].endsWith("tiktok.com"), "unexpected login host: " + p[6]);
            require(p[7].equals("1"), "TikTok compatibility script not installed");
            System.out.println("TikTok anonymous login-page smoke passed (no credentials used)");
        } finally {
            shell.dispose(); display.dispose(); proxy.stop();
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

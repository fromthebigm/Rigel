package ui;

import config.Bookmarks;
import config.History;
import config.Settings;
import org.eclipse.swt.widgets.Display;
import proxy.Blocklist;
import proxy.ProxyServer;
import ui.wk.CookieBridge;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/** Owns the one SWT event loop and the resources shared by all browser windows. */
public final class BrowserApplication {
    private final Display display;
    private final Settings settings = new Settings();
    private final Bookmarks bookmarks = new Bookmarks();
    private final History history = new History();
    private final List<BrowserUI> windows = new ArrayList<>();
    private ProxyServer proxyServer;
    private boolean quitting;
    private volatile boolean quitWatchdogArmed;
    private volatile long quitRequestedAt;
    private volatile int quitWatchdogGeneration;
    /** Last time a cookie snapshot was successfully written (main-thread
     *  autosave or clean quit). The TERM-path save must not run when one of
     *  these is fresh — see saveCookiesAtShutdown(). */
    private volatile long lastCookieSnapshotOkAt;
    private static final int COOKIE_AUTOSAVE_MS = 45_000;
    private static final long COOKIE_AUTOSAVE_NANOS = COOKIE_AUTOSAVE_MS * 1_000_000L; // 45s

    /** Cookie snapshots call into WebKit and pump the AppKit runloop; doing
     *  that on the SWT thread stutters the UI for up to 10s when a completion
     *  is slow. Autosaves therefore run on this daemon thread. */
    private static final ExecutorService COOKIE_SAVER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "RigelCookieAutosave");
        t.setDaemon(true);
        return t;
    });

    public BrowserApplication(Display display) {
        this.display = display;
    }

    public void run() {
        run(null);
    }

    /** @param startUrl deep link from the launcher (e.g. a website card); when
     *  present the first window opens this page instead of homepage/session. */
    public void run(String startUrl) {
        installCookieShutdownHook();
        RigelBrowser.configureAv1NormalizationAllSites(
                settings.isAv1NormalizationAllSitesEnabled());
        RigelBrowser.configureContentBlocking(settings.isBlocklistEnabled());
        Blocklist blocklist = new Blocklist(settings.isBlocklistEnabled());
        proxy.SecureDns.setMode(proxy.SecureDns.Mode.fromSetting(settings.getDnsMode()));
        // Domain fronting must be live before any CONNECT is dialed: the
        // list persists in settings but was previously only loaded when the
        // Network settings page was opened — a restart silently ran with
        // fronting off. Load the saved map at startup, before the proxy
        // accepts its first tunnel.
        proxy.DomainFronting.loadFrom(settings.getDomainFronting());
        proxyServer = new ProxyServer(blocklist);
        try {
            proxyServer.start();
            restorePersistedUpstream();
            configureWebRouting();
            // WebKit never gets a clean network-process exit on this host (the
            // JVM leaves the moment the last window closes), so its
            // HTTPStorages jar is never flushed and on-disk cookies freeze.
            // Replay the snapshot of the last session before the first page
            // can navigate; saved again below once all windows are gone.
            restoreCookies();
            if (System.getenv("RIGEL_COOKIE_DEBUG") != null) {
                // Diagnostic: where do replayed cookies stand over time?
                // debugNN = snapshot NN seconds after startup.
                MacWKWebView.saveCookies(Settings.DIR.resolve("cookies.debug00.store"));
                for (int mark : new int[] {4, 10, 14, 20, 28, 40, 60, 75}) {
                    display.timerExec(mark * 1000, () ->
                            MacWKWebView.saveCookies(Settings.DIR.resolve(
                                    "cookies.debug" + mark + ".store")));
                }
            }
            if (startUrl != null) {
                openWindow(true, startUrl, -1, -1, false);
            } else {
                openWindow(true);
            }
            // Harness-only full-process quit smoke. No effect in normal runs.
            String quitAfter = System.getenv("RIGEL_QUIT_AFTER_MS");
            if (quitAfter != null) {
                try {
                    int delay = Math.max(0, Integer.parseInt(quitAfter));
                    display.timerExec(delay, this::quit);
                } catch (NumberFormatException ignored) {}
            }
            scheduleCookieAutosave();
            if (System.getenv("RIGEL_INCOGNITO_SMOKE") != null && !windows.isEmpty()) {
                settings.setRestoreSessionEnabled(true);
                openWindow(false, "https://private.example/", -1, -1, true);
                windows.get(windows.size() - 1).recordHistory("Private", "https://private.example/");
                display.timerExec(500, this::quit);
            }
            if (System.getenv("RIGEL_MULTI_WINDOW_SMOKE") != null && !windows.isEmpty()) {
                settings.setRestoreSessionEnabled(true);
                BrowserUI initial = windows.get(0);
                openWindow(false, "about:blank", -1, -1, false);
                windows.get(windows.size() - 1).toggleActiveTabPinned();
                display.timerExec(500, () -> {
                    if (initial.getShell() != null && !initial.getShell().isDisposed())
                        initial.getShell().dispose();
                    display.timerExec(500, this::quit);
                });
            }
            while (!display.isDisposed() && !windows.isEmpty()) {
                if (!display.readAndDispatch()) display.sleep();
            }
        } finally {
            // Never perform a synchronous WKHTTPCookieStore fetch during
            // teardown: on the SWT thread it waits on a main-queue callback
            // that cannot run until this same thread returns (the old 10 s
            // beachball). The 45 s autosave is the durable snapshot.
            CookieBridge.markShuttingDown();
            if (proxyServer != null) proxyServer.stopImmediately();
            if (quitRequestedAt > 0 && System.getenv("RIGEL_QUIT_AFTER_MS") != null) {
                System.out.println("[Rigel] quit-cleanup-ms="
                        + (System.nanoTime() - quitRequestedAt) / 1_000_000);
            }
        }
    }

    /** Snapshot cookies from a JVM shutdown hook (TERM/kill paths) where the
     * caller is NOT the SWT thread — the bridge handles the cross-thread
     * round-trip to the main runloop itself. */
    private void installCookieShutdownHook() {
        Runtime.getRuntime().addShutdownHook(new Thread(this::saveCookiesAtShutdown, "RigelCookieSave"));
    }

    /** Live refresh on the display timer, so the portable snapshot on disk is
     * never more than 45 s behind the real session — regardless of how the
     * process later dies. */
    private void scheduleCookieAutosave() {
        Runnable tick = new Runnable() {
            public void run() {
                if (display.isDisposed()) return;
                COOKIE_SAVER.execute(BrowserApplication.this::saveCookies);
                display.timerExec(COOKIE_AUTOSAVE_MS, this);
            }
        };
        // First tick soon after launch (the restored state is worth landing on
        // disk immediately), then every 45 s.
        display.timerExec(20_000, tick);
    }

    private void saveCookiesAtShutdown() {
        CookieBridge.markShuttingDown();
        if (lastCookieSnapshotOkAt == 0) return; // no autosave landed yet; avoid a 10s wait at exit
        // The death-time WKHTTPCookieStore fetch races AppKit/WebKit teardown
        // and has been observed silently serving the OLD on-disk view: 161
        // live cookies on the main thread seconds earlier came back from the
        // hook's fetch as the previous snapshot's 4, and the write then
        // clobbered the good file with the stale set. A timer-driven snapshot
        // already on disk beats anything the teardown fetch can see, so when
        // one is fresh, keep it and skip the fetch entirely. Only young
        // sessions (no autosave yet) still take the live fetch — that path is
        // what the r7 harness exercised all along.
        if (System.nanoTime() - lastCookieSnapshotOkAt < COOKIE_AUTOSAVE_NANOS * 3 / 2) {
            return;  // autosave is fresh; the teardown fetch is untrustworthy
        }
        saveCookies();
    }

    /** Last chance to preserve a login created after the latest autosave.
     *  Runs before the window's WK children are disposed and is hard-capped. */
    /** Capture every open window, not only the initial restore window. */
    private void saveAggregateSession() {
        try {
            if (!settings.isRestoreSessionEnabled()) { settings.clearSession(); return; }
            java.util.List<SessionRestore.WindowState> states = new java.util.ArrayList<>();
            org.eclipse.swt.widgets.Shell activeShell = display.getActiveShell();
            boolean anyActive = false;
            for (BrowserUI window : windows) {
                if (window.isPrivateWindow()) continue;
                boolean active = window.getShell() == activeShell;
                anyActive |= active;
                states.add(new SessionRestore.WindowState(window.sessionUrls(),
                        window.sessionActiveIndex(), active, window.sessionPinnedIndexes()));
            }
            if (!anyActive && !states.isEmpty()) {
                SessionRestore.WindowState first = states.get(0);
                states.set(0, new SessionRestore.WindowState(first.urls(), first.activeIndex(), true,
                        first.pinnedIndexes()));
            }
            SessionRestore.Snapshot snapshot = SessionRestore.aggregate(states);
            settings.setSession(snapshot.urls(), snapshot.activeIndex(), snapshot.pinnedIndexes());
        } catch (Throwable failure) {
            System.err.println("[Rigel] Multi-window session save failed: " + failure.getMessage());
        }
    }

    private void flushCookiesBeforeWindowClose() {
        if (lastCookieSnapshotOkAt != 0
                && System.nanoTime() - lastCookieSnapshotOkAt < 2_000_000_000L) return;
        try {
            if (MacWKWebView.saveCookiesOnMainForQuit(cookieSnapshot(), 350)) {
                lastCookieSnapshotOkAt = System.nanoTime();
                if (CookieBridge.lastWriteChanged()) mirrorCookieSnapshot();
            }
        } catch (Throwable failure) {
            System.err.println("[Rigel] Final cookie flush failed: " + failure.getMessage());
        }
    }

    private void saveCookies() {
        try {
            if (MacWKWebView.saveCookies(cookieSnapshot())) {
                lastCookieSnapshotOkAt = System.nanoTime();
                if (CookieBridge.lastWriteChanged()) mirrorCookieSnapshot();
            } else {
                System.err.println("[Rigel] Cookie snapshot failed");
            }
        } catch (Throwable failure) {
            System.err.println("[Rigel] Cookie snapshot failed: " + failure.getMessage());
        }
    }

    private void restoreCookies() {
        try {
            // First disarm WebKit's ITP storage sweep: it deletes replayed
            // cookies within seconds (no interaction records in a fresh
            // store), which is exactly the "logins don't save" trap.
            MacWKWebView.disableStorageSweeps();
            // Sign-ins that live OUTSIDE the portable folder (older identity
            // jars in the real home) are additive and replay first; the
            // portable snapshot goes last so current state wins any overlap.
            java.nio.file.Path imported = CookieImport.syncIn(Settings.DIR);
            // Merge import + portable snapshot before native writes so shared
            // cookies are replayed once, with portable state winning conflicts.
            int restored = MacWKWebView.restoreCookiesMerged(imported, cookieSnapshot());
            if (restored == 0 && java.nio.file.Files.isRegularFile(cookieSnapshotFallback())) {
                restored = MacWKWebView.restoreCookies(cookieSnapshotFallback());
                System.err.println("[Rigel] Sign-ins restored from the Support fallback snapshot");
            }
            System.err.println("[Rigel] Replay snapshot -> " + restored);
        } catch (Throwable failure) {
            System.err.println("[Rigel] Cookie restore failed: " + failure.getMessage());
        }
    }

    /** Belt-and-suspenders copy outside portable-data (same philosophy as
     * run.sh's Support/cookie-jar backup): survives a wiped profile, and the
     * restore path above falls back to it transparently. */
    private void mirrorCookieSnapshot() {
        try {
            java.nio.file.Path fallback = cookieSnapshotFallback();
            java.nio.file.Files.createDirectories(fallback.getParent());
            java.nio.file.Files.copy(cookieSnapshot(), fallback,
                    java.nio.file.StandardCopyOption.REPLACE_EXISTING);
        } catch (Throwable failure) {
            System.err.println("[Rigel] Cookie fallback copy failed: " + failure.getMessage());
        }
    }

    private java.nio.file.Path cookieSnapshot() {
        return Settings.DIR.resolve("cookies.store");
    }

    private java.nio.file.Path cookieSnapshotFallback() {
        return Settings.ROOT.resolve("Support").resolve("cookies.store");
    }

    private void restorePersistedUpstream() {
        String host = settings.getUpstreamHost().trim();
        if (host.isEmpty()) {
            if (!settings.getUpstreamHost().isEmpty()) settings.clearUpstream();
            return;
        }
        int port = settings.getUpstreamPort();
        if (port < 1 || port > 65535) {
            System.err.println("[Rigel] Ignoring invalid saved upstream proxy; using DIRECT");
            settings.clearUpstream();
            return;
        }
        try {
            proxyServer.setUpstream(
                    ProxyServer.UpstreamType.fromSetting(settings.getUpstreamType()),
                    host, port,
                    settings.getUpstreamUser(), settings.getUpstreamPass());
            if (!proxyServer.probeUpstream(600)) {
                System.err.println("[Rigel] Saved upstream " + host + ":" + port
                        + " is unreachable; falling back to DIRECT");
                proxyServer.clearUpstream();
                settings.clearUpstream();
            }
        } catch (IllegalArgumentException invalid) {
            System.err.println("[Rigel] Ignoring invalid saved upstream proxy; using DIRECT: "
                    + invalid.getMessage());
            proxyServer.clearUpstream();
            settings.clearUpstream();
        }
    }

    private void configureWebRouting() {
        // WebKit uses Rigel's loopback SOCKS5 ingress. TCP CONNECT requests are
        // forwarded through LittleProxy so the blocklist and upstream routing
        // stay unchanged; UDP ASSOCIATE is handled by the SOCKS5 relay.
        RigelBrowser.configureProxy(
                proxyServer.getBrowserProxyPort(), RigelBrowser.PROXY_SOCKS5);
    }

    private void openWindow(boolean restoreSession) {
        openWindow(restoreSession, null, -1, -1, false);
    }

    private void openWindow(boolean restoreSession, String initialUrl, int x, int y, boolean incognito) {
        if (quitting || display.isDisposed()) return;
        BrowserUI window = new BrowserUI();
        windows.add(window);
        // A tear-off can transiently close the only old window. Its watchdog
        // must not kill the replacement window a few seconds later.
        quitWatchdogGeneration++;
        quitWatchdogArmed = false;
        quitRequestedAt = 0;
        try {
            String shotPath = System.getProperty("rigel.shot.path");
            if (shotPath != null && !shotPath.isBlank()) {
                final BrowserUI shotWindow = window;
                display.timerExec(2500, () -> {
                    boolean ok = ui.SelfCapture.capture(shotWindow.getShell(), shotPath);
                    System.out.println("shot: " + (ok ? "wrote " + shotPath : "FAILED"));
                });
            }
            window.open(display, settings, bookmarks, history, proxyServer,
                    // Deliberately synchronous: a tear-off must add the new
                    // window to this list before the old (possibly now empty)
                    // window finishes closing, or the run loop could see an
                    // empty window list and quit mid-drag.
                    (url, px, py, privateWindow) -> openWindow(false, url, px, py, privateWindow),
                    this::quit,
                    () -> {
                        flushCookiesBeforeWindowClose();
                        if (quitting) window.suppressSessionSaveOnClose();
                    },
                    () -> {
                        windows.remove(window);
                        if (incognito && windows.stream().noneMatch(BrowserUI::isPrivateWindow))
                            RigelBrowser.clearIncognitoDataStore();
                        if (windows.isEmpty()) armQuitWatchdog();
                    },
                    this::broadcastSharedSettings,
                    restoreSession,
                    initialUrl, x, y, incognito);
        } catch (Throwable failure) {
            windows.remove(window);
            // The shell may already exist even when open() blew up partway
            // (e.g. WKWebView unavailable); always release it.
            org.eclipse.swt.widgets.Shell created = window.getShell();
            if (created != null && !created.isDisposed()) created.dispose();
            throw failure;
        }
    }

    private void broadcastSharedSettings() {
        if (display.isDisposed()) return;
        for (BrowserUI window : List.copyOf(windows)) {
            window.applySharedSettings();
        }
    }

    private void quit() {
        if (quitting) return;
        quitting = true;
        saveAggregateSession();
        armQuitWatchdog();
        for (BrowserUI window : List.copyOf(windows)) {
            try {
                if (window.getShell() != null && !window.getShell().isDisposed())
                    window.getShell().dispose();
            } catch (Throwable failure) {
                System.err.println("[Rigel] Window close failed: " + failure.getMessage());
            }
        }
        // Do not dispose Display here: quit() may be running inside an SWT
        // timer callback, and Display.dispose() nulls the timer array being
        // iterated. Disposed windows empty `windows`, ending the run loop;
        // RigelApp's outer finally disposes Display safely afterwards.
    }

    private void armQuitWatchdog() {
        if (quitWatchdogArmed) return;
        if (!quitting && !windows.isEmpty()) return;
        quitWatchdogArmed = true;
        quitRequestedAt = System.nanoTime();
        final int generation = ++quitWatchdogGeneration;
        // Last-resort only: normal disposal returns long before this daemon
        // fires. If an AppKit/WebKit teardown hangs, do not leave a zombie
        // java process that keeps playing audio after the last window closes.
        Thread watchdog = new Thread(() -> {
            try { Thread.sleep(4_000); } catch (InterruptedException ignored) { return; }
            if (generation != quitWatchdogGeneration || (!quitting && !windows.isEmpty())) return;
            System.err.println("[Rigel] Quit watchdog: native teardown did not return; forcing exit");
            Runtime.getRuntime().halt(0);
        }, "RigelQuitWatchdog");
        watchdog.setDaemon(true);
        watchdog.start();
    }
}

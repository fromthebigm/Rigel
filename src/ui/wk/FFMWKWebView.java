package ui.wk;

import ui.objc.ObjC;
import ui.MacWindowCaptureProtection;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Pure-Java WKWebView host. Replaces native/RigelWKWebView.m / JNA bridge:
 * the Objective-C runtime, WebKit, AppKit and CoreGraphics are called directly
 * through JDK FFM. No custom dylib is shipped or loaded.
 *
 * Java remains the process; WKWebView content/Networking daemons are system
 * spawned, exactly as before.
 */
public final class FFMWKWebView {

    public interface Events {
        void event(long token, int type, String v1, String v2);
        void script(long token, String name, String payload);
        boolean policy(long token, String url);
        void evaluated(long token, String value, String error);
    }

    private static final AtomicLong NEXT_HANDLE = new AtomicLong(1);
    private static final Map<Long, WebView> HANDLES = new ConcurrentHashMap<>();
    private static final Map<Long, WebView> POPUPS = new ConcurrentHashMap<>();
    private static final Map<Long, java.util.ArrayDeque<Long>> TERMINATIONS = new ConcurrentHashMap<>();
    private static volatile boolean delegatesInstalled;
    private static volatile long proxyPort = 8888;
    private static volatile int proxyMode = 0;
    private static volatile String proxyHost;
    private static volatile boolean proxyConfigured;
    private static final java.util.concurrent.atomic.AtomicBoolean INCOGNITO_MODE =
            new java.util.concurrent.atomic.AtomicBoolean();
    private static volatile MemorySegment incognitoStore;

    private FFMWKWebView() {}

    // ── small Objective-C object wrapper ────────────────────────────────

    private static final class WebView {
        long token;
        MemorySegment controller, view, configuration, contentController;
        MemorySegment parent;
        MemorySegment window;
        boolean popup;
        boolean incognito;
        Events events;
        volatile boolean destroyed;
        volatile int normalizeAv1, contentBlocking;
        String downloadDirectory = System.getProperty("user.home") + "/Downloads";
        boolean askBeforeDownload;
        /** Destination path chosen in downloadDecideDestination, used by
         *  downloadPayload so the "destination" event carries the real path
         *  (deduped against existing files). */
        final Map<String, String> destTargets = new ConcurrentHashMap<>();
        /** Shared WKWebsiteDataStore backing this view (owned by us). */
        MemorySegment dataStore;
        final Map<String, MemorySegment> downloads = new ConcurrentHashMap<>();
        final java.util.concurrent.atomic.AtomicInteger downloadSeq = new java.util.concurrent.atomic.AtomicInteger();
        final java.util.concurrent.atomic.AtomicInteger contentRuleGeneration = new java.util.concurrent.atomic.AtomicInteger();
    }

    private static final class DelegateRegistry {
        static final Map<Long, WebView> BY_CONTROLLER = new ConcurrentHashMap<>();
    }

    // ─────────────────────────────────────────────────────────────────────

    public static int supported() {
        try {
            return ObjC.cls("WKWebView") != null ? 1 : 0;
        } catch (Throwable t) {
            return 0;
        }
    }

    public static int testSimulateContentProcessTermination(long handle) {
        if (System.getenv("RIGEL_WK_LIFECYCLE_TEST") == null) return 0;
        try {
            WebView w = get(handle);
            ObjC.callVoid(w.controller, "webViewWebContentProcessDidTerminate:", w.view);
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public static void configureIncognito(boolean enabled) { INCOGNITO_MODE.set(enabled); }
    public static boolean INCOGNITO_MODE_FOR_BROWSER() { return INCOGNITO_MODE.get(); }

    private static synchronized MemorySegment incognitoDataStore() {
        if (incognitoStore == null) {
            try {
                incognitoStore = (MemorySegment) ObjC.sendAddress(0).invoke(
                        ObjC.cls("WKWebsiteDataStore"), ObjC.sel("nonPersistentDataStore"));
                ObjC.callVoid(incognitoStore, "retain");
            } catch (Throwable failure) { throw new RuntimeException(failure); }
        }
        return incognitoStore;
    }

    /** Close the last incognito window only after its views are destroyed. */
    public static synchronized void clearIncognitoStore() {
        for (WebView view : HANDLES.values()) if (view.incognito && !view.destroyed) return;
        for (java.util.Iterator<PermissionRequest> it = PERMISSION_QUEUE.iterator(); it.hasNext();) {
            PermissionRequest request = it.next();
            if (request.incognito()) {
                invokeBlock(request.block(), 0L);
                releaseBlock(request.block());
                it.remove();
            }
        }
        INCOGNITO_DECISIONS.clear();
        for (WebView popup : POPUPS.values().toArray(new WebView[0])) {
            if (popup.incognito && !popup.destroyed) {
                deferDestroyPopup(popup);
                org.eclipse.swt.widgets.Display.getDefault().asyncExec(
                        FFMWKWebView::clearIncognitoStore);
                return;
            }
        }
        if (incognitoStore != null) {
            releaseOwned(incognitoStore);
            incognitoStore = null;
        }
    }

    public static void setProxyPort(int port) { proxyPort = port; proxyConfigured = true; }
    public static void setProxy(int port, int mode) { setProxyForAllViews(proxyHost, port, mode); }
    public static void setProxyHost(String host) { proxyHost = host; }

    /** Pushes a new proxy config onto every live view's WKWebsiteDataStore
     *  (live-update on Settings change; parity with rigel_wk_set_proxy) and
     *  refreshes the statics used when creating new views. */
    public static void setProxyForAllViews(String host, int port, int mode) {
        proxyHost = host;
        proxyPort = port;
        proxyMode = mode;
        proxyConfigured = port > 0;
        for (WebView w : HANDLES.values())
            try {
                if (w.dataStore != null && w.dataStore.address() != 0)
                    configureProxy(w.dataStore, port, mode);
            } catch (Throwable ignored) {}
    }

    public static long create(long parentView, long token, int port, int mode,
                              int flags, long unusedSessionId, Events events) {
        if (supported() == 0 || parentView == 0) return 0;
        installDelegates();
        WebView w = new WebView();
        w.token = token;
        w.events = events;
        w.parent = MemorySegment.ofAddress(parentView);
        w.normalizeAv1 = (flags & 1) != 0 ? 1 : 0;
        w.contentBlocking = (flags & 2) != 0 ? 1 : 0;
        w.incognito = INCOGNITO_MODE.get();
        if (!proxyConfigured) { proxyPort = port; proxyMode = mode; }
        int effectivePort = (int) proxyPort;
        int effectiveMode = proxyMode;

        try {
            // Controller (delegate object) — dynamic subclass of NSObject with
            // all WK delegate methods implemented in Java.
            w.controller = ObjC.allocInit(delegateClass());
            DelegateRegistry.BY_CONTROLLER.put(w.controller.address(), w);

            w.configuration = ObjC.allocInit(ObjC.cls("WKWebViewConfiguration"));
            MemorySegment dataStore = w.incognito ? incognitoDataStore()
                    : (MemorySegment) ObjC.sendAddress(0).invoke(
                            ObjC.cls("WKWebsiteDataStore"), ObjC.sel("defaultDataStore"));
            ObjC.callVoid(w.configuration, "setWebsiteDataStore:", dataStore);
            w.dataStore = dataStore;
            configureProxy(dataStore, effectivePort, effectiveMode);

            // Safari-ish user agent + shared process pool (native parity:
            // SafariApplicationName() / SharedProcessPool()).
            String uaName = safariApplicationName();
            ObjC.callVoid(w.configuration, "setApplicationNameForUserAgent:", ObjC.nsString(uaName));
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] userAgent=" + uaName);
            ObjC.callVoid(w.configuration, "setProcessPool:", sharedProcessPool());
            ObjC.callVoidBool(w.configuration, "setSuppressesIncrementalRendering:", false);
            ObjC.callVoidBool(w.configuration, "setAllowsAirPlayForMediaPlayback:", true);
            if (ObjC.callBool(w.configuration, "respondsToSelector:",
                    ObjC.sel("setLimitsNavigationsToAppBoundDomains:")))
                ObjC.callVoidBool(w.configuration, "setLimitsNavigationsToAppBoundDomains:", false);
            if (ObjC.callBool(w.configuration, "respondsToSelector:",
                    ObjC.sel("setMediaTypesRequiringUserActionForPlayback:")))
                ObjC.callVoidInt(w.configuration, "setMediaTypesRequiringUserActionForPlayback:", 0);
            if (ObjC.callBool(w.view != null ? w.view : w.configuration, "respondsToSelector:",
                    ObjC.sel("setInspectable:"))) { /* applied after view creation below */ }

            MemorySegment ua = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("WKPreferences"), ObjC.sel("new"));
            ObjC.callVoidBool(ua, "setJavaScriptCanOpenWindowsAutomatically:", true);
            enablePopoverAttribute(ua);
            if (ObjC.callBool(ua, "respondsToSelector:", ObjC.sel("setElementFullscreenEnabled:")))
                ObjC.callVoidBool(ua, "setElementFullscreenEnabled:", true);
            if (ObjC.callBool(ua, "respondsToSelector:", ObjC.sel("setSiteSpecificQuirksModeEnabled:")))
                ObjC.callVoidBool(ua, "setSiteSpecificQuirksModeEnabled:", true);
            if (ObjC.callBool(ua, "respondsToSelector:", ObjC.sel("setTextInteractionEnabled:")))
                ObjC.callVoidBool(ua, "setTextInteractionEnabled:", true);
            tryDisablePasteButtonOnNativeView(ua.address());
            ObjC.callVoid(w.configuration, "setPreferences:", ua);
            // WKPreferences was created with +new; the configuration retains it.
            ObjC.callVoid(ua, "release");

            w.contentController = ObjC.allocInit(ObjC.cls("WKUserContentController"));
            ObjC.callVoid(w.configuration, "setUserContentController:", w.contentController);
            for (String name : handlerNames()) {
                ObjC.callVoid(w.contentController, "addScriptMessageHandler:name:", w.controller,
                        ObjC.nsString(name));
            }
            installUserScripts(w);
            if (w.contentBlocking != 0) configureContentBlocking(w, true);

            MemorySegment bounds = ObjC.rect(ObjC.GLOBAL, 0, 0, 1, 1);
            MemorySegment viewAlloc = (MemorySegment) ObjC.sendAddress(0).invoke(
                    webViewClass(), ObjC.sel("alloc"));
            MethodHandle initView = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ObjC.CGRect, ValueLayout.ADDRESS));
            w.view = (MemorySegment) initView.invoke(
                    viewAlloc, ObjC.sel("initWithFrame:configuration:"), bounds, w.configuration);
            tryDisablePasteButtonOnNativeView(w.view.address());
            if (ObjC.callBool(w.view, "respondsToSelector:", ObjC.sel("setInspectable:")))
                ObjC.callVoidBool(w.view, "setInspectable:", true);
            ObjC.callVoid(w.view, "setNavigationDelegate:", w.controller);
            ObjC.callVoid(w.view, "setUIDelegate:", w.controller);
            ObjC.callVoidInt(w.view, "setAutoresizingMask:", 18); // width|height sizable
            ObjC.callVoidBool(w.view, "setAllowsBackForwardNavigationGestures:", true);
            ObjC.callVoidBool(w.view, "setAllowsMagnification:", true);
            ObjC.callVoid(w.parent, "addSubview:", w.view);
            if (ObjC.callBool(w.view, "respondsToSelector:", ObjC.sel("resetCursorRects")))
                ObjC.callVoid(w.view, "resetCursorRects");
            if (System.getProperty("rigel.ffm.diag") != null) {
                System.out.println("[ffm] script handler responds="
                    + ObjC.callBool(w.controller, "respondsToSelector:",
                        ObjC.sel("userContentController:didReceiveScriptMessage:")));
                System.out.println("[ffm] delegate test call");
                ObjC.callVoid(w.controller, "webView:didFinishNavigation:", w.view, MemorySegment.NULL);
            }

            long handle = NEXT_HANDLE.getAndIncrement();
            HANDLES.put(handle, w);
            if (System.getProperty("rigel.ffm.selftest") != null) {
                loadUrl(handle, "data:text/html,<h1>Rigel FFM OK</h1>");
            }
            return handle;
        } catch (Throwable t) {
            tearDown(w);
            throw new RuntimeException("WKWebView create failed", t);
        }
    }

    private static WebView get(long handle) {
        WebView w = HANDLES.get(handle);
        if (w == null || w.destroyed) throw new IllegalStateException("WKWebView handle closed");
        return w;
    }

    public static void destroy(long handle) {
        WebView w = HANDLES.remove(handle);
        if (w != null) tearDown(w);
    }

    /** Idempotent native teardown. Every alloc/init/new owned by this class is
     *  released, delegates/script handlers are detached first so WebKit cannot
     *  call back into a half-destroyed Java view, and downloads are cancelled.
     *  Background media in other live tabs is intentionally unaffected. */
    private static void tearDown(WebView w) {
        if (w == null || w.destroyed) return;
        w.destroyed = true;
        if (w.controller != null && w.controller.address() != 0)
            DelegateRegistry.BY_CONTROLLER.remove(w.controller.address());
        try {
            if (w.view != null && w.view.address() != 0) {
                TERMINATIONS.remove(w.view.address());
                ObjC.callVoid(w.view, "stopLoading");
                ObjC.callVoid(w.view, "setNavigationDelegate:", MemorySegment.NULL);
                ObjC.callVoid(w.view, "setUIDelegate:", MemorySegment.NULL);
            }
            if (w.contentController != null && w.contentController.address() != 0) {
                for (String name : handlerNames())
                    ObjC.callVoid(w.contentController, "removeScriptMessageHandlerForName:",
                            ObjC.nsString(name));
                ObjC.callVoid(w.contentController, "removeAllUserScripts");
            }
            for (MemorySegment download : w.downloads.values()) {
                try {
                    ObjC.callVoid(download, "setDelegate:", MemorySegment.NULL);
                    ObjC.callVoid(download, "cancel");
                } catch (Throwable ignored) {}
            }
            w.downloads.clear();
            w.destTargets.clear();
            if (w.view != null && w.view.address() != 0)
                ObjC.callVoid(w.view, "removeFromSuperview");
        } catch (Throwable ignored) {
        } finally {
            // alloc/init ownership: removeFromSuperview drops the parent's
            // retain, but not our own +1 from initWithFrame:configuration:.
            releaseOwned(w.view);
            releaseOwned(w.contentController);
            releaseOwned(w.configuration);
            releaseOwned(w.controller);
            w.events = null;
        }
    }

    private static void releaseOwned(MemorySegment object) {
        if (object == null || object.address() == 0) return;
        try { ObjC.callVoid(object, "release"); } catch (Throwable ignored) {}
    }

    // ── navigation ──────────────────────────────────────────────────────

    public static int loadUrl(long handle, String url) {
        try {
            MemorySegment nsUrl = (MemorySegment) ObjC.sendAddress(1).invoke(ObjC.cls("NSURL"),
                    ObjC.sel("URLWithString:"), ObjC.nsString(url));
            if (nsUrl == null || nsUrl.address() == 0) return 0;
            MemorySegment request = (MemorySegment) ObjC.sendAddress(1).invoke(ObjC.cls("NSURLRequest"),
                    ObjC.sel("requestWithURL:"), nsUrl);
            ObjC.callVoid(get(handle).view, "loadRequest:", request);
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public static int loadHtml(long handle, String html) {
        try {
            ObjC.callVoid(get(handle).view, "loadHTMLString:baseURL:", ObjC.nsString(html),
                    ObjC.sendAddress(1).invoke(ObjC.cls("NSURL"), ObjC.sel("URLWithString:"), ObjC.nsString("")));
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public static void back(long handle) { ObjC.callVoid(get(handle).view, "goBack"); }
    public static void forward(long handle) { ObjC.callVoid(get(handle).view, "goForward"); }
    public static void reload(long handle) { ObjC.callVoid(get(handle).view, "reload"); }
    public static void reloadFromOrigin(long handle) {
        ObjC.callVoid(get(handle).view, "reloadFromOrigin");
    }
    public static void stop(long handle) { ObjC.callVoid(get(handle).view, "stopLoading"); }
    public static int canBack(long handle) { return ObjC.callBool(get(handle).view, "canGoBack") ? 1 : 0; }
    public static int canForward(long handle) { return ObjC.callBool(get(handle).view, "canGoForward") ? 1 : 0; }

    public static void setFrame(long handle, double x, double y, double w, double h) {
        try (Arena scope = Arena.ofConfined()) {
            MethodHandle setFrame = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ObjC.CGRect));
            setFrame.invoke(get(handle).view, ObjC.sel("setFrame:"),
                    ObjC.rect(scope, x, y, w, h));
        } catch (Throwable ignored) {}
        try {
            MemorySegment view = get(handle).view;
            if (ObjC.callBool(view, "respondsToSelector:", ObjC.sel("resetCursorRects")))
                ObjC.callVoid(view, "resetCursorRects");
        } catch (Throwable ignored) {}
    }

    public static void setTransparent(long handle, int transparent) {
        // WKWebView is opaque by default; transparency is handled by SWT's
        // NO_BACKGROUND host. Keep this as a no-op for parity.
    }

    public static int setPageZoom(long handle, double zoom) {
        try {
            MemorySegment view = get(handle).view;
            if (!ObjC.callBool(view, "respondsToSelector:", ObjC.sel("setPageZoom:"))) return 0;
            MethodHandle set = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE));
            set.invoke(view, ObjC.sel("setPageZoom:"), zoom);
            return 1;
        } catch (Throwable t) { return 0; }
    }

    /** Mute only this page. Other tabs and their background audio are untouched. */
    public static int setMuted(long handle, boolean muted) {
        try {
            WebView w = get(handle);
            if (ObjC.callBool(w.view, "respondsToSelector:", ObjC.sel("setPageMuted:"))) {
                ObjC.callVoidBool(w.view, "setPageMuted:", muted);
                return 1;
            }
            execute(handle, "try{document.querySelectorAll('video,audio').forEach(function(m){m.muted="
                    + muted + ";});}catch(e){}");
            return 1;
        } catch (Throwable ignored) { return 0; }
    }

    public static void focus(long handle) {
        MemorySegment w = get(handle).view;
        // The old code discarded the NSWindow and asked the view to become
        // first responder, which does not reliably change the key window's
        // responder chain. Native edit shortcuts then missed WKWebView.
        MemorySegment window = ObjC.call0(w, "window");
        if (window != null && window.address() != 0)
            ObjC.callVoid(window, "makeFirstResponder:", w);
        else
            ObjC.callVoid(w, "becomeFirstResponder");
        if (ObjC.callBool(w, "respondsToSelector:", ObjC.sel("resetCursorRects")))
            ObjC.callVoid(w, "resetCursorRects");
    }

    /** Best-effort: ask AppKit/WebKit to hide the macOS "Paste / ⌘V" pill on a
     *  native view if this macOS exposes a selector for it. Every call is
     *  guarded by respondsToSelector:, so an unknown selector is a no-op and
     *  can never ObjC-abort the JVM. */
    public static void tryDisablePasteButtonOnNativeView(long nsViewId) {
        if (nsViewId == 0) return;
        String[] sels = {
            "_setShowsPasteButton:", "setShowsPasteButton:",
            "_setPasteButtonEnabled:", "setPasteButtonEnabled:",
            "_setAllowsPasteButton:", "setAllowsPasteButton:"
        };
        try {
            MemorySegment target = MemorySegment.ofAddress(nsViewId);
            for (String sel : sels) {
                if (ObjC.callBool(target, "respondsToSelector:", ObjC.sel(sel)))
                    ObjC.callVoidBool(target, sel, false);
            }
        } catch (Throwable ignored) {}
    }

    /** Best-effort paste-pill suppression for an SWT control: reflect the
     *  cocoa NSView id out of SWT's Control.view and guard-call the same
     *  private/public selectors as tryDisablePasteButtonOnNativeView. */
    private static long swtNativeViewId(org.eclipse.swt.widgets.Control c) {
        if (c == null || c.isDisposed()) return 0;
        try {
            java.lang.reflect.Field vf = org.eclipse.swt.widgets.Control.class.getDeclaredField("view");
            vf.setAccessible(true);
            Object view = vf.get(c);
            if (view == null) return 0;
            return view.getClass().getField("id").getLong(view);
        } catch (Throwable ignored) { return 0; }
    }

    public static void disablePasteButtonOnSwtControl(org.eclipse.swt.widgets.Control c) {
        tryDisablePasteButtonOnNativeView(swtNativeViewId(c));
    }

    /** NSSearchField recents are what made the omnibox "autofill" old history;
     *  clear the autosave name and cap recents at 0 when the OS allows it. */
    public static void disableSearchRecentsOnSwtControl(org.eclipse.swt.widgets.Control c) {
        long id = swtNativeViewId(c);
        if (id == 0) return;
        try {
            MemorySegment t = MemorySegment.ofAddress(id);
            String[] nullSels = {"setRecentsAutosaveName:", "setRecentSearches:"};
            for (String sel : nullSels) {
                if (ObjC.callBool(t, "respondsToSelector:", ObjC.sel(sel)))
                    ObjC.callVoid(t, sel, MemorySegment.NULL);
            }
            if (ObjC.callBool(t, "respondsToSelector:", ObjC.sel("setMaximumRecents:")))
                ObjC.callVoidInt(t, "setMaximumRecents:", 0);
        } catch (Throwable ignored) {}
    }

    /** Native-first edit action, guarded before every selector call. */
    public static int nativeEditAction(long handle, int action) {
        String[] names = {"undo:", "redo:", "cut:", "copy:", "paste:", "selectAll:", "delete:"};
        if (action < 0 || action >= names.length) return 0;
        try {
            MemorySegment view = get(handle).view;
            if (!ObjC.callBool(view, "respondsToSelector:", ObjC.sel(names[action]))) return 0;
            ObjC.callVoid(view, names[action]);
            return 1;
        } catch (Throwable ignored) { return 0; }
    }

    /** Test-only current native cursor name; no page/cookie content exposed. */
    public static String cursorForTesting() {
        if (System.getenv("RIGEL_WK_LIFECYCLE_TEST") == null) return "";
        try {
            MemorySegment current = ObjC.call0(ObjC.cls("NSCursor"), "currentCursor");
            if (ObjC.callBool(current, "isEqual:", ObjC.call0(ObjC.cls("NSCursor"), "IBeamCursor"))) return "ibeam";
            if (ObjC.callBool(current, "isEqual:", ObjC.call0(ObjC.cls("NSCursor"), "pointingHandCursor"))) return "hand";
            if (ObjC.callBool(current, "isEqual:", ObjC.call0(ObjC.cls("NSCursor"), "arrowCursor"))) return "arrow";
        } catch (Throwable ignored) {}
        return "other";
    }

    public static int editAction(long handle, int action) {
        // Never send NSResponder edit selectors to WKWebView from a bare java
        // process: an unimplemented selector raises an ObjC NSException that
        // aborts the whole JVM (no hs_err). Drive editing through JS instead,
        // which is safe for contenteditable fields and no-ops elsewhere.
        String[] cmds = {"undo", "redo", "cut", "copy", "paste", "selectAll", "delete"};
        if (action < 0 || action >= cmds.length) return 0;
        try {
            execute(handle, "try{document.execCommand('" + cmds[action] + "');}catch(e){}");
            return 1;
        } catch (Throwable t) { return 0; }
    }

    // ── JavaScript ──────────────────────────────────────────────────────

    public static void execute(long handle, String javascript) {
        ObjC.callVoid(get(handle).view, "evaluateJavaScript:completionHandler:",
                ObjC.nsString(javascript), MemorySegment.NULL);
    }

    public static int addUserScript(long handle, String javascript, int mainFrameOnly) {
        try {
            MemorySegment alloc = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("WKUserScript"), ObjC.sel("alloc"));
            MethodHandle init = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_BOOLEAN));
            MemorySegment script = (MemorySegment) init.invoke(alloc,
                    ObjC.sel("initWithSource:injectionTime:forMainFrameOnly:"),
                    ObjC.nsString(javascript), 0L, mainFrameOnly != 0);
            if (script == null || script.address() == 0) return 0;
            ObjC.callVoid(get(handle).contentController, "addUserScript:", script);
            ObjC.callVoid(script, "release"); // addUserScript: retains it
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public static void evaluate(long handle, String javascript, long evalToken) {
        WebView w = get(handle);
        try {
            MethodHandle body = ObjC.staticHandle(FFMWKWebView.class, "evalDone",
                    MethodType.methodType(void.class, long.class, MemorySegment.class,
                            MemorySegment.class, MemorySegment.class));
            body = MethodHandles.insertArguments(body, 0, evalToken);
            MemorySegment block = ObjC.transientBlock(body, FunctionDescriptor.ofVoid(
                    ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            ObjC.callVoid(w.view, "evaluateJavaScript:completionHandler:", ObjC.nsString(javascript), block);
        } catch (Throwable t) {
            w.events.evaluated(evalToken, "", t.getMessage());
        }
    }

    public static void evalDone(long token, MemorySegment block, MemorySegment result, MemorySegment error) {
        try {
        String value = "";
        if (result != null && result.address() != 0) {
            try {
                if (ObjC.callBool(result, "isKindOfClass:", ObjC.cls("NSString"))) {
                    value = ObjC.javaString(result);
                } else {
                    MethodHandle jsonData = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                    ValueLayout.JAVA_LONG, ValueLayout.ADDRESS));
                    boolean valid = (boolean) jsonData.invoke(ObjC.cls("NSJSONSerialization"),
                            ObjC.sel("isValidJSONObject:"), result);
                    if (valid) {
                        MemorySegment data = (MemorySegment) jsonData.invoke(
                                ObjC.cls("NSJSONSerialization"),
                                ObjC.sel("dataWithJSONObject:options:error:"),
                                result, 0L, MemorySegment.NULL);
                        if (data != null && data.address() != 0) {
                            MemorySegment alloc = (MemorySegment) ObjC.sendAddress(0).invoke(
                                    ObjC.cls("NSString"), ObjC.sel("alloc"));
                            MethodHandle initStr = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
                            MemorySegment ns = (MemorySegment) initStr.invoke(alloc,
                                    ObjC.sel("initWithData:encoding:"), data, 4L);
                            value = ObjC.javaString(ns);
                            releaseOwned(ns);
                        }
                    } else {
                        value = ObjC.javaString(ObjC.call0(result, "description"));
                    }
                }
            } catch (Throwable t) {
                value = ObjC.javaString(ObjC.call0(result, "description"));
            }
        }
        String err = "";
        if (error != null && error.address() != 0) {
            err = ObjC.javaString((MemorySegment) ObjC.call0(error, "localizedDescription"));
        }
        for (WebView w : HANDLES.values()) {
            if (w.events != null) w.events.evaluated(token, value, err);
        }
        } finally { ObjC.closeBlockSoon(block); }
    }

    // ── proxy / content blocking / cookies ──────────────────────────────

    private static void configureProxy(MemorySegment dataStore, int port, int mode) {
        if (System.getProperty("rigel.ffm.diag") != null)
            System.out.println("[ffm] configureProxy enter port=" + port + " mode=" + mode);
        if (port <= 0) {
            // Proxy off: reset statics and clear any per-view proxy configs.
            proxyHost = null;
            proxyMode = 0;
            try {
                MemorySegment empty = (MemorySegment) ObjC.sendAddress(1).invoke(
                        ObjC.cls("NSArray"), ObjC.sel("array"));
                ObjC.callVoid(dataStore, "setProxyConfigurations:", empty);
            } catch (Throwable ignored) {}
            return;
        }
        try {
            SymbolLookup net;
            try { net = SymbolLookup.libraryLookup("/usr/lib/libNetwork.dylib", ObjC.GLOBAL); }
            catch (Throwable e) {
                try { net = SymbolLookup.libraryLookup(
                        "/System/Library/Frameworks/Network.framework/Versions/A/Network", ObjC.GLOBAL); }
                catch (Throwable e2) {
                    if (System.getProperty("rigel.ffm.diag") != null)
                        System.out.println("[ffm] Network.framework lookup failed: " + e2);
                    return;
                }
            }
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] proxy symbols: endpoint=" + net.find("nw_endpoint_create_host").isPresent()
                    + " socks=" + net.find("nw_proxy_config_create_socksv5").isPresent()
                    + " http=" + net.find("nw_proxy_config_create_http_connect").isPresent());
            MethodHandle endpointFn = ObjC.LINKER.downcallHandle(net.find("nw_endpoint_create_host").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MethodHandle socksFn = net.find("nw_proxy_config_create_socksv5")
                    .map(h -> ObjC.LINKER.downcallHandle(h,
                            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS))).orElse(null);
            MethodHandle httpFn = net.find("nw_proxy_config_create_http_connect")
                    .map(h -> ObjC.LINKER.downcallHandle(h,
                            FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS))).orElse(null);
            if (socksFn == null && httpFn == null) return;
            String host = (proxyHost == null || proxyHost.isBlank()) ? "127.0.0.1" : proxyHost;
            MemorySegment endpoint = (MemorySegment) endpointFn.invoke(ObjC.GLOBAL.allocateFrom(host),
                    ObjC.GLOBAL.allocateFrom(String.valueOf(port)));
            MemorySegment proxy = mode == 2 && socksFn != null
                    ? (MemorySegment) socksFn.invoke(endpoint)
                    : (MemorySegment) httpFn.invoke(endpoint, MemorySegment.NULL);
            if (proxy == null || proxy.address() == 0) return;
            try {
                MethodHandle failover = ObjC.LINKER.downcallHandle(net.find("nw_proxy_config_set_failover_allowed").orElseThrow(),
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN));
                failover.invoke(proxy, false);
            } catch (Throwable ignored) {}
            MemorySegment array = (MemorySegment) ObjC.sendAddress(1).invoke(ObjC.cls("NSArray"),
                    ObjC.sel("arrayWithObject:"), proxy);
            ObjC.callVoid(dataStore, "setProxyConfigurations:", array);
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] proxy configured port=" + port + " mode=" + mode);
        } catch (Throwable ignored) {}
    }

    private static volatile MemorySegment sharedPool;

    private static synchronized MemorySegment sharedProcessPool() {
        if (sharedPool == null) {
            MemorySegment pool = ObjC.allocInit(ObjC.cls("WKProcessPool"));
            ObjC.callVoid(pool, "retain");
            sharedPool = pool;
        }
        return sharedPool;
    }

    private static String safariApplicationName() {
        try {
            MemorySegment dict = (MemorySegment) ObjC.sendAddress(1).invoke(
                    ObjC.cls("NSDictionary"), ObjC.sel("dictionaryWithContentsOfFile:"),
                    ObjC.nsString("/Applications/Safari.app/Contents/Info.plist"));
            if (dict != null && dict.address() != 0) {
                String version = ObjC.javaString((MemorySegment) ObjC.sendAddress(1).invoke(
                        dict, ObjC.sel("objectForKey:"),
                        ObjC.nsString("CFBundleShortVersionString")));
                if (version != null && !version.isBlank())
                    return "Version/" + version + " Safari/605.1.15";
            }
        } catch (Throwable ignored) {}
        return "Version/18.0 Safari/605.1.15";
    }

    private static void enablePopoverAttribute(MemorySegment preferences) {
        try {
            MemorySegment cls = ObjC.cls("WKPreferences");
            boolean classFeatures = ObjC.callBool(cls, "respondsToSelector:", ObjC.sel("_features"));
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] classFeatures=" + classFeatures);
            if (!classFeatures) return;
            if (!ObjC.callBool(preferences, "respondsToSelector:",
                    ObjC.sel("_setEnabled:forFeature:"))) return;
            MemorySegment features = (MemorySegment) ObjC.sendAddress(0).invoke(cls, ObjC.sel("_features"));
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] features=" + (features == null ? -1 : features.address()));
            if (features == null || features.address() == 0) return;
            long count = ObjC.callLong(features, "count");
            for (long i = 0; i < count; i++) {
                MethodHandle objectAt = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
                MemorySegment feature = (MemorySegment) objectAt.invoke(
                        features, ObjC.sel("objectAtIndex:"), i);
                if (!ObjC.callBool(feature, "respondsToSelector:", ObjC.sel("key"))) continue;
                String key = ObjC.javaString(ObjC.call0(feature, "key"));
                if (System.getProperty("rigel.ffm.diag") != null)
                    System.out.println("[ffm] feature key=" + key);
                if (!"PopoverAttributeEnabled".equals(key)) continue;
                MethodHandle setFeature = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS));
                setFeature.invoke(preferences, ObjC.sel("_setEnabled:forFeature:"), true, feature);
                return;
            }
        } catch (Throwable t) {
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] popover enable failed: " + t);
        }
    }

    private static void installUserScripts(WebView w) {
        addUserScript(w, BridgeScripts.BRIDGE_SCRIPT);
        if (w.normalizeAv1 != 0) addUserScript(w, BridgeScripts.MEDIA_TRACE_SCRIPT);
        addUserScript(w, BridgeScripts.TIK_TOK_COMPATIBILITY_SCRIPT);
        if (System.getenv("RIGEL_TIKTOK_DIAGNOSTICS") != null)
            addUserScript(w, BridgeScripts.TIK_TOK_NETWORK_DIAGNOSTICS_SCRIPT);
        if (System.getenv("RIGEL_LOGIN_DIAGNOSTICS") != null
                || System.getenv("RIGEL_LOGIN_AUTOTEST") != null) {
            String source = BridgeScripts.LOGIN_DIAGNOSTICS_SCRIPT;
            if (System.getenv("RIGEL_LOGIN_AUTOTEST") != null)
                source = "window.__rigelLoginAutotest=true;" + source;
            addUserScript(w, source);
        }
    }

    private static void addUserScript(WebView w, String source) {
        try {
            MemorySegment alloc = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("WKUserScript"), ObjC.sel("alloc"));
            MethodHandle init = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG, ValueLayout.JAVA_BOOLEAN));
            MemorySegment script = (MemorySegment) init.invoke(alloc,
                    ObjC.sel("initWithSource:injectionTime:forMainFrameOnly:"),
                    ObjC.nsString(source), 0L, false);
            if (script != null && script.address() != 0) {
                ObjC.callVoid(w.contentController, "addUserScript:", script);
                ObjC.callVoid(script, "release"); // addUserScript: retains it
            }
        } catch (Throwable ignored) {}
    }

    public static void setAv1Normalization(long handle, int enabled) {
        WebView w = get(handle);
        w.normalizeAv1 = enabled;
        ObjC.callVoid(w.contentController, "removeAllUserScripts");
        installUserScripts(w);
    }

    public static void setContentBlocking(long handle, int enabled) {
        WebView w = get(handle);
        w.contentBlocking = enabled;
        configureContentBlocking(w, enabled != 0);
    }

    private static void configureContentBlocking(WebView w, boolean enabled) {
        try {
            MemorySegment rules = (MemorySegment) ObjC.sendAddress(0).invoke(
                    w.contentController, ObjC.sel("removeAllContentRuleLists"));
            if (!enabled) return;
            int generation = w.contentRuleGeneration.incrementAndGet();
            MemorySegment store = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("WKContentRuleListStore"), ObjC.sel("defaultStore"));
            // Bind generation and view token into the upcall.
            java.lang.invoke.MethodHandle bound = java.lang.invoke.MethodHandles.insertArguments(
                    ObjC.staticHandle(FFMWKWebView.class, "contentRulesCompiled",
                            MethodType.methodType(void.class, int.class, long.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    0, generation, w.token);
            MemorySegment boundBlock = ObjC.transientBlock(bound,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            ObjC.callVoid(store, "compileContentRuleListForIdentifier:encodedContentRuleList:completionHandler:",
                    ObjC.nsString("com.rigel.builtin-content-blocker.v1"),
                    ObjC.nsString(CONTENT_RULES_JSON), boundBlock);
        } catch (Throwable ignored) {}
    }

    public static void contentRulesCompiled(int generation, long token,
                                            MemorySegment block, MemorySegment ruleList,
                                            MemorySegment error) {
        try {
            WebView w = HANDLES.values().stream().filter(v -> v.token == token).findFirst().orElse(null);
            if (w == null || w.contentBlocking == 0 || w.contentRuleGeneration.get() != generation
                    || w.destroyed || ruleList == null || ruleList.address() == 0) return;
            try {
                ObjC.callVoid(w.contentController, "addContentRuleList:", ruleList);
                ObjC.callVoid(w.view, "reload");
            } catch (Throwable ignored) {}
        } finally { ObjC.closeBlockSoon(block); }
    }

    private static final String CONTENT_RULES_JSON = buildContentRules();

    private static String buildContentRules() {
        String[] domains = {"*2mdn.net", "*adform.net", "*adnxs.com", "*ads-twitter.com",
                "*adsafeprotected.com", "*adsrvr.org", "*adzerk.net", "*advertising.com",
                "*amazon-adsystem.com", "*app-measurement.com", "*bidswitch.net", "*bluekai.com",
                "*casalemedia.com", "*chartbeat.com", "*clarity.ms", "*criteo.com", "*criteo.net",
                "*demdex.net", "*doubleclick.net", "*everesttech.net", "*eyeota.net",
                "*flashtalking.com", "*hotjar.com", "*imrworldwide.com", "*krxd.net",
                "*lijit.com", "*mathtag.com", "*media.net", "*mixpanel.com", "*moatads.com",
                "*newrelic.com", "*openx.net", "*optimizely.com", "*outbrain.com",
                "*pubmatic.com", "*quantserve.com", "*rlcdn.com", "*rubiconproject.com",
                "*scorecardresearch.com", "*segment.com", "*segment.io", "*serving-sys.com",
                "*sharethrough.com", "*smartadserver.com", "*spotxchange.com", "*taboola.com",
                "*tapad.com", "*teads.tv", "*tradedoubler.com", "*undertone.com",
                "*yieldmanager.com", "*yieldmo.com", "*zedo.com"};
        StringBuilder d = new StringBuilder();
        for (int i = 0; i < domains.length; i++) {
            if (i > 0) d.append(',');
            d.append('"').append(domains[i]).append('"');
        }
        return "[{\"trigger\":{\"url-filter\":\".*\",\"if-domain\":[" + d + "]},"
                + "\"action\":{\"type\":\"block\"}},"
                + "{\"trigger\":{\"url-filter\":\".*\"},\"action\":{\"type\":\"css-display-none\","
                + "\"selector\":\".adsbygoogle,[data-ad-client],[id^='google_ads_'],"
                + "[id^='div-gpt-ad']\"}}]";
    }

    public static void setDownloadOptions(long handle, String directory, boolean ask) {
        WebView w = get(handle);
        w.downloadDirectory = directory == null || directory.isBlank()
                ? System.getProperty("user.home") + "/Downloads" : directory;
        w.askBeforeDownload = ask;
    }

    public static int cancelDownload(long handle, String identifier) {
        WebView w = get(handle);
        MemorySegment download = w.downloads.remove(identifier);
        if (download == null || download.address() == 0) return 0;
        try {
            ObjC.callVoid(download, "cancel");
            w.events.script(w.token, "rigelDownloadEvent",
                    downloadPayload(w, "cancelled", identifier, download, ""));
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public static void disableResourceLoadStatistics() {
        try {
            // SPI: _setResourceLoadStatisticsEnabled: on WKWebsiteDataStore.
            MemorySegment ds = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("WKWebsiteDataStore"), ObjC.sel("defaultDataStore"));
            MethodHandle set = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN));
            set.invoke(ds, ObjC.sel("_setResourceLoadStatisticsEnabled:"), false);
        } catch (Throwable ignored) {}
    }

    public static int cookiesSave(String path) {
        return CookieBridge.save(path);
    }

    public static int cookiesRestore(String path) {
        return CookieBridge.restore(path);
    }

    private static void pumpRunLoop(double seconds) {
        // Kept for other async bridges; cookie paths use CookieBridge.pump().
    }

    public static int snapshot(long handle, String path) {
        try {
            MemorySegment config = ObjC.allocInit(ObjC.cls("WKSnapshotConfiguration"));
            // Bind the path as the first Java-side argument of the upcall stub.
            MethodHandle bound = java.lang.invoke.MethodHandles.insertArguments(
                    ObjC.staticHandle(FFMWKWebView.class, "snapshotDone",
                            MethodType.methodType(void.class, String.class, MemorySegment.class,
                                    MemorySegment.class)), 0, path);
            MemorySegment boundBlock = ObjC.transientBlock(bound,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            ObjC.callVoid(get(handle).view, "takeSnapshotWithConfiguration:completionHandler:",
                    config, boundBlock);
            ObjC.callVoid(config, "release");
            return 1;
        } catch (Throwable t) { return 0; }
    }

    public static void snapshotDone(String path, MemorySegment block, MemorySegment image) {
        try {
            if (image == null || image.address() == 0) return;
            try {
                MemorySegment tiff = (MemorySegment) ObjC.sendAddress(0).invoke(image, ObjC.sel("TIFFRepresentation"));
                MemorySegment rep = (MemorySegment) ObjC.sendAddress(1).invoke(
                        ObjC.cls("NSBitmapImageRep"), ObjC.sel("imageRepWithData:"), tiff);
                MemorySegment png = (MemorySegment) ObjC.sendAddress(2).invoke(rep,
                        ObjC.sel("representationUsingType:properties:"), MemorySegment.ofAddress(4),
                        ObjC.sendAddress(0).invoke(ObjC.cls("NSDictionary"), ObjC.sel("dictionary")));
                ObjC.callVoidPathBool(png, "writeToFile:atomically:", ObjC.nsString(path), true);
            } catch (Throwable ignored) {}
        } finally { ObjC.closeBlockSoon(block); }
    }

    public static long webkitMemoryBytes() {
        try {
            Process p = new ProcessBuilder("/bin/ps", "-A", "-o", "rss=,comm=")
                    .redirectErrorStream(true).start();
            String out = new String(p.getInputStream().readAllBytes());
            p.waitFor();
            long total = 0;
            for (String line : out.split("\\n")) {
                String t = line.trim();
                if (!t.contains("com.apple.Web")) continue;
                String[] parts = t.split("\\s+", 2);
                if (parts.length < 2) continue;
                try { total += Long.parseLong(parts[0]) * 1024L; } catch (NumberFormatException ignored) {}
            }
            return total > 0 ? total : -1;
        } catch (Throwable t) { return -1; }
    }

    // ── delegate class / registrations ──────────────────────────────────

    static final class DelegateClassHolder {
        static final MemorySegment CLASS = build();
        static MemorySegment build() {
            MemorySegment c = ObjC.createClass("RigelJavaWKDelegate", "NSObject");
            ObjC.addProtocol(c, "WKNavigationDelegate");
            ObjC.addProtocol(c, "WKScriptMessageHandler");
            ObjC.addProtocol(c, "WKUIDelegate");
            ObjC.addProtocol(c, "WKDownloadDelegate");
            ObjC.addMethod(c, "webView:didStartProvisionalNavigation:",
                    ObjC.staticHandle(FFMWKWebView.class, "didStart",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@");
            ObjC.addMethod(c, "webView:didFinishNavigation:",
                    ObjC.staticHandle(FFMWKWebView.class, "didFinish",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@");
            ObjC.addMethod(c, "userContentController:didReceiveScriptMessage:",
                    ObjC.staticHandle(FFMWKWebView.class, "didReceiveMessage",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@");
            ObjC.addMethod(c, "webView:decidePolicyForNavigationAction:decisionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "decidePolicy",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@@");
            ObjC.addMethod(c, "webView:createWebViewWithConfiguration:forNavigationAction:windowFeatures:",
                    ObjC.staticHandle(FFMWKWebView.class, "createPopup",
                            MethodType.methodType(MemorySegment.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    "@@:@@@@");
            ObjC.addMethod(c, "webView:runOpenPanelWithParameters:initiatedByFrame:completionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "runOpenPanel",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@@@");
            ObjC.addMethod(c, "webViewWebContentProcessDidTerminate:",
                    ObjC.staticHandle(FFMWKWebView.class, "processTerminated",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@");
            ObjC.addMethod(c, "webViewDidClose:",
                    ObjC.staticHandle(FFMWKWebView.class, "webViewDidClose",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@");
            ObjC.addMethod(c, "webView:runJavaScriptAlertPanelWithMessage:initiatedByFrame:completionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "runJavaScriptAlert",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    "v@:@@@@");
            ObjC.addMethod(c, "webView:runJavaScriptConfirmPanelWithMessage:initiatedByFrame:completionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "runJavaScriptConfirm",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    "v@:@@@@");
            ObjC.addMethod(c, "webView:runJavaScriptTextInputPanelWithPrompt:defaultText:initiatedByFrame:completionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "runJavaScriptTextInput",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS),
                    "v@:@@@@@");
            ObjC.addMethod(c, "_webView:decidePolicyForSOAuthorizationLoadWithCurrentPolicy:forExtension:completionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "soAuthorizationIgnore",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    long.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.JAVA_LONG, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:q@@");
            ObjC.addMethod(c, "webView:decidePolicyForNavigationResponse:decisionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "decideResponsePolicy",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@@");
            ObjC.addMethod(c, "requestMediaCapturePermissionForOrigin:decisionBlock:",
                    ObjC.staticHandle(FFMWKWebView.class, "requestMediaCapture",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS), "v@:@@");
            ObjC.addMethod(c, "windowWillClose:",
                    ObjC.staticHandle(FFMWKWebView.class, "popupWindowWillClose",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS), "v@:@");
            ObjC.addMethod(c, "download:decideDestinationUsingResponse:suggestedFilename:completionHandler:",
                    ObjC.staticHandle(FFMWKWebView.class, "downloadDecideDestination",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@@@");
            ObjC.addMethod(c, "downloadDidFinish:",
                    ObjC.staticHandle(FFMWKWebView.class, "downloadFinished",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@");
            ObjC.addMethod(c, "download:didFailWithError:resumeData:",
                    ObjC.staticHandle(FFMWKWebView.class, "downloadFailed",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@@@");
            ObjC.registerClass(c);
            return c;
        }
    }

    private static final class WebViewClassHolder {
        static final MemorySegment CLASS = build();
        static MemorySegment build() {
            MemorySegment c = ObjC.createClass("RigelJavaWKWebView", "WKWebView");
            ObjC.addMethod(c, "acceptsFirstResponder",
                    ObjC.staticHandle(FFMWKWebView.class, "returnYes",
                            MethodType.methodType(boolean.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "B@:");
            ObjC.addMethod(c, "acceptsFirstMouse:",
                    ObjC.staticHandle(FFMWKWebView.class, "returnYesArg",
                            MethodType.methodType(boolean.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS), "B@:@");
            ObjC.addMethod(c, "mouseMoved:",
                    ObjC.staticHandle(FFMWKWebView.class, "forwardMouseEvent",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@");
            ObjC.addMethod(c, "mouseEntered:",
                    ObjC.staticHandle(FFMWKWebView.class, "forwardMouseEvent",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@");
            ObjC.addMethod(c, "mouseExited:",
                    ObjC.staticHandle(FFMWKWebView.class, "forwardMouseEvent",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:@");
            // Do NOT override resetCursorRects: WKWebView/AppKit must update
            // I-beam, link-hand and other native cursors from content hit-tests.
            ObjC.registerClass(c);
            return c;
        }
    }

    /** Forward the event to WKWebView's native implementation, then refresh
     *  AppKit cursor hit regions so hand/I-beam updates are not left stale. */
    public static void forwardMouseEvent(MemorySegment self, MemorySegment cmd,
                                         MemorySegment event) {
        try {
            MemoryLayout layout = MemoryLayout.structLayout(ValueLayout.ADDRESS, ValueLayout.ADDRESS);
            MemorySegment superData = ObjC.GLOBAL.allocate(layout);
            superData.set(ValueLayout.ADDRESS, 0, self);
            superData.set(ValueLayout.ADDRESS, 8, ObjC.cls("WKWebView"));
            MemorySegment msgSuper = SymbolLookup.libraryLookup(
                    "/usr/lib/libobjc.A.dylib", ObjC.GLOBAL).find("objc_msgSendSuper").orElseThrow();
            ObjC.LINKER.downcallHandle(msgSuper,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS))
                    .invoke(superData, cmd, event);
            if (ObjC.callBool(self, "respondsToSelector:", ObjC.sel("resetCursorRects")))
                ObjC.callVoid(self, "resetCursorRects");
            updateCursorFromWebKit(self, event);
        } catch (Throwable failure) {
        }
    }

    private static final MemoryLayout CURSOR_POINT = MemoryLayout.structLayout(
            ValueLayout.JAVA_DOUBLE, ValueLayout.JAVA_DOUBLE);
    private static long lastCursorEventNanos;
    private static boolean cursorUpdateInFlight;

    private static void updateCursorFromWebKit(MemorySegment view, MemorySegment event) {
        long now = System.nanoTime();
        if (cursorUpdateInFlight || now - lastCursorEventNanos < 50_000_000L) return;
        lastCursorEventNanos = now;
        cursorUpdateInFlight = true;
        try {
            MethodHandle location = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(CURSOR_POINT, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MemorySegment point = (MemorySegment) location.invoke(ObjC.GLOBAL, event, ObjC.sel("locationInWindow"));
            MethodHandle frameHandle = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ObjC.CGRect, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            MemorySegment frame = (MemorySegment) frameHandle.invoke(ObjC.GLOBAL, view, ObjC.sel("frame"));
            double xValue = point.get(ValueLayout.JAVA_DOUBLE, 0) - frame.get(ValueLayout.JAVA_DOUBLE, 0);
            double yValue = frame.get(ValueLayout.JAVA_DOUBLE, 24)
                    - point.get(ValueLayout.JAVA_DOUBLE, 8) - frame.get(ValueLayout.JAVA_DOUBLE, 8);
            String x = String.format(java.util.Locale.US, "%.3f", xValue);
            String y = String.format(java.util.Locale.US, "%.3f", yValue);
            String js = "(function(){var e=document.elementFromPoint(" + x + "," + y + ");"
                    + "return e?getComputedStyle(e).cursor+'|'+e.tagName+'|'+e.isContentEditable+'|'+e.type:'default';})()";
            MemorySegment block = ObjC.transientBlock(
                    ObjC.staticHandle(FFMWKWebView.class, "cursorComputed",
                            MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class, MemorySegment.class)),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            ObjC.callVoid(view, "evaluateJavaScript:completionHandler:", ObjC.nsString(js), block);
        } catch (Throwable failure) {
            cursorUpdateInFlight = false;
        }
    }

    public static void cursorComputed(MemorySegment block, MemorySegment result, MemorySegment error) {
        try {
            String raw = ObjC.javaString(result).toLowerCase(java.util.Locale.ROOT);
            String[] parts = raw.split("\\|");
            String cursor = parts.length > 0 ? parts[0] : "default";
            String tag = parts.length > 1 ? parts[1] : "";
            boolean editable = parts.length > 2 && "true".equals(parts[2]);
            if ("auto".equals(cursor) || "default".equals(cursor)) {
                if (editable || "input".equals(tag) || "textarea".equals(tag)) cursor = "text";
                else if ("a".equals(tag) || "button".equals(tag) || "select".equals(tag)) cursor = "pointer";
            }
            String selector = switch (cursor) {
                case "pointer" -> "pointingHandCursor";
                case "text" -> "IBeamCursor";
                case "crosshair" -> "crosshairCursor";
                case "move", "grab", "grabbing" -> "closedHandCursor";
                case "wait", "progress" -> "waitCursor";
                case "not-allowed" -> "operationNotAllowedCursor";
                case "zoom-in" -> "zoomInCursor";
                case "zoom-out" -> "zoomOutCursor";
                default -> "arrowCursor";
            };
            MemorySegment nsCursor = ObjC.call0(ObjC.cls("NSCursor"), selector);
            ObjC.callVoid(nsCursor, "set");
        } catch (Throwable ignored) {
        } finally {
            cursorUpdateInFlight = false;
            ObjC.closeBlockSoon(block);
        }
    }

    private static void installDelegates() { delegatesInstalled = true; }
    static MemorySegment delegateClass() { return DelegateClassHolder.CLASS; }
    private static MemorySegment webViewClass() { return WebViewClassHolder.CLASS; }

    private static String[] handlerNames() {
        return new String[]{"javaEnterFullscreen", "javaExitFullscreen", "rigelHomeNavigate",
                "rigelClipboardWrite", "rigelClipboardImageData", "rigelDownload", "rigelEvent", "rigelDiagnostics",
                "rigelContext", "rigelOpen"};
    }

    private static WebView owner(MemorySegment self) {
        return DelegateRegistry.BY_CONTROLLER.get(self.address());
    }

    public static void didStart(MemorySegment self, MemorySegment cmd, MemorySegment webView, MemorySegment nav) {
        if (System.getProperty("rigel.ffm.diag") != null) System.out.println("[ffm] didStart");
        WebView w = owner(self);
        if (w != null && w.events != null) w.events.event(w.token, 1, "", "");
    }

    public static void didFinish(MemorySegment self, MemorySegment cmd, MemorySegment webView, MemorySegment nav) {
        if (System.getProperty("rigel.ffm.diag") != null) System.out.println("[ffm] didFinish");
        WebView w = owner(self);
        if (w != null && w.events != null) w.events.event(w.token, 2, "", "");
        if (w != null && w.popup && w.window != null) {
            try { ObjC.callVoid(w.window, "setTitle:", ObjC.call0(webView, "title")); }
            catch (Throwable ignored) {}
        }
    }

    public static void didReceiveMessage(MemorySegment self, MemorySegment cmd,
                                          MemorySegment controller, MemorySegment message) {
        WebView w = owner(self);
        if (w == null || w.events == null) return;
        String name = ObjC.javaString((MemorySegment) ObjC.call0(message, "name"));
        MemorySegment body = (MemorySegment) ObjC.call0(message, "body");
        String payload = ObjC.javaString(body);
        if ("rigelDownload".equals(name)) {
            startDownload(w, payload);
        }
        w.events.script(w.token, name, payload);
    }

    public static void decidePolicy(MemorySegment self, MemorySegment cmd, MemorySegment webView,
                                     MemorySegment action, MemorySegment decisionBlock) {
        WebView w = owner(self);
        boolean allow = true;
        String urlString = "";
        MemorySegment req = (MemorySegment) ObjC.call0(action, "request");
        MemorySegment url = (MemorySegment) ObjC.call0(req, "URL");
        urlString = ObjC.javaString((MemorySegment) ObjC.call0(url, "absoluteString"));
        if (w != null && w.events != null) allow = w.events.policy(w.token, urlString);
        long policy = navigationPolicyForURL(urlString, allow);
        try {
            MemorySegment invokePtr = ObjC.blockInvoke(decisionBlock);
            MethodHandle invoke = ObjC.LINKER.downcallHandle(invokePtr,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
            invoke.invoke(decisionBlock, policy);
        } catch (Throwable t) {
            System.err.println("[rigel] decision handler invoke failed: " + t);
        }
    }

    static long navigationPolicyForURL(String urlString, boolean allow) {
        String lower = urlString == null ? "" : urlString.toLowerCase(java.util.Locale.ROOT);
        boolean blockedAppScheme = lower.startsWith("music:") || lower.startsWith("itms:")
                || lower.startsWith("itmss:") || lower.startsWith("itms-apps:");
        boolean web = lower.startsWith("http://") || lower.startsWith("https://");
        // Match the legacy native bridge: normal web navigation stays in the
        // browser without trying native app links; Apple app schemes cancel.
        return !allow || blockedAppScheme ? 0L : (web ? 3L : 1L);
    }

    /** AppSSO must resume the normal web OAuth request instead of presenting
     *  AuthKit's unusable native sheet from an anonymous Java host. */
    public static void soAuthorizationIgnore(MemorySegment self, MemorySegment cmd,
                                              long currentPolicy, MemorySegment extension,
                                              MemorySegment completionHandler) {
        invokeBlock(completionHandler, 1L); // _WKSOAuthorizationLoadPolicyIgnore
    }


    private static void startDownload(WebView w, String payload) {
        if (payload == null || payload.isBlank()) return;
        try {
            String url = java.net.URLDecoder.decode(payload.split("\\|")[0],
                    java.nio.charset.StandardCharsets.UTF_8);
            MemorySegment nsUrl = (MemorySegment) ObjC.sendAddress(1).invoke(ObjC.cls("NSURL"),
                    ObjC.sel("URLWithString:"), ObjC.nsString(url));
            if (nsUrl == null || nsUrl.address() == 0) return;
            MemorySegment request = (MemorySegment) ObjC.sendAddress(1).invoke(ObjC.cls("NSURLRequest"),
                    ObjC.sel("requestWithURL:"), nsUrl);
            beginDownload(w, request);
        } catch (Throwable ignored) {}
    }

    private static void beginDownload(WebView w, MemorySegment request) {
        try {
            java.lang.invoke.MethodHandle boundStart = java.lang.invoke.MethodHandles.insertArguments(
                    ObjC.staticHandle(FFMWKWebView.class, "downloadStarted",
                            MethodType.methodType(void.class, long.class, MemorySegment.class,
                                    MemorySegment.class, MemorySegment.class)), 0, w.token);
            MemorySegment block = ObjC.transientBlock(boundStart,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS));
            ObjC.callVoid(w.view, "startDownloadUsingRequest:completionHandler:", request, block);
        } catch (Throwable ignored) {}
    }

    /** Attachment/unsupported-MIME responses become explicit downloads rather
     *  than a failed navigation or WebKit's self-cancelling download morph. */
    public static void decideResponsePolicy(MemorySegment self, MemorySegment cmd,
                                            MemorySegment webView, MemorySegment response,
                                            MemorySegment decisionHandler) {
        try {
            WebView w = owner(self);
            MemorySegment urlResponse = ObjC.call0(response, "response");
            boolean attachment = false;
            if (ObjC.callBool(urlResponse, "respondsToSelector:", ObjC.sel("allHeaderFields"))) {
                MemorySegment headers = ObjC.call0(urlResponse, "allHeaderFields");
                String disposition = ObjC.javaString((MemorySegment) ObjC.call(headers,
                        "objectForKey:", ObjC.nsString("Content-Disposition")));
                attachment = disposition.toLowerCase(java.util.Locale.ROOT).contains("attachment");
            }
            boolean showable = ObjC.callBool(response, "canShowMIMEType");
            if (w != null && (attachment || !showable)) {
                MemorySegment urlString = ObjC.call0(ObjC.call0(urlResponse, "URL"), "absoluteString");
                MemorySegment url = (MemorySegment) ObjC.sendAddress(1).invoke(
                        ObjC.cls("NSURL"), ObjC.sel("URLWithString:"), urlString);
                if (url != null && url.address() != 0) {
                    MemorySegment request = (MemorySegment) ObjC.sendAddress(1).invoke(
                            ObjC.cls("NSURLRequest"), ObjC.sel("requestWithURL:"), url);
                    beginDownload(w, request);
                }
                invokeBlock(decisionHandler, 0L); // cancel navigation, explicit transfer below
            } else {
                invokeBlock(decisionHandler, 1L); // WKNavigationResponsePolicyAllow
            }
        } catch (Throwable failure) {
            invokeBlock(decisionHandler, 0L);
        }
    }

    /** WKUIDelegate file-upload panel: <input type="file"> support. */
    public static void runOpenPanel(MemorySegment self, MemorySegment cmd, MemorySegment webView,
                                    MemorySegment parameters, MemorySegment frame,
                                    MemorySegment completion) {
        try {
            MemorySegment panelClass = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("NSOpenPanel"), ObjC.sel("openPanel"));
            ObjC.callVoidBool(panelClass, "setCanChooseFiles:", true);
            ObjC.callVoidBool(panelClass, "setCanChooseDirectories:", false);
            if (parameters != null && parameters.address() != 0) {
                boolean multiple = ObjC.callBool(parameters, "allowsMultipleSelection");
                ObjC.callVoidBool(panelClass, "setAllowsMultipleSelection:", multiple);
            }
            int result = ObjC.callInt(panelClass, "runModal");
            MemorySegment urls = (MemorySegment) ObjC.sendAddress(0).invoke(panelClass, ObjC.sel("URLs"));
            if (result != 1 || urls == null || urls.address() == 0) urls = ObjC.call0(
                    (MemorySegment) ObjC.sendAddress(0).invoke(ObjC.cls("NSArray"), ObjC.sel("array")),
                    "self");
            MemorySegment invokePtr = ObjC.blockInvoke(completion);
            MethodHandle invoke = ObjC.LINKER.downcallHandle(invokePtr,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            invoke.invoke(completion, urls);
        } catch (Throwable t) {
            // Never leave a file chooser completion uncalled — WebKit throws
            // an internal exception if it never receives the callback.
            try {
                MemorySegment invokePtr = ObjC.blockInvoke(completion);
                MethodHandle invoke = ObjC.LINKER.downcallHandle(invokePtr,
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                invoke.invoke(completion, MemorySegment.NULL);
            } catch (Throwable ignored) {}
        }
    }

    public static MemorySegment createPopup(MemorySegment self, MemorySegment cmd,
                                             MemorySegment webView, MemorySegment configuration,
                                             MemorySegment action, MemorySegment features) {
        WebView parent = owner(self);
        if (isWindowedPopup(features)) {
            try {
                // WebKit requires this exact configured view synchronously for
                // window.opener/OAuth. Only presentation is deferred, avoiding
                // AppKit re-entry inside the UIDelegate call stack.
                WebView popup = new WebView();
                popup.popup = true;
                popup.incognito = parent != null && parent.incognito;
                popup.token = parent == null ? 0 : parent.token;
                popup.controller = ObjC.allocInit(delegateClass());
                DelegateRegistry.BY_CONTROLLER.put(popup.controller.address(), popup);
                MemorySegment alloc = (MemorySegment) ObjC.sendAddress(0).invoke(
                        webViewClass(), ObjC.sel("alloc"));
                MethodHandle init = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS, ObjC.CGRect, ValueLayout.ADDRESS));
                popup.view = (MemorySegment) init.invoke(alloc,
                        ObjC.sel("initWithFrame:configuration:"),
                        ObjC.rect(ObjC.GLOBAL, 0, 0, 1050, 720), configuration);
                popup.configuration = configuration; // supplied/retained by the view, not owned here
                ObjC.callVoid(popup.view, "setNavigationDelegate:", popup.controller);
                ObjC.callVoid(popup.view, "setUIDelegate:", popup.controller);
                ObjC.callVoidInt(popup.view, "setAutoresizingMask:", 18);
                ObjC.callVoidBool(popup.view, "setAllowsBackForwardNavigationGestures:", true);
                if (ObjC.callBool(popup.view, "respondsToSelector:", ObjC.sel("setInspectable:")))
                    ObjC.callVoidBool(popup.view, "setInspectable:", true);
                POPUPS.put(popup.view.address(), popup);
                org.eclipse.swt.widgets.Display.getDefault().asyncExec(() -> showPopupWindow(popup));
                return popup.view;
            } catch (Throwable failure) {
                return MemorySegment.NULL;
            }
        }
        if (parent != null && parent.events != null) {
            String url = "about:blank";
            try {
                MemorySegment req = ObjC.call0(action, "request");
                String requested = ObjC.javaString(ObjC.call0(ObjC.call0(req, "URL"), "absoluteString"));
                if (requested != null && !requested.isBlank()) url = requested;
            } catch (Throwable ignored) {}
            // Plain target=_blank/window.open without window features follows
            // Chrome's tab model; sized OAuth popups keep the native opener.
            parent.events.event(parent.token, 7, url, "");
        }
        return MemorySegment.NULL;
    }

    private static boolean isWindowedPopup(MemorySegment features) {
        try {
            if (features == null || features.address() == 0) return false;
            for (String sel : new String[]{"width", "height"}) {
                MemorySegment v = ObjC.call0(features, sel);
                if (v != null && v.address() != 0 && ObjC.callDouble(v, "doubleValue") > 0) return true;
            }
        } catch (Throwable ignored) {}
        return false;
    }

    /** Test-only, non-secret popup URL/title diagnostics; no DOM/cookies. */
    public static String popupDiagnosticsForTesting() {
        if (System.getenv("RIGEL_WK_LIFECYCLE_TEST") == null) return "";
        StringBuilder out = new StringBuilder();
        for (WebView popup : POPUPS.values()) {
            try {
                if (out.length() > 0) out.append(" || ");
                out.append(ObjC.javaString(ObjC.call0(ObjC.call0(popup.view, "URL"), "absoluteString")))
                        .append(" | title=").append(ObjC.javaString(ObjC.call0(popup.view, "title")));
            } catch (Throwable ignored) {}
        }
        return out.toString();
    }

    private static void showPopupWindow(WebView popup) {
        if (popup == null || popup.destroyed || popup.window != null) return;
        try {
            MemorySegment alloc = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("NSWindow"), ObjC.sel("alloc"));
            MethodHandle init = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ObjC.CGRect, ValueLayout.JAVA_LONG,
                            ValueLayout.JAVA_LONG, ValueLayout.JAVA_BOOLEAN));
            popup.window = (MemorySegment) init.invoke(alloc,
                    ObjC.sel("initWithContentRect:styleMask:backing:defer:"),
                    ObjC.rect(ObjC.GLOBAL, 0, 0, 1050, 720), 15L, 0L, false);
            ObjC.callVoid(popup.window, "setTitle:", ObjC.nsString("Rigel"));
            ObjC.callVoidBool(popup.window, "setReleasedWhenClosed:", false);
            ObjC.callVoidInt(popup.window, "setSharingType:",
                    System.getenv("RIGEL_DIAGNOSTIC_CAPTURE") != null ? 1 : 0);
            ObjC.callVoid(popup.window, "setDelegate:", popup.controller);
            MemorySegment content = ObjC.call0(popup.window, "contentView");
            ObjC.callVoid(content, "addSubview:", popup.view);
            ObjC.callVoid(popup.window, "center");
            ObjC.callVoid(popup.window, "makeKeyAndOrderFront:", MemorySegment.NULL);
            MacWindowCaptureProtection.protectNativeWindow(popup.window.address(),
                    ObjC.callLong(popup.window, "windowNumber"));
        } catch (Throwable failure) {
            deferDestroyPopup(popup);
        }
    }

    public static void popupWindowWillClose(MemorySegment self, MemorySegment cmd,
                                            MemorySegment notification) {
        WebView popup = owner(self);
        if (popup != null && popup.popup) deferDestroyPopup(popup);
    }

    private static void deferDestroyPopup(WebView popup) {
        if (popup == null) return;
        org.eclipse.swt.widgets.Display display = org.eclipse.swt.widgets.Display.getDefault();
        if (!display.isDisposed()) display.asyncExec(() -> destroyPopup(popup));
    }

    private static void destroyPopup(WebView popup) {
        if (popup == null || popup.destroyed) return;
        popup.destroyed = true;
        if (popup.view != null) POPUPS.remove(popup.view.address());
        if (popup.controller != null)
            DelegateRegistry.BY_CONTROLLER.remove(popup.controller.address());
        try {
            if (popup.view != null) {
                ObjC.callVoid(popup.view, "stopLoading");
                ObjC.callVoid(popup.view, "setNavigationDelegate:", MemorySegment.NULL);
                ObjC.callVoid(popup.view, "setUIDelegate:", MemorySegment.NULL);
                ObjC.callVoid(popup.view, "removeFromSuperview");
            }
            if (popup.window != null) ObjC.callVoid(popup.window, "close");
        } catch (Throwable ignored) {
        } finally {
            releaseOwned(popup.view);
            releaseOwned(popup.window);
            releaseOwned(popup.controller);
        }
    }

    public static void processTerminated(MemorySegment self, MemorySegment cmd, MemorySegment webView) {
        WebView w = owner(self);
        if (w == null || w.events == null) return;
        String url = ObjC.javaString(ObjC.call0(ObjC.call0(webView, "URL"), "absoluteString"));
        w.events.event(w.token, 6, url, "");
        boolean hidden = false;
        try {
            MemorySegment window = ObjC.call0(webView, "window");
            hidden = window == null || window.address() == 0
                    || ObjC.callBool(webView, "isHiddenOrHasHiddenAncestor");
        } catch (Throwable ignored) {}
        long now = System.currentTimeMillis();
        var history = TERMINATIONS.computeIfAbsent(webView.address(), k -> new java.util.ArrayDeque<>());
        while (!history.isEmpty() && now - history.peekFirst() > 60_000) history.removeFirst();
        history.addLast(now);
        if (!hidden) {
            if (history.size() <= 3) {
                long delay = 250L * (1L << Math.min(2, history.size() - 1));
                final long target = webView.address();
                // WKWebView is main-thread-only. A raw sleeping Java thread used
                // to call reload off-thread; use the SWT/AppKit event loop.
                org.eclipse.swt.widgets.Display display = org.eclipse.swt.widgets.Display.getDefault();
                if (!display.isDisposed()) display.timerExec((int) delay, () -> {
                    try {
                        WebView current = HANDLES.values().stream()
                                .filter(v -> v.view != null && v.view.address() == target)
                                .findFirst().orElse(null);
                        if (current != null && !current.destroyed)
                            ObjC.callVoid(current.view, "reload");
                    } catch (Throwable ignored) {}
                });
            } else {
                w.events.event(w.token, 3, url, "Web content process repeatedly crashed; automatic reload stopped");
            }
        }
    }

    // ── WKUI dialogs + close parity ──────────────────────────────────────

    /** Mirrors RigelWKWebView.m webViewDidClose: emit CLOSED (type 5) on the
     *  owning view's event stream; TabManager closes the tab (popup or
     *  dedicated) via RigelBrowser's native-closed listeners. */
    public static void webViewDidClose(MemorySegment self, MemorySegment cmd, MemorySegment webView) {
        WebView w = owner(self);
        if (w != null && w.popup) { deferDestroyPopup(w); return; }
        if (w != null && w.events != null && !w.destroyed)
            w.events.event(w.token, 5, "", ""); // MacWKWebView.CLOSED
    }

    public static void runJavaScriptAlert(MemorySegment self, MemorySegment cmd, MemorySegment webView,
                                          MemorySegment message, MemorySegment frame, MemorySegment completion) {
        try {
            MemorySegment alert = ObjC.allocInit(ObjC.cls("NSAlert"));
            ObjC.callVoid(alert, "setMessageText:", ObjC.nsString(safeString(ObjC.javaString(message))));
            ObjC.callVoidInt(alert, "setAlertStyle:", 2); // NSAlertStyleWarning
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("OK"));
            ObjC.callInt(alert, "runModal");
            invokeBlock(completion);
        } catch (Throwable t) {
            System.err.println("[ffm] JS alert failed: " + t);
            invokeBlock(completion);
        }
    }

    public static void runJavaScriptConfirm(MemorySegment self, MemorySegment cmd, MemorySegment webView,
                                            MemorySegment message, MemorySegment frame, MemorySegment completion) {
        try {
            MemorySegment alert = ObjC.allocInit(ObjC.cls("NSAlert"));
            ObjC.callVoid(alert, "setMessageText:", ObjC.nsString(safeString(ObjC.javaString(message))));
            ObjC.callVoidInt(alert, "setAlertStyle:", 2);
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("OK"));
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("Cancel"));
            int result = ObjC.callInt(alert, "runModal");
            invokeBlock(completion, result == 1000); // NSAlertFirstButtonReturn
        } catch (Throwable t) {
            System.err.println("[ffm] JS confirm failed: " + t);
            invokeBlock(completion, false);
        }
    }

    public static void runJavaScriptTextInput(MemorySegment self, MemorySegment cmd, MemorySegment webView,
                                              MemorySegment prompt, MemorySegment defaultText,
                                              MemorySegment frame, MemorySegment completion) {
        try {
            MemorySegment alert = ObjC.allocInit(ObjC.cls("NSAlert"));
            ObjC.callVoid(alert, "setMessageText:", ObjC.nsString(safeString(ObjC.javaString(prompt))));
            ObjC.callVoidInt(alert, "setAlertStyle:", 2);
            MemorySegment field = (MemorySegment) ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.ADDRESS, ObjC.CGRect))
                    .invoke(ObjC.sendAddress(0).invoke(ObjC.cls("NSTextField"), ObjC.sel("alloc")),
                            ObjC.sel("initWithFrame:"), ObjC.rect(ObjC.GLOBAL, 0, 0, 320, 24));
            ObjC.callVoid(field, "setStringValue:", ObjC.nsString(safeString(ObjC.javaString(defaultText))));
            ObjC.callVoid(alert, "setAccessoryView:", field);
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("OK"));
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("Cancel"));
            int result = ObjC.callInt(alert, "runModal");
            String text = "";
            if (result == 1000) text = safeString(ObjC.javaString(ObjC.call0(field, "stringValue")));
            invokeBlock(completion, ObjC.nsString(text));
        } catch (Throwable t) {
            System.err.println("[ffm] JS text input failed: " + t);
            invokeBlock(completion, ObjC.nsString(""));
        }
    }

    /** AVCaptureDevice + user decisionBlock. Never sleep on the WK/AppKit
     *  thread: notDetermined is allowed through to macOS's own capture prompt,
     *  and explicitly denied/restricted camera+mic is denied immediately. */
    private record PermissionRequest(String origin, MemorySegment block, boolean incognito) {}
    private static final java.util.ArrayDeque<PermissionRequest> PERMISSION_QUEUE = new java.util.ArrayDeque<>();
    private static final java.util.Map<String, config.SitePermissions.Decision> INCOGNITO_DECISIONS = new java.util.HashMap<>();
    private static boolean permissionAlertShowing;

    public static void requestMediaCapture(MemorySegment self, MemorySegment cmd,
                                           MemorySegment origin, MemorySegment decisionBlock) {
        try {
            WebView view = owner(self);
            boolean incognito = view != null && view.incognito;
            String originKey = originKey(origin);
            if (systemCaptureDenied()) { invokeBlock(decisionBlock, 0L); return; }
            config.SitePermissions.Decision stored = incognito
                    ? INCOGNITO_DECISIONS.getOrDefault(originKey, config.SitePermissions.Decision.ASK)
                    : config.SitePermissions.get(originKey);
            if (stored == config.SitePermissions.Decision.ALLOW) { invokeBlock(decisionBlock, 1L); return; }
            if (stored == config.SitePermissions.Decision.DENY) { invokeBlock(decisionBlock, 0L); return; }
            PERMISSION_QUEUE.add(new PermissionRequest(originKey, copyBlock(decisionBlock), incognito));
            org.eclipse.swt.widgets.Display.getDefault().asyncExec(FFMWKWebView::showNextPermission);
        } catch (Throwable t) {
            System.err.println("[ffm] media capture request failed: " + t);
            invokeBlock(decisionBlock, 0L);
        }
    }

    private static volatile boolean avFoundationLoaded;

    private static void ensureAVFoundation() {
        if (avFoundationLoaded) return;
        try {
            SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/AVFoundation.framework/AVFoundation", ObjC.GLOBAL);
            avFoundationLoaded = true;
        } catch (Throwable ignored) {}
    }

    private static boolean systemCaptureDenied() {
        ensureAVFoundation();
        MemorySegment videoType = ObjC.nsString("vide");
        MemorySegment audioType = ObjC.nsString("soun");
        int video = ObjC.callInt(ObjC.cls("AVCaptureDevice"), "authorizationStatusForMediaType:", videoType);
        int audio = ObjC.callInt(ObjC.cls("AVCaptureDevice"), "authorizationStatusForMediaType:", audioType);
        boolean videoDenied = video == 1 || video == 2;
        boolean audioDenied = audio == 1 || audio == 2;
        return videoDenied && audioDenied;
    }

    private static String originKey(MemorySegment origin) {
        try {
            String scheme = ObjC.javaString(ObjC.call0(origin, "protocol"));
            String host = ObjC.javaString(ObjC.call0(origin, "host"));
            long port = ObjC.callLong(origin, "port");
            boolean defaultPort = (scheme.equalsIgnoreCase("https") && port == 443)
                    || (scheme.equalsIgnoreCase("http") && port == 80) || port <= 0;
            return config.SitePermissions.normalizeOrigin(scheme + "://" + host + (defaultPort ? "" : ":" + port));
        } catch (Throwable ignored) { return "unknown://origin"; }
    }

    private static void showNextPermission() {
        if (permissionAlertShowing) return;
        PermissionRequest request = PERMISSION_QUEUE.poll();
        if (request == null) return;
        permissionAlertShowing = true;
        long decision = 0;
        boolean remember = false;
        try {
            MemorySegment alert = ObjC.allocInit(ObjC.cls("NSAlert"));
            ObjC.callVoid(alert, "setMessageText:", ObjC.nsString("Allow camera and microphone?"));
            ObjC.callVoid(alert, "setInformativeText:", ObjC.nsString(request.origin()
                    + " wants to access your camera and microphone."));
            ObjC.callVoidInt(alert, "setAlertStyle:", 1);
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("Allow Once"));
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("Always Allow"));
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("Deny"));
            int result = ObjC.callInt(alert, "runModal");
            if (result == 1000) { decision = 1; remember = false; }
            else if (result == 1001) { decision = 1; remember = true; }
            else { decision = 0; remember = true; }
            ObjC.callVoid(alert, "release");
        } catch (Throwable failure) {
            decision = 0; remember = true;
        } finally {
            if (remember) {
                if (request.incognito()) INCOGNITO_DECISIONS.put(request.origin(),
                        decision == 1 ? config.SitePermissions.Decision.ALLOW : config.SitePermissions.Decision.DENY);
                else config.SitePermissions.set(request.origin(), decision == 1);
            }
            invokeBlock(request.block(), decision);
            releaseBlock(request.block());
            permissionAlertShowing = false;
            org.eclipse.swt.widgets.Display.getDefault().asyncExec(FFMWKWebView::showNextPermission);
        }
    }

    private static MemorySegment copyBlock(MemorySegment block) {
        try {
            return (MemorySegment) ObjC.LINKER.downcallHandle(
                    ObjC.LINKER.defaultLookup().find("_Block_copy").orElseThrow(),
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS)).invoke(block);
        } catch (Throwable failure) { throw new RuntimeException(failure); }
    }

    private static void releaseBlock(MemorySegment block) {
        try {
            ObjC.LINKER.downcallHandle(ObjC.LINKER.defaultLookup().find("_Block_release").orElseThrow(),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)).invoke(block);
        } catch (Throwable ignored) {}
    }

    private static String safeString(String s) { return s == null ? "" : s; }

    /** Invokes a void*-returning completion block (Objective-C blocks are
     *  id-typed, so the first descriptor arg is ADDRESS) with optional args.
     *  Never lets a failure leave a completion uncalled. */
    private static void invokeBlock(MemorySegment block) {
        try {
            ObjC.LINKER.downcallHandle(invokePtr(block),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS)).invoke(block);
        } catch (Throwable t) { System.err.println("[ffm] block invoke failed: " + t); }
    }

    private static void invokeBlock(MemorySegment block, boolean value) {
        try {
            ObjC.LINKER.downcallHandle(invokePtr(block),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN)).invoke(block, value);
        } catch (Throwable t) { System.err.println("[ffm] block invoke failed: " + t); }
    }

    private static void invokeBlock(MemorySegment block, long value) {
        try {
            ObjC.LINKER.downcallHandle(invokePtr(block),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.JAVA_LONG)).invoke(block, value);
        } catch (Throwable t) { System.err.println("[ffm] block invoke failed: " + t); }
    }

    private static void invokeBlock(MemorySegment block, MemorySegment value) {
        try {
            ObjC.LINKER.downcallHandle(invokePtr(block),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS)).invoke(block, value);
        } catch (Throwable t) { System.err.println("[ffm] block invoke failed: " + t); }
    }

    private static MemorySegment invokePtr(MemorySegment block) {
        return ObjC.blockInvoke(block);
    }

    public static void downloadStarted(long token, MemorySegment block,
                                       MemorySegment download, MemorySegment error) {
        try {
            WebView w = HANDLES.values().stream().filter(v -> v.token == token).findFirst().orElse(null);
            if (w == null || w.destroyed) return;
            if (download != null && download.address() != 0) {
                String id = "dl-" + w.downloadSeq.incrementAndGet();
                w.downloads.put(id, download);
                ObjC.callVoid(download, "setDelegate:", w.controller);
                if (w.events != null)
                    w.events.script(w.token, "rigelDownloadEvent",
                            downloadPayload(w, "started", id, download, ""));
                startProgressPoller(w, id, download);
            } else if (w.events != null) {
                w.events.script(w.token, "rigelDownloadEvent",
                        payload("failed", "", "", "", "", "0", "0", ObjC.javaString(error)));
            }
        } finally { ObjC.closeBlockSoon(block); }
    }

    private static String downloadPayload(WebView w, String event, String id,
                                          MemorySegment download, String extra) {
        String name = "", url = "", path = "";
        long completed = 0, total = 0;
        try {
            MemorySegment request = ObjC.call0(download, "originalRequest");
            MemorySegment nsUrl = ObjC.call0(request, "URL");
            url = ObjC.javaString(ObjC.call0(nsUrl, "absoluteString"));
            name = ObjC.javaString(ObjC.call0(nsUrl, "lastPathComponent"));
            MemorySegment progress = ObjC.call0(download, "progress");
            completed = (long) ObjC.callDouble(progress, "completedUnitCount");
            total = (long) ObjC.callDouble(progress, "totalUnitCount");
            if ("destination".equals(event) && w != null)
                path = w.destTargets.getOrDefault(id, "");
        } catch (Throwable ignored) {}
        return payload(event, id, name, url, path, String.valueOf(completed),
                String.valueOf(total), extra);
    }

    private static String payload(String... parts) {
        StringBuilder b = new StringBuilder();
        for (int i = 0; i < parts.length; i++) {
            if (i > 0) b.append('|');
            b.append(java.net.URLEncoder.encode(parts[i] == null ? "" : parts[i],
                    java.nio.charset.StandardCharsets.UTF_8));
        }
        return b.toString();
    }

    private static void startProgressPoller(WebView w, String id, MemorySegment download) {
        org.eclipse.swt.widgets.Display display = org.eclipse.swt.widgets.Display.getDefault();
        if (display.isDisposed()) return;
        Runnable[] poll = new Runnable[1];
        poll[0] = () -> {
            if (display.isDisposed() || w.destroyed || !w.downloads.containsKey(id)) return;
            try {
                MemorySegment progress = ObjC.call0(download, "progress");
                if (progress != null && progress.address() != 0 && w.events != null)
                    w.events.script(w.token, "rigelDownloadEvent",
                            downloadPayload(w, "progress", id, download, ""));
                display.timerExec(500, poll[0]);
            } catch (Throwable ignored) {}
        };
        display.timerExec(500, poll[0]);
    }

    private static String downloadId(WebView fallback, MemorySegment download) {
        if (fallback != null) {
            for (var e : fallback.downloads.entrySet())
                if (e.getValue().address() == download.address()) return e.getKey();
        }
        for (WebView w : HANDLES.values())
            for (var e : w.downloads.entrySet())
                if (e.getValue().address() == download.address()) return e.getKey();
        return "";
    }

    public static void downloadDecideDestination(MemorySegment self, MemorySegment cmd,
                                                  MemorySegment download, MemorySegment response,
                                                  MemorySegment filename, MemorySegment completion) {
        try {
            WebView w = owner(self);
            String id = downloadId(w, download);
            if (w != null && w.events != null)
                w.events.script(w.token, "rigelDownloadEvent",
                        downloadPayload(w, "destination", id, download, ""));
            String name = safeDownloadFileName(ObjC.javaString(filename));
            String dir = w == null ? System.getProperty("user.home") + "/Downloads" : w.downloadDirectory;
            java.nio.file.Path original = java.nio.file.Path.of(dir, name);
            // Dedupe: append " (N)" before the extension until free.
            java.nio.file.Path target = original;
            for (int n = 1; java.nio.file.Files.exists(target) && n <= 1000; n++) {
                String base = original.toString();
                int dot = base.lastIndexOf('.');
                int sep = base.lastIndexOf('/');
                if (dot > sep && dot > 0) target = java.nio.file.Path.of(base.substring(0, dot) + " (" + n + ")" + base.substring(dot));
                else target = java.nio.file.Path.of(base + " (" + n + ")");
            }
            java.nio.file.Files.createDirectories(target.getParent());
            if (w != null) w.destTargets.put(id, target.toString());
            // Ask-before: modal Yes/No alert; on No still complete with nil
            // (WebKit reports "cancelled" — same as native cancel path).
            if (w != null && w.askBeforeDownload && !showAskBeforeDownloadDialog(name)) {
                invokeDestination(completion, null);
                return;
            }
            invokeDestination(completion, target.toString());
        } catch (Throwable failure) {
            // A failed path/dialog must still answer WebKit or its download
            // state machine can remain stuck waiting for the destination.
            invokeDestination(completion, null);
        }
    }

    /** Basename only: websites must never choose an absolute/relative path or
     *  control characters outside Rigel's selected download directory. */
    static String safeDownloadFileName(String proposed) {
        String name = proposed == null ? "" : proposed.replace('\\', '/');
        int slash = name.lastIndexOf('/');
        if (slash >= 0) name = name.substring(slash + 1);
        StringBuilder clean = new StringBuilder(name.length());
        for (int i = 0; i < name.length(); i++) {
            char c = name.charAt(i);
            clean.append(c < 0x20 || c == 0x7f ? '_' : c);
        }
        name = clean.toString().trim();
        if (name.isBlank() || ".".equals(name) || "..".equals(name)) name = "download";
        // APFS's common 255-byte filename ceiling is handled conservatively;
        // retain the extension when trimming very long server-provided names.
        if (name.codePointCount(0, name.length()) > 180) {
            int dot = name.lastIndexOf('.');
            String ext = dot > 0 && name.length() - dot <= 16 ? name.substring(dot) : "";
            int keep = Math.max(1, 180 - ext.codePointCount(0, ext.length()));
            name = name.substring(0, name.offsetByCodePoints(0, keep)) + ext;
        }
        return name;
    }

    private static boolean showAskBeforeDownloadDialog(String fileName) {
        try {
            MemorySegment alert = ObjC.allocInit(ObjC.cls("NSAlert"));
            ObjC.callVoid(alert, "setMessageText:", ObjC.nsString("Download " + safeString(fileName) + "?"));
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("Yes"));
            ObjC.callVoid(alert, "addButtonWithTitle:", ObjC.nsString("No"));
            int result = ObjC.callInt(alert, "runModal");
            return result == 1000; // NSAlertFirstButtonReturn
        } catch (Throwable t) {
            System.err.println("[ffm] ask-before dialog failed: " + t);
            return false; // fail closed: do not write without the user's answer
        }
    }

    private static void invokeDestination(MemorySegment completion, String path) {
        try {
            MemorySegment url = path == null
                    ? MemorySegment.NULL
                    : (MemorySegment) ObjC.sendAddress(1).invoke(ObjC.cls("NSURL"),
                            ObjC.sel("fileURLWithPath:"), ObjC.nsString(path));
            invokeBlock(completion, url);
        } catch (Throwable t) { System.err.println("[ffm] destination invoke failed: " + t); }
    }

    public static void downloadFinished(MemorySegment self, MemorySegment cmd, MemorySegment download) {
        WebView w = owner(self);
        String id = downloadId(w, download);
        if (w != null && w.events != null)
            w.events.script(w.token, "rigelDownloadEvent",
                    downloadPayload(w, "finished", id, download, ""));
        if (w != null) w.downloads.remove(id);
    }

    public static void downloadFailed(MemorySegment self, MemorySegment cmd, MemorySegment download,
                                       MemorySegment error, MemorySegment resumeData) {
        WebView w = owner(self);
        String id = downloadId(w, download);
        if (w != null && w.events != null)
            w.events.script(w.token, "rigelDownloadEvent",
                    downloadPayload(w, "failed", id, download, ObjC.javaString(error)));
        if (w != null) w.downloads.remove(id);
    }

    public static boolean returnYes(MemorySegment self, MemorySegment cmd) { return true; }
    public static boolean returnYesArg(MemorySegment self, MemorySegment cmd, MemorySegment event) { return true; }
    public static void noOp(MemorySegment self, MemorySegment cmd) {}
}

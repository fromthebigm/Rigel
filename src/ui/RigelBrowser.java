package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.browser.Browser;
import org.eclipse.swt.browser.BrowserFunction;
import org.eclipse.swt.browser.LocationAdapter;
import org.eclipse.swt.browser.LocationEvent;
import org.eclipse.swt.browser.ProgressAdapter;
import org.eclipse.swt.browser.ProgressEvent;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.widgets.Composite;
import org.eclipse.swt.widgets.Menu;

import java.net.URLDecoder;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ConcurrentHashMap;
import java.util.function.BiConsumer;

/**
 * Backend-neutral browser control used by Rigel.
 *
 * On macOS the default backend is Apple's modern WKWebView. The original SWT
 * Browser is available only when explicitly requested with
 * -Drigel.browser.backend=swt; Rigel never silently downgrades renderers.
 */
public final class RigelBrowser extends Composite {

    static final int PROXY_DIRECT = 0;
    static final int PROXY_HTTP = 1;
    static final int PROXY_SOCKS5 = 2;

    private static final java.util.concurrent.atomic.AtomicBoolean BACKEND_REPORTED =
            new java.util.concurrent.atomic.AtomicBoolean();

    static final String KEY_EDIT_SAFETY_JS =
            "document.addEventListener('keydown',function(e){"
            + "if(e.key!=='Backspace'&&e.key!=='Delete')return;"
            + "var a=document.activeElement;"
            + "var ed=!!a&&(a.isContentEditable||a.tagName==='INPUT'||a.tagName==='TEXTAREA'"
            + "||a.tagName==='SELECT'||a.getAttribute('contenteditable')==='true');"
            + "if(!ed){e.preventDefault();e.stopPropagation();}"
            + "},true);";

    public enum EditAction {
        // Indices match FFMWKWebView.editAction selector table:
        // 0 undo:, 1 redo:, 2 cut:, 3 copy:, 4 paste:, 5 selectAll:, 6 delete:
        UNDO(0, "undo"),
        REDO(1, "redo"),
        CUT(2, "cut"),
        COPY(3, "copy"),
        PASTE(4, "paste"),
        SELECT_ALL(5, "selectAll"),
        DELETE(6, "delete");

        final int nativeCode;
        final String command;

        EditAction(int nativeCode, String command) {
            this.nativeCode = nativeCode;
            this.command = command;
        }
    }

    public interface LocationListener {
        default boolean changing(String location) { return true; }
        default void changed(String location) {}
    }

    public interface ProgressListener {
        default void changed(int current, int total) {}
        default void completed() {}
    }

    @FunctionalInterface public interface TitleListener { void changed(String title); }
    @FunctionalInterface public interface ScriptFunction { Object call(Object[] arguments); }
    @FunctionalInterface public interface OpenHandler { RigelBrowser open(String initialUrl); }
    @FunctionalInterface public interface CloseHandler { void close(); }

    private enum Backend { WKWEBVIEW, SWT }

    private final List<LocationListener> locationListeners = new ArrayList<>();
    private final List<ProgressListener> progressListeners = new ArrayList<>();
    private final List<TitleListener> titleListeners = new ArrayList<>();
    private final Map<String, ScriptFunction> scriptFunctions = new ConcurrentHashMap<>();

    private Backend backend;
    private MacWKWebView wkWebView;
    private Browser swtBrowser;
    private OpenHandler openHandler;
    private CloseHandler closeHandler;
    private final List<Runnable> nativeClosedListeners = new java.util.concurrent.CopyOnWriteArrayList<>();
    private String currentUrl = "about:blank";
    private String currentTitle = "";
    private boolean contentProcessReloadPending;
    private boolean lastEditActionNative;
    private final boolean incognito = ui.wk.FFMWKWebView.INCOGNITO_MODE_FOR_BROWSER();
    public static void configureIncognito(boolean enabled) {
        ui.wk.FFMWKWebView.configureIncognito(enabled);
    }

    public boolean isIncognito() { return incognito; }

    public static void clearIncognitoDataStore() { ui.wk.FFMWKWebView.clearIncognitoStore(); }

    public RigelBrowser(Composite parent, int style) {
        super(parent, style);
        setLayout(new FillLayout());

        String requested = System.getProperty("rigel.browser.backend", "wk").trim().toLowerCase();
        if (requested.equals("swt")) {
            createSwtBackend();
            return;
        }

        if (SWT.getPlatform().equals("cocoa")) {
            try {
                wkWebView = new MacWKWebView(this, SWT.NONE, new MacWKWebView.Delegate() {
                    @Override public void onNativeEvent(int type, String first, String second) {
                        handleNativeEvent(type, first, second);
                    }
                    @Override public void onScriptMessage(String name, String payload) {
                        handleScriptMessage(name, payload);
                    }
                    @Override public boolean shouldAllowNavigation(String url) {
                        return shouldAllowNavigationTo(url);
                    }
                });
                backend = Backend.WKWEBVIEW;
                reportBackend("WKWebView");
                // WebKit can still give Backspace/Delete a default "go back /
                // close" meaning when the page focus is not an editable field.
                // Kill that default only for non-editable focus so Delete on a
                // normal page (e.g. Poople's delete button) never exits the
                // tab, while text fields/contenteditable still delete normally.
                installClipboardPayloadHandler();
                addDocumentStartScript(KEY_EDIT_SAFETY_JS);
                return;
            } catch (Throwable failure) {
                throw new IllegalStateException(
                        "WKWebView could not start. Rigel did not fall back to the legacy renderer: "
                                + safeMessage(failure), failure);
            }
        }

        createSwtBackend();
    }

    private void installClipboardPayloadHandler() {
        addScriptFunction("rigelClipboardImageData", args -> {
            if (args == null || args.length == 0 || args[0] == null) return Boolean.FALSE;
            return ClipboardSupport.writePayload(getDisplay(), args[0].toString());
        });
    }

    private void createSwtBackend() {
        swtBrowser = new Browser(this, SWT.NONE);
        backend = Backend.SWT;
        reportBackend("SWT legacy WebView (explicit)");
        installClipboardPayloadHandler();

        swtBrowser.addLocationListener(new LocationAdapter() {
            @Override public void changing(LocationEvent event) {
                for (LocationListener listener : List.copyOf(locationListeners)) {
                    if (!listener.changing(event.location)) {
                        event.doit = false;
                        return;
                    }
                }
            }
            @Override public void changed(LocationEvent event) {
                currentUrl = safe(event.location);
                fireLocationChanged(currentUrl);
            }
        });
        swtBrowser.addTitleListener(event -> {
            currentTitle = safe(event.title);
            fireTitleChanged(currentTitle);
        });
        swtBrowser.addProgressListener(new ProgressAdapter() {
            @Override public void changed(ProgressEvent event) {
                for (ProgressListener listener : List.copyOf(progressListeners))
                    listener.changed(event.current, event.total);
            }
            @Override public void completed(ProgressEvent event) {
                for (ProgressListener listener : List.copyOf(progressListeners)) listener.completed();
            }
        });
        swtBrowser.addOpenWindowListener(event -> {
            if (openHandler == null) return;
            RigelBrowser popup = openHandler.open("about:blank");
            if (popup != null && popup.swtBrowser != null) {
                event.required = true;
                event.browser = popup.swtBrowser;
            }
        });
        swtBrowser.addCloseWindowListener(event -> {
            if (closeHandler != null) closeHandler.close();
        });
    }

    public String getBackendName() {
        return backend == Backend.WKWEBVIEW ? "wkwebview" : "swt-webview";
    }

    public boolean usesNativeDownloads() {
        return backend == Backend.WKWEBVIEW;
    }

    public void configureDownloads(String directory, boolean askBeforeDownload) {
        if (backend == Backend.WKWEBVIEW && wkWebView != null)
            wkWebView.setDownloadOptions(directory, askBeforeDownload);
    }

    public boolean cancelDownload(String identifier) {
        return backend == Backend.WKWEBVIEW && wkWebView != null
                && wkWebView.cancelDownload(identifier);
    }

    private static void reportBackend(String name) {
        if (BACKEND_REPORTED.compareAndSet(false, true))
            System.out.println("[Rigel] Renderer: " + name);
    }

    public static void configureProxyPort(int proxyPort) {
        configureProxy(proxyPort, PROXY_HTTP);
    }

    public static void configureProxy(int proxyPort, int proxyMode) {
        int port = Math.max(0, proxyPort);
        int mode = port == 0 ? PROXY_DIRECT : proxyMode;
        // Diagnostic escape hatch (aitest.sh A/B runs): route WKWebView
        // directly, bypassing Rigel's loopback proxy chain entirely.
        if ("1".equals(System.getenv("RIGEL_PROXY_DIRECT"))) {
            port = 0;
            mode = PROXY_DIRECT;
        }
        System.setProperty("rigel.proxy.port", Integer.toString(port));
        System.setProperty("rigel.proxy.mode", Integer.toString(mode));
        String requested = System.getProperty("rigel.browser.backend", "wk").trim();
        if (SWT.getPlatform().equals("cocoa") && !requested.equalsIgnoreCase("swt")) {
            try {
                MacWKWebView.setProxy(port, mode);
            } catch (Throwable failure) {
                System.err.println("[Rigel] Could not update WK proxy route: "
                        + safeMessage(failure));
            }
        }
    }

    public static void configureAv1NormalizationAllSites(boolean enabled) {
        String requested = System.getProperty("rigel.browser.backend", "wk").trim();
        if (SWT.getPlatform().equals("cocoa") && !requested.equalsIgnoreCase("swt")) {
            try {
                MacWKWebView.setAv1NormalizationAllSites(enabled);
            } catch (Throwable failure) {
                System.err.println("[Rigel] Could not update AV1 compatibility mode: "
                        + safeMessage(failure));
            }
        }
    }

    public static void configureContentBlocking(boolean enabled) {
        String requested = System.getProperty("rigel.browser.backend", "wk").trim();
        if (SWT.getPlatform().equals("cocoa") && !requested.equalsIgnoreCase("swt")) {
            try {
                MacWKWebView.setContentBlocking(enabled);
            } catch (Throwable failure) {
                System.err.println("[Rigel] Could not update WebKit content blocking: "
                        + safeMessage(failure));
            }
        }
    }

    public boolean setUrl(String url) {
        if (url == null || url.isBlank()) return false;
        if (!shouldAllowNavigationTo(url)) return false;
        return backend == Backend.WKWEBVIEW ? wkWebView.loadUrl(url) : swtBrowser.setUrl(url);
    }

    public boolean setText(String html, boolean trusted) {
        return backend == Backend.WKWEBVIEW ? wkWebView.loadHtml(html) : swtBrowser.setText(html, trusted);
    }

    public boolean execute(String javascript) {
        if (javascript == null || isDisposed()) return false;
        return backend == Backend.WKWEBVIEW
                ? wkWebView.execute(javascript)
                : swtBrowser.execute(javascript);
    }

    /** Installs a document-start script in every frame of future WK pages. */
    public boolean addDocumentStartScript(String javascript) {
        if (javascript == null || javascript.isBlank() || isDisposed()) return false;
        // SWT has no equivalent persistent all-frame hook. Its fallback is
        // injected after each completed navigation by TabManager.
        return backend != Backend.WKWEBVIEW || wkWebView.addDocumentStartScript(javascript);
    }

    public boolean performEditAction(EditAction action) {
        if (action == null || isDisposed()) return false;
        lastEditActionNative = false;
        if (backend == Backend.WKWEBVIEW && wkWebView.performNativeEditAction(action.nativeCode)) {
            lastEditActionNative = true;
            return true;
        }
        // Fallback only when the native responder cannot perform the action.
        if (action == EditAction.COPY) return copySelectionToClipboard(false);
        if (action == EditAction.CUT) return copySelectionToClipboard(true);
        if (action == EditAction.PASTE) return ClipboardSupport.paste(getDisplay(), this);
        if (action == EditAction.SELECT_ALL) return selectAllContent();
        if (action == EditAction.UNDO) return undoOrRedo(false);
        if (action == EditAction.REDO) return undoOrRedo(true);
        return execute("try{document.execCommand('" + action.command + "');}catch(e){}");
    }

    boolean lastEditActionWasNativeForTesting() { return lastEditActionNative; }

    /** Select the focused field's value, contenteditable contents, or document. */
    public boolean selectAllContent() {
        if (isDisposed()) return false;
        return execute("(function(){var el=document.activeElement;"
                + "if(el&&(el.tagName==='INPUT'||el.tagName==='TEXTAREA')){el.focus();el.select();return true;}"
                + "if(el&&el.isContentEditable){try{var r=document.createRange();r.selectNodeContents(el);"
                + "var s=getSelection();s.removeAllRanges();s.addRange(r);return true;}catch(e){}}"
                + "try{return document.execCommand('selectAll');}catch(e){return false;}})()");
    }

    /** WK's native undo stack is document-scoped; focus the active field first
     *  so Cmd+Z / Cmd+Shift+Z act on the user's current edit, not stale chrome. */
    public boolean undoOrRedo(boolean redo) {
        if (isDisposed()) return false;
        return execute("try{document.execCommand('" + (redo ? "redo" : "undo") + "');}catch(e){}");
    }

    /** Copy selected text/images through the page session and native SWT
     *  clipboard. With cut=true, deletion happens only after the copy payload
     *  has been handed to Java, including asynchronous remote-image fetches. */
    public boolean copySelectionToClipboard(boolean cut) {
        if (isDisposed()) return false;
        String script = """
(function(){
  var CUT=__CUT__;
  function b64(s){return btoa(unescape(encodeURIComponent(String(s==null?'':s))))}
  function post(p){try{if(window.webkit&&window.webkit.messageHandlers&&window.webkit.messageHandlers.rigelClipboardImageData){window.webkit.messageHandlers.rigelClipboardImageData.postMessage(p);return true}if(typeof window.rigelClipboardImageData==='function')return window.rigelClipboardImageData(p)}catch(e){}return false}
  function inputChanged(el){try{el.dispatchEvent(new InputEvent('input',{bubbles:true,inputType:'deleteByCut'}))}catch(e){el.dispatchEvent(new Event('input',{bubbles:true}))}}
  function deleteRange(r){if(!CUT||!r)return;try{r.deleteContents();if(document.activeElement)inputChanged(document.activeElement)}catch(e){}}
  var active=document.activeElement;
  if(active&&(active.tagName==='INPUT'||active.tagName==='TEXTAREA')){
    var s=active.selectionStart,e=active.selectionEnd;
    if(typeof s==='number'&&typeof e==='number'&&s!==e){
      post('text:'+b64(active.value.substring(s,e)));
      if(CUT){active.setRangeText('',s,e,'end');inputChanged(active)}
      return true;
    }
  }
  var sel=window.getSelection(),text=sel?String(sel):'';
  var range=sel&&sel.rangeCount?sel.getRangeAt(0):null,img=null;
  if(range){try{var box=document.createElement('div');box.appendChild(range.cloneContents());img=box.querySelector('img')}catch(e){}}
  if(!img&&active&&active.tagName==='IMG')img=active;
  if(img){
    var src=img.currentSrc||img.src||'';if(!src)return false;
    function send(url){post((text?'both:'+b64(text)+'|':'image:')+url);deleteRange(range)}
    if(src.indexOf('data:')===0){send(src);return true}
    fetch(src,{credentials:'include'}).then(function(r){if(!r.ok)throw new Error('image');return r.blob()}).then(function(blob){
      return new Promise(function(resolve){var reader=new FileReader();reader.onloadend=function(){resolve(reader.result)};reader.onerror=function(){resolve('')};reader.readAsDataURL(blob)})
    }).then(function(url){if(url)send(url)}).catch(function(){});
    return true;
  }
  if(text){post('text:'+b64(text));deleteRange(range);return true}
  return false;
})()
""".replace("__CUT__", String.valueOf(cut));
        return execute(script);
    }

    /** Immediate plain-text paste for WK on an unbundled Java responder path.
     *  execCommand('paste') is blocked and Cocoa may show a separate Paste
     *  affordance; inserting clipboard text locally avoids both. */
    public boolean pastePlainText(String text) {
        if (text == null || isDisposed()) return false;
        String script = "(function(){var text=" + jsLiteral(text) + ";"
                + "var el=document.activeElement;if(!el)return false;"
                + "try{var before=new InputEvent('beforeinput',{bubbles:true,cancelable:true,"
                + "inputType:'insertFromPaste',data:text});if(!el.dispatchEvent(before))return false;}catch(e){}"
                + "if((el.tagName==='TEXTAREA'||el.tagName==='INPUT')&&!el.readOnly&&!el.disabled){"
                + "try{var s=el.selectionStart,en=el.selectionEnd;"
                + "if(typeof s!=='number')s=el.value.length;if(typeof en!=='number')en=s;"
                + "el.setRangeText(text,s,en,'end');"
                + "}catch(e){el.value+=text;}"
                + "try{el.dispatchEvent(new InputEvent('input',{bubbles:true,"
                + "inputType:'insertFromPaste',data:text}));}catch(e){el.dispatchEvent(new Event('input',{bubbles:true}));}"
                + "return true;}"
                + "if(el.isContentEditable){try{return document.execCommand('insertText',false,text);}catch(e){return false;}}"
                + "return false;})()";
        return execute(script);
    }

    /** Paste a real image File in the page's paste event, with a
     *  contenteditable image fallback for pages without a file handler. */
    public boolean pasteImageData(String mimeType, String base64) {
        if (isDisposed() || base64 == null || base64.isBlank()) return false;
        String mime = mimeType == null || mimeType.isBlank() ? "image/png" : mimeType;
        String script = "(function(){var el=document.activeElement;if(!el)return false;"
                + "var raw=atob('" + base64 + "'),bytes=new Uint8Array(raw.length);"
                + "for(var i=0;i<raw.length;i++)bytes[i]=raw.charCodeAt(i);"
                + "var file=new File([bytes],'pasted-image.png',{type:'" + mime + "'}),dt=null;"
                + "try{dt=new DataTransfer();dt.items.add(file);}catch(e){}"
                + "if(el.tagName==='INPUT'&&el.type==='file'&&dt){try{el.files=dt.files;"
                + "el.dispatchEvent(new Event('change',{bubbles:true}));return true;}catch(e){}}"
                + "if(dt){try{var ev=new Event('paste',{bubbles:true,cancelable:true});"
                + "Object.defineProperty(ev,'clipboardData',{value:dt});"
                + "if(!el.dispatchEvent(ev))return true;}catch(e){}}"
                + "if(el.isContentEditable||document.designMode==='on'){try{return document.execCommand('insertHTML',false,"
                + "'<img src=\"data:" + mime + ";base64," + base64 + "\" style=\"max-width:100%\">');}catch(e){}}"
                + "return false;})()";
        return execute(script);
    }

    private static String jsLiteral(String value) {
        StringBuilder out = new StringBuilder(value.length() + 16).append('"');
        for (int i = 0; i < value.length(); i++) {
            char c = value.charAt(i);
            switch (c) {
                case '"' -> out.append("\\\"");
                case '\\' -> out.append("\\\\");
                case '\n' -> out.append("\\n");
                case '\r' -> out.append("\\r");
                case '\t' -> out.append("\\t");
                case '\u2028' -> out.append("\\u2028");
                case '\u2029' -> out.append("\\u2029");
                default -> {
                    if (c < 0x20) out.append(String.format("\\u%04x", (int) c));
                    else out.append(c);
                }
            }
        }
        return out.append('"').toString();
    }

    public void evaluateAsync(String javascript, BiConsumer<Object, Throwable> completion) {
        if (backend == Backend.WKWEBVIEW) {
            String wrapped = "(function(){" + javascript + "})()";
            wkWebView.evaluateAsync(wrapped, (value, error) -> {
                completion.accept(value, error == null || error.isBlank()
                        ? null : new IllegalStateException(error));
            });
        } else {
            // SWT's Browser.evaluate has no block scoping: statements that
            // start with top-level `return` (all our callers use this form)
            // would be a SyntaxError without the wrap the WK path applies.
            try { completion.accept(swtBrowser.evaluate("(function(){" + javascript + "})()"), null); }
            catch (Throwable failure) { completion.accept(null, failure); }
        }
    }

    /** Lets the window's vibrancy material show through (rigel://home only). */
    public void setTransparent(boolean transparent) {
        if (backend == Backend.WKWEBVIEW && wkWebView != null && !wkWebView.isDisposed())
            wkWebView.setTransparent(transparent);
    }

    /** WK-only: PNG snapshot (alpha preserved) used by the visual smoke test. */
    public boolean snapshot(String path) {
        return backend == Backend.WKWEBVIEW && wkWebView != null
                && !wkWebView.isDisposed() && wkWebView.snapshot(path);
    }

    /**
     * Applies WebKit-native page zoom when the running WebKit supports it.
     * Returns false when the caller must fall back to CSS zoom.
     */
    public boolean setPageZoom(double zoom) {
        return backend == Backend.WKWEBVIEW && wkWebView != null && !wkWebView.isDisposed()
                && wkWebView.setPageZoom(zoom);
    }

    public void back() { if (backend == Backend.WKWEBVIEW) wkWebView.back(); else swtBrowser.back(); }
    public void forward() { if (backend == Backend.WKWEBVIEW) wkWebView.forward(); else swtBrowser.forward(); }
    public void reload() { if (backend == Backend.WKWEBVIEW) wkWebView.reload(); else swtBrowser.refresh(); }
    public void reloadIgnoringCache() {
        if (backend == Backend.WKWEBVIEW) wkWebView.reloadFromOrigin();
        else swtBrowser.execute("try{window.location.reload(true);}catch(e){window.location.reload();}");
    }
    public void stop() { if (backend == Backend.WKWEBVIEW) wkWebView.stopLoading(); else swtBrowser.stop(); }

    public boolean setMuted(boolean muted) {
        if (isDisposed()) return false;
        if (backend == Backend.WKWEBVIEW) return wkWebView.setMuted(muted);
        return execute("try{document.querySelectorAll('video,audio').forEach(function(m){m.muted="
                + muted + ";});}catch(e){}");
    }

    /** Reload a background WKWebView whose content process was reclaimed. */
    void resumeAfterContentProcessTermination() {
        if (backend != Backend.WKWEBVIEW || !contentProcessReloadPending || isDisposed()) return;
        contentProcessReloadPending = false;
        wkWebView.reload();
    }

    boolean simulateContentProcessTerminationForTesting() {
        return backend == Backend.WKWEBVIEW
                && wkWebView.simulateContentProcessTerminationForTesting();
    }

    boolean isContentProcessReloadPendingForTesting() {
        return contentProcessReloadPending;
    }

    public boolean isBackEnabled() {
        return backend == Backend.WKWEBVIEW ? wkWebView.canGoBack() : swtBrowser.isBackEnabled();
    }
    public boolean isForwardEnabled() {
        return backend == Backend.WKWEBVIEW ? wkWebView.canGoForward() : swtBrowser.isForwardEnabled();
    }
    public String getUrl() { return currentUrl; }
    public String getTitle() { return currentTitle; }

    public void addLocationListener(LocationListener listener) { locationListeners.add(listener); }
    public void addProgressListener(ProgressListener listener) { progressListeners.add(listener); }
    public void addTitleListener(TitleListener listener) { titleListeners.add(listener); }
    public void setOpenHandler(OpenHandler handler) { openHandler = handler; }
    public void setCloseHandler(CloseHandler handler) { closeHandler = handler; }

    /** Listeners fired when WebKit reports the view closed (webViewDidClose).
     *  Fired on the SWT main thread right after closeHandler. */
    public void addNativeClosedListener(Runnable listener) { nativeClosedListeners.add(listener); }

    public void addScriptFunction(String name, ScriptFunction function) {
        scriptFunctions.put(name, function);
        if (backend == Backend.SWT) {
            new BrowserFunction(swtBrowser, name) {
                @Override public Object function(Object[] arguments) {
                    return function.call(arguments == null ? new Object[0] : arguments);
                }
            };
        }
    }

    @Override public void setMenu(Menu menu) {
        super.setMenu(menu);
        if (swtBrowser != null && !swtBrowser.isDisposed()) swtBrowser.setMenu(menu);
    }

    @Override public boolean setFocus() {
        if (backend == Backend.WKWEBVIEW && wkWebView != null) return wkWebView.setFocus();
        return swtBrowser != null && swtBrowser.setFocus();
    }

    private void handleNativeEvent(int type, String first, String second) {
        switch (type) {
            case MacWKWebView.LOAD_STARTED -> {
                contentProcessReloadPending = false;
                updateLocationAndTitle(first, "", false);
                for (ProgressListener listener : List.copyOf(progressListeners)) listener.changed(10, 100);
            }
            case MacWKWebView.LOAD_FINISHED -> {
                updateLocationAndTitle(first, second, true);
                for (ProgressListener listener : List.copyOf(progressListeners)) listener.completed();
            }
            case MacWKWebView.LOAD_FAILED -> {
                updateLocationAndTitle(first, "", false);
                for (ProgressListener listener : List.copyOf(progressListeners)) listener.completed();
            }
            case MacWKWebView.LOCATION -> updateLocationAndTitle(first, second, true);
            case MacWKWebView.CLOSED -> {
                if (closeHandler != null) closeHandler.close();
                for (Runnable listener : List.copyOf(nativeClosedListeners)) listener.run();
            }
            case MacWKWebView.PROCESS_RESTARTED -> {
                contentProcessReloadPending = true;
                System.err.println("[Rigel] WKWebView content process restarted");
            }
            case MacWKWebView.NEW_WINDOW -> {
                if (first.isBlank()) break;
                RigelBrowser tab = null;
                if (openHandler != null) {
                    try { tab = openHandler.open(first); }
                    catch (Throwable ignored) { tab = null; }
                }
                if (tab == null) {
                    // Fallback for hosts that have no tab manager (diagnostic
                    // harnesses, embedded callers): still give the popup a
                    // WKWebView so its navigation reaches the proxy route.
                    try { tab = new RigelBrowser(this, SWT.NONE); }
                    catch (Throwable ignored) { tab = null; }
                }
                if (tab != null) tab.setUrl(first);
            }
            default -> {}
        }
    }

    private void updateLocationAndTitle(String location, String title, boolean titleAuthoritative) {
        if (!location.isBlank() && !location.equals(currentUrl)) {
            currentUrl = location;
            fireLocationChanged(location);
        }
        if ((titleAuthoritative || !title.isBlank()) && !title.equals(currentTitle)) {
            currentTitle = title;
            fireTitleChanged(title);
        }
    }

    private boolean shouldAllowNavigationTo(String url) {
        if (url == null || url.isBlank()) return true;
        for (LocationListener listener : List.copyOf(locationListeners)) {
            if (!listener.changing(url)) return false;
        }
        return true;
    }

    private void handleScriptMessage(String name, String payload) {
        if (name.equals("rigelEvent")) {
            Object[] args = decodeArguments(payload);
            updateLocationAndTitle(args.length > 0 ? args[0].toString() : "",
                    args.length > 1 ? args[1].toString() : "", true);
            return;
        }
        if (name.equals("rigelOpen")) {
            Object[] args = decodeArguments(payload);
            String url = args.length == 0 ? "" : args[0].toString();
            if (openHandler != null && !url.isBlank()) {
                RigelBrowser popup = openHandler.open(url);
                if (popup != null) popup.setUrl(url);
            }
            return;
        }
        if (name.equals("rigelContext")) {
            Object[] args = decodeArguments(payload);
            Menu menu = getMenu();
            if (menu != null && !menu.isDisposed() && args.length >= 2) {
                try {
                    int x = (int) Math.round(Double.parseDouble(args[0].toString()));
                    int y = (int) Math.round(Double.parseDouble(args[1].toString()));
                    Point location = toDisplay(x, y);
                    menu.setLocation(location);
                    menu.setVisible(true);
                } catch (NumberFormatException ignored) {}
            }
            return;
        }
        ScriptFunction function = scriptFunctions.get(name);
        if (function != null) function.call(decodeArguments(payload));
    }

    private Object[] decodeArguments(String payload) {
        if (payload == null || payload.isEmpty()) return new Object[0];
        String[] pieces = payload.split("\\|", -1);
        Object[] values = new Object[pieces.length];
        for (int i = 0; i < pieces.length; i++) {
            try { values[i] = URLDecoder.decode(pieces[i], StandardCharsets.UTF_8); }
            catch (Exception ignored) { values[i] = pieces[i]; }
        }
        return values;
    }

    private void fireLocationChanged(String location) {
        for (LocationListener listener : List.copyOf(locationListeners)) listener.changed(location);
    }

    private void fireTitleChanged(String title) {
        for (TitleListener listener : List.copyOf(titleListeners)) listener.changed(title);
    }

    private static String safe(String value) { return value == null ? "" : value; }
    private static String safeMessage(Throwable failure) {
        String message = failure.getMessage();
        return message == null || message.isBlank() ? failure.getClass().getSimpleName() : message;
    }

    @Override protected void checkSubclass() {}
}

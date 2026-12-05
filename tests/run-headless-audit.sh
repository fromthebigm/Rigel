#!/bin/zsh
# Headless-safe Rigel audit: build + non-GUI harnesses only. GUI smokes
# (login, arrow, wk lifecycle) stay in their own scripts because they need a
# real window/WebKit process.
set -euo pipefail
ROOT="${0:A:h:h}"
cd "$ROOT"

./build.sh >/tmp/rigel-headless-build.log 2>&1
tail -3 /tmp/rigel-headless-build.log

for t in tests/run-proxy-core-test.sh tests/run-config-hardening-test.sh tests/run-search-engines-test.sh tests/run-objc-core-test.sh; do
  echo "[audit] $t"
  timeout 180 "$t" || { echo "FAIL: $t" >&2; exit 1; }
done

echo "[audit] static gates"
if grep -RIn --exclude-dir=build --exclude-dir=classes --exclude-dir=target --exclude-dir=portable-data --exclude-dir=.git \
    -e 'System\.loadLibrary\(' -e 'System\.load\(' -e 'libraryLookup\("[^"]+\.dylib' src 2>/dev/null \
    | grep -v '/usr/lib/libobjc.A.dylib' | grep -vE '/System/Library|/usr/lib/'; then
  echo "FAIL: unexpected native load" >&2
  exit 1
fi
# Backspace/Delete must never navigate back (regression: delete went to the
# previous page). The BS handler block must not call tabManager.back().
if sed -n '/e.keyCode == SWT.BS/,/^        }/p' src/ui/BrowserUI.java | grep -q 'tabManager\.back'; then
  echo "FAIL: Backspace still navigates back" >&2
  exit 1
fi
# Edit hotkeys must not send unguarded NSResponder selectors to WKWebView from a
# bare java process (ObjC NSException aborts the JVM; Cmd+Z/Cmd+X crash).
if grep -RIn --exclude-dir=build --exclude-dir=classes --exclude-dir=target --exclude-dir=portable-data --exclude-dir=.git \
    -e 'ObjC\.callVoid(get(handle)\.view, names\[' src 2>/dev/null; then
  echo "FAIL: unguarded native edit selector" >&2
  exit 1
fi
# Global edit shortcuts are allowed only through the native-first dispatcher;
# the unified clipboard path remains its fallback, never an ObjC abort path.
grep -q 'wkWebView.performNativeEditAction' src/ui/RigelBrowser.java || {
  echo "FAIL: global edit keys are not native-first" >&2; exit 1;
}
grep -q 'ClipboardSupport.paste(getDisplay(), this)' src/ui/RigelBrowser.java || {
  echo "FAIL: native edit fallback missing" >&2; exit 1;
}
# Shutdown must not synchronously fetch cookies on the UI thread or defer WK
# disposal to a later tick. Native transient blocks must not use GLOBAL.
if sed -n '/} finally {/,/CookieBridge.markShuttingDown/p' src/ui/BrowserApplication.java | grep -q 'saveCookies()'; then
  echo "FAIL: synchronous cookie save in application teardown" >&2
  exit 1
fi
if grep -q 'asyncExec(this::disposeAndReleaseClosedWindow)' src/ui/BrowserUI.java; then
  echo "FAIL: deferred window teardown" >&2
  exit 1
fi
if grep -n 'ObjC\.block(.*ObjC.GLOBAL\|ObjC\.block($' src/ui/wk/FFMWKWebView.java src/ui/wk/CookieBridge.java | grep -q .; then
  echo "FAIL: permanent GLOBAL completion block" >&2
  exit 1
fi
# Omnibox suggestions must never be a focus-stealing SWT popup Menu.
if sed -n '/private void showAddressSuggestions/,/^    }/p' src/ui/BrowserUI.java | grep -q 'new Menu'; then
  echo "FAIL: omnibox uses focus-stealing Menu" >&2
  exit 1
fi
grep -q 'SWT.NO_BACKGROUND | SWT.NO_FOCUS | SWT.DOUBLE_BUFFERED' src/ui/OmniboxPopup.java || {
  echo "FAIL: omnibox is not an in-window NO_FOCUS surface" >&2; exit 1;
}
if grep -q 'new Shell(display' src/ui/OmniboxPopup.java; then
  echo "FAIL: omnibox creates a separate native window" >&2; exit 1;
fi
# Suggestions are user-edit driven and auto-hide; no programmatic Modify reopen.
if grep -q 'addressBar.addModifyListener' src/ui/BrowserUI.java; then
  echo "FAIL: omnibox reopens on programmatic Modify" >&2; exit 1;
fi
grep -q 'display.timerExec(1_400, addressSuggestionHideTimer)' src/ui/BrowserUI.java || {
  echo "FAIL: omnibox inactivity auto-hide missing" >&2; exit 1;
}
grep -q 'OMNIBOX_RANKER.execute' src/ui/BrowserUI.java || {
  echo "FAIL: omnibox ranking moved back onto UI thread" >&2; exit 1;
}
# AppSSO must resume web OAuth instead of an unusable native AuthKit sheet.
grep -q 'decidePolicyForSOAuthorizationLoadWithCurrentPolicy' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: AppSSO ignore policy missing" >&2; exit 1;
}
grep -q 'web ? 3L : 1L' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: native app-link suppression policy missing" >&2; exit 1;
}
# Navigation responses must explicitly download attachments/unknown MIME.
grep -q 'decidePolicyForNavigationResponse' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: navigation-response download policy missing" >&2; exit 1;
}
# Sized OAuth popups need a real configured WKWebView/opener and deferred
# NSWindow presentation; plain popups may use managed tabs.
grep -q 'showPopupWindow' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: native OAuth popup window path missing" >&2; exit 1;
}
grep -q 'return popup.view' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: OAuth configured view is not returned to WebKit" >&2; exit 1;
}
if sed -n '/private static void downloadDecideDestination/,/private static boolean showAskBeforeDownloadDialog/p' src/ui/wk/FFMWKWebView.java | grep -q 'catch (Throwable ignored)'; then
  echo "FAIL: download destination exception can leave completion uncalled" >&2; exit 1;
fi
# Native cursor adaptation must not be disabled by a no-op override.
if grep -q 'ObjC.addMethod(c, "resetCursorRects"' src/ui/wk/FFMWKWebView.java; then
  echo "FAIL: native cursor reset is overridden" >&2; exit 1;
fi
grep -q 'performNativeEditAction' src/ui/RigelBrowser.java || {
  echo "FAIL: native-first edit actions missing" >&2; exit 1;
}
# Complete edit shortcut family must not fall through on WK.
grep -q 'RigelBrowser.EditAction.SELECT_ALL' src/ui/BrowserUI.java || { echo "FAIL: Cmd+A dispatch missing" >&2; exit 1; }
grep -q 'RigelBrowser.EditAction.REDO' src/ui/BrowserUI.java || { echo "FAIL: undo/redo dispatch missing" >&2; exit 1; }
# Native editing and tab-drag ownership guards.
grep -q 'ClipboardSupport.paste(getDisplay(), this)' src/ui/RigelBrowser.java || {
  echo "FAIL: unified WK text/image paste path missing" >&2; exit 1;
}
grep -q 'rigelClipboardImageData' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: WK image clipboard message handler missing" >&2; exit 1;
}
grep -q 'addMenuItem(edit, "Paste", 0' src/ui/BrowserUI.java || {
  echo "FAIL: Edit menu still intercepts native Cmd+V" >&2; exit 1;
}
grep -q 'setMovableByWindowBackground:"), false' src/ui/WindowChrome.java || {
  echo "FAIL: Cocoa window background dragging can hijack tabs" >&2; exit 1;
}
# Pinned tabs survive Close Other and remain part of session metadata.
grep -q 'tab == keep || tab.pinned' src/ui/TabManager.java || {
  echo "FAIL: Close Other Tabs can close pinned tabs" >&2; exit 1;
}
grep -q 'getSessionPinnedIndexes' src/config/Settings.java || {
  echo "FAIL: pinned session persistence missing" >&2; exit 1;
}
# Chrome navigation parity guards.
grep -q 'e.keyCode == SWT.F6' src/ui/BrowserUI.java || { echo "FAIL: F6 omnibox focus missing" >&2; exit 1; }
grep -q 'e.keyCode == SWT.ARROW_LEFT || e.keyCode == SWT.ARROW_RIGHT' src/ui/BrowserUI.java || {
  echo "FAIL: Cmd+Option+Arrow tab switching missing" >&2; exit 1;
}
# Performance guards: media tracing is conditional, navigation enhancements
# complete once, proxy copy uses larger buffers, progress repaints coalesce.
grep -q 'if (w.normalizeAv1 != 0) addUserScript(w, BridgeScripts.MEDIA_TRACE_SCRIPT)' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: media tracing is enabled on every page" >&2; exit 1;
}
grep -q 'loadProgressPaintQueued' src/ui/BrowserUI.java || { echo "FAIL: progress repaint coalescing missing" >&2; exit 1; }
grep -q 'byte\[\] buffer = new byte\[128 \* 1024\]' src/proxy/LoopbackSocks5Server.java || {
  echo "FAIL: proxy tunnel buffer optimization missing" >&2; exit 1;
}
# Incognito must use a separate nonpersistent store and stay out of history/session.
grep -q 'nonPersistentDataStore' src/ui/wk/FFMWKWebView.java || { echo "FAIL: incognito store missing" >&2; exit 1; }
grep -q 'if (!privateWindow && restoreSessionOnOpen' src/ui/BrowserUI.java || { echo "FAIL: incognito restores normal session" >&2; exit 1; }
grep -q 'if (!privateWindow && history != null' src/ui/BrowserUI.java || { echo "FAIL: incognito records history" >&2; exit 1; }
# Capture protection must cover utility and native popup windows.
grep -q 'MacWindowCaptureProtection.install(dialog)' src/ui/BrowserUI.java || {
  echo "FAIL: utility dialog capture protection missing" >&2; exit 1;
}
grep -q 'MacWindowCaptureProtection.protectNativeWindow' src/ui/wk/FFMWKWebView.java || {
  echo "FAIL: native popup capture protection missing" >&2; exit 1;
}
# Identity must be Google Chrome for the menu bar/Dock name, and the launcher
# must run through java — no Rigel.app executable bundle.
grep -q 'Google Chrome' src/RigelApp.java || { echo "FAIL: Rigel identity is not Google Chrome" >&2; exit 1; }
if [ -e Rigel.app ]; then
  echo "FAIL: Rigel.app exists — launcher must not have its own executable" >&2
  exit 1
fi

echo "HEADLESS AUDIT PASS"

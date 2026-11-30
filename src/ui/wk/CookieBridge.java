package ui.wk;

import ui.objc.ObjC;
import java.lang.foreign.*;
import java.lang.invoke.MethodHandle;
import java.lang.invoke.MethodHandles;
import java.lang.invoke.MethodType;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;

/** Pure-FFM cookie snapshot/replay bridge. Every async operation owns its
 *  countdown and completion state; late WebKit callbacks can never complete a
 *  newer save/restore by accident. */
public final class CookieBridge {

    private static final class SaveOperation {
        final String path;
        final CountDownLatch done = new CountDownLatch(1);
        volatile int ok;
        SaveOperation(String path) { this.path = path; }
    }
    private static final class RestoreOperation {
        final AtomicInteger remaining;
        RestoreOperation(int count) { remaining = new AtomicInteger(count); }
    }

    private static final ConcurrentLinkedQueue<SaveOperation> PENDING_SAVES = new ConcurrentLinkedQueue<>();
    private static volatile boolean shuttingDown;
    private static volatile String lastFingerprint;
    private static volatile boolean lastWriteChanged = true;

    public static boolean lastWriteChanged() { return lastWriteChanged; }
    private static volatile MemorySegment cookieSelectorTarget;

    public static void markShuttingDown() { shuttingDown = true; }

    private CookieBridge() {}

    /** Called only by the daemon autosave/shutdown worker, never by the SWT
     *  close path. The bounded wait cannot beachball window disposal. */
    public static synchronized int save(String path) {
        if (shuttingDown) return 0;
        SaveOperation operation = new SaveOperation(path);
        if (!dispatchMain(operation)) return 0;
        try { operation.done.await(3, TimeUnit.SECONDS); }
        catch (InterruptedException e) { Thread.currentThread().interrupt(); return 0; }
        if (System.getProperty("rigel.ffm.diag") != null)
            System.out.println("[ffm] cookie save result=" + operation.ok + " path=" + path);
        return operation.ok;
    }

    /** Called on the SWT/AppKit thread BEFORE WebKit teardown. Directly start
     *  the fetch and pump its completion for a short bounded period; unlike
     *  save(), this never waits on a main-queue callback from the same thread
     *  without pumping it. */
    public static int saveOnMainForQuit(String path, long timeoutMs) {
        if (shuttingDown) return 0;
        SaveOperation operation = new SaveOperation(path);
        if (!dispatchMain(operation)) return 0;
        long deadline = System.nanoTime() + Math.max(50, timeoutMs) * 1_000_000L;
        org.eclipse.swt.widgets.Display display = org.eclipse.swt.widgets.Display.getCurrent();
        while (operation.done.getCount() > 0 && System.nanoTime() < deadline) {
            if (display != null && !display.isDisposed()) {
                // performSelectorOnMainThread: and the WK completion are
                // delivered through SWT/AppKit's dispatcher, not reliably by
                // NSRunLoop alone while the SWT close callback is active.
                if (!display.readAndDispatch()) pump(0.01);
            } else pump(0.02);
        }
        if (System.getProperty("rigel.ffm.diag") != null)
            System.out.println("[ffm] direct quit cookie save ok=" + operation.ok
                    + " pending=" + operation.done.getCount() + " path=" + path);
        return operation.ok;
    }

    /** Runs on the main queue: fetch and write entirely there, so no
     *  autoreleased WebKit object crosses a thread boundary. */
    private static void saveOnMain(SaveOperation operation) {
        if (System.getProperty("rigel.ffm.diag") != null)
            System.out.println("[ffm] saveOnMain start path=" + operation.path);
        MemorySegment completion = null;
        try {
            MemorySegment store = cookieStore();
            if (store == null) { operation.done.countDown(); return; }
            completion = ObjC.transientBlock(
                    MethodHandles.insertArguments(
                            ObjC.staticHandle(CookieBridge.class, "saveDone",
                                    MethodType.methodType(void.class, SaveOperation.class,
                                            MemorySegment.class, MemorySegment.class)),
                            0, operation),
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
            ObjC.callVoid(store, "getAllCookies:", completion);
        } catch (Throwable t) {
            if (System.getProperty("rigel.ffm.diag") != null) t.printStackTrace();
            operation.ok = 0;
            operation.done.countDown();
            if (completion != null) ObjC.closeBlockSoon(completion);
        }
    }

    public static void saveDone(SaveOperation operation, MemorySegment block, MemorySegment cookies) {
        if (System.getProperty("rigel.ffm.diag") != null)
            System.out.println("[ffm] saveDone callback path=" + operation.path);
        try {
            if (cookies == null || cookies.address() == 0) { operation.ok = 0; return; }
            MemorySegment entries = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("NSMutableArray"), ObjC.sel("array"));
            long count = ObjC.callLong(cookies, "count");
            MethodHandle objectAt = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
            long ok = 0, skipped = 0;
            for (long i = 0; i < count; i++) {
                try {
                    MemorySegment cookie = (MemorySegment) objectAt.invoke(
                            cookies, ObjC.sel("objectAtIndex:"), i);
                    if (cookie == null || cookie.address() == 0) { skipped++; continue; }
                    MemorySegment props = (MemorySegment) ObjC.sendAddress(0).invoke(cookie, ObjC.sel("properties"));
                    if (props != null && props.address() != 0) {
                        ObjC.callVoid(entries, "addObject:", props);
                        ok++;
                    } else skipped++;
                } catch (Throwable one) {
                    skipped++; // one malformed cookie must not poison the snapshot
                }
            }
            String fingerprint = fingerprint(entries);
            if (fingerprint.equals(lastFingerprint)) {
                operation.ok = 1;
                lastWriteChanged = false;
                try {
                    java.nio.file.Files.writeString(java.nio.file.Path.of(operation.path + ".manifest.json"),
                            "{\"count\":" + count + ",\"ok\":" + ok + ",\"skipped\":" + skipped
                                    + ",\"unchanged\":true}\n");
                } catch (Throwable ignored) {}
                return;
            }
            MethodHandle write = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.JAVA_BOOLEAN, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN));
            boolean wrote = (boolean) write.invoke(entries, ObjC.sel("writeToFile:atomically:"),
                    ObjC.nsString(operation.path), true);
            operation.ok = wrote ? 1 : 0;
            lastWriteChanged = wrote;
            if (wrote) lastFingerprint = fingerprint;
            try {
                java.nio.file.Files.writeString(java.nio.file.Path.of(operation.path + ".manifest.json"),
                        "{\"count\":" + count + ",\"ok\":" + ok + ",\"skipped\":" + skipped
                                + ",\"wrote\":" + wrote + "}\n");
            } catch (Throwable ignored) {}
        } catch (Throwable t) {
            if (System.getProperty("rigel.ffm.diag") != null) t.printStackTrace();
            operation.ok = 0;
        } finally {
            operation.done.countDown();
            ObjC.closeBlockSoon(block);
        }
    }

    private static boolean dispatchMain(SaveOperation operation) {
        try {
            PENDING_SAVES.add(operation);
            if (cookieSelectorTarget == null) {
                MemorySegment cls = ObjC.createClass("RigelJavaCookieSaver", "NSObject");
                ObjC.addMethod(cls, "rigelSaveCookiesNow",
                        ObjC.staticHandle(CookieBridge.class, "saveNow",
                                MethodType.methodType(void.class, MemorySegment.class, MemorySegment.class)),
                        FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS), "v@:");
                ObjC.registerClass(cls);
                cookieSelectorTarget = ObjC.allocInit(cls);
                ObjC.callVoid(cookieSelectorTarget, "retain"); // process-lifetime selector target
            }
            MethodHandle perform = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.ADDRESS, ValueLayout.JAVA_BOOLEAN));
            perform.invoke(cookieSelectorTarget,
                    ObjC.sel("performSelectorOnMainThread:withObject:waitUntilDone:"),
                    ObjC.sel("rigelSaveCookiesNow"), MemorySegment.NULL, false);
            return true;
        } catch (Throwable t) {
            PENDING_SAVES.remove(operation);
            operation.done.countDown();
            return false;
        }
    }

    public static void saveNow(MemorySegment self, MemorySegment cmd) {
        if (System.getProperty("rigel.ffm.diag") != null) System.out.println("[ffm] saveNow selector");
        SaveOperation operation = PENDING_SAVES.poll();
        if (operation == null) return;
        if (shuttingDown) { operation.done.countDown(); return; }
        saveOnMain(operation);
    }

    public static synchronized int restore(String path) {
        return restoreMerged(path, null);
    }

    /** Merge two snapshots before touching WK: imported cookies load first,
     *  portable cookies replace matching domain/name/path entries. */
    public static synchronized int restoreMerged(String first, String second) {
        try {
            java.util.LinkedHashMap<String, MemorySegment> merged = new java.util.LinkedHashMap<>();
            if (first != null) readCookiesInto(first, merged);
            if (second != null) readCookiesInto(second, merged);
            if (merged.isEmpty()) return 0;
            MemorySegment store = cookieStore();
            if (store == null) return 0;
            int count = merged.size();
            RestoreOperation operation = new RestoreOperation(count);
            AtomicInteger accepted = new AtomicInteger();
            for (MemorySegment props : merged.values()) {
                MemorySegment doneBlock = null;
                try {
                    MemorySegment cookie = (MemorySegment) ObjC.sendAddress(1).invoke(
                            ObjC.cls("NSHTTPCookie"), ObjC.sel("cookieWithProperties:"), props);
                    if (cookie == null || cookie.address() == 0) {
                        operation.remaining.decrementAndGet();
                        continue;
                    }
                    doneBlock = ObjC.transientBlock(
                            MethodHandles.insertArguments(
                                    ObjC.staticHandle(CookieBridge.class, "restoreDone",
                                            MethodType.methodType(void.class, RestoreOperation.class,
                                                    MemorySegment.class, MemorySegment.class)), 0, operation),
                            FunctionDescriptor.ofVoid(ValueLayout.ADDRESS, ValueLayout.ADDRESS));
                    ObjC.callVoid(store, "setCookie:completionHandler:", cookie, doneBlock);
                    accepted.incrementAndGet();
                } catch (Throwable one) {
                    operation.remaining.decrementAndGet();
                    if (doneBlock != null) ObjC.closeBlock(doneBlock);
                }
            }
            long deadline = System.nanoTime() + 5_000_000_000L;
            org.eclipse.swt.widgets.Display display = org.eclipse.swt.widgets.Display.getCurrent();
            while (operation.remaining.get() > 0 && System.nanoTime() < deadline) {
                if (display != null && !display.isDisposed()) {
                    if (!display.readAndDispatch()) pump(0.01);
                } else pump(0.05);
            }
            if (System.getProperty("rigel.ffm.diag") != null)
                System.out.println("[ffm] cookie restore merged accepted=" + accepted.get()
                        + "/" + count + " pending=" + operation.remaining.get());
            return accepted.get();
        } catch (Throwable t) {
            if (System.getProperty("rigel.ffm.diag") != null) t.printStackTrace();
            return 0;
        }
    }

    private static void readCookiesInto(String path, java.util.LinkedHashMap<String, MemorySegment> merged) {
        try {
            MemorySegment entries = (MemorySegment) ObjC.sendAddress(1).invoke(
                    ObjC.cls("NSArray"), ObjC.sel("arrayWithContentsOfFile:"), ObjC.nsString(path));
            if (entries == null || entries.address() == 0) return;
            long count = ObjC.callLong(entries, "count");
            MethodHandle objectAt = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                    FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                            ValueLayout.ADDRESS, ValueLayout.JAVA_LONG));
            for (long i = 0; i < count; i++) {
                MemorySegment props = (MemorySegment) objectAt.invoke(entries, ObjC.sel("objectAtIndex:"), i);
                String key = cookieKey(props);
                if (key != null) merged.put(key, props); // later snapshots win
            }
        } catch (Throwable ignored) {}
    }

    private static String cookieKey(MemorySegment props) {
        try {
            String domain = ObjC.javaString((MemorySegment) ObjC.call(props, "objectForKey:", ObjC.nsString("Domain")));
            String name = ObjC.javaString((MemorySegment) ObjC.call(props, "objectForKey:", ObjC.nsString("Name")));
            String path = ObjC.javaString((MemorySegment) ObjC.call(props, "objectForKey:", ObjC.nsString("Path")));
            if (domain.isBlank() || name.isBlank()) return null;
            return domain + '\n' + name + '\n' + (path.isBlank() ? "/" : path);
        } catch (Throwable ignored) { return null; }
    }

    public static void restoreDone(RestoreOperation operation, MemorySegment self, MemorySegment block) {
        operation.remaining.decrementAndGet();
        ObjC.closeBlockSoon(block);
    }

    private static String fingerprint(MemorySegment entries) {
        try {
            String description = ObjC.javaString(ObjC.call0(entries, "description"));
            byte[] digest = java.security.MessageDigest.getInstance("SHA-256")
                    .digest(description.getBytes(java.nio.charset.StandardCharsets.UTF_8));
            return java.util.HexFormat.of().formatHex(digest);
        } catch (Throwable ignored) {
            // A failed fingerprint must never suppress a real snapshot write.
            return java.util.UUID.randomUUID().toString();
        }
    }

    private static MemorySegment cookieStore() {
        try {
            MemorySegment ds = (MemorySegment) ObjC.sendAddress(0).invoke(
                    ObjC.cls("WKWebsiteDataStore"), ObjC.sel("defaultDataStore"));
            return (MemorySegment) ObjC.sendAddress(0).invoke(ds, ObjC.sel("httpCookieStore"));
        } catch (Throwable t) { return null; }
    }

    private static volatile MethodHandle mainRunLoop;
    private static volatile MethodHandle dateWith;

    private static void pump(double seconds) {
        try {
            if (mainRunLoop == null) {
                SymbolLookup appkit = SymbolLookup.libraryLookup(
                        "/System/Library/Frameworks/AppKit.framework/AppKit", ObjC.GLOBAL);
                mainRunLoop = ObjC.LINKER.downcallHandle(
                        appkit.find("NSRunLoopMain").orElseThrow(),
                        FunctionDescriptor.of(ValueLayout.ADDRESS));
                dateWith = ObjC.LINKER.downcallHandle(ObjC.MSG_SEND,
                        FunctionDescriptor.of(ValueLayout.ADDRESS, ValueLayout.ADDRESS,
                                ValueLayout.ADDRESS, ValueLayout.JAVA_DOUBLE));
            }
            MemorySegment loop = (MemorySegment) mainRunLoop.invoke();
            MemorySegment date = (MemorySegment) dateWith.invoke(ObjC.cls("NSDate"),
                    ObjC.sel("dateWithTimeIntervalSinceNow:"), seconds);
            ObjC.callVoid(loop, "runMode:beforeDate:", ObjC.nsString("NSDefaultRunLoopMode"), date);
        } catch (Throwable ignored) {}
    }
}

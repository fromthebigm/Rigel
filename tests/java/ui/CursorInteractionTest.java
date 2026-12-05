package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

public final class CursorInteractionTest {
    public static void main(String[] args) throws Exception {
        System.setProperty("rigel.browser.backend", "wk");
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setSize(700, 500);
        shell.setLocation(100, 100);
        shell.setLayout(new FillLayout());
        try {
            RigelBrowser browser = new RigelBrowser(shell, SWT.NONE);
            browser.setText("<!doctype html><input id='field' value='text' "
                    + "style='position:absolute;left:20px;top:20px;width:220px;height:42px'>"
                    + "<a href='https://example.com' style='position:absolute;left:20px;top:100px'>Link</a>", true);
            shell.open(); shell.forceActive(); browser.setFocus();
            pump(display, 500);
            postMouseMoved(display, browser.toDisplay(30, 30));
            pump(display, 500);
            String input = ui.wk.FFMWKWebView.cursorForTesting();
            System.out.println("Cursor over input=" + input);
            postMouseMoved(display, browser.toDisplay(30, 110));
            pump(display, 1000);
            String link = ui.wk.FFMWKWebView.cursorForTesting();
            System.out.println("Cursor over link=" + link);
            require("ibeam".equals(input), "input cursor=" + input);
            require("hand".equals(link), "link cursor=" + link);
            System.out.println("Cursor interaction passed");
        } finally {
            shell.dispose(); display.dispose();
        }
    }
    private static void postMouseMoved(Display display, org.eclipse.swt.graphics.Point point) {
        try {
            java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofShared();
            java.lang.foreign.Linker linker = java.lang.foreign.Linker.nativeLinker();
            java.lang.foreign.SymbolLookup cg = java.lang.foreign.SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", arena);
            java.lang.foreign.SymbolLookup cf = java.lang.foreign.SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", arena);
            java.lang.foreign.MemoryLayout pointLayout = java.lang.foreign.MemoryLayout.structLayout(
                    java.lang.foreign.ValueLayout.JAVA_DOUBLE, java.lang.foreign.ValueLayout.JAVA_DOUBLE);
            var create = linker.downcallHandle(cg.find("CGEventCreateMouseEvent").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.ADDRESS,
                            java.lang.foreign.ValueLayout.ADDRESS, java.lang.foreign.ValueLayout.JAVA_INT,
                            pointLayout, java.lang.foreign.ValueLayout.JAVA_INT));
            var post = linker.downcallHandle(cg.find("CGEventPost").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.ofVoid(java.lang.foreign.ValueLayout.JAVA_INT,
                            java.lang.foreign.ValueLayout.ADDRESS));
            var release = linker.downcallHandle(cf.find("CFRelease").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.ofVoid(java.lang.foreign.ValueLayout.ADDRESS));
            java.lang.foreign.MemorySegment position = arena.allocate(pointLayout);
            position.set(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 0, point.x);
            position.set(java.lang.foreign.ValueLayout.JAVA_DOUBLE, 8, point.y);
            java.lang.foreign.MemorySegment event = (java.lang.foreign.MemorySegment)
                    create.invoke(java.lang.foreign.MemorySegment.NULL, 5, position, 0);
            post.invoke(0, event); release.invoke(event);
        } catch (Throwable failure) { throw new AssertionError(failure); }
    }
    private static void pump(Display display, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < end) { while (display.readAndDispatch()) {} Thread.sleep(5); }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

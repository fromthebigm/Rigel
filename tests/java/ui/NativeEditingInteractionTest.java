package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.layout.FillLayout;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Event;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

/** Real Cocoa/WK editing: no Rigel key filter or edit-menu callback involved. */
public final class NativeEditingInteractionTest {
    public static void main(String[] args) throws Exception {
        System.setProperty("rigel.browser.backend", "wk");
        Display display = new Display();
        Shell shell = new Shell(display);
        shell.setSize(700, 500);
        shell.setLayout(new FillLayout());
        Clipboard clipboard = new Clipboard(display);
        try {
            Text swt = new Text(shell, SWT.SEARCH | SWT.ICON_SEARCH | SWT.ICON_CANCEL);
            clipboard.setContents(new Object[]{"RIGEL_SWT_PASTE"}, new Transfer[]{TextTransfer.getInstance()});
            shell.open(); shell.forceActive(); swt.setFocus(); pump(display, 120);
            postCommandV(display);
            pump(display, 180);
            require("RIGEL_SWT_PASTE".equals(swt.getText()),
                    "native SWT Cmd+V did not paste immediately: " + swt.getText());
            swt.dispose();

            RigelBrowser browser = new RigelBrowser(shell, SWT.NONE);
            shell.layout(true, true);
            browser.setText("<!doctype html><textarea id='field'>AB</textarea>"
                    + "<script>window.inputs=0;document.getElementById('field').addEventListener('input',function(){window.inputs++});</script>", true);
            pump(display, 500);
            browser.setFocus();
            browser.execute("document.getElementById('field').focus();document.getElementById('field').setSelectionRange(1,1);");
            browser.evaluateAsync("return document.readyState+' active='+document.activeElement.id;",
                    (result, error) -> System.out.println("WK before paste: " + result + " error=" + error));
            pump(display, 100);
            String pasted = "X\"✓\nZ";
            require(browser.pastePlainText(pasted), "WK paste script was rejected");
            pump(display, 350);
            final String[] value = {""};
            browser.evaluateAsync("return document.getElementById('field').value+'|inputs='+window.inputs"
                            + "+'|caret='+document.getElementById('field').selectionStart;",
                    (result, error) -> { value[0] = String.valueOf(result);
                        System.out.println("WK after paste: " + result + " error=" + error); });
            pump(display, 350);
            require(("A" + pasted + "B|inputs=1|caret=6").equals(value[0]),
                    "WK immediate paste/selection/events wrong: " + value[0]);
            require(browser.setMuted(true), "WK native mute call failed");
            require(browser.setMuted(false), "WK native unmute call failed");
            System.out.println("Native editing passed: native SWT paste + immediate WK selection insertion/input event + mute toggles");
        } finally {
            clipboard.dispose(); shell.dispose(); display.dispose();
        }
    }

    private static void postCommandV(Display display) {
        // SWT Display.post treats this as a literal v on Cocoa. Post a real
        // CoreGraphics HID event with kCGEventFlagMaskCommand instead.
        try {
            java.lang.foreign.Arena arena = java.lang.foreign.Arena.ofShared();
            java.lang.foreign.Linker linker = java.lang.foreign.Linker.nativeLinker();
            java.lang.foreign.SymbolLookup cg = java.lang.foreign.SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/CoreGraphics.framework/CoreGraphics", arena);
            java.lang.foreign.SymbolLookup cf = java.lang.foreign.SymbolLookup.libraryLookup(
                    "/System/Library/Frameworks/CoreFoundation.framework/CoreFoundation", arena);
            var create = linker.downcallHandle(cg.find("CGEventCreateKeyboardEvent").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.of(java.lang.foreign.ValueLayout.ADDRESS,
                            java.lang.foreign.ValueLayout.ADDRESS,
                            java.lang.foreign.ValueLayout.JAVA_SHORT,
                            java.lang.foreign.ValueLayout.JAVA_BOOLEAN));
            var flags = linker.downcallHandle(cg.find("CGEventSetFlags").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.ofVoid(java.lang.foreign.ValueLayout.ADDRESS,
                            java.lang.foreign.ValueLayout.JAVA_LONG));
            var post = linker.downcallHandle(cg.find("CGEventPost").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.ofVoid(java.lang.foreign.ValueLayout.JAVA_INT,
                            java.lang.foreign.ValueLayout.ADDRESS));
            var release = linker.downcallHandle(cf.find("CFRelease").orElseThrow(),
                    java.lang.foreign.FunctionDescriptor.ofVoid(java.lang.foreign.ValueLayout.ADDRESS));
            for (boolean down : new boolean[]{true, false}) {
                java.lang.foreign.MemorySegment event = (java.lang.foreign.MemorySegment)
                        create.invoke(java.lang.foreign.MemorySegment.NULL, (short) 9, down);
                flags.invoke(event, 1L << 20);
                post.invoke(0, event); // kCGHIDEventTap
                release.invoke(event);
            }
        } catch (Throwable failure) {
            throw new AssertionError("could not post native Cmd+V", failure);
        }
    }

    private static void pump(Display display, long millis) throws InterruptedException {
        long end = System.nanoTime() + millis * 1_000_000L;
        while (System.nanoTime() < end) {
            while (display.readAndDispatch()) {}
            Thread.sleep(5);
        }
    }
    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}

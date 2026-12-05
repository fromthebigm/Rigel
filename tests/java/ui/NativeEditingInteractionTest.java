package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.ImageTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.graphics.PaletteData;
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
        shell.setLocation(100, 100);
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

            browser.execute("document.getElementById('field').value='AB';"
                    + "document.getElementById('field').setSelectionRange(0,1);");
            require(browser.performEditAction(RigelBrowser.EditAction.COPY), "text copy rejected");
            pump(display, 300);
            require("A".equals(ClipboardSupport.readText(display)), "selected text copy failed");
            browser.execute("document.getElementById('field').value='AB';"
                    + "document.getElementById('field').setSelectionRange(1,2);");
            require(browser.performEditAction(RigelBrowser.EditAction.CUT), "text cut rejected");
            pump(display, 300);
            require("B".equals(ClipboardSupport.readText(display)), "selected text cut clipboard failed");
            browser.evaluateAsync("return document.getElementById('field').value;",
                    (result, error) -> value[0] = String.valueOf(result));
            pump(display, 200);
            require("A".equals(value[0]), "cut did not delete selected text: " + value[0]);

            browser.setText("<!doctype html><iframe srcdoc='<textarea id=\"inner\">AB</textarea>'></iframe>", true);
            pump(display, 400);
            browser.execute("document.querySelector('iframe').contentDocument.getElementById('inner').focus();");
            require(browser.performEditAction(RigelBrowser.EditAction.SELECT_ALL), "iframe Select All rejected");
            require(browser.performEditAction(RigelBrowser.EditAction.COPY), "iframe copy rejected");
            pump(display, 250);
            require("AB".equals(ClipboardSupport.readText(display)), "iframe selection copy failed");
            clipboard.setContents(new Object[]{"C"}, new Transfer[]{TextTransfer.getInstance()});
            require(browser.performEditAction(RigelBrowser.EditAction.PASTE), "iframe paste rejected");
            pump(display, 250);
            browser.evaluateAsync("return document.querySelector('iframe').contentDocument.getElementById('inner').value;",
                    (result, error) -> value[0] = String.valueOf(result));
            pump(display, 200);
            require("C".equals(value[0]), "iframe paste did not replace selection: " + value[0]);

            browser.setText("<!doctype html><div id='editor' contenteditable='true'>AB</div>", true);
            pump(display, 300);
            browser.execute("document.getElementById('editor').focus();");
            require(browser.performEditAction(RigelBrowser.EditAction.SELECT_ALL), "Select All rejected");
            require(browser.performEditAction(RigelBrowser.EditAction.COPY), "Select All copy rejected");
            pump(display, 250);
            require("AB".equals(ClipboardSupport.readText(display)), "Select All did not select contenteditable text");
            require(browser.pastePlainText("C"), "contentreplacement paste failed");
            pump(display, 250);
            require(browser.undoOrRedo(false), "Undo rejected");
            pump(display, 250);
            browser.evaluateAsync("return document.getElementById('editor').textContent;",
                    (result, error) -> value[0] = String.valueOf(result));
            pump(display, 200);
            require("AB".equals(value[0]), "Undo did not restore previous content: " + value[0]);
            require(browser.undoOrRedo(true), "Redo rejected");
            pump(display, 250);
            browser.evaluateAsync("return document.getElementById('editor').textContent;",
                    (result, error) -> value[0] = String.valueOf(result));
            pump(display, 200);
            require("C".equals(value[0]), "Redo did not restore edit: " + value[0]);

            String dataUrl = pngDataUrl();
            browser.setText("<!doctype html><div id='editor' contenteditable='true'>Edit</div>"
                    + "<img id='im' src='" + dataUrl + "'>"
                    + "<script>window.blockPaste=true;window.fileInfo='';"
                    + "document.getElementById('editor').addEventListener('paste',function(e){"
                    + "if(!window.blockPaste)return;e.preventDefault();"
                    + "var f=e.clipboardData.files[0];window.fileInfo=f.type+'|'+f.size;});</script>", true);
            pump(display, 400);
            browser.execute("var r=document.createRange();r.selectNode(document.getElementById('im'));"
                    + "var s=getSelection();s.removeAllRanges();s.addRange(r);");
            require(browser.copySelectionToClipboard(false), "image copy rejected");
            pump(display, 500);
            Object copiedImage = clipboard.getContents(ImageTransfer.getInstance());
            require(copiedImage instanceof ImageData, "selected image did not reach native ImageTransfer");
            browser.execute("document.getElementById('editor').focus();");
            require(ClipboardSupport.paste(display, browser), "native image paste rejected");
            pump(display, 400);
            browser.evaluateAsync("return window.fileInfo;", (result, error) -> value[0] = String.valueOf(result));
            pump(display, 250);
            require(value[0].startsWith("image/png|") && !value[0].endsWith("|0"),
                    "paste event did not receive an image File: " + value[0]);
            browser.execute("window.blockPaste=false;document.getElementById('editor').focus();");
            require(ClipboardSupport.paste(display, browser), "contenteditable image fallback rejected");
            pump(display, 400);
            browser.evaluateAsync("return document.querySelectorAll('#editor img').length;",
                    (result, error) -> value[0] = String.valueOf(result));
            pump(display, 250);
            require("1".equals(value[0]), "contenteditable image insertion failed: " + value[0]);
            System.out.println("Last edit action native=" + browser.lastEditActionWasNativeForTesting());
            browser.setText("<!doctype html><input id='field' value='text' "
                    + "style='position:absolute;left:20px;top:20px;width:220px;height:42px'>"
                    + "<a href='https://example.com' style='position:absolute;left:20px;top:100px'>Link</a>", true);
            pump(display, 400);
            shell.forceActive(); browser.setFocus();
            postMouseMoved(display, browser.toDisplay(30, 30));
            pump(display, 400);
            String textCursor = ui.wk.FFMWKWebView.cursorForTesting();
            System.out.println("Cursor over input=" + textCursor);
            require("ibeam".equals(textCursor), "input did not produce native I-beam cursor: " + textCursor);
            browser.evaluateAsync("var e=document.elementFromPoint(30,110);return e?e.tagName+'#'+e.id:'';",
                    (result, error) -> System.out.println("Element at link hover=" + result));
            postMouseMoved(display, browser.toDisplay(30, 110));
            pump(display, 1500);
            String linkCursor = ui.wk.FFMWKWebView.cursorForTesting();
            System.out.println("Cursor over link=" + linkCursor);
            require("hand".equals(linkCursor), "link did not produce native pointing-hand cursor: " + linkCursor);
            System.out.println("Native editing passed: text copy/cut + native image copy/paste File + contenteditable insertion + native cursors");
        } finally {
            clipboard.dispose(); shell.dispose(); display.dispose();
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
            post.invoke(0, event);
            release.invoke(event);
        } catch (Throwable failure) {
            throw new AssertionError("could not post native mouse movement", failure);
        }
    }

    private static String pngDataUrl() throws Exception {
        ImageData data = new ImageData(2, 2, 24, new PaletteData(0xff0000, 0x00ff00, 0x0000ff));
        data.setPixel(0, 0, 0x123456);
        ImageLoader loader = new ImageLoader();
        loader.data = new ImageData[]{data};
        java.io.ByteArrayOutputStream out = new java.io.ByteArrayOutputStream();
        loader.save(out, SWT.IMAGE_PNG);
        return "data:image/png;base64," + java.util.Base64.getEncoder().encodeToString(out.toByteArray());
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

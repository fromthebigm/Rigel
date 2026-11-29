package ui;

import java.lang.foreign.MemorySegment;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import ui.objc.ObjC;

public final class WindowChromeInteractionTest {
    public static void main(String[] args) {
        Display display = new Display();
        Shell shell = new Shell(display);
        try {
            shell.open();
            WindowChrome.transparentTitleBar(shell);
            long window = shell.view.window().id;
            boolean movable = ObjC.callBool(MemorySegment.ofAddress(window), "isMovableByWindowBackground");
            if (movable) throw new AssertionError("Cocoa background dragging would hijack tab reorder");
            System.out.println("Window chrome passed: movableByWindowBackground=false");
        } finally {
            shell.dispose(); display.dispose();
        }
    }
}

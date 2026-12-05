package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;

public final class CaptureProtectionTest {
    public static void main(String[] args) throws Exception {
        Display display = new Display();
        Shell main = new Shell(display);
        main.setText("Rigel capture main");
        Shell dialog = new Shell(main, SWT.DIALOG_TRIM);
        dialog.setText("Rigel capture dialog");
        try {
            main.open();
            MacWindowCaptureProtection.install(main);
            MacWindowCaptureProtection.install(dialog);
            org.eclipse.swt.widgets.Monitor[] monitors = display.getMonitors();
            System.out.println("Capture monitor count=" + monitors.length);
            if (monitors.length > 1) {
                org.eclipse.swt.graphics.Rectangle area = monitors[1].getClientArea();
                dialog.setLocation(area.x + 40, area.y + 40);
            }
            dialog.open();
            MacWindowCaptureProtection.protectSoon(dialog);
            pump(display, 700);
            require(ui.objc.ObjC.callLong(java.lang.foreign.MemorySegment.ofAddress(
                    main.view.window().id), "sharingType") == 0, "main window is capturable by sharing");
            require(ui.objc.ObjC.callLong(java.lang.foreign.MemorySegment.ofAddress(
                    dialog.view.window().id), "sharingType") == 0, "dialog is capturable by sharing");
            require(MacWindowCaptureProtection.isProtectedForTesting(main.view.window().windowNumber()),
                    "main window missing private exclusion");
            require(MacWindowCaptureProtection.isProtectedForTesting(dialog.view.window().windowNumber()),
                    "dialog missing private exclusion");
            System.out.println("Capture protection passed: main + auxiliary dialog public/private exclusion");
        } finally {
            dialog.dispose(); main.dispose(); display.dispose();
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

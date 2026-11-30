package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.dnd.Clipboard;
import org.eclipse.swt.dnd.ImageTransfer;
import org.eclipse.swt.dnd.TextTransfer;
import org.eclipse.swt.dnd.Transfer;
import org.eclipse.swt.graphics.ImageData;
import org.eclipse.swt.graphics.ImageLoader;
import org.eclipse.swt.widgets.Display;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Base64;
import java.util.List;

/** Native SWT clipboard <-> WK clipboard payloads. Text and image transfers
 *  can coexist, matching normal browser copy/paste behavior. */
final class ClipboardSupport {
    private ClipboardSupport() {}

    static String readText(Display display) {
        Clipboard clipboard = new Clipboard(display);
        try {
            Object value = clipboard.getContents(TextTransfer.getInstance());
            return value == null ? "" : value.toString();
        } catch (Throwable ignored) { return ""; }
        finally { clipboard.dispose(); }
    }

    static boolean paste(Display display, RigelBrowser browser) {
        if (browser == null || browser.isDisposed()) return false;
        Clipboard clipboard = new Clipboard(display);
        try {
            Object image = null;
            try { image = clipboard.getContents(ImageTransfer.getInstance()); } catch (Throwable ignored) {}
            if (image instanceof ImageData data) {
                String png = pngBase64(data);
                if (png != null) return browser.pasteImageData("image/png", png);
            }
            Object text = clipboard.getContents(TextTransfer.getInstance());
            return browser.pastePlainText(text == null ? "" : text.toString());
        } catch (Throwable ignored) { return false; }
        finally { clipboard.dispose(); }
    }

    private static String pngBase64(ImageData data) {
        try {
            ImageLoader loader = new ImageLoader();
            loader.data = new ImageData[]{data};
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            loader.save(out, SWT.IMAGE_PNG);
            return Base64.getEncoder().encodeToString(out.toByteArray());
        } catch (Throwable ignored) { return null; }
    }

    /** Called by RigelBrowser's script-message clipboard handler. */
    static boolean writePayload(Display display, String payload) {
        if (payload == null) return false;
        String text = "", imageUrl = "";
        try {
            if (payload.startsWith("text:")) {
                text = utf8(payload.substring(5));
            } else if (payload.startsWith("image:")) {
                imageUrl = payload.substring(6);
            } else if (payload.startsWith("both:")) {
                int split = payload.indexOf('|', 5);
                if (split > 0) {
                    text = utf8(payload.substring(5, split));
                    imageUrl = payload.substring(split + 1);
                }
            } else return false;

            ImageData image = decodeImage(imageUrl);
            List<Object> values = new ArrayList<>();
            List<Transfer> transfers = new ArrayList<>();
            if (!text.isEmpty()) {
                values.add(text); transfers.add(TextTransfer.getInstance());
            }
            if (image != null) {
                values.add(image); transfers.add(ImageTransfer.getInstance());
            }
            if (values.isEmpty() && !imageUrl.isEmpty() && !imageUrl.startsWith("data:")) {
                values.add(imageUrl); transfers.add(TextTransfer.getInstance());
            }
            if (values.isEmpty()) return false;
            Clipboard clipboard = new Clipboard(display);
            try {
                clipboard.setContents(values.toArray(), transfers.toArray(new Transfer[0]));
                return true;
            } finally { clipboard.dispose(); }
        } catch (Throwable ignored) { return false; }
    }

    private static String utf8(String base64) {
        return new String(Base64.getDecoder().decode(base64), StandardCharsets.UTF_8);
    }

    private static ImageData decodeImage(String dataUrl) {
        if (dataUrl == null || !dataUrl.startsWith("data:")) return null;
        try {
            int comma = dataUrl.indexOf(',');
            if (comma < 0) return null;
            byte[] bytes = Base64.getDecoder().decode(dataUrl.substring(comma + 1));
            ImageData[] images = new ImageLoader().load(new ByteArrayInputStream(bytes));
            return images.length == 0 ? null : images[0];
        } catch (Throwable ignored) { return null; }
    }
}

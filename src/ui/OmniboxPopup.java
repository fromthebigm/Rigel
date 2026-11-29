package ui;

import org.eclipse.swt.SWT;
import org.eclipse.swt.events.PaintEvent;
import org.eclipse.swt.graphics.GC;
import org.eclipse.swt.graphics.Point;
import org.eclipse.swt.graphics.Rectangle;
import org.eclipse.swt.layout.GridData;
import org.eclipse.swt.widgets.Canvas;
import org.eclipse.swt.widgets.Display;
import org.eclipse.swt.widgets.Shell;
import org.eclipse.swt.widgets.Text;

import java.util.ArrayList;
import java.util.List;
import java.util.function.Consumer;

/** Chrome-style in-window suggestion overlay. No popup Menu and no second
 *  native window: the Canvas is NO_FOCUS and lives above the page inside the
 *  same Shell, so opening/clicking suggestions cannot steal the caret. */
final class OmniboxPopup {
    record Choice(boolean search, String title, String url, String subtitle) {}

    private static final int SEARCH_ROW_HEIGHT = 30;
    private static final int RESULT_ROW_HEIGHT = 36;
    private final Text address;
    private final Display display;
    private final Consumer<Choice> picker;
    private Canvas canvas;
    private List<Choice> rows = List.of();
    private int selected = -1;
    private int hovered = -1;
    private boolean explicitSelection;

    OmniboxPopup(Text address, Consumer<Choice> picker) {
        this.address = address;
        this.display = address.getDisplay();
        this.picker = picker;
        address.addDisposeListener(e -> dispose());
    }

    void show(String query, String engineName, List<OmniboxSuggestions.Result> results) {
        if (address.isDisposed() || query == null || query.isBlank()) { hide(); return; }
        ArrayList<Choice> next = new ArrayList<>();
        String engine = engineName == null || engineName.isBlank() ? "the web" : engineName;
        next.add(new Choice(true, "Search " + engine + " for “" + query.trim() + "”", "", "Search the web"));
        if (results != null) {
            for (OmniboxSuggestions.Result result : results) {
                String title = result.title() == null || result.title().isBlank() ? result.url() : result.title();
                next.add(new Choice(false, title, result.url(),
                        (result.bookmark() ? "Bookmark · " : "") + result.url()));
            }
        }
        rows = List.copyOf(next);
        selected = -1; hovered = -1; explicitSelection = false;
        ensureCreated();
        layoutOverlay();
        canvas.moveAbove(null);
        canvas.setVisible(true);
        canvas.redraw();
    }

    private void ensureCreated() {
        if (canvas != null && !canvas.isDisposed()) return;
        Shell shell = address.getShell();
        canvas = new Canvas(shell, SWT.NO_BACKGROUND | SWT.NO_FOCUS | SWT.DOUBLE_BUFFERED);
        // Keep the overlay out of the shell's GridLayout while leaving it
        // visible and manually positioned above sibling controls.
        GridData excluded = new GridData(SWT.FILL, SWT.CENTER, true, false);
        excluded.exclude = true;
        excluded.widthHint = 0; excluded.heightHint = 0;
        canvas.setLayoutData(excluded);
        canvas.addPaintListener(this::paint);
        canvas.addMouseListener(new org.eclipse.swt.events.MouseAdapter() {
            @Override public void mouseDown(org.eclipse.swt.events.MouseEvent e) {
                if (e.button == 1) pickAt(e.y);
            }
        });
        canvas.addMouseMoveListener(e -> {
            int row = rowAt(e.y);
            if (row != hovered) { hovered = row; canvas.redraw(); }
        });
        canvas.addMouseTrackListener(new org.eclipse.swt.events.MouseTrackAdapter() {
            @Override public void mouseExit(org.eclipse.swt.events.MouseEvent e) {
                hovered = -1; canvas.redraw();
            }
        });
    }

    private void layoutOverlay() {
        Shell shell = address.getShell();
        Rectangle client = shell.getClientArea();
        Rectangle a = address.getBounds();
        Point belowDisplay = address.toDisplay(0, a.height);
        Point below = shell.toControl(belowDisplay);
        int height = SEARCH_ROW_HEIGHT + Math.max(0, rows.size() - 1) * RESULT_ROW_HEIGHT;
        int width = Math.min(Math.max(420, a.width), client.width);
        int x = Math.max(client.x, Math.min(below.x, client.x + client.width - width));
        int y = below.y + 4;
        if (y + height > client.y + client.height) {
            Point above = shell.toControl(address.toDisplay(0, 0));
            if (above.y - height - 4 >= client.y) y = above.y - height - 4;
            else height = Math.max(SEARCH_ROW_HEIGHT, client.y + client.height - y);
        }
        canvas.setBounds(x, y, width, height);
    }

    private void paint(PaintEvent event) {
        if (canvas == null || canvas.isDisposed()) return;
        GC gc = event.gc;
        int width = canvas.getSize().x;
        gc.setBackground(display.getSystemColor(SWT.COLOR_LIST_BACKGROUND));
        gc.fillRectangle(0, 0, width, canvas.getSize().y);
        int y = 0;
        for (int i = 0; i < rows.size(); i++) {
            Choice row = rows.get(i);
            int height = row.search() ? SEARCH_ROW_HEIGHT : RESULT_ROW_HEIGHT;
            if (y >= canvas.getSize().y) break;
            boolean hot = i == selected || i == hovered;
            gc.setBackground(display.getSystemColor(hot ? SWT.COLOR_LIST_SELECTION : SWT.COLOR_LIST_BACKGROUND));
            gc.fillRectangle(0, y, width, height);
            gc.setForeground(display.getSystemColor(hot ? SWT.COLOR_LIST_SELECTION_TEXT : SWT.COLOR_LIST_FOREGROUND));
            gc.drawText(ellipsize(gc, row.title(), width - 24), 12, y + (row.search() ? 7 : 3), true);
            if (!row.search()) {
                gc.setForeground(display.getSystemColor(SWT.COLOR_DARK_GRAY));
                gc.drawText(ellipsize(gc, row.subtitle(), width - 24), 12, y + 19, true);
            }
            y += height;
        }
    }

    private static String ellipsize(GC gc, String text, int maxWidth) {
        String value = text == null ? "" : text.replace('\n', ' ').replace('\r', ' ');
        if (gc.stringExtent(value).x <= maxWidth) return value;
        String suffix = "…";
        int low = 0, high = value.length();
        while (low < high) {
            int mid = (low + high + 1) >>> 1;
            if (gc.stringExtent(value.substring(0, mid) + suffix).x <= maxWidth) low = mid;
            else high = mid - 1;
        }
        return value.substring(0, low) + suffix;
    }

    void moveSelection(int delta) {
        if (!isVisible() || rows.isEmpty() || delta == 0) return;
        if (selected < 0) selected = delta > 0 ? 0 : rows.size() - 1;
        else selected = Math.floorMod(selected + delta, rows.size());
        explicitSelection = true;
        hovered = -1;
        canvas.redraw();
    }

    Choice selectedChoice() {
        return explicitSelection && selected >= 0 && selected < rows.size() ? rows.get(selected) : null;
    }

    private int rowAt(int y) {
        if (y < 0) return -1;
        if (y < SEARCH_ROW_HEIGHT) return 0;
        int index = 1 + (y - SEARCH_ROW_HEIGHT) / RESULT_ROW_HEIGHT;
        return index >= 1 && index < rows.size() ? index : -1;
    }

    private void pickAt(int y) {
        int index = rowAt(y);
        if (index >= 0) pick(index);
    }

    private void pick(int index) {
        if (index < 0 || index >= rows.size()) return;
        picker.accept(rows.get(index));
    }

    boolean owns(Object widget) { return canvas != null && !canvas.isDisposed() && widget == canvas; }

    boolean isVisible() { return canvas != null && !canvas.isDisposed() && canvas.getVisible(); }

    void hide() {
        selected = -1; hovered = -1; explicitSelection = false;
        if (canvas != null && !canvas.isDisposed()) canvas.setVisible(false);
    }

    void dispose() {
        if (canvas != null && !canvas.isDisposed()) canvas.dispose();
        canvas = null; rows = List.of();
    }

    // Package-private interaction harness hooks (same code path as real input).
    int rowCountForTesting() { return rows.size(); }
    void clickRowForTesting(int index) { pick(index); }
}

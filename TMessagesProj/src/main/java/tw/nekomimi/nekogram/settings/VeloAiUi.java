package tw.nekomimi.nekogram.settings;

import android.graphics.Canvas;
import android.graphics.Rect;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewGroup;
import android.widget.EditText;
import android.widget.TextView;

import org.json.JSONArray;
import org.json.JSONObject;
import org.telegram.messenger.AndroidUtilities;
import org.telegram.messenger.FileLog;
import org.telegram.ui.ActionBar.BaseFragment;
import org.telegram.ui.LaunchActivity;

import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicReference;

/**
 * Full in-app UI control for Velo-AI (velo25).
 *
 * The agent lives inside VeloGram, so it drives the app's own view
 * hierarchy directly — no accessibility service. It can dump the visible
 * elements of the current screen (including dialog / popup-menu windows,
 * which are separate window roots), tap / long-press by text, index or
 * coordinates, swipe/scroll, press Back, type into input fields and wait
 * for the screen to change. Every action is verified by re-dumping the
 * screen afterwards and reporting whether it changed.
 *
 * All methods block the calling (agent) thread and run the actual view
 * work on the UI thread.
 */
public class VeloAiUi {

    private static final int MAX_ELEMENTS = 140;
    private static final int MAX_TEXT_LEN = 160;

    /** One visible element from the last dump. */
    private static class El {
        WeakReference<View> view;
        WeakReference<View> root;
        String text = "";
        String desc = "";
        String cls = "";
        Rect bounds = new Rect();
        boolean clickable;
        boolean longClickable;
        boolean scrollable;
        boolean editable;
        boolean enabled = true;
        boolean selected;
        boolean checked;
        boolean hasChecked;
        int windowIndex;
    }

    private static volatile List<El> lastElements = new ArrayList<>();
    private static volatile String lastSignature = "";
    /** Set by allRoots(): true when separate windows could be read. */
    private static volatile boolean lastRootsReadable;
    private static volatile int lastRootsCount;

    // ------------------------------------------------------------------
    // Public API (agent thread)
    // ------------------------------------------------------------------

    /**
     * Dumps the current screen's visible elements as JSON.
     * velo36: an intermittent 0-element dump (window not yet drawn /
     * app just foregrounded) is retried a few times with a short wait
     * instead of being reported as an empty screen; the result always
     * carries screen_state so a genuinely empty/not-drawn window is
     * honest, never faked.
     */
    public static JSONObject dumpScreen(int maxElements) throws Exception {
        final int cap = maxElements <= 0 ? MAX_ELEMENTS
                : Math.min(maxElements, 250);
        JSONObject screen = null;
        int attempts = 0;
        for (int attempt = 0; attempt < 4; attempt++) {
            attempts++;
            screen = runUi(() -> {
                VeloAiBubble.dismissPopup();
                List<El> elements = collectElements();
                lastElements = elements;
                JSONObject json = screenJson(elements, cap);
                lastSignature = signatureOf(elements);
                json.put("signature", lastSignature);
                return json;
            });
            if (screen.optInt("elements_total", 0) > 0
                    || Looper.myLooper() == Looper.getMainLooper()) {
                break;
            }
            try {
                Thread.sleep(350);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                break;
            }
        }
        if (screen != null) {
            screen.put("attempts", attempts);
            if (screen.optInt("elements_total", 0) == 0) {
                screen.put("screen_state", screen.optBoolean("window_open", false)
                        ? "window_not_drawn" : "no_window");
                screen.put("screen_note", "no UI elements could be read "
                        + "after " + attempts + " attempts; the app "
                        + "window is not drawn yet (background, just "
                        + "foregrounded, or display off). Retry, or use "
                        + "wake_screen=true if the display may be off");
            } else {
                screen.put("screen_state", "drawn");
            }
        }
        return screen;
    }

    /**
     * Taps an element by visible text / content description, by index from
     * the last dump, or by screen coordinates. Returns a result JSON with
     * what was tapped and the verified new screen.
     */
    public static JSONObject tap(String text, int index, int x, int y,
                                 boolean longPress, boolean allowDestructive)
            throws Exception {
        String before = currentSignature();
        JSONObject action = runUi(() -> {
            VeloAiBubble.dismissPopup();
            El target = null;
            if (index >= 0) {
                List<El> cached = lastElements;
                if (index < cached.size()) {
                    target = cached.get(index);
                }
                if (target == null) {
                    // Stale index: re-collect and try the same position.
                    List<El> fresh = collectElements();
                    lastElements = fresh;
                    if (index < fresh.size()) {
                        target = fresh.get(index);
                    }
                }
            } else if (text != null && !text.trim().isEmpty()) {
                List<El> fresh = collectElements();
                lastElements = fresh;
                target = findByText(fresh, text.trim());
            }
            int tapX = x;
            int tapY = y;
            String matched = "";
            View root = null;
            if (target != null) {
                tapX = target.bounds.centerX();
                tapY = target.bounds.centerY();
                matched = !target.text.isEmpty() ? target.text : target.desc;
                root = target.root == null ? null : target.root.get();
            }
            if (tapX < 0 || tapY < 0) {
                throw new Exception("element not found"
                        + (text != null && !text.isEmpty()
                                ? ": \"" + text + "\" is not on screen; "
                                        + "dump_screen to see what is"
                                : " (bad index/coordinates)"));
            }
            // velo26 MCP safety: destructive elements are blocked BEFORE
            // dispatch for every addressing mode (text, index and raw
            // coordinates), not only for text taps.
            if (!allowDestructive) {
                String label = matched;
                if (label == null || label.isEmpty()) {
                    label = labelAtPoint(lastElements, tapX, tapY);
                }
                if (isDestructiveLabel(label)) {
                    throw new Exception("refused: this tap would hit the "
                            + "destructive element \"" + label + "\". Only "
                            + "tap it when the user explicitly ordered that "
                            + "exact action, then retry with "
                            + "allow_destructive=true (MCP: confirm=true)");
                }
            }
            if (root == null) {
                root = topRoot();
            }
            boolean dispatched = dispatchTap(root, tapX, tapY, longPress);
            if (!dispatched && target != null && target.view != null) {
                View v = target.view.get();
                if (v != null) {
                    dispatched = longPress ? v.performLongClick()
                            : v.performClick();
                }
            }
            JSONObject data = new JSONObject();
            data.put("tapped", matched);
            data.put("x", tapX);
            data.put("y", tapY);
            data.put("long_press", longPress);
            data.put("dispatched", dispatched);
            return data;
        });
        return withVerifiedScreen(action, before);
    }

    /** Swipes between two screen points (or a direction across the screen). */
    public static JSONObject swipe(int x1, int y1, int x2, int y2,
                                   String direction, int durationMs)
            throws Exception {
        String before = currentSignature();
        final int duration = durationMs <= 0 ? 350
                : Math.min(durationMs, 3000);
        JSONObject action = runUi(() -> {
            VeloAiBubble.dismissPopup();
            View root = topRoot();
            if (root == null) {
                throw new Exception("app window is not open");
            }
            int[] loc = new int[2];
            root.getLocationOnScreen(loc);
            int w = root.getWidth();
            int h = root.getHeight();
            int sx = x1, sy = y1, ex = x2, ey = y2;
            if (direction != null && !direction.trim().isEmpty()) {
                String d = direction.trim().toLowerCase();
                int cx = loc[0] + w / 2;
                int cy = loc[1] + h / 2;
                int dx = w / 3;
                int dy = h / 3;
                sx = cx; sy = cy; ex = cx; ey = cy;
                switch (d) {
                    case "up":    sy = cy + dy; ey = cy - dy; break;
                    case "down":  sy = cy - dy; ey = cy + dy; break;
                    case "left":  sx = cx + dx; ex = cx - dx; break;
                    case "right": sx = cx - dx; ex = cx + dx; break;
                    default:
                        throw new Exception("direction must be up/down/left/right");
                }
            }
            if (sx < 0 || sy < 0 || ex < 0 || ey < 0) {
                throw new Exception("swipe needs x1,y1,x2,y2 or a direction");
            }
            dispatchSwipe(root, sx, sy, ex, ey, duration);
            JSONObject data = new JSONObject();
            data.put("swiped", true);
            data.put("from", new JSONArray().put(sx).put(sy));
            data.put("to", new JSONArray().put(ex).put(ey));
            return data;
        });
        // dispatchSwipe posts the move/up events; give them time to land.
        Thread.sleep(duration + 250);
        return withVerifiedScreen(action, before);
    }

    /** Presses Back (dismisses a dialog/popup first, else navigates back). */
    public static JSONObject pressBack() throws Exception {
        String before = currentSignature();
        JSONObject action = runUi(() -> {
            LaunchActivity activity = LaunchActivity.instance;
            if (activity == null || activity.isFinishing()) {
                throw new Exception("app window is not open");
            }
            View decor = activity.getWindow() == null ? null
                    : activity.getWindow().getDecorView();
            View top = topRoot();
            boolean handled = false;
            if (top != null && decor != null && top != decor) {
                // A dialog / popup menu window is on top: Back goes to it.
                long now = SystemClock.uptimeMillis();
                handled = top.dispatchKeyEvent(new KeyEvent(now, now,
                        KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_BACK, 0));
                top.dispatchKeyEvent(new KeyEvent(now, now,
                        KeyEvent.ACTION_UP, KeyEvent.KEYCODE_BACK, 0));
            }
            if (!handled) {
                activity.onBackPressed();
                handled = true;
            }
            JSONObject data = new JSONObject();
            data.put("back_pressed", handled);
            return data;
        });
        return withVerifiedScreen(action, before);
    }

    /** Types text into the focused (or first visible) input field. */
    public static JSONObject typeText(String text, boolean clearFirst)
            throws Exception {
        if (text == null) {
            text = "";
        }
        final String value = text;
        String before = currentSignature();
        JSONObject action = runUi(() -> {
            VeloAiBubble.dismissPopup();
            EditText target = findInputField();
            if (target == null) {
                throw new Exception("no input field on screen; tap the "
                        + "search/message field first (dump_screen shows "
                        + "editable elements)");
            }
            target.requestFocus();
            if (clearFirst) {
                target.setText(value);
            } else {
                int start = Math.max(0, target.getSelectionStart());
                int end = Math.max(start, target.getSelectionEnd());
                target.getText().replace(start, end, value);
            }
            target.setSelection(target.getText().length());
            JSONObject data = new JSONObject();
            data.put("typed", value);
            data.put("field_text_now", target.getText().toString());
            return data;
        });
        return withVerifiedScreen(action, before);
    }

    /**
     * Waits until {@code text} appears on screen (or, with no text, until
     * the screen changes), up to timeoutMs. Reports what is on screen.
     */
    public static JSONObject waitFor(String text, int timeoutMs)
            throws Exception {
        int timeout = timeoutMs <= 0 ? 5000 : Math.min(timeoutMs, 20000);
        String startSignature = currentSignature();
        long deadline = System.currentTimeMillis() + timeout;
        boolean found = false;
        while (true) {
            JSONObject screen = dumpScreen(MAX_ELEMENTS);
            if (text != null && !text.trim().isEmpty()) {
                JSONArray elements = screen.optJSONArray("elements");
                if (elements != null) {
                    for (int i = 0; i < elements.length(); i++) {
                        JSONObject el = elements.optJSONObject(i);
                        if (el == null) {
                            continue;
                        }
                        if (containsIgnoreCase(el.optString("text"), text)
                                || containsIgnoreCase(el.optString("desc"), text)) {
                            found = true;
                            break;
                        }
                    }
                }
            } else if (!screen.optString("signature").equals(startSignature)) {
                found = true;
            }
            if (found || System.currentTimeMillis() >= deadline) {
                JSONObject data = new JSONObject();
                data.put("found", found);
                data.put("waited_for", text == null ? "screen change" : text);
                data.put("screen", screen);
                return data;
            }
            Thread.sleep(350);
        }
    }

    /**
     * Draws every app window root (main window + dialogs/popups) onto the
     * canvas in stacking order, so screenshots show menus and sheets too.
     * UI thread only. Returns false when only the decor view was drawn by
     * the caller fallback.
     */
    public static boolean drawAllRoots(Canvas canvas) {
        try {
            LaunchActivity activity = LaunchActivity.instance;
            if (activity == null || activity.getWindow() == null) {
                return false;
            }
            View decor = activity.getWindow().getDecorView();
            if (decor == null) {
                return false;
            }
            List<View> roots = allRoots(decor);
            int[] decorLoc = new int[2];
            decor.getLocationOnScreen(decorLoc);
            for (View root : roots) {
                if (root.getVisibility() != View.VISIBLE
                        || root.getWidth() <= 0 || root.getHeight() <= 0) {
                    continue;
                }
                int[] loc = new int[2];
                root.getLocationOnScreen(loc);
                canvas.save();
                canvas.translate(loc[0] - decorLoc[0], loc[1] - decorLoc[1]);
                root.draw(canvas);
                canvas.restore();
            }
            return true;
        } catch (Throwable e) {
            FileLog.e(e);
            return false;
        }
    }

    // ------------------------------------------------------------------
    // Screen collection
    // ------------------------------------------------------------------

    private static JSONObject withVerifiedScreen(JSONObject action,
                                                 String beforeSignature)
            throws Exception {
        // Let navigation/animations settle, then verify by re-dumping.
        Thread.sleep(750);
        JSONObject screen = dumpScreen(MAX_ELEMENTS);
        action.put("screen_changed",
                !screen.optString("signature").equals(beforeSignature));
        action.put("screen", screen);
        return action;
    }

    private static String currentSignature() {
        try {
            return dumpScreen(MAX_ELEMENTS).optString("signature");
        } catch (Exception e) {
            return lastSignature;
        }
    }

    private static JSONObject screenJson(List<El> elements, int cap)
            throws Exception {
        JSONObject screen = new JSONObject();
        LaunchActivity activity = LaunchActivity.instance;
        if (activity != null && activity.getWindow() != null) {
            View decor = activity.getWindow().getDecorView();
            if (decor != null) {
                screen.put("width", decor.getWidth());
                screen.put("height", decor.getHeight());
            }
        }
        try {
            BaseFragment top = LaunchActivity.getLastFragmentIncludeMainTabs();
            if (top != null) {
                screen.put("top_fragment", top.getClass().getSimpleName());
            }
        } catch (Throwable ignored) {
        }
        JSONArray array = new JSONArray();
        int count = Math.min(elements.size(), cap);
        for (int i = 0; i < count; i++) {
            El el = elements.get(i);
            JSONObject item = new JSONObject();
            item.put("i", i);
            if (!el.text.isEmpty()) {
                item.put("text", el.text);
            }
            if (!el.desc.isEmpty()) {
                item.put("desc", el.desc);
            }
            item.put("class", el.cls);
            item.put("bounds", new JSONArray()
                    .put(el.bounds.left).put(el.bounds.top)
                    .put(el.bounds.right).put(el.bounds.bottom));
            item.put("window", el.windowIndex);
            item.put("clickable", el.clickable);
            item.put("long_clickable", el.longClickable);
            item.put("scrollable", el.scrollable);
            item.put("editable", el.editable);
            item.put("enabled", el.enabled);
            item.put("selected", el.selected);
            if (el.hasChecked) {
                item.put("checked", el.checked);
            }
            array.put(item);
        }
        screen.put("elements", array);
        screen.put("elements_total", elements.size());
        screen.put("window_open", activity != null
                && activity.getWindow() != null
                && !activity.isFinishing());
        screen.put("windows", Math.max(1, lastRootsCount));
        screen.put("all_windows_readable", lastRootsReadable);
        if (!lastRootsReadable) {
            screen.put("windows_note", "separate windows (dialogs, popup "
                    + "menus, bottom sheets) could NOT be read on this "
                    + "device; only the main window is listed. Use "
                    + "take_screenshot and tap by coordinates for those.");
        }
        if (elements.size() > count) {
            screen.put("note", "element list truncated; scroll and dump again");
        }
        return screen;
    }

    private static String signatureOf(List<El> elements) {
        StringBuilder sb = new StringBuilder();
        try {
            BaseFragment top = LaunchActivity.getLastFragmentIncludeMainTabs();
            if (top != null) {
                sb.append(top.getClass().getSimpleName()).append('|');
            }
        } catch (Throwable ignored) {
        }
        for (El el : elements) {
            sb.append(el.text).append(';').append(el.desc).append(';')
                    .append(el.bounds.left).append(',').append(el.bounds.top)
                    .append(el.checked ? 'C' : '-')
                    .append(el.selected ? 'S' : '-')
                    .append('|');
            if (sb.length() > 8000) {
                break;
            }
        }
        return Integer.toHexString(sb.toString().hashCode())
                + ":" + elements.size();
    }

    /** UI thread only. velo26: collects from EVERY window root (main window
     *  plus dialogs/popups/bottom sheets), tagging each element with its
     *  window index, instead of only the top root. */
    private static List<El> collectElements() {
        List<El> out = new ArrayList<>();
        LaunchActivity activity = LaunchActivity.instance;
        if (activity == null || activity.getWindow() == null) {
            return out;
        }
        View decor = activity.getWindow().getDecorView();
        if (decor == null) {
            return out;
        }
        List<View> roots = allRoots(decor);
        // Topmost window first (dialogs/popups were added last), so a
        // 400-element collection cap can never be crowded out by the main
        // window behind a menu/dialog.
        for (int wi = roots.size() - 1; wi >= 0; wi--) {
            View root = roots.get(wi);
            if (root != null && root.getVisibility() == View.VISIBLE
                    && root.getWidth() > 0 && root.getHeight() > 0) {
                collectFrom(root, root, out, 0, wi);
            }
        }
        return out;
    }

    private static void collectFrom(View view, View root, List<El> out,
                                    int depth, int windowIndex) {
        if (view == null || depth > 40 || out.size() >= 400) {
            return;
        }
        if (view.getVisibility() != View.VISIBLE || view.getAlpha() <= 0f) {
            return;
        }
        // Never list (or tap) the Velo-AI bubble itself.
        CharSequence descCs = view.getContentDescription();
        String desc = descCs == null ? "" : descCs.toString().trim();
        if ("Velo-AI".equals(desc) && view.getWidth() < 300
                && view.getHeight() < 300) {
            return;
        }
        int[] loc = new int[2];
        view.getLocationOnScreen(loc);
        Rect bounds = new Rect(loc[0], loc[1],
                loc[0] + view.getWidth(), loc[1] + view.getHeight());
        boolean onScreen = bounds.width() > 0 && bounds.height() > 0
                && bounds.right > 0 && bounds.bottom > 0;
        if (onScreen) {
            String text = ownText(view);
            boolean clickable = view.isClickable();
            boolean longClickable = view.isLongClickable();
            boolean editable = view instanceof EditText;
            boolean scrollable = view.canScrollVertically(1)
                    || view.canScrollVertically(-1)
                    || view.canScrollHorizontally(1)
                    || view.canScrollHorizontally(-1);
            if (text.isEmpty() && (clickable || longClickable)) {
                text = descendantText(view, 3);
            }
            if (!text.isEmpty() || !desc.isEmpty() || clickable
                    || longClickable || editable) {
                El el = new El();
                el.view = new WeakReference<>(view);
                el.root = new WeakReference<>(root);
                el.text = truncate(text);
                el.desc = truncate(desc);
                el.cls = view.getClass().getSimpleName();
                el.bounds = bounds;
                el.clickable = clickable;
                el.longClickable = longClickable;
                el.scrollable = scrollable;
                el.editable = editable;
                el.enabled = view.isEnabled();
                el.selected = view.isSelected();
                el.windowIndex = windowIndex;
                // checked state: CompoundButton directly, or any view type
                // exposing a public isChecked() (Telegram custom switches).
                if (view instanceof android.widget.CompoundButton) {
                    el.checked = ((android.widget.CompoundButton) view).isChecked();
                    el.hasChecked = true;
                } else {
                    try {
                        Method m = view.getClass().getMethod("isChecked");
                        if (m.getReturnType() == boolean.class) {
                            Object v = m.invoke(view);
                            el.checked = v instanceof Boolean && (Boolean) v;
                            el.hasChecked = true;
                        }
                    } catch (Throwable ignored) {
                    }
                }
                out.add(el);
            }
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                collectFrom(group.getChildAt(i), root, out, depth + 1,
                        windowIndex);
            }
        }
    }

    /** Text drawn by this view itself (TextView, SimpleTextView, ...). */
    private static String ownText(View view) {
        try {
            if (view instanceof TextView) {
                CharSequence cs = ((TextView) view).getText();
                if (cs != null && cs.length() > 0) {
                    return cs.toString().trim();
                }
                CharSequence hint = ((TextView) view).getHint();
                return hint == null ? "" : hint.toString().trim();
            }
            // Telegram custom text views (SimpleTextView and friends)
            // expose getText() without extending TextView.
            Method getText = view.getClass().getMethod("getText");
            if (CharSequence.class.isAssignableFrom(getText.getReturnType())) {
                Object value = getText.invoke(view);
                return value == null ? "" : value.toString().trim();
            }
        } catch (Throwable ignored) {
        }
        return "";
    }

    private static String descendantText(View view, int depth) {
        if (depth <= 0 || !(view instanceof ViewGroup)) {
            return "";
        }
        StringBuilder sb = new StringBuilder();
        ViewGroup group = (ViewGroup) view;
        for (int i = 0; i < group.getChildCount() && sb.length() < 200; i++) {
            View child = group.getChildAt(i);
            if (child.getVisibility() != View.VISIBLE) {
                continue;
            }
            String t = ownText(child);
            if (t.isEmpty()) {
                t = descendantText(child, depth - 1);
            }
            if (!t.isEmpty()) {
                if (sb.length() > 0) {
                    sb.append(" | ");
                }
                sb.append(t);
            }
        }
        return sb.toString().trim();
    }

    /** Destructive labels (velo26): same list as the tool layer guard. */
    private static boolean isDestructiveLabel(String text) {
        if (text == null) {
            return false;
        }
        String t = text.trim().toLowerCase();
        String[] words = {"delete", "remove", "log out", "logout", "pay",
                "buy", "leave", "block", "clear history", "deactivate",
                "حذف", "خروج از حساب", "پرداخت", "خرید", "ترک", "مسدود",
                "پاک کردن", "لغو عضویت"};
        for (String w : words) {
            if (t.equals(w) || t.startsWith(w + " ") || t.endsWith(" " + w)) {
                return true;
            }
        }
        return false;
    }

    /** Label (text or description) of the smallest element containing a point. */
    private static String labelAtPoint(List<El> elements, int x, int y) {
        String best = "";
        long bestArea = Long.MAX_VALUE;
        for (El el : elements) {
            if (el.bounds.contains(x, y)) {
                long area = (long) el.bounds.width() * el.bounds.height();
                if (area < bestArea) {
                    String label = !el.text.isEmpty() ? el.text : el.desc;
                    if (!label.isEmpty()) {
                        best = label;
                        bestArea = area;
                    }
                }
            }
        }
        return best;
    }

    private static El findByText(List<El> elements, String query) {
        El containsMatch = null;
        for (El el : elements) {
            if (el.text.equalsIgnoreCase(query)
                    || el.desc.equalsIgnoreCase(query)) {
                return el;
            }
            if (containsMatch == null
                    && (containsIgnoreCase(el.text, query)
                            || containsIgnoreCase(el.desc, query))) {
                containsMatch = el;
            }
        }
        return containsMatch;
    }

    private static boolean containsIgnoreCase(String haystack, String needle) {
        return haystack != null && needle != null
                && haystack.toLowerCase().contains(needle.toLowerCase());
    }

    private static String truncate(String s) {
        if (s == null) {
            return "";
        }
        s = s.replace('\n', ' ').trim();
        return s.length() <= MAX_TEXT_LEN ? s
                : s.substring(0, MAX_TEXT_LEN) + "…";
    }

    // ------------------------------------------------------------------
    // Window roots (main window + dialogs / popup menus)
    // ------------------------------------------------------------------

    /** UI thread only: the topmost meaningful window root, or decor. */
    private static View topRoot() {
        LaunchActivity activity = LaunchActivity.instance;
        if (activity == null || activity.getWindow() == null) {
            return null;
        }
        View decor = activity.getWindow().getDecorView();
        if (decor == null) {
            return null;
        }
        List<View> roots = allRoots(decor);
        View top = decor;
        for (View root : roots) {
            if (root == decor || root.getVisibility() != View.VISIBLE) {
                continue;
            }
            // Skip tiny transient windows (toasts): a real dialog/menu
            // covers a meaningful part of the screen.
            if (root.getWidth() >= decor.getWidth() / 2
                    || root.getHeight() >= decor.getHeight() / 3) {
                top = root;
            }
        }
        return top;
    }

    /**
     * All window roots of this process in stacking order. Dialogs and
     * popup menus live in separate windows, reachable only through
     * WindowManagerGlobal (hidden API, best-effort reflection). Falls back
     * to just the decor view when reflection is blocked.
     */
    private static List<View> allRoots(View decor) {
        List<View> roots = new ArrayList<>();
        boolean readable = false;
        try {
            Class<?> wmgClass = Class.forName("android.view.WindowManagerGlobal");
            Method getInstance = wmgClass.getMethod("getInstance");
            Object wmg = getInstance.invoke(null);
            Field viewsField = wmgClass.getDeclaredField("mViews");
            viewsField.setAccessible(true);
            Object views = viewsField.get(wmg);
            if (views instanceof List) {
                readable = true;
                for (Object v : (List<?>) views) {
                    if (v instanceof View) {
                        roots.add((View) v);
                    }
                }
            }
        } catch (Throwable e) {
            FileLog.e(e);
        }
        if (!roots.contains(decor)) {
            roots.add(0, decor);
        }
        lastRootsReadable = readable;
        lastRootsCount = roots.size();
        return roots;
    }

    // ------------------------------------------------------------------
    // Touch dispatch
    // ------------------------------------------------------------------

    /** Dispatches a real tap/long-press at screen coordinates. UI thread. */
    private static boolean dispatchTap(View root, int screenX, int screenY,
                                       boolean longPress) {
        if (root == null) {
            return false;
        }
        int[] loc = new int[2];
        root.getLocationOnScreen(loc);
        float x = screenX - loc[0];
        float y = screenY - loc[1];
        long downTime = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(downTime, downTime,
                MotionEvent.ACTION_DOWN, x, y, 0);
        boolean handled = root.dispatchTouchEvent(down);
        down.recycle();
        if (longPress) {
            // Hold the finger down long enough for long-press handlers.
            final View r = root;
            new Handler(Looper.getMainLooper()).postDelayed(() -> {
                long now = SystemClock.uptimeMillis();
                MotionEvent up = MotionEvent.obtain(downTime, now,
                        MotionEvent.ACTION_UP, x, y, 0);
                r.dispatchTouchEvent(up);
                up.recycle();
            }, 650);
        } else {
            long now = SystemClock.uptimeMillis();
            MotionEvent up = MotionEvent.obtain(downTime, now,
                    MotionEvent.ACTION_UP, x, y, 0);
            handled = root.dispatchTouchEvent(up) || handled;
            up.recycle();
        }
        return handled;
    }

    /** Dispatches an interpolated swipe. UI thread; events are posted. */
    private static void dispatchSwipe(View root, int sx, int sy, int ex,
                                      int ey, int durationMs) {
        int[] loc = new int[2];
        root.getLocationOnScreen(loc);
        final float startX = sx - loc[0];
        final float startY = sy - loc[1];
        final float endX = ex - loc[0];
        final float endY = ey - loc[1];
        final long downTime = SystemClock.uptimeMillis();
        MotionEvent down = MotionEvent.obtain(downTime, downTime,
                MotionEvent.ACTION_DOWN, startX, startY, 0);
        root.dispatchTouchEvent(down);
        down.recycle();
        Handler handler = new Handler(Looper.getMainLooper());
        int steps = Math.max(5, durationMs / 16);
        for (int i = 1; i <= steps; i++) {
            final int step = i;
            handler.postDelayed(() -> {
                float f = (float) step / steps;
                float x = startX + (endX - startX) * f;
                float y = startY + (endY - startY) * f;
                long now = SystemClock.uptimeMillis();
                int action = step == steps
                        ? MotionEvent.ACTION_UP : MotionEvent.ACTION_MOVE;
                MotionEvent event = MotionEvent.obtain(downTime, now,
                        action, x, y, 0);
                root.dispatchTouchEvent(event);
                event.recycle();
            }, (long) durationMs * i / steps);
        }
    }

    private static EditText findInputField() {
        View root = topRoot();
        if (root == null) {
            return null;
        }
        View focused = root.findFocus();
        if (focused instanceof EditText && focused.isShown()) {
            return (EditText) focused;
        }
        return firstEditText(root, 0);
    }

    private static EditText firstEditText(View view, int depth) {
        if (view == null || depth > 40) {
            return null;
        }
        if (view instanceof EditText && view.getVisibility() == View.VISIBLE
                && view.isEnabled()) {
            return (EditText) view;
        }
        if (view instanceof ViewGroup) {
            ViewGroup group = (ViewGroup) view;
            for (int i = 0; i < group.getChildCount(); i++) {
                EditText found = firstEditText(group.getChildAt(i), depth + 1);
                if (found != null) {
                    return found;
                }
            }
        }
        return null;
    }

    // ------------------------------------------------------------------
    // UI-thread plumbing
    // ------------------------------------------------------------------

    private static <T> T runUi(Callable<T> callable) throws Exception {
        if (Looper.myLooper() == Looper.getMainLooper()) {
            return callable.call();
        }
        if (Thread.currentThread().isInterrupted()) {
            throw new Exception("interrupted");
        }
        AtomicReference<T> result = new AtomicReference<>();
        AtomicReference<Throwable> thrown = new AtomicReference<>();
        CountDownLatch latch = new CountDownLatch(1);
        AndroidUtilities.runOnUIThread(() -> {
            try {
                result.set(callable.call());
            } catch (Throwable t) {
                thrown.set(t);
            } finally {
                latch.countDown();
            }
        });
        boolean done;
        try {
            done = latch.await(15, TimeUnit.SECONDS);
        } catch (InterruptedException e) {
            Thread.currentThread().interrupt();
            throw e;
        }
        if (!done) {
            throw new Exception("UI operation timed out");
        }
        Throwable t = thrown.get();
        if (t != null) {
            if (t instanceof Exception) {
                throw (Exception) t;
            }
            throw new Exception(t.getMessage() == null
                    ? "UI operation failed" : t.getMessage());
        }
        return result.get();
    }
}

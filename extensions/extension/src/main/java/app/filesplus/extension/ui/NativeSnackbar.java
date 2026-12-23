package app.filesplus.extension.ui;

import android.app.Activity;
import android.view.View;

import app.filesplus.extension.DiagLog;

/**
 * The app's own Material Snackbar (DESIGN 5.14). The Clipboard patch replaces the three stubs with calls to the
 * app's R8-renamed {@code Snackbar.make}, {@code setAction} and {@code show}; unpatched they throw and
 * {@link #show} returns false, so the caller falls back to a toast.
 */
public final class NativeSnackbar {
    /** The app's own snackbar time (its wrapper passes 6000 ms). */
    static final int DURATION_MS = 6000;

    private NativeSnackbar() {}

    /** Patched: {@code Snackbar.make(anchor, text, ms)}. */
    public static Object make(View anchor, CharSequence text, int ms) {
        throw new IllegalStateException("Native snackbar is unavailable");
    }

    /** Patched: {@code snackbar.setAction(label, listener)}. */
    public static void setAction(Object bar, CharSequence label, View.OnClickListener listener) {
        throw new IllegalStateException("Native snackbar is unavailable");
    }

    /** Patched: {@code snackbar.show()}. */
    public static void show(Object bar) {
        throw new IllegalStateException("Native snackbar is unavailable");
    }

    /**
     * Shows {@code text} with the app's "Undo" action at the bottom of {@code activity}. Main thread. Returns
     * false (nothing shown) when the snackbar or the label is unavailable.
     */
    public static boolean show(Activity activity, CharSequence text, Runnable action) {
        try {
            if (activity == null || activity.isFinishing() || activity.isDestroyed()) return false;
            View content = activity.findViewById(android.R.id.content);
            // In the screen's CoordinatorLayout the bar pushes the floating button up instead of hiding under it.
            View coordinator = content == null ? null : coordinator(content);
            View anchor = coordinator != null ? coordinator : content;
            int label = activity.getResources().getIdentifier("undo_action", "string", activity.getPackageName());
            if (anchor == null || label == 0) return false;
            Object bar = make(anchor, text, DURATION_MS);
            setAction(bar, activity.getText(label), v -> {
                try {
                    action.run();
                } catch (Throwable t) {
                    DiagLog.e("undo", "Snackbar action failed", t);
                }
            });
            show(bar);
            return true;
        } catch (Throwable t) {
            DiagLog.e("undo", "Cannot show the snackbar", t);
            return false;
        }
    }

    private static final String COORDINATOR = "androidx.coordinatorlayout.widget.CoordinatorLayout";

    /** The last shown CoordinatorLayout below {@code root} in drawing order (the screen on top), or null. */
    static View coordinator(View root) {
        View found = null;
        if (!root.isShown()) return null;
        if (isCoordinator(root.getClass())) found = root;
        if (root instanceof android.view.ViewGroup) {
            android.view.ViewGroup group = (android.view.ViewGroup) root;
            for (int i = 0; i < group.getChildCount(); i++) {
                View inner = coordinator(group.getChildAt(i));
                if (inner != null) found = inner;
            }
        }
        return found;
    }

    private static boolean isCoordinator(Class<?> type) {
        for (Class<?> at = type; at != null; at = at.getSuperclass()) {
            if (COORDINATOR.equals(at.getName())) return true;
        }
        return false;
    }
}

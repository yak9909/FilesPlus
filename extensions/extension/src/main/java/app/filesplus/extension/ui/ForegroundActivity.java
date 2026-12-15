package app.filesplus.extension.ui;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;

import app.filesplus.extension.DiagLog;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;

/** Remembers the resumed Activity, for dialogs opened from hooks that only have the application context. */
public final class ForegroundActivity {
    private static volatile WeakReference<Activity> current = new WeakReference<>(null);
    /** Main thread only. */
    private static final Map<Activity, List<Runnable>> ON_DESTROY = new WeakHashMap<>();
    /** Main thread only. */
    private static final Map<Activity, List<Runnable>> ON_RESUME = new WeakHashMap<>();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static boolean installed;

    private ForegroundActivity() {}

    public static synchronized void install(Application app) {
        if (installed || app == null) return;
        installed = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityResumed(Activity activity) {
                current = new WeakReference<>(activity);
                List<Runnable> actions = ON_RESUME.remove(activity);
                if (actions == null) return;
                // Resume callbacks run before the window is made visible again: act one message later.
                for (Runnable action : actions) {
                    MAIN.post(() -> {
                        try { action.run(); } catch (Throwable t) { DiagLog.e("ui", "resume action failed", t); }
                    });
                }
            }

            @Override public void onActivityPaused(Activity activity) {
                if (current.get() == activity) current = new WeakReference<>(null);
            }

            @Override public void onActivityCreated(Activity activity, Bundle state) {}
            @Override public void onActivityStarted(Activity activity) {}
            @Override public void onActivityStopped(Activity activity) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
            @Override public void onActivityDestroyed(Activity activity) {
                if (current.get() == activity) current = new WeakReference<>(null);
                ON_RESUME.remove(activity);
                List<Runnable> actions = ON_DESTROY.remove(activity);
                if (actions == null) return;
                for (Runnable action : actions) {
                    try { action.run(); } catch (Throwable t) { DiagLog.e("ui", "destroy action failed", t); }
                }
            }
        });
        DiagLog.i("ui", "Foreground activity tracking installed");
    }

    /**
     * Runs {@code action} while {@code activity} is being destroyed (also for a rotation), before its windows are
     * removed: the place to dismiss a dialog, which would otherwise leak without calling its dismiss listener.
     * Main thread.
     */
    public static void whenDestroyed(Activity activity, Runnable action) {
        if (activity == null || action == null) return;
        ON_DESTROY.computeIfAbsent(activity, key -> new ArrayList<>()).add(action);
    }

    /** Drops an action given to {@link #whenDestroyed} that is no longer needed. Main thread. */
    public static void forget(Activity activity, Runnable action) {
        List<Runnable> actions = activity == null ? null : ON_DESTROY.get(activity);
        if (actions == null) return;
        actions.remove(action);
        if (actions.isEmpty()) ON_DESTROY.remove(activity);
    }

    /**
     * Runs {@code action} once, shortly after {@code activity} is resumed next and its window is visible again
     * (dropped if it is destroyed first). Main thread.
     */
    public static void whenResumed(Activity activity, Runnable action) {
        if (activity == null || action == null) return;
        ON_RESUME.computeIfAbsent(activity, key -> new ArrayList<>()).add(action);
    }

    /** The resumed Activity, or null (none, or it is finishing or destroyed). Main thread. */
    public static Activity current() {
        Activity activity = current.get();
        return activity == null || activity.isFinishing() || activity.isDestroyed() ? null : activity;
    }
}

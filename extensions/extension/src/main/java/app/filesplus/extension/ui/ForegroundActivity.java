package app.filesplus.extension.ui;

import android.app.Activity;
import android.app.Application;
import android.os.Bundle;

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
    private static boolean installed;

    private ForegroundActivity() {}

    public static synchronized void install(Application app) {
        if (installed || app == null) return;
        installed = true;
        app.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
            @Override public void onActivityResumed(Activity activity) { current = new WeakReference<>(activity); }

            @Override public void onActivityPaused(Activity activity) {
                if (current.get() == activity) current = new WeakReference<>(null);
            }

            @Override public void onActivityCreated(Activity activity, Bundle state) {}
            @Override public void onActivityStarted(Activity activity) {}
            @Override public void onActivityStopped(Activity activity) {}
            @Override public void onActivitySaveInstanceState(Activity activity, Bundle state) {}
            @Override public void onActivityDestroyed(Activity activity) {
                if (current.get() == activity) current = new WeakReference<>(null);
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

    /** The resumed Activity, or null (none, or it is finishing or destroyed). Main thread. */
    public static Activity current() {
        Activity activity = current.get();
        return activity == null || activity.isFinishing() || activity.isDestroyed() ? null : activity;
    }
}

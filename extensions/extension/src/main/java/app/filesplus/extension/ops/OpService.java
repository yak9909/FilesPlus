package app.filesplus.extension.ops;

import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.PendingIntent;
import android.app.Service;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.ServiceInfo;
import android.os.IBinder;
import android.os.SystemClock;

import app.filesplus.extension.DiagLog;

/**
 * The {@code dataSync} foreground service of a long file operation (DESIGN §10.8): a notification with the progress
 * and a cancel button while the job runs on the single file thread. The service does no work itself. One job at a
 * time. When it cannot run (not in the manifest, refused by the system) the caller goes on without it.
 */
public final class OpService extends Service {
    private static final String AREA = "ops";
    private static final String CHANNEL = "filesplus_ops";
    private static final String ACTION_CANCEL = "app.filesplus.extension.ops.CANCEL";
    private static final int NOTIFICATION_ID = 0x7e4f5001;
    private static final long UPDATE_MS = 1_000;

    private static final Object LOCK = new Object();
    private static JobProgress current;
    private static String title;
    private static long lastUpdate;
    /** The started service, after its startForeground. */
    private static OpService running;
    private volatile int lastStartId;
    /** Lets the device self test take the "cannot start" path. */
    public static volatile boolean refuseForTest;

    /** True when the patched manifest declares this service. */
    public static boolean available(Context context) {
        try {
            context.getPackageManager().getServiceInfo(new ComponentName(context, OpService.class), 0);
            return true;
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * Starts the notification for {@code progress}; {@code text} is the line shown above the bar. False when another
     * job holds it or the system refuses (for example a start from the background on Android 12+).
     */
    public static boolean begin(Context app, JobProgress progress, String text) {
        synchronized (LOCK) {
            if (current != null || refuseForTest) return false;
            current = progress;
            title = text;
            lastUpdate = 0;
        }
        try {
            app.startForegroundService(new Intent(app, OpService.class));
            return true;
        } catch (Throwable t) {
            DiagLog.i(AREA, "Foreground service refused: " + t);
            synchronized (LOCK) {
                if (current == progress) current = null;
            }
            return false;
        }
    }

    /** Refreshes the notification at most once a second. Any thread. */
    public static void update(Context app, JobProgress progress) {
        synchronized (LOCK) {
            if (current != progress) return;
            long now = SystemClock.elapsedRealtime();
            if (now - lastUpdate < UPDATE_MS) return;
            lastUpdate = now;
        }
        notify(app, progress);
    }

    /**
     * Ends the job's notification and the service. Any thread. A service that has not reached
     * {@link #onStartCommand} yet is not stopped from outside (stopping it before startForeground crashes the app on
     * Android 12+): it sees no job there, calls startForeground once and stops itself.
     */
    public static void end(Context app, JobProgress progress) {
        OpService service;
        synchronized (LOCK) {
            if (current != progress) return;
            current = null;
            service = running;
        }
        if (service != null) {
            try {
                service.stopSelf(service.lastStartId); // A newer start (next job) keeps it running.
            } catch (Throwable t) {
                DiagLog.e(AREA, "stopSelf failed", t);
            }
        }
        // update() may have posted the notification after the service was already gone (time limit, a killed
        // service): remove it unless a new job took the notification in the meantime.
        try {
            boolean idle;
            synchronized (LOCK) { idle = current == null; }
            NotificationManager manager = app.getSystemService(NotificationManager.class);
            if (idle && manager != null) manager.cancel(NOTIFICATION_ID);
        } catch (Throwable t) {
            DiagLog.e(AREA, "notification cancel failed", t);
        }
    }

    @Override public int onStartCommand(Intent intent, int flags, int startId) {
        try {
            JobProgress progress;
            synchronized (LOCK) { progress = current; }
            if (intent != null && ACTION_CANCEL.equals(intent.getAction())) {
                // The cancel button is a start too: end() must stop with this newest id, or stopSelf is ignored.
                JobProgress job;
                synchronized (LOCK) {
                    lastStartId = startId;
                    job = current;
                }
                if (job == null) {
                    stopSelf(startId); // The job already ended (or this is a stale button).
                } else {
                    job.cancel();
                    notify(this, job);
                }
                return START_NOT_STICKY;
            }
            startForeground(NOTIFICATION_ID, build(this, progress != null ? progress : new JobProgress(0, 0)),
                    ServiceInfo.FOREGROUND_SERVICE_TYPE_DATA_SYNC);
            boolean ended;
            synchronized (LOCK) {
                running = this;
                lastStartId = startId;
                ended = current == null; // The job ended before the service came up.
            }
            if (ended) stopSelf(startId);
        } catch (Throwable t) {
            DiagLog.e(AREA, "Foreground start failed", t);
            stopSelf();
        }
        return START_NOT_STICKY;
    }

    /** Android 15+ time limit of dataSync: stop at the next item boundary, like a cancel. */
    @Override public void onTimeout(int startId, int fgsType) {
        try {
            JobProgress progress;
            synchronized (LOCK) { progress = current; }
            if (progress != null) progress.cancel();
            DiagLog.i(AREA, "Foreground service time limit reached");
        } catch (Throwable t) {
            DiagLog.e(AREA, "onTimeout failed", t);
        } finally {
            stopSelf();
        }
    }

    @Override public void onDestroy() {
        synchronized (LOCK) {
            if (running == this) running = null;
        }
        try {
            stopForeground(STOP_FOREGROUND_REMOVE);
        } catch (Throwable t) {
            DiagLog.e(AREA, "stopForeground failed", t);
        }
        super.onDestroy();
    }

    @Override public IBinder onBind(Intent intent) { return null; }

    private static void notify(Context context, JobProgress progress) {
        try {
            NotificationManager manager = context.getSystemService(NotificationManager.class);
            if (manager != null) manager.notify(NOTIFICATION_ID, build(context, progress));
        } catch (Throwable t) {
            DiagLog.e(AREA, "notify failed", t);
        }
    }

    private static Notification build(Context context, JobProgress progress) {
        boolean ja = "ja".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
        NotificationManager manager = context.getSystemService(NotificationManager.class);
        if (manager != null && manager.getNotificationChannel(CHANNEL) == null) {
            manager.createNotificationChannel(new NotificationChannel(CHANNEL,
                    ja ? "ファイルの操作" : "File operations", NotificationManager.IMPORTANCE_LOW));
        }
        String heading;
        synchronized (LOCK) { heading = title == null ? "" : title; }
        boolean cancelling = progress.cancelled();
        String line = cancelling ? (ja ? "キャンセル中…" : "Cancelling…")
                : progress.doneItems() + " / " + progress.totalItems();
        Intent cancel = new Intent(context, OpService.class).setAction(ACTION_CANCEL);
        PendingIntent cancelIntent = PendingIntent.getService(context, 1, cancel,
                PendingIntent.FLAG_IMMUTABLE | PendingIntent.FLAG_UPDATE_CURRENT);
        Notification.Builder builder = new Notification.Builder(context, CHANNEL)
                .setSmallIcon(icon(context))
                .setContentTitle(heading)
                .setContentText(line)
                .setOnlyAlertOnce(true)
                .setOngoing(true)
                .setProgress(100, progress.percent(), progress.totalItems() == 0 && progress.totalBytes() == 0);
        if (!cancelling) {
            builder.addAction(new Notification.Action.Builder(null, ja ? "キャンセル" : "Cancel", cancelIntent).build());
        }
        return builder.build();
    }

    private static int icon(Context context) {
        int id = context.getResources().getIdentifier("quantum_gm_ic_storage_vd_theme_24", "drawable",
                context.getPackageName());
        return id != 0 ? id : android.R.drawable.stat_sys_upload;
    }
}

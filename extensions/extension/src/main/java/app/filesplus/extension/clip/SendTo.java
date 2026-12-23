package app.filesplus.extension.clip;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.widget.Toast;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.browse.LocalFolders;

import app.filesplus.extension.move.Destination;
import app.filesplus.extension.move.DestinationHistory;
import app.filesplus.extension.move.MoveQueue;
import app.filesplus.extension.settings.SettingsPages;
import app.filesplus.extension.ui.ForegroundActivity;

import java.io.File;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/**
 * "Send to…" (DESIGN §5.13): moves the chosen items into a recent destination, or into a folder from the app's own
 * picker. The items never touch the clipboard: they travel in a private {@link Clipboard.State} whose negative
 * {@code createdAt} can never equal the clipboard's. One send at a time, and never while a paste runs.
 */
final class SendTo {
    private static final String AREA = "clip";
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static long nextToken = System.nanoTime();
    /** Main thread only. */
    private static Request sending;
    private static volatile int succeeded;
    private static volatile int failed;
    private static volatile int refused;

    private SendTo() {}

    /** True while a send is between its menu tap and the end of its move. Main thread. */
    static boolean busy() { return sending != null; }

    /** From a menu item, on the UI thread. */
    static void start(Context context, ClipHooks.Sources sources, boolean selection) {
        Context app = context.getApplicationContext();
        boolean ja = PasteUi.japanese(app);
        if (busy() || PasteUi.busy()) {
            toast(app, ja ? "処理中です" : "Busy, try again when the current paste finishes");
            return;
        }
        Activity host = ForegroundActivity.current();
        if (host == null) host = activity(context);
        if (host == null) {
            toast(app, ja ? "送れませんでした" : "Could not send");
            return;
        }
        WeakReference<Activity> weakHost = new WeakReference<>(host);
        Request request = new Request(++nextToken, selection ? weakHost : null);
        sending = request;
        Clipboard.notifyListeners();
        try {
            ClipHooks.work(() -> measureAndChoose(app, sources, request, weakHost, ja));
        } catch (Throwable t) {
            DiagLog.e(AREA, "send-to could not start", t);
            toast(app, ja ? "送れませんでした" : "Could not send");
            done(request, null);
        }
    }

    /** Clip worker (reads only): measures the items and reads the history, then shows the choices on the main thread. */
    private static void measureAndChoose(Context app, ClipHooks.Sources sources, Request request,
                                         WeakReference<Activity> weakHost, boolean ja) {
            try {
                ClipHooks.Measured found = ClipHooks.measure(app, sources);
                if (found.items.isEmpty()) {
                    int skipped = Math.max(1, found.skipped);
                    MAIN.post(() -> {
                        toast(app, ja ? "送れるものがありません（" + skipped + " 件をスキップ）"
                                : "Nothing to send (" + skipped + " skipped)");
                        done(request, null);
                    });
                    return;
                }
                request.state = new Clipboard.State(Clipboard.Mode.CUT, found.items, -request.token);
                List<String> roots = new ArrayList<>();
                for (File root : LocalFolders.roots(app)) roots.add(root.getPath());
                List<Destination> folders = new ArrayList<>();
                List<String> labels = new ArrayList<>();
                java.util.Set<String> seen = new java.util.HashSet<>();
                for (Destination folder : DestinationHistory.existing()) {
                    if (folder.remote()) {
                        folders.add(folder);
                        labels.add(folder.name(ja));
                        continue;
                    }
                    File canonical = canonical(folder.folder());
                    // "/sdcard/X" and "/storage/emulated/0/X" are one folder: show it once.
                    if (!seen.add(canonical.getPath().toLowerCase(java.util.Locale.ROOT))) continue;
                    folders.add(Destination.of(canonical));
                    labels.add(SendLabels.row(canonical.getPath(), roots, ja));
                }
                int skipped = found.skipped;
                MAIN.post(() -> {
                    try {
                        if (skipped > 0) toast(app, ja ? skipped + " 件をスキップしました" : skipped + " skipped");
                        choose(app, request, weakHost, folders, labels, ja);
                    } catch (Throwable t) {
                        DiagLog.e(AREA, "send-to choices failed", t);
                        toast(app, ja ? "送れませんでした" : "Could not send");
                        done(request, null);
                    }
                });
            } catch (Throwable t) {
                DiagLog.e(AREA, "send-to failed", t);
                MAIN.post(() -> {
                    toast(app, ja ? "送れませんでした" : "Could not send");
                    done(request, null);
                });
            }
    }

    /** Main thread: the recent folders plus "Choose another folder…", or the picker when there are none. */
    private static void choose(Context app, Request request, WeakReference<Activity> weakHost, List<Destination> folders,
                               List<String> labels, boolean ja) {
        if (sending != request) return;
        Activity host = alive(weakHost.get()) ? weakHost.get() : ForegroundActivity.current();
        if (host == null) {
            done(request, null);
            return;
        }
        if (folders.isEmpty()) {
            openPicker(host, request);
            return;
        }
        CharSequence[] rows = new CharSequence[folders.size() + 1];
        for (int i = 0; i < folders.size(); i++) rows[i] = labels.get(i);
        rows[folders.size()] = SendLabels.other(ja);
        Dialog dialog;
        try {
            dialog = SettingsPages.nativeChoices(host, SendLabels.title(ja), rows, -1, (d, which) -> {
                try {
                    if (request.chosen || sending != request) return;
                    request.chosen = true;
                    d.dismiss();
                    if (which >= 0 && which < folders.size()) send(app, request, folders.get(which));
                    else if (which == folders.size() && alive(host)) openPicker(host, request);
                    else done(request, null);
                } catch (Throwable t) {
                    DiagLog.e(AREA, "send-to choice failed", t);
                    done(request, null);
                }
            });
        } catch (Throwable unavailable) {
            // The settings patch (which provides the native dialog) is off: go straight to the picker.
            DiagLog.i(AREA, "send-to dialog unavailable: " + unavailable);
            openPicker(host, request);
            return;
        }
        // A destroyed Activity (rotation included) removes the window without calling the dismiss listener.
        Runnable onDestroy = () -> {
            if (dialog.isShowing()) dialog.dismiss();
            if (!request.chosen) done(request, null);
        };
        // Cancel, back, rotation and a destroyed Activity all end the request; a chosen row keeps it until the move ends.
        dialog.setOnDismissListener(d -> {
            ForegroundActivity.forget(host, onDestroy);
            if (!request.chosen) done(request, null);
        });
        ForegroundActivity.whenDestroyed(host, onDestroy);
        dialog.show();
    }

    private static void openPicker(Activity host, Request request) {
        try {
            request.waitingForPicker = true;
            Intent intent = new Intent(host, PastePickerActivity.class);
            intent.putExtra(PastePickerActivity.SEND_TOKEN, request.token);
            host.startActivity(intent);
        } catch (Throwable t) {
            DiagLog.e(AREA, "send-to picker failed", t);
            done(request, null);
        }
    }

    static boolean waitingForPicker(long token) {
        return sending != null && sending.token == token && sending.waitingForPicker;
    }

    static void pickerResult(Context context, long token, String path) {
        if (!waitingForPicker(token)) return;
        Request request = sending;
        if (path == null || !path.startsWith("/")) {
            done(request, null);
            return;
        }
        send(context.getApplicationContext(), request, Destination.of(new File(path)));
    }

    static void pickerCancelled(long token) {
        if (waitingForPicker(token)) done(sending, null);
    }

    /** The rules are checked again inside {@link MoveQueue#paste}, which also shows the result or refusal. */
    private static void send(Context app, Request request, Destination folder) {
        request.waitingForPicker = false;
        closeSelection(request);
        try {
            ClipHooks.work(() -> {
                try {
                    MoveQueue.paste(app, request.state, folder, false, new MoveQueue.PasteCallback() {
                        @Override public void onDone(MoveQueue.PasteResult result) { done(request, result); }

                        @Override public void onAccepted() { accepted(request); }
                    });
                } catch (Throwable t) {
                    DiagLog.e(AREA, "send-to paste failed", t);
                    MAIN.post(() -> done(request, null));
                }
            });
        } catch (Throwable t) {
            DiagLog.e(AREA, "send-to could not queue the move", t);
            done(request, null);
        }
    }

    /** A large send now runs in the foreground service: another send may start (the sources stay guarded). */
    private static void accepted(Request request) {
        if (request == null || sending != request) return;
        sending = null;
        Clipboard.notifyListeners();
    }

    private static void done(Request request, MoveQueue.PasteResult result) {
        if (request == null || request.finished) return;
        // A request that is neither running nor accepted earlier was replaced: ignore it as before.
        if (sending != request && result == null) return;
        request.finished = true;
        if (result != null) {
            if (result.moved + result.copied > 0) succeeded++;
            else if (result.refused != null) refused++;
            else failed++;
        }
        if (sending == request) sending = null;
        Clipboard.notifyListeners();
    }

    /** One line for the diagnostics page. */
    static String summary(boolean ja) {
        String text = ja ? "成功 " + succeeded + "、失敗 " + failed + "、断り " + refused
                : succeeded + " sent, " + failed + " failed, " + refused + " refused";
        if (sending != null) text += ja ? "（処理中）" : " (running)";
        return text;
    }

    /**
     * Like the app's own "Move to", a send from a selection mode ends that mode once the folder is chosen (otherwise
     * the moved items stay selected). It presses the mode's own close button, so the app clears its selection itself.
     */
    private static void closeSelection(Request request) {
        try {
            Activity host = request.selectionHost == null ? null : request.selectionHost.get();
            if (!alive(host)) return;
            // After the picker the result can arrive before the browser is visible again: press once it is back.
            if (ForegroundActivity.current() == host) pressClose(host);
            else ForegroundActivity.whenResumed(host, () -> pressClose(host));
        } catch (Throwable t) {
            DiagLog.e(AREA, "send-to selection close failed", t);
        }
    }

    private static void pressClose(Activity host) {
        if (!alive(host)) return;
        int id = host.getResources().getIdentifier("action_mode_close_button", "id", host.getPackageName());
        View close = id == 0 ? null : host.getWindow().getDecorView().findViewById(id);
        if (close != null && close.isShown()) close.performClick();
    }

    private static File canonical(File folder) {
        try {
            return folder.getCanonicalFile();
        } catch (Throwable t) {
            return folder;
        }
    }

    private static boolean alive(Activity activity) {
        return activity != null && !activity.isFinishing() && !activity.isDestroyed();
    }

    private static Activity activity(Context context) {
        while (context instanceof ContextWrapper) {
            if (context instanceof Activity) return alive((Activity) context) ? (Activity) context : null;
            Context base = ((ContextWrapper) context).getBaseContext();
            if (base == context) break;
            context = base;
        }
        return null;
    }

    private static void toast(Context app, String text) {
        try {
            Toast.makeText(app, text, Toast.LENGTH_SHORT).show();
        } catch (Throwable t) {
            DiagLog.e(AREA, "toast failed", t);
        }
    }

    private static final class Request {
        final long token;
        /** Written on the file thread before the dialog is posted; read on the main thread after. */
        volatile Clipboard.State state;
        /** The Activity whose selection mode the send came from, or null when it came from elsewhere. */
        final WeakReference<Activity> selectionHost;
        boolean chosen;
        boolean waitingForPicker;
        /** Main thread: the result was counted (a large send is counted when it ends, after its busy mark went). */
        boolean finished;

        Request(long token, WeakReference<Activity> selectionHost) {
            this.token = token;
            this.selectionHost = selectionHost;
        }
    }
}

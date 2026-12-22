package app.filesplus.extension.media.vlc;

import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.SurfaceView;
import android.view.View;

import app.filesplus.extension.ModSettings;

/**
 * Stands between the video page and its player. It passes everything on to the app's own player until libVLC has to
 * take over, and then to {@link VlcPlayer}. The patch makes this class implement the app's player interface (methods
 * that call the ones below) and fills in the static stubs. Main thread only; nothing here may crash the page.
 */
public final class VlcVideoBridge implements VlcState.Host {
    private static final long MS = 1_000_000L;
    private static final long ATTEMPTS_MS = 10_000;

    private final Handler main = new Handler(Looper.getMainLooper());
    private final SurfaceView view;
    private final Object callback;
    private final String uri;
    private final Object original;

    private VlcPlayer vlc;
    /** Prepared and not released: the page wants a player now. */
    private boolean open;
    private boolean switching;
    /** libVLC could not play what the app's player can, however badly: stay with that one. */
    private boolean gaveUp;
    /** The app's player had not failed: it takes over again when libVLC does. */
    private boolean canGoBack;
    /** Where libVLC last lost a file on the network (ms, -1: nowhere). */
    private long lostAt = -1;
    /** The page has not been told of the app's player's error, because libVLC was to take over. */
    private boolean errorHeld;
    private int openings;
    /** Where the app's player first failed (ns, -1: nowhere), and when it last did. */
    private long failedAt = -1;
    private long failedTime;
    private boolean wantPlay;
    private float volume = 1f;

    public VlcVideoBridge(SurfaceView view, Object callback, String uri, Object original) {
        this.view = view;
        this.callback = callback;
        this.uri = uri;
        this.original = original;
        VlcHooks.register(this);
    }

    SurfaceView view() { return view; }

    Object callback() { return callback; }

    // ---- player interface (called through the generated methods) ----

    public float speed() {
        try { return vlc != null ? vlc.speed() : originalSpeed(original); } catch (Throwable t) { VlcHooks.hookError(t); return 1f; }
    }

    public long positionNanos() {
        try {
            return vlc != null ? vlc.positionMs() * MS : originalPosition(original);
        } catch (Throwable t) { VlcHooks.hookError(t); return 0; }
    }

    public void prepare() {
        open = true;
        openings++;
        errorHeld = false;
        failedAt = -1;
        lostAt = -1;
        wantPlay = false;
        try {
            if (vlc == null && !gaveUp && VlcSwitch.fromStart(ModSettings.mediaEngine()) && !VlcLibrary.unavailable()) {
                canGoBack = true;
                VlcHooks.engine("libVLC (always)");
                vlc = new VlcPlayer(this, view, uri);
            }
            if (vlc != null) {
                vlc.open(0, false, vlc.speed(), volume);
                return;
            }
        } catch (Throwable t) { VlcHooks.hookError(t); vlc = null; }
        originalPrepare(original);
    }

    public void pause() {
        wantPlay = false;
        if (vlc == null) originalPause(original);
        else try { vlc.pause(); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void play() {
        wantPlay = true;
        if (vlc == null) originalPlay(original);
        else try { vlc.play(); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void pauseAt(long nanos) {
        wantPlay = false;
        failedAt = -1;
        if (vlc == null) originalPauseAt(original, nanos);
        else try { vlc.pause(); vlc.seekTo(nanos / MS); seekDone(callback); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void playAt(long nanos) {
        wantPlay = true;
        failedAt = -1;
        if (vlc == null) originalPlayAt(original, nanos);
        else try { vlc.seekTo(nanos / MS); vlc.play(); seekDone(callback); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void seek(long nanos) {
        failedAt = -1;
        if (vlc == null) originalSeek(original, nanos);
        else try { vlc.seekTo(nanos / MS); seekDone(callback); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void setSpeed(float speed) {
        if (vlc == null) originalSetSpeed(original, speed);
        else try { vlc.setSpeed(speed); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void setVolume(float volume) {
        this.volume = volume;
        if (vlc == null) originalSetVolume(original, volume);
        else try { vlc.setVolume(volume); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    public void release() {
        open = false;
        switching = false;
        try { if (vlc != null) vlc.release(); } catch (Throwable t) { VlcHooks.hookError(t); }
        originalRelease(original);
    }

    // ---- switching ----

    void onOriginalSize(int width, int height) {
        if (!mayTakeOver() || !VlcSwitch.onSize(ModSettings.mediaEngine(), width, height)) return;
        canGoBack = true;
        takeOverWhenLoaded(width + "x" + height);
    }

    /** The app's player tries again up to five times, each time a second further on: remember where it began. */
    void onAttemptFailed(int code) {
        if (vlc != null || !open || !VlcSwitch.onError(ModSettings.mediaEngine(), code)) return;
        long now = SystemClock.elapsedRealtime();
        if (failedAt < 0 || now - failedTime > ATTEMPTS_MS) failedAt = originalPosition(original);
        failedTime = now;
    }

    boolean onOriginalError(int code) {
        if (vlc != null || !VlcSwitch.onError(ModSettings.mediaEngine(), code)) return false;
        if (!switching && (!mayTakeOver() || VlcLibrary.unavailable())) return false;
        errorHeld = true;
        canGoBack = false;
        if (!switching) takeOverWhenLoaded("error " + code);
        return true;
    }

    private boolean mayTakeOver() { return vlc == null && open && !switching && !gaveUp; }

    /** Loading libVLC takes a moment: the app's player goes on until it is there. */
    private void takeOverWhenLoaded(String reason) {
        switching = true;
        int opening = openings;
        VlcLibrary.LOADER.execute(() -> {
            boolean available = VlcLibrary.available();
            main.post(() -> {
                if (!switching || !open || opening != openings) return;
                switching = false;
                if (available) takeOver(reason);
                else if (errorHeld) onError(null);
            });
        });
    }

    private void takeOver(String reason) {
        try {
            boolean attempts = failedAt >= 0 && SystemClock.elapsedRealtime() - failedTime <= ATTEMPTS_MS;
            long at = (attempts ? failedAt : originalPosition(original)) / MS;
            float speed = originalSpeed(original);
            originalRelease(original);
            freshSurface();
            VlcHooks.engine("libVLC (" + reason + ") at " + at + " ms");
            vlc = new VlcPlayer(this, view, uri);
            vlc.open(at, wantPlay, speed, volume);
        } catch (Throwable t) {
            VlcHooks.hookError(t);
            onError(t);
        }
    }

    /**
     * On the Surface the app's player has used, libVLC's drawing fails with EGL_BAD_SURFACE after some seconds and the
     * picture stands still while the time runs on; on a new one it does not. Hiding the view drops the old Surface.
     */
    private void freshSurface() {
        if (view.getVisibility() != View.VISIBLE) return;
        view.setVisibility(View.INVISIBLE);
        view.setVisibility(View.VISIBLE);
    }

    // ---- VlcState.Host ----

    @Override public void onReady(long durationMs, int width, int height) {
        try { ready(view, callback, durationMs * MS, width, height); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    @Override public void onState(int state) {
        try { state(callback, state); } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    @Override public void onError(Throwable error) {
        try {
            if (canGoBack && open && !gaveUp) {
                long at = vlc == null ? 0 : vlc.positionMs() * MS;
                // A lost connection says nothing about libVLC: it may take over again once the file can be read.
                gaveUp = vlc == null || !vlc.lostFile() || !VlcSwitch.worthRetry(at / MS, lostAt);
                lostAt = at / MS;
                float speed = vlc == null ? 1f : vlc.speed();
                vlc = null;
                freshSurface();
                VlcHooks.engine("original player again (libVLC failed)");
                originalPrepare(original);
                originalSetSpeed(original, speed);
                originalSetVolume(original, volume);
                if (wantPlay) originalPlayAt(original, at);
                else originalPauseAt(original, at);
                return;
            }
            error(callback);
        } catch (Throwable t) { VlcHooks.hookError(t); }
    }

    // ---- stubs the patch replaces ----

    static void ready(Object view, Object callback, long durationNanos, int width, int height) {}
    static void state(Object callback, int state) {}
    static void error(Object callback) {}
    static void seekDone(Object callback) {}

    static float originalSpeed(Object player) { return 1f; }
    static long originalPosition(Object player) { return 0; }
    static void originalPrepare(Object player) {}
    static void originalPause(Object player) {}
    static void originalPlay(Object player) {}
    static void originalPauseAt(Object player, long nanos) {}
    static void originalPlayAt(Object player, long nanos) {}
    static void originalSeek(Object player, long nanos) {}
    static void originalSetSpeed(Object player, float speed) {}
    static void originalSetVolume(Object player, float volume) {}
    static void originalRelease(Object player) {}
}

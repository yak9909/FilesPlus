package app.filesplus.extension.media.gif;

import android.app.Activity;
import android.content.Context;
import android.content.ContextWrapper;
import android.view.SurfaceView;
import android.view.WindowManager;

/**
 * The video page's player for a GIF. The patch makes this class implement the app's player interface (thin
 * methods that call the ones below) and fills in the static stubs that talk to the page's callback object.
 * Every method here catches everything: a GIF problem must never crash the page.
 */
public final class GifVideoBridge implements GifPlayerState.Host {
    private final GifPlayer player;
    private final SurfaceView view;
    private final Object callback;

    public GifVideoBridge(SurfaceView view, Object callback, String uri) {
        this.view = view;
        this.callback = callback;
        this.player = new GifPlayer(this, view, uri);
        GifSeek.registerPage(this, uri);
    }

    /** Double-tap skip (called from the page's quick-seek callbacks): shortened to what is left of a short GIF. */
    public long skipNanos(long requestedNanos, boolean forward) {
        try {
            return GifSeek.clamp(player.durationMs(), player.positionMs(), requestedNanos, forward);
        } catch (Throwable t) {
            GifHooks.hookError(t);
            return requestedNanos;
        }
    }

    // ---- player interface (called through the generated methods, main thread) ----

    public float speed() {
        try { return player.speed(); } catch (Throwable t) { GifHooks.hookError(t); return 1f; }
    }

    public long positionNanos() {
        try { return player.positionMs() * 1_000_000L; } catch (Throwable t) { GifHooks.hookError(t); return 0; }
    }

    public void prepare() {
        try { player.prepare(); } catch (Throwable t) { GifHooks.hookError(t); onError(t); }
    }

    public void pause() {
        try { player.pause(); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void pauseAt(long nanos) {
        try {
            player.pause();
            player.seekTo(nanos / 1_000_000L);
            seekDone(callback);
        } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void playAt(long nanos) {
        try {
            player.seekTo(nanos / 1_000_000L);
            player.play();
            seekDone(callback);
        } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void release() {
        try { player.release(); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void play() {
        try { player.play(); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void seek(long nanos) {
        try {
            player.seekTo(nanos / 1_000_000L);
            seekDone(callback);
        } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void setSpeed(float speed) {
        try { player.setSpeed(speed); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    public void setVolume(float volume) {
        // GIFs are silent.
    }

    // ---- GifPlayerState.Host (main thread) ----

    @Override public void onReady(long durationMs, int width, int height) {
        try { ready(view, callback, durationMs * 1_000_000L, width, height); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    @Override public void onState(int state) {
        try { state(callback, state); } catch (Throwable t) { GifHooks.hookError(t); }
        // The page keeps the screen on while a video plays; a GIF loops forever, so let the screen time out.
        try { allowScreenOff(); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    private void allowScreenOff() {
        Context context = view.getContext();
        while (context instanceof ContextWrapper && !(context instanceof Activity)) {
            context = ((ContextWrapper) context).getBaseContext();
        }
        if (context instanceof Activity) {
            ((Activity) context).getWindow().clearFlags(WindowManager.LayoutParams.FLAG_KEEP_SCREEN_ON);
        }
    }

    @Override public void onError(Throwable error) {
        try { error(callback); } catch (Throwable t) { GifHooks.hookError(t); }
    }

    // ---- stubs the patch replaces (they call the page's callback object and the native video view) ----

    /** Video view size, then the page's "duration known" callback. */
    static void ready(Object view, Object callback, long durationNanos, int width, int height) {}

    /** The page's state callback (2 playing, 3 paused). */
    static void state(Object callback, int state) {}

    /** The page's playback-error callback (shows the app's own unsupported-media message). */
    static void error(Object callback) {}

    /** The page's "position changed by a seek" callback. */
    static void seekDone(Object callback) {}
}

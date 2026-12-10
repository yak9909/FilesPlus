package app.filesplus.extension.media.gif;

import java.util.concurrent.Executor;

/**
 * The callbacks a GIF player sends to the video page: ready once, then state changes (2 playing, 3 paused), or
 * one error. Callbacks of an older generation (after {@link #release()} or a new {@link #begin()}) are dropped.
 * Control methods run on the main thread; {@code prepared}/{@code failed} may come from any thread and are
 * delivered through {@code main}.
 */
public final class GifPlayerState {
    /** What the page needs; implemented by the generated bridge. */
    public interface Host {
        void onReady(long durationMs, int width, int height);
        void onState(int state);
        void onError(Throwable t);
    }

    public static final int PLAYING = 2;
    public static final int PAUSED = 3;

    private final Executor main;
    private final Host host;
    private volatile int generation;
    private boolean ready;
    private boolean failed;
    private boolean wantPlay;
    private int reported;

    public GifPlayerState(Executor main, Host host) {
        this.main = main;
        this.host = host;
    }

    /** Starts a new preparation, paused like a new player; returns its generation. */
    public int begin() {
        ready = false;
        failed = false;
        wantPlay = false;
        reported = 0;
        return ++generation;
    }

    public void release() {
        generation++;
        ready = false;
    }

    public boolean wantsPlay() { return wantPlay; }

    public boolean ready() { return ready; }

    public void prepared(int gen, long durationMs, int width, int height) {
        main.execute(() -> {
            if (gen != generation || ready || failed) return;
            ready = true;
            host.onReady(durationMs, width, height);
            report();
        });
    }

    public void failed(int gen, Throwable t) {
        main.execute(() -> {
            if (gen != generation || failed) return;
            failed = true;
            host.onError(t);
        });
    }

    public void play() {
        wantPlay = true;
        report();
    }

    public void pause() {
        wantPlay = false;
        report();
    }

    private void report() {
        if (!ready || failed) return;
        int state = wantPlay ? PLAYING : PAUSED;
        if (state == reported) return;
        reported = state;
        host.onState(state);
    }
}

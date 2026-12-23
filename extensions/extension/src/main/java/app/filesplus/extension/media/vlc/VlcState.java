package app.filesplus.extension.media.vlc;

import java.util.function.LongSupplier;

/**
 * What a libVLC player tells the video page, and the position it shows between libVLC's sparse time events.
 * No Android classes; everything runs on the main thread.
 */
final class VlcState {
    /** Implemented by the page's bridge; the numbers are the page's own. */
    interface Host {
        void onReady(long durationMs, int width, int height);
        void onState(int state);
        void onError(Throwable t);
    }

    static final int PLAYING = 2;
    static final int PAUSED = 3;
    static final int ENDED = 4;

    /** libVLC reports the time a few times a second: do not run ahead of it for longer than this. */
    static final long MAX_GUESS_MS = 1_000;
    /** A seek has landed when the reported time is this close to its target. */
    private static final long SEEK_NEAR_MS = 1_500;
    static final long SEEK_PATIENCE_MS = 5_000;
    /** Playing for this long without a length: the file has none. */
    private static final long LENGTH_PATIENCE_MS = 500;
    /** An end this far before the length is not the end of the video. */
    private static final long CUT_MS = 5_000;

    private final Host host;
    private final LongSupplier clock;

    private boolean wantPlay;
    private boolean running;
    private boolean filling;
    private boolean ended;
    private boolean failed;
    private boolean ready;
    private int reported;
    private int width, height;
    private long duration;
    private float speed = 1f;
    private long time;
    private long timeAt;
    private long target = -1;
    private long targetAt;

    VlcState(Host host, LongSupplier clock) {
        this.host = host;
        this.clock = clock;
    }

    /** A new opening of the file, at a position. The length and size known from an earlier one are kept. */
    void begin(long startMs, boolean play, float speed) {
        wantPlay = play;
        this.speed = speed;
        running = false;
        filling = false;
        ended = false;
        if (failed) ready = false; // the page has turned its controls off
        failed = false;
        reported = 0;
        aim(startMs);
    }

    /** True when the file has to be opened again, at {@link #resumeMs()}: libVLC is done with an ended one. */
    boolean wantPlay(boolean play) {
        wantPlay = play;
        if (ended) {
            if (play) aim(0);
            return play;
        }
        report();
        return false;
    }

    /** See {@link #wantPlay}. */
    boolean seek(long ms) {
        aim(ms);
        return ended;
    }

    void speed(float speed) {
        time = positionMs();
        timeAt = clock.getAsLong();
        this.speed = speed;
    }

    float speed() { return speed; }

    boolean wantsPlay() { return wantPlay; }

    long durationMs() { return duration; }

    /** A seek was asked for and libVLC has not reached it yet. */
    boolean seeking() { return target >= 0; }

    long resumeMs() { return target >= 0 ? target : positionMs(); }

    long positionMs() {
        if (target >= 0) return target;
        long ms = time;
        if (running && wantPlay && !filling && !ended) {
            ms += (long) (Math.min(MAX_GUESS_MS, clock.getAsLong() - timeAt) * speed);
        }
        return limit(ms);
    }

    // ---- events ----

    void length(long ms) {
        if (ms > 0) duration = ms;
        announce(false);
    }

    void size(int width, int height) {
        this.width = width;
        this.height = height;
        announce(false);
    }

    void time(long ms) {
        if (ended) return;
        long now = clock.getAsLong();
        if (target >= 0 && Math.abs(ms - target) > SEEK_NEAR_MS && now - targetAt <= SEEK_PATIENCE_MS) return;
        target = -1;
        time = ms;
        timeAt = now;
        if (!ready && duration <= 0 && ms >= LENGTH_PATIENCE_MS) announce(true);
    }

    void playing() {
        running = true;
        timeAt = clock.getAsLong();
        report();
    }

    void paused() {
        time = positionMs();
        timeAt = clock.getAsLong();
        running = true;
        report();
    }

    void buffering(float percent) {
        filling = percent < 100f;
        if (running) report();
    }

    void ended() {
        if (failed) return;
        ended = true;
        target = -1;
        if (duration > 0) time = duration;
        report(ENDED);
    }

    /** libVLC takes a file it can no longer read for one that has ended: ask before {@link #ended()}. */
    boolean cutShort() { return duration > 0 && resumeMs() < duration - CUT_MS; }

    void failed(Throwable t) {
        if (failed) return;
        failed = true;
        host.onError(t);
    }

    // ----

    private void aim(long ms) {
        target = limit(ms);
        targetAt = clock.getAsLong();
    }

    private long limit(long ms) {
        return Math.max(0, duration > 0 ? Math.min(ms, duration) : ms);
    }

    private void announce(boolean withoutLength) {
        if (ready || duration <= 0 && !withoutLength || width <= 0 || height <= 0) return;
        ready = true;
        host.onReady(duration, width, height);
    }

    /**
     * Like the app's player, says nothing while it is still loading: the page keeps the state it had, by which it
     * knows after coming back whether the video was paused.
     */
    private void report() {
        if (ended || !running) return;
        if (!wantPlay) report(PAUSED);
        else if (!filling) report(PLAYING);
    }

    private void report(int state) {
        if (failed || state == reported) return;
        reported = state;
        host.onState(state);
    }
}

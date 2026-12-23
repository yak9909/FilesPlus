package app.filesplus.extension.media.gif;

/**
 * Playback clock for a looping GIF: a monotonic anchor rebased on every play, pause, seek and speed change, so
 * frame timing never accumulates drift. Times in ms; {@code now} is any monotonic ms clock. Not thread-safe.
 */
public final class GifClock {
    private long duration;
    private boolean playing;
    private float speed = 1f;
    private long anchorPos;
    private long anchorNow;

    /**
     * A seek made while the duration was unknown is kept and clamped here; a play started before then runs from
     * {@code now}, as a player starts when it is ready.
     */
    public void setDuration(long durationMs, long now) {
        boolean wasUnknown = duration <= 0;
        duration = Math.max(0, durationMs);
        if (duration > 0) {
            anchorPos = Math.min(anchorPos, duration - 1);
            if (wasUnknown) anchorNow = now;
        }
    }

    public long durationMs() { return duration; }

    /** Back to a fresh player: paused at 0, 1x, duration unknown. */
    public void reset() {
        duration = 0;
        playing = false;
        speed = 1f;
        anchorPos = 0;
        anchorNow = 0;
    }

    public boolean playing() { return playing; }

    public float speed() { return speed; }

    /** Position within the loop, in [0, duration); while the duration is unknown, the last seek. */
    public long positionMs(long now) {
        if (duration <= 0) return anchorPos;
        long t = playing ? anchorPos + (long) Math.floor((now - anchorNow) * (double) speed) : anchorPos;
        return ((t % duration) + duration) % duration;
    }

    private void rebase(long now) {
        anchorPos = positionMs(now);
        anchorNow = now;
    }

    public void play(long now) {
        rebase(now);
        playing = true;
    }

    public void pause(long now) {
        rebase(now);
        playing = false;
    }

    public void seek(long positionMs, long now) {
        anchorPos = duration > 0 ? Math.max(0, Math.min(positionMs, duration - 1)) : Math.max(0, positionMs);
        anchorNow = now;
    }

    /** Ignores non-positive and non-finite speeds. */
    public void setSpeed(float s, long now) {
        if (!(s > 0.001f) || Float.isInfinite(s)) return;
        rebase(now);
        speed = s;
    }

    /** Wall-clock ms until the loop position reaches {@code targetMs}; {@link Long#MAX_VALUE} while paused. */
    public long wallUntil(long targetMs, long now) {
        if (!playing) return Long.MAX_VALUE;
        long delta = targetMs - positionMs(now);
        if (delta <= 0) return 0;
        return (long) Math.ceil(delta / (double) speed);
    }
}

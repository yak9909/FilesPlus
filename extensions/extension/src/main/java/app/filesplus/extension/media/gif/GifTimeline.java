package app.filesplus.extension.media.gif;

/** Frame start times of a looping GIF. Times wrap modulo the total duration. */
public final class GifTimeline {
    private final long[] starts;
    private final long duration;

    public GifTimeline(int[] delaysMs) {
        starts = new long[delaysMs.length];
        long t = 0;
        for (int i = 0; i < delaysMs.length; i++) {
            starts[i] = t;
            t += Math.max(0, delaysMs[i]);
        }
        duration = t;
    }

    public long durationMs() { return duration; }

    public int frameCount() { return starts.length; }

    public long startOf(int frame) { return starts[frame]; }

    public int frameAt(long timeMs) {
        if (duration <= 0 || starts.length == 0) return 0;
        long t = ((timeMs % duration) + duration) % duration;
        int lo = 0, hi = starts.length - 1;
        while (lo < hi) {
            int mid = (lo + hi + 1) >>> 1;
            if (starts[mid] <= t) lo = mid; else hi = mid - 1;
        }
        return lo;
    }
}

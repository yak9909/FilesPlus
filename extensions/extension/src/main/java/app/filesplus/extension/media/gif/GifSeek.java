package app.filesplus.extension.media.gif;

import java.util.ArrayList;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Seeking helpers of GIF pages that need no Android classes: the short-GIF double-tap clamp, the overlay label
 * of a clamped tap, and the registry of live GIF pages (by URI) for the seek bar's frame thumbnails.
 */
public final class GifSeek {
    private GifSeek() {}

    private static final long MS = 1_000_000L;
    private static final long S = 1_000_000_000L;

    /**
     * A forward tap lands this far before the end: the app re-reads the position before it checks
     * {@code duration > target}, and a playing GIF may have moved a few ms by then (more at 2x).
     */
    public static final long END_MARGIN_MS = 20;
    /** A label is taken by the overlay in the same tap; an older one is stale. */
    private static final long LABEL_TTL_NANOS = 200 * MS;

    private static long labelSeconds;
    private static long labelAt;

    /**
     * The double-tap skip (nanoseconds) for a GIF at {@code positionMs} of {@code durationMs}. The app ignores a
     * tap whose target crosses either end; when the skip is longer than what is left, return what is left (forward:
     * up to {@link #END_MARGIN_MS} before the end; rewind: up to 1 ns after the start) and keep the applied amount
     * for the overlay label. Otherwise, or with nothing left, the skip is unchanged (the app then decides).
     */
    public static synchronized long clamp(long durationMs, long positionMs, long skipNanos, boolean forward) {
        labelSeconds = 0;
        if (skipNanos <= 0 || durationMs <= 0 || positionMs < 0) return skipNanos;
        long position = positionMs * MS;
        long room = forward ? (durationMs - END_MARGIN_MS) * MS - position : position - 1;
        if (room <= 0 || skipNanos <= room) return skipNanos;
        labelSeconds = labelSeconds(room);
        labelAt = System.nanoTime();
        return room;
    }

    /** Whole seconds for the overlay ("%d seconds"): rounded, at least 1. */
    static long labelSeconds(long nanos) {
        return Math.max(1, (nanos + S / 2) / S);
    }

    /** The label of the tap just clamped, once; 0 when there is none (the configured amount is shown). */
    public static synchronized long takeLabelSeconds() {
        long seconds = labelSeconds;
        labelSeconds = 0;
        if (seconds <= 0 || System.nanoTime() - labelAt > LABEL_TTL_NANOS) return 0;
        return seconds;
    }

    static synchronized void expireLabelForTest() {
        labelAt = System.nanoTime() - LABEL_TTL_NANOS - 1;
    }

    // ---- live GIF pages, by the URI string the page parses ----

    private static final Map<Object, String> pages = new WeakHashMap<>();

    public static void registerPage(Object page, String uri) {
        if (page == null || uri == null) return;
        synchronized (pages) {
            pages.put(page, uri);
        }
    }

    static void unregisterPageForTest(Object page) {
        synchronized (pages) {
            pages.remove(page);
        }
    }

    /** True when {@code uri} (any object; its string is compared) is shown by a live GIF page. Never throws. */
    public static boolean isGifUri(Object uri) {
        try {
            if (uri == null) return false;
            String s = uri.toString();
            synchronized (pages) {
                for (String page : new ArrayList<>(pages.values())) {
                    if (s.equals(page)) return true;
                }
            }
            return false;
        } catch (Throwable t) {
            return false;
        }
    }
}

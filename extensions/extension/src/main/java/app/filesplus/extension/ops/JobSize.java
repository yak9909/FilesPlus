package app.filesplus.extension.ops;

/**
 * Size rules of a paste (DESIGN §10.8): above 50 entries or 100 MB a paste runs in the foreground service; with the
 * service the limit is the folder-walk cap, without it the old 50 / 100 MB limits stay. Plain Java.
 */
public final class JobSize {
    public static final int SMALL_ITEMS = 50;
    public static final long SMALL_BYTES = 100L * 1024 * 1024;
    /** Same cap as a permanent delete (§10.6) and the folder walk. */
    public static final int ENGINE_MAX_ENTRIES = 100_000;
    /** Free space kept on top of the paste, like {@link VerifiedCopy}'s headroom. */
    public static final long HEADROOM = 64L * 1024 * 1024;

    private JobSize() {}

    /** Needs the foreground service. Folders count their contents. */
    public static boolean large(long entries, long bytes) {
        return entries > SMALL_ITEMS || bytes > SMALL_BYTES;
    }

    public static int maxEntries(boolean serviceAvailable) {
        return serviceAvailable ? ENGINE_MAX_ENTRIES : SMALL_ITEMS;
    }

    public static long maxBytes(boolean serviceAvailable) {
        return serviceAvailable ? Long.MAX_VALUE : SMALL_BYTES;
    }

    /** Bytes still missing so that {@code total} plus {@link #HEADROOM} fits into {@code free}; 0 when it fits. */
    public static long missingBytes(long free, long total) {
        long need = total > Long.MAX_VALUE - HEADROOM ? Long.MAX_VALUE : total + HEADROOM;
        return need > free ? need - Math.max(0, free) : 0;
    }
}

package app.filesplus.extension.smb;

import java.util.HashMap;
import java.util.Map;

/**
 * Which files could not be read last time, by document id. A player that takes a failed read for the end of the file
 * can be told apart from one that has really reached it. No Android types here; any thread.
 */
public final class SmbReadFailures {
    /** Where the first failed read began. Only files with a failure are in here. */
    private static final Map<String, Long> FAILED = new HashMap<>();

    private SmbReadFailures() {}

    /** A player opens the file: what happened before does not count. */
    public static synchronized void forget(String documentId) {
        FAILED.remove(documentId);
    }

    /** True while a read of the file has failed and that place was not read since. */
    public static synchronized boolean pending(String documentId) {
        return FAILED.containsKey(documentId);
    }

    static synchronized void failed(String documentId, long offset) {
        FAILED.putIfAbsent(documentId, offset);
    }

    static synchronized void read(String documentId, long offset, int count) {
        Long at = FAILED.get(documentId);
        if (at != null && offset <= at && at < offset + count) FAILED.remove(documentId);
    }
}

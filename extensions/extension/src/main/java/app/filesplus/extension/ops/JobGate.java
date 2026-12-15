package app.filesplus.extension.ops;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * Ignores the same job submitted again within {@link #WINDOW_MS} (DESIGN §10.8, double runs (3)): the same kind, the
 * same set of sources and the same destination, compared without case. Plain Java.
 */
public final class JobGate {
    public static final long WINDOW_MS = 10_000;
    private final Map<String, Long> recent = new LinkedHashMap<>();

    /** True when the job may run; false when the same job was admitted less than {@link #WINDOW_MS} ago. */
    public synchronized boolean admit(String kind, Collection<String> sources, String destination, long nowMs) {
        for (Iterator<Long> it = recent.values().iterator(); it.hasNext(); ) {
            if (nowMs - it.next() > WINDOW_MS) it.remove();
        }
        String key = key(kind, sources, destination);
        if (recent.containsKey(key)) return false;
        recent.put(key, nowMs);
        return true;
    }

    /** Drops an admitted job that was refused or cancelled, so the user can retry it at once. */
    public synchronized void forget(String kind, Collection<String> sources, String destination) {
        recent.remove(key(kind, sources, destination));
    }

    private static String key(String kind, Collection<String> sources, String destination) {
        List<String> sorted = new ArrayList<>();
        for (String source : sources) sorted.add(lower(source));
        Collections.sort(sorted);
        return kind + '\0' + lower(destination) + '\0' + String.join("\0", sorted);
    }

    private static String lower(String value) {
        return value == null ? "" : value.toLowerCase(Locale.ROOT);
    }
}

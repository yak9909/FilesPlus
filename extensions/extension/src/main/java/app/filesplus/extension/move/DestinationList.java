package app.filesplus.extension.move;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.function.Predicate;

/**
 * The list behind {@link DestinationHistory}: absolute folder paths of the device and
 * {@code smb://} folders of saved connections, newest first. Plain Java, so it is tested on
 * the JVM. Paths of the device compare without case (shared storage and SD cards do not tell
 * case apart); a server may tell case apart, so its folders compare exactly.
 */
final class DestinationList {
    /** How many folders are stored. */
    static final int MAX_STORED = 20;
    /** How many existing folders the send-to dialog shows. */
    static final int MAX_SHOWN = 5;
    private static final String SERVER = "smb://";

    private DestinationList() {}

    /** Newline-separated paths; blank lines, other lines and duplicates are dropped. */
    static List<String> decode(String raw) {
        if (raw == null || raw.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        Set<String> seen = new HashSet<>();
        for (String line : raw.split("\n")) {
            String path = line.startsWith(SERVER) ? line : line.trim(); // A server folder's name may end in a space.
            if (!valid(path) || !seen.add(key(path))) continue;
            out.add(path);
            if (out.size() == MAX_STORED) break;
        }
        return out;
    }

    static String encode(List<String> list) {
        return String.join("\n", list);
    }

    /** A new list with {@code path} first (an equal path moves to the front), cut to {@link #MAX_STORED}. */
    static List<String> push(List<String> list, String path) {
        List<String> out = new ArrayList<>();
        if (valid(path)) out.add(path);
        for (String old : list) {
            if (out.size() == MAX_STORED) break;
            if (path == null || !key(old).equals(key(path))) out.add(old);
        }
        return out;
    }

    /**
     * The list to use when nothing was stored in the list form yet: the old "last pasted folder", else the first line
     * of the even older recent list when it is a local path. A non-empty list is returned as it is.
     */
    static List<String> migrate(List<String> list, String last, String oldRecent) {
        if (!list.isEmpty()) return list;
        if (last != null && last.startsWith("/")) return Collections.singletonList(last);
        if (oldRecent == null) return Collections.emptyList();
        int end = oldRecent.indexOf('\n');
        String first = (end < 0 ? oldRecent : oldRecent.substring(0, end)).trim();
        return first.startsWith("/") ? Collections.singletonList(first) : Collections.emptyList();
    }

    /** The first {@link #MAX_SHOWN} paths that pass {@code exists}, in order. */
    static List<String> visible(List<String> list, Predicate<String> exists) {
        List<String> out = new ArrayList<>();
        for (String path : list) {
            if (out.size() == MAX_SHOWN) break;
            if (exists.test(path)) out.add(path);
        }
        return out;
    }

    private static boolean valid(String path) {
        return path != null && (path.startsWith("/") || path.startsWith(SERVER));
    }

    private static String key(String path) {
        return path.startsWith(SERVER) ? path : path.toLowerCase(Locale.ROOT);
    }
}

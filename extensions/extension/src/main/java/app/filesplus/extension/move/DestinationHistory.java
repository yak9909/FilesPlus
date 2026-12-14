package app.filesplus.extension.move;

import android.content.SharedPreferences;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModSettings;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Folders that something was pasted or sent into, newest first (DESIGN §5.13). The first one is the "last pasted
 * folder" of the "All" tab. {@code move.last} is still written for older builds; the old {@code move.pinned} /
 * {@code move.recent} values stay untouched and only seed the list once.
 */
public final class DestinationHistory {
    private static final String AREA = "move";
    private static final String KEY_HISTORY = "move.history";
    private static final String KEY_LAST = "move.last";
    /** Old newline-separated history; its first line is the folder used last. */
    private static final String KEY_OLD_RECENT = "move.recent";

    private DestinationHistory() {}

    /** Call when at least one item reached the folder. */
    public static synchronized void record(File folder) {
        try {
            SharedPreferences prefs = ModSettings.prefs();
            if (folder == null || prefs == null) return; // Before ModKit.init there is nothing to store into.
            List<String> list = DestinationList.push(stored(prefs), folder.getPath());
            prefs.edit().putString(KEY_HISTORY, DestinationList.encode(list)).putString(KEY_LAST, folder.getPath()).apply();
        } catch (Throwable t) {
            DiagLog.e(AREA, "record failed", t);
        }
    }

    /** The stored folders, newest first (they may no longer exist: check before use). */
    public static synchronized List<File> recent() {
        try {
            SharedPreferences prefs = ModSettings.prefs();
            if (prefs == null) return Collections.emptyList();
            List<File> out = new ArrayList<>();
            for (String path : stored(prefs)) out.add(new File(path));
            return out;
        } catch (Throwable t) {
            DiagLog.e(AREA, "recent failed", t);
            return Collections.emptyList();
        }
    }

    /** Up to {@link DestinationList#MAX_SHOWN} stored folders that are directories now. Off the UI thread. */
    public static List<File> existing() {
        List<String> paths = new ArrayList<>();
        for (File folder : recent()) paths.add(folder.getPath());
        List<File> out = new ArrayList<>();
        for (String path : DestinationList.visible(paths, path -> new File(path).isDirectory())) out.add(new File(path));
        return out;
    }

    /** The last pasted folder (it may no longer exist: check before use), or null when there is none. */
    public static File last() {
        List<File> list = recent();
        return list.isEmpty() ? null : list.get(0);
    }

    public static int size() {
        return recent().size();
    }

    /** Forgets every folder, including the "last pasted folder". */
    public static synchronized void clear() {
        try {
            SharedPreferences prefs = ModSettings.prefs();
            if (prefs == null) return;
            // An empty string, not a removal: removal would let the old values seed the list again.
            prefs.edit().putString(KEY_HISTORY, "").remove(KEY_LAST).apply();
        } catch (Throwable t) {
            DiagLog.e(AREA, "clear failed", t);
        }
    }

    /** The stored values exactly as written ({@code move.last}, {@code move.history}). For the self test. */
    public static synchronized String[] rawState() {
        SharedPreferences prefs = ModSettings.prefs();
        if (prefs == null) return new String[2];
        return new String[]{prefs.getString(KEY_LAST, null), prefs.getString(KEY_HISTORY, null)};
    }

    /** Puts values from {@link #rawState} back (null removes one). For the self test. */
    public static synchronized void restoreRawState(String[] raw) {
        SharedPreferences prefs = ModSettings.prefs();
        if (prefs == null || raw == null || raw.length != 2) return;
        SharedPreferences.Editor editor = prefs.edit();
        if (raw[0] == null) editor.remove(KEY_LAST);
        else editor.putString(KEY_LAST, raw[0]);
        if (raw[1] == null) editor.remove(KEY_HISTORY);
        else editor.putString(KEY_HISTORY, raw[1]);
        editor.commit();
    }

    /** The list, seeded once from the older single-folder values. Caller holds the lock. */
    private static List<String> stored(SharedPreferences prefs) {
        String raw = prefs.getString(KEY_HISTORY, null);
        if (raw != null) return DestinationList.decode(raw);
        List<String> seeded = DestinationList.migrate(Collections.emptyList(), prefs.getString(KEY_LAST, null),
                prefs.getString(KEY_OLD_RECENT, null));
        prefs.edit().putString(KEY_HISTORY, DestinationList.encode(seeded)).apply();
        return seeded;
    }
}

package app.filesplus.extension.clip;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModKit;

import org.json.JSONArray;
import org.json.JSONObject;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;

/**
 * The FilesPlus clipboard (DESIGN 5.12.2): a list of files and folders kept in
 * SharedPreferences {@code filesplus_clipboard} so it survives the process being killed. Contents older than
 * 24 hours are dropped by {@link #get}.
 */
public final class Clipboard {
    private static final String AREA = "clip";
    private static final String DEFAULT_PREFS = "filesplus_clipboard";
    private static final String KEY_MODE = "mode";
    private static final String KEY_CREATED = "createdAt";
    private static final String KEY_ITEMS = "items";
    private static final String KEY_PASTE = "paste";
    private static final String KEY_INTERRUPTED = "interrupted";
    static final long MAX_AGE_MS = 24L * 60 * 60 * 1000;

    private static final Object LOCK = new Object();
    private static final List<Runnable> LISTENERS = new CopyOnWriteArrayList<>();
    private static volatile String prefsName = DEFAULT_PREFS;

    private Clipboard() {}

    public enum Mode { CUT, COPY }

    /** An immutable snapshot of the clipboard. {@code createdAt} is the time of the last change. */
    public static final class State {
        public final Mode mode;
        public final List<ClipItem> items;
        public final long createdAt;

        public State(Mode mode, List<ClipItem> items, long createdAt) {
            this.mode = mode;
            this.items = Collections.unmodifiableList(new ArrayList<>(items));
            this.createdAt = createdAt;
        }

        boolean canAdd(Mode offeredMode) {
            return !isEmpty() && mode == offeredMode;
        }

        public boolean isEmpty() {
            return items.isEmpty();
        }
    }

    private static State empty() {
        return new State(Mode.CUT, Collections.<ClipItem>emptyList(), 0);
    }

    /** The current clipboard; an empty state when nothing is stored, it is unreadable or it is older than 24 hours. */
    public static State get(Context context) {
        boolean expired = false;
        State state;
        synchronized (LOCK) {
            state = read(context);
            if (!state.isEmpty() && System.currentTimeMillis() - state.createdAt > MAX_AGE_MS) {
                DiagLog.i(AREA, "Clipboard dropped: older than 24 hours (" + state.items.size() + " item(s))");
                prefs(context).edit().remove(KEY_MODE).remove(KEY_CREATED).remove(KEY_ITEMS).apply();
                state = empty();
                expired = true;
            }
        }
        if (expired) notifyListeners();
        return state;
    }

    /** Replaces the contents with these items and mode. */
    public static void replace(Context context, Mode mode, List<ClipItem> items) {
        synchronized (LOCK) {
            write(context, mode, unique(items), read(context).createdAt);
        }
        notifyListeners();
    }

    /** Adds items to the current contents (same mode). Equal paths are kept once. */
    static boolean add(Context context, Mode mode, List<ClipItem> items) {
        synchronized (LOCK) {
            State current = read(context);
            if (!current.canAdd(mode) || System.currentTimeMillis() - current.createdAt > MAX_AGE_MS) return false;
            List<ClipItem> merged = new ArrayList<>(current.items);
            merged.addAll(items);
            write(context, mode, unique(merged), current.createdAt);
        }
        notifyListeners();
        return true;
    }

    public static void clear(Context context) {
        synchronized (LOCK) {
            prefs(context).edit().remove(KEY_MODE).remove(KEY_CREATED).remove(KEY_ITEMS).apply();
        }
        notifyListeners();
    }

    /**
     * Called when a paste has finished: if the clipboard still is the snapshot the paste used, it is cleared
     * ({@code remaining} empty) or reduced to {@code remaining}. A cut clipboard that changed meanwhile (an "Add"
     * while the paste ran) only loses the items this paste moved; any other clipboard is left alone.
     */
    public static void finishCut(Context context, State used, List<ClipItem> remaining) {
        boolean changed = false;
        synchronized (LOCK) {
            State current = read(context);
            if (used.mode == Mode.CUT && current.canAdd(Mode.CUT) && current.createdAt == used.createdAt) {
                if (remaining.isEmpty()) {
                    prefs(context).edit().remove(KEY_MODE).remove(KEY_CREATED).remove(KEY_ITEMS).apply();
                } else {
                    write(context, Mode.CUT, remaining, current.createdAt);
                }
                changed = true;
            } else if (used.mode == Mode.CUT && current.canAdd(Mode.CUT) && current.createdAt > used.createdAt) {
                Set<String> moved = new HashSet<>();
                for (ClipItem item : used.items) moved.add(item.path().toLowerCase(Locale.ROOT));
                for (ClipItem item : remaining) moved.remove(item.path().toLowerCase(Locale.ROOT));
                List<ClipItem> kept = new ArrayList<>();
                for (ClipItem item : current.items) {
                    if (!moved.contains(item.path().toLowerCase(Locale.ROOT))) kept.add(item);
                }
                if (kept.size() != current.items.size()) {
                    if (kept.isEmpty()) {
                        prefs(context).edit().remove(KEY_MODE).remove(KEY_CREATED).remove(KEY_ITEMS).apply();
                    } else {
                        write(context, Mode.CUT, kept, current.createdAt);
                    }
                    changed = true;
                }
            }
        }
        if (changed) notifyListeners();
    }

    /** Listeners run on the main thread, once per change. Remove them again when the screen goes away. */
    public static void addListener(Runnable listener) {
        if (listener != null) LISTENERS.add(listener);
    }

    public static void removeListener(Runnable listener) {
        LISTENERS.remove(listener);
    }

    /** Old records lacked reservation identity. Only their exact recorded temporary entries are cleaned. */
    static final class Interrupted {
        final String destination;
        final List<String> reserved;
        final List<String> parts;
        final List<String> partFolders;
        final boolean reported;

        Interrupted(JSONObject record) {
            destination = record.optString("dest");
            reserved = names(record, "reserved");
            parts = names(record, "parts");
            partFolders = names(record, "partFolders");
            reported = record.optBoolean("reported", false);
        }
    }

    /** What is left of the legacy records after a startup cleanup. */
    public static final class Legacy {
        /** Paths still waiting for cleanup or inspection (listed in Diagnostics). */
        public final List<String> remaining;
        /** Paths in records that were not reported to the user before. */
        public final int unreported;

        Legacy(List<String> remaining, int unreported) {
            this.remaining = remaining;
            this.unreported = unreported;
        }
    }

    /**
     * Cleans the legacy records' exact temporary entries. A record is dropped only when nothing of it remains;
     * otherwise it is kept with just the remaining paths (for example on an unmounted SD card) and retried at the
     * next start.
     */
    public static Legacy migrateInterrupted(Context context) {
        List<String> remaining = new ArrayList<>();
        int unreported = 0;
        synchronized (LOCK) {
            SharedPreferences store = prefs(context);
            if (!store.contains(KEY_PASTE) && !store.contains(KEY_INTERRUPTED)) return new Legacy(remaining, 0);
            List<Interrupted> records = new ArrayList<>();
            try {
                JSONObject running = new JSONObject(store.getString(KEY_PASTE, "{}"));
                java.util.Iterator<String> keys = running.keys();
                while (keys.hasNext()) {
                    JSONObject record = running.optJSONObject(keys.next());
                    if (record != null) records.add(new Interrupted(record));
                }
            } catch (Throwable t) {
                DiagLog.e(AREA, "Unreadable legacy running pastes", t);
            }
            try {
                JSONArray interrupted = new JSONArray(store.getString(KEY_INTERRUPTED, "[]"));
                for (int i = 0; i < interrupted.length(); i++) {
                    JSONObject record = interrupted.optJSONObject(i);
                    if (record != null) records.add(new Interrupted(record));
                }
            } catch (Throwable t) {
                DiagLog.e(AREA, "Unreadable legacy interrupted pastes", t);
            }
            JSONArray kept = new JSONArray();
            for (Interrupted record : records) {
                List<String> left = InterruptedPastes.cleanParts(context, record);
                boolean mounted = InterruptedPastes.mounted(context, record.destination);
                List<String> reserved = new ArrayList<>();
                for (String path : record.reserved) {
                    // An unmounted volume cannot show whether the placeholder is still there: keep it.
                    if (!mounted || InterruptedPastes.mightBePlaceholder(path)) reserved.add(path);
                }
                if (left.isEmpty() && reserved.isEmpty()) continue;
                List<String> parts = new ArrayList<>();
                List<String> partFolders = new ArrayList<>();
                for (String path : left) {
                    if (record.parts.contains(path)) parts.add(path);
                    else partFolders.add(path);
                }
                try {
                    kept.put(new JSONObject().put("dest", record.destination).put("reported", true)
                            .put("reserved", new JSONArray(reserved)).put("parts", new JSONArray(parts))
                            .put("partFolders", new JSONArray(partFolders)));
                } catch (Throwable t) {
                    DiagLog.e(AREA, "Cannot keep legacy record for " + record.destination, t);
                }
                remaining.addAll(left);
                remaining.addAll(reserved);
                if (!record.reported) unreported += left.size() + reserved.size();
            }
            SharedPreferences.Editor edit = store.edit().remove(KEY_PASTE);
            if (kept.length() == 0) edit.remove(KEY_INTERRUPTED);
            else edit.putString(KEY_INTERRUPTED, kept.toString());
            if (!edit.commit()) DiagLog.e(AREA, "Cannot update legacy interrupted paste records", null);
        }
        return new Legacy(remaining, unreported);
    }

    private static List<String> names(JSONObject record, String field) {
        List<String> paths = new ArrayList<>();
        JSONArray array = record.optJSONArray(field);
        if (array != null) for (int i = 0; i < array.length(); i++) {
            String path = array.optString(i, "");
            if (!path.isEmpty()) paths.add(path);
        }
        return paths;
    }

    // ---- storage ----------------------------------------------------------------------------------------------

    /**
     * Test hook (same package): use another SharedPreferences file, so the self test never touches the user's
     * clipboard or paste records. {@code null} goes back to the real one.
     */
    static void useStoreForTest(String name) {
        prefsName = name == null ? DEFAULT_PREFS : name;
    }

    /** Test hook: empties the preferences file {@code name}. */
    static void dropStore(Context context, String name) {
        Context app = ModKit.context() != null ? ModKit.context() : context;
        app.getSharedPreferences(name, Context.MODE_PRIVATE).edit().clear().commit();
    }

    private static SharedPreferences prefs(Context context) {
        Context app = ModKit.context();
        if (app == null) app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        return app.getSharedPreferences(prefsName, Context.MODE_PRIVATE);
    }

    private static List<ClipItem> unique(List<ClipItem> items) {
        Map<String, ClipItem> byKey = new LinkedHashMap<>();
        for (ClipItem item : items) {
            if (item != null && item.path() != null && !byKey.containsKey(item.key())) byKey.put(item.key(), item);
        }
        return new ArrayList<>(byKey.values());
    }

    /** Never returns null. An unreadable store is removed and read as empty. */
    private static State read(Context context) {
        SharedPreferences prefs = prefs(context);
        String raw = prefs.getString(KEY_ITEMS, null);
        if (raw == null) return empty();
        try {
            Mode mode = Mode.valueOf(prefs.getString(KEY_MODE, Mode.CUT.name()));
            JSONArray array = new JSONArray(raw);
            List<ClipItem> items = new ArrayList<>();
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                boolean dir = o.optBoolean("d", false);
                // An entry written before folders were measured has no count: a folder stays unknown (refused as
                // too large until it is cut again), a file counts as 1.
                items.add(new ClipItem(o.getString("p"), o.optLong("i", 0), o.optString("n", ""),
                        o.optLong("s", 0), dir, o.optInt("c", dir ? ClipItem.UNKNOWN_COUNT : 1),
                        o.optBoolean("o", false)));
            }
            return new State(mode, items, prefs.getLong(KEY_CREATED, 0));
        } catch (Throwable t) {
            DiagLog.e(AREA, "Clipboard unreadable, cleared", t);
            prefs.edit().remove(KEY_MODE).remove(KEY_CREATED).remove(KEY_ITEMS).apply();
            return empty();
        }
    }

    /** Stores the items with a change time that is later than {@code previous} even within one millisecond. */
    private static void write(Context context, Mode mode, List<ClipItem> items, long previous) {
        try {
            long time = Math.max(System.currentTimeMillis(), previous + 1);
            prefs(context).edit().putString(KEY_MODE, mode.name()).putLong(KEY_CREATED, time)
                    .putString(KEY_ITEMS, json(items)).apply();
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot store the clipboard", t);
        }
    }

    private static String json(List<ClipItem> items) throws Exception {
        JSONArray array = new JSONArray();
        for (ClipItem item : items) {
            array.put(new JSONObject().put("p", item.path()).put("i", item.mediaId()).put("n", item.name())
                    .put("s", item.size()).put("d", item.isDir()).put("c", item.fileCount())
                    .put("o", item.overLimit()));
        }
        return array.toString();
    }

    /** Test hook (same package): stores a state exactly as given, including its time. */
    static void restore(Context context, State state) {
        synchronized (LOCK) {
            SharedPreferences.Editor editor = prefs(context).edit();
            try {
                if (state.isEmpty()) {
                    editor.remove(KEY_MODE).remove(KEY_CREATED).remove(KEY_ITEMS);
                } else {
                    editor.putString(KEY_MODE, state.mode.name()).putLong(KEY_CREATED, state.createdAt)
                            .putString(KEY_ITEMS, json(state.items));
                }
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot restore the clipboard", t);
                return;
            }
            editor.commit();
        }
        notifyListeners();
    }

    // The paste UI also signals transient changes such as a running paste or a setting change.
    static void notifyListeners() {
        if (LISTENERS.isEmpty()) return;
        Runnable run = () -> {
            for (Runnable listener : LISTENERS) {
                try {
                    listener.run();
                } catch (Throwable t) {
                    DiagLog.e(AREA, "clipboard listener failed", t);
                }
            }
        };
        if (Looper.myLooper() == Looper.getMainLooper()) run.run();
        else new Handler(Looper.getMainLooper()).post(run);
    }
}

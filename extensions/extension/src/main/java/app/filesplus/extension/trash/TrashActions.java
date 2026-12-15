package app.filesplus.extension.trash;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModSettings;
import app.filesplus.extension.browse.LocalFolders;
import app.filesplus.extension.foldertabs.TabMove;
import app.filesplus.extension.move.OperationJournal;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.LocalFs;
import app.filesplus.extension.ops.TrashStore;

import java.io.File;
import java.io.IOException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;

/**
 * Restore, permanent delete and expiry of the FilesPlus trash (DESIGN 5.12.5). Changes run on the one file thread
 * ({@link TabMove#fileExecutor()}); reads run on a separate reader thread; results come back on the main thread.
 */
public final class TrashActions {
    private static final String AREA = "trash";
    private static final long DAY = 24L * 60 * 60 * 1000;
    static final LocalFs FS = new LocalFs();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService READER = Executors.newSingleThreadExecutor();
    private static boolean purgeScheduled;

    private TrashActions() {}

    /** The trash of one volume, as read just now. */
    public static final class VolumeTrash {
        public final File root;
        public final List<TrashStore.Entry> entries;
        VolumeTrash(File root, List<TrashStore.Entry> entries) { this.root = root; this.entries = entries; }
    }

    static void read(Runnable task) { READER.execute(task); }

    static void main(Runnable task) { MAIN.post(task); }

    /** The canonical volume roots; empty (and logged) when they cannot be read. */
    static List<File> roots(Context app) {
        try {
            return LocalFolders.roots(app);
        } catch (IOException e) {
            DiagLog.e(AREA, "Cannot read the volume roots", e);
            return Collections.emptyList();
        }
    }

    /** The volume root holding {@code path}, or null. */
    static File volumeOf(Context app, String path) {
        File best = null;
        for (File root : roots(app)) {
            String r = root.getPath();
            if ((path.equals(r) || path.startsWith(r + "/")) && (best == null || r.length() > best.getPath().length())) {
                best = root;
            }
        }
        return best;
    }

    /** Every mounted volume's trash. Blocking (reads only). */
    static List<VolumeTrash> volumes(Context app) {
        List<VolumeTrash> out = new ArrayList<>();
        for (File root : roots(app)) {
            try {
                out.add(new VolumeTrash(root, TrashStore.list(FS, root.getPath())));
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot read the trash of " + root, t);
            }
        }
        return out;
    }

    /** The current entries with these op ids on the volume, read again. Blocking. */
    static List<TrashStore.Entry> fresh(File root, List<String> opIds) throws IOException {
        List<TrashStore.Entry> out = new ArrayList<>();
        for (TrashStore.Entry entry : TrashStore.list(FS, root.getPath())) {
            if (opIds.contains(entry.opId)) out.add(entry);
        }
        return out;
    }

    /** Moves each op's item back to its original place. {@code done} gets the toast text on the main thread. */
    public static void restore(Context app, File root, List<String> opIds, Consumer<String> done) {
        TabMove.fileExecutor().execute(() -> {
            Restored count = restoreNow(app, root, opIds);
            String text = TrashText.restored(app, count.restored.size(), count.renamed, count.failed);
            main(() -> done.accept(text));
        });
    }

    /** What {@link #restoreNow} did: the op ids it restored, how many got a new name, how many failed. */
    public static final class Restored {
        public final List<String> restored = new ArrayList<>();
        public int renamed;
        public int failed;
    }

    /** Same as {@link #restore}, blocking: call it on {@link TabMove#fileExecutor()} only. */
    public static Restored restoreNow(Context app, File root, List<String> opIds) {
        Restored count = new Restored();
        try {
            List<TrashStore.Entry> entries = fresh(root, opIds);
            count.failed += opIds.size() - entries.size();
            for (TrashStore.Entry entry : entries) {
                try {
                    String problem = TrashStore.restoreProblem(entry, root.getPath());
                    if (problem != null) throw new IOException(problem);
                    File original = new File(entry.originalPath);
                    File parent = original.getParentFile();
                    ensureFolders(root, parent);
                    boolean clash = FS.lstat(original.getPath()) != null;
                    TabMove.Result result = TabMove.restoreFromTrash(app, entry.itemPath, parent);
                    if (result.moved != 1) throw new IOException("Restore did not move " + entry.itemPath);
                    count.restored.add(entry.opId);
                    if (clash) count.renamed++;
                    try {
                        TrashStore.finishRestore(FS, entry);
                    } catch (Throwable t) {
                        DiagLog.e(AREA, "Restored, but cannot clear " + entry.opDir, t);
                    }
                    DiagLog.i(AREA, "Restored " + entry.itemPath + " -> " + parent);
                } catch (Throwable t) {
                    count.failed++;
                    DiagLog.e(AREA, "Cannot restore " + entry, t);
                }
            }
        } catch (Throwable t) {
            count.failed = Math.max(count.failed, opIds.size() - count.restored.size());
            DiagLog.e(AREA, "Cannot read the trash for a restore", t);
        }
        return count;
    }

    /** Creates the missing folders from the volume root down to {@code folder}; stops at anything but a folder. */
    private static void ensureFolders(File root, File folder) throws IOException {
        String base = root.getPath();
        String path = folder.getPath();
        if (!path.equals(base) && !path.startsWith(base + "/")) throw new IOException("Outside the volume: " + folder);
        String at = base;
        for (String part : path.substring(base.length()).split("/")) {
            if (part.isEmpty()) continue;
            at = at + "/" + part;
            Fs.Stat stat = FS.lstat(at);
            if (stat == null) FS.mkdir(at);
            else if (stat.type != Fs.Type.DIRECTORY) throw new IOException("Not a plain folder: " + at);
        }
    }

    /** A delete plan with the entries it was made from (their original paths go into the confirmation). */
    public static final class Planned {
        public final List<TrashStore.Entry> entries;
        public final TrashStore.DeletePlan plan;
        Planned(List<TrashStore.Entry> entries, TrashStore.DeletePlan plan) { this.entries = entries; this.plan = plan; }
    }

    /** Builds the delete plan for the confirmation (reads only). {@code ready} runs on the main thread. */
    public static void plan(Context app, File root, List<String> opIds, Consumer<Planned> ready) {
        read(() -> {
            List<TrashStore.Entry> entries = Collections.emptyList();
            TrashStore.DeletePlan plan;
            try {
                entries = fresh(root, opIds);
                plan = entries.isEmpty() ? null : TrashStore.planDelete(FS, root.getPath(), entries);
                if (plan == null) {
                    plan = new TrashStore.DeletePlan();
                    plan.refused = "nothing to delete";
                }
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot plan a trash delete", t);
                plan = new TrashStore.DeletePlan();
                plan.refused = String.valueOf(t);
            }
            Planned result = new Planned(entries, plan);
            main(() -> ready.accept(result));
        });
    }

    /** Removes what the confirmed plan recorded. {@code done} gets the toast text on the main thread. */
    public static void delete(Context app, File root, TrashStore.DeletePlan plan, Consumer<String> done) {
        TabMove.fileExecutor().execute(() -> {
            boolean ok;
            int left = 0;
            try {
                TrashStore.executeDelete(FS, root.getPath(), plan);
                for (String opDir : plan.opDirs) if (FS.lstat(opDir) != null) left++;
                ok = true;
                DiagLog.i(AREA, "Deleted " + plan.paths.size() + " entries in " + plan.opDirs.size() + " trash folders, kept "
                        + left);
            } catch (Throwable t) {
                ok = false;
                DiagLog.e(AREA, "Trash delete failed", t);
            }
            String text = TrashText.deleted(app, ok, left);
            main(() -> done.accept(text));
        });
    }

    /** At start and then every day: removes expired trash when the trash patch is applied. */
    public static synchronized void schedulePurge(Context app) {
        try {
            if (!TrashHooks.installed() || purgeScheduled) return;
            purgeScheduled = true;
            TabMove.fileExecutor().execute(() -> purgeIfDue(app, false));
            MAIN.postDelayed(() -> {
                synchronized (TrashActions.class) { purgeScheduled = false; }
                schedulePurge(app);
            }, DAY);
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot schedule the trash purge", t);
        }
    }

    /** On the file thread. {@code force} ignores the once-a-day limit (diagnostics). Returns the result line. */
    static String purgeIfDue(Context app, boolean force) {
        SharedPreferences prefs = app.getSharedPreferences(ModSettings.PREFS, Context.MODE_PRIVATE);
        long now = System.currentTimeMillis();
        long last = prefs.getLong(ModSettings.TRASH_LAST_PURGE, 0);
        if (!force && last <= now && now - last < DAY) return prefs.getString(ModSettings.TRASH_LAST_PURGE_RESULT, "");
        String result;
        try {
            Set<String> busy = OperationJournal.busyTrashIds(app);
            int days = ModSettings.trashRetentionDays();
            int removed = 0;
            int refused = 0;
            for (File root : LocalFolders.roots(app)) {
                List<TrashStore.Entry> due = TrashStore.expired(TrashStore.list(FS, root.getPath()), now, days, busy);
                if (due.isEmpty()) continue;
                int[] counts = TrashStore.purge(FS, root.getPath(), due);
                removed += counts[0];
                refused += counts[1];
                if (counts[1] > 0) DiagLog.e(AREA, "Purge refused " + counts[1] + " item(s) on " + root, null);
            }
            result = stamp(now) + " removed " + removed + ", refused " + refused + " (" + days + " days)";
        } catch (Throwable t) {
            DiagLog.e(AREA, "Trash purge failed", t);
            result = stamp(now) + " failed: " + t;
        }
        DiagLog.i(AREA, "Purge: " + result);
        prefs.edit().putLong(ModSettings.TRASH_LAST_PURGE, now).putString(ModSettings.TRASH_LAST_PURGE_RESULT, result).apply();
        return result;
    }

    private static String stamp(long millis) {
        return new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(millis));
    }

    /** Diagnostics: per volume count, size, first expiry, needs-check count; and the last purge. Blocking. */
    static String summary(Context app, boolean ja) {
        StringBuilder out = new StringBuilder();
        int days = ModSettings.trashRetentionDays();
        for (VolumeTrash volume : volumes(app)) {
            int sound = 0;
            int check = 0;
            long bytes = 0;
            long first = Long.MAX_VALUE;
            for (TrashStore.Entry entry : volume.entries) {
                if (entry.problem != null) { check++; continue; }
                sound++;
                bytes += entry.totalBytes;
                first = Math.min(first, TrashStore.expiry(entry, days));
            }
            out.append(volume.root.getPath()).append(": ").append(sound).append(ja ? " 件, " : " items, ")
                    .append(String.format(Locale.ROOT, "%.1f MB", bytes / 1048576.0));
            if (first != Long.MAX_VALUE) out.append(ja ? ", 最初の期限 " : ", first expiry ").append(stamp(first));
            if (check > 0) out.append(ja ? ", 要確認 " : ", needs check ").append(check);
            out.append('\n');
        }
        String last = app.getSharedPreferences(ModSettings.PREFS, Context.MODE_PRIVATE)
                .getString(ModSettings.TRASH_LAST_PURGE_RESULT, null);
        out.append(ja ? "期限 " : "Keep ").append(days).append(ja ? " 日・最後の削除: " : " days · last purge: ")
                .append(last == null ? (ja ? "まだ" : "not yet") : last);
        return out.toString();
    }

    static List<String> ids(List<TrashStore.Entry> entries) {
        List<String> out = new ArrayList<>();
        for (TrashStore.Entry entry : entries) out.add(entry.opId);
        return Collections.unmodifiableList(out);
    }
}

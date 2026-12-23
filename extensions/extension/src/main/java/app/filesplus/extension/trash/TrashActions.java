package app.filesplus.extension.trash;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModSettings;
import app.filesplus.extension.browse.LocalFolders;
import app.filesplus.extension.foldertabs.TabMove;
import app.filesplus.extension.move.OperationJournal;
import app.filesplus.extension.ops.LocalFs;
import app.filesplus.extension.ops.PasteUndo;
import app.filesplus.extension.ops.TrashRestore;
import app.filesplus.extension.ops.TrashStore;

import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Date;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/**
 * Restore, permanent delete and expiry of the FilesPlus trash (DESIGN 5.12.5). Changes run on the one file thread
 * ({@link TabMove#fileExecutor()}); reads run on a separate reader thread; results come back on the main thread.
 */
public final class TrashActions {
    private static final String AREA = "trash";
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final long TIDY_START_MS = 1_000;
    private static final long TIDY_LIMIT_MS = 2_000;
    private static final long TIDY_FINISH_MS = 3_000;
    /** At the start of the app: a paste waits for this thread. */
    private static final long TIDY_START_LIMIT_MS = 10_000;
    /** One file per volume in the app's own storage: time, source and target of the name a running restore reserves. */
    private static final String NOTE = "filesplus-restoring-";
    static final LocalFs FS = new LocalFs();
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ExecutorService READER = Executors.newSingleThreadExecutor();
    private static boolean purgeScheduled;
    private static boolean tidiedAtStart;
    /** The trash was shown in this process: from then on only {@link #tidy} renames, before the list appears. */
    private static volatile boolean shown;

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

    /** The current entries with these folder names or op ids on the volume, read again. Blocking. */
    static List<TrashStore.Entry> fresh(File root, List<String> opIds) throws IOException {
        List<TrashStore.Entry> out = new ArrayList<>();
        List<TrashStore.Entry> all = TrashStore.list(FS, root.getPath());
        for (String id : opIds) {
            TrashStore.Entry entry = TrashStore.find(all, id);
            if (entry != null && !out.contains(entry)) out.add(entry);
        }
        return out;
    }

    /** Moves each op's item back to its original place. {@code done} gets the toast text on the main thread. */
    public static void restore(Context app, File root, List<String> opIds, Consumer<String> done) {
        TabMove.fileExecutor().execute(() -> {
            try {
                for (TrashStore.Entry entry : fresh(root, opIds)) PasteUndo.forgetTrash(entry.opId);
            } catch (IOException e) {
                DiagLog.e(AREA, "Cannot read the trash before a restore", e);
            }
            Restored count = restoreNow(app, root, opIds);
            String text = TrashText.restored(app, count.restored.size(), count.renamed, count.failed);
            main(() -> done.accept(text));
        });
    }

    /** What a restore did: the op ids (or part paths) it brought back whole, how many got a new name, how many failed. */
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
                    String parent = TrashRestore.originalFolder(entry, entry.itemPath);
                    TrashRestore.Outcome outcome = back(app, root, Collections.singletonList(entry.itemPath), parent);
                    count.renamed += outcome.renamed;
                    // Only a complete return counts: the undo of a paste removes its copy when it does.
                    if (outcome.gone.isEmpty()) throw new IOException("Restore left something of " + entry.itemPath);
                    count.restored.add(entry.opId);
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

    /** Removes the empty files of restores that were cut short. On the file thread. */
    private static void clearLeftovers(Context app) {
        File[] notes = app.getFilesDir().listFiles((dir, name) -> name.startsWith(NOTE));
        if (notes != null) for (File note : notes) clearLeftover(note);
    }

    private static void clearLeftover(File note) {
        try {
            String[] parts = new String(Files.readAllBytes(note.toPath()), StandardCharsets.UTF_8).split("\0", -1);
            int trash = parts.length == 3 ? parts[1].indexOf("/.FilesPlus/trash/") : -1;
            // The SD card is out: look again when it is back.
            if (trash >= 0 && FS.lstat(parts[1].substring(0, trash) + "/.FilesPlus/trash") == null) return;
            if (trash >= 0 && TrashRestore.clearLeftover(FS, parts[1], parts[2], Long.parseLong(parts[0]))) {
                DiagLog.i(AREA, "Removed the empty file of an interrupted restore: " + parts[2]);
            }
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot clean up after an interrupted restore", t);
        }
        note.delete();
    }

    private static TrashRestore.Outcome back(Context app, File root, List<String> sources, String folder)
            throws IOException {
        clearLeftovers(app);
        TrashRestore.ensureFolders(FS, root.getPath(), folder);
        TrashRestore.Outcome outcome = new TrashRestore.Outcome();
        File note = new File(app.getFilesDir(), NOTE + Integer.toHexString(root.getPath().hashCode()));
        try {
            TrashRestore.back(FS, sources, folder, new TrashRestore.Mover() {
                @Override public void move(List<String> paths, String to) {
                    TabMove.restoreFromTrash(app, paths, new File(to));
                }
                /** Not synced: it only has to outlive the process, which a long restore may lose half way. */
                @Override public void reserving(String source, String target) {
                    try (FileOutputStream out = new FileOutputStream(note)) {
                        out.write((System.currentTimeMillis() + "\0" + source + "\0" + target)
                                .getBytes(StandardCharsets.UTF_8));
                    } catch (IOException e) {
                        DiagLog.e(AREA, "Cannot note a reserved name", e);
                    }
                }
            }, outcome);
            note.delete();                  // stays when this throws: the volume may be gone with the empty file on it
        } finally {
            TabMove.syncMediaStore(app, outcome.from, outcome.to);
            if (outcome.error != null) DiagLog.e(AREA, "Something stayed in the trash", outcome.error);
        }
        return outcome;
    }

    /**
     * Moves parts of one trashed item back; {@code parts} are paths below the operation folder. The rest stays in the
     * trash. {@code done} gets the toast text on the main thread.
     */
    public static void restoreParts(Context app, File root, String op, List<String> parts, Consumer<String> done) {
        TabMove.fileExecutor().execute(() -> {
            Restored count = restorePartsNow(app, root, op, parts);
            String text = TrashText.restored(app, count.restored.size(), count.renamed, count.failed);
            main(() -> done.accept(text));
        });
    }

    private static Restored restorePartsNow(Context app, File root, String op, List<String> parts) {
        Restored count = new Restored();
        try {
            TrashStore.Entry entry = TrashStore.find(TrashStore.list(FS, root.getPath()), op);
            if (entry == null) throw new IOException("No trash folder " + op);
            PasteUndo.forgetTrash(entry.opId);
            Map<String, List<String>> byFolder = new LinkedHashMap<>();
            for (String part : parts) {
                String path = FS.child(entry.opDir, part);
                String problem = TrashRestore.partProblem(entry, root.getPath(), path);
                if (problem != null) throw new IOException(problem + ": " + path);
                byFolder.computeIfAbsent(path.substring(0, path.lastIndexOf('/')), key -> new ArrayList<>()).add(path);
            }
            for (Map.Entry<String, List<String>> group : byFolder.entrySet()) {
                List<String> sources = group.getValue();
                String folder = TrashRestore.originalFolder(entry, sources.get(0));
                try {
                    TrashRestore.Outcome outcome = back(app, root, sources, folder);
                    count.restored.addAll(outcome.gone);
                    count.renamed += outcome.renamed;
                    TrashRestore.prune(FS, entry, group.getKey());
                    DiagLog.i(AREA, "Restored " + outcome.gone.size() + " of " + sources.size() + " from " + group.getKey()
                            + " -> " + folder);
                } catch (Throwable t) {
                    DiagLog.e(AREA, "Cannot restore from " + group.getKey(), t);
                    for (String source : sources) {
                        if (!count.restored.contains(source) && TrashRestore.left(FS, source)) count.restored.add(source);
                    }
                }
            }
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot restore a part of " + op, t);
        }
        count.failed = parts.size() - count.restored.size();
        return count;
    }

    /**
     * Before the trash is shown: gives its folders readable names, for two seconds at most (the start of the app does
     * the rest, see {@link #schedulePurge}). Runs on the file thread, but a long paste may hold that one, so when it
     * does not start within a second it is called off and the trash opens with the old names; it must not run later,
     * under a visible list. Blocking: call it on the reader thread.
     */
    static void tidy(Context app, List<File> volumes) {
        AtomicInteger state = new AtomicInteger();          // 0 waiting, 1 started, 2 called off
        CountDownLatch finished = new CountDownLatch(1);
        shown();
        try {
            TabMove.fileExecutor().execute(() -> {
                if (!state.compareAndSet(0, 1)) return;
                try {
                    long end = SystemClock.elapsedRealtime() + TIDY_LIMIT_MS;
                    tidyNow(app, volumes, () -> SystemClock.elapsedRealtime() >= end);
                } finally {
                    finished.countDown();
                }
            });
            if (finished.await(TIDY_START_MS, TimeUnit.MILLISECONDS)) return;
            if (state.compareAndSet(0, 2)) DiagLog.i(AREA, "File thread busy: the trash opens with its old names");
            else finished.await(TIDY_FINISH_MS, TimeUnit.MILLISECONDS);
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot name the trash folders", t);
        }
    }

    /** Ends the renaming at the start of the app for good: it would change names under the list. */
    static void shown() { shown = true; }

    private static void tidyNow(Context app, List<File> volumes, BooleanSupplier stop) {
        int renamed = 0;
        try {
            Set<String> busy = OperationJournal.busyTrashIds(app);
            for (File root : volumes) {
                renamed += TrashStore.tidyNames(FS, TrashStore.list(FS, root.getPath()), busy, TrashActions::shortStamp,
                        stop);
            }
            if (renamed > 0) DiagLog.i(AREA, "Named " + renamed + " trash folder(s)");
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot name the trash folders", t);
        }
    }

    /** No colon: not allowed in names on SD cards. */
    static String shortStamp(long millis) { return new SimpleDateFormat("MM-dd HH.mm", Locale.ROOT).format(new Date(millis)); }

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
                for (String opDir : plan.opDirs) {
                    if (FS.lstat(opDir) == null) throw new IOException("Gone since the confirmation: " + opDir);
                }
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

    /** At start and then every day: removes expired trash when the trash patch is applied. At start also the names. */
    public static synchronized void schedulePurge(Context app) {
        try {
            if (!TrashHooks.installed() || purgeScheduled) return;
            purgeScheduled = true;
            boolean start = !tidiedAtStart;
            tidiedAtStart = true;
            TabMove.fileExecutor().execute(() -> {
                clearLeftovers(app);
                purgeIfDue(app, false);
                if (!start) return;
                long end = SystemClock.elapsedRealtime() + TIDY_START_LIMIT_MS;
                tidyNow(app, roots(app), () -> shown || SystemClock.elapsedRealtime() >= end);
            });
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

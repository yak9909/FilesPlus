package app.filesplus.extension.foldertabs;

import android.content.Context;
import android.database.Cursor;
import android.media.MediaScannerConnection;
import android.net.Uri;
import android.os.Environment;
import android.os.Process;
import android.provider.MediaStore;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.browse.LocalFolders;
import app.filesplus.extension.clip.PasteRules;
import app.filesplus.extension.move.OperationJournal;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.Journal;
import app.filesplus.extension.ops.JobProgress;
import app.filesplus.extension.ops.JournalPaste;
import app.filesplus.extension.ops.OpService;
import app.filesplus.extension.ops.RoutedFs;
import app.filesplus.extension.ops.VerifiedCopy;
import app.filesplus.extension.ops.VerifiedFolderMove;
import app.filesplus.extension.smb.SmbErrors;
import app.filesplus.extension.smb.SmbPlaces;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.EnumSet;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * File operations for "move selected files to the current folder tab". No app types, no UI.
 *
 * Same-volume moves reserve a target and rename onto it. Cross-volume files and folders use verified
 * copy followed by a rename to the FilesPlus trash on the source volume.
 */
public final class TabMove {
    private static final String AREA = "foldertabs";
    private static final Uri FILES = MediaStore.Files.getContentUri("external");
    private static final int CHUNK = 400;
    private static final int SCAN_BATCH = 500;
    private static final Fs FS = OperationJournal.FS;
    /** The last problem the engine reported for the running item. File executor only. */
    private static Throwable lastProblem;
    private static volatile String lastCrossVolumeCopy;

    private static ExecutorService fileExecutor;

    public static final class Result {
        public int moved;
        public int copied;
        public int skipped;
        public int failed;
        public final EnumSet<VerifiedCopy.Reason> reasons = EnumSet.noneOf(VerifiedCopy.Reason.class);
        public boolean hashStopped;
        public boolean sourceKept;
        public final List<String> keptSources = new ArrayList<>();
        /** The destination is on a server, and what went wrong there last (null when nothing did). */
        public boolean server;
        public String serverError;
    }

    private TabMove() {}

    /**
     * The one thread that changes files (moves and trash renames of both the folder tabs and the move
     * queue). Using a single thread means two moves can never run at the same time.
     */
    public static synchronized ExecutorService fileExecutor() {
        if (fileExecutor == null) {
            fileExecutor = Executors.newSingleThreadExecutor(r -> new Thread(() -> {
                try {
                    Process.setThreadPriority(Process.THREAD_PRIORITY_BACKGROUND);
                } catch (Throwable ignored) {
                    // Priority is best effort.
                }
                r.run();
            }, "filesplus-file-ops"));
        }
        return fileExecutor;
    }

    public static String lastCrossVolumeCopy() { return lastCrossVolumeCopy; }

    /** Resolves MediaStore ids to file paths. Blocking: call off the UI thread. */
    public static List<String> pathsOf(Context context, long[] ids) {
        return pathsOf(context, ids, null);
    }

    /** Also retains each known MediaStore id for clipboard consumers. Blocking, like pathsOf. */
    public static List<String> pathsOf(Context context, long[] ids, java.util.Map<String, Long> known) {
        List<String> paths = new ArrayList<>();
        for (int from = 0; from < ids.length; from += CHUNK) {
            int to = Math.min(ids.length, from + CHUNK);
            String[] args = new String[to - from];
            for (int i = from; i < to; i++) args[i - from] = Long.toString(ids[i]);
            String selection = "_id IN (" + String.join(",", Collections.nCopies(args.length, "?")) + ")";
            try (Cursor cursor = context.getContentResolver().query(FILES, new String[]{"_data", "_id"},
                    selection, args, null)) {
                if (cursor != null) while (cursor.moveToNext()) {
                    String data = cursor.getString(0);
                    if (data != null) {
                        paths.add(data);
                        if (known != null) known.put(data, cursor.getLong(1));
                    }
                }
            }
        }
        return paths;
    }

    /**
     * Moves every source into the destination folder, keeping both on a name clash. Blocking: call it
     * on {@link #fileExecutor()} only.
     */
    public static Result move(Context context, List<String> sources, File destination) {
        return move(context, sources, destination, false);
    }

    /**
     * Renames one item of the FilesPlus trash back into {@code destination} (DESIGN 5.12.5). The trash lives
     * inside the protected {@code .FilesPlus} folder, so only this entry may move a folder out of it. Blocking:
     * call it on {@link #fileExecutor()} only.
     */
    public static Result restoreFromTrash(Context context, String trashed, File destination) {
        return move(context, Collections.singletonList(trashed), destination, true);
    }

    private static Result move(Context context, List<String> sources, File destination, boolean fromTrash) {
        Journal.Job record = null;
        try {
            record = OperationJournal.begin(context, destination, sources, false, 100_000);
            return transfer(context, sources, record, new VerifiedCopy.Job(), null, null, fromTrash);
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot start move to " + destination, t);
            Result result = new Result();
            result.failed = sources.size();
            return result;
        } finally {
            closeJournal(record);
        }
    }

    public static void closeJournal(Journal.Job record) {
        if (record == null) return;
        try {
            record.close();
            OperationJournal.ended(record);
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot finish journal job " + record.id, t);
        }
    }

    /** Recounts present items on the file executor before the paste touches the destination. */
    public static VerifiedFolderMove.PasteBudget measurePaste(List<String> sources) throws IOException {
        return VerifiedFolderMove.measurePaste(FS, sources, PasteRules.maxEntries(), PasteRules.maxBytes());
    }

    public static Result transfer(Context context, List<String> sources, Journal.Job record, VerifiedCopy.Job job,
                                  VerifiedFolderMove.PasteBudget budget) {
        return transfer(context, sources, record, job, budget, null);
    }

    /**
     * Same, reporting each finished item to {@code progress} (and its notification) and stopping when it is
     * cancelled: the running item stops between 1 MiB blocks, the items not started fail as CANCELLED (DESIGN §10.8).
     */
    public static Result transfer(Context context, List<String> sources, Journal.Job record, VerifiedCopy.Job job,
                                  VerifiedFolderMove.PasteBudget budget, JobProgress progress) {
        return transfer(context, sources, record, job, budget, progress, false);
    }

    private static Result transfer(Context context, List<String> sources, Journal.Job record, VerifiedCopy.Job job,
                                   VerifiedFolderMove.PasteBudget budget, JobProgress progress, boolean fromTrash) {
        Result result = new Result();
        List<String> oldPaths = new ArrayList<>();
        List<String> newPaths = new ArrayList<>();
        List<Journal.Item> scanned = new ArrayList<>();
        boolean server = RoutedFs.isRemote(record.destination);
        result.server = server;
        File destination = server ? null : new File(record.destination);
        boolean copyOnly = "COPY".equals(record.mode);
        for (String path : sources) {
            Journal.Item item = record.item(path);
            boolean started = false;
            lastProblem = null;
            try {
                if (progress != null && progress.cancelled()) {
                    throw new JournalPaste.Failure(VerifiedCopy.Reason.CANCELLED);
                }
                if (item.refused != null) {
                    if (item.pathKind == Journal.PathKind.COPY_MOVE) {
                        lastCrossVolumeCopy = "0 bytes, 0 ms, 0.00 MB/s, FAILED/" + item.refused;
                    }
                    throw new JournalPaste.Failure(VerifiedCopy.Reason.valueOf(item.refused));
                }
                if (job.stopped()) throw new JournalPaste.Failure(VerifiedCopy.Reason.HASH_MISMATCH);
                File source = new File(path);
                File parent = source.getParentFile();
                if (parent == null || !parent.getAbsoluteFile().equals(parent.getCanonicalFile())
                        || (!server && !destination.equals(destination.getCanonicalFile()))) {
                    throw new IOException("Linked parent or destination");
                }
                if (VerifiedCopy.mediaStoreName(source.getName())) throw new JournalPaste.Failure(VerifiedCopy.Reason.NAME_INVALID);
                if (!copyOnly && parent.getCanonicalPath().equalsIgnoreCase(record.destination)) {
                    item.done();
                    result.skipped++;
                    advance(context, progress, budget, path);
                    continue;
                }
                if (item.folder) {
                    File canonical = source.getCanonicalFile();
                    if (!(fromTrash && trashItem(canonical, LocalFolders.roots(context)))
                            && FolderTabContext.protectedPath(canonical, LocalFolders.roots(context), true)) {
                        throw new IOException("Protected folder cannot be moved: " + canonical);
                    }
                    String src = canonical.getPath().toLowerCase(Locale.ROOT) + File.separator;
                    String dst = record.destination.toLowerCase(Locale.ROOT) + File.separator;
                    if (dst.startsWith(src)) throw new IOException("Cannot move a folder into itself or below itself");
                }
                List<String> childPaths = new ArrayList<>();
                // MediaStore still lists the old child paths of a renamed folder: read them before the rename.
                if (item.pathKind == Journal.PathKind.RENAME && item.folder) {
                    childPaths.addAll(FolderTrash.mediaPaths(context, source));
                }
                // Once the server is gone, the items that are left end here instead of each waiting for it.
                if (server) SmbPlaces.connect(record.destination);
                started = true;
                JournalPaste.Outcome outcome = transferItem(item, job, budget, result,
                        progress != null ? progress : () -> false);
                if (outcome.copied) {
                    childPaths.clear();
                    childPaths.addAll(outcome.children);
                }
                if (copyOnly) {
                    result.copied++;
                } else {
                    result.moved++;
                    oldPaths.add(source.getPath());
                }
                if (!server) newPaths.add(outcome.target);
                if (JournalPaste.needsDone(item)) scanned.add(item);
                String oldPrefix = source.getPath() + File.separator;
                for (String child : childPaths) {
                    if (!copyOnly) oldPaths.add(child);
                    if (!server) newPaths.add(outcome.target + File.separator + child.substring(oldPrefix.length()));
                }
                String targetName = outcome.target.substring(outcome.target.lastIndexOf('/') + 1);
                if (!targetName.equals(source.getName())) {
                    DiagLog.i(AREA, "Renamed on conflict: " + source.getName() + " -> " + targetName);
                }
            } catch (Journal.WriteFailure e) {
                result.failed++;
                DiagLog.e(AREA, "Cannot write journal for " + path, e);
            } catch (Throwable t) {
                result.failed++;
                VerifiedCopy.Reason reason = t instanceof JournalPaste.Failure ? ((JournalPaste.Failure) t).reason
                        : t instanceof IOException ? VerifiedCopy.reason((IOException) t) : VerifiedCopy.Reason.IO;
                result.reasons.add(reason);
                String detail = reason == VerifiedCopy.Reason.IO ? t.toString() : reason.name();
                if (server && reason == VerifiedCopy.Reason.IO) {
                    result.serverError = SmbErrors.describe(lastProblem != null ? lastProblem : t);
                }
                try {
                    // An item that never started left nothing on the server for a recovery to look for.
                    if (server && !started) item.fail(detail);
                    else OperationJournal.fail(item, detail);
                } catch (Throwable error) {
                    DiagLog.e(AREA, "Cannot write failure for " + path, error);
                }
                DiagLog.e(AREA, (copyOnly ? "Failed to copy " : "Failed to move ") + path + " (" + reason + ")", t);
            }
            advance(context, progress, budget, path);
        }
        result.hashStopped = job.stopped();
        syncMediaStore(context, oldPaths, newPaths);
        for (Journal.Item item : scanned) {
            try {
                item.done();
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot complete journal for " + item.source, t);
            }
        }
        String completed = copyOnly ? "copied=" + result.copied : "moved=" + result.moved;
        DiagLog.i(AREA, (copyOnly ? "Copy to " : "Move to ") + record.destination + ": " + completed
                + ", skipped=" + result.skipped + ", failed=" + result.failed);
        return result;
    }

    /** {@code <volume root>/.FilesPlus/trash/<opId>/<item>} exactly (same case as FolderTrash writes it). */
    private static boolean trashItem(File canonical, List<File> roots) {
        File op = canonical.getParentFile();
        File trash = op == null ? null : op.getParentFile();
        File data = trash == null ? null : trash.getParentFile();
        if (data == null || !"trash".equals(trash.getName()) || !".FilesPlus".equals(data.getName())) return false;
        for (File root : roots) if (root.getAbsoluteFile().equals(data.getParentFile())) return true;
        return false;
    }

    private static void advance(Context context, JobProgress progress, VerifiedFolderMove.PasteBudget budget,
                                String path) {
        if (progress == null) return;
        progress.itemDone();
        if (budget != null) progress.addBytes(budget.bytesOf(path));
        OpService.update(context, progress);
    }

    private static final JournalPaste.Host HOST = new JournalPaste.Host() {
        @Override public void beforeCopy(Journal.Item item) throws IOException {
            String folder = item.job.destination;
            if (item.folder && ((!RoutedFs.isRemote(folder) && !new File(folder).canWrite())
                    || !Environment.isExternalStorageManager())) {
                throw new IOException("Destination is not writable or all-files access is missing: " + folder);
            }
        }

        @Override public void checkSourceParent(Journal.Item item) throws IOException {
            File parent = new File(item.source).getParentFile();
            if (parent == null || !parent.equals(parent.getCanonicalFile())) throw new Fs.SourceChanged(item.source);
        }

        @Override public boolean mounted(Journal.Item item) { return OperationJournal.mounted(item); }

        @Override public void log(String message, Throwable error) {
            if (error != null) lastProblem = error;
            DiagLog.e(AREA, message, error);
        }
    };

    /** Runs one item through the shared journaled steps and logs the copy summary for Diagnostics. */
    private static JournalPaste.Outcome transferItem(Journal.Item item, VerifiedCopy.Job job,
                                                     VerifiedFolderMove.PasteBudget budget, Result result,
                                                     VerifiedCopy.Cancellation cancellation)
            throws IOException {
        long started = System.nanoTime();
        JournalPaste.Outcome outcome = new JournalPaste.Outcome();
        String summary = "FAILED/" + VerifiedCopy.Reason.IO;
        try {
            JournalPaste.transfer(FS, item, job, budget, budget == null ? 100_000 : PasteRules.maxEntries() + 1,
                    HOST, outcome, cancellation);
            boolean copyOnly = item.pathKind == Journal.PathKind.COPY;
            summary = copyOnly ? "COPIED" : "MOVED";
            if (outcome.sourceKept) {
                result.sourceKept = true;
                result.keptSources.add(item.source);
                summary = "MOVED/" + VerifiedCopy.reason(outcome.trashError) + " (source kept)";
            }
            if (outcome.trashError != null) DiagLog.e(AREA, summary + ": " + item.source, outcome.trashError);
            return outcome;
        } catch (JournalPaste.Failure e) {
            summary = "FAILED/" + e.reason;
            throw e;
        } finally {
            if (item.pathKind != Journal.PathKind.RENAME) {
                boolean copyOnly = item.pathKind == Journal.PathKind.COPY;
                long elapsed = System.nanoTime() - started;
                double rate = elapsed > 0 && !summary.startsWith("FAILED") ? outcome.bytes * 1000.0 / elapsed : 0;
                String line = String.format(Locale.ROOT, "%d bytes, %d ms, %.2f MB/s, %s",
                        outcome.bytes, elapsed / 1_000_000, rate, summary);
                if (!copyOnly) lastCrossVolumeCopy = line;
                DiagLog.i(AREA, (copyOnly ? "Clipboard copy: " : "Cross-volume copy: ") + line);
            }
        }
    }

    /** Scan exact old and new paths for a completed recovery, using existing MediaStore rows for same-volume trees. */
    public static void scanRecovered(Context context, Journal.Item item) {
        String target = item.target();
        if (target == null) return;
        List<String> oldPaths = new ArrayList<>();
        List<String> newPaths = new ArrayList<>();
        List<String> relatives;
        try {
            relatives = item.relativePaths();
        } catch (IOException e) {
            DiagLog.e(AREA, "Cannot read the recovered manifest of " + item.source, e);
            relatives = Collections.singletonList("");
        }
        for (String relative : relatives) {
            if (item.pathKind != Journal.PathKind.COPY) oldPaths.add(FS.child(item.source, relative));
            if (!RoutedFs.isRemote(target)) newPaths.add(FS.child(target, relative));
        }
        if (item.folder && item.pathKind == Journal.PathKind.RENAME) {
            for (String oldPath : FolderTrash.mediaPaths(context, new File(item.source))) {
                oldPaths.add(oldPath);
                newPaths.add(target + oldPath.substring(item.source.length()));
            }
        }
        syncMediaStore(context, oldPaths, newPaths);
    }

    /**
     * Never uses ContentResolver.delete (on Android 11+ that would delete real files): stale rows are
     * dropped by scanning the old paths (a missing path removes its row) and the new paths are registered.
     */
    private static void syncMediaStore(Context context, List<String> oldPaths, List<String> newPaths) {
        if (oldPaths.isEmpty() && newPaths.isEmpty()) return;
        List<String> all = new ArrayList<>(oldPaths);
        all.addAll(newPaths);
        try {
            for (int i = 0; i < all.size(); i += SCAN_BATCH) {
                List<String> part = all.subList(i, Math.min(all.size(), i + SCAN_BATCH));
                MediaScannerConnection.scanFile(context, part.toArray(new String[0]), null, null);
            }
        } catch (Throwable t) {
            DiagLog.e(AREA, "Failed to scan transferred files", t);
        }
    }
}

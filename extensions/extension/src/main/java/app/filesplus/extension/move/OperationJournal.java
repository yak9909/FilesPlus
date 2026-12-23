package app.filesplus.extension.move;

import android.content.Context;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.widget.Toast;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.browse.LocalFolders;
import app.filesplus.extension.clip.Clipboard;
import app.filesplus.extension.foldertabs.TabMove;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.Journal;
import app.filesplus.extension.ops.JournalPaste;
import app.filesplus.extension.ops.LocalFs;
import app.filesplus.extension.ops.Recovery;
import app.filesplus.extension.ops.RoutedFs;
import app.filesplus.extension.ops.TrashStore;
import app.filesplus.extension.ops.VerifiedCopy;
import app.filesplus.extension.smb.SmbPlaces;

import java.io.File;
import java.io.IOException;
import java.nio.file.NoSuchFileException;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.UUID;
import java.util.function.Consumer;
import java.util.function.Predicate;

/** Android storage, MediaStore, and diagnostics for the operation journal. */
public final class OperationJournal {
    private static final String AREA = "journal";
    /** The device, and the saved SMB connections by their {@code smb://} paths. */
    public static final Fs FS = new RoutedFs(new LocalFs(), SmbPlaces::fs);
    private static final String OWNER = UUID.randomUUID().toString();
    private static final String PREFS = "filesplus_journal";
    private static final String KEY_TOASTED = "toastedAt";
    private static Journal journal;
    private static List<String> legacy = new ArrayList<>();
    private static int legacyUnreported;
    /** Shares with unfinished items that recovery may still try. File executor only. */
    private static final Set<String> unfinishedShares = new HashSet<>();

    private OperationJournal() {}

    private static Journal journal(Context context) throws IOException {
        if (journal != null) return journal;
        File modkit = new File(context.getFilesDir(), "modkit");
        if (!modkit.isDirectory() && !modkit.mkdir() && !modkit.isDirectory()) {
            throw new IOException("Cannot create " + modkit);
        }
        journal = new Journal(FS, new File(modkit, "journal").getPath(), OWNER, System::currentTimeMillis);
        journal.setWarning(message -> DiagLog.i(AREA, message));
        return journal;
    }

    public static Journal.Job begin(Context context, File destination, List<String> sources, boolean copy,
                                    int treeLimit) throws IOException {
        return begin(context, Destination.of(destination), sources, copy, treeLimit);
    }

    /** Same for any destination. For a server this connects, and fails when the folder cannot be opened. */
    public static Journal.Job begin(Context context, Destination destination, List<String> sources, boolean copy,
                                    int treeLimit) throws IOException {
        List<File> roots = LocalFolders.roots(context);
        String folder;
        File volume = null;
        String volumePath;
        boolean removable = true;
        if (destination.remote()) {
            folder = destination.path;
            volumePath = SmbPlaces.root(folder);
        } else {
            File local = destination.folder().getAbsoluteFile();
            requireCanonical(local);
            volume = volumeOf(roots, local);
            if (volume == null) throw new IOException("Unknown destination volume: " + local);
            folder = local.getPath();
            volumePath = volume.getPath();
            removable = removable(context, volume);
        }
        Fs.Stat parent = FS.lstat(folder);
        if (destination.remote() && (parent == null || parent.type != Fs.Type.DIRECTORY)) {
            throw new NoSuchFileException(folder);
        }
        List<Journal.Source> items = new ArrayList<>();
        for (String path : sources) {
            File file = new File(path).getAbsoluteFile();
            File sourceVolume = volumeOf(roots, file);
            boolean sourceRemovable = sourceVolume != null && removable(context, sourceVolume);
            String root = sourceVolume == null ? null : sourceVolume.getPath();
            Fs.Stat stat = null;
            Journal.PathKind kind = copy ? Journal.PathKind.COPY : Journal.PathKind.RENAME;
            try {
                if (sourceVolume == null) throw new IOException("Unknown source volume: " + file);
                requireCanonical(file.getParentFile());
                stat = FS.lstat(file.getPath());
                if (stat == null) throw new Fs.SourceChanged(path);
                if (!copy && (!sourceVolume.equals(volume) || (parent != null && parent.device != stat.device))) {
                    kind = Journal.PathKind.COPY_MOVE;
                }
                if (stat.type != Fs.Type.FILE && stat.type != Fs.Type.DIRECTORY) {
                    items.add(new Journal.Source(path, root, sourceRemovable, kind, stat,
                            VerifiedCopy.Reason.TOP_LEVEL_LINK.name()));
                } else {
                    items.add(new Journal.Source(path, root, sourceRemovable, kind, FS, stat, treeLimit));
                }
            } catch (IOException e) {
                String reason = VerifiedCopy.reason(e).name();
                DiagLog.e(AREA, "Cannot plan " + path + " (" + reason + ")", e);
                items.add(new Journal.Source(path, root, sourceRemovable, kind, stat, reason));
            }
        }
        return journal(context).begin(copy ? "COPY" : "CUT", folder, volumePath, removable, parent, items);
    }

    /**
     * Trash folders that an unfinished journal item may still need: the id of the one recovery may still move it to,
     * and the name of the one its source sits in (a restore that was cut short). Call on the file executor. Throws when the journal cannot be read, so a
     * caller that deletes trash can stop instead of guessing.
     */
    public static Set<String> busyTrashIds(Context context) throws IOException {
        Set<String> busy = new HashSet<>();
        for (Journal.Job job : journal(context).read()) {
            for (Journal.Item item : job.items) {
                if (item.phase.terminal() && job.finished()) continue;
                busy.add(item.trashId);
                String holder = TrashStore.opFolderOf(item.source);
                if (holder != null) busy.add(holder);
            }
        }
        return busy;
    }

    public static void fail(Journal.Item item, String reason) {
        JournalPaste.fail(item, reason, mounted(item));
    }

    /** Whether both volumes of the item are mounted. */
    public static boolean mounted(Journal.Item item) {
        return mounted(item.job.volume) && mounted(item.sourceVolume);
    }

    private static File volumeOf(List<File> roots, File path) {
        File best = null;
        for (File root : roots) {
            if (path.toPath().startsWith(root.toPath())
                    && (best == null || root.getPath().length() > best.getPath().length())) best = root;
        }
        return best;
    }

    private static boolean removable(Context context, File root) {
        StorageVolume volume = context.getSystemService(StorageManager.class).getStorageVolume(root);
        return volume == null ? !root.equals(Environment.getExternalStorageDirectory()) : volume.isRemovable();
    }

    private static boolean mounted(String path) {
        if (path == null) return false;
        if (RoutedFs.isRemote(path)) return SmbPlaces.reachable(path);
        try {
            String state = Environment.getExternalStorageState(new File(path));
            return Environment.MEDIA_MOUNTED.equals(state) || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state);
        } catch (IllegalArgumentException e) {
            return false;
        }
    }

    private static void requireCanonical(File file) throws IOException {
        if (file == null || !file.isAbsolute() || !file.equals(file.getCanonicalFile())) {
            throw new IOException("Linked or non-canonical path: " + file);
        }
    }

    /** Called on the file executor, as the first job after initialization. */
    public static void start(Context app) {
        try {
            Clipboard.Legacy migrated = Clipboard.migrateInterrupted(app);
            legacy = migrated.remaining;
            legacyUnreported = migrated.unreported;
            recover(app, false, job -> RoutedFs.isRemote(job.volume), new HashSet<>());
            if (!unfinishedShares.isEmpty()) checkServers(app, new ArrayList<>(unfinishedShares));
        } catch (Throwable t) {
            DiagLog.e(AREA, "Startup recovery failed", t);
        }
    }

    /** Asks the servers of unfinished items off the file executor, so no paste waits for one that is switched off. */
    private static void checkServers(Context app, List<String> shares) {
        Thread thread = new Thread(() -> {
            Set<String> offline = new HashSet<>();
            for (String share : shares) if (!SmbPlaces.deleted(share) && !SmbPlaces.reachable(share)) offline.add(share);
            TabMove.fileExecutor().execute(() -> {
                try {
                    recover(app, false, job -> !RoutedFs.isRemote(job.volume), offline);
                } catch (Throwable t) {
                    DiagLog.e(AREA, "Server recovery failed", t);
                }
            });
        }, "filesplus-smb-recovery");
        thread.setDaemon(true);
        thread.start();
    }

    /** Before another paste to a share: finish what an interrupted one left there. File executor only. */
    static void settle(Context app, String destination) {
        try {
            String share = SmbPlaces.root(destination);
            if (unfinishedShares.contains(share)) recover(app, false, job -> !share.equals(job.volume), new HashSet<>());
        } catch (Throwable t) {
            DiagLog.e(AREA, "Cannot recover before the paste", t);
        }
    }

    /** A paste ended; items that recovery has to finish on a server are remembered. File executor only. */
    public static void ended(Journal.Job job) {
        if (RoutedFs.isRemote(job.volume) && !job.finished()) unfinishedShares.add(job.volume);
    }

    /** @param offline shares known not to answer; a share is asked at most once per run. */
    private static List<Journal.Job> recover(Context app, boolean manual, Predicate<Journal.Job> skip,
                                             Set<String> offline) throws IOException {
        Journal log = journal(app);
        List<Journal.Job> jobs = new Recovery(FS, log, new Recovery.Access() {
            @Override public boolean skip(Journal.Job job) { return skip.test(job); }
            @Override public String gone(String volume) {
                return RoutedFs.isRemote(volume) && SmbPlaces.deleted(volume) ? "CONNECTION_DELETED" : null;
            }
            @Override public boolean mounted(String volume) {
                if (offline.contains(volume)) return false;
                boolean mounted = OperationJournal.mounted(volume);
                if (!mounted && RoutedFs.isRemote(volume)) offline.add(volume);
                return mounted;
            }
            @Override public void checkPaths(Journal.Item item) throws IOException {
                File source = new File(item.source);
                boolean inside = source.toPath().startsWith(new File(item.sourceVolume).toPath());
                if (RoutedFs.isRemote(item.job.destination)) {
                    inside &= SmbPlaces.root(item.job.destination).equals(item.job.volume);
                } else {
                    File destination = new File(item.job.destination);
                    inside &= destination.toPath().startsWith(new File(item.job.volume).toPath());
                    requireCanonical(destination);
                }
                if (!inside) throw new IOException("Operation path outside its recorded volume");
                requireCanonical(source.getParentFile());
            }
            @Override public void scan(Journal.Item item) { TabMove.scanRecovered(app, item); }
            @Override public void log(String message, Throwable error) { DiagLog.e(AREA, message, error); }
        }).run(manual);
        unfinishedShares.clear();
        for (Journal.Job job : jobs) {
            if (!RoutedFs.isRemote(job.volume)) continue;
            for (Journal.Item item : job.items) {
                if (!item.phase.terminal() && item.attempts < 3) unfinishedShares.add(job.volume);
            }
        }
        // Toast only recovery results written since the last toast. Already reported items stay listed in
        // Diagnostics; a later attempt writes a newer record and so counts again.
        android.content.SharedPreferences prefs = app.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long marker = prefs.getLong(KEY_TOASTED, 0);
        if (marker > System.currentTimeMillis()) marker = 0; // The clock went back: report once more.
        long newest = marker;
        int rolledBack = 0;
        int pending = 0;
        int attention = 0;
        for (Journal.Job job : jobs) {
            for (Journal.Item item : job.items) {
                if (item.recoveryAt <= marker) continue;
                newest = Math.max(newest, item.recoveryAt);
                if ("ROLLED_BACK".equals(item.recovery)) rolledBack++;
                // A server that is off is ordinary, and its items end by themselves once it answers: Diagnostics only.
                else if ("PENDING_VOLUME".equals(item.recovery)) pending += RoutedFs.isRemote(job.volume) ? 0 : 1;
                else if ("NEEDS_ATTENTION".equals(item.recovery) || "RETRY".equals(item.recovery)
                        || "FAILED".equals(item.recovery)) attention++;
            }
        }
        if (!manual) {
            attention += legacyUnreported;
            legacyUnreported = 0;
        }
        if (rolledBack + pending + attention > 0) toast(app, rolledBack, pending, attention);
        if (newest != prefs.getLong(KEY_TOASTED, 0) && !prefs.edit().putLong(KEY_TOASTED, newest).commit()) {
            DiagLog.e(AREA, "Cannot store the recovery toast marker", null);
        }
        return jobs;
    }

    private static void toast(Context app, int rolledBack, int pending, int attention) {
        boolean ja = "ja".equals(app.getResources().getConfiguration().getLocales().get(0).getLanguage());
        String notes = ja ? "取り消し " + rolledBack + "、保留 " + pending + "、要確認 " + attention
                : "Rolled back " + rolledBack + ", pending " + pending + ", check " + attention;
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                Toast.makeText(app, notes + (ja ? "\n設定 → FilesPlus → 診断"
                        : "\nSettings → FilesPlus → Diagnostics"), Toast.LENGTH_LONG).show();
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot show recovery summary", t);
            }
        });
    }

    public static final class Info {
        public final String log;
        public final String unfinished;
        public final String summary;

        Info(String log, String unfinished, String summary) {
            this.log = log;
            this.unfinished = unfinished;
            this.summary = summary;
        }
    }

    public static void diagnostics(Context app, boolean japanese, boolean retry, Consumer<Info> callback) {
        TabMove.fileExecutor().execute(() -> {
            Info info;
            try {
                List<Journal.Job> jobs = retry ? retryAll(app) : journal(app).read();
                info = report(jobs, japanese);
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot read operation diagnostics", t);
                String error = japanese ? "操作の記録を取得できません。" : "Operation records unavailable.";
                info = new Info(error, error, error);
            }
            try {
                callback.accept(info);
            } catch (Throwable t) {
                DiagLog.e(AREA, "Cannot show operation diagnostics", t);
            }
        });
    }

    private static List<Journal.Job> retryAll(Context app) throws IOException {
        for (Journal.Job job : journal(app).read()) {
            if (RoutedFs.isRemote(job.volume) && !job.finished()) SmbPlaces.retry(job.volume);
        }
        return recover(app, true, job -> false, new HashSet<>());
    }

    private static Info report(List<Journal.Job> jobs, boolean ja) {
        StringBuilder log = new StringBuilder();
        StringBuilder details = new StringBuilder();
        int rolled = 0;
        int complete = 0;
        int pending = 0;
        int attention = 0;
        int running = 0;
        for (int i = 0; i < jobs.size(); i++) {
            Journal.Job job = jobs.get(i);
            if (i < 200) appendJob(log, job, ja);
            for (Journal.Item item : job.items) {
                String outcome = item.recovery;
                if ("ROLLED_BACK".equals(outcome)) rolled++;
                else if ("COMPLETED".equals(outcome)) complete++;
                else if ("PENDING_VOLUME".equals(outcome)) pending++;
                else if ("NEEDS_ATTENTION".equals(outcome) || "RETRY".equals(outcome) || "FAILED".equals(outcome)) attention++;
                else if (!job.finished() && item.phase != Journal.Phase.DONE
                        && item.phase != Journal.Phase.FAILED && item.phase != Journal.Phase.ROLLED_BACK) {
                    outcome = "UNFINISHED";
                    running++;
                }
                if (outcome == null) continue;
                details.append(outcomeLabel(outcome, ja)).append("  ").append(item.source).append(" → ")
                        .append(SmbPlaces.readable(item.target() == null ? job.destination : item.target()));
                if (item.reason != null) details.append("  ").append(item.reason);
                details.append('\n');
            }
        }
        for (String line : legacy) details.append(ja ? "旧バージョンの中断記録  " : "Legacy interrupted paste  ")
                .append(line).append('\n');
        attention += legacy.size();
        String empty = ja ? "記録なし" : "No records";
        String summary = details.length() == 0 ? empty : ja
                ? "取り消し " + rolled + "・完了 " + complete + "・保留（未接続） " + pending
                        + "・要確認 " + attention + "・未完了 " + running
                : "Rolled back " + rolled + " · Completed " + complete + " · Pending (not connected) "
                        + pending + " · Needs attention " + attention + " · Unfinished " + running;
        return new Info(log.length() == 0 ? empty : log.toString(),
                details.length() == 0 ? empty : summary + "\n\n" + details, summary);
    }

    private static String outcomeLabel(String outcome, boolean ja) {
        switch (outcome) {
            case "ROLLED_BACK": return ja ? "取り消し" : "Rolled back";
            case "COMPLETED": return ja ? "完了" : "Completed";
            case "PENDING_VOLUME": return ja ? "保留（未接続）" : "Pending (not connected)";
            case "NEEDS_ATTENTION": case "FAILED": return ja ? "要確認" : "Needs attention";
            case "RETRY": return ja ? "回復待ち" : "Waiting to retry";
            default: return ja ? "未完了" : "Unfinished";
        }
    }

    private static void appendJob(StringBuilder log, Journal.Job job, boolean ja) {
        String mode = "CUT".equals(job.mode) ? (ja ? "切り取り" : "Cut") : (ja ? "コピー" : "Copy");
        log.append(mode).append("  ").append(job.items.size()).append(ja ? " 件" : " item(s)").append("  ");
        Set<String> kinds = new java.util.LinkedHashSet<>();
        Set<String> sources = new java.util.LinkedHashSet<>();
        Set<String> states = new java.util.LinkedHashSet<>();
        long bytes = 0;
        for (Journal.Item item : job.items) {
            boolean cross = item.pathKind == Journal.PathKind.COPY_MOVE
                    || !job.volume.equals(item.sourceVolume);
            kinds.add((item.folder ? (ja ? "フォルダ" : "folder") : (ja ? "ファイル" : "file"))
                    + " / " + (cross ? (ja ? "ボリューム間" : "cross volume") : (ja ? "同じボリューム" : "same volume")));
            String source = new File(item.source).getParent();
            if (source != null) sources.add(source);
            states.add(item.recovery != null ? item.recovery : item.phase.name());
            if (item.phase == Journal.Phase.DONE && item.pathKind != Journal.PathKind.RENAME) bytes += item.bytes();
        }
        log.append(String.join(", ", kinds)).append('\n').append(String.join(", ", sources))
                .append(" → ").append(SmbPlaces.readable(job.destination)).append('\n').append(String.join(", ", states));
        long elapsed = Math.max(0, (job.ended == 0 ? System.currentTimeMillis() : job.ended) - job.started);
        log.append(String.format(Locale.ROOT, "  %d ms  %.2f MB/s", elapsed, elapsed == 0 ? 0 : bytes / (1000.0 * elapsed)));
        for (Journal.Item item : job.items) {
            if (item.reason != null) log.append('\n').append(item.source).append("  ").append(item.reason);
        }
        log.append("\n\n");
    }
}

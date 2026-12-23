package app.filesplus.extension.diag;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Build;
import android.os.Environment;
import android.os.Handler;
import android.os.Looper;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.browse.LocalFolders;
import app.filesplus.extension.move.MoveQueue;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.Journal;
import app.filesplus.extension.ops.LocalFs;
import app.filesplus.extension.ops.SafetyFolders;
import app.filesplus.extension.ops.SafetyReport;
import app.filesplus.extension.ops.SafetyScenes;

import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.Random;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Diagnostics "Safety test" (DESIGN 10.13): measures this phone's storage and checks that the paste engine and
 * MediaStore behave on it as the design expects. Runs on a thread of its own, touches only the folders it makes
 * and never the real journal, trash, clipboard or history.
 */
public final class SafetyTest {
    private static final String AREA = "safety";
    private static final String PREFS = "filesplus_safety";
    private static final int MB = 1024 * 1024;
    private static final int SPEED_MB = 32;
    private static final long MIN_FREE = 256L * MB;
    private static final AtomicBoolean RUNNING = new AtomicBoolean();

    public enum Start { STARTED, RUNNING, PASTING }

    private SafetyTest() {}

    private static final class Volume {
        final String root;
        final String label;
        final boolean removable;
        boolean madePictures;
        boolean usable;

        Volume(String root, String label, boolean removable) {
            this.root = root;
            this.label = label;
            this.removable = removable;
        }
    }

    /** {@code done} gets the report on the main thread. The report is also kept, see {@link #lastReport}. */
    public static Start start(Context context, boolean japanese, Consumer<String> done) {
        Context app = context.getApplicationContext();
        if (MoveQueue.pasting()) return Start.PASTING;
        if (!RUNNING.compareAndSet(false, true)) return Start.RUNNING;
        try {
            new Thread(() -> {
                SafetyReport report = new SafetyReport(japanese);
                try {
                    SafetyScenes.log = (message, error) -> DiagLog.i(AREA, message + (error == null ? "" : ": " + error));
                    run(app, report);
                } catch (Throwable t) {
                    DiagLog.e(AREA, "Safety test stopped", t);
                    report.check(report.tr("予想外の例外", "unexpected exception"), false, t.toString());
                }
                String text = report.text();
                DiagLog.i(AREA, "Safety test:\n" + text);
                app.getSharedPreferences(PREFS, Context.MODE_PRIVATE).edit()
                        .putLong("at", System.currentTimeMillis()).putString("counts", report.counts())
                        .putString("text", text).apply();
                RUNNING.set(false);
                new Handler(Looper.getMainLooper()).post(() -> done.accept(text));
            }, "ModKit-safety-test").start();
        } catch (Throwable t) {
            RUNNING.set(false);
            throw t;
        }
        return Start.STARTED;
    }

    /** Date and counts of the last run, or null. */
    public static String lastSummary(Context context, boolean japanese) {
        if (RUNNING.get()) return japanese ? "テスト中…" : "Testing…";
        SharedPreferences prefs = context.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
        long at = prefs.getLong("at", 0);
        return at == 0 ? null : new SimpleDateFormat("yyyy-MM-dd HH:mm", Locale.ROOT).format(new Date(at))
                + "  " + prefs.getString("counts", "");
    }

    /** The whole report of the last run, or null. */
    public static String lastReport(Context context) {
        return context.getSharedPreferences(PREFS, Context.MODE_PRIVATE).getString("text", null);
    }

    private static void run(Context app, SafetyReport report) throws Exception {
        LocalFs fs = new LocalFs();
        String id = SafetyFolders.runId(System.currentTimeMillis(), new Random().nextInt());
        report.info(report.tr("端末", "device"), Build.MANUFACTURER + " " + Build.MODEL + ", Android "
                + Build.VERSION.RELEASE + " (API " + Build.VERSION.SDK_INT + "), "
                + report.tr("全ファイルの権限 ", "all-files access ")
                + (Build.VERSION.SDK_INT < Build.VERSION_CODES.R || Environment.isExternalStorageManager()));
        List<Volume> volumes = volumes(app, report);
        cleanLeftovers(app, fs, volumes, report);
        try {
            for (Volume volume : volumes) prepare(fs, volume, id, report);
            for (Volume volume : volumes) if (volume.usable) speed(fs, volume, id, report);
            checks(app, fs, volumes, id, report);
        } finally {
            cleanUp(app, fs, volumes, id, report);
        }
    }

    private static List<Volume> volumes(Context app, SafetyReport report) throws IOException {
        List<Volume> volumes = new ArrayList<>();
        StorageManager manager = app.getSystemService(StorageManager.class);
        for (File root : LocalFolders.roots(app)) {
            boolean first = volumes.isEmpty();
            StorageVolume volume = manager.getStorageVolume(root);
            volumes.add(new Volume(root.getPath(), first ? report.tr("内部 ", "internal ") : root.getName() + " ",
                    volume == null ? !first : volume.isRemovable()));
        }
        return volumes;
    }

    /** What an earlier run could not remove because its process was stopped. */
    private static void cleanLeftovers(Context app, Fs fs, List<Volume> volumes, SafetyReport report) {
        int removed = 0;
        for (Volume volume : volumes) {
            try {
                List<String> folders = SafetyFolders.leftovers(fs, volume.root);
                for (String folder : folders) {
                    SafetyFolders.Removal removal = SafetyFolders.remove(fs, volume.root, folder);
                    removed += removal.removed;
                    reportKept(removal, report);
                }
                SafetyMedia.removeRows(app, fs, volume.root);
            } catch (Exception e) {
                DiagLog.e(AREA, "Cannot remove the leftovers on " + volume.root, e);
                report.check(volume.label + report.tr("前回の残りの片付け", "removing the leftovers"), false, e.toString());
            }
        }
        if (removed > 0) {
            report.info(report.tr("前回の残りを片付けた", "leftovers of an earlier run removed"),
                    removed + report.tr(" 件", ""));
        }
    }

    /** Files someone else put into a test folder are never deleted; the user is told where they are. */
    private static void reportKept(SafetyFolders.Removal removal, SafetyReport report) {
        if (removal.kept.isEmpty()) return;
        report.check(report.tr("テストの一時フォルダに、テストが作っていないものがあるので残した",
                "kept what the test did not make in its temporary folder"), false, removal.kept.toString());
    }

    private static void prepare(Fs fs, Volume volume, String id, SafetyReport report) {
        try {
            long free = fs.freeSpace(volume.root);
            report.info(volume.label + report.tr("の場所", "volume").trim(), volume.root
                    + report.tr("、空き ", ", free ") + free / MB + " MB");
            if (free < MIN_FREE) {
                report.skip(volume.label.trim(), report.tr("空きが 256 MB 未満", "less than 256 MB free"));
                return;
            }
            SafetyFolders.createHidden(fs, volume.root, id);
            volume.madePictures = SafetyFolders.createVisible(fs, volume.root, id);
            volume.usable = true;
        } catch (IOException | RuntimeException e) {
            DiagLog.e(AREA, "Cannot prepare " + volume.root, e);
            report.skip(volume.label.trim(), report.tr("書き込めない: ", "cannot write: ") + e);
        }
    }

    /** #13. Random data, made outside the measured time. */
    private static void speed(Fs fs, Volume volume, String id, SafetyReport report) {
        String name = volume.label + "#13 " + report.tr("速さ", "speed");
        try {
            String path = fs.child(SafetyFolders.hidden(fs, volume.root, id), "speed.bin");
            byte[] block = new byte[MB];
            Random random = new Random();
            MessageDigest digest = MessageDigest.getInstance("SHA-256");
            long writing = 0;
            long hashing = 0;
            try (Fs.Writer out = fs.createExclusive(path)) {
                for (int i = 0; i < SPEED_MB; i++) {
                    random.nextBytes(block);
                    long at = System.nanoTime();
                    out.write(block, MB);
                    writing += System.nanoTime() - at;
                    at = System.nanoTime();
                    digest.update(block, 0, MB);
                    hashing += System.nanoTime() - at;
                }
                long at = System.nanoTime();
                out.sync();
                writing += System.nanoTime() - at;
            }
            byte[] written = digest.digest();
            Fs.Stat stat = fs.lstat(path);
            long reading = 0;
            try (InputStream in = fs.openRead(path, stat, false)) {
                for (;;) {
                    long at = System.nanoTime();
                    int count = in.read(block);
                    reading += System.nanoTime() - at;
                    if (count <= 0) break;
                    digest.update(block, 0, count);
                }
            }
            report.info(name, report.tr("書き ", "write ") + rate(writing) + report.tr("、読み ", ", read ") + rate(reading)
                    + report.tr("（キャッシュ込み）、SHA-256 ", " (cached), SHA-256 ") + rate(hashing));
            report.check(name + report.tr(": 読み直した中身が一致", ": reads back the same"),
                    MessageDigest.isEqual(written, digest.digest()), null);
            fs.unlink(path);
        } catch (Exception e) {
            DiagLog.e(AREA, "Speed on " + volume.root, e);
            report.check(name, false, e.toString());
        }
    }

    private static String rate(long nanos) {
        return String.format(Locale.ROOT, "%.0f MB/s", SPEED_MB * 1e9 / Math.max(1, nanos));
    }

    private static void checks(Context app, Fs fs, List<Volume> volumes, String id, SafetyReport report) {
        Volume internal = volumes.get(0);
        if (!internal.usable) {
            report.skip(report.tr("貼り付けの部品と MediaStore（SD カードの分も）", "paste engine and MediaStore (SD card too)"),
                    report.tr("内部ストレージに書けない", "internal storage is not usable"));
            return;
        }
        Volume second = null;
        for (Volume volume : volumes.subList(1, volumes.size())) if (volume.usable && second == null) second = volume;
        SafetyScenes.Place first = place(fs, internal, id);
        Journal journal = new Journal(fs, fs.child(first.work, "journal"), id, System::currentTimeMillis);
        byte[] content = new byte[3 * MB + 17];
        new Random().nextBytes(content);
        SafetyScenes.run(fs, first, second == null ? null : place(fs, second, id), journal, content, report);

        SafetyMedia media = new SafetyMedia(app, fs, journal, report);
        for (Volume volume : volumes) {
            if (!volume.usable) continue;
            SafetyScenes.Place place = place(fs, volume, id);
            String visible = SafetyFolders.visible(fs, volume.root, id);
            media(report, volume.label + "#11", () -> media.reservation(place, visible, volume.label));
            media(report, volume.label + "#12", () -> media.trash(visible, volume.label));
            media(report, volume.label + "#14", () -> media.hidden(volume.root, visible, place.work, volume.label));
        }
    }

    private interface Check { void run() throws Exception; }

    private static void media(SafetyReport report, String name, Check check) {
        try {
            check.run();
        } catch (Exception e) {
            DiagLog.e(AREA, "Safety test " + name, e);
            report.check(name, false, e.toString());
        }
    }

    private static SafetyScenes.Place place(Fs fs, Volume volume, String id) {
        return new SafetyScenes.Place(volume.root, SafetyFolders.hidden(fs, volume.root, id), volume.removable);
    }

    private static void cleanUp(Context app, Fs fs, List<Volume> volumes, String id, SafetyReport report) {
        for (Volume volume : volumes) {
            String name = volume.label + report.tr("後片付け: 残りなし", "cleanup: nothing left");
            String problem = null;
            try {
                Fs.Stat root = fs.lstat(volume.root);
                if (root == null || root.type != Fs.Type.DIRECTORY) problem = "";
            } catch (IOException e) {
                problem = "";
            }
            if (problem != null) {
                report.check(name, false, report.tr("ボリュームが外れた。残りは、つなぎ直して次のテストを始めたときに消す",
                        "the volume is gone; the next test removes the rest once it is back"));
                continue;
            }
            // Each step on its own: one that fails must not keep the others from running.
            for (String folder : new String[]{SafetyFolders.visible(fs, volume.root, id),
                    SafetyFolders.hidden(fs, volume.root, id)}) {
                try {
                    reportKept(SafetyFolders.remove(fs, volume.root, folder), report);
                    if (fs.lstat(folder) != null) problem = folder;
                } catch (Exception e) {
                    DiagLog.e(AREA, "Cannot remove " + folder, e);
                    problem = e.toString();
                }
            }
            try {
                SafetyFolders.finish(fs, volume.root, volume.madePictures);
            } catch (Exception e) {
                DiagLog.e(AREA, "Cannot remove the empty parents on " + volume.root, e);
                problem = e.toString();
            }
            try {
                int rows = SafetyMedia.removeRows(app, fs, volume.root);
                if (rows > 0) problem = rows + " MediaStore row(s)";
            } catch (Exception e) {
                DiagLog.e(AREA, "Cannot remove the rows on " + volume.root, e);
                problem = e.toString();
            }
            report.check(name, problem == null, problem);
        }
    }
}

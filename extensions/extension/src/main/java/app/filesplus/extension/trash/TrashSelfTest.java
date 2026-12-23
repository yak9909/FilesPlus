package app.filesplus.extension.trash;

import android.content.Context;
import android.os.Environment;

import app.filesplus.extension.ops.TrashStore;

import org.json.JSONObject;

import java.io.File;
import java.io.FileOutputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.UUID;
import java.util.function.Consumer;

/**
 * Diagnostics "Trash self test": real files on internal storage. Builds its own trash folders
 * ({@code .FilesPlus/trash/selftest-*}) and originals ({@code FilesPlusTrashTest-*}), checks restore (missing
 * parent, name clash, a folder out of the protected trash), the permanent delete (a file added after the plan
 * stays) and the expiry rule, then removes everything it made. Real trash entries are never touched.
 */
final class TrashSelfTest {
    private static final long DAY = 24L * 60 * 60 * 1000;

    private TrashSelfTest() {}

    /** The body runs on the reader thread; every change it checks goes through the file thread, as in real use. */
    static void run(Context app, Consumer<String> done) {
        TrashActions.read(() -> {
            String report;
            try {
                report = body(app);
            } catch (Throwable t) {
                report = "Trash self test: ERROR " + t;
            }
            String text = report;
            TrashActions.main(() -> done.accept(text));
        });
    }

    private static final class Report {
        final StringBuilder out = new StringBuilder();
        int failed;
        void check(String name, boolean ok) {
            if (!ok) failed++;
            out.append(ok ? "PASS " : "FAIL ").append(name).append('\n');
        }
    }

    private static String body(Context app) throws Exception {
        Report r = new Report();
        File root = Environment.getExternalStorageDirectory();
        String tag = UUID.randomUUID().toString().replace("-", "").substring(0, 8);
        File work = new File(root, "FilesPlusTrashTest-" + tag);
        File trash = new File(new File(root, ".FilesPlus"), "trash");
        List<File> made = new ArrayList<>();
        try {
            if (!work.mkdirs() || !(trash.isDirectory() || trash.mkdirs())) throw new IllegalStateException("cannot prepare");
            long now = System.currentTimeMillis();

            // 1. A folder whose original parent no longer exists.
            File original1 = new File(new File(work, "gone"), "Fold");
            File op1 = op(trash, tag, 1, made);
            File item1 = new File(op1, "Fold");
            mkdir(item1);
            write(new File(item1, "a.txt"), "a");
            manifest(op1, original1, item1, true, now);

            // 2. A file whose original name is taken now.
            File original2 = new File(work, "f.txt");
            write(original2, "newer");
            File op2 = op(trash, tag, 2, made);
            File item2 = new File(op2, "f.txt");
            write(item2, "older");
            manifest(op2, original2, item2, false, now);

            List<String> ids = new ArrayList<>();
            Collections.addAll(ids, op1.getName(), op2.getName());
            String[] text = new String[1];
            await(done -> TrashActions.restore(app, root, ids, value -> { text[0] = value; done.run(); }));
            r.check("restore: folder back with its file", new File(original1, "a.txt").isFile());
            r.check("restore: missing parent recreated", original1.getParentFile().isDirectory());
            r.check("restore: taken name kept", "newer".equals(read(original2)));
            r.check("restore: clash renamed to f (1).txt", "older".equals(read(new File(work, "f (1).txt"))));
            r.check("restore: op folders removed", !op1.exists() && !op2.exists());
            r.check("restore: toast text counts 2 and 1 renamed", text[0] != null && text[0].contains("2") && text[0].contains("1"));

            // 2b. Readable name, one photo of a folder, then the rest into the same folder.
            File original4 = new File(new File(work, "pics"), "Trip");
            File op4 = op(trash, tag, 4, made);
            File item4 = new File(op4, "Trip");
            mkdir(item4);
            write(new File(item4, "a.txt"), "a");
            write(new File(item4, "b.txt"), "old b");
            manifest(op4, original4, item4, true, now);
            int named = TrashStore.tidyNames(TrashActions.FS, TrashActions.fresh(root,
                    Collections.singletonList(op4.getName())), Collections.emptySet(), TrashActions::shortStamp, () -> false);
            TrashStore.Entry trip = TrashActions.fresh(root, Collections.singletonList(op4.getName())).get(0);
            made.add(new File(trip.opDir));
            r.check("names: readable, still found by its id", named == 1 && trip.problem == null
                    && trip.dirName.startsWith("Trip (") && !op4.exists());
            await(done -> TrashActions.restoreParts(app, root, trip.dirName, Collections.singletonList("Trip/a.txt"),
                    value -> done.run()));
            r.check("part: only that file is back", "a".equals(read(new File(original4, "a.txt")))
                    && !new File(original4, "b.txt").exists() && new File(trip.itemPath, "b.txt").isFile());
            write(new File(original4, "b.txt"), "new b");
            await(done -> TrashActions.restore(app, root, Collections.singletonList(trip.dirName), value -> done.run()));
            r.check("merge: the rest joins the same folder", "new b".equals(read(new File(original4, "b.txt")))
                    && "old b".equals(read(new File(original4, "b (1).txt"))) && !new File(work, "pics/Trip (1)").exists());
            r.check("merge: trash folder removed", !new File(trip.opDir).exists());

            // 3. Permanent delete keeps what arrived after the plan.
            File op3 = op(trash, tag, 3, made);
            File item3 = new File(op3, "Del");
            mkdir(item3);
            write(new File(item3, "x.txt"), "x");
            write(new File(item3, "y.txt"), "y");
            manifest(op3, new File(work, "Del"), item3, true, now - 40 * DAY);
            List<TrashStore.Entry> entries = TrashActions.fresh(root, Collections.singletonList(op3.getName()));
            TrashStore.DeletePlan plan = TrashStore.planDelete(TrashActions.FS, root.getPath(), entries);
            r.check("delete: plan accepted", plan.refused == null && plan.files == 2);
            write(new File(item3, "late.txt"), "late");
            TrashStore.DeletePlan confirmed = plan;
            await(done -> TrashActions.delete(app, root, confirmed, value -> done.run()));
            r.check("delete: planned files gone", !new File(item3, "x.txt").exists() && !new File(item3, "y.txt").exists());
            r.check("delete: late file kept with its op folder", new File(item3, "late.txt").isFile() && op3.isDirectory());

            // 4. Expiry under the current rule, on this test's own entries only.
            entries = TrashActions.fresh(root, Collections.singletonList(op3.getName()));
            r.check("expiry: 40-day-old entry is due at 30 days",
                    TrashStore.expired(entries, now, 30, Collections.emptySet()).size() == 1);
            r.check("expiry: not due at 60 days", TrashStore.expired(entries, now, 60, Collections.emptySet()).isEmpty());
        } finally {
            for (File op : made) deleteTree(op);
            deleteTree(work);
        }
        r.check("cleanup: nothing left", !work.exists());
        r.out.append(r.failed == 0 ? "Trash self test: ALL PASS" : "Trash self test: FAILED " + r.failed);
        return r.out.toString();
    }

    /** Starts an action whose callback (on the main thread) runs {@code done}, and waits up to a minute for it. */
    private static void await(Consumer<Runnable> action) throws Exception {
        java.util.concurrent.CountDownLatch latch = new java.util.concurrent.CountDownLatch(1);
        action.accept(latch::countDown);
        if (!latch.await(60, java.util.concurrent.TimeUnit.SECONDS)) throw new IllegalStateException("timed out");
    }

    private static File op(File trash, String tag, int n, List<File> made) {
        File op = new File(trash, "selftest-" + tag + "-" + n);
        mkdir(op);
        made.add(op);
        return op;
    }

    private static void manifest(File op, File original, File item, boolean folder, long at) throws Exception {
        JSONObject json = new JSONObject();
        json.put("version", 1);
        json.put("opId", op.getName());
        json.put("kind", folder ? "folder" : "file");
        json.put("originalPath", original.getPath());
        json.put("name", original.getName());
        json.put("trashedPath", item.getPath());
        json.put("fileCount", 1);
        json.put("totalBytes", 1);
        json.put("trashedAt", at);
        write(new File(op, "manifest.json"), json.toString(2));
    }

    private static void mkdir(File dir) {
        if (!dir.mkdirs() && !dir.isDirectory()) throw new IllegalStateException("cannot create " + dir);
    }

    private static void write(File file, String text) throws Exception {
        try (FileOutputStream out = new FileOutputStream(file)) {
            out.write(text.getBytes(StandardCharsets.UTF_8));
        }
    }

    private static String read(File file) throws Exception {
        if (!file.isFile()) return null;
        return new String(java.nio.file.Files.readAllBytes(file.toPath()), StandardCharsets.UTF_8);
    }

    /** Only for this test's own folders. */
    private static void deleteTree(File file) {
        if (!file.exists()) return;
        File[] children = file.isDirectory() && !java.nio.file.Files.isSymbolicLink(file.toPath()) ? file.listFiles() : null;
        if (children != null) for (File child : children) deleteTree(child);
        file.delete();
    }
}

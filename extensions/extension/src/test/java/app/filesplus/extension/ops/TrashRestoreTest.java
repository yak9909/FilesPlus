package app.filesplus.extension.ops;

import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;

/** JVM self-test for {@link TrashRestore} and the readable names of {@link TrashStore} (DESIGN 5.12.5). */
public final class TrashRestoreTest {
    private static final String VOL = "/vol";
    private static final String TRASH = VOL + "/.FilesPlus/trash";
    private static final Set<String> NONE = Collections.emptySet();
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failures.add(name);
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }

    private static void manifest(TrashStoreTest.MemFs fs, String id, String original, String leaf) {
        fs.file(TRASH + "/" + id + "/manifest.json", "{\"opId\":\"" + id + "\",\"kind\":\"folder\",\"originalPath\":\""
                + original + "\",\"name\":\"" + original.substring(original.lastIndexOf('/') + 1) + "\",\"trashedPath\":\""
                + TRASH + "/" + id + "/" + leaf + "\",\"trashedAt\":1000}");
    }

    /** Trip: a.jpg, b.jpg, sub/c.jpg, sub/d.jpg, empty/ from /vol/DCIM/Trip. */
    private static TrashStoreTest.MemFs trip() {
        TrashStoreTest.MemFs fs = new TrashStoreTest.MemFs();
        fs.dirs(TRASH + "/op1/Trip/sub");
        fs.dir(TRASH + "/op1/Trip/empty");
        for (String f : new String[]{"a.jpg", "b.jpg", "sub/c.jpg", "sub/d.jpg"}) fs.file(TRASH + "/op1/Trip/" + f, "old " + f);
        manifest(fs, "op1", VOL + "/DCIM/Trip", "Trip");
        fs.dirs(VOL + "/DCIM");
        return fs;
    }

    private static TrashStore.Entry only(Fs fs) throws IOException { return TrashStore.list(fs, VOL).get(0); }

    private static String text(TrashStoreTest.MemFs fs, String path) throws IOException {
        if (!fs.has(path)) return null;
        byte[] bytes = new byte[4096];
        try (java.io.InputStream in = fs.openRead(path, fs.lstat(path), false)) {
            return new String(bytes, 0, Math.max(0, in.read(bytes)), StandardCharsets.UTF_8);
        }
    }

    /** {@code broken} cannot be renamed, {@code far} answers EXDEV, {@code race} runs after a name was reserved. */
    private static final class OddFs extends TrashStoreTest.MemFs {
        final Set<String> broken = new HashSet<>();
        final Set<String> far = new HashSet<>();
        Runnable race;
        int lists;
        final List<String> steps = new ArrayList<>();
        String badSync;
        String badRmdir;
        @Override public void syncDirectory(String folder) throws IOException {
            steps.add("sync " + folder);
            if (folder.equals(badSync)) throw new IOException("sync");
        }
        @Override public void rmdir(String path) throws IOException {
            if (path.equals(badRmdir)) throw new IOException("rmdir");
            super.rmdir(path);
        }
        @Override public void rename(String from, String to) throws IOException {
            String name = from.substring(from.lastIndexOf('/') + 1);
            if (broken.contains(name)) throw new IOException("broken " + name);
            if (far.remove(name)) throw new Fs.CrossDevice(null);
            steps.add("rename");
            super.rename(from, to);
        }
        @Override public List<String> list(String folder, int limit) {
            lists++;
            return super.list(folder, limit);
        }
        @Override public Writer createExclusive(String path) throws IOException {
            Writer made = super.createExclusive(path);
            if (race == null) return made;
            Stat reserved = made.stat();
            Runnable r = race;
            race = null;
            r.run();
            return new Writer() {
                @Override public Stat stat() { return reserved; }
                @Override public void write(byte[] buffer, int count) {}
                @Override public void sync() {}
                @Override public void close() {}
            };
        }
    }

    private static OddFs odd() {
        OddFs fs = new OddFs();
        fs.nodes.putAll(trip().nodes);
        fs.inode = 1000;
        fs.dirs(VOL + "/DCIM/Trip");
        return fs;
    }

    /** Like the journaled move: one call per folder, "name (1)" on a clash, {@code stuck} stays. */
    private static final class Moves implements TrashRestore.Mover {
        final TrashStoreTest.MemFs fs;
        final Set<String> stuck = new HashSet<>();
        final List<String> folders = new ArrayList<>();
        final List<String> reserved = new ArrayList<>();
        @Override public void reserving(String source, String target) { reserved.add(source + " -> " + target); }
        Moves(TrashStoreTest.MemFs fs) { this.fs = fs; }
        @Override public void move(List<String> sources, String folder) throws IOException {
            folders.add(folder);
            for (String source : sources) {
                String name = source.substring(source.lastIndexOf('/') + 1);
                if (stuck.contains(name)) continue;
                boolean dir = fs.lstat(source).type == Fs.Type.DIRECTORY;
                String target = folder + "/" + name;
                for (int n = 1; fs.has(target); n++) target = folder + "/" + VerifiedCopy.candidate(name, dir, n);
                fs.rename(source, target);
            }
        }
    }

    private static TrashRestore.Outcome part(TrashStoreTest.MemFs fs, Moves moves, String... relative) throws IOException {
        TrashStore.Entry entry = only(fs);
        List<String> sources = new ArrayList<>();
        for (String r : relative) sources.add(r.isEmpty() ? entry.itemPath : entry.itemPath + "/" + r);
        String folder = TrashRestore.originalFolder(entry, sources.get(0));
        TrashRestore.ensureFolders(fs, VOL, folder);
        TrashRestore.Outcome outcome = new TrashRestore.Outcome();
        TrashRestore.back(fs, sources, folder, moves, outcome);
        TrashRestore.prune(fs, entry, sources.get(0).substring(0, sources.get(0).lastIndexOf('/')));
        return outcome;
    }

    public static void main(String[] args) throws Exception {
        names();
        parts();
        files();
        if (!failures.isEmpty()) {
            System.out.println("Trash restore: FAILED " + failures);
            System.exit(1);
        }
        System.out.println("Trash restore: ALL PASS (" + checks + " checks)");
    }

    private static void names() throws Exception {
        TrashStoreTest.MemFs fs = trip();
        fs.dirs(TRASH + "/op2/Trip");
        manifest(fs, "op2", VOL + "/Other/Trip", "Trip");
        fs.dirs(TRASH + "/op3/.hid");
        manifest(fs, "op3", VOL + "/.hid", ".hid");
        fs.dirs(TRASH + "/op4/Busy");
        manifest(fs, "op4", VOL + "/Busy", "Busy");
        fs.dirs(TRASH + "/op5");
        check("names: stops when asked", TrashStore.tidyNames(fs, TrashStore.list(fs, VOL), NONE, at -> "x", () -> true) == 0
                && fs.has(TRASH + "/op1/Trip"));
        int n = TrashStore.tidyNames(fs, TrashStore.list(fs, VOL), new HashSet<>(Arrays.asList("op4")), at -> "12-23 08.15", () -> false);
        check("names: three renamed", n == 3);
        check("names: readable", fs.has(TRASH + "/Trip (12-23 08.15)/Trip/a.jpg"));
        check("names: same name and minute gets (2)", fs.has(TRASH + "/Trip (12-23 08.15) (2)/Trip"));
        check("names: dot name is not hidden", fs.has(TRASH + "/hid (12-23 08.15)/.hid"));
        check("names: busy and broken entries stay", fs.has(TRASH + "/op4/Busy") && fs.has(TRASH + "/op5"));
        List<TrashStore.Entry> all = TrashStore.list(fs, VOL);
        TrashStore.Entry renamed = TrashStore.find(all, "op1");
        check("names: found by the old id", renamed != null && renamed.dirName.equals("Trip (12-23 08.15)"));
        check("names: sound after the rename", renamed.problem == null && fs.has(renamed.itemPath)
                && TrashStore.restoreProblem(renamed, VOL) == null);
        check("names: found by the folder name", TrashStore.find(all, "Trip (12-23 08.15)") == renamed);
        check("names: unknown id", TrashStore.find(all, "nope") == null);
        check("names: second run does nothing", TrashStore.tidyNames(fs, all, new HashSet<>(Arrays.asList("op4")), at -> "x", () -> false) == 0);
        check("names: busy id still blocks the expiry", TrashStore.expired(Collections.singletonList(renamed),
                Long.MAX_VALUE / 2, 7, new HashSet<>(Arrays.asList("op1"))).isEmpty());
        check("names: busy folder blocks the expiry", TrashStore.expired(Collections.singletonList(renamed),
                Long.MAX_VALUE / 2, 7, new HashSet<>(Arrays.asList(renamed.dirName))).isEmpty());
        TrashStore.DeletePlan plan = TrashStore.planDelete(fs, VOL, Collections.singletonList(renamed));
        TrashStore.executeDelete(fs, VOL, plan);
        check("names: a renamed entry can be deleted", plan.refused == null && !fs.has(renamed.opDir));

        fs.dirs(TRASH + "/op6/copy");
        fs.file(TRASH + "/op6/manifest.json", text(fs, TRASH + "/op4/manifest.json"));
        TrashStore.Entry foreign = TrashStore.find(TrashStore.list(fs, VOL), "op6");
        check("names: a copied manifest does not point into the other folder", foreign.itemPath == null
                || foreign.itemPath.startsWith(TRASH + "/op6/"));
        check("names: two entries with one id are ambiguous unless named", TrashStore.find(TrashStore.list(fs, VOL), "op4")
                .dirName.equals("op4"));
        String longName = String.join("", Collections.nCopies(90, "\u65c5"));
        String label = TrashStore.label(longName, "12-23 08.15", 12);
        check("names: at most 255 bytes", label.getBytes(StandardCharsets.UTF_8).length <= 255
                && label.endsWith(" (12-23 08.15) (12)") && label.startsWith("\u65c5\u65c5"));
        String emoji = TrashStore.label(String.join("", Collections.nCopies(80, "\ud83d\ude00")), "12-23 08.15", 1);
        check("names: never cuts a character", !Character.isHighSurrogate(emoji.charAt(emoji.indexOf(" (") - 1)));
        check("names: only dots", TrashStore.label("...", "s", 1).equals("_ (s)"));
        check("op folder of a source", "op1".equals(TrashStore.opFolderOf(TRASH + "/op1/Trip/a.jpg"))
                && TrashStore.opFolderOf(TRASH + "/op1") == null && TrashStore.opFolderOf(VOL + "/a/b") == null);
    }

    private static void parts() throws Exception {
        TrashStoreTest.MemFs fs = trip();
        Moves moves = new Moves(fs);
        TrashStore.tidyNames(fs, TrashStore.list(fs, VOL), NONE, at -> "s", () -> false);
        TrashRestore.Outcome one = part(fs, moves, "a.jpg");
        check("part: photo back, folder made again", "old a.jpg".equals(text(fs, VOL + "/DCIM/Trip/a.jpg")));
        check("part: counted, the rest stays", one.gone.size() == 1 && one.renamed == 0
                && fs.has(TRASH + "/Trip (s)/Trip/b.jpg") && fs.has(TRASH + "/Trip (s)/manifest.json"));
        fs.file(VOL + "/DCIM/Trip/b.jpg", "newer");
        fs.dirs(VOL + "/DCIM/Trip/sub");
        fs.file(VOL + "/DCIM/Trip/sub/c.jpg", "newer c");
        moves.folders.clear();
        TrashRestore.Outcome rest = part(fs, moves, "");
        check("merge: into the one folder", !fs.has(VOL + "/DCIM/Trip (1)") && fs.has(VOL + "/DCIM/Trip/sub/d.jpg")
                && fs.has(VOL + "/DCIM/Trip/empty"));
        check("merge: nothing overwritten", "newer".equals(text(fs, VOL + "/DCIM/Trip/b.jpg"))
                && "old b.jpg".equals(text(fs, VOL + "/DCIM/Trip/b (1).jpg"))
                && "newer c".equals(text(fs, VOL + "/DCIM/Trip/sub/c.jpg"))
                && "old sub/c.jpg".equals(text(fs, VOL + "/DCIM/Trip/sub/c (1).jpg")));
        check("merge: counts", rest.gone.size() == 1 && rest.renamed == 2);
        check("merge: only the folder needs the journaled move", moves.folders.equals(Arrays.asList(VOL + "/DCIM/Trip")));
        check("merge: op folder gone", TrashStore.list(fs, VOL).isEmpty());

        OddFs halfFs = odd();
        fs = halfFs;
        moves = new Moves(fs);
        halfFs.broken.add("d.jpg");
        fs.dirs(VOL + "/DCIM/Trip/sub");
        TrashRestore.Outcome half = part(fs, moves, "");
        check("half: not counted as restored", half.gone.isEmpty());
        check("half: the stuck file and its manifest stay", fs.has(TRASH + "/op1/Trip/sub/d.jpg")
                && fs.has(TRASH + "/op1/manifest.json") && fs.has(VOL + "/DCIM/Trip/sub/c.jpg"));
        halfFs.broken.clear();
        check("half: a second try finishes", part(fs, moves, "").gone.size() == 1 && TrashStore.list(fs, VOL).isEmpty());

        fs = trip();
        moves = new Moves(fs);
        part(fs, moves, "sub/c.jpg", "sub/d.jpg");
        check("prune: emptied folder leaves the trash", !fs.has(TRASH + "/op1/Trip/sub") && fs.has(TRASH + "/op1/Trip/empty"));
        part(fs, moves, "a.jpg", "b.jpg", "empty");
        check("prune: after the last child the op folder is gone", !fs.has(TRASH + "/op1") && fs.has(VOL + "/DCIM/Trip/empty"));

        fs = trip();
        moves = new Moves(fs);
        fs.file(VOL + "/DCIM/Trip", "a file");
        TrashRestore.Outcome beside = part(fs, moves, "");
        check("clash: a file in the way gives (1)", beside.renamed == 1 && fs.has(VOL + "/DCIM/Trip (1)/a.jpg"));

        fs = trip();
        moves = new Moves(fs);
        fs.link(VOL + "/DCIM/Trip");
        part(fs, moves, "");
        check("clash: a link is not merged into", fs.has(VOL + "/DCIM/Trip (1)/a.jpg"));
        fs = trip();
        fs.link(VOL + "/DCIM/Trip");
        boolean stopped = false;
        try { part(fs, new Moves(fs), "a.jpg"); } catch (IOException expected) { stopped = true; }
        check("part: never through a link", stopped && fs.has(TRASH + "/op1/Trip/a.jpg"));

        fs = trip();
        fs.file(TRASH + "/op1/Trip/.trashed-9-x.jpg", "x");
        fs.link(TRASH + "/op1/Trip/ln");
        fs.dirs(VOL + "/DCIM/Trip");
        fs.file(VOL + "/DCIM/Trip/.trashed-9-x.jpg", "y");
        moves = new Moves(fs);
        moves.stuck.addAll(Arrays.asList(".trashed-9-x.jpg", "ln"));
        TrashRestore.Outcome refused = part(fs, moves, "");
        check("merge: names the journaled move refuses come along", refused.gone.size() == 1 && refused.renamed == 1
                && fs.has(VOL + "/DCIM/Trip/ln") && "y".equals(text(fs, VOL + "/DCIM/Trip/.trashed-9-x.jpg"))
                && "x".equals(text(fs, VOL + "/DCIM/Trip/.trashed-9-x (1).jpg")));

        TrashStoreTest.MemFs pulled = trip();
        TrashRestore.Outcome none = new TrashRestore.Outcome();
        TrashRestore.back(pulled, Collections.singletonList(TRASH + "/op1/Trip"), VOL + "/DCIM",
                (sources, folder) -> pulled.nodes.clear(), none);
        check("pulled volume: a missing answer is not a restore", none.gone.isEmpty() && none.renamed == 0);

        fs = trip();
        TrashStore.Entry entry = only(fs);
        check("bad path: manifest", TrashRestore.partProblem(entry, VOL, entry.opDir + "/manifest.json") != null);
        check("bad path: the op folder", TrashRestore.partProblem(entry, VOL, entry.opDir) != null);
        check("bad path: dots", TrashRestore.partProblem(entry, VOL, entry.itemPath + "/../x") != null);
        check("bad path: look-alike", TrashRestore.partProblem(entry, VOL, entry.itemPath + "2/x") != null);
        check("good path", TrashRestore.partProblem(entry, VOL, entry.itemPath + "/sub/c.jpg") == null
                && TrashRestore.originalFolder(entry, entry.itemPath + "/sub/c.jpg").equals(VOL + "/DCIM/Trip/sub"));
    }

    /** Files go back with one reserved rename each, without the journal. */
    private static void files() throws Exception {
        String to = VOL + "/DCIM/Trip";
        String from = TRASH + "/op1/Trip";
        OddFs fs = odd();
        Moves moves = new Moves(fs);
        fs.broken.add("a.jpg");
        TrashRestore.Outcome out = part(fs, moves, "");
        check("files: one that fails does not stop the others", fs.has(to + "/b.jpg") && fs.has(to + "/sub/c.jpg")
                && fs.has(to + "/empty") && fs.has(from + "/a.jpg") && fs.has(TRASH + "/op1/manifest.json"));
        check("files: the failure is told, nothing counts", out.error != null && out.gone.isEmpty() && out.renamed == 0);
        check("files: no empty file is left behind", !fs.has(to + "/a.jpg"));
        check("files: moved pairs for the media scan", out.from.equals(Arrays.asList(from + "/b.jpg"))
                && out.to.equals(Arrays.asList(to + "/b.jpg")));

        OddFs raced = odd();
        raced.race = () -> raced.file(to + "/a.jpg", "someone else");
        part(raced, new Moves(raced), "a.jpg");
        check("files: a name written after it was reserved is kept", "someone else".equals(text(raced, to + "/a.jpg"))
                && "old a.jpg".equals(text(raced, to + "/a (1).jpg")));

        fs = odd();
        fs.file(to + "/A.JPG", "upper");
        out = part(fs, new Moves(fs), "a.jpg");
        check("files: a name that differs only in case is taken", fs.has(to + "/a (1).jpg") && out.renamed == 1);

        fs = odd();
        moves = new Moves(fs);
        fs.far.add("a.jpg");
        out = part(fs, moves, "a.jpg", "b.jpg");
        check("files: another mount goes to the journaled move", moves.folders.equals(Arrays.asList(to))
                && "old a.jpg".equals(text(fs, to + "/a.jpg")) && fs.has(to + "/b.jpg") && out.gone.size() == 2
                && out.renamed == 0 && out.error == null);

        OddFs pulled = odd();
        pulled.race = () -> pulled.nodes.clear();
        out = new TrashRestore.Outcome();
        boolean stopped = false;
        try {
            TrashRestore.back(pulled, Arrays.asList(from + "/a.jpg", from + "/b.jpg"), to, new Moves(pulled), out);
        } catch (IOException expected) { stopped = true; }
        check("files: stops when the volume is pulled", stopped && out.gone.isEmpty());

        fs = odd();
        moves = new Moves(fs);
        part(fs, moves, "a.jpg");
        check("leftover: the name is noted before it is made", moves.reserved.equals(Arrays.asList(from + "/a.jpg -> " + to + "/a.jpg")));
        long now = fs.lstat(to + "/a.jpg").mtime.toMillis();
        fs.file(to + "/b.jpg", "");
        check("leftover: an empty name of a cut-short restore goes", TrashRestore.clearLeftover(fs, from + "/b.jpg", to + "/b.jpg", now)
                && !fs.has(to + "/b.jpg"));
        fs.file(to + "/b.jpg", "mine");
        check("leftover: a file with content stays", !TrashRestore.clearLeftover(fs, from + "/b.jpg", to + "/b.jpg", now)
                && fs.has(to + "/b.jpg"));
        fs.file(to + "/b.jpg", "");
        check("leftover: an older empty file stays", !TrashRestore.clearLeftover(fs, from + "/b.jpg", to + "/b.jpg", now + 60_000)
                && fs.has(to + "/b.jpg"));
        check("leftover: a restored empty file stays", !TrashRestore.clearLeftover(fs, from + "/gone.jpg", to + "/b.jpg", now)
                && fs.has(to + "/b.jpg"));
        fs.touch(to + "/b.jpg", now + 60_000);
        check("leftover: a much newer empty file stays", !TrashRestore.clearLeftover(fs, from + "/b.jpg", to + "/b.jpg", now)
                && fs.has(to + "/b.jpg"));
        check("leftover: nothing there", !TrashRestore.clearLeftover(fs, from + "/b.jpg", to + "/none", now));

        fs = odd();
        out = part(fs, new Moves(fs), "a.jpg", "b.jpg");
        check("sync: once per folder, the new place first", out.gone.size() == 2
                && fs.steps.equals(Arrays.asList("rename", "rename", "sync " + to, "sync " + from)));
        fs = odd();
        fs.badSync = to;
        out = part(fs, new Moves(fs), "a.jpg");
        check("sync: not counted as restored when it fails", out.gone.isEmpty() && out.error != null);

        fs = odd();
        fs.dirs(to + "/sub");
        fs.dirs(from + "/zz");
        fs.file(from + "/zz/z.jpg", "z");
        fs.dirs(to + "/zz");
        fs.badRmdir = from + "/sub";
        out = part(fs, new Moves(fs), "");
        check("merge: a folder that fails does not stop the next", fs.has(to + "/zz/z.jpg") && out.error != null
                && out.gone.isEmpty());

        fs = odd();
        for (int i = 0; i < 300; i++) fs.file(from + "/f" + i, "x");
        fs.lists = 0;
        out = part(fs, new Moves(fs), "");
        check("files: the folders are not listed again for every file", out.gone.size() == 1 && fs.lists < 40);
    }
}

package app.filesplus.extension.ops;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;

/** JVM self-test for {@link PasteUndo} (DESIGN 5.14). Compile with TrashStoreTest (it supplies MemFs). */
public final class PasteUndoTest {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        captureSkipsUnfinished();
        captureCopyMode();
        changedDestinationSkipped();
        missingDestinationSkipped();
        replacedDestinationSkipped();
        folderContentChangeStillReady();
        staleToken();
        forgetOnlyMatching();
        System.out.println(checks + " checks");
        if (failures.isEmpty()) System.out.println("ALL PASS");
        else {
            for (String f : failures) System.out.println("FAIL " + f);
            System.exit(1);
        }
    }

    private static void check(boolean ok, String what) {
        checks++;
        if (!ok) failures.add(what);
    }

    private static TrashStoreTest.MemFs fs() {
        TrashStoreTest.MemFs fs = new TrashStoreTest.MemFs();
        fs.dirs("/vol/dst");
        fs.dirs("/vol/src");
        return fs;
    }

    private static PasteUndo.Candidate done(PasteUndo.Kind kind, String source, String target) {
        return new PasteUndo.Candidate(kind, true, source, target, "/vol", "op-0");
    }

    private static void captureSkipsUnfinished() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        List<PasteUndo.Candidate> all = Arrays.asList(
                done(PasteUndo.Kind.RENAME, "/vol/src/a.txt", "/vol/dst/a.txt"),
                new PasteUndo.Candidate(PasteUndo.Kind.RENAME, false, "/vol/src/b.txt", "/vol/dst/b.txt", "/vol", "op-1"),
                new PasteUndo.Candidate(PasteUndo.Kind.RENAME, true, "/vol/src/c.txt", null, "/vol", "op-2"));
        PasteUndo.Record record = PasteUndo.capture(fs, "job1", "/vol/dst", all);
        check(record != null && record.entries.size() == 1, "captureSkipsUnfinished: one entry");
        check(record != null && "job1".equals(record.token), "captureSkipsUnfinished: token");
        check(record != null && record.entries.get(0).targetStat != null, "captureSkipsUnfinished: stat kept");
        List<PasteUndo.Candidate> none = Arrays.asList(
                new PasteUndo.Candidate(PasteUndo.Kind.COPY, false, "/vol/src/b.txt", "/vol/dst/b.txt", "/vol", "op-1"));
        check(PasteUndo.capture(fs, "job2", "/vol/dst", none) == null, "captureSkipsUnfinished: nothing -> null");
    }

    private static void captureCopyMode() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        PasteUndo.Record record = PasteUndo.capture(fs, "j", "/vol/dst",
                Arrays.asList(new PasteUndo.Candidate(PasteUndo.Kind.COPY_MOVE, true, "/sd/src/a.txt", "/vol/dst/a.txt",
                        "/sd", "j-0")));
        PasteUndo.Entry entry = record.entries.get(0);
        check(entry.kind == PasteUndo.Kind.COPY_MOVE, "captureCopyMode: kind");
        check("/sd".equals(entry.sourceVolume) && "j-0".equals(entry.trashOpId), "captureCopyMode: trash op kept");
        check(PasteUndo.kind("COPY", Journal.PathKind.COPY_MOVE) == PasteUndo.Kind.COPY, "kind: COPY mode wins");
        check(PasteUndo.kind("CUT", Journal.PathKind.RENAME) == PasteUndo.Kind.RENAME, "kind: rename");
        check(PasteUndo.kind("CUT", Journal.PathKind.COPY_MOVE) == PasteUndo.Kind.COPY_MOVE, "kind: copy move");
    }

    private static void changedDestinationSkipped() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        fs.file("/vol/dst/b.txt", "b");
        PasteUndo.Record record = PasteUndo.capture(fs, "j", "/vol/dst", Arrays.asList(
                done(PasteUndo.Kind.RENAME, "/vol/src/a.txt", "/vol/dst/a.txt"),
                done(PasteUndo.Kind.RENAME, "/vol/src/b.txt", "/vol/dst/b.txt")));
        fs.resize("/vol/dst/a.txt", 6);
        PasteUndo.Plan plan = PasteUndo.plan(fs, record);
        check(plan.ready.size() == 1 && plan.ready.get(0).target.equals("/vol/dst/b.txt"), "changed: b ready");
        check(plan.changed == 1, "changed: a counted");
    }

    private static void missingDestinationSkipped() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        PasteUndo.Record record = PasteUndo.capture(fs, "j", "/vol/dst",
                Arrays.asList(done(PasteUndo.Kind.COPY, "/vol/src/a.txt", "/vol/dst/a.txt")));
        fs.nodes.remove("/vol/dst/a.txt");
        PasteUndo.Plan plan = PasteUndo.plan(fs, record);
        check(plan.ready.isEmpty() && plan.changed == 1, "missing: counted");
    }

    private static void replacedDestinationSkipped() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        PasteUndo.Record record = PasteUndo.capture(fs, "j", "/vol/dst",
                Arrays.asList(done(PasteUndo.Kind.COPY, "/vol/src/a.txt", "/vol/dst/a.txt")));
        fs.nodes.remove("/vol/dst/a.txt");
        fs.file("/vol/dst/a.txt", "a"); // same size, new inode
        PasteUndo.Plan plan = PasteUndo.plan(fs, record);
        check(plan.ready.isEmpty() && plan.changed == 1, "replaced: counted");
    }

    private static void folderContentChangeStillReady() {
        TrashStoreTest.MemFs fs = fs();
        fs.dir("/vol/dst/F");
        PasteUndo.Record record = PasteUndo.capture(fs, "j", "/vol/dst",
                Arrays.asList(done(PasteUndo.Kind.RENAME, "/vol/src/F", "/vol/dst/F")));
        fs.file("/vol/dst/F/new.txt", "n");
        fs.resize("/vol/dst/F", 7); // a folder's size may change with its contents
        PasteUndo.Plan plan = PasteUndo.plan(fs, record);
        check(plan.ready.size() == 1 && plan.changed == 0, "folder: still ready");
    }

    private static void staleToken() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        List<PasteUndo.Candidate> one = Arrays.asList(done(PasteUndo.Kind.COPY, "/vol/src/a.txt", "/vol/dst/a.txt"));
        PasteUndo.Record a = PasteUndo.capture(fs, "a", "/vol/dst", one);
        PasteUndo.Record b = PasteUndo.capture(fs, "b", "/vol/dst", one);
        PasteUndo.remember(a);
        check(PasteUndo.current("a"), "stale: a current");
        PasteUndo.remember(b);
        check(!PasteUndo.current("a") && PasteUndo.current("b"), "stale: b replaces a");
        PasteUndo.forgetAll();
        check(!PasteUndo.current("b") && PasteUndo.last() == null, "stale: forgetAll");
    }

    private static void forgetOnlyMatching() {
        TrashStoreTest.MemFs fs = fs();
        fs.file("/vol/dst/a.txt", "a");
        PasteUndo.Record b = PasteUndo.capture(fs, "b", "/vol/dst",
                Arrays.asList(done(PasteUndo.Kind.COPY, "/vol/src/a.txt", "/vol/dst/a.txt")));
        PasteUndo.remember(b);
        check(PasteUndo.take("a") == null && PasteUndo.current("b"), "take: other token leaves b");
        check(PasteUndo.take("b") == b && !PasteUndo.current("b"), "take: b once");
        check(PasteUndo.take("b") == null, "take: not twice");
    }
}

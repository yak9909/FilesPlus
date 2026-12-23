package app.filesplus.extension.ops;

import java.io.ByteArrayInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** JVM self-test for the pure part of the safety test (DESIGN 10.13). Run with plain javac/java. */
public final class SafetyTestCoreTest {
    private static final String VOL = "/vol";
    private static final String SD = "/sd";
    private static final String ID = "20261216-120000-0a1b2c";
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    private static final class Node {
        final Fs.Type type;
        final long inode;
        final long device;
        long time = 1_793_000_000_000L;
        byte[] data = new byte[0];

        Node(Fs.Type type, long inode, long device) { this.type = type; this.inode = inode; this.device = device; }
    }

    /** In-memory file system with rename(2) semantics; everything below /sd is another device. */
    private static final class MemFs implements Fs {
        final Map<String, Node> nodes = new TreeMap<>();
        long inode;

        Node put(String path, Type type) {
            Node node = new Node(type, ++inode, path.startsWith(SD) ? 2 : 1);
            nodes.put(path, node);
            return node;
        }
        void dirs(String path) {
            StringBuilder at = new StringBuilder();
            for (String part : path.substring(1).split("/")) {
                at.append('/').append(part);
                if (!nodes.containsKey(at.toString())) put(at.toString(), Type.DIRECTORY);
            }
        }
        void file(String path, String text) { put(path, Type.FILE).data = text.getBytes(StandardCharsets.UTF_8); }
        boolean has(String path) { return nodes.containsKey(path); }
        private Node create(String path, Type type) throws IOException {
            if (nodes.containsKey(path)) throw new FileAlreadyExistsException(path);
            Node parent = nodes.get(path.substring(0, path.lastIndexOf('/')));
            if (parent == null || parent.type != Type.DIRECTORY) throw new IOException("Missing parent: " + path);
            return put(path, type);
        }

        @Override public Stat lstat(String path) {
            Node n = nodes.get(path);
            return n == null ? null : new Stat(n.type, n.data.length, FileTime.fromMillis(n.time), n.inode, n.device);
        }
        @Override public Directory openDirectory(String path, Stat expected) throws IOException {
            if (!expected.sameFile(lstat(path)) || expected.type != Type.DIRECTORY) throw new SourceChanged(path);
            return new Directory() {
                @Override public String path() { return path; }
                @Override public void close() {}
            };
        }
        @Override public Stat mkdir(String path) throws IOException {
            create(path, Type.DIRECTORY);
            return lstat(path);
        }
        @Override public void rmdir(String path) throws IOException {
            Node n = nodes.get(path);
            if (n == null || n.type != Type.DIRECTORY) throw new IOException("Expected directory: " + path);
            if (!list(path).isEmpty()) throw new DirectoryNotEmptyException(path);
            nodes.remove(path);
        }
        @Override public InputStream openRead(String path, Stat expected, boolean checkMtime) throws IOException {
            Stat now = lstat(path);
            if (!(checkMtime ? expected.unchanged(now) : expected.sameFileAndSize(now))) throw new SourceChanged(path);
            return new ByteArrayInputStream(nodes.get(path).data);
        }
        @Override public Writer createExclusive(String path) throws IOException {
            Node node = create(path, Type.FILE);
            return new Writer() {
                @Override public Stat stat() {
                    return new Stat(node.type, node.data.length, FileTime.fromMillis(node.time), node.inode, node.device);
                }
                @Override public void write(byte[] buffer, int count) {
                    int at = node.data.length;
                    node.data = Arrays.copyOf(node.data, at + count);
                    System.arraycopy(buffer, 0, node.data, at, count);
                }
                @Override public void sync() {}
                @Override public void close() {}
            };
        }
        @Override public String child(String folder, String name) { return folder + "/" + name; }
        @Override public List<String> list(String folder) throws IOException { return list(folder, Integer.MAX_VALUE); }
        @Override public List<String> list(String folder, int limit) throws IOException {
            Node n = nodes.get(folder);
            if (n == null || n.type != Type.DIRECTORY) throw new IOException("Listed a non-directory: " + folder);
            List<String> names = new ArrayList<>();
            String prefix = folder + "/";
            for (String path : nodes.keySet()) {
                if (path.startsWith(prefix) && path.indexOf('/', prefix.length()) < 0 && names.size() < limit) {
                    names.add(path.substring(prefix.length()));
                }
            }
            return names;
        }
        @Override public long freeSpace(String folder) { return Long.MAX_VALUE; }
        @Override public void appendJournal(String path, byte[] record) throws IOException {
            Node node = nodes.containsKey(path) ? nodes.get(path) : create(path, Type.FILE);
            int at = node.data.length;
            node.data = Arrays.copyOf(node.data, at + record.length);
            System.arraycopy(record, 0, node.data, at, record.length);
        }
        @Override public void rename(String from, String to) throws IOException {
            Node source = nodes.get(from);
            if (source == null) throw new IOException("Missing source: " + from);
            if (nodes.get(to.substring(0, to.lastIndexOf('/'))).device != source.device) throw new CrossDevice(null);
            if (nodes.containsKey(to) && source.type == Type.DIRECTORY && !list(to).isEmpty()) {
                throw new DirectoryNotEmptyException(to);
            }
            Map<String, Node> moved = new TreeMap<>();
            for (String path : new ArrayList<>(nodes.keySet())) {
                if (path.equals(from) || path.startsWith(from + "/")) {
                    moved.put(to + path.substring(from.length()), nodes.remove(path));
                }
            }
            nodes.putAll(moved);
        }
        @Override public void syncDirectory(String folder) {}
        @Override public void unlink(String path) throws IOException {
            Node n = nodes.get(path);
            if (n == null || n.type == Type.DIRECTORY) throw new IOException("Not a file: " + path);
            nodes.remove(path);
        }
        @Override public void setMtime(String path, FileTime mtime) { nodes.get(path).time = mtime.toMillis(); }
    }

    private static MemFs volumes() {
        MemFs fs = new MemFs();
        fs.dirs(VOL);
        fs.dirs(SD);
        return fs;
    }

    private static SafetyReport scenes(MemFs disk, Fs engine, boolean twoVolumes) throws IOException {
        SafetyFolders.createHidden(disk, VOL, ID);
        SafetyFolders.createHidden(disk, SD, ID);
        SafetyScenes.Place internal = new SafetyScenes.Place(VOL, SafetyFolders.hidden(disk, VOL, ID), false);
        SafetyScenes.Place card = new SafetyScenes.Place(SD, SafetyFolders.hidden(disk, SD, ID), true);
        long[] clock = {1_793_000_000_000L};
        Journal journal = new Journal(disk, internal.work + "/journal", "test", () -> clock[0]++);
        byte[] content = new byte[2 * 1024 * 1024 + 17];
        new Random(7).nextBytes(content);
        SafetyReport report = new SafetyReport(false);
        SafetyScenes.run(engine, internal, twoVolumes ? card : null, journal, content, report);
        return report;
    }

    private static void scenesAllPassWithTwoVolumes() throws Exception {
        MemFs fs = volumes();
        SafetyReport report = scenes(fs, fs, true);
        check("scenesAllPassWithTwoVolumes " + report.text(), report.failed == 0 && report.skipped == 0
                && report.passed >= 10);
        check("scenes stay out of the real trash", !fs.has(VOL + "/.FilesPlus/trash") && !fs.has(SD + "/.FilesPlus/trash"));
    }

    private static void scenesSkipTheMoveWithOneVolume() throws Exception {
        MemFs fs = volumes();
        SafetyReport report = scenes(fs, fs, false);
        check("scenesSkipTheMoveWithOneVolume " + report.text(), report.failed == 0 && report.skipped == 1
                && report.text().contains("SKIP"));
    }

    private static void corruptHitsBothAttempts() throws Exception {
        MemFs disk = volumes();
        disk.file(VOL + "/a.bin", "content");
        disk.dirs(VOL + "/dst");
        HookFs fs = new HookFs(disk);
        fs.corruptReadsOf(path -> path.endsWith(".part"));
        Journal journal = new Journal(disk, VOL + "/journal", "test", () -> 1_793_000_000_000L);
        SafetyScenes.Moved moved = SafetyScenes.transfer(fs, journal, Journal.PathKind.COPY, VOL + "/a.bin", VOL, false,
                VOL + "/dst", VOL, false);
        check("corruptHitsBothAttempts", fs.corrupted == 2 && moved.error instanceof JournalPaste.Failure
                && ((JournalPaste.Failure) moved.error).reason == VerifiedCopy.Reason.HASH_MISMATCH
                && moved.item.phase == Journal.Phase.FAILED && disk.list(VOL + "/dst").isEmpty());
    }

    /** The scenes must be able to fail: an engine whose rename damages the file is reported. */
    private static void sceneFailsWhenTheEngineIsBroken() throws Exception {
        MemFs disk = volumes();
        Fs broken = new HookFs(disk) {
            @Override public void rename(String from, String to) throws IOException {
                super.rename(from, to);
                Node node = disk.nodes.get(to);
                if (node.data.length > 0) node.data[0] ^= 1;
            }
        };
        SafetyReport report = scenes(disk, broken, true);
        check("sceneFailsWhenTheEngineIsBroken", report.failed > 0);
    }

    private static void folderRename() throws Exception {
        MemFs fs = volumes();
        fs.dirs(VOL + "/src/F");
        fs.dirs(VOL + "/dst");
        fs.file(VOL + "/src/F/a.png", "a");
        Journal journal = new Journal(fs, VOL + "/journal", "test", () -> 1_793_000_000_000L);
        SafetyScenes.Moved moved = SafetyScenes.transfer(fs, journal, Journal.PathKind.RENAME, VOL + "/src/F", VOL, false,
                VOL + "/dst", VOL, false);
        check("folderRename", moved.error == null && fs.has(VOL + "/dst/F/a.png") && !fs.has(VOL + "/src/F")
                && moved.item.phase == Journal.Phase.DONE);
    }

    private static void cleanupRemovesOnlyTheRun() throws Exception {
        MemFs fs = volumes();
        fs.dirs(VOL + "/.FilesPlus/trash/op");
        fs.file(VOL + "/.FilesPlus/trash/op/keep", "keep");
        fs.dirs(VOL + "/Pictures");
        fs.file(VOL + "/Pictures/mine.jpg", "mine");
        SafetyFolders.createHidden(fs, VOL, ID);
        boolean made = SafetyFolders.createVisible(fs, VOL, ID);
        String hidden = SafetyFolders.hidden(fs, VOL, ID);
        String visible = SafetyFolders.visible(fs, VOL, ID);
        fs.dirs(hidden + "/copy-to");
        fs.file(hidden + "/copy-to/file.bin", "f");
        fs.file(hidden + "/speed.bin", "f");
        fs.dirs(visible + "/trash");
        fs.file(visible + "/trash/.trashed-1800000000-t.png", "a");
        check("createVisible reports an existing Pictures", !made);
        check("cleanupRemovesOnlyTheRun: counts", SafetyFolders.remove(fs, VOL, hidden).removed == 4
                && SafetyFolders.remove(fs, VOL, visible).removed == 3);
        SafetyFolders.finish(fs, VOL, made);
        check("cleanupRemovesOnlyTheRun: rest stays", fs.has(VOL + "/.FilesPlus/trash/op/keep")
                && fs.has(VOL + "/.FilesPlus/.nomedia") && fs.has(VOL + "/Pictures/mine.jpg")
                && !fs.has(VOL + "/.FilesPlus/selftest") && !fs.has(hidden) && !fs.has(visible));

        MemFs bare = volumes();
        boolean created = SafetyFolders.createVisible(bare, SD, ID);
        SafetyFolders.remove(bare, SD, SafetyFolders.visible(bare, SD, ID));
        SafetyFolders.finish(bare, SD, created);
        check("a Pictures folder the test made goes away", created && !bare.has(SD + "/Pictures"));
        check("removing a missing run is nothing", SafetyFolders.remove(bare, SD, SafetyFolders.visible(bare, SD, ID)).removed == 0);
    }

    private static void cleanupRefusesForeignPaths() throws Exception {
        MemFs fs = volumes();
        fs.dirs(VOL + "/Pictures/FilesPlus-selftest-" + ID);
        fs.dirs(VOL + "/Pictures/FilesPlus-selftest-mine");
        fs.dirs(VOL + "/.FilesPlus/trash/x");
        fs.dirs(VOL + "/DCIM");
        fs.dirs(SD + "/Pictures/FilesPlus-selftest-" + ID);
        int before = fs.nodes.size();
        for (String path : new String[]{VOL, VOL + "/", VOL + "/Pictures", VOL + "/.FilesPlus", VOL + "/.FilesPlus/selftest",
                VOL + "/.FilesPlus/selftest/", VOL + "/.FilesPlus/trash/x", VOL + "/Pictures/../DCIM", VOL + "/DCIM",
                VOL + "/Pictures/FilesPlus-selftest-", VOL + "/Pictures/FilesPlus-selftest-mine",
                VOL + "/Pictures/FilesPlus-selftest-" + ID + "/..", VOL + "/Pictures/FilesPlus-selftest-" + ID + "/",
                SD + "/Pictures/FilesPlus-selftest-" + ID, ""}) {
            boolean refused = false;
            try {
                SafetyFolders.remove(fs, VOL, path);
            } catch (IOException e) {
                refused = true;
            }
            check("cleanupRefusesForeignPaths '" + path + "'", refused && fs.nodes.size() == before);
        }
    }

    private static void cleanupRefusesLinkedParent() throws Exception {
        String[][] cases = {{"/Pictures", "v"}, {"/Pictures/FilesPlus-selftest-" + ID, "v"}, {"/.FilesPlus", "h"},
                {"/.FilesPlus/selftest", "h"}, {"/.FilesPlus/selftest/" + ID, "h"}};
        for (String[] one : cases) {
            MemFs fs = volumes();
            String folder = one[1].equals("v") ? SafetyFolders.visible(fs, VOL, ID) : SafetyFolders.hidden(fs, VOL, ID);
            fs.dirs(folder + "/trash");
            fs.file(folder + "/speed.bin", "f");
            fs.file(folder + "/trash/t.png", "f");
            fs.put(VOL + one[0], Fs.Type.LINK);
            int before = fs.nodes.size();
            boolean refused = false;
            try {
                SafetyFolders.remove(fs, VOL, folder);
            } catch (IOException e) {
                refused = true;
            }
            check("cleanupRefusesLinkedParent " + one[0], refused && fs.nodes.size() == before
                    && SafetyFolders.leftovers(fs, VOL).isEmpty());
        }
    }

    /** I7: whatever the test did not make itself stays, with the folders that lead to it. */
    private static void cleanupKeepsWhatItDidNotMake() throws Exception {
        MemFs fs = volumes();
        SafetyFolders.createVisible(fs, VOL, ID);
        SafetyFolders.createHidden(fs, VOL, ID);
        String visible = SafetyFolders.visible(fs, VOL, ID);
        String hidden = SafetyFolders.hidden(fs, VOL, ID);
        fs.dirs(visible + "/file-to");
        fs.file(visible + "/file-to/a.png", "made");
        fs.file(visible + "/file-to/holiday.jpg", "mine");
        fs.file(visible + "/a.png", "mine, known name in another place");
        fs.put(visible + "/link", Fs.Type.LINK);
        fs.nodes.put(visible + "/mount", new Node(Fs.Type.DIRECTORY, 999, 9));
        fs.nodes.put(visible + "/mount/t.png", new Node(Fs.Type.FILE, 998, 9));
        fs.dirs(visible + "/hide");
        fs.file(visible + "/hide/h.png", "made");
        fs.dirs(hidden + "/hide");
        fs.file(hidden + "/hide/h.png", "made");
        fs.file(hidden + "/hide/late.jpg", "mine, moved along with the folder");
        SafetyFolders.Removal shown = SafetyFolders.remove(fs, VOL, visible);
        SafetyFolders.Removal moved = SafetyFolders.remove(fs, VOL, hidden);
        check("cleanupKeepsWhatItDidNotMake: kept " + shown.kept + moved.kept, shown.kept.equals(Arrays.asList(
                visible + "/a.png", visible + "/file-to/holiday.jpg", visible + "/link", visible + "/mount"))
                && moved.kept.equals(Arrays.asList(hidden + "/hide/late.jpg")));
        check("cleanupKeepsWhatItDidNotMake: still there", fs.has(visible + "/file-to/holiday.jpg")
                && fs.has(visible + "/a.png") && fs.has(visible + "/link") && fs.has(visible + "/mount/t.png")
                && fs.has(hidden + "/hide/late.jpg"));
        check("cleanupKeepsWhatItDidNotMake: own files gone", !fs.has(visible + "/file-to/a.png")
                && !fs.has(visible + "/hide") && !fs.has(hidden + "/hide/h.png"));
    }

    /** The list of own names covers everything the scenes leave, whether they end or break off. */
    private static void cleanupRemovesWhatTheScenesMake() throws Exception {
        MemFs fs = volumes();
        scenes(fs, fs, true);
        String part = SafetyFolders.hidden(fs, SD, ID) + "/copy-to/.filesplus-0123456789abcdef0123456789abcdef-0.part";
        fs.file(part, "stopped");
        boolean clean = true;
        for (String root : new String[]{VOL, SD}) {
            String hidden = SafetyFolders.hidden(fs, root, ID);
            clean &= SafetyFolders.remove(fs, root, hidden).kept.isEmpty() && !fs.has(hidden);
        }
        check("cleanupRemovesWhatTheScenesMake", clean);
    }

    private static void leftoversIgnoreOtherNames() throws Exception {
        MemFs fs = volumes();
        check("leftovers: none without the folders", SafetyFolders.leftovers(fs, VOL).isEmpty());
        SafetyFolders.createHidden(fs, VOL, ID);
        SafetyFolders.createVisible(fs, VOL, ID);
        fs.dirs(VOL + "/Pictures/FilesPlus-selftest-mine");
        fs.dirs(VOL + "/.FilesPlus/selftest/notes");
        fs.file(VOL + "/Pictures/FilesPlus-selftest-20261216-120000-ffffff", "a file");
        fs.put(VOL + "/Pictures/FilesPlus-selftest-20261216-120000-eeeeee", Fs.Type.LINK);
        check("leftoversIgnoreOtherNames", SafetyFolders.leftovers(fs, VOL).equals(Arrays.asList(
                SafetyFolders.hidden(fs, VOL, ID), SafetyFolders.visible(fs, VOL, ID))));
        String id = SafetyFolders.runId(1_793_000_000_000L, -1);
        fs.dirs(VOL + "/.FilesPlus/selftest/" + id);
        check("runId matches the pattern " + id, SafetyFolders.leftovers(fs, VOL).size() == 3 && id.endsWith("-ffffff"));
    }

    private static void ownsOnlyRunFolders() {
        MemFs fs = volumes();
        String visible = VOL + "/Pictures/FilesPlus-selftest-" + ID;
        String hidden = VOL + "/.FilesPlus/selftest/" + ID;
        check("ownsOnlyRunFolders: own", SafetyFolders.owns(fs, VOL, visible) && SafetyFolders.owns(fs, VOL, hidden)
                && SafetyFolders.owns(fs, VOL, visible + "/a/b.png") && SafetyFolders.owns(fs, VOL, hidden + "/a.png"));
        for (String path : new String[]{VOL + "/Pictures/a.png", VOL + "/Pictures/FilesPlus-selftest-mine/a.png",
                VOL + "/.FilesPlus/trash/x/a.png", visible + "x/a.png", visible + "/../a.png", visible + "/a/../../b",
                SD + "/Pictures/FilesPlus-selftest-" + ID + "/a.png", VOL}) {
            check("ownsOnlyRunFolders: foreign " + path, !SafetyFolders.owns(fs, VOL, path));
        }
    }

    private static void trashedExpiryParses() {
        check("trashedExpiryParses", SafetyFolders.trashedExpiry(".trashed-1800000000-a.png", "a.png") == 1_800_000_000L
                && SafetyFolders.trashedExpiry("a.png", "a.png") == -1
                && SafetyFolders.trashedExpiry(".trashed-x-a.png", "a.png") == -1
                && SafetyFolders.trashedExpiry(".trashed-1800000000-b.png", "a.png") == -1);
    }

    private static void reportCounts() {
        SafetyReport r = new SafetyReport(false);
        r.check("a", true, "unused");
        r.check("b", false, "why");
        r.skip("c", "no card");
        r.info("d", "1 MB/s");
        check("reportCounts " + r.text(), r.text().equals("PASS a\nFAIL b  (why)\nSKIP c  (no card)\nINFO d: 1 MB/s\n"
                + "PASS 1 / FAIL 1 / SKIP 1"));
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failures.add(name);
    }

    public static void main(String[] args) throws Exception {
        scenesAllPassWithTwoVolumes();
        scenesSkipTheMoveWithOneVolume();
        corruptHitsBothAttempts();
        sceneFailsWhenTheEngineIsBroken();
        folderRename();
        cleanupRemovesOnlyTheRun();
        cleanupRefusesForeignPaths();
        cleanupRefusesLinkedParent();
        cleanupKeepsWhatItDidNotMake();
        cleanupRemovesWhatTheScenesMake();
        leftoversIgnoreOtherNames();
        ownsOnlyRunFolders();
        trashedExpiryParses();
        reportCounts();
        for (String failure : failures) System.out.println("FAIL " + failure);
        System.out.println(checks + " checks, " + (failures.isEmpty() ? "ALL PASS" : failures.size() + " FAILED"));
        if (!failures.isEmpty()) System.exit(1);
    }
}

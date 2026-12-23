package app.filesplus.extension.ops;

import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.TreeMap;

/** JVM self-test for {@link TrashStore} (DESIGN 5.12.5, 10.6). Run with plain javac/java. */
public final class TrashStoreTest {
    private static final String VOL = "/vol";
    private static final String TRASH = VOL + "/.FilesPlus/trash";
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    private static final class Node {
        final Fs.Type type;
        final long device;
        final long inode;
        byte[] bytes;
        FileTime mtime = FileTime.fromMillis(1000);
        Node(Fs.Type type, long device, long inode, byte[] bytes) {
            this.type = type; this.device = device; this.inode = inode; this.bytes = bytes;
        }
    }

    /** In-memory file system; entries are kept sorted so listings are stable. */
    static class MemFs implements Fs {
        final Map<String, Node> nodes = new TreeMap<>();
        long inode;
        Runnable afterList;

        void put(String path, Type type, long dev, byte[] bytes) { nodes.put(path, new Node(type, dev, ++inode, bytes)); }
        void dir(String path) { put(path, Type.DIRECTORY, 1, new byte[0]); }
        void dirs(String path) {
            StringBuilder at = new StringBuilder();
            for (String part : path.substring(1).split("/")) {
                at.append('/').append(part);
                if (!nodes.containsKey(at.toString())) dir(at.toString());
            }
        }
        void file(String path, String text) { put(path, Type.FILE, 1, text.getBytes(StandardCharsets.UTF_8)); }
        void link(String path) { put(path, Type.LINK, 1, new byte[0]); }
        boolean has(String path) { return nodes.containsKey(path); }
        /** Changes the size in place (same inode), as an edit of the file would. */
        void resize(String path, int size) { nodes.get(path).bytes = new byte[size]; }
        /** An edit in place that keeps the size. */
        void touch(String path, long millis) { nodes.get(path).mtime = FileTime.fromMillis(millis); }

        @Override public Stat lstat(String path) {
            Node n = nodes.get(path);
            return n == null ? null : new Stat(n.type, n.bytes.length, n.mtime, n.inode, n.device);
        }
        @Override public Directory openDirectory(String path, Stat expected) throws IOException {
            Stat current = lstat(path);
            if (current == null || current.type != Type.DIRECTORY || !expected.sameFile(current)) {
                throw new IOException("Not the expected directory " + path);
            }
            return new Directory() {
                @Override public String path() { return path; }
                @Override public void close() {}
            };
        }
        @Override public Stat mkdir(String path) throws IOException {
            if (nodes.containsKey(path)) throw new FileAlreadyExistsException(path);
            dir(path);
            return lstat(path);
        }
        @Override public void rmdir(String path) throws IOException {
            Node n = nodes.get(path);
            if (n == null || n.type != Type.DIRECTORY) throw new IOException("Expected directory: " + path);
            if (!list(path, 1).isEmpty()) throw new DirectoryNotEmptyException(path);
            nodes.remove(path);
        }
        @Override public InputStream openRead(String path, Stat expected, boolean checkMtime) throws IOException {
            Stat actual = lstat(path);
            if (actual == null || !expected.sameFileAndSize(actual)) throw new SourceChanged(path);
            return new ByteArrayInputStream(nodes.get(path).bytes);
        }
        @Override public Writer createExclusive(String path) throws IOException {
            if (nodes.containsKey(path)) throw new FileAlreadyExistsException(path);
            put(path, Type.FILE, 1, new byte[0]);
            Node node = nodes.get(path);
            ByteArrayOutputStream out = new ByteArrayOutputStream();
            return new Writer() {
                @Override public Stat stat() { return lstat(path); }
                @Override public void write(byte[] buffer, int count) { out.write(buffer, 0, count); }
                @Override public void sync() { node.bytes = out.toByteArray(); }
                @Override public void close() { node.bytes = out.toByteArray(); }
            };
        }
        @Override public String child(String folder, String name) { return name.isEmpty() ? folder : folder + "/" + name; }
        @Override public List<String> list(String folder) { return list(folder, Integer.MAX_VALUE); }
        @Override public List<String> list(String folder, int limit) {
            Node n = nodes.get(folder);
            if (n == null || n.type != Type.DIRECTORY) throw new AssertionError("Listed a non-directory: " + folder);
            List<String> result = new ArrayList<>();
            String prefix = folder + "/";
            for (String path : nodes.keySet()) {
                if (path.startsWith(prefix) && path.indexOf('/', prefix.length()) < 0) {
                    result.add(path.substring(prefix.length()));
                    if (result.size() == limit) break;
                }
            }
            if (afterList != null) { Runnable r = afterList; afterList = null; r.run(); }
            return result;
        }
        @Override public long freeSpace(String folder) { return Long.MAX_VALUE; }
        @Override public void rename(String from, String to) throws IOException {
            Node source = nodes.get(from);
            Node taken = nodes.get(to);
            // Like rename(2): a file silently replaces a file.
            if (source == null || (taken != null && (source.type == Type.DIRECTORY || taken.type == Type.DIRECTORY))) {
                throw new IOException("rename " + from + " -> " + to);
            }
            Map<String, Node> moved = new TreeMap<>();
            for (Map.Entry<String, Node> e : nodes.entrySet()) {
                String path = e.getKey();
                if (path.equals(from)) moved.put(to, e.getValue());
                else if (path.startsWith(from + "/")) moved.put(to + path.substring(from.length()), e.getValue());
            }
            nodes.keySet().removeIf(path -> path.equals(from) || path.startsWith(from + "/"));
            nodes.putAll(moved);
        }
        @Override public void syncDirectory(String folder) throws IOException {}
        @Override public void unlink(String path) throws IOException {
            Node n = nodes.get(path);
            if (n == null || n.type == Type.DIRECTORY) throw new IOException("Expected non-directory: " + path);
            nodes.remove(path);
        }
        @Override public void setMtime(String path, FileTime mtime) {}
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failures.add(name);
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }

    /** FolderTrash style: org.json pretty print, slashes escaped. */
    private static String folderTrashManifest(String opId, String original, String trashed, boolean folder, long at) {
        return "{\n  \"version\": 1,\n  \"opId\": \"" + opId + "\",\n  \"kind\": \"" + (folder ? "folder" : "file")
                + "\",\n  \"originalPath\": \"" + original.replace("/", "\\/") + "\",\n  \"name\": \""
                + original.substring(original.lastIndexOf('/') + 1) + "\",\n  \"trashedPath\": \""
                + trashed.replace("/", "\\/") + "\",\n  \"fileCount\": 2,\n  \"totalBytes\": 10,\n  \"trashedAt\": "
                + at + ",\n  \"expiresAt\": " + (at + 30 * DAY) + "\n}";
    }

    /** JournalTrash style: compact. */
    private static String journalManifest(String opId, String original, String trashed, boolean folder, long at) {
        return "{\"version\":1,\"opId\":\"" + opId + "\",\"kind\":\"" + (folder ? "folder" : "file")
                + "\",\"originalPath\":\"" + original + "\",\"name\":\"" + original.substring(original.lastIndexOf('/') + 1)
                + "\",\"trashedPath\":\"" + trashed + "\",\"fileCount\":1,\"totalBytes\":3,\"trashedAt\":" + at
                + ",\"trashedAtIso\":\"x\",\"expiresAt\":0,\"expiresAtIso\":\"x\"}";
    }

    /** One trashed folder Fold (with a/b.txt and c.txt) and one trashed file f.bin. */
    private static MemFs fixture(long now) {
        MemFs fs = new MemFs();
        fs.dirs(TRASH);
        fs.dir(TRASH + "/op1");
        fs.dir(TRASH + "/op1/Fold");
        fs.dir(TRASH + "/op1/Fold/a");
        fs.file(TRASH + "/op1/Fold/a/b.txt", "bbbb");
        fs.file(TRASH + "/op1/Fold/c.txt", "cccccc");
        fs.file(TRASH + "/op1/manifest.json",
                folderTrashManifest("op1", VOL + "/DCIM/Fold", TRASH + "/op1/Fold", true, now - 10 * DAY));
        fs.dir(TRASH + "/op2-0");
        fs.file(TRASH + "/op2-0/f.bin", "fff");
        fs.file(TRASH + "/op2-0/manifest.json",
                journalManifest("op2-0", VOL + "/Download/f.bin", TRASH + "/op2-0/f.bin", false, now - 40 * DAY));
        return fs;
    }

    private static TrashStore.Entry find(List<TrashStore.Entry> all, String opId) {
        for (TrashStore.Entry e : all) if (e.opId.equals(opId)) return e;
        return null;
    }

    private static TrashStore.Entry withOriginal(String original, String name) {
        TrashStore.Entry e = new TrashStore.Entry();
        e.opId = "x";
        e.opDir = TRASH + "/x";
        e.name = name;
        e.itemPath = TRASH + "/x/" + name;
        e.originalPath = original;
        return e;
    }

    public static void main(String[] args) throws Exception {
        long now = 1_800_000_000_000L;

        // ---- shown although hidden (the app hides any path with "/.") ----
        check("shown: the trash folder", TrashStore.shownInTrash(".FilesPlus/trash"));
        check("shown: an op folder", TrashStore.shownInTrash(".FilesPlus/trash/ab12"));
        check("shown: deep inside an op folder", TrashStore.shownInTrash(".FilesPlus/trash/ab12/Fold/x.jpg"));
        check("shown: not .FilesPlus itself", !TrashStore.shownInTrash(".FilesPlus"));
        check("shown: not other .FilesPlus folders", !TrashStore.shownInTrash(".FilesPlus/journal"));
        check("shown: not a prefix look-alike", !TrashStore.shownInTrash(".FilesPlus/trashX/a"));
        check("shown: a dot-name inside the trash stays hidden", !TrashStore.shownInTrash(".FilesPlus/trash/ab12/.nomedia"));
        check("shown: a dot-folder inside the trash stays hidden", !TrashStore.shownInTrash(".FilesPlus/trash/ab12/F/.thumbs/a"));
        check("shown: other case is not ours", !TrashStore.shownInTrash(".filesplus/trash/ab12"));
        check("shown: not below a hidden parent", !TrashStore.shownInTrash(".x/.FilesPlus/trash/a"));
        check("shown: null and empty", !TrashStore.shownInTrash(null) && !TrashStore.shownInTrash(""));

        // ---- list ----
        MemFs fs = fixture(now);
        fs.dir(TRASH + "/op3");                                   // no manifest
        fs.dir(TRASH + "/op4");
        fs.file(TRASH + "/op4/manifest.json", "");                // empty manifest (S5 minor)
        fs.file(TRASH + "/op4/x", "1");
        fs.dir(TRASH + "/op5");
        fs.file(TRASH + "/op5/manifest.json", journalManifest("op5", VOL + "/D/gone", TRASH + "/op5/gone", false, now));
        fs.file(TRASH + "/stray.txt", "s");                       // not an op folder
        List<TrashStore.Entry> all = TrashStore.list(fs, VOL);
        check("trashRoot", TrashStore.trashRoot(fs, VOL).equals(TRASH));
        check("list: one entry per op folder, files ignored", all.size() == 5);
        TrashStore.Entry op1 = find(all, "op1");
        check("list: FolderTrash manifest parsed", op1 != null && op1.problem == null && op1.folder
                && op1.name.equals("Fold") && op1.originalPath.equals(VOL + "/DCIM/Fold")
                && op1.itemPath.equals(TRASH + "/op1/Fold") && op1.trashedAt == now - 10 * DAY
                && op1.fileCount == 2 && op1.totalBytes == 10);
        TrashStore.Entry op2 = find(all, "op2-0");
        check("list: JournalTrash manifest parsed", op2 != null && op2.problem == null && !op2.folder
                && op2.name.equals("f.bin") && op2.originalPath.equals(VOL + "/Download/f.bin"));
        check("list: missing manifest is a problem", find(all, "op3").problem != null);
        check("list: empty manifest is a problem", find(all, "op4").problem != null);
        check("list: missing trashed item is a problem", find(all, "op5").problem != null);
        check("list: no trash folder gives an empty list", TrashStore.list(new MemFs(), VOL).isEmpty());

        // ---- restoreProblem ----
        check("restore: a normal place is fine", TrashStore.restoreProblem(withOriginal(VOL + "/DCIM/a", "a"), VOL) == null);
        check("restore: other volume refused", TrashStore.restoreProblem(withOriginal("/other/DCIM/a", "a"), VOL) != null);
        check("restore: Android refused", TrashStore.restoreProblem(withOriginal(VOL + "/Android/x", "x"), VOL) != null);
        check("restore: .FilesPlus refused", TrashStore.restoreProblem(withOriginal(VOL + "/.FilesPlus/x", "x"), VOL) != null);
        check("restore: .filesplus (case) refused", TrashStore.restoreProblem(withOriginal(VOL + "/.filesplus/x", "x"), VOL) != null);
        check("restore: dot-dot refused", TrashStore.restoreProblem(withOriginal(VOL + "/DCIM/../../etc/x", "x"), VOL) != null);
        check("restore: the volume root itself refused", TrashStore.restoreProblem(withOriginal(VOL, "vol"), VOL) != null);
        check("restore: name differs from the manifest", TrashStore.restoreProblem(withOriginal(VOL + "/DCIM/a", "b"), VOL) != null);
        check("restore: listed problem is kept", TrashStore.restoreProblem(find(all, "op3"), VOL) != null);

        // ---- expiry ----
        TrashStore.Entry young = withOriginal(VOL + "/a", "a");
        young.trashedAt = now - 30 * DAY + 1;
        TrashStore.Entry due = withOriginal(VOL + "/b", "b");
        due.opId = "due";
        due.trashedAt = now - 30 * DAY;
        TrashStore.Entry busy = withOriginal(VOL + "/c", "c");
        busy.opId = "busy";
        busy.trashedAt = now - 90 * DAY;
        TrashStore.Entry broken = withOriginal(VOL + "/d", "d");
        broken.opId = "broken";
        broken.trashedAt = 0;
        broken.problem = "no manifest";
        List<TrashStore.Entry> cands = List.of(young, due, busy, broken);
        List<TrashStore.Entry> exp30 = TrashStore.expired(cands, now, 30, Collections.singleton("busy"));
        check("expiry: exactly 30 days is due, a millisecond less is not", exp30.size() == 1 && exp30.get(0) == due);
        check("expiry: value is trashedAt + days", TrashStore.expiry(due, 7) == due.trashedAt + 7 * DAY);
        TrashStore.Entry eight = withOriginal(VOL + "/e", "e");
        eight.trashedAt = now - 8 * DAY;
        check("expiry: 7-day setting removes an 8-day item",
                TrashStore.expired(List.of(eight), now, 7, Collections.emptySet()).size() == 1);
        check("expiry: 30-day setting keeps an 8-day item",
                TrashStore.expired(List.of(eight), now, 30, Collections.emptySet()).isEmpty());

        // ---- planDelete ----
        fs = fixture(now);
        all = TrashStore.list(fs, VOL);
        TrashStore.DeletePlan plan = TrashStore.planDelete(fs, VOL, List.of(find(all, "op1")));
        check("plan: not refused", plan.refused == null);
        check("plan: counts files and bytes", plan.files == 2 && plan.bytes == 10);
        int b = plan.paths.indexOf(TRASH + "/op1/Fold/a/b.txt");
        int a = plan.paths.indexOf(TRASH + "/op1/Fold/a");
        int fold = plan.paths.indexOf(TRASH + "/op1/Fold");
        check("plan: children come before their parents", b >= 0 && a > b && fold > a);
        check("plan: manifest and op folder are not in the item list",
                !plan.paths.contains(TRASH + "/op1/manifest.json") && !plan.paths.contains(TRASH + "/op1"));
        check("plan: top names list the item's direct children",
                plan.topNames.contains("a") && plan.topNames.contains("c.txt"));

        MemFs linked = fixture(now);
        linked.link(TRASH + "/op1/Fold/to-file");
        linked.link(TRASH + "/op1/Fold/to-dir");
        TrashStore.DeletePlan withLinks = TrashStore.planDelete(linked, VOL, List.of(find(TrashStore.list(linked, VOL), "op1")));
        check("plan: links are counted and deleted themselves", withLinks.refused == null && withLinks.links == 2
                && withLinks.paths.contains(TRASH + "/op1/Fold/to-dir"));

        MemFs mounted = fixture(now);
        mounted.put(TRASH + "/op1/Fold/mnt", Fs.Type.DIRECTORY, 2, new byte[0]);
        mounted.file(TRASH + "/op1/Fold/mnt/other.txt", "o");
        TrashStore.DeletePlan other = TrashStore.planDelete(mounted, VOL, List.of(find(TrashStore.list(mounted, VOL), "op1")));
        check("plan: another mount inside refuses the plan", other.refused != null && other.otherMounts == 1);

        MemFs deep = fixture(now);
        StringBuilder path = new StringBuilder(TRASH + "/op1/Fold");
        for (int i = 0; i < 65; i++) { path.append("/d"); deep.dir(path.toString()); }
        check("plan: depth over 64 refused",
                TrashStore.planDelete(deep, VOL, List.of(find(TrashStore.list(deep, VOL), "op1"))).refused != null);
        MemFs okDepth = fixture(now);
        path = new StringBuilder(TRASH + "/op1/Fold");
        for (int i = 0; i < 63; i++) { path.append("/d"); okDepth.dir(path.toString()); }
        check("plan: depth 64 allowed",
                TrashStore.planDelete(okDepth, VOL, List.of(find(TrashStore.list(okDepth, VOL), "op1"))).refused == null);

        MemFs many = fixture(now);
        for (int i = 0; i < 100_000; i++) many.file(TRASH + "/op1/Fold/m" + i, "");
        check("plan: more than 100,000 entries refused",
                TrashStore.planDelete(many, VOL, List.of(find(TrashStore.list(many, VOL), "op1"))).refused != null);

        TrashStore.Entry escape = find(TrashStore.list(fs, VOL), "op1");
        escape.opDir = VOL + "/DCIM";
        escape.itemPath = VOL + "/DCIM/Fold";
        check("plan: an op folder outside the trash refused",
                TrashStore.planDelete(fs, VOL, List.of(escape)).refused != null);

        // ---- executeDelete ----
        fs = fixture(now);
        all = TrashStore.list(fs, VOL);
        plan = TrashStore.planDelete(fs, VOL, List.of(find(all, "op1"), find(all, "op2-0")));
        int removed = TrashStore.executeDelete(fs, VOL, plan);
        check("delete: everything planned is gone", !fs.has(TRASH + "/op1") && !fs.has(TRASH + "/op2-0") && removed >= 6);
        check("delete: the trash folder itself stays", fs.has(TRASH));

        fs = fixture(now);
        plan = TrashStore.planDelete(fs, VOL, List.of(find(TrashStore.list(fs, VOL), "op1")));
        fs.file(TRASH + "/op1/Fold/a/new.txt", "added later");
        TrashStore.executeDelete(fs, VOL, plan);
        check("delete: a file added after the plan stays", fs.has(TRASH + "/op1/Fold/a/new.txt"));
        check("delete: its folders and the op folder stay", fs.has(TRASH + "/op1/Fold/a") && fs.has(TRASH + "/op1"));
        check("delete: planned files beside it are gone", !fs.has(TRASH + "/op1/Fold/c.txt") && !fs.has(TRASH + "/op1/Fold/a/b.txt"));
        TrashStore.Entry leftover = find(TrashStore.list(fs, VOL), "op1");
        TrashStore.DeletePlan again = TrashStore.planDelete(fs, VOL, List.of(leftover));
        TrashStore.executeDelete(fs, VOL, again);
        check("delete again: a second confirmed delete removes what was kept", !fs.has(TRASH + "/op1"));

        fs = fixture(now);
        fs.nodes.remove(TRASH + "/op2-0/f.bin");
        fs.file(TRASH + "/op2-0/stray.txt", "s");               // item gone, something else left
        TrashStore.Entry broken2 = find(TrashStore.list(fs, VOL), "op2-0");
        TrashStore.DeletePlan strayPlan = TrashStore.planDelete(fs, VOL, List.of(broken2));
        check("plan: a problem op folder plans everything in it but the manifest",
                broken2.problem != null && strayPlan.refused == null && strayPlan.paths.contains(TRASH + "/op2-0/stray.txt"));
        TrashStore.executeDelete(fs, VOL, strayPlan);
        check("delete: a problem op folder is removed completely", !fs.has(TRASH + "/op2-0"));

        fs = fixture(now);
        plan = TrashStore.planDelete(fs, VOL, List.of(find(TrashStore.list(fs, VOL), "op1")));
        fs.nodes.remove(TRASH + "/op1/Fold/c.txt");
        fs.file(TRASH + "/op1/Fold/c.txt", "replaced");
        TrashStore.executeDelete(fs, VOL, plan);
        check("delete: a file replaced after the plan (other inode) stays", fs.has(TRASH + "/op1/Fold/c.txt"));

        linked = fixture(now);
        linked.dirs(VOL + "/Keep");
        linked.file(VOL + "/Keep/precious.txt", "p");
        linked.link(TRASH + "/op1/Fold/to-keep");
        plan = TrashStore.planDelete(linked, VOL, List.of(find(TrashStore.list(linked, VOL), "op1")));
        TrashStore.executeDelete(linked, VOL, plan);
        check("delete: the link is gone, its target is untouched",
                !linked.has(TRASH + "/op1/Fold/to-keep") && linked.has(VOL + "/Keep/precious.txt"));

        TrashStore.DeletePlan refusedPlan = new TrashStore.DeletePlan();
        refusedPlan.refused = "test";
        boolean threw = false;
        try { TrashStore.executeDelete(fs, VOL, refusedPlan); } catch (IOException expected) { threw = true; }
        check("delete: a refused plan is not executed", threw);

        // ---- purge: one refused entry does not block the others (final review I-1) ----
        MemFs purgeFs = fixture(now);
        purgeFs.put(TRASH + "/op1/Fold/mnt", Fs.Type.DIRECTORY, 2, new byte[0]);   // op1 cannot be planned
        List<TrashStore.Entry> purgeDue = TrashStore.list(purgeFs, VOL);
        int[] purged = TrashStore.purge(purgeFs, VOL, purgeDue);
        check("purge: the refused entry stays", purgeFs.has(TRASH + "/op1/Fold/c.txt"));
        check("purge: the other entry is removed", !purgeFs.has(TRASH + "/op2-0"));
        check("purge: counts removed 1, refused 1", purged[0] == 1 && purged[1] == 1);

        // ---- finishRestore ----
        fs = fixture(now);
        TrashStore.Entry restored = find(TrashStore.list(fs, VOL), "op2-0");
        fs.nodes.remove(TRASH + "/op2-0/f.bin");                  // the item was renamed away
        TrashStore.finishRestore(fs, restored);
        check("finishRestore: manifest-only op folder removed", !fs.has(TRASH + "/op2-0"));
        fs = fixture(now);
        restored = find(TrashStore.list(fs, VOL), "op2-0");
        fs.nodes.remove(TRASH + "/op2-0/f.bin");
        fs.file(TRASH + "/op2-0/other", "x");
        TrashStore.finishRestore(fs, restored);
        check("finishRestore: op folder with other content stays", fs.has(TRASH + "/op2-0/other")
                && !fs.has(TRASH + "/op2-0/manifest.json"));

        if (failures.isEmpty()) {
            System.out.println("Trash store: ALL PASS (" + checks + " checks)");
        } else {
            System.out.println("Trash store: FAILED " + failures);
            System.exit(1);
        }
    }
}

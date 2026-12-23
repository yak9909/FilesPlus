package app.filesplus.extension.ops;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.function.BooleanSupplier;
import java.util.function.Function;

/**
 * The FilesPlus trash on one volume (DESIGN 5.12.5, 10.6): {@code <volume>/.FilesPlus/trash/<opId>/} holds one
 * trashed item and its {@code manifest.json}; the folder gets a readable name when the trash is opened. Reading, the restore checks, the expiry rule and the permanent delete
 * (plan first, then delete only what the plan recorded) live here, on top of {@link Fs}, without Android.
 */
public final class TrashStore {
    public static final int MAX_ENTRIES = 100_000;
    public static final int MAX_DEPTH = 64;
    private static final int MAX_MANIFEST = 64 * 1024;
    private static final int TOP_NAMES = 20;
    private static final int MAX_NAME_BYTES = 255;
    private static final long DAY = 24L * 60 * 60 * 1000;
    private static final String MANIFEST = "manifest.json";
    private static final String MANIFEST_TMP = "manifest.json.tmp";

    private TrashStore() {}

    /** One operation folder. {@code problem} is null when the manifest and the trashed item look sound. */
    public static final class Entry {
        /** The operation folder's name now: the op id, or the readable name {@link #tidyNames} gave it. */
        public String dirName;
        /** The id in the manifest (the folder name while there is no readable manifest). */
        public String opId;
        public String opDir;
        public String itemPath;
        public String name;
        public String originalPath;
        public boolean folder;
        public long fileCount;
        public long totalBytes;
        public long trashedAt;
        public String problem;

        @Override public String toString() { return "TrashEntry{" + opId + ", " + originalPath + ", " + problem + "}"; }
    }

    /** What a permanent delete will remove. Only {@link #paths} (children first) and the op folders are touched. */
    public static final class DeletePlan {
        public final List<String> paths = new ArrayList<>();
        public final List<String> opDirs = new ArrayList<>();
        public final Map<String, Fs.Stat> stats = new HashMap<>();
        public final List<String> topNames = new ArrayList<>();
        public long files;
        public long bytes;
        public int links;
        public int otherMounts;
        public String refused;
    }

    /** Whether a name directly in an operation folder is this app's own bookkeeping. */
    public static boolean isManifest(String name) {
        return name.equalsIgnoreCase(MANIFEST) || name.equalsIgnoreCase(MANIFEST_TMP);
    }

    public static String trashRoot(Fs fs, String volumeRoot) {
        return fs.child(fs.child(volumeRoot, ".FilesPlus"), "trash");
    }

    /**
     * Whether a path below its volume root ({@code relative}, no leading slash) is the trash folder or something in
     * it whose own names do not start with a dot. The storage browser hides every path containing "/.", so without
     * this the trash looks empty while "Show hidden files" is off.
     */
    public static boolean shownInTrash(String relative) {
        String base = ".FilesPlus/trash";
        if (relative == null || !relative.startsWith(base)) return false;
        String rest = relative.substring(base.length());
        if (rest.isEmpty()) return true;
        return rest.startsWith("/") && !rest.contains("/.");
    }

    /** The operation folders of the volume's trash, by name. Empty when there is no trash folder. */
    public static List<Entry> list(Fs fs, String volumeRoot) throws IOException {
        String root = trashRoot(fs, volumeRoot);
        Fs.Stat stat = fs.lstat(root);
        if (stat == null || stat.type != Fs.Type.DIRECTORY) return Collections.emptyList();
        List<String> names = new ArrayList<>(fs.list(root));
        Collections.sort(names);
        List<Entry> out = new ArrayList<>();
        for (String name : names) {
            String opDir = fs.child(root, name);
            Fs.Stat dir = fs.lstat(opDir);
            if (dir == null || dir.type != Fs.Type.DIRECTORY) continue;
            Entry entry = new Entry();
            entry.dirName = name;
            entry.opId = name;
            entry.opDir = opDir;
            try {
                readManifest(fs, entry);
            } catch (IOException | RuntimeException error) {
                entry.problem = "unreadable manifest (" + error.getMessage() + ")";
            }
            out.add(entry);
        }
        return out;
    }

    private static void readManifest(Fs fs, Entry entry) throws IOException {
        String path = fs.child(entry.opDir, MANIFEST);
        Fs.Stat stat = fs.lstat(path);
        if (stat == null) { entry.problem = "no manifest"; return; }
        if (stat.type != Fs.Type.FILE || stat.size > MAX_MANIFEST) { entry.problem = "manifest is not a small file"; return; }
        ByteArrayOutputStream bytes = new ByteArrayOutputStream();
        try (InputStream in = fs.openRead(path, stat, false)) {
            byte[] buffer = new byte[4096];
            for (int n; (n = in.read(buffer)) > 0;) bytes.write(buffer, 0, n);
        }
        String text = new String(bytes.toByteArray(), StandardCharsets.UTF_8).trim();
        if (text.isEmpty()) { entry.problem = "empty manifest"; return; }
        Map<String, Object> meta = JournalJson.decode(text);
        String id = string(meta, "opId");
        if (id != null) entry.opId = id;
        entry.name = string(meta, "name");
        entry.originalPath = string(meta, "originalPath");
        entry.itemPath = string(meta, "trashedPath");
        entry.folder = "folder".equals(meta.get("kind"));
        entry.fileCount = number(meta, "fileCount");
        entry.totalBytes = number(meta, "totalBytes");
        entry.trashedAt = number(meta, "trashedAt");
        if (entry.name == null || entry.originalPath == null || entry.itemPath == null || entry.trashedAt <= 0) {
            entry.problem = "manifest misses a field";
            return;
        }
        // The manifest keeps the path of the moment the item was trashed; the folder may have a readable name since.
        String trash = entry.opDir.substring(0, entry.opDir.lastIndexOf('/'));
        String made = fs.child(trash, entry.opId);
        if (!directChild(fs, trash, made) || !directChild(fs, made, entry.itemPath)) {
            entry.itemPath = null;
            entry.problem = "trashed path is outside its folder";
            return;
        }
        entry.itemPath = fs.child(entry.opDir, entry.itemPath.substring(made.length() + 1));
        Fs.Stat item = fs.lstat(entry.itemPath);
        if (item == null) { entry.problem = "trashed item is missing"; return; }
        entry.folder = item.type == Fs.Type.DIRECTORY;
    }

    private static String string(Map<String, Object> meta, String key) {
        Object value = meta.get(key);
        return value instanceof String ? (String) value : null;
    }

    private static long number(Map<String, Object> meta, String key) {
        Object value = meta.get(key);
        return value instanceof Number ? ((Number) value).longValue() : 0;
    }

    private static boolean directChild(Fs fs, String folder, String path) {
        if (path == null || !path.startsWith(folder + "/")) return false;
        String name = path.substring(folder.length() + 1);
        return !name.isEmpty() && name.indexOf('/') < 0 && !name.equals(".") && !name.equals("..")
                && fs.child(folder, name).equals(path);
    }

    private static boolean busy(Entry entry, Set<String> busy) {
        return busy.contains(entry.opId) || busy.contains(entry.dirName);
    }

    /**
     * The entry whose folder has this name now, else the only one whose manifest has this id: a paste's undo and a
     * screen opened before {@link #tidyNames} still know the old name. Null when there is none, or more than one.
     */
    public static Entry find(List<Entry> all, String id) {
        Entry byId = null;
        boolean several = false;
        for (Entry entry : all) {
            if (entry.dirName.equals(id)) return entry;
            if (id.equals(entry.opId)) {
                several = byId != null;
                byId = entry;
            }
        }
        return several ? null : byId;
    }

    /** The name of the operation folder that holds {@code path}, or null when the path is not inside a trash. */
    public static String opFolderOf(String path) {
        String mark = "/.FilesPlus/trash/";
        int at = path == null ? -1 : path.indexOf(mark);
        if (at < 0) return null;
        int from = at + mark.length();
        int to = path.indexOf('/', from);
        return to <= from ? null : path.substring(from, to);
    }

    /**
     * Gives operation folders that still carry their op id a readable name (DESIGN 5.12.5). One rename each; the
     * manifest stays as it is. Skips entries with a problem and those an unfinished job uses ({@code busy}: op ids
     * and folder names). {@code stamp} turns the trash time into text such as "12-23 08.15"; {@code stop} is asked
     * before each one, as renaming a folder with many files can take seconds. Returns how many.
     */
    public static int tidyNames(Fs fs, List<Entry> entries, Set<String> busy, Function<Long, String> stamp,
                                BooleanSupplier stop) throws IOException {
        int renamed = 0;
        for (Entry entry : entries) {
            if (entry.problem != null || !entry.dirName.equals(entry.opId) || busy(entry, busy)) continue;
            if (stop.getAsBoolean()) break;
            String trash = entry.opDir.substring(0, entry.opDir.lastIndexOf('/'));
            String leaf = entry.itemPath.substring(entry.itemPath.lastIndexOf('/') + 1);
            for (int n = 1; n <= 1000; n++) {
                String name = label(leaf, stamp.apply(entry.trashedAt), n);
                String target = fs.child(trash, name);
                if (fs.lstat(target) != null) continue;
                try {
                    fs.rename(entry.opDir, target);
                    renamed++;
                } catch (IOException keepsItsId) {
                    // Still sound and restorable under the id; the next opening tries again.
                }
                break;
            }
        }
        return renamed;
    }

    /** "name (12-23 08.15)", then "name (12-23 08.15) (2)"; not hidden, at most 255 bytes. */
    static String label(String leaf, String stamp, int n) {
        String suffix = " (" + stamp + ")" + (n > 1 ? " (" + n + ")" : "");
        int start = 0;
        while (start < leaf.length() && (leaf.charAt(start) == '.' || leaf.charAt(start) == ' ')) start++;
        String name = start == leaf.length() ? "_" : leaf.substring(start);
        int room = MAX_NAME_BYTES - suffix.getBytes(StandardCharsets.UTF_8).length;
        while (name.getBytes(StandardCharsets.UTF_8).length > room) {
            name = name.substring(0, name.offsetByCodePoints(name.length(), -1));
        }
        return name + suffix;
    }

    /** Null when the entry may be renamed back to its original path, else the reason. */
    public static String restoreProblem(Entry entry, String volumeRoot) {
        if (entry == null) return "no entry";
        if (entry.problem != null) return entry.problem;
        String original = entry.originalPath;
        if (original == null || !original.startsWith(volumeRoot + "/")) return "original place is not on this volume";
        String relative = original.substring(volumeRoot.length() + 1);
        String[] parts = relative.split("/", -1);
        for (String part : parts) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return "original path is not plain";
        }
        String top = parts[0].toLowerCase(Locale.ROOT);
        if (top.equals("android") || top.equals(".filesplus")) return "original place is protected";
        if (!parts[parts.length - 1].equals(entry.name)) return "original name differs from the manifest";
        if (entry.itemPath == null || entry.opDir == null || !entry.itemPath.startsWith(entry.opDir + "/")
                || entry.itemPath.indexOf('/', entry.opDir.length() + 1) >= 0) {
            return "trashed path is outside its folder";
        }
        return null;
    }

    /** The moment the entry expires under the current setting (the manifest's own expiry is not used). */
    public static long expiry(Entry entry, int retentionDays) { return entry.trashedAt + retentionDays * DAY; }

    /** Sound entries whose expiry has passed, skipping operations an unfinished job still uses. */
    public static List<Entry> expired(List<Entry> all, long now, int retentionDays, Set<String> busyOpIds) {
        List<Entry> out = new ArrayList<>();
        for (Entry entry : all) {
            if (entry.problem != null || entry.trashedAt <= 0 || busy(entry, busyOpIds)) continue;
            if (now >= expiry(entry, retentionDays)) out.add(entry);
        }
        return out;
    }

    /** Walks the entries without following links and records what a permanent delete may remove. Reads only. */
    public static DeletePlan planDelete(Fs fs, String volumeRoot, List<Entry> entries) throws IOException {
        DeletePlan plan = new DeletePlan();
        String trash = trashRoot(fs, volumeRoot);
        Fs.Stat root = fs.lstat(trash);
        if (root == null || root.type != Fs.Type.DIRECTORY) { plan.refused = "no trash folder"; return plan; }
        for (Entry entry : entries) {
            if (entry.dirName == null || !directChild(fs, trash, entry.opDir)
                    || !entry.opDir.equals(fs.child(trash, entry.dirName))
                    || (entry.itemPath != null && !directChild(fs, entry.opDir, entry.itemPath))) {
                plan.refused = "outside the trash: " + entry.opDir;
                return plan;
            }
            Fs.Stat dir = fs.lstat(entry.opDir);
            if (dir == null || dir.type != Fs.Type.DIRECTORY || dir.device != root.device) {
                plan.refused = "not a trash folder: " + entry.opDir;
                return plan;
            }
            // Everything in the op folder but its manifest: the trashed item, and anything left beside it (a file
            // that arrived after an earlier confirmation, or the leftovers of a broken entry).
            for (String child : sorted(fs.list(entry.opDir))) {
                if (isManifest(child)) continue;
                String path = fs.child(entry.opDir, child);
                Fs.Stat stat = fs.lstat(path);
                if (stat == null) continue;
                if (stat.type == Fs.Type.DIRECTORY && path.equals(entry.itemPath)) {
                    for (String name : sorted(fs.list(path))) if (plan.topNames.size() < TOP_NAMES) plan.topNames.add(name);
                } else if (plan.topNames.size() < TOP_NAMES) {
                    plan.topNames.add(child);
                }
                walk(fs, path, stat, 0, root.device, plan);
                if (plan.refused != null) return plan;
            }
            if (plan.refused != null) return plan;
            plan.opDirs.add(entry.opDir);
            plan.stats.put(entry.opDir, dir);
        }
        if (plan.otherMounts > 0) plan.refused = "another mount inside the trash";
        return plan;
    }

    private static void walk(Fs fs, String path, Fs.Stat stat, int depth, long device, DeletePlan plan) throws IOException {
        if (plan.refused != null) return;
        if (depth > MAX_DEPTH) { plan.refused = "deeper than " + MAX_DEPTH; return; }
        if (stat.device != device) { plan.otherMounts++; return; }
        if (stat.type == Fs.Type.DIRECTORY) {
            for (String child : sorted(fs.list(path))) {
                String childPath = fs.child(path, child);
                Fs.Stat childStat = fs.lstat(childPath);
                if (childStat != null) walk(fs, childPath, childStat, depth + 1, device, plan);
                if (plan.refused != null) return;
            }
        } else if (stat.type == Fs.Type.FILE) {
            plan.files++;
            plan.bytes += stat.size;
        } else if (stat.type == Fs.Type.LINK) {
            plan.links++;
        }
        plan.paths.add(path);
        plan.stats.put(path, stat);
        if (plan.paths.size() > MAX_ENTRIES) plan.refused = "more than " + MAX_ENTRIES + " entries";
    }

    private static List<String> sorted(List<String> names) {
        List<String> out = new ArrayList<>(names);
        Collections.sort(out);
        return out;
    }

    /**
     * Expiry purge of one volume: plans and deletes each entry on its own, so one entry that cannot be planned (too
     * big, too deep, another mount) does not keep the others forever. Returns {removed op folders, refused entries}.
     */
    public static int[] purge(Fs fs, String volumeRoot, List<Entry> due) throws IOException {
        int removed = 0;
        int refused = 0;
        for (Entry entry : due) {
            DeletePlan plan = planDelete(fs, volumeRoot, Collections.singletonList(entry));
            if (plan.refused != null) {
                refused++;
                continue;
            }
            executeDelete(fs, volumeRoot, plan);
            for (String opDir : plan.opDirs) if (fs.lstat(opDir) == null) removed++;
        }
        return new int[]{removed, refused};
    }

    /**
     * Removes what the plan recorded, children first, and only entries whose type and identity are unchanged (I7):
     * anything added or replaced after the plan stays, and so do its folders. Op folders lose their manifest and are
     * removed only when their item is gone. Returns how many entries were removed.
     */
    public static int executeDelete(Fs fs, String volumeRoot, DeletePlan plan) throws IOException {
        if (plan.refused != null) throw new IOException("Refused delete plan: " + plan.refused);
        String trash = trashRoot(fs, volumeRoot) + "/";
        int removed = 0;
        for (String path : plan.paths) {
            if (!path.startsWith(trash)) throw new IOException("Path outside the trash: " + path);
            Fs.Stat expected = plan.stats.get(path);
            Fs.Stat current = fs.lstat(path);
            if (expected == null || current == null || current.type != expected.type || !expected.sameFile(current)) continue;
            try {
                if (current.type == Fs.Type.DIRECTORY) fs.rmdir(path);
                else fs.unlink(path);
                removed++;
            } catch (IOException notEmpty) {
                // Something arrived after the plan: keep it and its folder.
            }
        }
        for (String opDir : plan.opDirs) {
            if (!opDir.startsWith(trash)) throw new IOException("Path outside the trash: " + opDir);
            Fs.Stat expected = plan.stats.get(opDir);
            Fs.Stat current = fs.lstat(opDir);
            if (current == null || !expected.sameFile(current)) continue;
            removed += clearOpFolder(fs, opDir);
        }
        return removed;
    }

    /** After the item was renamed back: drops the manifest and, when nothing else is left, the op folder. */
    public static void finishRestore(Fs fs, Entry entry) throws IOException {
        if (entry.itemPath != null && fs.lstat(entry.itemPath) != null) throw new IOException("Item is still in the trash");
        removeManifests(fs, entry.opDir);
        try { fs.rmdir(entry.opDir); } catch (IOException notEmpty) { /* keep what someone else left there */ }
    }

    private static int clearOpFolder(Fs fs, String opDir) throws IOException {
        for (String name : fs.list(opDir)) {
            if (!isManifest(name)) return 0;
        }
        int removed = removeManifests(fs, opDir);
        try {
            fs.rmdir(opDir);
            removed++;
        } catch (IOException notEmpty) {
            // keep it
        }
        return removed;
    }

    private static int removeManifests(Fs fs, String opDir) throws IOException {
        int removed = 0;
        for (String name : new String[]{MANIFEST, MANIFEST_TMP}) {
            String path = fs.child(opDir, name);
            Fs.Stat stat = fs.lstat(path);
            if (stat != null && stat.type == Fs.Type.FILE) {
                fs.unlink(path);
                removed++;
            }
        }
        return removed;
    }
}

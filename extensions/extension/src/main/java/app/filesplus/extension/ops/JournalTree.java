package app.filesplus.extension.ops;

import java.io.IOException;
import java.io.InputStream;
import java.security.MessageDigest;
import java.util.LinkedHashMap;
import java.util.Map;

/** Source identity and destination content checks used across process restarts. */
final class JournalTree {
    private JournalTree() {}

    static Map<String, Fs.Stat> snapshot(Fs fs, String path, int limit, boolean deep, Fs.Stat root)
            throws IOException {
        Map<String, Fs.Stat> entries = new LinkedHashMap<>();
        add(fs, path, "", root, root.device, limit, deep, 0, entries);
        return entries;
    }

    private static void add(Fs fs, String path, String name, Fs.Stat stat, long device, int limit, boolean deep,
                            int depth, Map<String, Fs.Stat> entries) throws IOException {
        if (entries.size() >= limit || depth > 64) throw new VerifiedCopy.Failed(VerifiedCopy.Reason.TOO_LARGE);
        if (stat == null) throw new Fs.SourceChanged(path);
        if (stat.device != device || (stat.type != Fs.Type.FILE && stat.type != Fs.Type.DIRECTORY)) {
            throw new VerifiedCopy.Failed(VerifiedCopy.Reason.LINK, "Unsupported source entry: " + path);
        }
        entries.put(name, stat);
        if (!deep || stat.type != Fs.Type.DIRECTORY) return;
        try (Fs.Directory directory = fs.openDirectory(path, stat)) {
            for (String child : fs.list(directory.path(), limit - entries.size() + 1)) {
                String childPath = fs.child(directory.path(), child);
                add(fs, childPath, name.isEmpty() ? child : name + "/" + child, fs.lstat(childPath), device,
                        limit, true, depth + 1, entries);
            }
        }
        if (!stat.unchanged(fs.lstat(path))) throw new Fs.SourceChanged(path);
    }

    static boolean matches(Fs.Stat expected, Fs.Stat current, boolean useInode) {
        return current != null && expected.type == current.type && expected.size == current.size
                && expected.mtime.equals(current.mtime) && (!useInode || expected.sameFile(current));
    }

    static boolean sameSource(Fs fs, String path, Map<String, Fs.Stat> planned, boolean useInode, boolean deep)
            throws IOException {
        Fs.Stat root = fs.lstat(path);
        if (!matches(planned.get(""), root, useInode)) return false;
        Map<String, Fs.Stat> current;
        try {
            current = snapshot(fs, path, planned.size(), deep, root);
        } catch (VerifiedCopy.Failed | Fs.SourceChanged e) {
            return false;
        }
        if (!planned.keySet().equals(current.keySet())) return false;
        for (Map.Entry<String, Fs.Stat> entry : planned.entrySet()) {
            if (!matches(entry.getValue(), current.get(entry.getKey()), useInode)) return false;
        }
        return true;
    }

    /** The same entries with the same types and file sizes, without reading any content. */
    static boolean sameShape(Fs fs, String path, Map<String, Fs.Stat> planned, Fs.Stat root) throws IOException {
        Map<String, Fs.Stat> current;
        try {
            current = snapshot(fs, path, planned.size(), true, root);
        } catch (VerifiedCopy.Failed | Fs.SourceChanged e) {
            return false;
        }
        if (!planned.keySet().equals(current.keySet())) return false;
        for (Map.Entry<String, Fs.Stat> entry : planned.entrySet()) {
            Fs.Stat now = current.get(entry.getKey());
            if (now.type != entry.getValue().type
                    || (now.type == Fs.Type.FILE && now.size != entry.getValue().size)) return false;
        }
        return true;
    }

    static boolean sameContent(Fs fs, String path, Map<String, Fs.Stat> planned, Map<String, String> hashes)
            throws IOException {
        Fs.Stat current = fs.lstat(path);
        return current != null && sameContent(fs, path, "", planned, hashes, current, current.device,
                new byte[64 * 1024]) == planned.size();
    }

    private static int sameContent(Fs fs, String path, String relative, Map<String, Fs.Stat> planned,
                                   Map<String, String> hashes, Fs.Stat current, long device, byte[] buffer)
            throws IOException {
        Fs.Stat expected = planned.get(relative);
        if (expected == null || current == null || current.device != device || current.type != expected.type) return -1;
        if (current.type == Fs.Type.FILE) {
            if (current.size != expected.size) return -1;
            MessageDigest digest = VerifiedCopy.sha256();
            long bytes;
            try (InputStream in = fs.openRead(path, current, true)) {
                bytes = VerifiedCopy.stream(in, null, digest, buffer, () -> false);
            }
            return bytes == expected.size && VerifiedCopy.hex(digest.digest()).equals(hashes.get(relative))
                    && current.unchanged(fs.lstat(path)) ? 1 : -1;
        }
        if (current.type != Fs.Type.DIRECTORY) return -1;
        int count = 1;
        try (Fs.Directory directory = fs.openDirectory(path, current)) {
            for (String name : fs.list(directory.path(), planned.size() + 1)) {
                String child = fs.child(directory.path(), name);
                int result = sameContent(fs, child, relative.isEmpty() ? name : relative + "/" + name, planned,
                        hashes, fs.lstat(child), device, buffer);
                if (result < 0) return -1;
                count += result;
            }
        }
        return current.unchanged(fs.lstat(path)) ? count : -1;
    }
}

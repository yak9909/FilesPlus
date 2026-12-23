package app.filesplus.extension.ops;

import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.FileAlreadyExistsException;
import java.time.Instant;
import java.time.ZoneId;
import java.time.format.DateTimeFormatter;
import java.util.Map;

/** The FilesPlus trash layout for a journaled move, with a stable operation directory for recovery. */
public final class JournalTrash {
    private static final long RETENTION_MS = 30L * 24 * 60 * 60 * 1000;
    private static final DateTimeFormatter ISO = DateTimeFormatter.ofPattern("yyyy-MM-dd'T'HH:mm:ssZ");

    private JournalTrash() {}

    static String path(Fs fs, Journal.Item item) { return fs.child(opDirectory(fs, item), trashName(item)); }

    private static String opDirectory(Fs fs, Journal.Item item) {
        return fs.child(fs.child(fs.child(item.sourceVolume, ".FilesPlus"), "trash"), item.trashId);
    }

    private static String trashName(Journal.Item item) {
        if ("manifest.json".equalsIgnoreCase(item.name) || "manifest.json.tmp".equalsIgnoreCase(item.name)) {
            return VerifiedCopy.candidate(item.name, item.folder, 1);
        }
        return item.name;
    }

    public static void move(Fs fs, Journal.Item item, VerifiedFolderMove.SourceCheck check) throws IOException {
        if (item.sourceVolume == null) throw new IOException("Cannot resolve trash volume for " + item.source);
        String data = fs.child(item.sourceVolume, ".FilesPlus");
        ensureDirectory(fs, data);
        try (Fs.Writer ignored = fs.createExclusive(fs.child(data, ".nomedia"))) {
            // Keep the media scanner out of all trash operations on this volume.
        } catch (FileAlreadyExistsException ignored) {
            // The volume already has a marker.
        }
        ensureDirectory(fs, fs.child(data, "trash"));
        String directory = opDirectory(fs, item);
        Fs.Stat parent = ensureDirectory(fs, directory);
        try (Fs.Directory handle = fs.openDirectory(directory, parent)) {
            String folder = handle.path();
            prepareManifest(fs, item, folder);
            String target = fs.child(folder, trashName(item));
            Fs.Stat placeholder = fs.lstat(target);
            if (placeholder == null) {
                item.trashReserving();
                placeholder = Recovery.createReservation(fs, target, item.folder);
                item.trashReserved(placeholder);
            } else if (!Recovery.matchesPlaceholder(fs, target, placeholder, item.trashReservation,
                    item.trashAt, item.sourceRemovable, item.folder)) {
                throw new IOException("Trash target is already occupied: " + path(fs, item));
            }
            check.check();
            if (!Recovery.empty(fs, target, placeholder, item.folder)) throw new Fs.SourceChanged(target);
            fs.rename(item.source, target);
        }
        fs.syncDirectory(directory);
        fs.syncDirectory(new File(item.source).getParent());
    }

    static void clearReservation(Fs fs, Journal.Item item) throws IOException {
        if (item.trashAt == 0 || item.sourceVolume == null || fs.lstat(item.source) == null) return;
        String data = fs.child(item.sourceVolume, ".FilesPlus");
        String trash = fs.child(data, "trash");
        String directory = opDirectory(fs, item);
        for (String parent : new String[]{data, trash, directory}) {
            Fs.Stat stat = fs.lstat(parent);
            if (stat == null || stat.type != Fs.Type.DIRECTORY) return;
        }
        Fs.Stat stat = fs.lstat(directory);
        try (Fs.Directory handle = fs.openDirectory(directory, stat)) {
            String target = fs.child(handle.path(), trashName(item));
            Fs.Stat current = fs.lstat(target);
            if (Recovery.matchesPlaceholder(fs, target, current, item.trashReservation,
                    item.trashAt, item.sourceRemovable, item.folder)) {
                Recovery.release(fs, target, current, item.folder);
            }
        }
    }

    /** Removes this item's half-written trash manifest, for an item that ends without reaching the trash. */
    static void clearTemporaryManifest(Fs fs, Journal.Item item) throws IOException {
        if (item.sourceVolume == null) return;
        String directory = opDirectory(fs, item);
        Fs.Stat stat = fs.lstat(directory);
        if (stat == null || stat.type != Fs.Type.DIRECTORY) return;
        try (Fs.Directory handle = fs.openDirectory(directory, stat)) {
            String tmp = fs.child(handle.path(), "manifest.json.tmp");
            Fs.Stat previous = fs.lstat(tmp);
            if (previous != null && previous.type == Fs.Type.FILE && previous.unchanged(fs.lstat(tmp))) fs.unlink(tmp);
        }
    }

    private static void prepareManifest(Fs fs, Journal.Item item, String folder) throws IOException {
        String manifest = fs.child(folder, "manifest.json");
        Fs.Stat existing = fs.lstat(manifest);
        if (existing != null) {
            if (existing.type != Fs.Type.FILE || existing.size > 64 * 1024) throw new Fs.SourceChanged(manifest);
            try (InputStream stream = fs.openRead(manifest, existing, true)) {
                ByteArrayOutputStream json = new ByteArrayOutputStream();
                byte[] buffer = new byte[4096];
                for (int count; (count = stream.read(buffer)) > 0;) json.write(buffer, 0, count);
                Map<String, Object> meta = JournalJson.decode(new String(json.toByteArray(), StandardCharsets.UTF_8));
                if (!item.trashId.equals(meta.get("opId")) || !item.source.equals(meta.get("originalPath"))
                        || !path(fs, item).equals(meta.get("trashedPath"))) throw new Fs.SourceChanged(manifest);
            }
            return;
        }
        String tmp = fs.child(folder, "manifest.json.tmp");
        Fs.Stat previous = fs.lstat(tmp);
        if (previous != null) {
            if (previous.type != Fs.Type.FILE || !previous.unchanged(fs.lstat(tmp))) throw new Fs.SourceChanged(tmp);
            fs.unlink(tmp);
        }
        long now = System.currentTimeMillis();
        long until = now + RETENTION_MS;
        byte[] data = JournalJson.encode(Journal.fields("version", 1, "opId", item.trashId,
                "kind", item.folder ? "folder" : "file", "originalPath", item.source, "name", item.name,
                "trashedPath", path(fs, item), "fileCount", item.files(), "totalBytes", item.bytes(),
                "trashedAt", now, "trashedAtIso", iso(now), "expiresAt", until, "expiresAtIso", iso(until)))
                .getBytes(StandardCharsets.UTF_8);
        try (Fs.Writer out = fs.createExclusive(tmp)) {
            out.write(data, data.length);
            out.sync();
        }
        Fs.Stat written = fs.lstat(tmp);
        if (written == null || written.type != Fs.Type.FILE || written.size != data.length) {
            throw new IOException("Incomplete trash manifest: " + tmp);
        }
        if (fs.lstat(manifest) != null) throw new FileAlreadyExistsException(manifest);
        fs.rename(tmp, manifest);
        fs.syncDirectory(folder);
    }

    private static Fs.Stat ensureDirectory(Fs fs, String path) throws IOException {
        Fs.Stat existing = fs.lstat(path);
        if (existing == null) return fs.mkdir(path);
        if (existing.type != Fs.Type.DIRECTORY) throw new Fs.SourceChanged(path);
        return existing;
    }

    private static String iso(long millis) {
        return ISO.format(Instant.ofEpochMilli(millis).atZone(ZoneId.systemDefault()));
    }
}

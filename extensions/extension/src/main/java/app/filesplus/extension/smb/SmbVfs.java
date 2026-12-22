package app.filesplus.extension.smb;

import app.filesplus.extension.DiagLog;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileAllInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.share.DiskEntry;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;
import com.hierynomus.smbj.share.PipeShare;
import com.hierynomus.smbj.share.Share;

import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Collections;
import java.util.Comparator;
import java.util.EnumSet;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;

/**
 * File-system view of one saved connection. Paths use '/' separators, are normalized by {@link SmbPath}
 * ("" is the root) and throw IllegalArgumentException when they escape it. With a saved share they are
 * share-relative. Without one the root lists the server's shares (as folders, see {@link SmbShareEnum}) and a
 * path is "&lt;share&gt;/&lt;path inside&gt;"; shares cannot be created, deleted or renamed. Every method is
 * blocking (background threads only) and retries once on a fresh connection when the session died. Failures
 * are IOExceptions or smbj runtime exceptions; show them with {@link SmbErrors#describe}. A refused share
 * list is an {@link SmbErrors.ShareListException}.
 */
public final class SmbVfs {
    private static final long CACHE_MS = 30_000L;
    private static final int MAX_DELETE_DEPTH = 64;
    private static final int DIRECTORY = (int) FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue();
    private static final int REPARSE = (int) FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.getValue();
    private static final Map<String, SmbVfs> SHARED = new HashMap<>();

    private final SmbConnection connection;
    private final String passwordOverride;
    private final Map<String, Cached> cache = new HashMap<>();
    /** How often the cache was dropped. Guarded by {@link #cache}. */
    private long changes;

    private interface Op<T> {
        T run(Share share) throws IOException;
    }

    private interface DiskOp<T> {
        T run(DiskShare share) throws IOException;
    }

    /** A path resolved to the share that serves it and the path inside that share ("" is the share root). */
    private static final class Target {
        final String share;
        final String path;

        Target(String share, String path) {
            this.share = share;
            this.path = path;
        }
    }

    private static final class Cached {
        final long time;
        final List<SmbEntry> entries;

        Cached(long time, List<SmbEntry> entries) {
            this.time = time;
            this.entries = entries;
        }
    }

    /** Throwaway use with explicit (possibly unsaved) values; the caller closes the pool entry afterwards. */
    public SmbVfs(SmbConnection connection, String passwordOverride) {
        this.connection = connection;
        this.passwordOverride = passwordOverride;
    }

    /** Shared instance per saved connection, so the listing cache is shared between callers. */
    public static SmbVfs of(SmbConnection c) {
        synchronized (SHARED) {
            SmbVfs vfs = SHARED.get(c.id);
            if (vfs == null || !vfs.connection.targetKey().equals(c.targetKey())) {
                vfs = new SmbVfs(c, null);
                SHARED.put(c.id, vfs);
            }
            return vfs;
        }
    }

    /** Forgets everything held for a connection id (cache, session). Safe on any thread. */
    public static void invalidate(String id) {
        synchronized (SHARED) {
            SHARED.remove(id);
        }
        SmbSessionPool.close(id);
    }

    /** The paste engine changed something on the server: list again next time. Keeps the session. */
    static void forgetListings(String id) {
        SmbVfs vfs;
        synchronized (SHARED) {
            vfs = SHARED.get(id);
        }
        if (vfs != null) vfs.dropCache();
    }

    public List<SmbEntry> list(String path) throws IOException {
        String dir = SmbPath.normalize(path);
        long started;
        synchronized (cache) {
            started = changes;
            Cached hit = cache.get(dir);
            if (hit != null && System.currentTimeMillis() - hit.time < CACHE_MS) return hit.entries;
        }
        List<SmbEntry> entries;
        if (!connection.hasShare() && dir.isEmpty()) {
            entries = listShares();
        } else {
            Target target = resolve(dir);
            entries = callDisk(target.share, true, share -> {
                List<SmbEntry> out = new ArrayList<>();
                for (FileIdBothDirectoryInformation info : share.list(SmbPath.toSmb(target.path))) {
                    String name = info.getFileName();
                    if (".".equals(name) || "..".equals(name)) continue;
                    out.add(new SmbEntry(name, (info.getFileAttributes() & DIRECTORY) != 0, info.getEndOfFile(),
                            info.getLastWriteTime().toEpochMillis()));
                }
                Collections.sort(out, ORDER);
                return Collections.unmodifiableList(out);
            });
        }
        synchronized (cache) {
            // A change during the listing may be missing from it.
            if (started == changes) cache.put(dir, new Cached(System.currentTimeMillis(), entries));
        }
        return entries;
    }

    /** The disk shares the server offers (administrative shares, printers and IPC$ are left out). */
    private List<SmbEntry> listShares() throws IOException {
        // A refused IPC$ or srvsvc call surfaces as ShareListException (see SmbSessionPool and SmbShareEnum);
        // a failed logon does not, so the user is not told to type a share name when the password is wrong.
        List<SmbShareEnum.ShareInfo> infos =
                call(SmbSessionPool.IPC_SHARE, true, share -> SmbShareEnum.list((PipeShare) share, connection.host,
                        SmbSessionPool.tag(connection.id, SmbSessionPool.IPC_SHARE)));
        List<SmbEntry> out = new ArrayList<>();
        for (SmbShareEnum.ShareInfo info : infos) {
            if (info.isBrowsable()) out.add(new SmbEntry(info.name, true, 0, 0));
        }
        Collections.sort(out, ORDER);
        return Collections.unmodifiableList(out);
    }

    /** Splits a normalized path into the share that serves it and the path inside the share. */
    private Target resolve(String path) {
        if (connection.hasShare()) return new Target(connection.share, path);
        if (path.isEmpty()) throw new IllegalArgumentException("Pick a share first");
        int cut = path.indexOf('/');
        return cut < 0 ? new Target(path, "") : new Target(path.substring(0, cut), path.substring(cut + 1));
    }

    private static final Comparator<SmbEntry> ORDER = (a, b) -> {
        if (a.isDir != b.isDir) return a.isDir ? -1 : 1;
        return a.name.toLowerCase(Locale.ROOT).compareTo(b.name.toLowerCase(Locale.ROOT));
    };

    public SmbEntry stat(String path) throws IOException {
        String p = SmbPath.normalize(path);
        if (p.isEmpty()) return new SmbEntry("", true, 0, 0);
        Target target = resolve(p);
        // A share itself is a folder; whether it exists shows when it is listed.
        if (target.path.isEmpty()) return new SmbEntry(connection.hasShare() ? "" : target.share, true, 0, 0);
        return callDisk(target.share, true, share -> {
            FileAllInformation info = share.getFileInformation(SmbPath.toSmb(target.path));
            return new SmbEntry(SmbPath.name(target.path), info.getStandardInformation().isDirectory(),
                    info.getStandardInformation().getEndOfFile(),
                    info.getBasicInformation().getLastWriteTime().toEpochMillis());
        });
    }

    public long size(String path) throws IOException {
        return stat(path).size;
    }

    /** Opens a file for sequential reading starting at the byte offset (an offset read, nothing is skipped over the wire). */
    public InputStream openRead(String path, long offset) throws IOException {
        if (offset < 0) throw new IllegalArgumentException("Negative offset");
        return new ReadStream(openFile(path, false), offset);
    }

    /** Opens a file for reads at any offset; its size and time come from the same handle. */
    ReadFile openFile(String path) throws IOException {
        return openFile(path, true);
    }

    private ReadFile openFile(String path, boolean describe) throws IOException {
        String p = SmbPath.normalize(path);
        if (p.isEmpty()) throw new IllegalArgumentException("Not a file");
        Target target = resolve(p);
        if (target.path.isEmpty()) throw new IllegalArgumentException("Not a file");
        // The share stays acquired until the stream is closed, so the idle sweep cannot close it under a reader.
        for (int attempt = 0; ; attempt++) {
            DiskShare share = requireDisk(SmbSessionPool.acquire(connection, target.share, passwordOverride),
                    target.share);
            File file = null;
            try {
                file = share.openFile(SmbPath.toSmb(target.path), EnumSet.of(AccessMask.GENERIC_READ), null,
                        SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null);
                return new ReadFile(connection, p, target.share, share, file,
                        describe ? file.getFileInformation() : null);
            } catch (RuntimeException e) {
                if (file != null) file.closeSilently();
                SmbSessionPool.release(connection.id, target.share, share);
                if (SmbErrors.isHandleLost(e)) {
                    DiagLog.i("smb", "Server closed a handle (" + SmbErrors.describe(e) + ") opening a file on "
                            + SmbSessionPool.tag(connection.id, target.share) + " attempt " + (attempt + 1));
                }
                if (attempt == 0 && (SmbErrors.isConnectionBroken(e) || SmbErrors.isHandleLost(e))) {
                    // Only drop the session this call used; another thread may have reconnected already.
                    SmbSessionPool.invalidate(connection.id, target.share, share);
                    continue;
                }
                throw e;
            } catch (Error e) {
                // Out of memory, for one: the app may live on, so the server must not keep the file open.
                if (file != null) file.closeSilently();
                SmbSessionPool.release(connection.id, target.share, share);
                throw e;
            }
        }
    }

    /** Creates the folder and any missing parents; existing folders are fine. */
    public void mkdirs(String path) throws IOException {
        String p = SmbPath.normalize(path);
        if (p.isEmpty()) return;
        Target target = resolve(p);
        if (target.path.isEmpty()) {
            if (connection.hasShare()) return;
            throw new IllegalArgumentException("Cannot create a share");
        }
        try {
            callDisk(target.share, share -> {
                String current = "";
                for (String segment : target.path.split("/")) {
                    current = current.isEmpty() ? segment : current + "/" + segment;
                    String smb = SmbPath.toSmb(current);
                    if (!share.folderExists(smb)) share.mkdir(smb);
                }
                return null;
            });
        } finally {
            dropCache();
        }
    }

    /** Deletes a file, or a folder (recursively when asked: files first, then folders; links are not followed). */
    public void delete(String path, boolean recursive) throws IOException {
        String p = SmbPath.normalize(path);
        if (p.isEmpty()) throw new IllegalArgumentException("Cannot delete the share root");
        Target target = resolve(p);
        if (target.path.isEmpty()) throw new IllegalArgumentException("Cannot delete the share root");
        try {
            callDisk(target.share, share -> {
                deleteTree(share, target.path, recursive, 0);
                return null;
            });
        } finally {
            dropCache();
        }
    }

    /** Renames or moves inside the share. Returns false when the destination already exists. */
    public boolean rename(String from, String to) throws IOException {
        String source = SmbPath.normalize(from);
        String destination = SmbPath.normalize(to);
        if (source.isEmpty() || destination.isEmpty()) throw new IllegalArgumentException("Cannot rename the share root");
        Target src = resolve(source);
        Target dst = resolve(destination);
        if (src.path.isEmpty() || dst.path.isEmpty()) throw new IllegalArgumentException("Cannot rename the share root");
        if (!src.share.equalsIgnoreCase(dst.share)) throw new IllegalArgumentException("Cannot rename across shares");
        try {
            return callDisk(src.share, share -> {
                try (DiskEntry entry = share.open(SmbPath.toSmb(src.path), EnumSet.of(AccessMask.DELETE), null,
                        SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, null)) {
                    entry.rename(SmbPath.toSmb(dst.path), false);
                    return true;
                } catch (SMBApiException e) {
                    if (e.getStatus() == NtStatus.STATUS_OBJECT_NAME_COLLISION) return false;
                    throw e;
                }
            });
        } finally {
            dropCache();
        }
    }

    /**
     * Never follows links: every open uses FILE_OPEN_REPARSE_POINT, so a symlink or junction is deleted itself
     * and never recursed into. Links are recognized by the REPARSE attribute of the opened entry (top level) or
     * of the directory listing (children). Samba with "follow symlinks" resolves links on the server and hides
     * them, so a link cannot be detected there (and its target would be treated as a normal entry).
     */
    private static void deleteTree(DiskShare share, String path, boolean recursive, int depth) throws IOException {
        String smb = SmbPath.toSmb(path);
        try (DiskEntry entry = openNoFollow(share, smb)) {
            FileAllInformation info = entry.getFileInformation();
            boolean directory = info.getStandardInformation().isDirectory();
            boolean link = (info.getBasicInformation().getFileAttributes() & REPARSE) != 0;
            if (!directory || link || !recursive) {
                // A non-empty folder fails here (when the handle closes) with STATUS_DIRECTORY_NOT_EMPTY.
                entry.deleteOnClose();
                return;
            }
        }
        if (depth >= MAX_DELETE_DEPTH) throw new IOException("Folder is nested too deeply to delete");
        List<FileIdBothDirectoryInformation> children = new ArrayList<>();
        for (FileIdBothDirectoryInformation child : share.list(smb)) {
            if (!".".equals(child.getFileName()) && !"..".equals(child.getFileName())) children.add(child);
        }
        // Files and links first, then the real sub-folders, then the folder itself.
        for (FileIdBothDirectoryInformation child : children) {
            long attributes = child.getFileAttributes();
            if ((attributes & REPARSE) != 0 || (attributes & DIRECTORY) == 0) removeNoFollow(share, smb + "\\" + child.getFileName());
        }
        for (FileIdBothDirectoryInformation child : children) {
            long attributes = child.getFileAttributes();
            if ((attributes & REPARSE) == 0 && (attributes & DIRECTORY) != 0) {
                deleteTree(share, path + "/" + child.getFileName(), true, depth + 1);
            }
        }
        removeNoFollow(share, smb);
    }

    private static DiskEntry openNoFollow(DiskShare share, String smbPath) {
        return share.open(smbPath, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES), null,
                SMB2ShareAccess.ALL, SMB2CreateDisposition.FILE_OPEN, EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT));
    }

    private static void removeNoFollow(DiskShare share, String smbPath) throws IOException {
        try (DiskEntry entry = openNoFollow(share, smbPath)) {
            entry.deleteOnClose();
        }
    }

    private void dropCache() {
        synchronized (cache) {
            cache.clear();
            changes++;
        }
    }

    /** Runs one operation, retrying once on a new connection when the old session turned out to be dead. */
    private <T> T call(String shareName, Op<T> op) throws IOException {
        return call(shareName, false, op);
    }

    /**
     * readOnly operations also retry once, on a new connection, when the server closed the handle under them
     * (STATUS_FILE_CLOSED and the like). Writes never retry on that: they may already have taken effect.
     */
    private <T> T call(String shareName, boolean readOnly, Op<T> op) throws IOException {
        for (int attempt = 0; ; attempt++) {
            SmbDiagnostics.Call timing = SmbDiagnostics.begin(attempt == 0 ? "VFS attempt" : "VFS retry");
            Throwable error = null;
            boolean retry = false;
            Share share = null;
            try {
                timing.target(SmbSessionPool.tag(connection.id, shareName));
                timing.phase("acquire");
                share = SmbSessionPool.acquire(connection, shareName, passwordOverride, timing);
                timing.phase("operation");
                return op.run(share);
            } catch (IOException | RuntimeException | Error e) {
                error = e;
                // Acquisition failures still propagate directly, as do unexpected VM errors.
                boolean handleLost = readOnly && SmbErrors.isHandleLost(e);
                retry = share != null && attempt == 0 && !(e instanceof Error)
                        && (SmbErrors.isConnectionBroken(e) || handleLost);
                if (handleLost) {
                    DiagLog.i("smb", "Server closed a handle (" + SmbErrors.describe(e) + ") on "
                            + SmbSessionPool.tag(connection.id, shareName) + " attempt " + (attempt + 1)
                            + (retry ? ", retrying on a new connection" : ", giving up"));
                }
                if (!retry) throw e;
                timing.phase("invalidate");
                SmbSessionPool.invalidate(connection.id, shareName, share);
            } finally {
                if (share != null) {
                    timing.phase("release");
                    SmbSessionPool.release(connection.id, shareName, share);
                }
                timing.finish("attempt=" + (attempt + 1) + " retry=" + retry, error);
            }
        }
    }

    private <T> T callDisk(String shareName, DiskOp<T> op) throws IOException {
        return callDisk(shareName, false, op);
    }

    private <T> T callDisk(String shareName, boolean readOnly, DiskOp<T> op) throws IOException {
        return call(shareName, readOnly, share -> {
            if (!(share instanceof DiskShare)) throw new IOException("'" + shareName + "' is not a disk share");
            return op.run((DiskShare) share);
        });
    }

    /** The pooled handle as a disk share; releases it and fails when the name is not a disk share (e.g. IPC$). */
    private DiskShare requireDisk(Share share, String shareName) throws IOException {
        if (share instanceof DiskShare) return (DiskShare) share;
        SmbSessionPool.release(connection.id, shareName, share);
        throw new IOException("'" + shareName + "' is not a disk share");
    }

    /** An open file: reads at any offset from any thread, and releases the share when closed. */
    static final class ReadFile implements SmbReadAhead.Source {
        /** Size and version are only known when the file was opened with its description. */
        final long size;
        /** Changes when the file is replaced or rewritten; names its blocks in the read cache. */
        final String version;
        private final String id;
        private final String shareName;
        private final DiskShare share;
        private final File file;
        private boolean closed;

        ReadFile(SmbConnection connection, String path, String shareName, DiskShare share, File file,
                 FileAllInformation info) {
            this.id = connection.id;
            this.shareName = shareName;
            this.share = share;
            this.file = file;
            if (info == null) {
                size = -1;
                version = null;
                return;
            }
            size = info.getStandardInformation().getEndOfFile();
            version = connection.id + '\n' + connection.targetKey() + '\n' + path + '\n' + size + '\n'
                    + info.getBasicInformation().getLastWriteTime().getWindowsTimeStamp() + '\n'
                    // Also moves when a program puts the write time back after editing.
                    + info.getBasicInformation().getChangeTime().getWindowsTimeStamp() + '\n'
                    + info.getInternalInformation().getIndexNumber();
        }

        @Override
        public int readAt(long offset, byte[] buffer, int start, int length) throws IOException {
            try {
                return file.read(buffer, offset, start, length);
            } catch (RuntimeException e) {
                if (SmbErrors.isConnectionBroken(e)) SmbSessionPool.invalidate(id, shareName, share);
                // Callers only expect IOException.
                throw new IOException(SmbErrors.describe(e), e);
            }
        }

        @Override
        public void close() {
            synchronized (this) {
                if (closed) return;
                closed = true;
            }
            try {
                file.close();
            } catch (Throwable ignored) {
                // The share may already be gone; nothing to report.
            }
            SmbSessionPool.release(id, shareName, share);
        }
    }

    /** Reads with explicit file offsets and releases the share when closed. */
    private static final class ReadStream extends InputStream {
        private final ReadFile file;
        private long position;
        private boolean closed;

        ReadStream(ReadFile file, long position) {
            this.file = file;
            this.position = position;
        }

        @Override
        public int read() throws IOException {
            byte[] one = new byte[1];
            int count = read(one, 0, 1);
            return count < 0 ? -1 : one[0] & 0xFF;
        }

        @Override
        public int read(byte[] buffer, int offset, int length) throws IOException {
            if (closed) throw new IOException("Stream closed");
            if (length == 0) return 0;
            int count = file.readAt(position, buffer, offset, length);
            if (count <= 0) return -1;
            position += count;
            return count;
        }

        @Override
        public long skip(long count) {
            if (count <= 0) return 0;
            position += count;
            return count;
        }

        @Override
        public void close() {
            closed = true;
            file.close();
        }
    }
}

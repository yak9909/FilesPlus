package app.filesplus.extension.smb;

import app.filesplus.extension.ops.Fs;

import com.hierynomus.mserref.NtStatus;
import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.msfscc.FileAttributes;
import com.hierynomus.msfscc.fileinformation.FileAllInformation;
import com.hierynomus.msfscc.fileinformation.FileBasicInformation;
import com.hierynomus.msfscc.fileinformation.FileIdBothDirectoryInformation;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2CreateOptions;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.mssmb2.SMBApiException;
import com.hierynomus.smbj.share.DiskEntry;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.FileTime;
import java.util.ArrayList;
import java.util.EnumSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.TimeUnit;

/**
 * One share as the file system of the paste engine (DESIGN 10.14). Paths are {@code smb://<connection>/<share>/<path>}.
 * Reads retry once on a new connection. Nothing that changes the server is ever repeated here: it may already have
 * taken effect, and only the engine can tell. Every failure is an IOException, and {@link #lstat} answers null only
 * when the server said that the entry does not exist. No Android types, so it is tested on the JVM against Samba.
 */
public final class SmbFs implements Fs {
    /** Leases connected shares. {@link #invalidate} makes the next {@link #acquire} connect again. */
    public interface ShareSource {
        DiskShare acquire() throws IOException;
        void release(DiskShare share);
        void invalidate(DiskShare share);
    }

    private interface Op<T> {
        T run(DiskShare share) throws IOException;
    }

    private static final long DIRECTORY = FileAttributes.FILE_ATTRIBUTE_DIRECTORY.getValue();
    private static final long REPARSE = FileAttributes.FILE_ATTRIBUTE_REPARSE_POINT.getValue();
    /** STATUS_QUOTA_EXCEEDED: smbj has no name for it. */
    private static final long QUOTA_EXCEEDED = 0xC0000044L;
    /** 1601-01-01 to 1970-01-01 in 100 ns. */
    private static final long EPOCH = 116_444_736_000_000_000L;

    private final ShareSource source;
    private final String root;
    private final long device;
    private final Runnable changed;

    /** @param root {@code smb://<connection>/<share>}; {@code changed} runs after each change on the server. */
    public SmbFs(ShareSource source, String root, long device, Runnable changed) {
        this.source = source;
        this.root = root;
        this.device = device;
        this.changed = changed;
    }

    private String inside(String path) throws IOException {
        if (path.equals(root)) return "";
        if (!path.startsWith(root + "/")) throw new IOException("Path outside the share: " + path);
        try {
            return SmbPath.toSmb(path.substring(root.length() + 1));
        } catch (IllegalArgumentException e) {
            throw new IOException("Invalid path: " + path, e);
        }
    }

    private <T> T read(String path, Op<T> op) throws IOException {
        for (int attempt = 0; ; attempt++) {
            DiskShare share = lease(path);
            try {
                return op.run(share);
            } catch (IOException | RuntimeException e) {
                boolean lost = SmbErrors.isConnectionBroken(e) || SmbErrors.isHandleLost(e);
                if (lost) source.invalidate(share);
                if (!lost || attempt > 0) throw failure(path, e);
            } finally {
                source.release(share);
            }
        }
    }

    private <T> T write(String path, Op<T> op) throws IOException {
        DiskShare share = lease(path);
        try {
            return op.run(share);
        } catch (IOException | RuntimeException e) {
            if (SmbErrors.isConnectionBroken(e)) source.invalidate(share);
            throw failure(path, e);
        } finally {
            source.release(share);
            changed.run();
        }
    }

    private DiskShare lease(String path) throws IOException {
        try {
            return source.acquire();
        } catch (RuntimeException e) {
            throw failure(path, e);
        }
    }

    private static IOException failure(String path, Exception e) {
        if (e instanceof IOException) return (IOException) e;
        if (e instanceof SMBApiException) {
            SMBApiException api = (SMBApiException) e;
            NtStatus status = api.getStatus();
            IOException known = null;
            if (status == NtStatus.STATUS_OBJECT_NAME_COLLISION) known = new FileAlreadyExistsException(path);
            else if (status == NtStatus.STATUS_DIRECTORY_NOT_EMPTY) known = new DirectoryNotEmptyException(path);
            else if (status == NtStatus.STATUS_DISK_FULL || (api.getStatusCode() & 0xFFFFFFFFL) == QUOTA_EXCEEDED) {
                return new NoSpace(e);
            }
            if (known != null) {
                known.initCause(e);
                return known;
            }
        }
        return new IOException(SmbErrors.describe(e) + " at " + path, e);
    }

    private static DiskEntry open(DiskShare share, String path, Set<AccessMask> access, SMB2CreateDisposition how,
                                  SMB2CreateOptions... kind) {
        return open(share, path, access, SMB2ShareAccess.ALL, how, kind);
    }

    private static DiskEntry open(DiskShare share, String path, Set<AccessMask> access, Set<SMB2ShareAccess> others,
                                  SMB2CreateDisposition how, SMB2CreateOptions... kind) {
        EnumSet<SMB2CreateOptions> options = EnumSet.of(SMB2CreateOptions.FILE_OPEN_REPARSE_POINT);
        for (SMB2CreateOptions option : kind) options.add(option);
        return share.open(path, access, null, others, how, options);
    }

    private Stat stat(DiskEntry entry) {
        FileAllInformation info = entry.getFileInformation();
        long attributes = info.getBasicInformation().getFileAttributes();
        boolean directory = info.getStandardInformation().isDirectory() || (attributes & DIRECTORY) != 0;
        Type type = (attributes & REPARSE) != 0 ? Type.LINK : directory ? Type.DIRECTORY : Type.FILE;
        long time = info.getBasicInformation().getLastWriteTime().getWindowsTimeStamp();
        return new Stat(type, type == Type.FILE ? info.getStandardInformation().getEndOfFile() : 0, time(time),
                info.getInternalInformation().getIndexNumber(), device);
    }

    static FileTime time(long windows) {
        long ticks = windows - EPOCH;
        // Journal records keep the exact value; far-off times would overflow as nanoseconds.
        return Math.abs(ticks) < Long.MAX_VALUE / 100 ? FileTime.from(ticks * 100, TimeUnit.NANOSECONDS)
                : FileTime.from(ticks / 10, TimeUnit.MICROSECONDS);
    }

    /** smbj's own conversion from an Instant drops everything below a millisecond. */
    static long ticks(FileTime time) {
        java.time.Instant at = time.toInstant();
        return at.getEpochSecond() * 10_000_000 + at.getNano() / 100 + EPOCH;
    }

    @Override public Stat lstat(String path) throws IOException {
        String name = inside(path);
        return read(path, share -> {
            try (DiskEntry entry = open(share, name, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES),
                    SMB2CreateDisposition.FILE_OPEN)) {
                return stat(entry);
            } catch (SMBApiException e) {
                if (missing(e)) return null;
                throw e;
            }
        });
    }

    private static boolean missing(SMBApiException e) {
        NtStatus status = e.getStatus();
        return status == NtStatus.STATUS_OBJECT_NAME_NOT_FOUND || status == NtStatus.STATUS_OBJECT_PATH_NOT_FOUND
                || status == NtStatus.STATUS_NO_SUCH_FILE;
    }

    /** No handle is kept: Windows refuses to rename a folder while something inside or itself is open. */
    @Override public Directory openDirectory(String path, Stat expected) throws IOException {
        Stat now = lstat(path);
        if (now == null || now.type != Type.DIRECTORY || !expected.sameFile(now)) throw new SourceChanged(path);
        return new Directory() {
            @Override public String path() { return path; }
            @Override public void close() {}
        };
    }

    @Override public Stat mkdir(String path) throws IOException {
        String name = inside(path);
        return write(path, share -> {
            try (DiskEntry entry = open(share, name, EnumSet.of(AccessMask.FILE_READ_ATTRIBUTES,
                    AccessMask.FILE_LIST_DIRECTORY), SMB2CreateDisposition.FILE_CREATE,
                    SMB2CreateOptions.FILE_DIRECTORY_FILE)) {
                return stat(entry);
            }
        });
    }

    @Override public void rmdir(String path) throws IOException { remove(path, SMB2CreateOptions.FILE_DIRECTORY_FILE); }
    @Override public void unlink(String path) throws IOException { remove(path, SMB2CreateOptions.FILE_NON_DIRECTORY_FILE); }

    /** The server refuses a folder that is not empty. */
    private void remove(String path, SMB2CreateOptions kind) throws IOException {
        String name = inside(path);
        if (name.isEmpty()) throw new IOException("Cannot delete the share root");
        write(path, share -> {
            try (DiskEntry entry = open(share, name, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
                    SMB2CreateDisposition.FILE_OPEN, kind)) {
                entry.deleteOnClose();
            }
            return null;
        });
    }

    /**
     * Compares and deletes through one handle that lets nobody write meanwhile, so a file changed in between is never
     * the one that goes. A file someone has open for writing is refused by the server and stays.
     */
    @Override public boolean unlinkUnchanged(String path, Stat expected) throws IOException {
        String name = inside(path);
        return write(path, share -> {
            try (DiskEntry entry = open(share, name, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
                    EnumSet.of(SMB2ShareAccess.FILE_SHARE_READ, SMB2ShareAccess.FILE_SHARE_DELETE),
                    SMB2CreateDisposition.FILE_OPEN, SMB2CreateOptions.FILE_NON_DIRECTORY_FILE)) {
                if (!expected.unchanged(stat(entry))) return false;
                entry.deleteOnClose();
            } catch (SMBApiException e) {
                if (missing(e)) return true;
                throw e;
            }
            return true;
        });
    }

    @Override public InputStream openRead(String path, Stat expected, boolean checkMtime) throws IOException {
        String name = inside(path);
        for (int attempt = 0; ; attempt++) {
            DiskShare share = lease(path);
            DiskEntry entry = null;
            boolean opened = false;
            try {
                entry = open(share, name, EnumSet.of(AccessMask.FILE_READ_DATA, AccessMask.FILE_READ_ATTRIBUTES),
                        SMB2CreateDisposition.FILE_OPEN, SMB2CreateOptions.FILE_NON_DIRECTORY_FILE);
                Stat now = stat(entry);
                if (now.type != Type.FILE || !(checkMtime ? expected.unchanged(now) : expected.sameFileAndSize(now))) {
                    throw new SourceChanged(path);
                }
                opened = true;
                return new Input(path, share, (File) entry);
            } catch (IOException | RuntimeException e) {
                boolean lost = SmbErrors.isConnectionBroken(e) || SmbErrors.isHandleLost(e);
                if (lost) source.invalidate(share);
                if (!lost || attempt > 0) throw failure(path, e);
            } finally {
                if (!opened) {
                    if (entry != null) entry.closeSilently();
                    source.release(share);
                }
            }
        }
    }

    private final class Input extends InputStream {
        private final String path;
        private final DiskShare share;
        private final File file;
        private long position;
        private boolean closed;

        Input(String path, DiskShare share, File file) {
            this.path = path;
            this.share = share;
            this.file = file;
        }

        @Override public int read() throws IOException {
            byte[] one = new byte[1];
            return read(one, 0, 1) < 0 ? -1 : one[0] & 0xFF;
        }

        @Override public int read(byte[] buffer, int offset, int length) throws IOException {
            if (closed) throw new IOException("Stream closed");
            if (length == 0) return 0;
            try {
                int count = file.read(buffer, position, offset, length);
                if (count <= 0) return -1;
                position += count;
                return count;
            } catch (RuntimeException e) {
                if (SmbErrors.isConnectionBroken(e)) source.invalidate(share);
                throw failure(path, e);
            }
        }

        @Override public void close() {
            if (closed) return;
            closed = true;
            file.closeSilently();
            source.release(share);
        }
    }

    @Override public Writer createExclusive(String path) throws IOException {
        String name = inside(path);
        DiskShare share = lease(path);
        try {
            File file = (File) open(share, name, EnumSet.of(AccessMask.FILE_WRITE_DATA, AccessMask.FILE_APPEND_DATA,
                    AccessMask.FILE_READ_ATTRIBUTES, AccessMask.FILE_WRITE_ATTRIBUTES),
                    SMB2CreateDisposition.FILE_CREATE, SMB2CreateOptions.FILE_NON_DIRECTORY_FILE);
            return new Output(path, share, file);
        } catch (RuntimeException e) {
            if (SmbErrors.isConnectionBroken(e)) source.invalidate(share);
            source.release(share);
            throw failure(path, e);
        } finally {
            changed.run();
        }
    }

    private final class Output implements Writer {
        private final String path;
        private final DiskShare share;
        private final File file;
        private long position;
        private boolean closed;

        Output(String path, DiskShare share, File file) {
            this.path = path;
            this.share = share;
            this.file = file;
        }

        private IOException broken(RuntimeException e) {
            if (SmbErrors.isConnectionBroken(e)) source.invalidate(share);
            return failure(path, e);
        }

        @Override public Stat stat() throws IOException {
            try {
                return SmbFs.this.stat(file);
            } catch (RuntimeException e) {
                throw broken(e);
            }
        }

        @Override public void write(byte[] buffer, int count) throws IOException {
            try {
                for (int done = 0; done < count;) {
                    long written = file.write(buffer, position, done, count - done);
                    if (written <= 0) throw new IOException("No write progress: " + path);
                    done += (int) written;
                    position += written;
                }
            } catch (RuntimeException e) {
                throw broken(e);
            }
        }

        @Override public void sync() throws IOException {
            try {
                file.flush();
            } catch (RuntimeException e) {
                throw broken(e);
            }
        }

        @Override public void close() throws IOException {
            if (closed) return;
            closed = true;
            try {
                file.close();
            } catch (RuntimeException e) {
                throw broken(e);
            } finally {
                source.release(share);
                changed.run();
            }
        }
    }

    @Override public String child(String folder, String name) { return name.isEmpty() ? folder : folder + "/" + name; }

    @Override public List<String> list(String folder) throws IOException { return list(folder, Integer.MAX_VALUE); }

    @Override public List<String> list(String folder, int limit) throws IOException {
        String name = inside(folder);
        return read(folder, share -> {
            List<String> names = new ArrayList<>();
            for (FileIdBothDirectoryInformation entry : share.list(name)) {
                String child = entry.getFileName();
                if (".".equals(child) || "..".equals(child)) continue;
                if (names.size() >= limit) break;
                names.add(child);
            }
            return names;
        });
    }

    @Override public long freeSpace(String folder) throws IOException {
        return read(folder, share -> share.getShareInformation().getCallerFreeSpace());
    }

    @Override public void rename(String from, String to) throws IOException {
        // It would replace whatever has the name. The engine uses renameNoReplace on a server.
        throw new IOException("Replacing rename is not allowed on a server: " + to);
    }

    @Override public boolean exclusiveRename(String folder) { return true; }

    @Override public void renameNoReplace(String from, String to) throws IOException {
        String source = inside(from);
        String target = inside(to);
        if (source.isEmpty() || target.isEmpty()) throw new IOException("Cannot rename the share root");
        write(to, share -> {
            try (DiskEntry entry = open(share, source, EnumSet.of(AccessMask.DELETE, AccessMask.FILE_READ_ATTRIBUTES),
                    SMB2CreateDisposition.FILE_OPEN)) {
                entry.rename(target, false);
            }
            return null;
        });
    }

    /** SMB has no such call; the file contents were flushed before the rename. */
    @Override public void syncDirectory(String folder) {}

    @Override public void setMtime(String path, FileTime mtime) throws IOException {
        String name = inside(path);
        com.hierynomus.msdtyp.FileTime keep = FileBasicInformation.DONT_SET;
        FileBasicInformation times = new FileBasicInformation(keep, keep,
                new com.hierynomus.msdtyp.FileTime(ticks(mtime)), keep, 0);
        write(path, share -> {
            try (DiskEntry entry = open(share, name, EnumSet.of(AccessMask.FILE_WRITE_ATTRIBUTES),
                    SMB2CreateDisposition.FILE_OPEN)) {
                entry.setFileInformation(times);
            }
            return null;
        });
    }
}

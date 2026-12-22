package app.filesplus.extension.ops;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.attribute.FileTime;
import java.util.List;

/** Sends {@code smb://} paths to the file system of their share and every other path to the device. */
public final class RoutedFs implements Fs {
    public static final String SCHEME = "smb://";

    /** Finds the file system of one server path. Never connects by itself. */
    public interface Remote {
        Fs of(String path) throws IOException;
    }

    private final Fs local;
    private final Remote remote;

    public RoutedFs(Fs local, Remote remote) {
        this.local = local;
        this.remote = remote;
    }

    public static boolean isRemote(String path) { return path != null && path.startsWith(SCHEME); }

    private Fs of(String path) throws IOException { return isRemote(path) ? remote.of(path) : local; }

    private Fs both(String from, String to) throws IOException {
        Fs fs = of(from);
        if (fs != of(to)) throw new CrossDevice(null);
        return fs;
    }

    @Override public boolean exclusiveRename(String folder) { return isRemote(folder); }
    @Override public void renameNoReplace(String from, String to) throws IOException { both(from, to).renameNoReplace(from, to); }
    @Override public void rename(String from, String to) throws IOException { both(from, to).rename(from, to); }

    @Override public String child(String folder, String name) {
        if (!isRemote(folder)) return local.child(folder, name);
        return name.isEmpty() ? folder : folder + "/" + name;
    }

    @Override public Directory openDirectory(String path, Stat expected) throws IOException {
        return of(path).openDirectory(path, expected);
    }
    @Override public Stat mkdir(String path) throws IOException { return of(path).mkdir(path); }
    @Override public void rmdir(String path) throws IOException { of(path).rmdir(path); }
    @Override public Stat lstat(String path) throws IOException { return of(path).lstat(path); }
    @Override public InputStream openRead(String path, Stat expected, boolean checkMtime) throws IOException {
        return of(path).openRead(path, expected, checkMtime);
    }
    @Override public Writer createExclusive(String path) throws IOException { return of(path).createExclusive(path); }
    @Override public List<String> list(String folder) throws IOException { return of(folder).list(folder); }
    @Override public List<String> list(String folder, int limit) throws IOException { return of(folder).list(folder, limit); }
    @Override public long freeSpace(String folder) throws IOException { return of(folder).freeSpace(folder); }
    @Override public void appendJournal(String path, byte[] record) throws IOException { of(path).appendJournal(path, record); }
    @Override public void syncDirectory(String folder) throws IOException { of(folder).syncDirectory(folder); }
    @Override public void unlink(String path) throws IOException { of(path).unlink(path); }
    @Override public boolean unlinkUnchanged(String path, Stat expected) throws IOException {
        return of(path).unlinkUnchanged(path, expected);
    }
    @Override public void setMtime(String path, FileTime mtime) throws IOException { of(path).setMtime(path, mtime); }
}

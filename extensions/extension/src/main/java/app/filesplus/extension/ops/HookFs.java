package app.filesplus.extension.ops;

import java.io.IOException;
import java.io.InputStream;
import java.nio.file.attribute.FileTime;
import java.util.List;
import java.util.function.Predicate;

/** Passes everything on to a real {@link Fs}, with the two faults the safety test needs (DESIGN 10.13). */
public class HookFs implements Fs {
    private final Fs base;
    private Predicate<String> corrupt = path -> false;
    private String intrudeAt;
    private byte[] intruder;
    /** How many opened files had their first byte changed. */
    public int corrupted;

    public HookFs(Fs base) { this.base = base; }

    /** Every matching file reads back with its first byte changed, as if it had been written wrongly. */
    public void corruptReadsOf(Predicate<String> path) { corrupt = path; }

    /** The next exclusive create of {@code path} finds {@code bytes} in it once closed, as if another app wrote there. */
    public void intrudeInto(String path, byte[] bytes) {
        intrudeAt = path;
        intruder = bytes;
    }

    @Override public InputStream openRead(String path, Stat expected, boolean checkMtime) throws IOException {
        InputStream in = base.openRead(path, expected, checkMtime);
        if (!corrupt.test(path)) return in;
        corrupted++;
        return new InputStream() {
            private boolean changed;

            @Override public int read() throws IOException {
                byte[] one = new byte[1];
                return read(one, 0, 1) < 0 ? -1 : one[0] & 0xff;
            }

            @Override public int read(byte[] buffer, int offset, int count) throws IOException {
                int read = in.read(buffer, offset, count);
                if (read > 0 && !changed) {
                    buffer[offset] ^= 1;
                    changed = true;
                }
                return read;
            }

            @Override public void close() throws IOException { in.close(); }
        };
    }

    @Override public Writer createExclusive(String path) throws IOException {
        Writer out = base.createExclusive(path);
        if (!path.equals(intrudeAt)) return out;
        intrudeAt = null;
        return new Writer() {
            @Override public Stat stat() throws IOException { return out.stat(); }
            @Override public void write(byte[] buffer, int count) throws IOException { out.write(buffer, count); }
            @Override public void sync() throws IOException { out.sync(); }
            @Override public void close() throws IOException {
                try (Writer closing = out) {
                    closing.write(intruder, intruder.length);
                }
            }
        };
    }

    @Override public Directory openDirectory(String path, Stat expected) throws IOException {
        return base.openDirectory(path, expected);
    }
    @Override public Stat mkdir(String path) throws IOException { return base.mkdir(path); }
    @Override public void rmdir(String path) throws IOException { base.rmdir(path); }
    @Override public Stat lstat(String path) throws IOException { return base.lstat(path); }
    @Override public String child(String folder, String name) { return base.child(folder, name); }
    @Override public List<String> list(String folder) throws IOException { return base.list(folder); }
    @Override public List<String> list(String folder, int limit) throws IOException { return base.list(folder, limit); }
    @Override public long freeSpace(String folder) throws IOException { return base.freeSpace(folder); }
    @Override public void appendJournal(String path, byte[] record) throws IOException { base.appendJournal(path, record); }
    @Override public void rename(String from, String to) throws IOException { base.rename(from, to); }
    @Override public boolean exclusiveRename(String folder) { return base.exclusiveRename(folder); }
    @Override public void renameNoReplace(String from, String to) throws IOException { base.renameNoReplace(from, to); }
    @Override public void syncDirectory(String folder) throws IOException { base.syncDirectory(folder); }
    @Override public void unlink(String path) throws IOException { base.unlink(path); }
    @Override public boolean unlinkUnchanged(String path, Stat expected) throws IOException {
        return base.unlinkUnchanged(path, expected);
    }
    @Override public void setMtime(String path, FileTime mtime) throws IOException { base.setMtime(path, mtime); }
}

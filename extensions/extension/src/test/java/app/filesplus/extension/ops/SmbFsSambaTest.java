package app.filesplus.extension.ops;

import app.filesplus.extension.smb.SmbFs;

import com.hierynomus.security.bc.BCSecurityProvider;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.auth.NtlmAuthenticator;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.share.DiskShare;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.file.DirectoryNotEmptyException;
import java.nio.file.FileAlreadyExistsException;
import java.nio.file.attribute.FileTime;
import java.time.Instant;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Random;
import java.util.concurrent.TimeUnit;

/**
 * SmbFs and the paste engine against a real server. Args: host port share user password. Everything happens in one
 * new folder of the share, which is removed at the end.
 */
public final class SmbFsSambaTest {
    private static final String ROOT = "smb://c0/fpshare";
    private static int checks;
    private static int failed;

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failed++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }

    private interface Step { void run() throws Exception; }

    private static boolean throwsType(Class<?> type, Step step) {
        try {
            step.run();
        } catch (Exception e) {
            if (type.isInstance(e)) return true;
            System.out.println("  unexpected " + e);
        }
        return false;
    }

    private static final class Server implements SmbFs.ShareSource {
        final String[] args;
        Connection connection;
        DiskShare share;
        boolean down;
        int connects;

        Server(String[] args) { this.args = args; }

        @Override public DiskShare acquire() throws IOException {
            if (down) throw new java.net.ConnectException("test: server is down");
            if (share == null || !connection.isConnected()) {
                SMBClient client = new SMBClient(SmbConfig.builder()
                        .withAuthenticators(new NtlmAuthenticator.Factory()).withSecurityProvider(new BCSecurityProvider())
                        .withTimeout(10, TimeUnit.SECONDS).withSoTimeout(10, TimeUnit.SECONDS).build());
                connection = client.connect(args[0], Integer.parseInt(args[1]));
                share = (DiskShare) connection.authenticate(new AuthenticationContext(args[3], args[4].toCharArray(), ""))
                        .connectShare(args[2]);
                connects++;
            }
            return share;
        }

        @Override public void release(DiskShare used) {}
        @Override public void invalidate(DiskShare used) { if (used == share) share = null; }

        void cut() {
            try {
                connection.close(true);
            } catch (IOException ignored) {
                // The point is that it is gone.
            }
        }
    }

    /** The device: placeholders can be replaced and a journal can be appended. */
    private static final class Device extends HookFs {
        final TrashStoreTest.MemFs mem;

        Device(TrashStoreTest.MemFs mem) {
            super(mem);
            this.mem = mem;
            mem.dirs("/vol/from");
            mem.dirs("/app");
        }

        void put(String path, byte[] bytes) { mem.put(path, Type.FILE, 1, bytes); }

        @Override public void rename(String from, String to) throws IOException {
            Stat there = mem.lstat(to);
            if (there != null && there.type == Type.DIRECTORY) mem.rmdir(to);
            else if (there != null) mem.unlink(to);
            mem.rename(from, to);
        }

        @Override public void appendJournal(String path, byte[] record) throws IOException {
            ByteArrayOutputStream all = new ByteArrayOutputStream();
            Stat old = mem.lstat(path);
            if (old != null) all.write(readAll(mem, path));
            all.write(record);
            put(path, all.toByteArray());
        }
    }

    /** Cuts the connection at a chosen point of the engine's work on the server. */
    private static final class Faults extends HookFs {
        final Server server;
        int cutAtWrite;
        boolean stayDown;
        boolean loseRename;

        Faults(Fs base, Server server) {
            super(base);
            this.server = server;
        }

        @Override public Writer createExclusive(String path) throws IOException {
            Writer out = super.createExclusive(path);
            if (!RoutedFs.isRemote(path)) return out;
            return new Writer() {
                @Override public Stat stat() throws IOException { return out.stat(); }
                @Override public void write(byte[] buffer, int count) throws IOException {
                    if (cutAtWrite > 0 && --cutAtWrite == 0) {
                        server.cut();
                        server.down = stayDown;
                    }
                    out.write(buffer, count);
                }
                @Override public void sync() throws IOException { out.sync(); }
                @Override public void close() throws IOException { out.close(); }
            };
        }

        @Override public void renameNoReplace(String from, String to) throws IOException {
            super.renameNoReplace(from, to);
            if (!loseRename) return;
            loseRename = false;
            server.cut();
            server.down = stayDown;
            throw new IOException("test: reply lost");
        }
    }

    private static byte[] readAll(Fs fs, String path) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = fs.openRead(path, fs.lstat(path), true)) {
            byte[] buffer = new byte[1 << 20];
            for (int n; (n = in.read(buffer)) > 0;) out.write(buffer, 0, n);
        }
        return out.toByteArray();
    }

    private static void write(Fs fs, String path, byte[] bytes) throws IOException {
        try (Fs.Writer out = fs.createExclusive(path)) {
            out.write(bytes, bytes.length);
            out.sync();
        }
    }

    private static void deleteTree(Fs fs, String path) throws IOException {
        if (fs.lstat(path).type != Fs.Type.DIRECTORY) {
            fs.unlink(path);
            return;
        }
        for (String name : fs.list(path)) deleteTree(fs, fs.child(path, name));
        fs.rmdir(path);
    }

    private static final class Paste implements JournalPaste.Host, Recovery.Access {
        final Fs fs;
        final Server server;
        final JournalPaste.Outcome outcome = new JournalPaste.Outcome();
        Journal.Item item;

        Paste(Fs fs, Server server) {
            this.fs = fs;
            this.server = server;
        }

        Paste run(String source, String destination, boolean cut) throws IOException {
            Journal journal = new Journal(fs, "/app/journal", "live", System::currentTimeMillis);
            Journal.PathKind kind = cut ? Journal.PathKind.COPY_MOVE : Journal.PathKind.COPY;
            Journal.Job job = journal.begin(cut ? "CUT" : "COPY", destination, ROOT, true, fs.lstat(destination),
                    Collections.singletonList(new Journal.Source(source, "/vol", false, kind, fs, fs.lstat(source), 1000)));
            item = job.items.get(0);
            try {
                JournalPaste.transfer(fs, item, new VerifiedCopy.Job(), null, 1000, this, outcome);
                if (JournalPaste.needsDone(item)) item.done();
            } catch (IOException e) {
                JournalPaste.fail(item, e.toString(), !server.down);
            }
            job.close();
            return this;
        }

        Journal.Item recover() throws IOException {
            return new Recovery(fs, new Journal(fs, "/app/journal", "later", System::currentTimeMillis), this)
                    .run(false).get(0).items.get(0);
        }

        @Override public void beforeCopy(Journal.Item i) {}
        @Override public void checkSourceParent(Journal.Item i) {}
        @Override public boolean mounted(Journal.Item i) { return !server.down; }
        @Override public boolean mounted(String volume) { return !RoutedFs.isRemote(volume) || !server.down; }
        @Override public void checkPaths(Journal.Item i) {}
        @Override public void scan(Journal.Item i) {}
        @Override public void log(String message, Throwable error) {
            System.out.println("  log: " + message + (error == null ? "" : " <- " + error));
        }
    }

    private static void note(String message, Throwable error) { System.out.println("  log: " + message + " <- " + error); }

    private static PasteUndo.Entry undo(Fs fs, Journal.Item item) {
        PasteUndo.Record record = PasteUndo.capture(fs, "u", item.job.destination, PasteUndo.candidates(item.job));
        return PasteUndo.plan(fs, record).ready.get(0);
    }

    private static boolean removeCopy(Fs fs, Journal.Item item) {
        return PasteUndo.removeCopies(fs, undo(fs, item), SmbFsSambaTest::note);
    }

    private static boolean noParts(Fs fs, String folder) throws IOException {
        for (String name : fs.list(folder)) if (name.endsWith(".part")) return false;
        return true;
    }

    public static void main(String[] args) throws Exception {
        Server server = new Server(args);
        int[] changes = {0};
        SmbFs smb = new SmbFs(server, ROOT, 77, () -> changes[0]++);
        Device device = new Device(new TrashStoreTest.MemFs());
        Faults fs = new Faults(new RoutedFs(device, path -> smb), server);
        String base = ROOT + "/t-" + Long.toHexString(System.nanoTime());
        Random random = new Random(7);
        byte[] big = new byte[7 * (1 << 20) + 12345];
        random.nextBytes(big);
        try {
            // ---- the file system itself ----
            check("missing entry and missing parent are null", smb.lstat(base) == null && smb.lstat(base + "/a/b") == null);
            Fs.Stat made = smb.mkdir(base);
            check("mkdir returns the new folder", made.type == Fs.Type.DIRECTORY && made.sameFile(smb.lstat(base))
                    && made.device == 77 && made.inode != 0 && changes[0] > 0);
            check("the share root is a folder", smb.lstat(ROOT).type == Fs.Type.DIRECTORY);
            check("mkdir clash", throwsType(FileAlreadyExistsException.class, () -> smb.mkdir(base)));
            write(smb, base + "/a.bin", big);
            check("large file reads back", Arrays.equals(big, readAll(smb, base + "/a.bin")));
            check("create clash", throwsType(FileAlreadyExistsException.class, () -> smb.createExclusive(base + "/a.bin")));
            check("create clash, other case", throwsType(FileAlreadyExistsException.class, () -> smb.createExclusive(base + "/A.BIN")));
            FileTime time = FileTime.from(Instant.parse("2020-02-03T04:05:06.1234567Z"));
            smb.setMtime(base + "/a.bin", time);
            check("mtime is exact to 100 ns", smb.lstat(base + "/a.bin").mtime.equals(time));
            check("free space", smb.freeSpace(base) > 1 << 30);
            Fs.Stat before = smb.lstat(base + "/a.bin");
            smb.renameNoReplace(base + "/a.bin", base + "/日本語 b.bin");
            check("rename keeps the identity, size and time", before.unchanged(smb.lstat(base + "/日本語 b.bin"))
                    && smb.lstat(base + "/a.bin") == null);
            write(smb, base + "/empty", new byte[0]);
            smb.mkdir(base + "/emptydir");
            smb.mkdir(base + "/emptydir2");
            check("rename never replaces an empty file", throwsType(FileAlreadyExistsException.class,
                    () -> smb.renameNoReplace(base + "/日本語 b.bin", base + "/empty")) && smb.lstat(base + "/empty").size == 0);
            check("rename never replaces, other case", throwsType(FileAlreadyExistsException.class,
                    () -> smb.renameNoReplace(base + "/日本語 b.bin", base + "/EMPTY")));
            check("rename never replaces an empty folder", throwsType(FileAlreadyExistsException.class,
                    () -> smb.renameNoReplace(base + "/emptydir", base + "/emptydir2")));
            check("no replacing rename at all", throwsType(IOException.class,
                    () -> smb.rename(base + "/empty", base + "/other")));
            check("list with a limit", smb.list(base).size() == 4 && smb.list(base, 1).size() == 1);
            check("a folder with content is not removed", throwsType(DirectoryNotEmptyException.class, () -> smb.rmdir(base)));
            check("unlink refuses a folder", throwsType(IOException.class, () -> smb.unlink(base + "/emptydir"))
                    && smb.lstat(base + "/emptydir") != null);
            smb.rmdir(base + "/emptydir");
            smb.unlink(base + "/empty");
            check("removed", smb.lstat(base + "/emptydir") == null && smb.lstat(base + "/empty") == null);
            check("a stale stat is refused", throwsType(Fs.SourceChanged.class, () -> smb.openRead(base + "/日本語 b.bin",
                    new Fs.Stat(Fs.Type.FILE, 1, time, before.inode, 77), true)));
            check("a path outside the share is refused", throwsType(IOException.class, () -> smb.lstat("smb://c0/other/x"))
                    && throwsType(IOException.class, () -> smb.lstat(base + "/../x")));
            check("device to server is another volume", throwsType(Fs.CrossDevice.class,
                    () -> fs.rename("/vol/from", base + "/x")));
            server.cut();
            int connects = server.connects;
            check("a read reconnects", smb.lstat(base) != null && server.connects == connects + 1);
            server.cut();
            server.down = true;
            check("unreachable is an error, not a missing entry", throwsType(IOException.class, () -> smb.lstat(base)));
            server.down = false;

            // ---- the paste engine ----
            String to = base + "/to";
            smb.mkdir(to);
            device.put("/vol/from/動画.mp4", big);
            Paste move = new Paste(fs, server).run("/vol/from/動画.mp4", to, true);
            check("cut: copied and the source is in the trash", move.item.phase == Journal.Phase.DONE
                    && Arrays.equals(big, readAll(smb, to + "/動画.mp4")) && !device.mem.has("/vol/from/動画.mp4")
                    && device.mem.has("/vol/.FilesPlus/trash/" + move.item.trashId + "/動画.mp4"));
            device.put("/vol/from/動画.mp4", new byte[]{1, 2, 3});
            Paste clash = new Paste(fs, server).run("/vol/from/動画.mp4", to, false);
            check("copy: a taken name becomes (1)", clash.item.phase == Journal.Phase.DONE
                    && (to + "/動画 (1).mp4").equals(clash.outcome.target) && smb.lstat(to + "/動画 (1).mp4").size == 3
                    && smb.lstat(to + "/動画.mp4").size == big.length && device.mem.has("/vol/from/動画.mp4"));

            device.mem.dirs("/vol/from/F/sub/deep");
            device.mem.dirs("/vol/from/F/none");
            device.put("/vol/from/F/x", Arrays.copyOf(big, 2_000_000));
            device.put("/vol/from/F/zero", new byte[0]);
            device.put("/vol/from/F/sub/deep/y", new byte[]{9});
            Paste tree = new Paste(fs, server).run("/vol/from/F", to, false);
            check("copy: folder", tree.item.phase == Journal.Phase.DONE && smb.lstat(to + "/F/none") != null
                    && smb.lstat(to + "/F/zero").size == 0 && readAll(smb, to + "/F/sub/deep/y")[0] == 9
                    && smb.lstat(to + "/F/x").size == 2_000_000);
            Paste treeMove = new Paste(fs, server).run("/vol/from/F", to, true);
            check("cut: folder to a taken name", treeMove.item.phase == Journal.Phase.DONE
                    && smb.lstat(to + "/F (1)/sub/deep/y") != null && !device.mem.has("/vol/from/F"));
            check("no temporary entries", noParts(smb, to));

            // ---- undo ----
            check("undo: the cut folder's copy goes completely", removeCopy(fs, treeMove.item)
                    && smb.lstat(to + "/F (1)") == null && smb.lstat(to + "/F/x") != null);
            PasteUndo.Entry copied = undo(fs, tree.item);
            write(smb, to + "/F/added later", new byte[]{1});
            smb.unlink(to + "/F/x");
            write(smb, to + "/F/x", Arrays.copyOf(big, 2_000_000));
            check("undo: replaced and added files stay", !PasteUndo.removeCopies(fs, copied, SmbFsSambaTest::note)
                    && smb.lstat(to + "/F/x") != null && smb.lstat(to + "/F/added later") != null
                    && smb.lstat(to + "/F/zero") == null && smb.lstat(to + "/F/sub") == null);
            PasteUndo.Entry single = undo(fs, clash.item);
            smb.setMtime(to + "/動画 (1).mp4", time);
            check("undo: a file with another time stays", !PasteUndo.removeCopies(fs, single, SmbFsSambaTest::note)
                    && smb.lstat(to + "/動画 (1).mp4") != null);
            check("undo: a missing file counts as removed", smb.unlinkUnchanged(to + "/never", single.targetStat));
            PasteUndo.Entry lost = undo(fs, move.item);
            server.cut();
            server.down = true;
            check("undo: unreachable is not removed", !PasteUndo.removeCopies(fs, lost, SmbFsSambaTest::note));
            server.down = false;
            check("undo: back again", PasteUndo.removeCopies(fs, lost, SmbFsSambaTest::note)
                    && smb.lstat(to + "/動画.mp4") == null);

            // ---- failures ----
            device.put("/vol/from/cut.bin", big);
            fs.cutAtWrite = 3;
            Paste again = new Paste(fs, server).run("/vol/from/cut.bin", to, true);
            check("cut off while writing: the second attempt finishes", again.item.phase == Journal.Phase.DONE
                    && Arrays.equals(big, readAll(smb, to + "/cut.bin")) && noParts(smb, to));

            device.put("/vol/from/gone.bin", big);
            fs.cutAtWrite = 3;
            fs.stayDown = true;
            Paste down = new Paste(fs, server).run("/vol/from/gone.bin", to, true);
            check("server gone: failed, source kept", !down.item.phase.terminal() && device.mem.has("/vol/from/gone.bin"));
            check("server gone: recovery waits", "PENDING_VOLUME".equals(down.recover().recovery));
            server.down = false;
            fs.stayDown = false;
            check("server back: recovery removes the part and keeps the source", down.recover().phase == Journal.Phase.ROLLED_BACK
                    && noParts(smb, to) && smb.lstat(to + "/gone.bin") == null && device.mem.has("/vol/from/gone.bin"));

            device.put("/vol/from/reply.bin", big);
            fs.loseRename = true;
            Paste reply = new Paste(fs, server).run("/vol/from/reply.bin", to, true);
            check("lost rename reply: settled by looking", reply.item.phase == Journal.Phase.DONE
                    && smb.lstat(to + "/reply.bin") != null && smb.lstat(to + "/reply (1).bin") == null
                    && !device.mem.has("/vol/from/reply.bin"));

            device.put("/vol/from/reply2.bin", big);
            fs.loseRename = true;
            fs.stayDown = true;
            Paste unknown = new Paste(fs, server).run("/vol/from/reply2.bin", to, true);
            check("lost reply and server gone: source kept", unknown.item.phase == Journal.Phase.RESERVING
                    && device.mem.has("/vol/from/reply2.bin"));
            server.down = false;
            check("lost reply: recovery finishes the move", unknown.recover().phase == Journal.Phase.DONE
                    && Arrays.equals(big, readAll(smb, to + "/reply2.bin")) && !device.mem.has("/vol/from/reply2.bin")
                    && smb.lstat(to + "/reply2 (1).bin") == null);
        } finally {
            server.down = false;
            deleteTree(smb, base);
        }
        System.out.println(checks + " checks, " + (failed == 0 ? "ALL PASS" : failed + " FAILED"));
        System.exit(failed == 0 ? 0 : 1);
    }
}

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
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.TreeMap;

/** Fault injection through the same Fs mutations and journal callbacks as the paste engine. */
public final class JournalRecoverySelfTest {
    private static final long NOW = 1_793_000_000_000L;
    private static final long SEED = Long.getLong("seed", 0x5f11e5L);
    private static final String LOG = "/app/journal";
    private static final byte[] PAYLOAD = {14, 71, -11, 0, 71, 23};
    private static final String SOURCE = "/primary/from/entry";
    private enum Fault { EIO, SHORT_WRITE, ENOSPC }

    private static final class Crash extends Error {}

    private static final class Node {
        final Fs.Type type;
        final long inode;
        final long device;
        long time;
        byte[] data = new byte[0];

        Node(Fs.Type type, long inode, long device, long time) {
            this.type = type;
            this.inode = inode;
            this.device = device;
            this.time = time;
        }

        Fs.Stat stat() {
            return new Fs.Stat(type, data.length, FileTime.fromMillis(time), inode, device);
        }
    }

    private static final class FaultFs implements Fs {
        final Map<String, Node> nodes = new LinkedHashMap<>();
        int callers;
        int mutations;
        int crashAt;
        int faultAt;
        Fault fault;
        String lastEffect;
        boolean dead;
        /** Every unlink and rmdir, with its exact path. */
        final List<String> removed = new ArrayList<>();
        /** Fails the rename of this exact path into the trash while set. */
        String failTrashOf;
        /** Someone else's empty entry takes this name right before the exclusive rename to it. */
        String intrudeAt;
        /** The next exclusive rename takes effect, but its reply is lost; true also cuts the server off. */
        Boolean loseReply;
        boolean offline;

        private static String name(String path) { return path.replace('\\', '/'); }
        private static String parent(String path) { return path.substring(0, path.lastIndexOf('/')); }

        private boolean call(boolean writable) throws IOException {
            if (dead) throw new Crash();
            if (++callers != faultAt) return false;
            if (fault == Fault.SHORT_WRITE && writable) return true;
            if (fault == Fault.ENOSPC) throw new NoSpace(new IOException("injected ENOSPC"));
            throw new IOException("injected EIO");
        }

        private void effect(String operation, String path) {
            lastEffect = operation + " " + path;
            if (++mutations == crashAt) {
                dead = true;
                throw new Crash();
            }
        }

        void resetFaults() {
            faultAt = 0;
            crashAt = 0;
            dead = false;
            failTrashOf = null;
            loseReply = null;
            offline = false;
        }

        private static boolean remote(String path) { return path.startsWith("smb://"); }

        private void online(String path) throws IOException {
            if (offline && remote(path)) throw new IOException("injected disconnect");
        }

        /** The volume comes back with new inode and device numbers, like a re-inserted SD card. */
        void remount(String volume) {
            for (Map.Entry<String, Node> entry : nodes.entrySet()) {
                String path = entry.getKey();
                if (!path.equals(volume) && !path.startsWith(volume + "/")) continue;
                Node old = entry.getValue();
                Node fresh = new Node(old.type, old.inode + 50_000, 3, old.time);
                fresh.data = old.data;
                entry.setValue(fresh);
            }
        }

        void seed(String path, Type type, byte[] data) {
            Node node = new Node(type, nodes.size() + 1, path.startsWith("/sd") ? 2 : remote(path) ? 3 : 1, NOW - 20_000);
            node.data = data.clone();
            nodes.put(path, node);
        }

        private Node create(String path, Type type) throws IOException {
            path = name(path);
            Node folder = nodes.get(parent(path));
            if (folder == null || folder.type != Type.DIRECTORY) throw new IOException("Missing parent: " + path);
            if (nodes.containsKey(path)) throw new FileAlreadyExistsException(path);
            Node node = new Node(type, 1000L + mutations, folder.device, NOW + callers);
            nodes.put(path, node);
            return node;
        }

        @Override public Directory openDirectory(String path, Stat expected) throws IOException {
            call(false);
            Node node = nodes.get(name(path));
            if (node == null || node.type != Type.DIRECTORY || !expected.sameFile(node.stat())) {
                throw new SourceChanged(path);
            }
            return new Directory() {
                @Override public String path() { return name(path); }
                @Override public void close() {}
            };
        }

        @Override public Stat mkdir(String path) throws IOException {
            call(false);
            Node node = create(path, Type.DIRECTORY);
            effect("mkdir", path);
            return node.stat();
        }

        @Override public void rmdir(String path) throws IOException {
            call(false);
            if (!children(path).isEmpty()) throw new DirectoryNotEmptyException(path);
            nodes.remove(name(path));
            removed.add(name(path));
            effect("rmdir", path);
        }

        @Override public Stat lstat(String path) throws IOException {
            call(false);
            online(path);
            Node node = nodes.get(name(path));
            return node == null ? null : node.stat();
        }

        @Override public InputStream openRead(String path, Stat expected, boolean checkMtime) throws IOException {
            call(false);
            Node node = nodes.get(name(path));
            if (node == null || node.type != Type.FILE || !(checkMtime ? expected.unchanged(node.stat())
                    : expected.sameFileAndSize(node.stat()))) throw new SourceChanged(path);
            ByteArrayInputStream bytes = new ByteArrayInputStream(node.data);
            return new InputStream() {
                @Override public int read() throws IOException {
                    call(false);
                    return bytes.read();
                }

                @Override public int read(byte[] buffer, int offset, int count) throws IOException {
                    call(false);
                    return bytes.read(buffer, offset, count);
                }
            };
        }

        @Override public Writer createExclusive(String path) throws IOException {
            call(false);
            Node node = create(path, Type.FILE);
            effect("create", path);
            return new Writer() {
                @Override public Stat stat() throws IOException {
                    call(false);
                    return node.stat();
                }

                @Override public void write(byte[] buffer, int count) throws IOException {
                    boolean shortWrite = call(true);
                    int length = shortWrite ? count / 2 : count;
                    int offset = node.data.length;
                    node.data = Arrays.copyOf(node.data, offset + length);
                    System.arraycopy(buffer, 0, node.data, offset, length);
                    effect("write", path);
                }

                @Override public void sync() throws IOException {
                    call(false);
                    effect("sync", path);
                }

                @Override public void close() {}
            };
        }

        @Override public String child(String folder, String name) {
            return name.isEmpty() ? name(folder) : name(folder) + "/" + name;
        }

        @Override public List<String> list(String folder) throws IOException { return list(folder, Integer.MAX_VALUE); }

        @Override public List<String> list(String folder, int limit) throws IOException {
            call(false);
            List<String> children = children(folder);
            return children.subList(0, Math.min(limit, children.size()));
        }

        private List<String> children(String folder) {
            String prefix = name(folder) + "/";
            List<String> children = new ArrayList<>();
            for (String remaining : nodes.keySet()) {
                if (remaining.startsWith(prefix) && remaining.indexOf('/', prefix.length()) == -1) {
                    children.add(remaining.substring(prefix.length()));
                }
            }
            return children;
        }

        @Override public long freeSpace(String folder) throws IOException {
            call(false);
            return Long.MAX_VALUE;
        }

        @Override public void appendJournal(String path, byte[] record) throws IOException {
            boolean shortWrite = call(true);
            Node node = nodes.get(path);
            if (node == null) node = create(path, Type.FILE);
            int offset = node.data.length;
            boolean torn = offset != 0 && node.data[offset - 1] != '\n';
            int written = shortWrite ? record.length / 2 : record.length;
            node.data = Arrays.copyOf(node.data, offset + written + (torn ? 2 : 0));
            if (torn) {
                node.data[offset++] = '!';
                node.data[offset++] = '\n';
            }
            System.arraycopy(record, 0, node.data, offset, written);
            effect("append " + new String(record, StandardCharsets.UTF_8), path);
            if (shortWrite) throw new IOException("torn append");
        }

        @Override public void rename(String from, String to) throws IOException {
            call(false);
            from = name(from);
            to = name(to);
            require(!remote(to), "A replacing rename on the server: " + to);
            Node original = nodes.get(from);
            if (original == null) throw new IOException("Missing source: " + from);
            if (from.equals(failTrashOf) && to.contains("/.FilesPlus/trash/")) throw new IOException("injected trash EIO");
            if (nodes.get(parent(to)).device != original.device) throw new CrossDevice(null);
            if (!children(to).isEmpty()) throw new DirectoryNotEmptyException(to);
            Map<String, Node> moved = new LinkedHashMap<>();
            for (String path : new ArrayList<>(nodes.keySet())) {
                if (path.equals(from) || path.startsWith(from + "/")) {
                    moved.put(to + path.substring(from.length()), nodes.remove(path));
                }
            }
            nodes.putAll(moved);
            effect("rename " + from + " to", to);
        }

        @Override public boolean exclusiveRename(String folder) { return remote(folder); }

        @Override public void renameNoReplace(String from, String to) throws IOException {
            call(false);
            require(remote(from) && remote(to), "An exclusive rename off the server: " + to);
            if (to.equals(intrudeAt)) {
                intrudeAt = null;
                seed(to, nodes.get(from).type, new byte[0]);
            }
            if (nodes.containsKey(to)) throw new FileAlreadyExistsException(to);
            if (!nodes.containsKey(from)) throw new IOException("Missing source: " + from);
            for (String path : new ArrayList<>(nodes.keySet())) {
                if (path.equals(from) || path.startsWith(from + "/")) {
                    nodes.put(to + path.substring(from.length()), nodes.remove(path));
                }
            }
            effect("renameNoReplace " + from + " to", to);
            if (loseReply != null) {
                offline = loseReply;
                loseReply = null;
                throw new IOException("injected lost reply");
            }
        }

        @Override public void syncDirectory(String folder) throws IOException {
            call(false);
            effect("syncDirectory", folder);
        }

        @Override public void unlink(String path) throws IOException {
            call(false);
            String name = name(path);
            Node node = nodes.get(name);
            if (node == null) throw new java.nio.file.NoSuchFileException(name);
            if (node.type == Type.DIRECTORY) throw new IOException("unlink of a directory: " + name);
            nodes.remove(name);
            removed.add(name);
            effect("unlink", path);
        }

        @Override public void setMtime(String path, FileTime mtime) throws IOException {
            call(false);
            nodes.get(name(path)).time = mtime.toMillis();
            effect("setMtime", path);
        }

        String disk(boolean journal) {
            Map<String, String> snapshot = new TreeMap<>();
            nodes.forEach((path, node) -> {
                if (journal || !path.startsWith(LOG)) snapshot.put(path, node.type + " " + Arrays.toString(node.data));
            });
            return snapshot.toString();
        }
    }

    private static final byte[] CLASH = {99, 98};

    /** One paste of a single item, run through the same JournalPaste steps as TabMove. */
    private static final class Scenario implements Recovery.Access, JournalPaste.Host {
        final FaultFs fs = new FaultFs();
        final boolean folder;
        final String volume;
        final String sourceVolume;
        final String source;
        final String destination;
        final Journal.PathKind kind;
        final boolean clash;
        final boolean trashFails;
        final boolean remount;
        boolean intruder;
        boolean mounted = true;
        int scans;
        int limit = 51;

        Scenario(boolean folder, Journal.PathKind kind, String sourceVolume, String volume, boolean clash,
                 boolean trashFails, boolean remount) {
            this.folder = folder;
            this.kind = kind;
            this.sourceVolume = sourceVolume;
            this.volume = volume;
            this.clash = clash;
            this.trashFails = trashFails;
            this.remount = remount;
            source = sourceVolume + "/from/entry";
            destination = volume + "/to";
            for (String dir : new String[]{"/", "/app", "/primary", "/primary/from", "/sd", "/sd/from",
                    "/primary/to", "/sd/to", SHARE, SHARE + "/to"}) {
                fs.seed(dir, Fs.Type.DIRECTORY, new byte[0]);
            }
            if (folder) {
                fs.seed(source, Fs.Type.DIRECTORY, new byte[0]);
                fs.seed(source + "/nested", Fs.Type.DIRECTORY, new byte[0]);
                fs.seed(source + "/nested/file", Fs.Type.FILE, PAYLOAD);
                fs.seed(source + "/zero", Fs.Type.FILE, new byte[0]);
            } else {
                fs.seed(source, Fs.Type.FILE, PAYLOAD);
            }
            fs.seed(destination + "/unrelated", Fs.Type.FILE, PAYLOAD);
            if (clash) fs.seed(destination + "/entry", Fs.Type.FILE, CLASH);
        }

        Journal journal(String owner) { return new Journal(fs, LOG, owner, () -> NOW); }

        Journal.Job begin(Journal journal) throws IOException {
            return journal.begin(kind == Journal.PathKind.COPY ? "COPY" : "CUT", destination, volume,
                    !volume.equals("/primary"), fs.lstat(destination), Collections.singletonList(new Journal.Source(
                            source, sourceVolume, sourceVolume.equals("/sd"), kind, fs, fs.lstat(source), limit)));
        }

        /** Mirrors TabMove.transfer for one item: transfer, record a failure, then done() after the scan. */
        Journal.Item execute() throws IOException {
            Journal.Job job = begin(journal("first"));
            Journal.Item item = job.items.get(0);
            if (trashFails) fs.failTrashOf = source;
            try {
                try {
                    JournalPaste.transfer(fs, item, new VerifiedCopy.Job(), null, 51, this, new JournalPaste.Outcome());
                } catch (IOException e) {
                    JournalPaste.fail(item, e.toString(), mounted);
                    return item;
                }
                if (JournalPaste.needsDone(item)) item.done();
                return item;
            } finally {
                if (!fs.dead) job.close();
            }
        }

        List<Journal.Job> recover() throws IOException { return new Recovery(fs, journal("second"), this).run(false); }

        void afterCrash() {
            fs.resetFaults();
            if (remount) fs.remount("/sd");
            if (remount) fs.remount(SHARE);
        }

        @Override public boolean mounted(String root) { return mounted || !volume.equals(root); }
        @Override public void checkPaths(Journal.Item item) {}
        @Override public void scan(Journal.Item item) { scans++; }
        @Override public void log(String message, Throwable error) {
            if (fs.dead) throw new Crash();
        }
        @Override public void beforeCopy(Journal.Item item) {}
        @Override public void checkSourceParent(Journal.Item item) {}
        @Override public boolean mounted(Journal.Item item) { return mounted; }

        String target() { return destination + "/" + (clash || intruder ? VerifiedCopy.candidate("entry", folder, 1) : "entry"); }

        boolean complete(String path) {
            Node node = fs.nodes.get(path);
            if (node == null) return false;
            if (!folder) return node.type == Fs.Type.FILE && Arrays.equals(PAYLOAD, node.data);
            Node leaf = fs.nodes.get(path + "/nested/file");
            Node zero = fs.nodes.get(path + "/zero");
            return node.type == Fs.Type.DIRECTORY && leaf != null && Arrays.equals(PAYLOAD, leaf.data)
                    && zero != null && zero.type == Fs.Type.FILE && zero.data.length == 0;
        }

        void check() {
            String target = target();
            String trash = sourceVolume + "/.FilesPlus/trash/";
            boolean trashed = fs.nodes.keySet().stream().anyMatch(path -> path.startsWith(trash)
                    && path.endsWith("/entry") && complete(path));
            require(complete(source) || complete(target) || trashed, "No complete source, destination or trash");
            require(kind != Journal.PathKind.COPY || complete(source), "A copy changed its source");
            require(!fs.nodes.containsKey(target) || complete(target), "Incomplete final entry or placeholder");
            require(Arrays.equals(fs.nodes.get(destination + "/unrelated").data, PAYLOAD), "Changed unrelated entry");
            Node other = fs.nodes.get(destination + "/entry");
            require(!intruder || fs.intrudeAt != null || (other != null && other.data.length == 0),
                    "Removed or changed someone else's empty entry");
            require(!clash || Arrays.equals(fs.nodes.get(destination + "/entry").data, CLASH), "Changed clashing entry");
            for (String path : fs.nodes.keySet()) {
                require(!path.contains(".part") && !path.endsWith("manifest.json.tmp"), "Left temporary entry: " + path);
                require(!path.contains("/.FilesPlus/trash/") || !path.endsWith("/entry") || complete(path),
                        "Left trash placeholder: " + path);
            }
            checkRemovals();
        }

        /** Every unlink and rmdir hit an exact journaled temp, placeholder or trash path (or the journal itself). */
        void checkRemovals() {
            java.util.Set<String> exact = new java.util.HashSet<>();
            List<String> temps = new ArrayList<>();
            for (Map.Entry<String, Node> file : fs.nodes.entrySet()) {
                if (!file.getKey().startsWith(LOG + "/") || !file.getKey().endsWith(".jsonl")) continue;
                for (String line : new String(file.getValue().data, StandardCharsets.UTF_8).split("\n")) {
                    Map<String, Object> record;
                    try {
                        record = JournalJson.decode(line);
                    } catch (RuntimeException torn) {
                        continue;
                    }
                    if ("PLAN".equals(record.get("kind"))) {
                        for (Object object : (List<?>) record.get("items")) {
                            @SuppressWarnings("unchecked") Map<String, Object> item = (Map<String, Object>) object;
                            String dest = (String) record.get("destination");
                            temps.add(dest + "/" + item.get("temp"));
                            String opDir = item.get("volume") + "/.FilesPlus/trash/" + item.get("trashId");
                            exact.add(opDir + "/entry");
                            exact.add(opDir + "/manifest.json.tmp");
                        }
                    } else if ("STATE".equals(record.get("kind")) && record.get("name") != null
                            && !FaultFs.remote(destination)) {
                        exact.add(destination + "/" + record.get("name"));
                    }
                }
            }
            for (String path : fs.removed) {
                if (path.startsWith(LOG + "/") || exact.contains(path)) continue;
                boolean temp = false;
                for (String root : temps) temp |= path.equals(root) || path.startsWith(root + "/");
                require(temp, "Removed an entry the journal does not name: " + path);
            }
        }
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }

    private static final String SHARE = "smb://c/share";
    private static final int SCENARIOS = 28;

    private static Scenario intruded(Scenario work) {
        work.intruder = true;
        work.fs.intrudeAt = work.destination + "/entry";
        return work;
    }

    private static Scenario scenario(int kind) {
        boolean tree = (kind & 1) != 0;
        String p = "/primary";
        String sd = "/sd";
        switch (kind / 2) {
            case 0: return new Scenario(tree, Journal.PathKind.RENAME, p, p, false, false, false);
            case 1: return new Scenario(tree, Journal.PathKind.COPY_MOVE, p, sd, false, false, false);
            case 2: return new Scenario(tree, Journal.PathKind.COPY, p, p, false, false, false);
            case 3: return new Scenario(tree, Journal.PathKind.COPY, p, sd, false, false, false);
            // Planned as a rename, but the destination is another device: EXDEV falls back to a verified copy.
            case 4: return new Scenario(tree, Journal.PathKind.RENAME, p, sd, false, false, false);
            // Source on the removable volume (SD-side trash, no inode checks), re-inserted before recovery.
            case 5: return new Scenario(tree, Journal.PathKind.COPY_MOVE, sd, p, false, false, true);
            // An existing entry takes the name: "entry (1)" through the RESERVING rule.
            case 6: return new Scenario(tree, Journal.PathKind.COPY_MOVE, p, sd, true, false, false);
            case 7: return new Scenario(tree, Journal.PathKind.RENAME, p, p, true, false, false);
            // The source cannot go to the trash during the live paste: FAILED, source kept.
            case 8: return new Scenario(tree, Journal.PathKind.COPY_MOVE, p, sd, false, true, false);
            // A server share: no placeholder, an exclusive rename, no stable inode after a reconnect.
            case 10: return new Scenario(tree, Journal.PathKind.COPY_MOVE, p, SHARE, false, false, true);
            case 11: return new Scenario(tree, Journal.PathKind.COPY, p, SHARE, true, false, false);
            case 12: return intruded(new Scenario(tree, Journal.PathKind.COPY_MOVE, p, SHARE, false, false, false));
            case 13: return new Scenario(tree, Journal.PathKind.COPY_MOVE, p, SHARE, false, true, false);
            default: return new Scenario(tree, Journal.PathKind.COPY_MOVE, sd, p, false, true, false);
        }
    }

    private static int[] steps() throws IOException {
        int[] steps = new int[SCENARIOS];
        for (int kind = 0; kind < steps.length; kind++) {
            Scenario work = scenario(kind);
            Journal.Item item = work.execute();
            work.check();
            if (work.trashFails) {
                require(item.phase == Journal.Phase.FAILED && Journal.SOURCE_TRASH_FAILED.equals(item.reason)
                        && work.complete(work.source) && work.complete(work.target()),
                        "case=" + kind + ": a failed trash move did not end as FAILED with the source kept");
                work.fs.resetFaults();
                String settled = work.fs.disk(false);
                work.recover();
                require(settled.equals(work.fs.disk(false)), "case=" + kind + ": recovery touched a kept source");
            } else {
                require(item.phase == Journal.Phase.DONE, "case=" + kind + ": paste did not finish, " + item.phase);
                require(work.complete(work.target()), "case=" + kind + ": no complete destination");
            }
            steps[kind] = work.fs.mutations;
        }
        return steps;
    }

    private static int crashSweep(int[] steps) throws IOException {
        int count = 0;
        for (int kind = 0; kind < steps.length; kind++) {
            for (int crashPoint = 1; crashPoint <= steps[kind]; crashPoint++) {
                Scenario work = scenario(kind);
                work.fs.crashAt = crashPoint;
                try {
                    work.execute();
                    throw new AssertionError("Unreached crash");
                } catch (Crash expected) {
                    String effect = work.fs.lastEffect;
                    work.afterCrash();
                    try {
                        work.recover();
                        work.check();
                        String settled = work.fs.disk(true);
                        work.recover();
                        require(settled.equals(work.fs.disk(true)), "Repeated recovery changed the journal or disk");
                    } catch (Throwable failure) {
                        throw new AssertionError("case=" + kind + " crash=" + crashPoint + " effect=" + effect, failure);
                    }
                }
                count++;
            }
        }
        return count;
    }

    private static void randomFaults(int[] steps) {
        Random random = new Random(SEED);
        for (int run = 0; run < 1000; run++) {
            int kind = random.nextInt(steps.length);
            Scenario work = scenario(kind);
            work.fs.crashAt = 1 + random.nextInt(steps[kind]);
            work.fs.faultAt = 1 + random.nextInt(steps[kind] * 3);
            work.fs.fault = Fault.values()[random.nextInt(Fault.values().length)];
            try {
                try {
                    work.execute();
                } catch (Crash | IOException | Journal.WriteFailure expected) {
                    // Recovery starts with the bytes and entries that survived the simulated failure.
                }
                work.afterCrash();
                work.recover();
                work.check();
            } catch (Throwable failure) {
                throw new AssertionError("seed=" + SEED + " run=" + run + " case=" + kind
                        + " fault=" + work.fs.fault + " last effect=" + work.fs.lastEffect, failure);
            }
        }
    }

    /** The server renamed the entry but the answer never came back. */
    private static int lostReplies() throws IOException {
        for (int kind = 20; kind < 22; kind++) {
            Scenario online = scenario(kind);
            online.fs.loseReply = false;
            require(online.execute().phase == Journal.Phase.DONE, "A lost reply was not settled by looking");
            online.check();

            Scenario cut = scenario(kind);
            cut.fs.loseReply = true;
            require(cut.execute().phase == Journal.Phase.RESERVING && cut.complete(cut.source),
                    "An unknown outcome did not keep the source and its record");
            cut.afterCrash();
            require(cut.recover().get(0).items.get(0).phase == Journal.Phase.DONE, "Recovery missed the published copy");
            require(!cut.fs.nodes.containsKey(cut.destination + "/" + VerifiedCopy.candidate("entry", cut.folder, 1)),
                    "A second copy was made");
            cut.check();

            // Published, then removed or replaced by someone else before recovery: the source stays.
            Scenario gone = scenario(kind);
            gone.fs.loseReply = true;
            gone.execute();
            gone.afterCrash();
            gone.fs.nodes.keySet().removeIf(path -> path.startsWith(gone.destination + "/entry"));
            gone.fs.seed(gone.destination + "/entry", gone.folder ? Fs.Type.DIRECTORY : Fs.Type.FILE, new byte[0]);
            require(gone.recover().get(0).items.get(0).phase == Journal.Phase.FAILED && gone.complete(gone.source)
                    && gone.fs.nodes.containsKey(gone.destination + "/entry"), "Recovery touched another entry");

            Scenario changed = scenario(kind);
            Journal.Item item = changed.begin(changed.journal("first")).items.get(0);
            JournalPaste.Host late = new JournalPaste.Host() {
                @Override public void beforeCopy(Journal.Item i) {}
                @Override public void checkSourceParent(Journal.Item i) {
                    String leaf = changed.target() + (changed.folder ? "/nested/file" : "");
                    changed.fs.nodes.get(leaf).data = new byte[]{1};
                }
                @Override public boolean mounted(Journal.Item i) { return true; }
                @Override public void log(String message, Throwable error) {}
            };
            JournalPaste.Outcome outcome = new JournalPaste.Outcome();
            JournalPaste.transfer(changed.fs, item, new VerifiedCopy.Job(), null, 51, late, outcome);
            require(outcome.sourceKept && changed.complete(changed.source), "Trashed a source whose copy changed");
        }
        return 8;
    }

    /** The saved connection was deleted: every item ends at once and nothing on the device is lost. */
    private static int deletedConnection(int[] steps) throws IOException {
        int count = 0;
        for (int kind = 20; kind < 28; kind++) {
            for (int crashPoint = 1; crashPoint <= steps[kind]; crashPoint++) {
                Scenario work = scenario(kind);
                work.fs.crashAt = crashPoint;
                try {
                    work.execute();
                    throw new AssertionError("Unreached crash");
                } catch (Crash expected) {
                    work.afterCrash();
                }
                work.mounted = false;
                java.util.Set<String> server = new java.util.HashSet<>(work.fs.nodes.keySet());
                server.removeIf(path -> !FaultFs.remote(path));
                Recovery.Access deleted = new Recovery.Access() {
                    @Override public boolean mounted(String root) { return work.mounted(root); }
                    @Override public String gone(String root) { return FaultFs.remote(root) ? "CONNECTION_DELETED" : null; }
                    @Override public void checkPaths(Journal.Item item) {}
                    @Override public void scan(Journal.Item item) {}
                    @Override public void log(String message, Throwable error) {}
                };
                List<Journal.Job> jobs = new Recovery(work.fs, work.journal("second"), deleted).run(false);
                for (Journal.Job job : jobs) {
                    require(job.finished(), "case=" + kind + " crash=" + crashPoint + ": left unfinished");
                }
                String trash = work.sourceVolume + "/.FilesPlus/trash/";
                boolean trashed = false;
                for (String path : work.fs.nodes.keySet()) {
                    if (!path.startsWith(trash)) continue;
                    require(!path.endsWith("manifest.json.tmp"), "Left a temporary manifest");
                    if (path.endsWith("/entry")) {
                        require(work.complete(path), "case=" + kind + " crash=" + crashPoint + ": left a trash placeholder");
                        trashed = true;
                    }
                }
                require(work.complete(work.source) || trashed, "case=" + kind + " crash=" + crashPoint + ": lost the source");
                server.removeAll(work.fs.nodes.keySet());
                require(server.isEmpty(), "Touched the server of a deleted connection");
                count++;
            }
        }
        return count;
    }

    private static int skippedJobs() throws IOException {
        Scenario work = scenario(20);
        work.begin(work.journal("first"));
        String disk = work.fs.disk(true);
        new Recovery(work.fs, work.journal("second"), new Recovery.Access() {
            @Override public boolean mounted(String root) { throw new AssertionError("Looked at a skipped job"); }
            @Override public boolean skip(Journal.Job job) { return FaultFs.remote(job.volume); }
            @Override public void checkPaths(Journal.Item item) {}
            @Override public void scan(Journal.Item item) {}
            @Override public void log(String message, Throwable error) {}
        }).run(false);
        require(disk.equals(work.fs.disk(true)), "A skipped job was changed");

        // A paste with items that wait for a preview is still running while another paste triggers a recovery.
        Scenario held = scenario(20);
        Journal log = held.journal("first");
        held.begin(log);
        int before = held.fs.mutations;
        new Recovery(held.fs, log, held).run(false);
        require(held.fs.mutations == before, "Automatic recovery touched a live job");
        return 2;
    }

    private static int journalCases() throws IOException {
        Scenario work = scenario(4);
        Journal log = work.journal("first");
        Journal.Job active = work.begin(log);
        String file = active.dayFile;
        work.fs.appendJournal(file, ("{\"kind\":\"FUTURE\",\"data\":[true,1.5]}\n"
                + "{\"kind\":\"STATE\",\"opId\":\"" + active.id + "\",\"item\":0,\"state\":\"PLANNED\","
                + "\"future\":{\"items\":[false,{\"q\":null}]}}\n").getBytes(StandardCharsets.UTF_8));
        work.fs.nodes.get(file).data = concat(work.fs.nodes.get(file).data,
                ("{\"kind\":\"DONE\",\"opId\":\"" + active.id + "\"}").getBytes(StandardCharsets.UTF_8));
        require(log.read().get(0).items.get(0).phase == Journal.Phase.PLANNED, "Unknown fields or torn line");
        int before = work.fs.mutations;
        new Recovery(work.fs, log, work).run(true);
        require(work.fs.mutations == before, "Manual recovery touched a live deferred job");
        work.recover();
        require(log.read().get(0).items.get(0).phase == Journal.Phase.ROLLED_BACK, "Torn tail hid later appends");

        Scenario missing = scenario(2);
        Journal missingLog = missing.journal("first");
        missing.begin(missingLog);
        missing.mounted = false;
        String disk = missing.fs.disk(false);
        require("PENDING_VOLUME".equals(missing.recover().get(0).items.get(0).recovery), "Missing volume was not pending");
        require(disk.equals(missing.fs.disk(false)) && missing.scans == 0, "Missing volume changed disk");
        missing.mounted = true;
        require(missing.recover().get(0).finished(), "Remounted volume did not recover");

        Scenario retry = scenario(4);
        retry.begin(retry.journal("first"));
        Recovery recovery = new Recovery(retry.fs, retry.journal("second"), new Recovery.Access() {
            @Override public boolean mounted(String root) { return true; }
            @Override public void checkPaths(Journal.Item item) throws IOException { throw new IOException("test EIO"); }
            @Override public void scan(Journal.Item item) {}
            @Override public void log(String message, Throwable error) {}
        });
        for (int i = 1; i <= 3; i++) {
            require(recovery.run(false).get(0).items.get(0).attempts == i, "Wrong recovery attempt count");
        }
        require("NEEDS_ATTENTION".equals(recovery.run(false).get(0).items.get(0).recovery), "Recovery exceeded retry budget");
        require(new Recovery(retry.fs, retry.journal("second"), retry).run(true).get(0).finished(), "Manual retry blocked");

        Scenario older = scenario(0);
        Journal.Item item = older.begin(older.journal("first")).items.get(0);
        item.reserving(older.destination + "/entry");
        older.fs.seed(older.destination + "/entry", Fs.Type.FILE, new byte[0]);
        require(older.recover().get(0).items.get(0).phase == Journal.Phase.FAILED
                && older.fs.nodes.containsKey(older.destination + "/entry"), "Old reservation was removed");

        Scenario changed = scenario(3);
        Journal.Job moving = changed.begin(changed.journal("first"));
        Journal.Item movingItem = moving.items.get(0);
        require(VerifiedFolderMove.copy(changed.fs, SOURCE, changed.fs, changed.destination, "entry", true,
                new VerifiedCopy.Job(), () -> false, movingItem.observer(changed::log), null).reason == null,
                "Folder did not reach COMMITTED");
        changed.fs.seed(SOURCE + "/new", Fs.Type.FILE, new byte[]{1});
        require(changed.recover().get(0).items.get(0).phase == Journal.Phase.FAILED
                && changed.fs.nodes.containsKey(SOURCE + "/new") && changed.complete(changed.destination + "/entry"),
                "Recovery trashed a source tree changed after planning");

        Scenario corrupt = scenario(2);
        Journal.Job copying = corrupt.begin(corrupt.journal("first"));
        Journal.Item copyingItem = copying.items.get(0);
        require(VerifiedCopy.copy(corrupt.fs, SOURCE, corrupt.fs, corrupt.destination, "entry", true,
                new VerifiedCopy.Job(), () -> false, copyingItem.observer(corrupt::log)).succeeded(),
                "File did not reach COMMITTED");
        corrupt.fs.nodes.get(corrupt.destination + "/entry").data[0]++;
        require(corrupt.recover().get(0).items.get(0).phase == Journal.Phase.FAILED && corrupt.complete(SOURCE),
                "Recovery trashed a source after its destination was changed");

        Scenario remounted = scenario(6);
        Journal.Job oldMount = remounted.begin(remounted.journal("first"));
        Journal.Item reserved = oldMount.items.get(0);
        reserved.reserving(remounted.destination + "/entry");
        Fs.Stat empty = Recovery.createReservation(remounted.fs, remounted.destination + "/entry", false);
        reserved.reserved(empty);
        Node entry = remounted.fs.nodes.get(remounted.destination + "/entry");
        remounted.fs.nodes.put(remounted.destination + "/entry", new Node(entry.type, 842, 30, entry.time));
        Node parent = remounted.fs.nodes.get(remounted.destination);
        remounted.fs.nodes.put(remounted.destination, new Node(parent.type, 843, 30, parent.time));
        require(remounted.recover().get(0).items.get(0).phase == Journal.Phase.ROLLED_BACK
                && !remounted.fs.nodes.containsKey(remounted.destination + "/entry"),
                "Removable reservation recovery depended on its old inode or device");

        Scenario retention = scenario(4);
        Journal oldLog = new Journal(retention.fs, LOG, "old", () -> NOW - 35L * 86_400_000);
        Journal.Job oldDone = retention.begin(oldLog);
        oldDone.items.get(0).fail("test");
        oldDone.close();
        Journal pinnedLog = new Journal(retention.fs, LOG, "older", () -> NOW - 34L * 86_400_000);
        Journal.Job pinned = retention.begin(pinnedLog);
        Journal recentLog = retention.journal("first");
        retention.begin(recentLog);
        recentLog.retain(recentLog.read());
        require(!retention.fs.nodes.containsKey(oldDone.dayFile) && retention.fs.nodes.containsKey(pinned.dayFile),
                "Retention did not preserve the day with an unfinished plan");

        // I-4: a folder's per-file manifest and digests live in a sidecar; the journal lines stay small.
        Scenario big = scenario(3);
        for (int i = 0; i < 300; i++) big.fs.seed(SOURCE + "/nested/f" + i, Fs.Type.FILE, new byte[]{(byte) i});
        big.limit = 1000;
        Journal bigLog = big.journal("first");
        Journal.Job bigJob = big.begin(bigLog);
        Journal.Item bigItem = bigJob.items.get(0);
        String sidecar = LOG + "/" + bigLog.sidecarName(bigItem);
        require(big.fs.nodes.containsKey(sidecar), "Folder plan wrote no sidecar");
        require(VerifiedFolderMove.copy(big.fs, SOURCE, big.fs, big.destination, "entry", true, new VerifiedCopy.Job(),
                () -> false, bigItem.observer(big::log), null).reason == null, "Large folder did not reach COMMITTED");
        for (String line : new String(big.fs.nodes.get(bigJob.dayFile).data, StandardCharsets.UTF_8).split("\n")) {
            require(line.length() < 4096, "Journal line not bounded: " + line.length() + " bytes");
        }
        require(bigLog.read().get(0).items.get(0).files() == 302, "Plan lost the file count");
        Node kept = big.fs.nodes.remove(sidecar);
        String beforeMissing = big.fs.disk(false);
        Journal.Item lost = big.recover().get(0).items.get(0);
        require(lost.phase == Journal.Phase.COMMITTED && "RETRY".equals(lost.recovery)
                && beforeMissing.equals(big.fs.disk(false)), "A missing sidecar led to a trash decision");
        big.fs.nodes.put(sidecar, kept);
        require(big.recover().get(0).items.get(0).phase == Journal.Phase.DONE && big.complete(big.target())
                && !big.fs.nodes.containsKey(SOURCE), "Recovery with the sidecar did not finish the move");
        big.checkRemovals();

        Scenario sideRetention = scenario(3);
        Journal oldSide = new Journal(sideRetention.fs, LOG, "old", () -> NOW - 35L * 86_400_000);
        Journal.Job oldFolder = sideRetention.begin(oldSide);
        oldFolder.items.get(0).fail("test");
        oldFolder.close();
        String oldSidecar = LOG + "/" + oldSide.sidecarName(oldFolder.items.get(0));
        Journal pinnedSide = new Journal(sideRetention.fs, LOG, "older", () -> NOW - 34L * 86_400_000);
        Journal.Job pinnedFolder = sideRetention.begin(pinnedSide);
        String pinnedSidecar = LOG + "/" + pinnedSide.sidecarName(pinnedFolder.items.get(0));
        Journal nowSide = sideRetention.journal("first");
        nowSide.retain(nowSide.read());
        require(!sideRetention.fs.nodes.containsKey(oldSidecar) && sideRetention.fs.nodes.containsKey(pinnedSidecar),
                "Retention did not drop sidecars with their day file or dropped an unfinished job's sidecar");

        // Minor: a day-file name that is not a regular file is skipped with a note, not a failed recovery.
        Scenario odd = scenario(4);
        odd.begin(odd.journal("first"));
        odd.fs.seed(LOG + "/20261201.jsonl", Fs.Type.DIRECTORY, new byte[0]);
        List<String> notes = new ArrayList<>();
        Journal oddLog = odd.journal("second");
        oddLog.setWarning(notes::add);
        require(new Recovery(odd.fs, oddLog, odd).run(false).get(0).finished() && !notes.isEmpty(),
                "A non-regular day file stopped recovery");

        return 23;
    }

    private static byte[] concat(byte[] a, byte[] b) {
        byte[] result = Arrays.copyOf(a, a.length + b.length);
        System.arraycopy(b, 0, result, a.length, b.length);
        return result;
    }

    public static void main(String[] args) throws IOException {
        int[] steps = steps();
        int crashCases = crashSweep(steps);
        int journalCases = journalCases() + lostReplies() + skippedJobs();
        crashCases += deletedConnection(steps);
        randomFaults(steps);
        System.out.println("Journal recovery: ALL PASS (" + crashCases + " crash points, " + journalCases
                + " journal and volume checks, 1000 random runs, seed " + SEED + ")");
    }
}

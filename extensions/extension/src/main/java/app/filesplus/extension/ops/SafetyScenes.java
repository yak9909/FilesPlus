package app.filesplus.extension.ops;

import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.util.Collections;
import java.util.function.BiConsumer;

/**
 * The engine part of the safety test (DESIGN 10.13): the steps a paste runs ({@link JournalPaste}), on files this
 * test made, with a journal of its own. Pure Java, so the same scenes run on a JVM with an in-memory {@link Fs}.
 */
public final class SafetyScenes {
    private SafetyScenes() {}

    /** Where the scenes work on one volume. */
    public static final class Place {
        public final String volume;
        /** The hidden folder of this run. */
        public final String work;
        public final boolean removable;

        public Place(String volume, String work, boolean removable) {
            this.volume = volume;
            this.work = work;
            this.removable = removable;
        }
    }

    /** One transferred item; {@code error} is null when it succeeded. */
    public static final class Moved {
        public final JournalPaste.Outcome outcome = new JournalPaste.Outcome();
        public Journal.Item item;
        public IOException error;
    }

    /** Receives what the engine logs (failures that a scene provokes are logged too). */
    public static volatile BiConsumer<String, Throwable> log = (message, error) -> {};

    private static final JournalPaste.Host HOST = new JournalPaste.Host() {
        // Every path here is below the folder this run made itself, so there is nothing for the host to re-check.
        @Override public void beforeCopy(Journal.Item item) {}
        @Override public void checkSourceParent(Journal.Item item) {}
        @Override public boolean mounted(Journal.Item item) { return true; }
        @Override public void log(String message, Throwable error) { log.accept(message, error); }
    };

    /** Transfers one item as a paste would, in a job of its own in {@code journal}. */
    public static Moved transfer(Fs fs, Journal journal, Journal.PathKind kind, String source, String sourceVolume,
                                 boolean sourceRemovable, String destination, String volume, boolean removable)
            throws IOException {
        Moved moved = new Moved();
        Journal.Source planned = new Journal.Source(source, sourceVolume, sourceRemovable, kind, fs,
                fs.lstat(source), 1000);
        Journal.Job job = journal.begin(kind == Journal.PathKind.COPY ? "COPY" : "CUT", destination, volume, removable,
                fs.lstat(destination), Collections.singletonList(planned));
        moved.item = job.items.get(0);
        try {
            JournalPaste.transfer(fs, moved.item, new VerifiedCopy.Job(), null, 1000, HOST, moved.outcome);
            if (JournalPaste.needsDone(moved.item)) moved.item.done();
            if (moved.outcome.trashError != null) moved.error = moved.outcome.trashError;
        } catch (IOException e) {
            moved.error = e;
            JournalPaste.fail(moved.item, e.toString(), true);
        } finally {
            job.close();
        }
        return moved;
    }

    /** Runs every scene; one that throws is a FAIL and does not stop the others. {@code second} may be null. */
    public static void run(Fs fs, Place internal, Place second, Journal journal, byte[] content, SafetyReport report) {
        Place other = second == null ? internal : second;
        scene(report, second == null ? report.tr("コピー（同じボリューム）", "copy (same volume)")
                        : report.tr("SD カードなどへのコピー", "copy to the second volume"),
                name -> copy(fs, internal, other, journal, content, report, name));
        String move = report.tr("SD カードなどからの移動", "move from the second volume");
        if (second == null) report.skip(move, report.tr("2 つ目のボリュームなし", "no second volume"));
        else scene(report, move, name -> move(fs, second, internal, journal, content, report, name));
        scene(report, report.tr("1 バイト壊れた書き込み", "one broken byte"), name -> broken(fs, internal, other, journal, content, report, name));
        scene(report, report.tr("同じ名前がある", "taken name"), name -> taken(fs, internal, other, journal, content, report, name));
        scene(report, report.tr("予約した名前にほかのアプリが書く", "another app writes into the reserved name"),
                name -> intruded(fs, internal, other, journal, content, report, name));
    }

    private interface Scene { void run(String name) throws IOException; }

    private static void scene(SafetyReport report, String name, Scene body) {
        try {
            body.run(name);
        } catch (IOException | RuntimeException e) {
            log.accept("Safety test: " + name, e);
            report.check(name, false, e.toString());
        }
    }

    private static void copy(Fs fs, Place from, Place to, Journal journal, byte[] content, SafetyReport r, String name)
            throws IOException {
        String source = source(fs, from, "copy-from", content);
        String folder = folder(fs, to, "copy-to");
        Moved moved = transfer(fs, journal, Journal.PathKind.COPY, source, from.volume, from.removable,
                folder, to.volume, to.removable);
        r.check(name + r.tr(": 中身が一致", ": content matches"), moved.error == null && same(fs, fs.child(folder, "file.bin"), content), why(moved));
        r.check(name + r.tr(": 元は変わらない", ": the original is unchanged"), same(fs, source, content), null);
        r.check(name + r.tr(": 一時ファイルが残らない", ": no temporary file is left"), fs.list(folder).size() == 1, fs.list(folder).toString());
    }

    private static void move(Fs fs, Place from, Place to, Journal journal, byte[] content, SafetyReport r, String name)
            throws IOException {
        // A stand-in volume root, so the engine's trash step stays inside this run's folder.
        String volume = folder(fs, from, "vol");
        String in = fs.child(volume, "in");
        fs.mkdir(in);
        String source = fs.child(in, "file.bin");
        write(fs, source, content);
        String folder = folder(fs, to, "move-to");
        Moved moved = transfer(fs, journal, Journal.PathKind.COPY_MOVE, source, volume, from.removable,
                folder, to.volume, to.removable);
        r.check(name + r.tr(": 中身が一致", ": content matches"), moved.error == null && same(fs, fs.child(folder, "file.bin"), content), why(moved));
        r.check(name + r.tr(": 元の場所からなくなる", ": the original left its place"), fs.lstat(source) == null, why(moved));
        String trashed = JournalTrash.path(fs, moved.item);
        String manifest = fs.child(trashed.substring(0, trashed.lastIndexOf('/')), "manifest.json");
        r.check(name + r.tr(": 元はゴミ箱に記録付きで入る", ": the original is in the trash with its manifest"),
                same(fs, trashed, content) && fs.lstat(manifest) != null, why(moved));
    }

    private static void broken(Fs base, Place from, Place to, Journal journal, byte[] content, SafetyReport r, String name)
            throws IOException {
        String source = source(base, from, "broken-from", content);
        String folder = folder(base, to, "broken-to");
        HookFs fs = new HookFs(base);
        fs.corruptReadsOf(path -> path.endsWith(".part"));
        Moved moved = transfer(fs, journal, Journal.PathKind.COPY, source, from.volume, from.removable,
                folder, to.volume, to.removable);
        // The engine tries a mismatch twice: both readbacks must have been broken for this to prove anything.
        r.check(name + r.tr(": 検出する", ": detected"), fs.corrupted == 2 && moved.error instanceof JournalPaste.Failure
                        && ((JournalPaste.Failure) moved.error).reason == VerifiedCopy.Reason.HASH_MISMATCH
                        && moved.item.phase == Journal.Phase.FAILED,
                why(moved) + ", broken reads " + fs.corrupted + ", " + moved.item.phase);
        r.check(name + r.tr(": 元は変わらない", ": the original is unchanged"), same(base, source, content), null);
        r.check(name + r.tr(": 移動先に何も残らない", ": nothing is left at the destination"), base.list(folder).isEmpty(), base.list(folder).toString());
    }

    private static void taken(Fs fs, Place from, Place to, Journal journal, byte[] content, SafetyReport r, String name)
            throws IOException {
        byte[] earlier = "earlier".getBytes(StandardCharsets.UTF_8);
        String source = source(fs, from, "taken-from", content);
        String folder = folder(fs, to, "taken-to");
        write(fs, fs.child(folder, "file.bin"), earlier);
        Moved moved = transfer(fs, journal, Journal.PathKind.COPY, source, from.volume, from.removable,
                folder, to.volume, to.removable);
        r.check(name + r.tr(": 新しいほうは「file (1).bin」", ": the new file is \"file (1).bin\""), moved.error == null
                && same(fs, fs.child(folder, "file (1).bin"), content), why(moved));
        r.check(name + r.tr(": 先にあったファイルは変わらない", ": the earlier file is unchanged"), same(fs, fs.child(folder, "file.bin"), earlier), null);
    }

    private static void intruded(Fs base, Place from, Place to, Journal journal, byte[] content, SafetyReport r, String name)
            throws IOException {
        byte[] foreign = "written by another app".getBytes(StandardCharsets.UTF_8);
        String source = source(base, from, "intruded-from", content);
        String folder = folder(base, to, "intruded-to");
        HookFs fs = new HookFs(base);
        fs.intrudeInto(base.child(folder, "file.bin"), foreign);
        Moved moved = transfer(fs, journal, Journal.PathKind.COPY, source, from.volume, from.removable,
                folder, to.volume, to.removable);
        r.check(name + r.tr(": 書かれたファイルを残す", ": its file is kept"), same(base, base.child(folder, "file.bin"), foreign), why(moved));
        r.check(name + r.tr(": コピーは「file (1).bin」", ": the copy is \"file (1).bin\""), moved.error == null
                && same(base, base.child(folder, "file (1).bin"), content), why(moved));
    }

    private static String why(Moved moved) { return moved.error == null ? "wrong result" : moved.error.toString(); }

    private static String folder(Fs fs, Place place, String name) throws IOException {
        String folder = fs.child(place.work, name);
        fs.mkdir(folder);
        return folder;
    }

    private static String source(Fs fs, Place place, String name, byte[] content) throws IOException {
        String source = fs.child(folder(fs, place, name), "file.bin");
        write(fs, source, content);
        return source;
    }

    public static void write(Fs fs, String path, byte[] content) throws IOException {
        try (Fs.Writer out = fs.createExclusive(path)) {
            out.write(content, content.length);
            out.sync();
        }
    }

    /** True when {@code path} is a regular file with exactly this content. */
    public static boolean same(Fs fs, String path, byte[] content) throws IOException {
        Fs.Stat stat = fs.lstat(path);
        if (stat == null || stat.type != Fs.Type.FILE || stat.size != content.length) return false;
        MessageDigest digest = VerifiedCopy.sha256();
        try (InputStream in = fs.openRead(path, stat, false)) {
            VerifiedCopy.stream(in, null, digest, new byte[64 * 1024], () -> false);
        }
        return MessageDigest.isEqual(digest.digest(), VerifiedCopy.sha256().digest(content));
    }
}

package app.filesplus.extension.ops;

import java.io.IOException;
import java.nio.file.DirectoryNotEmptyException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.function.BiConsumer;

/**
 * What the last paste or send changed, kept so that it can be undone once (DESIGN 5.14). Pure Java: the
 * caller turns journal items into {@link Candidate}s and runs the undo itself.
 */
public final class PasteUndo {
    public enum Kind { RENAME, COPY_MOVE, COPY }

    /** One journal item as the undo sees it. */
    public static final class Candidate {
        final Kind kind;
        final boolean done;
        final String source;
        final String target;
        final String sourceVolume;
        final String trashOpId;
        /** Only for a server target: the source as it was sent, by path relative to it. */
        final Map<String, Fs.Stat> sent;
        /** Only for a server target: the file or folder the paste made there, as checked before it got its name. */
        final Fs.Stat made;

        public Candidate(Kind kind, boolean done, String source, String target, String sourceVolume, String trashOpId) {
            this(kind, done, source, target, sourceVolume, trashOpId, Collections.emptyMap(), null);
        }

        public Candidate(Kind kind, boolean done, String source, String target, String sourceVolume, String trashOpId,
                         Map<String, Fs.Stat> sent, Fs.Stat made) {
            this.made = made;
            this.kind = kind;
            this.done = done;
            this.source = source;
            this.target = target;
            this.sourceVolume = sourceVolume;
            this.trashOpId = trashOpId;
            this.sent = sent;
        }
    }

    public static final class Entry {
        public final Kind kind;
        public final String source;
        public final String target;
        /** The source's volume root; with {@link #trashOpId} it names the trash op holding a COPY_MOVE source. */
        public final String sourceVolume;
        public final String trashOpId;
        public final Fs.Stat targetStat;
        private final Map<String, Fs.Stat> sent;
        /** Only for a server target: everything the paste made there, parents first. */
        private final Map<String, Fs.Stat> copies;

        /** The target is on a server, where a copy has no trash to go to (DESIGN 10.14). */
        public boolean remote() { return RoutedFs.isRemote(target); }

        Entry(Candidate candidate, Fs.Stat targetStat) {
            this(candidate, targetStat, Collections.emptyMap());
        }

        Entry(Candidate candidate, Fs.Stat targetStat, Map<String, Fs.Stat> copies) {
            kind = candidate.kind;
            source = candidate.source;
            target = candidate.target;
            sourceVolume = candidate.sourceVolume;
            trashOpId = candidate.trashOpId;
            this.targetStat = targetStat;
            sent = candidate.sent;
            this.copies = copies;
        }
    }

    public static final class Record {
        public final String token;
        public final String destination;
        public final List<Entry> entries;

        Record(String token, String destination, List<Entry> entries) {
            this.token = token;
            this.destination = destination;
            this.entries = Collections.unmodifiableList(entries);
        }
    }

    public static final class Plan {
        public final List<Entry> ready = new ArrayList<>();
        /** Entries whose destination was changed, replaced or removed since the paste. */
        public int changed;
    }

    private static Record last;
    private static long generation;

    private PasteUndo() {}

    /** The undo kind of a journal item: a copy paste is always COPY, a cut follows the item's path kind. */
    public static Kind kind(String mode, Journal.PathKind pathKind) {
        if ("COPY".equals(mode)) return Kind.COPY;
        return pathKind == Journal.PathKind.RENAME ? Kind.RENAME : Kind.COPY_MOVE;
    }

    /** Candidates of a finished journal job (items that reached DONE with a target). */
    public static List<Candidate> candidates(Journal.Job job) {
        List<Candidate> out = new ArrayList<>();
        for (Journal.Item item : job.items) {
            boolean done = item.phase == Journal.Phase.DONE;
            Map<String, Fs.Stat> sent = Collections.emptyMap();
            if (done && RoutedFs.isRemote(item.target())) {
                try {
                    sent = item.tree();
                } catch (IOException e) {
                    done = false; // Without the record of what was sent nothing can be told apart later.
                }
            }
            out.add(new Candidate(kind(job.mode, item.pathKind), done, item.source, item.target(), item.sourceVolume,
                    item.trashId, sent, item.verifiedIdentity));
        }
        return out;
    }

    /** The record of the finished items, or null when nothing reached its destination. */
    public static Record capture(Fs fs, String token, String destination, List<Candidate> candidates) {
        List<Entry> entries = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (!candidate.done || candidate.target == null) continue;
            if (RoutedFs.isRemote(candidate.target)) {
                Map<String, Fs.Stat> copies = copies(fs, candidate);
                // A cut can bring its source back even when the server did not answer; its copy then stays.
                if (!copies.isEmpty() || candidate.kind == Kind.COPY_MOVE) {
                    entries.add(new Entry(candidate, copies.get(""), copies));
                }
                continue;
            }
            Fs.Stat stat;
            try {
                stat = fs.lstat(candidate.target);
            } catch (IOException e) {
                continue;
            }
            if (stat == null) continue;
            entries.add(new Entry(candidate, stat));
        }
        return entries.isEmpty() ? null : new Record(token, destination, entries);
    }

    /**
     * Everything a paste made on a server that is still what was sent. What is missing here is never deleted. The
     * record is taken when the whole paste ends, which can be long after one item arrived, so anything that may have
     * changed since then is left out: another file or folder under that name, another size, another time than the
     * source's (which every copy gets).
     */
    private static Map<String, Fs.Stat> copies(Fs fs, Candidate candidate) {
        Map<String, Fs.Stat> copies = new LinkedHashMap<>();
        if (candidate.made == null) return copies;
        try {
            for (Map.Entry<String, Fs.Stat> sent : candidate.sent.entrySet()) {
                Fs.Stat now = fs.lstat(fs.child(candidate.target, sent.getKey()));
                Fs.Stat source = sent.getValue();
                boolean root = sent.getKey().isEmpty();
                if (root && !candidate.made.sameFile(now)) return new LinkedHashMap<>();
                if (now != null && now.type == source.type && (now.type == Fs.Type.DIRECTORY
                        || now.size == source.size && sameTime(now, source))) copies.put(sent.getKey(), now);
            }
        } catch (IOException e) {
            // The server went away: what was recorded so far is still true.
        }
        return copies;
    }

    /** Equal up to the coarsest clock of a server's file system (FAT keeps two seconds). */
    private static boolean sameTime(Fs.Stat a, Fs.Stat b) {
        return Math.abs(a.mtime.toMillis() - b.mtime.toMillis()) <= 2000;
    }

    /** Whether the source of a copy is still on the device as it was sent, so its copy is not the last one. */
    public static boolean sourceKept(Fs fs, Entry entry) throws IOException {
        return entry.sent.containsKey("") && JournalTree.sameSource(fs, entry.source, entry.sent, true, true);
    }

    /**
     * Deletes what the paste made on a server, except for files that were changed or added since and the folders that
     * hold them. True when nothing of it is left.
     */
    public static boolean removeCopies(Fs fs, Entry entry, BiConsumer<String, Throwable> log) {
        boolean all = true;
        List<String> folders = new ArrayList<>();
        try {
            Fs.Stat now = fs.lstat(entry.target);
            if (now == null) return true;
            Fs.Stat root = entry.copies.get("");
            if (root == null || !root.sameFile(now)) return false;
        } catch (IOException e) {
            log.accept("Cannot look at " + entry.target, e);
            return false;
        }
        for (Map.Entry<String, Fs.Stat> copy : entry.copies.entrySet()) {
            if (copy.getValue().type == Fs.Type.DIRECTORY) {
                folders.add(copy.getKey());
                continue;
            }
            String path = fs.child(entry.target, copy.getKey());
            try {
                all &= fs.unlinkUnchanged(path, copy.getValue());
            } catch (IOException e) {
                all = false;
                log.accept("Cannot delete the copy " + path, e);
            }
        }
        Collections.reverse(folders);
        for (String folder : folders) {
            String path = fs.child(entry.target, folder);
            try {
                Fs.Stat now = fs.lstat(path);
                if (now == null) continue;
                if (entry.copies.get(folder).sameFile(now)) fs.rmdir(path);
                else all = false;
            } catch (DirectoryNotEmptyException e) {
                all = false;
            } catch (IOException e) {
                all = false;
                log.accept("Cannot delete the copied folder " + path, e);
            }
        }
        return all;
    }

    /**
     * Splits the entries into those still as the paste left them and the rest. A file must keep its identity, size
     * and time; a folder only its identity (its own size and time change with its contents).
     */
    public static Plan plan(Fs fs, Record record) {
        Plan plan = new Plan();
        for (Entry entry : record.entries) {
            if (entry.remote()) {
                // Decided file by file in removeCopies: a changed copy does not keep the source from coming back.
                plan.ready.add(entry);
                continue;
            }
            Fs.Stat now;
            try {
                now = fs.lstat(entry.target);
            } catch (IOException e) {
                now = null;
            }
            boolean same = entry.targetStat.type == Fs.Type.DIRECTORY ? entry.targetStat.sameFile(now)
                    : entry.targetStat.unchanged(now);
            if (same) plan.ready.add(entry);
            else plan.changed++;
        }
        return plan;
    }

    /**
     * Where an item moved back into {@code parent} under the name {@code movedName} landed: that name or the
     * engine's conflict names "name (n)", whichever holds {@code identity}. Null when none does.
     */
    public static String arrived(Fs fs, String parent, String movedName, Fs.Stat identity) throws IOException {
        boolean folder = identity.type == Fs.Type.DIRECTORY;
        for (int n = 0; n <= 1000; n++) {
            String path = fs.child(parent, VerifiedCopy.candidate(movedName, folder, n));
            Fs.Stat stat = fs.lstat(path);
            if (stat == null) {
                if (n > 0) return null; // The engine takes the first free name, so nothing lies beyond a gap.
                continue;
            }
            if (identity.sameFile(stat)) return path;
        }
        return null;
    }

    /**
     * Gives an item that came back as "name (1)" (the paste renamed it on a clash) its original name again, when
     * that name is free. Returns the path the item has now.
     */
    public static String restoreName(Fs fs, String arrived, String original) throws IOException {
        if (arrived.equals(original) || fs.lstat(original) != null) return arrived;
        fs.rename(arrived, original);
        return original;
    }

    /** A paste starts: the record before it can no longer be undone. Returns the paste's generation. */
    public static synchronized long begin() {
        last = null;
        return ++generation;
    }

    /** Keeps the record of the paste of {@code paste} (from {@link #begin}) unless a newer paste has started. */
    public static synchronized void remember(Record record, long paste) {
        if (paste == generation) last = record;
    }

    public static synchronized void remember(Record record) { last = record; }

    public static synchronized Record last() { return last; }

    public static synchronized boolean current(String token) { return last != null && last.token.equals(token); }

    /** Hands out the record once: later calls with the same token get null. */
    public static synchronized Record take(String token) {
        if (!current(token)) return null;
        Record record = last;
        last = null;
        return record;
    }

    /**
     * Something was taken out of the trash folder {@code trashOpId} by hand. Undoing that item could now remove a copy
     * whose source the user has already restored and changed or deleted, so it can no longer be undone.
     */
    public static synchronized void forgetTrash(String trashOpId) {
        if (last == null) return;
        List<Entry> kept = new ArrayList<>();
        for (Entry entry : last.entries) {
            if (entry.kind != Kind.COPY_MOVE || !trashOpId.equals(entry.trashOpId)) kept.add(entry);
        }
        if (kept.size() < last.entries.size()) last = kept.isEmpty() ? null : new Record(last.token, last.destination, kept);
    }

    public static synchronized void forgetAll() { last = null; }
}

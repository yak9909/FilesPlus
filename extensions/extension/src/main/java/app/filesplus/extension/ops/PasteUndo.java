package app.filesplus.extension.ops;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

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

        public Candidate(Kind kind, boolean done, String source, String target, String sourceVolume, String trashOpId) {
            this.kind = kind;
            this.done = done;
            this.source = source;
            this.target = target;
            this.sourceVolume = sourceVolume;
            this.trashOpId = trashOpId;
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

        Entry(Candidate candidate, Fs.Stat targetStat) {
            kind = candidate.kind;
            source = candidate.source;
            target = candidate.target;
            sourceVolume = candidate.sourceVolume;
            trashOpId = candidate.trashOpId;
            this.targetStat = targetStat;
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
            out.add(new Candidate(kind(job.mode, item.pathKind), item.phase == Journal.Phase.DONE, item.source,
                    item.target(), item.sourceVolume, item.trashId));
        }
        return out;
    }

    /** The record of the finished items, or null when nothing reached its destination. */
    public static Record capture(Fs fs, String token, String destination, List<Candidate> candidates) {
        List<Entry> entries = new ArrayList<>();
        for (Candidate candidate : candidates) {
            if (!candidate.done || candidate.target == null) continue;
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
     * Splits the entries into those still as the paste left them and the rest. A file must keep its identity, size
     * and time; a folder only its identity (its own size and time change with its contents).
     */
    public static Plan plan(Fs fs, Record record) {
        Plan plan = new Plan();
        for (Entry entry : record.entries) {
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

    public static synchronized void forgetAll() { last = null; }
}

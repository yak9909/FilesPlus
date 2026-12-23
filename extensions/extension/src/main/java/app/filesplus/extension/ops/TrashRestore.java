package app.filesplus.extension.ops;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Set;

/**
 * Puts a whole trashed item, or parts of it, back in place (DESIGN 5.12.5). A folder whose place is taken by a plain
 * folder is merged into it, level by level; other folders are one journaled move, and files one rename each (the
 * journal would take minutes for thousands of files). Nothing is overwritten: a clash gives "name (1)". What cannot
 * be moved stays in the trash.
 */
public final class TrashRestore {
    /** An empty file is made right after its note; slow storage may take a while. */
    private static final long LEFTOVER_SLACK_MS = 10_000;

    private TrashRestore() {}

    /** Moves siblings into {@code folder}, keeping both on a clash. What it could not move is still in its place. */
    public interface Mover {
        void move(List<String> sources, String folder) throws IOException;
        /** Right before an empty file takes the name {@code target} for {@code source}: see {@link #clearLeftover}. */
        default void reserving(String source, String target) {}
    }

    public static final class Outcome {
        /** The given sources that left the trash completely. */
        public final List<String> gone = new ArrayList<>();
        /** Items that got another name because theirs was taken. */
        public int renamed;
        /** What was renamed here and not by the {@link Mover}, old and new paths: the caller has MediaStore scan them. */
        public final List<String> from = new ArrayList<>();
        public final List<String> to = new ArrayList<>();
        /** The first item that failed and stayed; the others went on. */
        public IOException error;
        /** The renames may not be on the disk yet, so nothing counts as restored. */
        private boolean unsynced;

        private void failed(IOException e) { if (error == null) error = e; }
    }

    /** Null when {@code path} is the entry's item or something inside it, else the reason it cannot be restored. */
    public static String partProblem(TrashStore.Entry entry, String volumeRoot, String path) {
        String problem = TrashStore.restoreProblem(entry, volumeRoot);
        if (problem != null) return problem;
        if (path.equals(entry.itemPath)) return null;
        if (!path.startsWith(entry.itemPath + "/")) return "not inside the trashed item";
        for (String part : path.substring(entry.itemPath.length() + 1).split("/", -1)) {
            if (part.isEmpty() || part.equals(".") || part.equals("..")) return "path is not plain";
        }
        return null;
    }

    /** The folder {@code path} came from. Only after {@link #partProblem} returned null. */
    public static String originalFolder(TrashStore.Entry entry, String path) {
        String original = entry.originalPath + path.substring(entry.itemPath.length());
        return original.substring(0, original.lastIndexOf('/'));
    }

    /** Creates the missing folders from the volume root down to {@code folder}; stops at anything but a folder. */
    public static void ensureFolders(Fs fs, String volumeRoot, String folder) throws IOException {
        if (!folder.equals(volumeRoot) && !folder.startsWith(volumeRoot + "/")) {
            throw new IOException("Outside the volume: " + folder);
        }
        String at = volumeRoot;
        for (String part : folder.substring(volumeRoot.length()).split("/")) {
            if (part.isEmpty()) continue;
            at = fs.child(at, part);
            Fs.Stat stat = fs.lstat(at);
            if (stat == null) fs.mkdir(at);
            else if (stat.type != Fs.Type.DIRECTORY) throw new IOException("Not a plain folder: " + at);
        }
    }

    /**
     * Moves {@code sources} (siblings in the trash) into {@code folder}, merging folders. {@code outcome} is filled
     * on the way, so it also tells what was done when this throws.
     */
    public static void back(Fs fs, List<String> sources, String folder, Mover mover, Outcome outcome) throws IOException {
        back(fs, sources, folder, mover, 0, outcome);
        if (outcome.unsynced) return;
        for (String source : sources) if (left(fs, source)) outcome.gone.add(source);
    }

    /**
     * Whether the item is really gone from its folder. A volume that was pulled out answers "missing" for everything,
     * so the folder must still be there: a paste's undo removes its copy when the source counts as restored.
     */
    public static boolean left(Fs fs, String source) throws IOException {
        return fs.lstat(source) == null && fs.lstat(parent(source)) != null;
    }

    /**
     * One rename onto a name reserved with an empty file (DESIGN 10.4), or onto a free name for a folder, which
     * rename(2) never puts over anything but an empty folder. Without the journal: it is one step on one volume, and
     * until it happens the item is sound in the trash. {@code taken}: the names in {@code folder}, lower case.
     */
    private static void rename(Fs fs, String source, String folder, Set<String> taken, Mover mover, Outcome outcome)
            throws IOException {
        Fs.Stat from = fs.lstat(source);
        if (from == null) throw new IOException("Not in the trash any more: " + source);
        boolean directory = from.type == Fs.Type.DIRECTORY;
        for (int n = 0; n < VerifiedCopy.MAX_NAME_ATTEMPTS; n++) {
            String name = VerifiedCopy.candidate(name(source), directory, n);
            if (!taken.add(name.toLowerCase(Locale.ROOT))) continue;
            String target = fs.child(folder, name);
            Fs.Stat reservation = null;
            if (directory) {
                if (fs.lstat(target) != null) continue;
            } else {
                mover.reserving(source, target);
                try {
                    reservation = Recovery.createReservation(fs, target, false);
                } catch (FileAlreadyExistsException e) {
                    continue;
                }
                if (!Recovery.empty(fs, target, reservation, false)) continue;      // someone wrote to it: theirs now
            }
            try {
                fs.rename(source, target);
            } catch (IOException e) {
                if (reservation != null) Recovery.release(fs, target, reservation, false);
                taken.remove(name.toLowerCase(Locale.ROOT));
                throw e;
            }
            if (n > 0) outcome.renamed++;
            outcome.from.add(source);
            outcome.to.add(target);
            return;
        }
        throw new IOException("No free name for " + source);
    }

    /**
     * A restore was cut short after {@link Mover#reserving} at {@code at}: removes the empty file it left, when it is
     * still empty, from that moment, and its source is still in the trash. True when it was removed.
     */
    public static boolean clearLeftover(Fs fs, String source, String target, long at) throws IOException {
        if (fs.lstat(source) == null) return false;
        Fs.Stat stat = fs.lstat(target);
        if (!Recovery.matchesPlaceholder(fs, target, stat, null, at, true, false)
                || stat.mtime.toMillis() > at + LEFTOVER_SLACK_MS) return false;
        fs.unlink(target);
        return true;
    }

    private static void back(Fs fs, List<String> sources, String folder, Mover mover, int depth, Outcome outcome)
            throws IOException {
        if (depth > TrashStore.MAX_DEPTH) throw new IOException("Deeper than " + TrashStore.MAX_DEPTH + ": " + folder);
        List<String> renames = new ArrayList<>();
        List<String> moves = new ArrayList<>();
        List<String> merges = new ArrayList<>();
        for (String source : sources) {
            Fs.Stat from = fs.lstat(source);
            if (from == null) throw new IOException("Not in the trash any more: " + source);
            if (from.type != Fs.Type.DIRECTORY) {
                renames.add(source);
                continue;
            }
            Fs.Stat there = fs.lstat(fs.child(folder, name(source)));
            if (there != null && there.type == Fs.Type.DIRECTORY) merges.add(source);
            else if (VerifiedCopy.mediaStoreName(name(source))) renames.add(source);    // the journaled move refuses it
            else moves.add(source);
        }
        if (!renames.isEmpty()) {
            int before = outcome.from.size();
            Set<String> taken = new HashSet<>();
            for (String name : fs.list(folder)) taken.add(name.toLowerCase(Locale.ROOT));
            for (String source : renames) {
                try {
                    rename(fs, source, folder, taken, mover, outcome);
                } catch (Fs.CrossDevice e) {
                    moves.add(source);
                } catch (IOException e) {
                    if (fs.lstat(parent(source)) == null) throw e;          // the volume is gone
                    outcome.failed(e);
                }
            }
            // An undo deletes its copy once this counts as restored, and an SD card has no journal of its own.
            if (outcome.from.size() > before) {
                try {
                    fs.syncDirectory(folder);
                    fs.syncDirectory(parent(renames.get(0)));
                } catch (IOException e) {
                    outcome.unsynced = true;
                    outcome.failed(e);
                }
            }
        }
        if (!moves.isEmpty()) {
            List<String> clashes = new ArrayList<>();
            for (String source : moves) if (fs.lstat(fs.child(folder, name(source))) != null) clashes.add(source);
            mover.move(moves, folder);
            for (String source : clashes) if (left(fs, source)) outcome.renamed++;
        }
        for (String source : merges) {
            try {
                List<String> children = new ArrayList<>();
                for (String child : fs.list(source)) children.add(fs.child(source, child));
                Collections.sort(children);
                if (!children.isEmpty()) back(fs, children, fs.child(folder, name(source)), mover, depth + 1, outcome);
                if (fs.list(source, 1).isEmpty()) fs.rmdir(source);
            } catch (IOException e) {
                if (fs.lstat(parent(source)) == null) throw e;              // the volume is gone
                outcome.failed(e);
            }
        }
    }

    /**
     * After parts left the trash: removes the folders this emptied, from {@code folder} up to the trashed item, and
     * the operation folder once the item itself is gone. Never removes a folder that still holds something.
     */
    public static void prune(Fs fs, TrashStore.Entry entry, String folder) throws IOException {
        String at = folder;
        while (at.equals(entry.itemPath) || at.startsWith(entry.itemPath + "/")) {
            Fs.Stat stat = fs.lstat(at);
            if (stat != null) {
                if (stat.type != Fs.Type.DIRECTORY || !fs.list(at, 1).isEmpty()) return;
                fs.rmdir(at);
            }
            at = at.substring(0, at.lastIndexOf('/'));
        }
        if (fs.lstat(entry.itemPath) == null) TrashStore.finishRestore(fs, entry);
    }

    private static String name(String path) { return path.substring(path.lastIndexOf('/') + 1); }

    private static String parent(String path) { return path.substring(0, path.lastIndexOf('/')); }
}

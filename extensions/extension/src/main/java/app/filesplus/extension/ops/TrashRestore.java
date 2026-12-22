package app.filesplus.extension.ops;

import java.io.IOException;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/**
 * Puts a whole trashed item, or parts of it, back in place (DESIGN 5.12.5). A folder whose place is taken by a plain
 * folder is merged into it, level by level; everything else is one journaled move, which never overwrites and picks
 * "name (1)" on a clash. What cannot be moved stays in the trash.
 */
public final class TrashRestore {
    private TrashRestore() {}

    /** Moves siblings into {@code folder}, keeping both on a clash. What it could not move is still in its place. */
    public interface Mover { void move(List<String> sources, String folder) throws IOException; }

    public static final class Outcome {
        /** The given sources that left the trash completely. */
        public final List<String> gone = new ArrayList<>();
        /** Items that got another name because theirs was taken. */
        public int renamed;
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

    /** Moves {@code sources} (siblings in the trash) into {@code folder}, merging folders. */
    public static Outcome back(Fs fs, List<String> sources, String folder, Mover mover) throws IOException {
        Outcome outcome = new Outcome();
        back(fs, sources, folder, mover, 0, outcome);
        for (String source : sources) if (fs.lstat(source) == null) outcome.gone.add(source);
        return outcome;
    }

    private static void back(Fs fs, List<String> sources, String folder, Mover mover, int depth, Outcome outcome)
            throws IOException {
        if (depth > TrashStore.MAX_DEPTH) throw new IOException("Deeper than " + TrashStore.MAX_DEPTH + ": " + folder);
        List<String> moves = new ArrayList<>();
        List<String> clashes = new ArrayList<>();
        List<String> merges = new ArrayList<>();
        for (String source : sources) {
            Fs.Stat from = fs.lstat(source);
            if (from == null) throw new IOException("Not in the trash any more: " + source);
            Fs.Stat taken = fs.lstat(fs.child(folder, name(source)));
            if (from.type == Fs.Type.DIRECTORY && taken != null && taken.type == Fs.Type.DIRECTORY) {
                merges.add(source);
            } else {
                moves.add(source);
                if (taken != null) clashes.add(source);
            }
        }
        if (!moves.isEmpty()) mover.move(moves, folder);
        for (String source : clashes) if (fs.lstat(source) == null) outcome.renamed++;
        for (String source : merges) {
            List<String> children = new ArrayList<>();
            for (String child : fs.list(source)) children.add(fs.child(source, child));
            Collections.sort(children);
            if (!children.isEmpty()) back(fs, children, fs.child(folder, name(source)), mover, depth + 1, outcome);
            if (fs.list(source, 1).isEmpty()) fs.rmdir(source);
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
}

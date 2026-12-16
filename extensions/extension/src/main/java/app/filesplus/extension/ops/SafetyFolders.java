package app.filesplus.extension.ops;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.text.SimpleDateFormat;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.Date;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

/**
 * The folders of one safety test run (DESIGN 10.13): a hidden one, {@code <volume>/.FilesPlus/selftest/<id>}, and
 * one that the media scanner sees, {@code <volume>/Pictures/FilesPlus-selftest-<id>}. {@link #remove} is the only
 * recursive delete outside the trash (I5). It accepts nothing but these two exact paths and, because a run that was
 * stopped leaves folders the user can put files into, deletes only files the test itself makes (I7).
 */
public final class SafetyFolders {
    private static final String ID = "[0-9]{8}-[0-9]{6}-[0-9a-f]{6}";
    private static final String DATA = ".FilesPlus";
    private static final String HIDDEN = "selftest";
    private static final String PICTURES = "Pictures";
    public static final String PREFIX = "FilesPlus-selftest-";
    private static final String PART = "\\.filesplus-[0-9a-f]{32}-[0-9]+\\.part";
    /** Every file the test or the engine makes for it, relative to a run folder. Anything else is not ours. */
    private static final Pattern OWN_HIDDEN = Pattern.compile("speed\\.bin"
            + "|journal/([0-9]{8}\\.jsonl|[0-9a-f]{32}-[0-9]+\\.list)"
            + "|(copy|broken|taken|intruded)-from/file\\.bin"
            + "|(copy|move|broken|taken|intruded)-to/(file\\.bin|file \\(1\\)\\.bin|" + PART + ")"
            + "|vol/in/file\\.bin|vol/\\.FilesPlus/\\.nomedia"
            + "|vol/\\.FilesPlus/trash/[0-9a-f]{32}-[0-9]+/(file\\.bin|manifest\\.json(\\.tmp)?)"
            + "|hide/h\\.png");
    private static final Pattern OWN_VISIBLE = Pattern.compile("file-from/a\\.png|file-to/(a\\.png|" + PART + ")"
            + "|folder-(from|to)/F/[bc]\\.png|trash/(\\.trashed-[0-9]+-)?t\\.png|hide/h\\.png");

    private SafetyFolders() {}

    public static String runId(long millis, int random) {
        return new SimpleDateFormat("yyyyMMdd-HHmmss", Locale.ROOT).format(new Date(millis))
                + "-" + String.format(Locale.ROOT, "%06x", random & 0xffffff);
    }

    public static String hidden(Fs fs, String root, String id) { return fs.child(hiddenParent(fs, root), id); }

    public static String visible(Fs fs, String root, String id) { return fs.child(fs.child(root, PICTURES), PREFIX + id); }

    private static String hiddenParent(Fs fs, String root) { return fs.child(fs.child(root, DATA), HIDDEN); }

    /** Makes the hidden folder, with {@code .FilesPlus/.nomedia} first so nothing in it is ever scanned as media. */
    public static void createHidden(Fs fs, String root, String id) throws IOException {
        String data = fs.child(root, DATA);
        ensure(fs, data);
        try (Fs.Writer ignored = fs.createExclusive(fs.child(data, ".nomedia"))) {
            // An empty marker is enough.
        } catch (FileAlreadyExistsException ignored) {
            // The volume already has a marker.
        }
        ensure(fs, hiddenParent(fs, root));
        fs.mkdir(hidden(fs, root, id));
    }

    /** Makes the visible folder. True when {@code Pictures} itself had to be made, see {@link #finish}. */
    public static boolean createVisible(Fs fs, String root, String id) throws IOException {
        boolean made = ensure(fs, fs.child(root, PICTURES));
        fs.mkdir(visible(fs, root, id));
        return made;
    }

    private static boolean ensure(Fs fs, String folder) throws IOException {
        Fs.Stat stat = fs.lstat(folder);
        if (stat == null) {
            fs.mkdir(folder);
            return true;
        }
        if (stat.type != Fs.Type.DIRECTORY) throw new IOException("Not a folder: " + folder);
        return false;
    }

    /** Folders that runs left behind on this volume (an earlier process was stopped). */
    public static List<String> leftovers(Fs fs, String root) throws IOException {
        List<String> found = new ArrayList<>();
        collect(fs, root, hiddenParent(fs, root), ID, found);
        collect(fs, root, fs.child(root, PICTURES), PREFIX + ID, found);
        return found;
    }

    private static void collect(Fs fs, String root, String parent, String pattern, List<String> found)
            throws IOException {
        if (!realFolders(fs, root, parent)) return;
        List<String> names = new ArrayList<>(fs.list(parent));
        Collections.sort(names);
        for (String name : names) {
            if (!name.matches(pattern)) continue;
            Fs.Stat stat = fs.lstat(fs.child(parent, name));
            if (stat != null && stat.type == Fs.Type.DIRECTORY) found.add(fs.child(parent, name));
        }
    }

    /** True when {@code folder} (directly or one level below {@code root}) and what leads to it are real folders. */
    private static boolean realFolders(Fs fs, String root, String folder) throws IOException {
        if (!directory(fs, root) || !directory(fs, folder)) return false;
        return !folder.equals(hiddenParent(fs, root)) || directory(fs, fs.child(root, DATA));
    }

    private static boolean directory(Fs fs, String path) throws IOException {
        Fs.Stat stat = fs.lstat(path);
        return stat != null && stat.type == Fs.Type.DIRECTORY;
    }

    /** What {@link #remove} did. */
    public static final class Removal {
        public int removed;
        /** Entries that are not from the test and were left in place. */
        public final List<String> kept = new ArrayList<>();
    }

    /**
     * Deletes what the test made in one run folder, and the folders this leaves empty. Refuses every other path.
     * Files with other names, links and other mounts stay, with the folders that lead to them.
     */
    public static Removal remove(Fs fs, String root, String path) throws IOException {
        String name = path.substring(path.lastIndexOf('/') + 1);
        String parent;
        Pattern own;
        if (name.matches(ID) && path.equals(hidden(fs, root, name))) {
            parent = hiddenParent(fs, root);
            own = OWN_HIDDEN;
        } else if (name.matches(PREFIX + ID) && path.equals(fs.child(fs.child(root, PICTURES), name))) {
            parent = fs.child(root, PICTURES);
            own = OWN_VISIBLE;
        } else {
            throw new IOException("Not a folder of the safety test: " + path);
        }
        Removal removal = new Removal();
        Fs.Stat stat = fs.lstat(path);
        if (stat == null && fs.lstat(parent) == null) return removal;
        if (!realFolders(fs, root, parent)) throw new IOException("Linked folder: " + parent);
        if (stat == null) return removal;
        if (stat.type != Fs.Type.DIRECTORY) throw new IOException("Not a folder: " + path);
        deleteFolder(fs, path, path, "", stat, own, removal);
        return removal;
    }

    /** {@code path} may lead through an open handle; {@code shown} is the same folder by its real name. */
    private static void deleteFolder(Fs fs, String path, String shown, String relative, Fs.Stat stat, Pattern own,
                                     Removal removal) throws IOException {
        int kept = removal.kept.size();
        // The open handle keeps the children in this folder even if its name is replaced meanwhile.
        try (Fs.Directory handle = fs.openDirectory(path, stat)) {
            for (String name : new ArrayList<>(fs.list(handle.path()))) {
                String child = fs.child(handle.path(), name);
                String real = fs.child(shown, name);
                Fs.Stat current = fs.lstat(child);
                if (current == null) continue;
                if (current.type == Fs.Type.DIRECTORY && current.device == stat.device) {
                    deleteFolder(fs, child, real, relative + name + "/", current, own, removal);
                } else if (current.type == Fs.Type.FILE && own.matcher(relative + name).matches()) {
                    fs.unlink(child);
                    removal.removed++;
                } else {
                    removal.kept.add(real);
                }
            }
        }
        if (removal.kept.size() > kept) return;
        fs.rmdir(path);
        removal.removed++;
    }

    /**
     * Removes the shared parents again when they are empty: {@code .FilesPlus/selftest}, and {@code Pictures} if
     * this run made it. {@code .FilesPlus/.nomedia} stays: the trash relies on it.
     */
    public static void finish(Fs fs, String root, boolean madePictures) throws IOException {
        removeEmpty(fs, hiddenParent(fs, root));
        if (madePictures) removeEmpty(fs, fs.child(root, PICTURES));
    }

    /** The shared parents {@link #finish} may remove. */
    public static List<String> parents(Fs fs, String root) {
        return Arrays.asList(hiddenParent(fs, root), fs.child(root, PICTURES));
    }

    private static void removeEmpty(Fs fs, String folder) throws IOException {
        if (!directory(fs, folder) || !fs.list(folder, 1).isEmpty()) return;
        try {
            fs.rmdir(folder);
        } catch (IOException e) {
            // Something arrived meanwhile: the folder is in use.
            if (fs.list(folder, 1).isEmpty()) throw e;
        }
    }

    /** True when {@code path} is a run folder of this volume or something below one (by name only). */
    public static boolean owns(Fs fs, String root, String path) {
        for (String part : path.split("/")) if (part.equals("..") || part.equals(".")) return false;
        String[][] forms = {{hiddenParent(fs, root) + "/", ID}, {fs.child(root, PICTURES) + "/", PREFIX + ID}};
        for (String[] form : forms) {
            if (path.startsWith(form[0]) && path.substring(form[0].length()).split("/", 2)[0].matches(form[1])) return true;
        }
        return false;
    }

    /** The expiry in seconds of a MediaStore trash name {@code .trashed-<seconds>-<original>}, or -1. */
    public static long trashedExpiry(String fileName, String original) {
        String suffix = "-" + original;
        if (!fileName.startsWith(".trashed-") || !fileName.endsWith(suffix)
                || fileName.length() <= ".trashed-".length() + suffix.length()) return -1;
        String seconds = fileName.substring(".trashed-".length(), fileName.length() - suffix.length());
        return seconds.matches("[0-9]{1,12}") ? Long.parseLong(seconds) : -1;
    }
}

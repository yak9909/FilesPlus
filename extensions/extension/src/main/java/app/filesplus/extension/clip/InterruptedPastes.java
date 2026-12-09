package app.filesplus.extension.clip;

import android.content.Context;
import android.os.Environment;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.browse.LocalFolders;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.LocalFs;
import app.filesplus.extension.ops.TemporaryMoveCleanup;

import java.io.File;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;

/** One-time cleanup for pre-journal paste records. */
final class InterruptedPastes {
    private InterruptedPastes() {}

    /** Removes temporary entries at exact recorded paths in the original, mounted destination folder. */
    static List<String> cleanParts(Context context, Clipboard.Interrupted record) {
        String destination = record.destination;
        File folder = new File(destination);
        List<String> paths = new ArrayList<>(record.parts);
        paths.addAll(record.partFolders);
        List<String> remaining = new ArrayList<>();
        try {
            if (!folder.isAbsolute() || !folder.equals(folder.getCanonicalFile())) return paths;
            if (!mounted(context, destination)) return paths;

            LocalFs fs = new LocalFs();
            Fs.Stat destinationStat = fs.lstat(destination);
            if (destinationStat == null) return Collections.emptyList();
            if (destinationStat.type != Fs.Type.DIRECTORY) return paths;
            clean(fs, destination, destinationStat, record.parts, false, remaining);
            clean(fs, destination, destinationStat, record.partFolders, true, remaining);
        } catch (Throwable t) {
            DiagLog.e("clip", "Cannot check interrupted move destination: " + folder, t);
            return paths;
        }
        return remaining;
    }

    /** Whether the volume that holds {@code path} is mounted. Unknown volumes count as not mounted. */
    static boolean mounted(Context context, String path) {
        try {
            File folder = new File(path);
            for (File root : LocalFolders.roots(context)) {
                if (!folder.toPath().startsWith(root.toPath())) continue;
                String state = Environment.getExternalStorageState(root);
                if (Environment.MEDIA_MOUNTED.equals(state) || Environment.MEDIA_MOUNTED_READ_ONLY.equals(state)) {
                    return true;
                }
            }
        } catch (Throwable t) {
            DiagLog.e("clip", "Cannot check the volume of " + path, t);
        }
        return false;
    }

    private static void clean(Fs fs, String destination, Fs.Stat parent, List<String> paths, boolean directory,
                              List<String> remaining) {
        for (String path : paths) {
            try {
                TemporaryMoveCleanup.clean(fs, destination, parent, path, directory, message -> DiagLog.i("clip", message));
            } catch (Throwable t) {
                remaining.add(path);
                DiagLog.e("clip", "Cannot remove interrupted move temporary entry: " + path, t);
            }
        }
    }

    /** Legacy reservations have no inode or timestamp. Leave possible placeholders for inspection. */
    static boolean mightBePlaceholder(String path) {
        File file = new File(path);
        try {
            if (Files.isDirectory(file.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                String[] names = file.list();
                return names == null || names.length == 0;
            }
            return Files.isRegularFile(file.toPath(), LinkOption.NOFOLLOW_LINKS) && file.length() == 0;
        } catch (RuntimeException e) {
            DiagLog.e("clip", "Cannot inspect legacy reservation " + path, e);
            return true;
        }
    }
}

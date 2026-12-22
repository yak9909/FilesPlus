package app.filesplus.extension.clip;

import android.content.Context;

import app.filesplus.extension.ModKit;
import app.filesplus.extension.ops.JobSize;
import app.filesplus.extension.ops.OpService;

import java.io.File;
import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;

/**
 * Decides whether the clipboard may be pasted into a target (DESIGN 5.12.2, 10). The decision uses only
 * {@code java.io} (no Android types), so it also runs on a plain JVM. It reads a few folder names and writability
 * but never changes anything.
 *
 * <p>Reasons are checked in this order: EMPTY, SMB (SHARE_LIST), ALL_TAB_DISABLED, PROTECTED, INTO_SELF, SAME_FOLDER,
 * NOT_WRITABLE, TOO_LARGE. Items that no longer exist are not a reason: a paste skips and counts
 * them. A paste where only some items are already in the folder is allowed (those are skipped).
 */
public final class PasteRules {
    /** More than this many items run in the foreground service; the limit when the service is missing (S6). */
    public static final int MAX_ITEMS = JobSize.SMALL_ITEMS;
    /** More than this many bytes run in the foreground service; the limit when the service is missing (S6). */
    public static final long MAX_BYTES = JobSize.SMALL_BYTES;
    private static volatile Boolean serviceAvailable;
    /** Self test only: the limits to check against (null = the real ones). */
    private static volatile Boolean serviceForTest;

    private PasteRules() {}

    /** Self test only: check the rules as if the service were there or not; null restores the real limits. */
    static void useServiceForTest(Boolean available) { serviceForTest = available; }

    /** True when the patched manifest has the foreground service, so large pastes are allowed. */
    public static boolean serviceAvailable() {
        Boolean forced = serviceForTest;
        if (forced != null) return forced;
        Boolean known = serviceAvailable;
        if (known == null) {
            Context context = ModKit.context();
            known = context != null && OpService.available(context);
            if (context != null) serviceAvailable = known;
        }
        return known;
    }

    /** Entries one paste may have, folder contents included (DESIGN §10.8). */
    public static int maxEntries() { return JobSize.maxEntries(serviceAvailable()); }

    /** Bytes one paste may have. */
    public static long maxBytes() { return JobSize.maxBytes(serviceAvailable()); }

    public enum Reason {
        /** Every item is already in the target folder. */
        SAME_FOLDER,
        /** A source folder would be pasted into itself or below itself. */
        INTO_SELF,
        /** The target is missing, not a folder or not writable. */
        NOT_WRITABLE,
        /** Android/ or .FilesPlus (including everything below them), or a place outside the storage volumes. */
        PROTECTED,
        /**
         * More than {@link #MAX_ITEMS} entries or more than {@link #MAX_BYTES} in total, folders counted with their
         * contents, or a folder that was not measured (waits for S6).
         */
        TOO_LARGE,
        /** SMB is never a source. */
        SMB,
        /** The list of shares of an SMB connection: a share has to be opened first. */
        SHARE_LIST,
        /** The folder on the server could not be opened when the paste started. */
        UNREACHABLE,
        /** The "All" tab setting does not give a folder to paste into. */
        ALL_TAB_DISABLED,
        /** The clipboard has nothing in it. */
        EMPTY,
        /** The destination volume lacks the space for the copied bytes plus 64 MB (found when the paste starts). */
        NO_SPACE
    }

    public static final class Result {
        public final boolean ok;
        /** Null when {@link #ok}. */
        public final Reason reason;
        /** Only with {@link #ok}: the target is an "All" tab set to "ask"; the user must pick a folder first. */
        public final boolean needsPicker;

        private Result(boolean ok, Reason reason, boolean needsPicker) {
            this.ok = ok;
            this.reason = reason;
            this.needsPicker = needsPicker;
        }

        static Result ok() { return new Result(true, null, false); }

        static Result pick() { return new Result(true, null, true); }

        static Result refused(Reason reason) { return new Result(false, reason, false); }

        @Override public String toString() { return ok ? (needsPicker ? "ok(pick)" : "ok") : reason.name(); }
    }

    public static Result check(Clipboard.State state, PasteTarget target) {
        try {
            return decide(state, target);
        } catch (IOException | RuntimeException e) {
            // A folder that cannot even be resolved is not a place to paste into.
            return Result.refused(Reason.NOT_WRITABLE);
        }
    }

    private static Result decide(Clipboard.State state, PasteTarget target) throws IOException {
        if (state == null || state.items.isEmpty()) return Result.refused(Reason.EMPTY);
        if (target == null) return Result.refused(Reason.NOT_WRITABLE);
        for (ClipItem item : state.items) {
            if (item.path() == null || item.path().startsWith("smb://")) return Result.refused(Reason.SMB);
        }
        if (target.isSmb()) return decideServer(state, target);
        if (target.isAllTab()) {
            if (target.needsPicker()) return tooLarge(state) ? Result.refused(Reason.TOO_LARGE) : Result.pick();
            if (target.folder() == null) return Result.refused(Reason.ALL_TAB_DISABLED);
        }
        File dest = target.folder();
        if (dest == null) return Result.refused(Reason.NOT_WRITABLE);

        List<File> roots = canonicalRoots(target.roots());
        File destCanonical = dest.getCanonicalFile();
        File destVolume = volumeOf(destCanonical, roots);
        // Fail closed: a target outside the known volumes, or inside Android/ or .FilesPlus, is protected.
        if (destVolume == null || isSystemFolder(relative(destVolume, destCanonical))) {
            return Result.refused(Reason.PROTECTED);
        }

        List<File> sources = new ArrayList<>();
        int inTarget = 0;
        for (ClipItem item : state.items) {
            File raw = new File(item.path());
            File source = canonicalSource(raw);
            File volume = volumeOf(source, roots);
            if (protectedSource(source, volume)) return Result.refused(Reason.PROTECTED);
            if (volume == null) continue; // A missing source on an unmounted volume is skipped later.
            sources.add(source);
            if (item.isDir() || Files.isDirectory(source.toPath(), LinkOption.NOFOLLOW_LINKS)) {
                if (within(destCanonical, source)) return Result.refused(Reason.INTO_SELF);
            }
            if (state.mode == Clipboard.Mode.CUT && same(source.getParentFile(), destCanonical)) inTarget++;
        }
        if (!sources.isEmpty() && inTarget == sources.size()) return Result.refused(Reason.SAME_FOLDER);

        if (!writable(dest, target.createIfMissing())) return Result.refused(Reason.NOT_WRITABLE);
        if (tooLarge(state)) return Result.refused(Reason.TOO_LARGE);
        return Result.ok();
    }

    /** Only the sources are looked at: whether the server answers shows when the paste starts (DESIGN 10.14). */
    private static Result decideServer(Clipboard.State state, PasteTarget target) throws IOException {
        if (target.server() == null) return Result.refused(Reason.SHARE_LIST);
        List<File> roots = canonicalRoots(target.roots());
        for (ClipItem item : state.items) {
            File source = canonicalSource(new File(item.path()));
            if (protectedSource(source, volumeOf(source, roots))) return Result.refused(Reason.PROTECTED);
        }
        return tooLarge(state) ? Result.refused(Reason.TOO_LARGE) : Result.ok();
    }

    /**
     * Folders count their contents. Above the limits, a walk that stopped early ({@code overLimit}) and a folder
     * that was never measured (an old clipboard entry; {@link ClipItem#UNKNOWN_COUNT}) are all too large: the
     * safer choice, since an unmeasured folder could hold any number of files. Cut again to measure it.
     */
    private static boolean tooLarge(Clipboard.State state) {
        long entries = 0;
        long bytes = 0;
        for (ClipItem item : state.items) {
            if (item.overLimit()) return true;
            if (item.isDir() && item.fileCount() == ClipItem.UNKNOWN_COUNT) return true;
            entries += Math.max(1, item.fileCount());
            bytes += Math.max(0, item.size());
        }
        return entries > maxEntries() || bytes > maxBytes();
    }

    private static boolean writable(File dest, boolean createIfMissing) {
        if (dest.isDirectory()) return dest.canWrite();
        if (!createIfMissing || dest.exists()) return false;
        File parent = dest.getAbsoluteFile().getParentFile();
        return parent != null && parent.isDirectory() && parent.canWrite();
    }

    /** Shared cut/paste protection: resolve the parent, preserving the source itself when it is a link. */
    static boolean protectedSource(File raw, List<File> roots) throws IOException {
        File source = canonicalSource(raw);
        return protectedSource(source, volumeOf(source, canonicalRoots(roots)));
    }

    private static File canonicalSource(File raw) throws IOException {
        File parent = raw.getAbsoluteFile().getParentFile();
        return parent == null ? raw : new File(parent.getCanonicalFile(), raw.getName());
    }

    private static boolean protectedSource(File source, File volume) {
        // A missing source outside the mounted volumes is skipped later; an existing one is protected.
        return volume == null ? Files.exists(source.toPath(), LinkOption.NOFOLLOW_LINKS)
                : isSystemFolder(relative(volume, source));
    }

    private static List<File> canonicalRoots(List<File> roots) throws IOException {
        List<File> out = new ArrayList<>();
        for (File root : roots) out.add(root.getCanonicalFile());
        return out;
    }

    /** The volume root that contains {@code path} (the longest match), or null. Compared case-insensitively. */
    private static File volumeOf(File path, List<File> roots) {
        String p = lower(path);
        File best = null;
        for (File root : roots) {
            String r = lower(root);
            if ((p.equals(r) || p.startsWith(r + File.separator))
                    && (best == null || r.length() > lower(best).length())) {
                best = root;
            }
        }
        return best;
    }

    /** The part of {@code path} below its volume root, lower case with '/' separators ("" for the root). */
    private static String relative(File volume, File path) {
        String p = lower(path);
        String r = lower(volume);
        return p.length() <= r.length() ? "" : p.substring(r.length() + 1).replace(File.separatorChar, '/');
    }

    private static boolean isSystemFolder(String relative) {
        return relative.equals("android") || relative.startsWith("android/")
                || relative.equals(".filesplus") || relative.startsWith(".filesplus/");
    }

    /** True when {@code path} is {@code ancestor} or lies below it. */
    private static boolean within(File path, File ancestor) {
        String p = lower(path);
        String a = lower(ancestor);
        return p.equals(a) || p.startsWith(a + File.separator);
    }

    private static boolean same(File a, File b) {
        return a != null && b != null && lower(a).equals(lower(b));
    }

    private static String lower(File file) {
        return file.getPath().toLowerCase(Locale.ROOT);
    }

    // ---- user-visible text ------------------------------------------------------------------------------------

    /** The NO_SPACE sentence with the amount still missing, rounded up to whole megabytes. */
    public static String noSpaceMessage(Context context, long missingBytes) {
        boolean ja = "ja".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
        long mb = Math.max(1, (missingBytes + 1024 * 1024 - 1) / (1024 * 1024));
        return ja ? "貼り付け先の空き容量が足りません（あと " + mb + " MB 必要）"
                : "Not enough free space at the destination (" + mb + " MB more needed)";
    }

    /** {@code detail}: what the network or the server said; null when it answered that the folder does not exist. */
    public static String unreachableMessage(Context context, String detail) {
        boolean ja = "ja".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
        if (detail == null) return ja ? "SMB のフォルダが見つかりません" : "The SMB folder was not found";
        return (ja ? "SMB のフォルダを開けません。接続を確かめてください\n" : "Cannot open the SMB folder. Check the connection\n")
                + detail;
    }

    /**
     * A short sentence for a refused paste (Japanese or English by the app's language). SAME_FOLDER uses the app's
     * own plurals {@code error_move_to_same_directory} when they can be found.
     */
    public static String message(Context context, Reason reason, int itemCount, String folderName) {
        boolean ja = "ja".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
        switch (reason) {
            case SAME_FOLDER: {
                int id = context.getResources().getIdentifier("error_move_to_same_directory", "plurals",
                        context.getPackageName());
                if (id != 0) {
                    try {
                        return context.getResources().getQuantityString(id, Math.max(1, itemCount), folderName);
                    } catch (RuntimeException ignored) {
                        // Fall through to our own text.
                    }
                }
                return ja ? "すでに " + folderName + " にあります" : "Already in " + folderName;
            }
            case INTO_SELF:
                return ja ? "移動するフォルダの中には貼り付けられません" : "Cannot paste into the folder being moved";
            case NOT_WRITABLE:
                return ja ? "このフォルダには書き込めません" : "This folder is not writable";
            case PROTECTED:
                return ja ? "この場所（Android・.FilesPlus など）には貼り付けられません"
                        : "Cannot paste here (Android, .FilesPlus and similar)";
            case TOO_LARGE:
                if (serviceAvailable()) {
                    return ja ? "一度に貼り付けられるのは、フォルダの中身も含めて " + String.format("%,d", maxEntries())
                            + " 件までです。選ぶ数を減らしてください"
                            : "At most " + String.format("%,d", maxEntries())
                            + " items (folder contents included) can be pasted at once. Please select fewer";
                }
                return ja ? "一度に貼り付けられるのは、フォルダの中身も含めて 50 件・100MB までです。選ぶ数を減らしてください"
                        : "At most 50 items / 100MB (folder contents included) can be pasted at once. Please select fewer";
            case NO_SPACE:
                return ja ? "貼り付け先の空き容量が足りません" : "Not enough free space at the destination";
            case SMB:
                return ja ? "SMB にあるファイルの貼り付けにはまだ対応していません"
                        : "Pasting files that are on SMB is not supported yet";
            case SHARE_LIST:
                return ja ? "共有フォルダを開いてから貼り付けてください" : "Open a shared folder first";
            case UNREACHABLE:
                return unreachableMessage(context, null);
            case ALL_TAB_DISABLED:
                return ja ? "フォルダのタブを開いてください" : "Open a folder tab";
            case EMPTY:
            default:
                return ja ? "クリップボードは空です" : "The clipboard is empty";
        }
    }
}

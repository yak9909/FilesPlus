package app.filesplus.extension.trash;

/** Entry points of the "FilesPlus trash" patch (DESIGN 5.12.5). */
public final class TrashHooks {
    private TrashHooks() {}

    /** Replaced at patch time with {@code return true}. */
    public static boolean installed() { return false; }
}

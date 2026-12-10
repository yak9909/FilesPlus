package app.filesplus.extension.browse;

import app.filesplus.extension.DiagLog;

/** Shows the file name on video tiles in the storage browser's grid, as the app already does for audio. */
public final class VideoTileNames {
    private VideoTileNames() {}

    /** The patch replaces this body with {@code return true}. */
    public static boolean installed() {
        return false;
    }

    /**
     * @param original    the app's own decision (false for images and videos)
     * @param storageGrid the tile belongs to the storage browser's grid
     * @param video       the app's own video check for this file
     */
    public static boolean showTitle(boolean original, boolean storageGrid, boolean video) {
        return original || (storageGrid && video);
    }

    public static void hookError(Throwable t) {
        try {
            DiagLog.e("VideoTileNames", "Could not decide the video tile name", t);
        } catch (Throwable ignored) {
            // Keep the native tile even if diagnostics fail.
        }
    }
}

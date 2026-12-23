package app.filesplus.extension;

import android.content.Context;
import android.content.SharedPreferences;

/** Typed access to ModKit settings (SharedPreferences "modkit_prefs"). Add new keys here. */
public final class ModSettings {
    public static final String PREFS = "modkit_prefs";

    public static final String MEDIA_TRY_EXCEED_CAPABILITIES = "media.tryExceedCapabilities";
    public static final boolean DEFAULT_MEDIA_TRY_EXCEED_CAPABILITIES = true;

    public static final String SKIP_DOUBLE_TAP_SEC = "skip.doubleTapSec";
    public static final String SKIP_BUTTON_SEC = "skip.buttonSec";
    public static final int DEFAULT_SKIP_SEC = 10;
    public static final int MIN_SKIP_SEC = 1;
    public static final int MAX_SKIP_SEC = 600;
    public static final String SKIP_REWIND_TO_START = "skip.rewindToStart";
    public static final boolean DEFAULT_SKIP_REWIND_TO_START = true;

    public static final String PREVIEW_LONG_PRESS_SELECT = "preview.longPressSelect";
    public static final boolean DEFAULT_PREVIEW_LONG_PRESS_SELECT = true;
    public static final String PREVIEW_GIF_AS_VIDEO = "preview.gifAsVideo";
    public static final boolean DEFAULT_PREVIEW_GIF_AS_VIDEO = true;

    public static final String TABS_SHOW_EMPTY_FOLDERS = "tabs.showEmptyFolders";
    public static final String TABS_SHOW_HIDDEN = "tabs.showHidden";
    public static final boolean DEFAULT_TABS_SHOW_EMPTY_FOLDERS = false;
    public static final boolean DEFAULT_TABS_SHOW_HIDDEN = false;

    public static final String THUMBS_VIDEO_CACHE = "thumbs.video.cache";
    public static final String THUMBS_VIDEO_LIMIT_MB = "thumbs.video.limitMb";

    public static final String PASTE_ALL_TAB = "paste.allTab";

    public static final String SWITCH_TO_MEDIA_CATEGORY = "switch.toMediaCategory";
    public static final String SWITCH_ALL_TAB_TARGET = "switch.allTabTarget";
    private static final String SWITCH_LAST_FOLDER = "switch.lastFolder";

    public static final String GRID_STORAGE_FOLDER_COLUMNS = "grid.storage.folderColumns";
    public static final String GRID_STORAGE_FILE_COLUMNS = "grid.storage.fileColumns";

    /** FilesPlus trash (DESIGN 5.12.5): days an item is kept (7 / 30 / 60) and the last purge. */
    public static final String TRASH_RETENTION_DAYS = "trash.retentionDays";
    public static final int DEFAULT_TRASH_RETENTION_DAYS = 30;
    public static final String TRASH_LAST_PURGE = "trash.lastPurge";
    public static final String TRASH_LAST_PURGE_RESULT = "trash.lastPurgeResult";

    private ModSettings() {}

    public static int trashRetentionDays() {
        int days = getInt(TRASH_RETENTION_DAYS, DEFAULT_TRASH_RETENTION_DAYS);
        return days == 7 || days == 30 || days == 60 ? days : DEFAULT_TRASH_RETENTION_DAYS;
    }

    public static void setTrashRetentionDays(int days) {
        if (days == 7 || days == 30 || days == 60) putInt(TRASH_RETENTION_DAYS, days);
    }

    public static SharedPreferences prefs() {
        Context c = ModKit.context();
        return c == null ? null : c.getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    public static int getInt(String key, int def) {
        try {
            SharedPreferences p = prefs();
            return p == null ? def : p.getInt(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    public static void putInt(String key, int value) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putInt(key, value).apply();
    }

    public static boolean getBool(String key, boolean def) {
        try {
            SharedPreferences p = prefs();
            return p == null ? def : p.getBoolean(key, def);
        } catch (Throwable t) {
            return def;
        }
    }

    public static void putBool(String key, boolean value) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putBoolean(key, value).apply();
    }

    private static int clampSkip(int v) {
        return Math.max(MIN_SKIP_SEC, Math.min(MAX_SKIP_SEC, v));
    }

    public static int skipDoubleTapSec() {
        return clampSkip(getInt(SKIP_DOUBLE_TAP_SEC, DEFAULT_SKIP_SEC));
    }

    public static int skipButtonSec() {
        return clampSkip(getInt(SKIP_BUTTON_SEC, DEFAULT_SKIP_SEC));
    }

    public static boolean skipRewindToStart() {
        return getBool(SKIP_REWIND_TO_START, DEFAULT_SKIP_REWIND_TO_START);
    }

    /** The video page's player: "auto", "original" or "vlc" (DESIGN 5.5.1). */
    public static final String MEDIA_ENGINE = "media.engine";

    public static String mediaEngine() {
        try {
            SharedPreferences p = prefs();
            return p == null ? "auto" : p.getString(MEDIA_ENGINE, "auto");
        } catch (Throwable t) {
            return "auto";
        }
    }

    public static void setMediaEngine(String value) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString(MEDIA_ENGINE, value).apply();
    }

    public static String pasteAllTab() {
        try {
            SharedPreferences p = prefs();
            return p == null ? "off" : p.getString(PASTE_ALL_TAB, "off");
        } catch (Throwable t) {
            return "off";
        }
    }

    public static void setPasteAllTab(String value) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString(PASTE_ALL_TAB, value).apply();
    }

    public static String switchToMediaCategory() {
        return switchValue(SWITCH_TO_MEDIA_CATEGORY, "auto");
    }

    public static String switchAllTabTarget() {
        return switchValue(SWITCH_ALL_TAB_TARGET, "default");
    }

    public static String switchLastFolder() {
        return switchValue(SWITCH_LAST_FOLDER, null);
    }

    public static void rememberSwitchFolder(String path) {
        if (!path.equals(switchLastFolder())) setSwitchChoice(SWITCH_LAST_FOLDER, path);
    }

    public static void setSwitchChoice(String key, String value) {
        SharedPreferences p = prefs();
        if (p != null) p.edit().putString(key, value).apply();
    }

    private static String switchValue(String key, String fallback) {
        try {
            SharedPreferences p = prefs();
            return p == null ? fallback : p.getString(key, fallback);
        } catch (Throwable t) {
            DiagLog.e("switch", "Cannot read " + key, t);
            return fallback;
        }
    }
}

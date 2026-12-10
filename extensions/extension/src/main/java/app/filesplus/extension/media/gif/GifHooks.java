package app.filesplus.extension.media.gif;

import android.content.Context;
import android.net.Uri;
import android.os.ParcelFileDescriptor;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModKit;
import app.filesplus.extension.ModSettings;

import java.io.FileInputStream;
import java.io.InputStream;

/** Entry points of the "GIF as video" patch (called from generated smali). Never throw. */
public final class GifHooks {
    private GifHooks() {}

    private static final String TAG = "GifAsVideo";

    private static volatile int routed;
    private static volatile int rejected;
    private static volatile int players;
    private static volatile int failures;
    private static volatile String lastFailure;

    /** The patch replaces this body with {@code return true}. */
    public static boolean installed() {
        return false;
    }

    public static boolean enabled() {
        return ModSettings.getBool(ModSettings.PREVIEW_GIF_AS_VIDEO, ModSettings.DEFAULT_PREVIEW_GIF_AS_VIDEO);
    }

    /**
     * A video page showing this MIME type was routed here by {@link #shouldPlayAsVideo}. Both entry points go
     * through here, so a half-applied patch ({@link #installed} is written last) routes nothing.
     */
    public static boolean isGifPage(String mime) {
        return installed() && "image/gif".equalsIgnoreCase(mime);
    }

    /**
     * Image branch of the preview page factory (main thread): true to open the video page instead. Reads at most
     * the first 64 KiB, and only of files on this device ({@link GifUris}); anything else keeps the image page.
     */
    public static boolean shouldPlayAsVideo(String mime, String uri) {
        try {
            if (!isGifPage(mime) || uri == null || !enabled()) return false;
            Context context = ModKit.context();
            if (context == null) return false;
            Uri parsed = Uri.parse(uri);
            if (!GifUris.isLocal(parsed.getScheme(), parsed.getAuthority(), context.getPackageName())) {
                rejected++;
                return false;
            }
            boolean ok;
            try (ParcelFileDescriptor pfd = context.getContentResolver().openFileDescriptor(parsed, "r")) {
                if (pfd == null) return false;
                long size = pfd.getStatSize();
                InputStream in = new FileInputStream(pfd.getFileDescriptor());
                ok = GifProbe.quick(in, size);
            }
            if (ok) routed++; else rejected++;
            return ok;
        } catch (Throwable t) {
            rejected++;
            hookError(t);
            return false;
        }
    }

    static void playerCreated() {
        players++;
    }

    static void recordFailure(Throwable t) {
        failures++;
        lastFailure = String.valueOf(t);
    }

    /** One diagnostics line. */
    public static String summary(boolean japanese) {
        if (!installed()) return japanese ? "未適用" : "Not installed";
        String base = japanese
                ? "適用済み · 動画で開いた " + routed + " · 画像のまま " + rejected + " · 再生 " + players + " · 失敗 " + failures
                : "Installed · opened as video " + routed + " · kept as image " + rejected + " · players " + players
                        + " · failures " + failures;
        String last = lastFailure;
        return last == null ? base : base + "\n" + last;
    }

    public static void hookError(Throwable t) {
        try {
            DiagLog.e(TAG, "GIF hook failed", t);
        } catch (Throwable ignored) {
            // Keep the native page even if diagnostics fail.
        }
    }
}

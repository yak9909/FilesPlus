package app.filesplus.extension.media.vlc;

import android.os.Process;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModSettings;

import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;

/** Entry points the "VLC playback engine" patch calls. Everything here runs on the main thread unless noted. */
public final class VlcHooks {
    private static final String TAG = "Vlc";
    private static final List<WeakReference<VlcVideoBridge>> bridges = new ArrayList<>();
    private static int lastError;
    private static volatile String lastEngine = "-";
    private static volatile String lastFrames = "-";

    private VlcHooks() {}

    /** The patch makes this return true. */
    public static boolean installed() { return false; }

    /** Whether the page's player gets a bridge around it. */
    public static boolean wraps(String mime) {
        return installed() && VlcSwitch.handles(mime) && !VlcSwitch.ORIGINAL.equals(ModSettings.mediaEngine());
    }

    static void register(VlcVideoBridge bridge) {
        bridges.removeIf(ref -> ref.get() == null);
        bridges.add(new WeakReference<>(bridge));
    }

    /** The page's video view is told the size of the picture. */
    public static void onVideoSize(Object view, int width, int height) {
        try {
            for (WeakReference<VlcVideoBridge> ref : bridges) {
                VlcVideoBridge bridge = ref.get();
                if (bridge != null && bridge.view() == view) bridge.onOriginalSize(width, height);
            }
        } catch (Throwable t) {
            hookError(t);
        }
    }

    /** Media3's error code. The page's own callback follows within the same call, or after some more attempts. */
    public static void onPlayerError(int code) {
        lastError = code;
        for (WeakReference<VlcVideoBridge> ref : bridges) {
            VlcVideoBridge bridge = ref.get();
            if (bridge != null) bridge.onAttemptFailed(code);
        }
    }

    /** True when the page must not hear of the error because libVLC takes over. */
    public static boolean takesError(Object callback) {
        try {
            int code = lastError;
            lastError = 0;
            for (WeakReference<VlcVideoBridge> ref : bridges) {
                VlcVideoBridge bridge = ref.get();
                if (bridge != null && bridge.callback() == callback) return bridge.onOriginalError(code);
            }
        } catch (Throwable t) {
            hookError(t);
        }
        return false;
    }

    static void engine(String text) {
        lastEngine = text;
        DiagLog.i(TAG, text);
    }

    /** Any thread. */
    static void played(int shown, int lost) {
        lastFrames = shown + " / " + lost;
        DiagLog.i(TAG, "Frames shown " + shown + ", lost " + lost);
    }

    public static void hookError(Throwable t) {
        DiagLog.e(TAG, "Playback engine hook failed", t);
    }

    public static String summary(boolean japanese) {
        if (!installed()) return japanese ? "未適用" : "Not installed";
        return (Process.is64Bit() ? "64-bit" : "32-bit") + ", libVLC: " + VlcLibrary.summary()
                + (japanese ? "\n最後の切り替え: " : "\nLast switch: ") + lastEngine
                + (japanese ? "\n表示したコマ / 捨てたコマ: " : "\nFrames shown / lost: ") + lastFrames;
    }
}

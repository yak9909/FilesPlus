package app.filesplus.extension.media.vlc;

import android.content.Context;
import android.os.Process;

import app.filesplus.extension.DiagLog;

import org.videolan.libvlc.LibVLC;

import java.util.ArrayList;
import java.util.List;

/** The one libVLC instance of the process; its native libraries are added to the app by the patch. */
public final class VlcLibrary {
    private static final String TAG = "Vlc";
    private static Boolean available;
    private static String problem = "";
    private static LibVLC instance;

    private VlcLibrary() {}

    /** Loads the native libraries on the first call. False when the patch is off or they cannot be loaded. */
    public static synchronized boolean available() {
        if (available == null) {
            try {
                LibVLC.loadLibraries();
                available = true;
                DiagLog.i(TAG, "Loaded libVLC " + LibVLC.version() + " (" + (Process.is64Bit() ? "64" : "32") + "-bit)");
            } catch (Throwable t) {
                available = false;
                problem = String.valueOf(t.getMessage());
                DiagLog.e(TAG, "libVLC could not be loaded", t);
            }
        }
        return available;
    }

    /** Creating it reads the plugin list and takes a while: never call this on the main thread. */
    static synchronized LibVLC get(Context context) {
        if (!available()) throw new IllegalStateException("libVLC is not available: " + problem);
        if (instance == null) {
            List<String> options = new ArrayList<>();
            options.add("--no-osd");
            options.add("--no-spu");
            // Its first use lists the system's fonts, which held up the picture for 26 s on the emulator.
            options.add("--text-renderer=none");
            options.add("--no-lua");
            // The app's Surface is scaled by the GPU; the default draws with 16-bit colours on the CPU.
            options.add("--vout=gles2,none");
            // As VLC for Android does: no deblocking on frames that no other frame depends on.
            options.add("--avcodec-skiploopfilter");
            options.add("1");
            options.add("--audio-time-stretch"); // keep the pitch when the speed changes
            instance = new LibVLC(context.getApplicationContext(), options);
        }
        return instance;
    }

    /** One line for the diagnostics page; does not load anything. */
    public static synchronized String summary() {
        return available == null ? "not loaded yet" : available ? "loaded" : "failed: " + problem;
    }
}

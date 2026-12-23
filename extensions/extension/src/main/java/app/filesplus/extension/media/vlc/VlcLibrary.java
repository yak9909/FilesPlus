package app.filesplus.extension.media.vlc;

import android.content.Context;
import android.os.Process;

import app.filesplus.extension.DiagLog;

import org.videolan.libvlc.LibVLC;

import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.Executor;

/** The one libVLC instance of the process; its native libraries are added to the app by the patch. */
public final class VlcLibrary {
    private static final String TAG = "Vlc";
    /** Loading the libraries takes a moment; the main thread leaves it to this one. */
    static final Executor LOADER = VlcPlayer.worker("FilesPlus-VLC-load");
    /** Null until it was tried. */
    private static volatile Boolean available;
    private static volatile String problem = "";
    private static LibVLC instance;

    private VlcLibrary() {}

    /** Loads the native libraries on the first call: not for the main thread. False when they cannot be loaded. */
    static synchronized boolean available() {
        if (available == null) {
            try {
                // First by ourselves: LibVLC ends the process when one of them is missing.
                System.loadLibrary("c++_shared");
                System.loadLibrary("vlc");
                System.loadLibrary("vlcjni");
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

    /** True when it is known by now that libVLC cannot be used. */
    static boolean unavailable() { return Boolean.FALSE.equals(available); }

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
    public static String summary() {
        Boolean known = available;
        return known == null ? "not loaded yet" : known ? "loaded" : "failed: " + problem;
    }
}

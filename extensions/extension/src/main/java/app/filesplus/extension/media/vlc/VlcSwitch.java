package app.filesplus.extension.media.vlc;

import java.util.Locale;

/** When a video page changes from the app's own player to libVLC (no Android classes). */
final class VlcSwitch {
    static final String AUTO = "auto";
    static final String ORIGINAL = "original";
    static final String VLC = "vlc";

    /** The device's software decoders advertise up to 2048 per side, and play such videos smoothly. */
    private static final int MAX_SIDE = 2048;
    private static final long SAME_PLACE_MS = 3_000;

    private VlcSwitch() {}

    static boolean handles(String mime) {
        return mime != null && mime.toLowerCase(Locale.ROOT).startsWith("video/");
    }

    static boolean fromStart(String mode) {
        return VLC.equals(mode);
    }

    static boolean onSize(String mode, int width, int height) {
        return AUTO.equals(mode) && Math.max(width, height) > MAX_SIDE;
    }

    /** After losing a file on the network: not again when it was lost at this place before (a damaged file). */
    static boolean worthRetry(long atMs, long lostAtMs) {
        return lostAtMs < 0 || Math.abs(atMs - lostAtMs) > SAME_PLACE_MS;
    }

    /** Media3's codes for a container or a codec it cannot handle; a read error would fail in libVLC as well. */
    static boolean onError(String mode, int code) {
        return AUTO.equals(mode) && (code >= 3001 && code <= 3004 || code >= 4001 && code <= 4005);
    }
}

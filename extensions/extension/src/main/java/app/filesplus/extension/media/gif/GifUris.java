package app.filesplus.extension.media.gif;

/**
 * Which preview URIs may be probed on the main thread: only ones that are files on this device. A content URI of
 * another app (a GIF opened from a messenger or a cloud app) can block in openFile until a download finishes, so
 * those keep the image page.
 */
final class GifUris {
    private GifUris() {}

    /** Providers of files on this device (MediaStore, the storage and media document providers). */
    private static final String[] LOCAL_AUTHORITIES = {
            "media",
            "com.android.externalstorage.documents",
            "com.android.providers.media.documents",
            "com.android.providers.downloads.documents",
    };

    /** Our own providers that serve something other than local files. */
    private static final String[] REMOTE_OWN_SUFFIXES = {".smb.documents"};

    /** Never read (another app's URI, or not a URI we understand). */
    static final int OTHER = 0;
    /** A file on this device: read on the main thread. */
    static final int LOCAL = 1;
    /** Our SMB provider: read on a background thread with a time limit ({@link GifTimedProbe}). */
    static final int SMB = 2;

    /**
     * @param scheme the URI's scheme
     * @param authority the URI's authority (null for file URIs)
     * @param ownPackage this app's package name (its own providers start with it)
     */
    static int kind(String scheme, String authority, String ownPackage) {
        if (scheme == null) return OTHER;
        if (scheme.equalsIgnoreCase("file")) return LOCAL;
        if (!scheme.equalsIgnoreCase("content") || authority == null) return OTHER;
        for (String local : LOCAL_AUTHORITIES) {
            if (local.equals(authority)) return LOCAL;
        }
        if (ownPackage == null || ownPackage.isEmpty() || !authority.startsWith(ownPackage + ".")) return OTHER;
        for (String suffix : REMOTE_OWN_SUFFIXES) {
            if (authority.endsWith(suffix)) return SMB;
        }
        return LOCAL;
    }

    static boolean isLocal(String scheme, String authority, String ownPackage) {
        return kind(scheme, authority, ownPackage) == LOCAL;
    }
}

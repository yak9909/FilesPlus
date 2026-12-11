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

    /**
     * @param scheme the URI's scheme
     * @param authority the URI's authority (null for file URIs)
     * @param ownPackage this app's package name (its own providers start with it)
     */
    static boolean isLocal(String scheme, String authority, String ownPackage) {
        if (scheme == null) return false;
        if (scheme.equalsIgnoreCase("file")) return true;
        if (!scheme.equalsIgnoreCase("content") || authority == null) return false;
        for (String local : LOCAL_AUTHORITIES) {
            if (local.equals(authority)) return true;
        }
        if (ownPackage == null || ownPackage.isEmpty() || !authority.startsWith(ownPackage + ".")) return false;
        for (String suffix : REMOTE_OWN_SUFFIXES) {
            if (authority.endsWith(suffix)) return false;
        }
        return true;
    }
}

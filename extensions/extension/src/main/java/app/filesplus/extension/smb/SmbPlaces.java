package app.filesplus.extension.smb;

import android.content.Context;
import android.net.Uri;
import android.os.SystemClock;
import android.provider.DocumentsContract;

import app.filesplus.extension.ModKit;
import app.filesplus.extension.browse.Location;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.RoutedFs;
import app.filesplus.extension.ui.ProtoNode;

import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.Share;

import java.io.IOException;
import java.util.HashMap;
import java.util.Map;

/**
 * Folders of the saved connections as the paste engine names them, {@code smb://<connection>/<share>/<path>}
 * (DESIGN 10.14). Only {@link #connect} and the returned file systems use the network.
 */
public final class SmbPlaces {
    /** After a failed connect, everything else that needs the share fails at once for this long. */
    private static final long RETRY_MS = 10_000;
    private static final Map<String, Mounted> MOUNTED = new HashMap<>();

    private SmbPlaces() {}

    /** The share cannot be opened: server off, wrong password, share or connection gone. */
    public static final class Unreachable extends IOException {
        public final String detail;

        Unreachable(String detail, Throwable cause) {
            super("Share unavailable: " + detail, cause);
            this.detail = detail;
        }
    }

    private static final class Mounted {
        final String target;
        final Source source;
        final Fs fs;

        Mounted(String target, Source source, Fs fs) {
            this.target = target;
            this.source = source;
            this.fs = fs;
        }
    }

    private static final class Source implements SmbFs.ShareSource {
        final String id;
        final String share;
        private Unreachable failure;
        private long failedAt;

        Source(String id, String share) {
            this.id = id;
            this.share = share;
        }

        @Override public DiskShare acquire() throws IOException {
            synchronized (this) {
                if (failure != null && SystemClock.elapsedRealtime() - failedAt < RETRY_MS) {
                    throw new Unreachable(failure.detail, failure);
                }
            }
            SmbConnection connection = SmbConnectionStore.get(id);
            if (connection == null) throw new Unreachable("The saved connection is gone", null);
            try {
                Share leased = SmbSessionPool.acquire(connection, share, null);
                if (leased instanceof DiskShare) {
                    retry();
                    return (DiskShare) leased;
                }
                SmbSessionPool.release(id, share, leased);
                throw new IOException("Not a disk share");
            } catch (IOException | RuntimeException e) {
                Unreachable now = new Unreachable(SmbErrors.describe(e), e);
                synchronized (this) {
                    failure = now;
                    failedAt = SystemClock.elapsedRealtime();
                }
                throw now;
            }
        }

        synchronized void retry() { failure = null; }

        @Override public void release(DiskShare used) { SmbSessionPool.release(id, share, used); }
        @Override public void invalidate(DiskShare used) { SmbSessionPool.invalidate(id, share, used); }
    }

    /** The place of a path of {@link SmbVfs}; null for the list of shares, which holds no files. */
    static Location location(SmbConnection connection, String path) {
        String clean = SmbPath.normalize(path);
        if (connection.hasShare()) return Location.smb(connection.id, connection.share, clean);
        if (clean.isEmpty()) return null;
        int cut = clean.indexOf('/');
        return cut < 0 ? Location.smb(connection.id, clean, "")
                : Location.smb(connection.id, clean.substring(0, cut), clean.substring(cut + 1));
    }

    /** The place of a folder shown by the storage browser; null for a list of shares or an unknown connection. */
    public static Location ofFolder(byte[] folder) {
        Context context = ModKit.context();
        Uri uri = Uri.parse(ProtoNode.decode(folder).getString(2));
        SmbDocId doc = SmbDocId.decode(DocumentsContract.isDocumentUri(context, uri)
                ? DocumentsContract.getDocumentId(uri) : DocumentsContract.getTreeDocumentId(uri));
        SmbConnection connection = SmbConnectionStore.get(doc.connectionId);
        return connection == null ? null : location(connection, doc.path);
    }

    /** {@code smb://<connection>/<share>}: the volume of a path. */
    public static String root(String path) throws IOException {
        Location place = Location.parse(path);
        if (place == null || !place.isSmb()) throw new IOException("Not a server path: " + path);
        return Location.smb(place.connectionId, place.share, "").toString();
    }

    private static Mounted mounted(String path) throws IOException {
        // Every path of one job starts with its share: find that without parsing each name again.
        int id = path.indexOf('/', RoutedFs.SCHEME.length());
        int share = id < 0 ? -1 : path.indexOf('/', id + 1);
        String root = share < 0 ? path : path.substring(0, share);
        Location place = Location.parse(root);
        if (place == null || !place.isSmb()) throw new IOException("Not a server path: " + path);
        SmbConnection connection = SmbConnectionStore.get(place.connectionId);
        String target = connection == null ? "" : connection.targetKey();
        synchronized (MOUNTED) {
            Mounted known = MOUNTED.get(root);
            // An edited connection may lead to another server: nothing recorded before may match there.
            if (known == null || !known.target.equals(target)) {
                Source source = new Source(place.connectionId, place.share);
                known = new Mounted(target, source, new SmbFs(source, root, device(root + '\n' + target),
                        () -> SmbVfs.forgetListings(place.connectionId)));
                MOUNTED.put(root, known);
            }
            return known;
        }
    }

    private static long device(String key) {
        long hash = 0xcbf29ce484222325L;
        for (int i = 0; i < key.length(); i++) hash = (hash ^ key.charAt(i)) * 0x100000001b3L;
        return hash;
    }

    /** The file system that serves a path. Does not connect. */
    public static Fs fs(String path) throws IOException { return mounted(path).fs; }

    /** Opens the share when needed. Blocking. */
    public static void connect(String path) throws IOException {
        Source source = mounted(path).source;
        source.release(source.acquire());
    }

    public static boolean reachable(String path) {
        try {
            connect(path);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    /** The user asks again: forget that the last connect failed. */
    public static void retry(String path) throws IOException { mounted(path).source.retry(); }

    /** True only when the saved connections are readable and this one is not among them. */
    public static boolean deleted(String path) {
        Location place = Location.parse(path);
        return place != null && place.isSmb() && SmbConnectionStore.deleted(place.connectionId);
    }

    /** Whether the connection is still saved. No network. */
    public static boolean saved(Location place) {
        return SmbConnectionStore.get(place.connectionId) != null;
    }

    private static String label(Location place) {
        SmbConnection connection = SmbConnectionStore.get(place.connectionId);
        return connection == null ? "SMB" : connection.label();
    }

    /** "folder (connection)"; the root of the connection's own share is just the connection. */
    public static String name(Location place, boolean ja) {
        SmbConnection connection = SmbConnectionStore.get(place.connectionId);
        String label = label(place);
        if (place.path.isEmpty() && connection != null && connection.hasShare()) return label;
        return ja ? place.name() + "（" + label + "）" : place.name() + " (" + label + ")";
    }

    /** "connection/folder/file" for reports. Anything else is returned as it is. */
    public static String readable(String path) {
        if (!RoutedFs.isRemote(path)) return path;
        Location place = Location.parse(path);
        if (place == null) return path;
        SmbConnection connection = SmbConnectionStore.get(place.connectionId);
        String share = connection != null && connection.hasShare() ? "" : "/" + place.share;
        return label(place) + share + (place.path.isEmpty() ? "" : "/" + place.path);
    }
}

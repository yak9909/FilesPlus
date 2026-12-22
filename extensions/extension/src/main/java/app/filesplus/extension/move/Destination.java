package app.filesplus.extension.move;

import app.filesplus.extension.browse.Location;
import app.filesplus.extension.ops.RoutedFs;
import app.filesplus.extension.smb.SmbPlaces;

import java.io.File;

/** The folder a paste or send goes to: on the device, or on a saved SMB connection (DESIGN 10.14). Immutable. */
public final class Destination {
    /** The absolute path, or {@code smb://<connection>/<share>/<path>}. Never put the latter into a File. */
    public final String path;
    private final File folder;
    private final Location server;

    private Destination(String path, File folder, Location server) {
        this.path = path;
        this.folder = folder;
        this.server = server;
    }

    public static Destination of(File folder) {
        return folder == null ? null : new Destination(folder.getPath(), folder, null);
    }

    public static Destination of(Location location) {
        if (location == null) return null;
        return location.isSmb() ? new Destination(location.toString(), null, location) : of(location.file());
    }

    /** From the stored form; null when it is neither. */
    public static Destination parse(String text) {
        if (RoutedFs.isRemote(text)) return of(Location.parse(text));
        return text != null && text.startsWith("/") ? of(new File(text)) : null;
    }

    public boolean remote() { return server != null; }

    /** Only for a folder of the device. */
    public File folder() {
        if (folder == null) throw new IllegalStateException("Not a folder of the device: " + path);
        return folder;
    }

    /** Only for a server; null otherwise. */
    public Location server() { return server; }

    /** The folder's own name; on a server followed by the connection. */
    public String name(boolean ja) {
        if (server != null) return SmbPlaces.name(server, ja);
        return folder.getName().isEmpty() ? folder.getPath() : folder.getName();
    }

    /** The whole path as the user knows it. */
    public String fullName() { return server != null ? SmbPlaces.readable(path) : folder.getAbsolutePath(); }

    @Override public String toString() { return path; }
}

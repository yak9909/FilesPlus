package app.filesplus.extension.trash;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.net.Uri;
import android.os.storage.StorageManager;
import android.os.storage.StorageVolume;
import android.view.Menu;
import android.view.MenuItem;
import android.widget.Toast;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.ModKit;
import app.filesplus.extension.foldertabs.TabMove;
import app.filesplus.extension.ops.TrashStore;
import app.filesplus.extension.settings.SettingsPages;
import app.filesplus.extension.ui.ForegroundActivity;
import app.filesplus.extension.ui.OriginalScreens;
import app.filesplus.extension.ui.ProtoNode;
import app.filesplus.extension.ui.ScreenArgs;

import java.io.File;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.function.Consumer;

/**
 * Entry points of the "FilesPlus trash" patch (DESIGN 5.12.5): the item on the app's trash screen, the read-only
 * rule for everything below {@code <volume>/.FilesPlus}, and opening a volume's trash in the storage browser.
 */
public final class TrashHooks {
    static final String AREA = "trash";
    static final int ENTRY = 0x7e545233;
    private static final long ROOTS_TTL_MS = 10_000;
    private static List<File> roots;
    private static long rootsAt;

    private TrashHooks() {}

    /** Replaced at patch time with {@code return true}. */
    public static boolean installed() { return false; }

    public static void hookError(Throwable error) { DiagLog.e(AREA, "Trash hook failed", error); }

    // ---- paths ----

    /** Volume roots, cached briefly: menus ask on the main thread. */
    static synchronized List<File> roots() {
        long now = System.currentTimeMillis();
        Context app = ModKit.context();
        if (app != null && (roots == null || now - rootsAt > ROOTS_TTL_MS || now < rootsAt)) {
            roots = TrashActions.roots(app);
            rootsAt = now;
        }
        return roots == null ? new ArrayList<>() : roots;
    }

    /** The volume root of {@code path}, or null. */
    static File rootOf(String path) {
        File best = null;
        if (path == null) return null;
        for (File root : roots()) {
            String r = root.getPath();
            if ((path.equals(r) || path.startsWith(r + "/")) && (best == null || r.length() > best.getPath().length())) {
                best = root;
            }
        }
        return best;
    }

    /** The path below its volume root ("" for the root itself), or null. */
    private static String[] relative(String path) {
        File root = rootOf(path);
        if (root == null) return null;
        String rest = path.length() == root.getPath().length() ? "" : path.substring(root.getPath().length() + 1);
        return new String[]{root.getPath(), rest};
    }

    /** {@code <volume>/.FilesPlus} or anything below it (any case, like the paste rules). */
    public static boolean readOnlyPath(String path) {
        String[] rel = relative(path);
        if (rel == null || rel[1].isEmpty()) return false;
        String top = rel[1].split("/", 2)[0];
        return top.toLowerCase(Locale.ROOT).equals(".filesplus");
    }

    /**
     * Replaces {@code path.contains("/.")} in the storage browser's "is hidden" test for file-system entries, so the
     * FilesPlus trash can be browsed while "Show hidden files" is off. Everything else keeps the app's answer.
     */
    public static boolean hiddenPathContains(String path, CharSequence needle) {
        boolean hidden = path.contains(needle);
        try {
            if (!hidden || !installed() || !path.contains("/.FilesPlus/trash")) return hidden;
            String[] rel = relative(path);
            return rel == null || !TrashStore.shownInTrash(rel[1]);
        } catch (Throwable t) {
            hookError(t);
            return hidden;
        }
    }

    /** {root, opId} when {@code path} is an operation folder of a trash or below one; else null. */
    static String[] opOf(String path) {
        String[] rel = relative(path);
        if (rel == null) return null;
        String[] parts = rel[1].split("/");
        if (parts.length < 3 || !parts[0].equals(".FilesPlus") || !parts[1].equals("trash") || parts[2].isEmpty()) return null;
        return new String[]{rel[0], parts[2]};
    }

    /**
     * {root, op folder, path below the op folder} when {@code path} is something inside an operation folder that can
     * be restored on its own; null for the folder itself and its manifest.
     */
    static String[] partOf(String path) {
        String[] op = opOf(path);
        if (op == null || isOpDir(path)) return null;
        String rest = path.substring(op[0].length() + "/.FilesPlus/trash/".length() + op[1].length() + 1);
        return rest.isEmpty() || TrashStore.isManifest(rest) ? null : new String[]{op[0], op[1], rest};
    }

    /** {@code <volume>/.FilesPlus/trash/<opId>} exactly. */
    static boolean isOpDir(String path) {
        String[] rel = relative(path);
        return rel != null && rel[1].startsWith(".FilesPlus/trash/") && rel[1].split("/").length == 3;
    }

    /** {@code <volume>/.FilesPlus/trash} exactly. */
    static boolean isTrashRoot(String path) {
        String[] rel = relative(path);
        return rel != null && rel[1].equals(".FilesPlus/trash");
    }

    /** A local path from a file:// URI or an absolute path, else null. */
    static String localPath(String value) {
        if (value == null) return null;
        if (value.startsWith("/")) return value;
        if (!value.startsWith("file:")) return null;
        Uri uri = Uri.parse(value);
        String authority = uri.getAuthority();
        return authority == null || authority.isEmpty() ? uri.getPath() : null;
    }

    // ---- read-only rule, used by the SMB hooks (filterMenu, filterList, FAB, drop) ----

    /** Whether a native folder (kqg: field 2 is its URI) lies below .FilesPlus. Never throws. */
    public static boolean readOnlyFolder(Object folder) {
        try {
            if (!installed() || folder == null) return false;
            byte[] bytes = folder instanceof byte[] ? (byte[]) folder : ScreenArgs.serialize(folder);
            return bytes != null && readOnlyPath(localPath(ProtoNode.decode(bytes).getString(2)));
        } catch (Throwable t) {
            hookError(t);
            return false;
        }
    }

    /** Whether a native file entry (field 1 path, field 9 URI) lies below .FilesPlus. Never throws. */
    public static boolean readOnlyFile(Object file) {
        try {
            if (!installed() || file == null) return false;
            byte[] bytes = file instanceof byte[] ? (byte[]) file : ScreenArgs.serialize(file);
            if (bytes == null) return false;
            ProtoNode node = ProtoNode.decode(bytes);
            String path = localPath(node.getString(1));
            if (path == null) path = localPath(node.getString(9));
            return readOnlyPath(path);
        } catch (Throwable t) {
            hookError(t);
            return false;
        }
    }

    private static final java.util.Set<Object> OWN_ROWS =
            java.util.Collections.newSetFromMap(new java.util.WeakHashMap<>());

    static synchronized void ownRow(Object row) { OWN_ROWS.add(row); }

    /**
     * Whether a list-form menu row was added by this patch. The SMB read-only filter keeps these; titles cannot
     * tell them apart (the app's own "Delete permanently" has the same English title).
     */
    public static synchronized boolean isOwnRow(Object row) { return row != null && OWN_ROWS.contains(row); }

    // ---- the app's trash screen ----

    /** After the trash screen inflates its menu: adds "FilesPlus trash" to the overflow, once. */
    public static void trashScreenMenu(Menu menu) {
        try {
            if (menu == null) return;
            menu.removeItem(ENTRY);
            Context context = ModKit.context();
            if (context == null) return;
            menu.add(Menu.NONE, ENTRY, Menu.NONE, TrashText.entry(context)).setOnMenuItemClickListener(item -> {
                try {
                    Activity host = ForegroundActivity.current();
                    if (host != null) open(host);
                } catch (Throwable t) { hookError(t); }
                return true;
            }).setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        } catch (Throwable t) { hookError(t); }
    }

    /** Opens the trash of the one volume that has entries, or asks which; a toast when there is none. */
    public static void open(Activity host) {
        Context app = host.getApplicationContext();
        TrashActions.read(() -> {
            List<File> withTrash = new ArrayList<>();
            for (TrashActions.VolumeTrash volume : TrashActions.volumes(app)) {
                if (!volume.entries.isEmpty()) withTrash.add(volume.root);
            }
            if (!withTrash.isEmpty()) TrashActions.tidy(app, withTrash);
            TrashActions.main(() -> {
                try {
                    if (host.isFinishing() || host.isDestroyed()) return;
                    if (withTrash.isEmpty()) {
                        Toast.makeText(host, TrashText.empty(host), Toast.LENGTH_SHORT).show();
                    } else if (withTrash.size() == 1) {
                        openVolume(host, withTrash.get(0));
                    } else {
                        CharSequence[] names = new CharSequence[withTrash.size()];
                        for (int i = 0; i < names.length; i++) names[i] = volumeName(host, withTrash.get(i));
                        Dialog[] dialog = new Dialog[1];
                        dialog[0] = SettingsPages.nativeChoices(host, TrashText.entry(host), names, -1, (d, which) -> {
                            try {
                                d.dismiss();
                                openVolume(host, withTrash.get(which));
                            } catch (Throwable t) { hookError(t); }
                        });
                        dialog[0].show();
                    }
                } catch (Throwable t) { hookError(t); }
            });
        });
    }

    private static void openVolume(Activity host, File root) {
        File trash = new File(new File(root, ".FilesPlus"), "trash");
        List<OriginalScreens.FolderRef> stack = OriginalScreens.stackFor(host, trash);
        if (stack.size() != 3) {
            DiagLog.e(AREA, "Unexpected trash stack " + stack, null);
            Toast.makeText(host, TrashText.empty(host), Toast.LENGTH_SHORT).show();
            return;
        }
        OriginalScreens.openStorage(host, stack, false, true);
    }

    private static String volumeName(Context context, File root) {
        try {
            StorageVolume volume = context.getSystemService(StorageManager.class).getStorageVolume(root);
            if (volume != null) return volume.getDescription(context);
        } catch (Throwable ignored) {
            // fall back to the path
        }
        return root.getPath();
    }

    // ---- settings and diagnostics ----

    /** Diagnostics line, read off the main thread; {@code done} runs on the main thread. */
    public static void summary(Context context, boolean ja, Consumer<String> done) {
        Context app = context.getApplicationContext();
        TrashActions.read(() -> {
            String text;
            try { text = TrashActions.summary(app, ja); }
            catch (Throwable t) { hookError(t); text = String.valueOf(t); }
            String result = text;
            TrashActions.main(() -> done.accept(result));
        });
    }

    public static void selfTest(Context context, Consumer<String> done) {
        TrashSelfTest.run(context.getApplicationContext(), done);
    }

    /** Diagnostics: run the purge now (ignores the once-a-day limit). */
    public static void purgeNow(Context context, Consumer<String> done) {
        Context app = context.getApplicationContext();
        TabMove.fileExecutor().execute(() -> {
            String result = TrashActions.purgeIfDue(app, true);
            TrashActions.main(() -> done.accept(result));
        });
    }
}

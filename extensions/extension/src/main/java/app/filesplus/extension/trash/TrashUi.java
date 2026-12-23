package app.filesplus.extension.trash;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.DialogInterface;
import android.os.Handler;
import android.os.Looper;
import android.view.Menu;
import android.view.MenuItem;
import android.view.View;
import android.widget.Button;
import android.widget.Toast;

import app.filesplus.extension.ModKit;
import app.filesplus.extension.ops.TrashStore;
import app.filesplus.extension.ui.ForegroundActivity;
import app.filesplus.extension.ui.ProtoNode;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

/**
 * "Restore" and "Delete permanently" in the storage browser (DESIGN 5.12.5). Rows of {@code .FilesPlus/trash} are
 * operation folders and get both on their ︙, long press and selection; inside one, the top ︙ gets both for the whole
 * folder and the rows get "Restore" for themselves. Everything else under .FilesPlus is read-only.
 */
public final class TrashUi {
    static final int RESTORE = 0x7e545231;
    static final int DELETE = 0x7e545232;
    private static final int TAG = 0x7e545234;
    private static final long CONFIRM_DELAY_MS = 3000;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());

    private TrashUi() {}

    private interface Resolver { String[] resolve() throws Exception; }

    /**
     * What a menu acts on, resolved when the item is pressed (may read files): {root, op folder...}, or with
     * {@code parts} {root, op folder, path below it...}, which can only be restored. Null when nothing is left.
     */
    public static final class Target {
        final boolean parts;
        private final Resolver resolver;
        Target(boolean parts, Resolver resolver) { this.parts = parts; this.resolver = resolver; }
        String[] resolve() throws Exception { return resolver.resolve(); }
    }

    /** Factory of the app's own list-menu rows (the clipboard patch's {@code clipMenuRow}). */
    public interface RowFactory { Object row(String title, Runnable action); }

    public static void removeItems(Menu menu) {
        if (menu == null) return;
        menu.removeItem(RESTORE);
        menu.removeItem(DELETE);
    }

    // ---- what a menu refers to ----

    /** A row's ︙ or long press: an operation folder of a trash, or a file or folder inside one. */
    public static Target row(String path, boolean folder) {
        if (!TrashHooks.installed() || path == null) return null;
        if (TrashHooks.isOpDir(path)) {
            String[] op = folder ? TrashHooks.opOf(path) : null;
            return op == null ? null : new Target(false, () -> op);
        }
        String[] part = TrashHooks.partOf(path);
        return part == null ? null : new Target(true, () -> part);
    }

    /** The local path of a selection entry (1 = a file with its path in 1 and URI in 9, 2 = a folder), or null. */
    private static String pathOf(ProtoNode entry) {
        if (entry.has(2)) return TrashHooks.localPath(entry.getMessage(2).getString(2));
        if (!entry.has(1)) return null;
        String path = TrashHooks.localPath(entry.getMessage(1).getString(1));
        return path != null ? path : TrashHooks.localPath(entry.getMessage(1).getString(9));
    }

    /**
     * A storage selection (wire numbers of the app's selection proto: 1 = all of a folder, 2 = individual entries;
     * see {@link #pathOf} for an entry). Either operation folders of one trash, or things inside one of them.
     */
    public static Target selection(ProtoNode selection) {
        if (!TrashHooks.installed() || selection == null) return null;
        if (selection.has(1)) {
            ProtoNode all = selection.getMessage(1);
            String parent = all == null || !all.has(1) ? null : TrashHooks.localPath(all.getMessage(1).getString(2));
            String[] inside = parent == null ? null : TrashHooks.opOf(parent);
            if (inside == null && (parent == null || !TrashHooks.isTrashRoot(parent))) return null;
            File root = TrashHooks.rootOf(parent);
            List<String> excluded = new ArrayList<>();
            for (ProtoNode entry : all.getMessages(2)) {
                String path = pathOf(entry);
                if (path == null) return null;                  // never touch something that was deselected
                excluded.add(new File(path).getName());
            }
            if (inside != null) {
                return new Target(true, () -> {
                    List<String> out = new ArrayList<>();
                    Collections.addAll(out, inside);
                    for (String name : TrashActions.FS.list(parent)) {
                        String[] part = excluded.contains(name) ? null : TrashHooks.partOf(parent + "/" + name);
                        if (part != null) out.add(part[2]);
                    }
                    return out.size() > 2 ? out.toArray(new String[0]) : null;
                });
            }
            return new Target(false, () -> {
                List<String> out = new ArrayList<>();
                out.add(root.getPath());
                for (TrashStore.Entry e : TrashStore.list(TrashActions.FS, root.getPath())) {
                    if (!excluded.contains(e.dirName) && !excluded.contains(e.opId)) out.add(e.dirName);
                }
                return out.size() > 1 ? out.toArray(new String[0]) : null;
            });
        }
        ProtoNode list = selection.getMessage(2);
        if (list == null) return null;
        List<String> parts = new ArrayList<>();
        String[] holder = null;
        for (ProtoNode entry : list.getMessages(1)) {
            String path = pathOf(entry);
            if (path == null) return null;
            if (TrashHooks.isOpDir(path)) continue;
            String[] op = TrashHooks.opOf(path);
            if (op == null || (holder != null && !(holder[0].equals(op[0]) && holder[1].equals(op[1])))) return null;
            holder = op;
            String[] part = TrashHooks.partOf(path);
            if (part != null) parts.add(part[2]);               // else the manifest: nothing to restore
        }
        if (holder != null) {
            if (parts.isEmpty()) return null;
            for (ProtoNode entry : list.getMessages(1)) if (TrashHooks.isOpDir(pathOf(entry))) return null;
            parts.add(0, holder[0]);
            parts.add(1, holder[1]);
            String[] fixed = parts.toArray(new String[0]);
            return new Target(true, () -> fixed);
        }
        List<String> ids = new ArrayList<>();
        String root = null;
        for (ProtoNode entry : list.getMessages(1)) {
            String path = entry.has(2) ? pathOf(entry) : null;  // a file is no operation folder
            if (path == null) return null;
            String[] op = TrashHooks.opOf(path);
            if (op == null || (root != null && !root.equals(op[0]))) return null;
            root = op[0];
            ids.add(op[1]);
        }
        if (ids.isEmpty()) return null;
        List<String> out = new ArrayList<>();
        out.add(root);
        out.addAll(ids);
        String[] fixed = out.toArray(new String[0]);
        return new Target(false, () -> fixed);
    }

    // ---- the top ︙ inside an operation folder ----

    /** Called when the storage browser builds its view: remembers the shown folder on the root view. */
    public static void storageView(View root, byte[] folder) {
        try {
            if (!TrashHooks.installed() || root == null || folder == null) return;
            String path = TrashHooks.localPath(ProtoNode.decode(folder).getString(2));
            root.setTag(TAG, path);
            if (path != null && (TrashHooks.isTrashRoot(path) || TrashHooks.opOf(path) != null)) TrashActions.shown();
        } catch (Throwable t) { TrashHooks.hookError(t); }
    }

    /** The top ︙: inside an operation folder (or below it), restore or delete that folder. */
    public static void options(View root, Menu menu) {
        try {
            if (!TrashHooks.installed() || menu == null) return;
            removeItems(menu);
            Object tag = root == null ? null : root.getTag(TAG);
            String path = tag instanceof String ? (String) tag : null;
            String[] op = path == null ? null : TrashHooks.opOf(path);
            if (op == null) return;
            add(menu, new Target(false, () -> op), false);
            MenuItem restore = menu.findItem(RESTORE);          // the rows below restore only themselves
            if (restore != null) restore.setTitle(TrashText.restoreAll(ModKit.context()));
        } catch (Throwable t) { TrashHooks.hookError(t); }
    }

    // ---- adding the items ----

    /** Adds the items to a native menu (parts: only "Restore"). {@code selection}: close the selection mode after the action. */
    public static void add(Menu menu, Target target, boolean selection) {
        removeItems(menu);
        if (target == null) return;
        Context context = ModKit.context();
        menu.add(Menu.NONE, RESTORE, Menu.NONE, TrashText.restore(context))
                .setOnMenuItemClickListener(item -> { act(target, true, selection); return true; })
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
        if (target.parts) return;
        menu.add(Menu.NONE, DELETE, Menu.NONE, TrashText.deletePermanently(context))
                .setOnMenuItemClickListener(item -> { act(target, false, selection); return true; })
                .setShowAsAction(MenuItem.SHOW_AS_ACTION_NEVER);
    }

    /** Adds the rows to a list-form menu (parts: only "Restore"). */
    public static List<?> addRows(List<?> original, Target target, RowFactory factory) {
        if (target == null || original == null) return original;
        Context context = ModKit.context();
        List<Object> out = new ArrayList<>(original);
        Object restore = factory.row(TrashText.restore(context), () -> act(target, true, false));
        TrashHooks.ownRow(restore);
        out.add(restore);
        if (target.parts) return out;
        Object delete = factory.row(TrashText.deletePermanently(context), () -> act(target, false, false));
        TrashHooks.ownRow(delete);
        out.add(delete);
        return out;
    }

    private static void act(Target target, boolean restore, boolean selection) {
        try {
            Activity host = ForegroundActivity.current();
            if (host == null) return;
            Context app = host.getApplicationContext();
            TrashActions.read(() -> {
                String[] resolved;
                try { resolved = target.resolve(); }
                catch (Throwable t) { TrashHooks.hookError(t); resolved = null; }
                String[] op = resolved;
                TrashActions.main(() -> {
                    try {
                        if (op == null || op.length < (target.parts ? 3 : 2)) {
                            Toast.makeText(app, TrashText.empty(app), Toast.LENGTH_SHORT).show();
                            return;
                        }
                        File root = new File(op[0]);
                        List<String> ids = new ArrayList<>();
                        Collections.addAll(ids, op);
                        ids.remove(0);                          // op[0] is the volume root
                        if (selection) closeSelection(host);
                        if (target.parts) {
                            String folder = ids.remove(0);
                            TrashActions.restoreParts(app, root, folder, ids, text -> toast(app, text));
                        } else if (restore) {
                            TrashActions.restore(app, root, ids, text -> toast(app, text));
                        } else {
                            confirmDelete(host, root, ids);
                        }
                    } catch (Throwable t) { TrashHooks.hookError(t); }
                });
            });
        } catch (Throwable t) { TrashHooks.hookError(t); }
    }

    private static void confirmDelete(Activity host, File root, List<String> ids) {
        Context app = host.getApplicationContext();
        boolean ja = TrashText.ja(host);
        toast(app, ja ? "ファイルを数えています…" : "Counting files…");
        TrashActions.plan(app, root, ids, planned -> {
            try {
                if (host.isFinishing() || host.isDestroyed()) return;
                TrashStore.DeletePlan plan = planned.plan;
                if (plan.refused != null) {
                    toast(app, (ja ? "完全に削除できません: " : "Cannot delete permanently: ") + plan.refused);
                    return;
                }
                AlertDialog dialog = new AlertDialog.Builder(host)
                        .setTitle(ja ? "完全に削除しますか？" : "Delete permanently?")
                        .setMessage(message(ja, planned))
                        .setNegativeButton(ja ? "キャンセル" : "Cancel", null)
                        .setPositiveButton(TrashText.deletePermanently(host), (d, which) -> {
                            try { TrashActions.delete(app, root, plan, text -> toast(app, text)); }
                            catch (Throwable t) { TrashHooks.hookError(t); }
                        })
                        .create();
                dialog.show();
                Button delete = dialog.getButton(DialogInterface.BUTTON_POSITIVE);
                if (delete != null) {
                    delete.setEnabled(false);
                    MAIN.postDelayed(() -> { if (dialog.isShowing()) delete.setEnabled(true); }, CONFIRM_DELAY_MS);
                }
            } catch (Throwable t) { TrashHooks.hookError(t); }
        });
    }

    /** Original paths, counts and size, the first names, links and other mounts (DESIGN 10.6 stage 2). */
    static String message(boolean ja, TrashActions.Planned planned) {
        StringBuilder text = new StringBuilder();
        int shown = 0;
        for (TrashStore.Entry entry : planned.entries) {
            if (shown++ == 5) { text.append("…\n"); break; }
            text.append(entry.originalPath != null ? entry.originalPath : entry.opDir).append('\n');
        }
        TrashStore.DeletePlan plan = planned.plan;
        text.append('\n').append(ja ? "フォルダ " + planned.entries.size() + " 件、ファイル " + plan.files + " 件、"
                : planned.entries.size() + " folder(s), " + plan.files + " file(s), ")
                .append(String.format(Locale.ROOT, "%.1f MB", plan.bytes / 1048576.0));
        if (plan.links > 0) text.append(ja ? "、リンク " + plan.links + " 件（リンク先は消しません）"
                : ", " + plan.links + " link(s) (their targets stay)");
        if (!plan.topNames.isEmpty()) {
            text.append("\n\n").append(String.join(", ", plan.topNames));
            if (plan.topNames.size() == 20) text.append(ja ? " ほか" : " and more");
        }
        text.append("\n\n").append(ja ? "元に戻すことはできません。" : "This cannot be undone.");
        return text.toString();
    }

    private static void toast(Context app, String text) {
        try { Toast.makeText(app, text, Toast.LENGTH_LONG).show(); }
        catch (Throwable t) { TrashHooks.hookError(t); }
    }

    /** Presses the selection mode's own close button, as "Send to" does, so the app clears its selection. */
    private static void closeSelection(Activity host) {
        try {
            int id = host.getResources().getIdentifier("action_mode_close_button", "id", host.getPackageName());
            View close = id == 0 ? null : host.getWindow().getDecorView().findViewById(id);
            if (close != null && close.isShown()) close.performClick();
        } catch (Throwable t) { TrashHooks.hookError(t); }
    }
}

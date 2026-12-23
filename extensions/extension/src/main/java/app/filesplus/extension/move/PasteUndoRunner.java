package app.filesplus.extension.move;

import android.content.Context;
import android.os.Handler;
import android.os.Looper;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.foldertabs.FolderTrash;
import app.filesplus.extension.foldertabs.TabMove;
import app.filesplus.extension.ops.Fs;
import app.filesplus.extension.ops.PasteUndo;
import app.filesplus.extension.ops.RoutedFs;
import app.filesplus.extension.smb.SmbPlaces;
import app.filesplus.extension.smb.SmbRoots;
import app.filesplus.extension.trash.TrashActions;

import java.io.File;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.function.Consumer;

/**
 * Undoes the last paste or send (DESIGN 5.14) with the existing paths only: a journaled move back for a
 * same-volume cut, the trash restore for a cross-volume cut's source, and the FilesPlus trash for copies.
 */
public final class PasteUndoRunner {
    private static final String AREA = "undo";
    private static final Fs FS = OperationJournal.FS;

    private PasteUndoRunner() {}

    /** True when {@code token} names the paste that can still be undone. */
    public static boolean available(String token) {
        return token != null && PasteUndo.current(token);
    }

    /** Undoes the paste {@code token} once. {@code done} gets the toast text on the main thread. */
    public static void undo(Context app, String token, Consumer<String> done) {
        boolean ja = japanese(app);
        if (!available(token) || MoveQueue.pasting()) {
            main(done, ja ? "もう元に戻せません" : "Can no longer undo");
            return;
        }
        TabMove.fileExecutor().execute(() -> {
            String text;
            try {
                text = run(app, token, ja);
            } catch (Throwable t) {
                DiagLog.e(AREA, "Undo failed", t);
                text = ja ? "元に戻せませんでした" : "Could not undo";
            }
            main(done, text);
        });
    }

    private static String run(Context app, String token, boolean ja) {
        if (MoveQueue.pasting()) return ja ? "もう元に戻せません" : "Can no longer undo";
        PasteUndo.Record record = PasteUndo.take(token);
        if (record == null) return ja ? "もう元に戻せません" : "Can no longer undo";
        PasteUndo.Plan plan = PasteUndo.plan(FS, record);
        int undone = 0;
        int renamed = 0;
        int failed = plan.changed;
        int left = 0;
        try {
            if (RoutedFs.isRemote(record.destination)) SmbPlaces.retry(record.destination);
        } catch (java.io.IOException e) {
            DiagLog.e(AREA, "Cannot ask the server again", e);
        }
        for (PasteUndo.Entry entry : plan.ready) {
            try {
                switch (entry.kind) {
                    case RENAME: {
                        File original = new File(entry.source);
                        File parent = original.getParentFile();
                        TabMove.Result result = TabMove.move(app, Collections.singletonList(entry.target), parent);
                        if (result.moved != 1) throw new IllegalStateException("Move back failed: " + entry.target);
                        // The move keeps the item's current name, which is "name (1)" when the paste had to rename it.
                        String arrived = PasteUndo.arrived(FS, parent.getPath(), new File(entry.target).getName(),
                                entry.targetStat);
                        String now = arrived;
                        if (arrived != null && !arrived.equals(original.getPath())) {
                            List<String> children = entry.targetStat.type == Fs.Type.DIRECTORY
                                    ? FolderTrash.mediaPathsOf(app, new File(arrived)) : new ArrayList<>();
                            now = PasteUndo.restoreName(FS, arrived, original.getPath());
                            if (!now.equals(arrived)) {
                                FolderTrash.scanRenamed(app, new File(arrived), new File(now), children);
                            }
                        }
                        if (now == null || !now.equals(original.getPath())) renamed++;
                        break;
                    }
                    case COPY_MOVE: {
                        TrashActions.Restored restored = TrashActions.restoreNow(app, new File(entry.sourceVolume),
                                Collections.singletonList(entry.trashOpId));
                        // The copy goes only when its source is back: never leave neither of them in place.
                        if (restored.restored.size() != 1) {
                            throw new IllegalStateException("Source not restored: " + entry.trashOpId);
                        }
                        renamed += restored.renamed;
                        if (!entry.remote()) FolderTrash.trashForUndo(app, new File(entry.target), entry.targetStat);
                        else if (!removeCopies(entry)) left++;
                        break;
                    }
                    case COPY:
                        if (entry.remote()) {
                            // The copy may be the last one by now: then it stays.
                            if (!PasteUndo.sourceKept(FS, entry)) throw new IllegalStateException("Source changed or gone");
                            if (!removeCopies(entry)) throw new IllegalStateException("Copy left on the server");
                            break;
                        }
                        FolderTrash.trashForUndo(app, new File(entry.target), entry.targetStat);
                        break;
                }
                undone++;
                DiagLog.i(AREA, "Undid " + entry.kind + " " + entry.source + " <- " + entry.target);
            } catch (Throwable t) {
                failed++;
                DiagLog.e(AREA, "Cannot undo " + entry.kind + " " + entry.target, t);
            }
        }
        Destination destination = Destination.parse(record.destination);
        if (destination != null) SmbRoots.contentChanged(destination.server());
        return text(ja, undone, renamed, failed, left);
    }

    private static boolean removeCopies(PasteUndo.Entry entry) {
        return PasteUndo.removeCopies(FS, entry, (message, error) -> DiagLog.e(AREA, message, error));
    }

    /** {@code left}: items whose source is back while something of their copy stays on the server. */
    static String text(boolean ja, int undone, int renamed, int failed, int left) {
        StringBuilder sb = new StringBuilder();
        if (undone > 0) {
            sb.append(ja ? undone + " 件を元に戻しました" : "Undid " + undone + (undone == 1 ? " item" : " items"));
            if (renamed > 0) sb.append(ja ? "（" + renamed + " 件は名前を変えました）" : " (" + renamed + " renamed)");
        }
        if (left > 0) {
            sb.append(ja ? "。SMB 側のコピー " + left + " 件は残しました（あとから変わったか、つながりません）"
                    : ". " + left + (left == 1 ? " copy" : " copies") + " left on the server (changed since, or not reachable)");
        }
        if (failed > 0) {
            if (sb.length() > 0) sb.append(ja ? "。" : ". ");
            sb.append(ja ? failed + " 件は元に戻せませんでした" : failed + (failed == 1 ? " item" : " items")
                    + " could not be undone");
        }
        if (sb.length() == 0) sb.append(ja ? "元に戻すものがありませんでした" : "Nothing to undo");
        return sb.toString();
    }

    private static boolean japanese(Context context) {
        return "ja".equals(context.getResources().getConfiguration().getLocales().get(0).getLanguage());
    }

    private static void main(Consumer<String> done, String text) {
        new Handler(Looper.getMainLooper()).post(() -> {
            try {
                done.accept(text);
            } catch (Throwable t) {
                DiagLog.e(AREA, "Undo callback failed", t);
            }
        });
    }
}

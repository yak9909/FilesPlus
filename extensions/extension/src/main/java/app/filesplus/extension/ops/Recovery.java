package app.filesplus.extension.ops;

import java.io.IOException;
import java.nio.file.FileAlreadyExistsException;
import java.util.List;
import java.util.Set;

/** Reconciles interrupted operations on the file executor without re-running a paste. */
public final class Recovery {
    static final long PLACEHOLDER_SLACK_MS = 2_000;

    public interface Access {
        boolean mounted(String volume) throws IOException;
        void checkPaths(Journal.Item item) throws IOException;
        void scan(Journal.Item item);
        void log(String message, Throwable error);
        /** Jobs left alone in this run, without a record. */
        default boolean skip(Journal.Job job) { return false; }
        /** Why the volume can never be reached again (its saved connection was deleted), or null. */
        default String gone(String volume) { return null; }
    }

    private final Fs fs;
    private final Journal journal;
    private final Access access;

    public Recovery(Fs fs, Journal journal, Access access) {
        this.fs = fs;
        this.journal = journal;
        this.access = access;
    }

    public List<Journal.Job> run(boolean manual) throws IOException {
        List<Journal.Job> jobs = journal.read();
        for (Journal.Job job : jobs) {
            if (journal.active(job) || access.skip(job)) continue;
            for (Journal.Item item : job.items) {
                if (item.phase.terminal() || (!manual && item.attempts >= 3)) continue;
                try {
                    if (item.refused != null) {
                        fail(item, item.refused);
                        continue;
                    }
                    String gone = access.gone(job.volume);
                    if (gone != null && access.mounted(item.sourceVolume)) {
                        // Nothing on the server can be checked any more: end it, leaving the device as it is.
                        if (item.pathKind == Journal.PathKind.COPY_MOVE) {
                            JournalTrash.clearReservation(fs, item);
                            JournalTrash.clearTemporaryManifest(fs, item);
                        }
                        fail(item, gone);
                        continue;
                    }
                    if (!access.mounted(job.volume) || !access.mounted(item.sourceVolume)) {
                        item.result("PENDING_VOLUME", null);
                        continue;
                    }
                    access.checkPaths(item);
                    recover(item);
                } catch (Journal.WriteFailure e) {
                    access.log("Cannot write recovery record for " + item.source, e);
                    throw e;
                } catch (IOException | RuntimeException e) {
                    access.log("Cannot recover " + item.source, e);
                    if (!access.mounted(job.volume) || !access.mounted(item.sourceVolume)) {
                        item.result("PENDING_VOLUME", null);
                    } else {
                        item.failedAttempt(e.toString(), manual);
                    }
                }
            }
            job.finish();
        }
        // Reload to include durable writes and to retain all day files with unfinished items.
        jobs = journal.read();
        journal.retain(jobs);
        return journal.read();
    }

    private void recover(Journal.Item item) throws IOException {
        if (item.pathKind == Journal.PathKind.RENAME) {
            recoverRename(item);
            return;
        }
        switch (item.phase) {
            case PLANNED:
            case COPIED:
                rollback(item);
                return;
            case RESERVING:
                if (exclusive(item)) {
                    if (fs.lstat(item.temporary()) != null) {
                        // Not published: whatever has the final name belongs to someone else.
                        item.abandonReservation();
                        break;
                    }
                    if (!content(item, item.target())) {
                        fail(item, "PUBLICATION_LOST");
                        return;
                    }
                    item.committed();
                    break;
                }
                if (!clearReservation(item)) {
                    removeTemporary(item);
                    fail(item, "RESERVATION_CHANGED");
                    return;
                }
                item.abandonReservation();
                break;
            case RESERVED:
                // The effect may have completed before the COMMITTED line reached disk.
                if (fs.lstat(item.temporary()) == null && !matchesReservation(item)
                        && isVerifiedEntry(item, item.target()) && content(item, item.target())) {
                    fs.syncDirectory(item.job.destination);
                    item.committed();
                }
                break;
            default:
                break;
        }
        if (item.phase == Journal.Phase.VERIFIED || item.phase == Journal.Phase.RESERVED) {
            if (!isVerifiedEntry(item, item.temporary()) || !content(item, item.temporary())) {
                if (!clearReservation(item)) {
                    removeTemporary(item);
                    fail(item, "RESERVATION_CHANGED");
                } else {
                    rollback(item);
                }
                return;
            }
            if (item.phase == Journal.Phase.RESERVED && !matchesReservation(item)) {
                // Leave someone else's entry in place and reserve a fresh candidate.
                item.abandonReservation();
            }
            publishCopy(item);
        }
        if (item.phase == Journal.Phase.COMMITTED && item.pathKind == Journal.PathKind.COPY_MOVE) {
            if (!content(item, item.target())) {
                JournalTrash.clearReservation(fs, item);
                fail(item, "DESTINATION_CHANGED");
                return;
            }
            if (fs.lstat(item.source) == null) {
                if (!content(item, JournalTrash.path(fs, item))) {
                    fail(item, "SOURCE_OR_TRASH_MISSING");
                    return;
                }
            } else {
                if (!sourceMatches(item, item.source)) {
                    JournalTrash.clearReservation(fs, item);
                    fail(item, "SOURCE_CHANGED");
                    return;
                }
                JournalTrash.move(fs, item, () -> {
                    if (!sourceMatches(item, item.source) || !content(item, item.target())) {
                        throw new Fs.SourceChanged(item.source);
                    }
                });
            }
            item.sourceTrashed();
        }
        complete(item);
    }

    private void recoverRename(Journal.Item item) throws IOException {
        if (item.phase == Journal.Phase.RENAMED) {
            complete(item);
            return;
        }
        Fs.Stat source = fs.lstat(item.source);
        Fs.Stat target = item.target() == null ? null : fs.lstat(item.target());
        if (source == null && item.phase == Journal.Phase.RESERVED && target != null
                && sourceMatches(item, item.target())) {
            fs.syncDirectory(item.job.destination);
            item.renamed();
            complete(item);
        } else if (source != null && sourceMatches(item, item.source) && clearReservation(item)) {
            rollback(item);
        } else {
            fail(item, "RENAME_PATHS_CHANGED");
        }
    }

    private boolean sourceMatches(Journal.Item item, String path) throws IOException {
        return JournalTree.sameSource(fs, path, item.tree(), !item.sourceRemovable,
                item.pathKind != Journal.PathKind.RENAME);
    }

    private boolean isVerifiedEntry(Journal.Item item, String path) throws IOException {
        return path != null && item.verifiedIdentity != null
                && JournalTree.matches(item.verifiedIdentity, fs.lstat(path), !item.job.removable);
    }

    private boolean content(Journal.Item item, String path) throws IOException {
        return path != null && JournalTree.sameContent(fs, path, item.tree(), item.hashes());
    }

    private void complete(Journal.Item item) {
        access.scan(item);
        item.result("COMPLETED", null);
        item.done();
    }

    private void rollback(Journal.Item item) throws IOException {
        removeTemporary(item);
        item.result("ROLLED_BACK", null);
        item.rolledBack();
    }

    private void fail(Journal.Item item, String detail) {
        item.result("FAILED", detail);
        item.fail(detail);
    }

    private void removeTemporary(Journal.Item item) throws IOException {
        if (item.pathKind == Journal.PathKind.RENAME) return;
        Fs.Stat parent = fs.lstat(item.job.destination);
        if (parent == null) return;
        if (parent.type != Fs.Type.DIRECTORY || (item.job.parent != null && !item.job.removable
                && !item.job.parent.sameFile(parent))) throw new Fs.SourceChanged(item.job.destination);
        Fs.Stat identity = fs.lstat(item.temporary());
        if (item.tempIdentity != null && identity != null && !item.job.removable
                && !item.tempIdentity.sameFile(identity)) throw new Fs.SourceChanged(item.temporary());
        TemporaryMoveCleanup.clean(fs, item.job.destination, parent, item.temporary(), item.folder,
                message -> access.log(message, null));
        fs.syncDirectory(item.job.destination);
    }

    private boolean exclusive(Journal.Item item) { return fs.exclusiveRename(item.job.destination); }

    private boolean clearReservation(Journal.Item item) throws IOException {
        // No placeholder is ever made there, so there is nothing of ours to clear.
        if (exclusive(item)) return true;
        if (item.target() == null) return true;
        Fs.Stat parent = fs.lstat(item.job.destination);
        if (parent == null) return true;
        checkParent(item, parent);
        try (Fs.Directory directory = fs.openDirectory(item.job.destination, parent)) {
            String path = fs.child(directory.path(), item.targetName);
            Fs.Stat current = fs.lstat(path);
            if (current == null) return true;
            if (!matchesPlaceholder(fs, path, current, item.reservation, item.reservedAt,
                    item.job.removable, item.folder) || current.device != parent.device) return false;
            if (item.folder) fs.rmdir(path);
            else fs.unlink(path);
        }
        fs.syncDirectory(item.job.destination);
        return true;
    }

    private boolean matchesReservation(Journal.Item item) throws IOException {
        if (item.target() == null) return false;
        Fs.Stat stat = fs.lstat(item.target());
        return matchesPlaceholder(fs, item.target(), stat, item.reservation, item.reservedAt,
                item.job.removable, item.folder);
    }

    static boolean matchesPlaceholder(Fs fs, String path, Fs.Stat stat, Fs.Stat reservation, long at,
                                      boolean removable, boolean folder) throws IOException {
        if (stat == null) return false;
        if (reservation != null) {
            if (!JournalTree.matches(reservation, stat, !removable)) return false;
        } else if (at == 0 || stat.mtime.toMillis() < at - PLACEHOLDER_SLACK_MS) {
            // Kernel timestamps can trail System.currentTimeMillis(), on every volume.
            return false;
        }
        return empty(fs, path, stat, folder);
    }

    static boolean empty(Fs fs, String path, Fs.Stat stat, boolean folder) throws IOException {
        if (folder) {
            if (stat.type != Fs.Type.DIRECTORY) return false;
            try (Fs.Directory directory = fs.openDirectory(path, stat)) {
                return fs.list(directory.path(), 1).isEmpty() && stat.unchanged(fs.lstat(path));
            }
        }
        return stat.type == Fs.Type.FILE && stat.size == 0 && stat.unchanged(fs.lstat(path));
    }

    static Fs.Stat createReservation(Fs fs, String path, boolean folder) throws IOException {
        if (folder) return fs.mkdir(path);
        try (Fs.Writer empty = fs.createExclusive(path)) {
            return empty.stat();
        }
    }

    private void publishCopy(Journal.Item item) throws IOException {
        Fs.Stat parent = fs.lstat(item.job.destination);
        checkParent(item, parent);
        try (Fs.Directory directory = fs.openDirectory(item.job.destination, parent)) {
            String folder = directory.path();
            if (!isVerifiedEntry(item, fs.child(folder, item.tempName))) throw new Fs.SourceChanged(item.temporary());
            if (item.phase == Journal.Phase.RESERVED) {
                String target = fs.child(folder, item.targetName);
                Fs.Stat current = fs.lstat(target);
                if (!matchesPlaceholder(fs, target, current, item.reservation, item.reservedAt,
                        item.job.removable, item.folder)) throw new Fs.SourceChanged(target);
                fs.rename(fs.child(folder, item.tempName), target);
            } else {
                reserveAndRename(fs, item, fs.child(folder, item.tempName), folder);
            }
        }
        fs.syncDirectory(item.job.destination);
        item.committed();
    }

    public static String rename(Fs fs, Journal.Item item) throws IOException {
        item.checkSource();
        Fs.Stat parent = fs.lstat(item.job.destination);
        checkParent(item, parent);
        try (Fs.Directory destination = fs.openDirectory(item.job.destination, parent)) {
            reserveAndRename(fs, item, item.source, destination.path());
        }
        fs.syncDirectory(item.job.destination);
        fs.syncDirectory(new java.io.File(item.source).getParent());
        item.renamed();
        return item.target();
    }

    private static void checkParent(Journal.Item item, Fs.Stat stat) throws IOException {
        if (stat == null || stat.type != Fs.Type.DIRECTORY || (item.job.parent != null
                && !item.job.removable && !item.job.parent.sameFile(stat))) {
            throw new Fs.SourceChanged(item.job.destination);
        }
    }

    private static void reserveAndRename(Fs fs, Journal.Item item, String from, String folder) throws IOException {
        if (fs.exclusiveRename(folder)) {
            publishExclusive(fs, item, from, folder);
            return;
        }
        Set<String> existing = VerifiedCopy.names(fs, folder);
        for (int n = 0; n < VerifiedCopy.MAX_NAME_ATTEMPTS; n++) {
            String name = VerifiedCopy.candidate(item.name, item.folder, n);
            VerifiedCopy.checkName(name, item.job.removable);
            if (existing.contains(name)) continue;
            String target = fs.child(folder, name);
            item.reserving(target);
            Fs.Stat reservation;
            try {
                reservation = createReservation(fs, target, item.folder);
            } catch (FileAlreadyExistsException e) {
                item.abandonReservation();
                continue;
            }
            item.reserved(reservation);
            if (VerifiedCopy.hasCaseClash(fs, folder, name) || !empty(fs, target, reservation, item.folder)) {
                release(fs, target, reservation, item.folder);
                item.abandonReservation();
                continue;
            }
            try {
                if (item.pathKind == Journal.PathKind.RENAME) {
                    item.checkSource();
                } else if (!JournalTree.matches(item.verifiedIdentity, fs.lstat(from), !item.job.removable)) {
                    throw new Fs.SourceChanged(from);
                }
                fs.rename(from, target);
            } catch (IOException e) {
                release(fs, target, reservation, item.folder);
                item.abandonReservation();
                throw e;
            }
            return;
        }
        throw new IOException("No free name in " + item.job.destination);
    }

    private static void publishExclusive(Fs fs, Journal.Item item, String from, String folder) throws IOException {
        Set<String> existing = VerifiedCopy.names(fs, folder);
        for (int n = 0; n < VerifiedCopy.MAX_NAME_ATTEMPTS; n++) {
            String name = VerifiedCopy.candidate(item.name, item.folder, n);
            VerifiedCopy.checkName(name, item.job.removable);
            if (existing.contains(name)) continue;
            // The caller compared the entry with the record; its identity may be new since the paste.
            Fs.Stat staged = fs.lstat(from);
            if (staged == null) throw new Fs.SourceChanged(from);
            item.reserving(fs.child(folder, name));
            try {
                VerifiedCopy.renameExclusive(fs, from, fs.child(folder, name), staged);
                return;
            } catch (FileAlreadyExistsException e) {
                item.abandonReservation();
            } catch (Fs.Uncertain e) {
                throw e;
            } catch (IOException e) {
                item.abandonReservation();
                throw e;
            }
        }
        throw new IOException("No free name in " + item.job.destination);
    }

    static void release(Fs fs, String path, Fs.Stat reservation, boolean folder) throws IOException {
        if (!empty(fs, path, reservation, folder)) return;
        if (folder) fs.rmdir(path);
        else fs.unlink(path);
    }
}

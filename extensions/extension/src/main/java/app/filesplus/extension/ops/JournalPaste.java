package app.filesplus.extension.ops;

import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/**
 * The file steps of one journaled paste item, shared by the paste engine (TabMove) and its crash-injection test.
 * No Android types: the host supplies the platform checks.
 */
public final class JournalPaste {
    private JournalPaste() {}

    public interface Host {
        /** Platform checks before a verified copy starts (writable destination, storage permission). */
        void beforeCopy(Journal.Item item) throws IOException;
        /** Re-checks the source's parent right before the source goes to the trash. */
        void checkSourceParent(Journal.Item item) throws IOException;
        /** Whether both volumes of the item are mounted. */
        boolean mounted(Journal.Item item);
        void log(String message, Throwable error);
    }

    /** A copy that ended with a reason instead of an exception. */
    public static final class Failure extends IOException {
        public final VerifiedCopy.Reason reason;

        public Failure(VerifiedCopy.Reason reason) {
            super(reason.name());
            this.reason = reason;
        }
    }

    /** What one item did. Filled while it runs, so a failure still reports the bytes copied so far. */
    public static final class Outcome {
        public String target;
        public final List<String> children = new ArrayList<>();
        public long bytes;
        public boolean copied;
        public boolean sourceKept;
        public IOException trashError;
    }

    /**
     * Runs the item: a same-volume rename (falling back to a verified copy on EXDEV) or a verified copy, and for a
     * cross-volume cut the move of the source to the trash. Throws when the item failed; the caller then records it
     * with {@link #fail}.
     */
    public static void transfer(Fs fs, Journal.Item item, VerifiedCopy.Job job, VerifiedFolderMove.PasteBudget budget,
                                int fallbackLimit, Host host, Outcome outcome) throws IOException {
        transfer(fs, item, job, budget, fallbackLimit, host, outcome, () -> false);
    }

    /** Same, stopping between 1 MiB blocks when {@code cancellation} says so (the item then fails as CANCELLED). */
    public static void transfer(Fs fs, Journal.Item item, VerifiedCopy.Job job, VerifiedFolderMove.PasteBudget budget,
                                int fallbackLimit, Host host, Outcome outcome, VerifiedCopy.Cancellation cancellation)
            throws IOException {
        if (item.refused != null) throw new Failure(VerifiedCopy.Reason.valueOf(item.refused));
        if (job.stopped()) throw new Failure(VerifiedCopy.Reason.HASH_MISMATCH);
        if (item.pathKind == Journal.PathKind.RENAME) {
            try {
                outcome.target = Recovery.rename(fs, item);
                return;
            } catch (Fs.CrossDevice e) {
                item.copyFallback(fs.lstat(item.source), fallbackLimit);
            }
        }
        copy(fs, item, job, budget, host, outcome, cancellation);
    }

    private static void copy(Fs fs, Journal.Item item, VerifiedCopy.Job job, VerifiedFolderMove.PasteBudget budget,
                             Host host, Outcome outcome, VerifiedCopy.Cancellation cancellation) throws IOException {
        boolean copyOnly = item.pathKind == Journal.PathKind.COPY;
        host.beforeCopy(item);
        item.checkSource();
        VerifiedCopy.Observer observer = item.observer(host::log);
        String folder = item.job.destination;
        if (item.folder) {
            VerifiedFolderMove.Result copy = VerifiedFolderMove.copy(fs, item.source, fs, folder, item.name,
                    item.job.removable, job, cancellation, observer, budget);
            outcome.bytes = copy.bytes;
            if (copy.reason != null) throw new Failure(copy.reason);
            for (String relative : copy.children) outcome.children.add(fs.child(item.source, relative));
            outcome.target = copy.target;
        } else {
            long maxBytes = copyOnly && budget != null ? budget.availableFileBytes(item.source) : Long.MAX_VALUE;
            VerifiedCopy.Result copy = VerifiedCopy.copy(fs, item.source, fs, folder, item.name, item.job.removable,
                    job, cancellation, observer, maxBytes);
            outcome.bytes = copy.bytes;
            if (!copy.succeeded()) throw new Failure(copy.reason);
            if (copyOnly && budget != null) budget.recordCopiedFile(item.source, copy.bytes);
            outcome.target = copy.target;
        }
        outcome.copied = true;
        if (copyOnly) return;
        try {
            JournalTrash.move(fs, item, () -> {
                host.checkSourceParent(item);
                item.checkDestination();
                item.checkSource();
            });
            item.sourceTrashed();
        } catch (IOException e) {
            outcome.trashError = e;
            if (fs.lstat(item.source) != null) {
                // The user is told the source was kept, so recovery must never trash it later.
                item.keepSource();
                outcome.sourceKept = true;
            } else {
                fail(item, VerifiedCopy.reason(e).name() + ": " + e.getMessage(), host.mounted(item));
            }
        }
    }

    /** Records a failed item: final when nothing is left to clean, otherwise left for recovery. */
    public static void fail(Journal.Item item, String detail, boolean mounted) {
        if (item.refused != null || mounted) item.failIfClean(detail);
        else item.noteFailure(detail);
    }

    /** Whether the item still needs {@link Journal.Item#done()} after its media scan. */
    public static boolean needsDone(Journal.Item item) {
        return !item.phase.terminal()
                && (item.pathKind == Journal.PathKind.COPY || item.phase != Journal.Phase.COMMITTED);
    }
}

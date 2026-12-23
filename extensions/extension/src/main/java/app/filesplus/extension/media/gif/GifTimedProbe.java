package app.filesplus.extension.media.gif;

import java.util.concurrent.Callable;
import java.util.concurrent.Executor;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Runs one probe at a time on another thread and waits a bounded time for it (G4: an SMB read can block for its
 * 30 s timeout, which would freeze the preview). While a probe is still running, later ones are not queued behind
 * it: they answer "no answer" at once. Android-free.
 */
final class GifTimedProbe {
    private final Executor runner;
    private final AtomicBoolean busy = new AtomicBoolean();

    GifTimedProbe(Executor runner) {
        this.runner = runner;
    }

    /**
     * @return the task's result; {@code null} when it did not finish within {@code timeoutMs} or another task is
     *     still running (this one is then not started); {@link Boolean#FALSE} when it threw
     */
    Boolean run(Callable<Boolean> task, long timeoutMs) {
        if (!busy.compareAndSet(false, true)) return null;
        FutureTask<Boolean> future = new FutureTask<>(() -> {
            try {
                return task.call();
            } finally {
                busy.set(false);
            }
        });
        try {
            runner.execute(future);
        } catch (Throwable t) {
            busy.set(false);
            return Boolean.FALSE;
        }
        try {
            return Boolean.TRUE.equals(future.get(timeoutMs, TimeUnit.MILLISECONDS));
        } catch (TimeoutException late) {
            return null; // Left running: the task closes what it opened when its read finally returns.
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            return null;
        } catch (Throwable failed) {
            return Boolean.FALSE;
        }
    }
}

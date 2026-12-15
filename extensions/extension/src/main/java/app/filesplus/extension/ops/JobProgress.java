package app.filesplus.extension.ops;

import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Progress and the cancel flag of one running job, shared between the file thread, the notification and its cancel
 * button (DESIGN §10.8). Thread-safe. Plain Java.
 */
public final class JobProgress implements VerifiedCopy.Cancellation {
    private final int totalItems;
    private final long totalBytes;
    private final AtomicInteger doneItems = new AtomicInteger();
    private final AtomicLong doneBytes = new AtomicLong();
    private final AtomicBoolean cancelled = new AtomicBoolean();

    public JobProgress(int totalItems, long totalBytes) {
        this.totalItems = Math.max(0, totalItems);
        this.totalBytes = Math.max(0, totalBytes);
    }

    public void itemDone() { doneItems.incrementAndGet(); }

    public void addBytes(long n) { if (n > 0) doneBytes.addAndGet(n); }

    public void cancel() { cancelled.set(true); }

    @Override public boolean cancelled() { return cancelled.get(); }

    public int doneItems() { return doneItems.get(); }

    public int totalItems() { return totalItems; }

    public long doneBytes() { return doneBytes.get(); }

    public long totalBytes() { return totalBytes; }

    /** 0–100, by bytes when the total is known, else by items. */
    public int percent() {
        long done;
        long total;
        if (totalBytes > 0) {
            done = doneBytes.get();
            total = totalBytes;
        } else {
            done = doneItems.get();
            total = totalItems;
        }
        if (total <= 0) return 0;
        return (int) Math.min(100, done * 100 / total);
    }
}

package app.filesplus.extension.ops;

import java.util.Arrays;
import java.util.Objects;

/** Plain JVM checks for {@link JobGate} and {@link JobProgress}. Prints "Job core: ALL PASS (N checks)". */
public final class JobCoreTest {
    private static int checks;
    private static int failed;

    public static void main(String[] args) {
        JobGate gate = new JobGate();
        long t = 1_000_000;
        eq("first admit", gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y"), "/b", t), true);
        eq("same within 5 s", gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y"), "/b", t + 5_000), false);
        eq("order and case do not matter", gate.admit("paste-cut", Arrays.asList("/A/Y", "/a/x"), "/B", t + 6_000), false);
        eq("other destination", gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y"), "/c", t + 6_000), true);
        eq("other kind", gate.admit("paste-copy", Arrays.asList("/a/x", "/a/y"), "/b", t + 6_000), true);
        eq("one more source", gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y", "/a/z"), "/b", t + 6_000), true);
        eq("after the window", gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y"), "/b", t + JobGate.WINDOW_MS + 1), true);
        eq("window restarts after a new admit",
                gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y"), "/b", t + JobGate.WINDOW_MS + 2), false);
        gate.forget("paste-cut", Arrays.asList("/A/Y", "/a/x"), "/B");
        eq("forgotten job may run again at once",
                gate.admit("paste-cut", Arrays.asList("/a/x", "/a/y"), "/b", t + JobGate.WINDOW_MS + 3), true);
        gate.forget("paste-copy", Arrays.asList("/never"), "/b");
        eq("forgetting an unknown job changes nothing",
                gate.admit("paste-copy", Arrays.asList("/a/x", "/a/y"), "/b", t + 7_000), false);

        JobProgress items = new JobProgress(10, 0);
        items.itemDone();
        items.itemDone();
        items.itemDone();
        eq("percent by items", items.percent(), 30);
        eq("done items", items.doneItems(), 3);
        JobProgress bytes = new JobProgress(2, 200);
        bytes.addBytes(50);
        eq("percent by bytes", bytes.percent(), 25);
        bytes.addBytes(1000);
        eq("percent capped", bytes.percent(), 100);
        eq("done bytes", bytes.doneBytes(), 1050L);
        eq("not cancelled", bytes.cancelled(), false);
        bytes.cancel();
        eq("cancelled", bytes.cancelled(), true);
        eq("empty job", new JobProgress(0, 0).percent(), 0);

        long mb = 1024L * 1024;
        eq("50 items, 100 MB is small", JobSize.large(50, 100 * mb), false);
        eq("51 items is large", JobSize.large(51, 0), true);
        eq("100 MB + 1 is large", JobSize.large(1, 100 * mb + 1), true);
        eq("limits without the service", JobSize.maxEntries(false), 50);
        eq("bytes without the service", JobSize.maxBytes(false), 100 * mb);
        eq("limits with the service", JobSize.maxEntries(true), 100_000);
        eq("bytes with the service", JobSize.maxBytes(true), Long.MAX_VALUE);
        eq("enough space", JobSize.missingBytes(1024 * mb, 100 * mb), 0L);
        eq("exactly total + 64 MB", JobSize.missingBytes(164 * mb, 100 * mb), 0L);
        eq("one byte short", JobSize.missingBytes(164 * mb - 1, 100 * mb), 1L);
        eq("headroom alone", JobSize.missingBytes(0, 0), 64 * mb);
        eq("no overflow", JobSize.missingBytes(0, Long.MAX_VALUE) > 0, true);

        if (failed > 0) {
            System.out.println("Job core: FAILED " + failed + " of " + checks);
            System.exit(1);
        }
        System.out.println("Job core: ALL PASS (" + checks + " checks)");
    }

    private static void eq(String name, Object actual, Object expected) {
        checks++;
        if (!Objects.equals(actual, expected)) {
            failed++;
            System.out.println("FAIL " + name + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }
}

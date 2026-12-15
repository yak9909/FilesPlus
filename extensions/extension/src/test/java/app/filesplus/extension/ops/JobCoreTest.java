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

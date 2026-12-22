package app.filesplus.extension.smb;

/** Plain JVM test (run by build/vlc-test.sh). */
public final class SmbReadFailuresTest {
    private static int checks, failed;

    public static void main(String[] args) {
        check("nothing at first", !SmbReadFailures.pending("a"));
        SmbReadFailures.read("a", 0, 100);
        check("nothing after a good read", !SmbReadFailures.pending("a"));
        SmbReadFailures.failed("a", 1000);
        SmbReadFailures.failed("a", 5000);
        check("after a failed one", SmbReadFailures.pending("a") && !SmbReadFailures.pending("b"));
        SmbReadFailures.read("a", 900, 100);
        SmbReadFailures.read("a", 5000, 100);
        SmbReadFailures.read("b", 1000, 100);
        SmbReadFailures.read("a", 1000, 0);
        check("other reads, and an empty one, do not make it good", SmbReadFailures.pending("a"));
        SmbReadFailures.read("a", 1000, 1);
        check("reading that place does", !SmbReadFailures.pending("a"));
        SmbReadFailures.failed("a", 7);
        SmbReadFailures.forget("a");
        check("a new opening starts afresh", !SmbReadFailures.pending("a"));
        System.out.println(checks + " checks, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failed++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }
}

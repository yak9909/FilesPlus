package app.filesplus.extension.ops;

/** PASS / FAIL / SKIP / INFO lines of the safety test (DESIGN 10.13). */
public final class SafetyReport {
    private final StringBuilder lines = new StringBuilder();
    private final boolean japanese;
    public int passed;
    public int failed;
    public int skipped;

    public SafetyReport(boolean japanese) { this.japanese = japanese; }

    public String tr(String ja, String en) { return japanese ? ja : en; }

    /** {@code detail} is only shown for a failure. */
    public void check(String name, boolean ok, String detail) {
        if (ok) passed++;
        else failed++;
        line(ok ? "PASS" : "FAIL", name, ok ? null : detail);
    }

    public void skip(String name, String why) {
        skipped++;
        line("SKIP", name, why);
    }

    public void info(String name, String value) {
        lines.append("INFO ").append(name).append(": ").append(value).append('\n');
    }

    private void line(String kind, String name, String detail) {
        lines.append(kind).append(' ').append(name);
        if (detail != null) lines.append("  (").append(detail).append(')');
        lines.append('\n');
    }

    public String counts() { return "PASS " + passed + " / FAIL " + failed + " / SKIP " + skipped; }

    public String text() { return lines + counts(); }
}

package app.filesplus.extension.clip;

import java.util.Arrays;
import java.util.List;
import java.util.Objects;

/** Plain JVM checks for {@link SendLabels}. Prints "Send labels: ALL PASS (N checks)". */
public final class SendLabelsTest {
    private static int checks;
    private static int failed;

    public static void main(String[] args) {
        List<String> roots = Arrays.asList("/storage/emulated/0", "/storage/FE1F-1CED", "/storage/AB12-3456");

        eq("folder at a volume root (ja)", SendLabels.row("/storage/emulated/0/DCIM", roots, true),
                "DCIM（内部ストレージ）");
        eq("folder at a volume root (en)", SendLabels.row("/storage/emulated/0/DCIM", roots, false),
                "DCIM (Internal storage)");
        eq("nested folder (ja)", SendLabels.row("/storage/FE1F-1CED/Pictures/Trip", roots, true), "Trip（Pictures）");
        eq("nested folder (en)", SendLabels.row("/storage/FE1F-1CED/Pictures/Trip", roots, false), "Trip (Pictures)");
        eq("internal root itself (ja)", SendLabels.row("/storage/emulated/0", roots, true), "内部ストレージ");
        eq("internal root itself (en)", SendLabels.row("/storage/emulated/0", roots, false), "Internal storage");
        eq("first SD card root (ja)", SendLabels.row("/storage/FE1F-1CED", roots, true), "SD カード");
        eq("second SD card root (ja)", SendLabels.row("/storage/AB12-3456", roots, true), "SD カード 2");
        eq("second SD card root (en)", SendLabels.row("/storage/AB12-3456", roots, false), "SD card 2");
        eq("folder on the second SD card", SendLabels.row("/storage/AB12-3456/Music", roots, false),
                "Music (SD card 2)");
        eq("root compares without case", SendLabels.row("/Storage/Emulated/0/DCIM", roots, false),
                "DCIM (Internal storage)");
        eq("trailing slash", SendLabels.row("/storage/emulated/0/DCIM/", roots, false), "DCIM (Internal storage)");
        eq("outside every volume", SendLabels.row("/data/local/tmp/x", roots, true), "x（tmp）");
        eq("top level outside every volume", SendLabels.row("/x", roots, false), "/x");
        eq("no volumes known", SendLabels.row("/storage/emulated/0/DCIM", Arrays.asList(), false), "DCIM (0)");

        eq("menu ja", SendLabels.menu(true), "送る");
        eq("menu en", SendLabels.menu(false), "Send to…");
        eq("other ja", SendLabels.other(true), "ほかのフォルダを選ぶ…");
        eq("other en", SendLabels.other(false), "Choose another folder…");
        eq("title ja", SendLabels.title(true), "送り先");
        eq("title en", SendLabels.title(false), "Send to");

        if (failed > 0) {
            System.out.println("Send labels: FAILED " + failed + " of " + checks);
            System.exit(1);
        }
        System.out.println("Send labels: ALL PASS (" + checks + " checks)");
    }

    private static void eq(String name, Object actual, Object expected) {
        checks++;
        if (!Objects.equals(actual, expected)) {
            failed++;
            System.out.println("FAIL " + name + ": expected <" + expected + "> but was <" + actual + ">");
        }
    }
}

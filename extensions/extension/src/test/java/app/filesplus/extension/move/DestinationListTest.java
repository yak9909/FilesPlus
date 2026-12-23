package app.filesplus.extension.move;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Objects;

/** Plain JVM checks for {@link DestinationList}. Prints "Destination list: ALL PASS (N checks)". */
public final class DestinationListTest {
    private static int checks;
    private static int failed;

    public static void main(String[] args) {
        eq("push into empty", DestinationList.push(Collections.emptyList(), "/a"), list("/a"));
        eq("push moves a duplicate to the front, ignoring case",
                DestinationList.push(list("/a", "/b"), "/B"), list("/B", "/a"));
        List<String> full = new ArrayList<>();
        for (int i = 1; i <= 20; i++) full.add("/f" + i);
        List<String> pushed = DestinationList.push(full, "/new");
        eq("cap size", pushed.size(), DestinationList.MAX_STORED);
        eq("cap keeps newest first", pushed.get(0), "/new");
        eq("cap drops the oldest", pushed.contains("/f20"), false);
        eq("push leaves the input alone", full.size(), 20);
        eq("push ignores null", DestinationList.push(list("/a"), null), list("/a"));
        eq("push ignores a relative path", DestinationList.push(list("/a"), "h/s"), list("/a"));
        eq("push takes a server folder", DestinationList.push(list("/a", "smb://c/s/x"), "smb://c/s/x"), list("smb://c/s/x", "/a"));
        eq("server folders tell case apart", DestinationList.push(list("smb://c/s/x"), "smb://c/s/X"),
                list("smb://c/s/X", "smb://c/s/x"));
        eq("server folders keep a space at the end", DestinationList.decode("smb://c/s/x \nsmb://c/s/x"),
                list("smb://c/s/x ", "smb://c/s/x"));

        eq("decode skips blanks and other lines", DestinationList.decode("/a\n\nsmb://x/y\nftp://x\n/b\n"), list("/a", "smb://x/y", "/b"));
        eq("decode null", DestinationList.decode(null), list());
        eq("decode drops duplicates", DestinationList.decode("/a\n/A\n/b"), list("/a", "/b"));
        List<String> round = list("/x", "/y/z");
        eq("round trip", DestinationList.decode(DestinationList.encode(round)), round);
        eq("encode empty", DestinationList.encode(list()), "");

        eq("migrate uses the last folder", DestinationList.migrate(list(), "/last", "/old\n/older"), list("/last"));
        eq("migrate falls back to the old list", DestinationList.migrate(list(), null, "/old\n/older"), list("/old"));
        eq("migrate ignores an SMB first line", DestinationList.migrate(list(), null, "smb://h/s\n/x"), list());
        eq("migrate keeps an existing list", DestinationList.migrate(list("/a"), "/last", null), list("/a"));
        eq("migrate with nothing", DestinationList.migrate(list(), "", ""), list());

        eq("visible skips missing and caps",
                DestinationList.visible(list("/1", "/2", "/3", "/4", "/5", "/6", "/7", "/8"), p -> !p.equals("/2")),
                list("/1", "/3", "/4", "/5", "/6"));
        eq("visible on empty", DestinationList.visible(list(), p -> true), list());

        if (failed > 0) {
            System.out.println("Destination list: " + failed + " FAILED of " + checks);
            System.exit(1);
        }
        System.out.println("Destination list: ALL PASS (" + checks + " checks)");
    }

    private static List<String> list(String... values) { return Arrays.asList(values); }

    private static void eq(String name, Object actual, Object expected) {
        checks++;
        if (Objects.equals(actual, expected)) return;
        failed++;
        System.out.println("FAIL " + name + ": expected " + expected + ", got " + actual);
    }
}

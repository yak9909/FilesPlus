package app.filesplus.extension.media.gif;

import java.util.ArrayList;
import java.util.List;

/** Self-test for the short-GIF double-tap clamp, its overlay label and the GIF page registry. Run: java app.filesplus.extension.media.gif.GifSkipTest */
public final class GifSkipTest {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();
    private static final long MS = 1_000_000L;
    private static final long S = 1_000_000_000L;

    public static void main(String[] args) {
        clampSkip();
        clampLeavesOthers();
        labelOneShot();
        labelRounding();
        pageRegistry();
        if (failures.isEmpty()) {
            System.out.println("GIF skip: ALL PASS (" + checks + " checks)");
        } else {
            failures.forEach(f -> System.out.println("FAIL " + f));
            System.out.println("GIF skip: " + failures.size() + " FAILED of " + checks + " checks");
            System.exit(1);
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures.add(what);
    }

    private static void clampSkip() {
        GifSeek.takeLabelSeconds();
        // duration 2000, position 500: forward stops END_MARGIN before the end, rewind 1 ns after the start.
        long fwd = GifSeek.clamp(2000, 500, 10 * S, true);
        check("forward clamp -> 1480 ms, got " + fwd, fwd == (2000 - GifSeek.END_MARGIN_MS - 500) * MS);
        check("forward target is before the end", 500 * MS + fwd < 2000 * MS);
        long rew = GifSeek.clamp(2000, 500, 10 * S, false);
        check("rewind clamp -> 500 ms - 1 ns, got " + rew, rew == 500 * MS - 1);
        check("rewind target is after the start", 500 * MS - rew > 0);
        // Position re-read up to 10 ms later still passes the app's checks.
        check("forward after a 10 ms re-read stays before the end", 510 * MS + fwd < 2000 * MS);
    }

    private static void clampLeavesOthers() {
        check("skip shorter than the rest is unchanged", GifSeek.clamp(20_000, 500, 10 * S, true) == 10 * S);
        check("rewind shorter than the position is unchanged", GifSeek.clamp(20_000, 15_000, 10 * S, false) == 10 * S);
        check("duration unknown -> unchanged", GifSeek.clamp(0, 500, 10 * S, true) == 10 * S);
        check("forward at the end -> unchanged (app rejects)", GifSeek.clamp(2000, 1990, 10 * S, true) == 10 * S);
        check("rewind at 0 -> unchanged (app rejects)", GifSeek.clamp(2000, 0, 10 * S, false) == 10 * S);
        check("non-positive skip unchanged", GifSeek.clamp(2000, 500, 0, true) == 0);
        GifSeek.takeLabelSeconds();
        GifSeek.clamp(20_000, 500, 10 * S, true);
        check("unclamped skip leaves no label", GifSeek.takeLabelSeconds() == 0);
    }

    private static void labelOneShot() {
        GifSeek.takeLabelSeconds();
        GifSeek.clamp(2000, 500, 10 * S, true);
        check("clamped skip -> label 1 s", GifSeek.takeLabelSeconds() == 1);
        check("label is taken once", GifSeek.takeLabelSeconds() == 0);
        GifSeek.clamp(2000, 500, 10 * S, true);
        GifSeek.expireLabelForTest();
        check("stale label expires", GifSeek.takeLabelSeconds() == 0);
    }

    private static void labelRounding() {
        check("0.4 s -> 1", GifSeek.labelSeconds(400 * MS) == 1);
        check("1.499 s -> 1", GifSeek.labelSeconds(1499 * MS) == 1);
        check("1.5 s -> 2", GifSeek.labelSeconds(1500 * MS) == 2);
        check("2.6 s -> 3", GifSeek.labelSeconds(2600 * MS) == 3);
    }

    private static void pageRegistry() {
        Object page = new Object();
        GifSeek.registerPage(page, "content://media/external/file/42");
        check("registered URI is a GIF page", GifSeek.isGifUri("content://media/external/file/42"));
        check("other URI is not", !GifSeek.isGifUri("content://media/external/file/43"));
        check("null is not", !GifSeek.isGifUri(null));
        check("any object's toString is compared", GifSeek.isGifUri(new StringBuilder("content://media/external/file/42")));
        GifSeek.unregisterPageForTest(page);
        check("unregistered URI is not", !GifSeek.isGifUri("content://media/external/file/42"));
    }
}

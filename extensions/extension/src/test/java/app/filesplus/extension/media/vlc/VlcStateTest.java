package app.filesplus.extension.media.vlc;

import java.util.ArrayList;
import java.util.List;

/** Plain JVM test of the libVLC player's state and of the switching rule (run by build/vlc-test.sh). */
public final class VlcStateTest {
    private static int checks, failed;
    private static long now;

    public static void main(String[] args) {
        reportsPageStates();
        positionAdvancesWithSpeed();
        positionNeverPassesDuration();
        positionHoldsPendingSeek();
        staleSeekIsGivenUp();
        endedThenPlay();
        endedThenSeek();
        cutShort();
        failsOnce();
        readyOnce();
        switchRule();
        retryRule();
        System.out.println(checks + " checks, " + failed + " failed");
        if (failed > 0) System.exit(1);
    }

    private static final class Page implements VlcState.Host {
        final List<String> log = new ArrayList<>();
        @Override public void onReady(long durationMs, int width, int height) { log.add("ready " + durationMs + " " + width + "x" + height); }
        @Override public void onState(int state) { log.add("state " + state); }
        @Override public void onError(Throwable t) { log.add("error"); }
    }

    private static VlcState playing(Page page) {
        VlcState s = new VlcState(page, () -> now);
        s.begin(0, true, 1f);
        s.length(60_000);
        s.size(3840, 2160);
        s.playing();
        s.time(0);
        page.log.clear();
        return s;
    }

    private static void reportsPageStates() {
        Page page = new Page();
        VlcState s = new VlcState(page, () -> now);
        s.begin(5_000, true, 1f);
        check("before the first answer the start is the position", s.positionMs() == 5_000);
        s.length(60_000);
        s.size(3840, 2160);
        s.playing();
        s.buffering(40);
        s.buffering(100);
        s.wantPlay(false);
        s.paused();
        check("states " + page.log, page.log.toString().equals(
                "[ready 60000 3840x2160, state 2, state 3]"));
        page.log.clear();
        s.begin(0, false, 1f);
        s.paused();
        check("opened paused " + page.log, page.log.toString().equals("[state 3]"));
        page.log.clear();
        s.buffering(10);
        s.wantPlay(true);
        check("filling keeps the page's state " + page.log, page.log.isEmpty());
        s.buffering(100);
        check("until it is done " + page.log, page.log.toString().equals("[state 2]"));
    }

    private static void positionAdvancesWithSpeed() {
        VlcState s = playing(new Page());
        s.speed(2f);
        s.time(10_000);
        now += 300;
        check("position runs on between answers", s.positionMs() == 10_600);
        now += 60_000;
        check("but not far without an answer", s.positionMs() == 10_000 + 2 * VlcState.MAX_GUESS_MS);
        s.time(20_000);
        s.wantPlay(false);
        now += 300;
        check("a paused position stands still", s.positionMs() == 20_000);
    }

    private static void positionNeverPassesDuration() {
        VlcState s = playing(new Page());
        s.time(59_900);
        now += 500;
        check("position stops at the duration", s.positionMs() == 60_000);
    }

    private static void positionHoldsPendingSeek() {
        VlcState s = playing(new Page());
        s.time(1_000);
        s.seek(30_000);
        s.time(1_200);
        check("an answer from before the seek is ignored", s.positionMs() == 30_000);
        s.seek(40_000);
        s.time(30_010);
        check("the newest of several seeks counts", s.positionMs() == 40_000);
        s.time(39_900);
        check("then the player's own time", s.positionMs() == 39_900);
        s.seek(90_000);
        check("a seek past the end is shortened", s.positionMs() == 60_000);
    }

    private static void staleSeekIsGivenUp() {
        VlcState s = playing(new Page());
        s.seek(30_000);
        now += VlcState.SEEK_PATIENCE_MS + 1;
        s.time(25_000);
        check("a seek that landed elsewhere is given up after a while", s.positionMs() == 25_000);
    }

    private static void endedThenPlay() {
        Page page = new Page();
        VlcState s = playing(page);
        s.time(59_990);
        s.ended();
        check("ended is reported " + page.log, page.log.toString().equals("[state 4]"));
        check("the position is the end", s.positionMs() == 60_000);
        check("play needs a new opening", s.wantPlay(true));
        check("from the start", s.resumeMs() == 0);
    }

    private static void endedThenSeek() {
        VlcState s = playing(new Page());
        s.ended();
        check("a seek needs a new opening", s.seek(20_000));
        check("from the target", s.resumeMs() == 20_000);
        VlcState t = playing(new Page());
        check("a running player does not", !t.seek(20_000) && !t.wantPlay(true));
    }

    private static void failsOnce() {
        Page page = new Page();
        VlcState s = playing(page);
        s.failed(new Exception("a"));
        s.failed(new Exception("b"));
        s.playing();
        s.ended();
        check("one error and nothing after it " + page.log, page.log.toString().equals("[error]"));
    }

    private static void readyOnce() {
        Page page = new Page();
        VlcState s = new VlcState(page, () -> now);
        s.begin(0, true, 1f);
        s.size(100, 50);
        check("not ready without a length", !page.log.toString().contains("ready"));
        s.length(0);
        check("a length of 0 is unknown", !page.log.toString().contains("ready"));
        s.length(900);
        s.length(1000);
        s.size(100, 50);
        check("ready once " + page.log, page.log.toString().equals("[ready 900 100x50]"));
        page.log.clear();
        s.failed(new Exception("a"));
        s.begin(0, true, 1f);
        s.size(100, 50);
        check("ready again after an error " + page.log, page.log.toString().equals("[error, ready 1000 100x50]"));
        Page endless = new Page();
        VlcState t = new VlcState(endless, () -> now);
        t.begin(0, true, 1f);
        t.size(100, 50);
        t.playing();
        t.time(100);
        check("waits a moment for the length " + endless.log, endless.log.toString().equals("[state 2]"));
        t.time(700);
        t.time(900);
        check("then goes without " + endless.log, endless.log.toString().equals("[state 2, ready 0 100x50]"));
    }

    private static void cutShort() {
        Page page = new Page();
        VlcState s = playing(page);
        s.time(11_000);
        check("ending at 11 of 60 s is a cut", s.cutShort());
        s.failed(new Exception("cut"));
        check("the position stays where it was cut", s.positionMs() == 11_000 && page.log.toString().equals("[error]"));
        s = playing(new Page());
        s.time(57_000);
        check("ending near the end is not", !s.cutShort());
        s.seek(20_000);
        check("a seek that never landed is a cut", s.cutShort());
        s.seek(59_000);
        check("a seek to the end is not", !s.cutShort());
        s = new VlcState(new Page(), () -> now);
        s.begin(0, true, 1f);
        s.time(11_000);
        check("without a length nobody knows", !s.cutShort());
    }

    private static void retryRule() {
        check("the first cut", VlcSwitch.worthRetry(11_000, -1));
        check("cut at the same place again", !VlcSwitch.worthRetry(11_000, 11_000) && !VlcSwitch.worthRetry(12_500, 11_000));
        check("cut elsewhere", VlcSwitch.worthRetry(20_000, 11_000) && VlcSwitch.worthRetry(3_000, 11_000));
    }

    private static void switchRule() {
        String auto = VlcSwitch.AUTO, vlc = VlcSwitch.VLC, original = VlcSwitch.ORIGINAL;
        check("4K", VlcSwitch.onSize(auto, 3840, 2160) && VlcSwitch.onSize(auto, 2160, 3840));
        check("just over the limit", VlcSwitch.onSize(auto, 2049, 1000));
        check("at the limit and below", !VlcSwitch.onSize(auto, 2048, 2048) && !VlcSwitch.onSize(auto, 1596, 1996));
        check("original never switches", !VlcSwitch.onSize(original, 3840, 2160) && !VlcSwitch.onError(original, 4001));
        for (int code : new int[]{3001, 3003, 3004, 4001, 4003, 4005}) check("format error " + code, VlcSwitch.onError(auto, code));
        for (int code : new int[]{0, 1000, 2000, 2005, 3005, 4000, 4006, 5001}) check("other error " + code, !VlcSwitch.onError(auto, code));
        check("from the start", VlcSwitch.fromStart(vlc) && !VlcSwitch.fromStart(auto) && !VlcSwitch.fromStart(original));
        check("video files only", VlcSwitch.handles("video/mp4") && !VlcSwitch.handles("image/gif") && !VlcSwitch.handles(null));
    }

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failed++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }
}

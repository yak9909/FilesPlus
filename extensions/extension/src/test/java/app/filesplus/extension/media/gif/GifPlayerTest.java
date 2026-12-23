package app.filesplus.extension.media.gif;

import java.util.ArrayList;
import java.util.List;

/** Self-test for the GIF player's clock and callback state. Run: java app.filesplus.extension.media.gif.GifPlayerTest */
public final class GifPlayerTest {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) {
        clockTest();
        clockWrapAndSpeed();
        clockReprepare();
        stateTest();
        stateBeforeReady();
        statePrepareAgainStartsPaused();
        lateCallbacksAfterRelease();
        errorOnce();
        if (failures.isEmpty()) {
            System.out.println("GIF player: ALL PASS (" + checks + " checks)");
        } else {
            failures.forEach(f -> System.out.println("FAIL " + f));
            System.out.println("GIF player: " + failures.size() + " FAILED of " + checks + " checks");
            System.exit(1);
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures.add(what);
    }

    private static void clockTest() {
        GifClock c = new GifClock();
        c.setDuration(2000, 0);
        long now = 10_000;
        c.play(now);
        now += 1000;
        check("clock: 1 s at 1x -> 1000", c.positionMs(now) == 1000);
        c.pause(now);
        c.seek(300, now);
        now += 400;
        check("clock: paused seek holds 300", c.positionMs(now) == 300);
        c.setSpeed(2f, now);
        c.play(now);
        now += 500;
        check("clock: 2x for 500 ms from 300 -> 1300 (" + c.positionMs(now) + ")", c.positionMs(now) == 1300);
        now += 500;
        check("clock: wraps after the duration -> 300 (" + c.positionMs(now) + ")", c.positionMs(now) == 300);
    }

    private static void clockWrapAndSpeed() {
        GifClock c = new GifClock();
        c.setDuration(1000, 0);
        long now = 0;
        c.play(now);
        now += 2500;
        check("clock: 2.5 loops -> 500", c.positionMs(now) == 500);
        c.setSpeed(0.25f, now);
        now += 400;
        check("clock: 0.25x for 400 ms from 500 -> 600", c.positionMs(now) == 600);
        check("clock: wall time until 700 at 0.25x is 400 ms", c.wallUntil(700, now) == 400);
        c.seek(5000, now);
        check("clock: seek past the end clamps below the duration", c.positionMs(now) == 999);
        c.seek(-5, now);
        check("clock: negative seek clamps to 0", c.positionMs(now) == 0);
        c.setSpeed(0f, now);
        check("clock: a zero speed is ignored", c.speed() == 0.25f);
        c.pause(now);
        check("clock: paused never wakes", c.wallUntil(10, now) == Long.MAX_VALUE);
    }

    /** The page releases the player when the screen goes off and prepares it again, then seeks and plays. */
    private static void clockReprepare() {
        GifClock c = new GifClock();
        c.setDuration(3000, 0);
        long now = 0;
        c.setSpeed(2f, now);
        c.play(now);
        now += 700;
        c.reset();
        check("clock: reset stops playing", !c.playing());
        check("clock: reset goes back to 0 (" + c.positionMs(now) + ")", c.positionMs(now) == 0);
        check("clock: reset goes back to 1x", c.speed() == 1f);
        check("clock: reset forgets the duration", c.durationMs() == 0);
        now += 500;
        check("clock: still at 0 after reset", c.positionMs(now) == 0);
        c.seek(1630, now);
        check("clock: a seek before the duration is kept (" + c.positionMs(now) + ")", c.positionMs(now) == 1630);
        now += 300;
        c.setDuration(3000, now);
        check("clock: the early seek holds after the duration is known (" + c.positionMs(now) + ")", c.positionMs(now) == 1630);
        c.play(now);
        now += 100;
        check("clock: plays on from the early seek (" + c.positionMs(now) + ")", c.positionMs(now) == 1730);
        c.reset();
        c.seek(500, now);
        c.play(now);
        now += 800;
        check("clock: playing does not advance before the duration is known (" + c.positionMs(now) + ")",
                c.positionMs(now) == 500);
        c.setDuration(3000, now);
        now += 100;
        check("clock: play started before ready runs from ready (" + c.positionMs(now) + ")", c.positionMs(now) == 600);
        c.reset();
        c.seek(5000, now);
        c.setDuration(3000, now);
        check("clock: an early seek past the end clamps when the duration is known (" + c.positionMs(now) + ")",
                c.positionMs(now) == 2999);
    }

    static final class Recorder implements GifPlayerState.Host {
        final List<String> events = new ArrayList<>();
        @Override public void onReady(long durationMs, int width, int height) { events.add("ready " + durationMs + " " + width + "x" + height); }
        @Override public void onState(int state) { events.add("state " + state); }
        @Override public void onError(Throwable t) { events.add("error"); }
    }

    private static void stateTest() {
        Recorder r = new Recorder();
        GifPlayerState s = new GifPlayerState(Runnable::run, r);
        int gen = s.begin();
        s.prepared(gen, 1500, 40, 30);
        s.prepared(gen, 1500, 40, 30);
        check("state: ready once, then paused (" + r.events + ")",
                r.events.equals(List.of("ready 1500 40x30", "state 3")));
        s.play();
        s.play();
        s.pause();
        check("state: play then pause reported once each (" + r.events + ")",
                r.events.equals(List.of("ready 1500 40x30", "state 3", "state 2", "state 3")));
    }

    private static void stateBeforeReady() {
        Recorder r = new Recorder();
        GifPlayerState s = new GifPlayerState(Runnable::run, r);
        int gen = s.begin();
        s.play();
        check("state: nothing before ready", r.events.isEmpty());
        check("state: play is remembered", s.wantsPlay());
        s.prepared(gen, 900, 1, 1);
        check("state: ready then playing (" + r.events + ")", r.events.equals(List.of("ready 900 1x1", "state 2")));
    }

    /** Swiping back to the page prepares the same player again; it must start paused until the page plays it. */
    private static void statePrepareAgainStartsPaused() {
        Recorder r = new Recorder();
        GifPlayerState s = new GifPlayerState(Runnable::run, r);
        int gen = s.begin();
        s.prepared(gen, 900, 1, 1);
        s.play();
        s.release();
        r.events.clear();
        gen = s.begin();
        check("state: a new begin does not want to play", !s.wantsPlay());
        s.prepared(gen, 900, 1, 1);
        check("state: prepared again reports paused (" + r.events + ")",
                r.events.equals(List.of("ready 900 1x1", "state 3")));
    }

    private static void lateCallbacksAfterRelease() {
        Recorder r = new Recorder();
        List<Runnable> queue = new ArrayList<>();
        GifPlayerState s = new GifPlayerState(queue::add, r);
        int gen = s.begin();
        s.prepared(gen, 900, 1, 1);
        s.release();
        queue.forEach(Runnable::run);
        s.failed(gen, new RuntimeException("late"));
        queue.forEach(Runnable::run);
        check("state: no callback after release (" + r.events + ")", r.events.isEmpty());
        int next = s.begin();
        check("state: a new begin gets a new generation", next != gen);
        s.prepared(gen, 900, 1, 1);
        check("state: the old generation stays silent", r.events.isEmpty());
    }

    private static void errorOnce() {
        Recorder r = new Recorder();
        GifPlayerState s = new GifPlayerState(Runnable::run, r);
        int gen = s.begin();
        s.failed(gen, new RuntimeException("a"));
        s.failed(gen, new RuntimeException("b"));
        s.prepared(gen, 900, 1, 1);
        s.play();
        check("state: one error and nothing after it (" + r.events + ")", r.events.equals(List.of("error")));
    }
}

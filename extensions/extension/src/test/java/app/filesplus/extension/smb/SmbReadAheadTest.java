package app.filesplus.extension.smb;

import java.io.IOException;
import java.util.Arrays;
import java.util.Random;
import java.util.concurrent.atomic.AtomicInteger;

/** SmbReadAhead against an in-memory file with a delay per request. */
public final class SmbReadAheadTest {
    private static final int B = SmbReadAhead.BLOCK;
    private static int checks;
    private static int failed;

    private static void check(String name, boolean ok) {
        checks++;
        if (!ok) failed++;
        System.out.println((ok ? "PASS " : "FAIL ") + name);
    }

    private static class Remote implements SmbReadAhead.Source {
        final byte[] data;
        final long delayMs;
        final AtomicInteger requests = new AtomicInteger();
        final AtomicInteger running = new AtomicInteger();
        final AtomicInteger most = new AtomicInteger();
        volatile int served;
        volatile boolean broken;
        volatile boolean failFetches;
        volatile boolean closed;

        Remote(byte[] data, long delayMs) {
            this.data = data;
            this.delayMs = delayMs;
            served = data.length;
        }

        @Override
        public int readAt(long offset, byte[] buffer, int start, int length) throws IOException {
            requests.incrementAndGet();
            int now = running.incrementAndGet();
            most.accumulateAndGet(now, Math::max);
            try {
                if (delayMs > 0) Thread.sleep(delayMs);
                if (broken || closed) throw new IOException("broken");
                if (failFetches && Thread.currentThread().getName().startsWith("filesplus")) throw new IOException("fetch");
                if (offset >= served) return -1;
                // Short answers, as a server with a small read size gives.
                int count = (int) Math.min(Math.min(length, 100_000), served - offset);
                System.arraycopy(data, (int) offset, buffer, start, count);
                return count;
            } catch (InterruptedException e) {
                throw new IOException(e);
            } finally {
                running.decrementAndGet();
            }
        }

        @Override
        public void close() {
            closed = true;
        }
    }

    private static void sleep(long ms) {
        try {
            Thread.sleep(ms);
        } catch (InterruptedException e) {
            throw new IllegalStateException(e);
        }
    }

    private static byte[] bytes(int size) {
        byte[] data = new byte[size];
        new Random(size).nextBytes(data);
        return data;
    }

    private static SmbReadAhead.Opener none() {
        return () -> { throw new IOException("no reopen"); };
    }

    private static SmbReadAhead reader(Remote remote, String name, SmbReadAhead.Cache cache) {
        return new SmbReadAhead(name, remote.data.length, remote, none(), cache);
    }

    private static boolean same(SmbReadAhead reader, byte[] data, long offset, int length) throws IOException {
        byte[] out = new byte[length];
        int count = reader.read(offset, out, length);
        int wanted = (int) Math.max(0, Math.min(length, data.length - offset));
        return count == wanted && Arrays.equals(Arrays.copyOf(out, count),
                Arrays.copyOfRange(data, (int) Math.min(offset, data.length), (int) Math.min(offset, data.length) + wanted));
    }

    private static void settle(Remote remote) throws InterruptedException {
        for (int quiet = 0; quiet < 5; ) {
            Thread.sleep(10);
            quiet = remote.running.get() == 0 ? quiet + 1 : 0;
        }
    }

    public static void main(String[] args) throws Exception {
        contents();
        smallReads();
        parallel();
        reopenAndSeek();
        failures();
        closing();
        cacheLimit();
        System.out.println(checks + " checks, " + failed + " failed");
        System.exit(failed == 0 ? 0 : 1);
    }

    private static void contents() throws Exception {
        for (int size : new int[]{1, B - 1, B, B + 1, 5 * B, 5 * B + 777}) {
            byte[] data = bytes(size);
            SmbReadAhead.Cache cache = new SmbReadAhead.Cache(3L * B); // Smaller than the read-ahead: evicts all the time.
            SmbReadAhead r = reader(new Remote(data, 0), "c" + size, cache);
            boolean ok = true;
            for (int at = 0; at < size; at += 40_000) ok &= same(r, data, at, 40_000);
            check("in order, size " + size, ok);
            Random random = new Random(1);
            ok = true;
            for (int i = 0; i < 400; i++) ok &= same(r, data, random.nextInt(size + 10), 1 + random.nextInt(3 * B));
            check("random, size " + size, ok);
            check("past the end, size " + size, r.read(size, new byte[10], 10) == 0 && r.read(size + 5L, new byte[10], 10) == 0);
            r.close();
        }
    }

    private static void smallReads() throws Exception {
        Remote remote = new Remote(bytes(40 * B), 0);
        SmbReadAhead r = reader(remote, "small", new SmbReadAhead.Cache(64L * B));
        r.read(0, new byte[4096], 4096);
        r.read(4096, new byte[16384], 16384);
        settle(remote);
        // 128 KB arrive in two answers of at most 100,000 bytes.
        check("a look at the header reads one block", remote.requests.get() == 2);
        for (int i = 1; i < 20; i++) r.read((i * 2L % 40) * B, new byte[4096], 4096);
        settle(remote);
        check("jumping around reads nothing ahead", remote.requests.get() == 2 * 20);
        r.close();
        remote = new Remote(bytes(40 * B), 0);
        r = reader(remote, "again", new SmbReadAhead.Cache(64L * B));
        for (int i = 0; i < 100; i++) r.read(i % 3 * 8192, new byte[16384], 16384);
        settle(remote);
        check("reading the same place again reads nothing ahead", remote.requests.get() == 2);
        r.close();
    }

    private static void parallel() throws Exception {
        byte[] data = bytes(64 * B);
        Remote remote = new Remote(data, 20);
        SmbReadAhead r = reader(remote, "parallel", new SmbReadAhead.Cache(128L * B));
        // Sleeping takes longer than asked on some machines, so the limit comes from this one.
        long start = System.nanoTime();
        for (int i = 0; i < 16; i++) remote.readAt(0, new byte[1], 0, 1);
        long serial = (System.nanoTime() - start) / 1_000_000 * (2 * 64 / 16);
        remote.requests.set(0);
        start = System.nanoTime();
        boolean ok = true;
        for (int at = 0; at < data.length; at += B) ok &= same(r, data, at, B);
        long ms = (System.nanoTime() - start) / 1_000_000;
        check("in order is parallel: " + ms + " ms instead of " + serial + ", at most " + remote.most.get() + " at once",
                ok && ms < serial / 2
                && remote.most.get() > 2 && remote.most.get() <= 5);
        check("every block was read once", remote.requests.get() == 2 * 64);
        r.close();
    }

    private static void reopenAndSeek() throws Exception {
        byte[] data = bytes(40 * B);
        SmbReadAhead.Cache cache = new SmbReadAhead.Cache(64L * B);
        Remote first = new Remote(data, 0);
        SmbReadAhead r = reader(first, "seek", cache);
        for (int at = 0; at < 10 * B; at += B) r.read(at, new byte[B], B);
        settle(first);
        r.close();
        Remote second = new Remote(data, 0);
        r = reader(second, "seek", cache);
        boolean ok = same(r, data, 3 * B + 5, 4096) && same(r, data, 0, 4096);
        settle(second);
        check("after reopening, read blocks need no request", ok && second.requests.get() == 0);
        r.close();
        Remote changed = new Remote(bytes(40 * B + 1), 0);
        r = reader(changed, "seek, other version", cache);
        check("a changed file does not see old blocks", same(r, changed.data, 0, B));
        r.close();

        // A jump: what is still queued for the old place is not fetched any more.
        Remote slow = new Remote(data, 30);
        r = reader(slow, "jump", new SmbReadAhead.Cache(64L * B));
        r.read(0, new byte[B], B);
        r.read(B, new byte[B], B);
        r.read(2L * B, new byte[B], B);
        int before = slow.requests.get();
        ok = same(r, data, 35L * B, 4096);
        int during = slow.requests.get() - before;
        // Its own two answers, and at most what the four threads were in the middle of.
        check("a jump is not held up by the old place: " + during + " requests", ok && during <= 2 + 2 * 4);
        settle(slow);
        check("queued blocks are dropped: " + slow.requests.get() + " requests", slow.requests.get() <= 2 * (3 + 6 + 6 + 1));
        r.close();
    }

    private static void failures() throws Exception {
        byte[] data = bytes(20 * B);
        Remote flaky = new Remote(data, 0);
        flaky.failFetches = true;
        SmbReadAhead r = new SmbReadAhead("flaky", data.length, flaky, () -> {
            Remote other = new Remote(data, 0);
            other.failFetches = true;
            return other;
        }, new SmbReadAhead.Cache(64L * B));
        boolean ok = true;
        for (int at = 0; at < data.length; at += B) ok &= same(r, data, at, B);
        check("failed fetches fall back to a direct read", ok);
        r.close();

        Remote dead = new Remote(data, 0);
        Remote again = new Remote(data, 0);
        AtomicInteger opens = new AtomicInteger();
        r = new SmbReadAhead("dead", data.length, dead, () -> {
            opens.incrementAndGet();
            return again;
        }, new SmbReadAhead.Cache(64L * B));
        ok = same(r, data, 0, B);
        settle(dead);
        dead.broken = true;
        for (int at = 10 * B; at < data.length; at += B) ok &= same(r, data, at, B);
        check("a lost connection is opened again once", ok && opens.get() == 1);
        settle(again);
        for (int i = 0; i < 200 && !dead.closed; i++) sleep(10); // Closed on a thread of its own.
        check("the lost file is closed", dead.closed);
        r.close();
        check("the new file is closed", again.closed);

        // The server is gone without a word: a request fails after a long time, and so does closing the old file.
        Remote silent = new Remote(data, 0) {
            @Override public int readAt(long offset, byte[] buffer, int start, int length) throws IOException {
                if (broken) sleep(400);
                return super.readAt(offset, buffer, start, length);
            }
            @Override public void close() {
                sleep(1500);
                super.close();
            }
        };
        Remote back = new Remote(data, 0);
        r = new SmbReadAhead("silent", data.length, silent, () -> back, new SmbReadAhead.Cache(64L * B));
        ok = same(r, data, 0, B);
        settle(silent);
        silent.broken = true;
        long start = System.nanoTime();
        for (int at = B; at < 12 * B; at += B) ok &= same(r, data, at, B);
        long ms = (System.nanoTime() - start) / 1_000_000;
        check("a silent server costs one timeout: " + ms + " ms", ok && ms < 750);
        r.close();
        Thread.sleep(1700);
        check("the old file is closed in the background", silent.closed);

        Remote gone = new Remote(data, 0);
        r = reader(gone, "gone", new SmbReadAhead.Cache(64L * B));
        gone.broken = true;
        boolean thrown = false;
        try {
            r.read(0, new byte[B], B);
        } catch (IOException e) {
            thrown = true;
        }
        gone.broken = false;
        check("an error is reported and not remembered", thrown && same(r, data, 0, B));
        r.close();

        Remote shorter = new Remote(data, 0);
        shorter.served = B + 100;
        SmbReadAhead.Cache cache = new SmbReadAhead.Cache(64L * B);
        r = reader(shorter, "shorter", cache);
        check("a file that became shorter ends early", r.read(B, new byte[B], B) == 100 && r.read(5L * B, new byte[9], 9) == 0);
        check("short blocks are not kept", !cache.contains("shorter\n1") && !cache.contains("shorter\n5"));
        r.close();
    }

    private static void closing() throws Exception {
        byte[] data = bytes(40 * B);
        Remote remote = new Remote(data, 30);
        SmbReadAhead r = reader(remote, "closing", new SmbReadAhead.Cache(64L * B));
        r.read(0, new byte[B], B);
        r.read(B, new byte[B], B);
        r.close();
        r.close();
        int at = remote.requests.get();
        settle(remote);
        check("closing stops the read-ahead", remote.closed && remote.requests.get() - at <= 4);
        // The pool still works for the next reader.
        Remote next = new Remote(data, 0);
        r = reader(next, "next", new SmbReadAhead.Cache(64L * B));
        boolean ok = true;
        for (int offset = 0; offset < data.length; offset += B) ok &= same(r, data, offset, B);
        check("the next reader is not affected", ok);
        r.close();
    }

    private static void cacheLimit() {
        SmbReadAhead.Cache cache = new SmbReadAhead.Cache(1000);
        for (int i = 0; i < 20; i++) {
            cache.put("k" + i, new byte[100]);
            cache.get("k0");
        }
        cache.put("k0", new byte[50]);
        check("the cache keeps its limit and the recent blocks", cache.bytes() == 950 && cache.contains("k0")
                && cache.contains("k19") && !cache.contains("k5"));
        cache.clear();
        check("clear empties it", cache.bytes() == 0 && !cache.contains("k0"));
    }
}

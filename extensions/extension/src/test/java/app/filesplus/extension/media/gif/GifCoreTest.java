package app.filesplus.extension.media.gif;

import java.awt.image.BufferedImage;
import java.awt.image.IndexColorModel;
import java.io.ByteArrayInputStream;
import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Random;
import javax.imageio.IIOImage;
import javax.imageio.ImageIO;
import javax.imageio.ImageReader;
import javax.imageio.ImageWriter;
import javax.imageio.stream.ImageInputStream;
import javax.imageio.stream.ImageOutputStream;

/** Self-test for the pure-Java GIF core. Run: java app.filesplus.extension.media.gif.GifCoreTest */
public final class GifCoreTest {
    private static int checks;
    private static final List<String> failures = new ArrayList<>();

    public static void main(String[] args) throws Exception {
        run("decodeSmall", GifCoreTest::decodeSmall);
        run("lzwAgainstImageIO", GifCoreTest::lzwAgainstImageIO);
        run("delayRule", GifCoreTest::delayRule);
        run("timeline", GifCoreTest::timeline);
        run("seekMatchesSequential", GifCoreTest::seekMatchesSequential);
        run("checkpointBudget", GifCoreTest::checkpointBudget);
        run("probeLimits", GifCoreTest::probeLimits);
        run("quickLimits", GifCoreTest::quickLimits);
        run("truncatedFile", GifCoreTest::truncatedFile);
        run("badLzwCode", GifCoreTest::badLzwCode);
        run("frameTooLarge", GifCoreTest::frameTooLarge);
        run("areaLimit", GifCoreTest::areaLimit);
        run("probeReadsInBlocks", GifCoreTest::probeReadsInBlocks);
        run("interruptedRender", GifCoreTest::interruptedRender);
        run("cancelledOpen", GifCoreTest::cancelledOpen);
        run("localUris", GifCoreTest::localUris);
        run("smbUris", GifCoreTest::smbUris);
        run("timedProbe", GifCoreTest::timedProbe);
        if (failures.isEmpty()) {
            System.out.println("GIF core: ALL PASS (" + checks + " checks)");
        } else {
            failures.forEach(f -> System.out.println("FAIL " + f));
            System.out.println("GIF core: " + failures.size() + " FAILED of " + checks + " checks");
            System.exit(1);
        }
    }

    interface Body { void run() throws Exception; }

    private static void run(String name, Body body) {
        try {
            body.run();
        } catch (Throwable t) {
            checks++;
            failures.add(name + ": threw " + t);
        }
    }

    /** Only files on this device are probed on the main thread (review I5). */
    private static void localUris() {
        String pkg = "app.filesplus.files";
        check("localUris: file", GifUris.isLocal("file", null, pkg));
        check("localUris: MediaStore", GifUris.isLocal("content", "media", pkg));
        check("localUris: storage documents", GifUris.isLocal("content", "com.android.externalstorage.documents", pkg));
        check("localUris: own FileProvider", GifUris.isLocal("content", pkg + ".provider", pkg));
        check("localUris: CONTENT case", GifUris.isLocal("CONTENT", "media", pkg));
        check("localUris: own SMB provider is remote", !GifUris.isLocal("content", pkg + ".smb.documents", pkg));
        check("localUris: another app", !GifUris.isLocal("content", "com.whatsapp.provider.media", pkg));
        check("localUris: cloud documents", !GifUris.isLocal("content", "com.google.android.apps.docs.storage", pkg));
        check("localUris: prefix of our package is not ours", !GifUris.isLocal("content", pkg + "x.provider", pkg));
        check("localUris: http", !GifUris.isLocal("https", "example.com", pkg));
        check("localUris: no scheme", !GifUris.isLocal(null, "media", pkg));
        check("localUris: no authority", !GifUris.isLocal("content", null, pkg));
        check("localUris: no package", !GifUris.isLocal("content", ".provider", ""));
    }

    /** Our SMB provider is probed too, but off the main thread (G4). */
    private static void smbUris() {
        String pkg = "app.filesplus.files";
        check("smbUris: own SMB provider is SMB", GifUris.kind("content", pkg + ".smb.documents", pkg) == GifUris.SMB);
        check("smbUris: file is LOCAL", GifUris.kind("file", null, pkg) == GifUris.LOCAL);
        check("smbUris: MediaStore is LOCAL", GifUris.kind("content", "media", pkg) == GifUris.LOCAL);
        check("smbUris: another app is OTHER", GifUris.kind("content", "com.whatsapp.provider.media", pkg) == GifUris.OTHER);
        check("smbUris: another app's smb provider is OTHER",
                GifUris.kind("content", "com.other.smb.documents", pkg) == GifUris.OTHER);
    }

    /** The main thread waits a bounded time; a hung read never queues later probes behind it (G4). */
    private static void timedProbe() throws Exception {
        java.util.concurrent.ExecutorService pool = java.util.concurrent.Executors.newCachedThreadPool();
        try {
            GifTimedProbe probe = new GifTimedProbe(pool);
            check("timedProbe: fast result", Boolean.TRUE.equals(probe.run(() -> true, 1000)));
            check("timedProbe: false result", Boolean.FALSE.equals(probe.run(() -> false, 1000)));

            java.util.concurrent.CountDownLatch release = new java.util.concurrent.CountDownLatch(1);
            long start = System.nanoTime();
            Boolean slow = probe.run(() -> { release.await(); return true; }, 100);
            long elapsedMs = (System.nanoTime() - start) / 1_000_000;
            check("timedProbe: timeout is null", slow == null);
            check("timedProbe: timeout returns in time (" + elapsedMs + " ms)", elapsedMs < 1000);

            boolean[] ran = {false};
            long busyStart = System.nanoTime();
            Boolean busy = probe.run(() -> { ran[0] = true; return true; }, 1000);
            long busyMs = (System.nanoTime() - busyStart) / 1_000_000;
            check("timedProbe: busy is null", busy == null);
            check("timedProbe: busy returns at once (" + busyMs + " ms)", busyMs < 200);
            check("timedProbe: busy task never ran", !ran[0]);

            release.countDown();
            Boolean again = null;
            for (int i = 0; i < 50 && again == null; i++) {
                again = probe.run(() -> true, 1000);
                if (again == null) Thread.sleep(20);
            }
            check("timedProbe: free again after the slow task ends", Boolean.TRUE.equals(again));

            check("timedProbe: throws is false",
                    Boolean.FALSE.equals(probe.run(() -> { throw new IOException("boom"); }, 1000)));
            check("timedProbe: free after a throw", Boolean.TRUE.equals(probe.run(() -> true, 1000)));
        } finally {
            pool.shutdownNow();
        }
    }

    private static void check(String what, boolean ok) {
        checks++;
        if (!ok) failures.add(what);
    }

    // ---- fixtures: a tiny GIF writer (literal-only LZW with frequent clear codes) ----

    static final class Frame {
        int x, y, w, h, delayCs = 10, disposal = 1, transparent = -1;
        int[] local; // RGB palette or null for the global one
        boolean interlace;
        byte[] idx; // row-major w*h in display order

        Frame(int x, int y, int w, int h) { this.x = x; this.y = y; this.w = w; this.h = h; idx = new byte[w * h]; }
        Frame fill(int v) { Arrays.fill(idx, (byte) v); return this; }
        Frame set(int px, int py, int v) { idx[py * w + px] = (byte) v; return this; }
    }

    static byte[] gif(int sw, int sh, int[] global, boolean loop, List<Frame> frames) throws IOException {
        ByteArrayOutputStream o = new ByteArrayOutputStream();
        o.write("GIF89a".getBytes("US-ASCII"));
        le(o, sw); le(o, sh);
        if (global != null) {
            o.write(0x80 | 0x70 | (bits(global.length) - 1));
        } else {
            o.write(0);
        }
        o.write(0); o.write(0);
        if (global != null) palette(o, global);
        if (loop) {
            o.write(0x21); o.write(0xFF); o.write(11); o.write("NETSCAPE2.0".getBytes("US-ASCII"));
            o.write(3); o.write(1); le(o, 0); o.write(0);
        }
        for (Frame f : frames) {
            o.write(0x21); o.write(0xF9); o.write(4);
            o.write((f.disposal << 2) | (f.transparent >= 0 ? 1 : 0));
            le(o, f.delayCs); o.write(Math.max(0, f.transparent)); o.write(0);
            o.write(0x2C); le(o, f.x); le(o, f.y); le(o, f.w); le(o, f.h);
            int flags = (f.interlace ? 0x40 : 0);
            if (f.local != null) flags |= 0x80 | (bits(f.local.length) - 1);
            o.write(flags);
            if (f.local != null) palette(o, f.local);
            byte[] stream = f.idx;
            if (f.interlace) stream = interlaceOrder(f.idx, f.w, f.h);
            lzw(o, stream);
        }
        o.write(0x3B);
        return o.toByteArray();
    }

    private static byte[] interlaceOrder(byte[] rows, int w, int h) {
        byte[] out = new byte[rows.length];
        int at = 0;
        int[][] passes = {{0, 8}, {4, 8}, {2, 4}, {1, 2}};
        for (int[] p : passes) {
            for (int y = p[0]; y < h; y += p[1]) {
                System.arraycopy(rows, y * w, out, at, w);
                at += w;
            }
        }
        return out;
    }

    private static int bits(int colors) {
        int b = 1;
        while ((1 << b) < colors) b++;
        return b;
    }

    private static void palette(ByteArrayOutputStream o, int[] rgb) {
        int size = 1 << bits(rgb.length);
        for (int i = 0; i < size; i++) {
            int c = i < rgb.length ? rgb[i] : 0;
            o.write((c >> 16) & 0xFF); o.write((c >> 8) & 0xFF); o.write(c & 0xFF);
        }
    }

    private static void le(ByteArrayOutputStream o, int v) { o.write(v & 0xFF); o.write((v >> 8) & 0xFF); }

    /** Minimum code size 8; literals only, a clear code every 200 literals so the width stays 9. */
    private static void lzw(ByteArrayOutputStream o, byte[] pixels) {
        o.write(8);
        BitWriter b = new BitWriter();
        b.put(256, 9);
        int run = 0;
        for (byte p : pixels) {
            if (run == 200) { b.put(256, 9); run = 0; }
            b.put(p & 0xFF, 9);
            run++;
        }
        b.put(257, 9);
        byte[] data = b.bytes();
        for (int at = 0; at < data.length; at += 255) {
            int n = Math.min(255, data.length - at);
            o.write(n);
            o.write(data, at, n);
        }
        o.write(0);
    }

    static final class BitWriter {
        private final ByteArrayOutputStream out = new ByteArrayOutputStream();
        private int acc, count;
        void put(int code, int width) {
            acc |= code << count;
            count += width;
            while (count >= 8) { out.write(acc & 0xFF); acc >>>= 8; count -= 8; }
        }
        byte[] bytes() { if (count > 0) { out.write(acc & 0xFF); acc = 0; count = 0; } return out.toByteArray(); }
    }

    static GifDecoder open(byte[] bytes) throws IOException {
        return GifDecoder.open(new GifDecoder.SeekableSource() {
            @Override public int read(long pos, byte[] b, int off, int len) {
                if (pos >= bytes.length) return -1;
                int n = (int) Math.min(len, bytes.length - pos);
                System.arraycopy(bytes, (int) pos, b, off, n);
                return n;
            }
            @Override public long size() { return bytes.length; }
        });
    }

    static final int R = 0xFF0000, G = 0x00FF00, B = 0x0000FF, W = 0xFFFFFF, K = 0x000000;

    // ---- tests ----

    private static void decodeSmall() throws Exception {
        List<Frame> frames = new ArrayList<>();
        frames.add(new Frame(0, 0, 4, 3).fill(0).set(1, 1, 1).set(3, 2, 2));
        Frame second = new Frame(1, 0, 2, 2).fill(3);
        second.local = new int[]{K, W, R, G};
        frames.add(second);
        byte[] bytes = gif(4, 3, new int[]{R, G, B, W}, true, frames);
        GifDecoder d = open(bytes);
        check("decodeSmall: size", d.width() == 4 && d.height() == 3);
        check("decodeSmall: frames", d.frameCount() == 2);
        GifCompositor c = new GifCompositor(d, 1 << 20);
        int[] out = new int[12];
        c.render(0, out);
        check("decodeSmall: frame 0 pixel (0,0) red", out[0] == (0xFF000000 | R));
        check("decodeSmall: frame 0 pixel (1,1) green", out[5] == (0xFF000000 | G));
        check("decodeSmall: frame 0 pixel (3,2) blue", out[11] == (0xFF000000 | B));
        c.render(1, out);
        check("decodeSmall: frame 1 uses its local palette", out[1] == (0xFF000000 | G) && out[2] == (0xFF000000 | G));
        check("decodeSmall: frame 1 keeps the rest", out[0] == (0xFF000000 | R) && out[11] == (0xFF000000 | B));
    }

    private static void lzwAgainstImageIO() throws Exception {
        int w = 300, h = 200;
        byte[] r = new byte[256], g = new byte[256], b = new byte[256];
        for (int i = 0; i < 256; i++) { r[i] = (byte) i; g[i] = (byte) (255 - i); b[i] = (byte) (i * 7); }
        IndexColorModel cm = new IndexColorModel(8, 256, r, g, b);
        BufferedImage img = new BufferedImage(w, h, BufferedImage.TYPE_BYTE_INDEXED, cm);
        Random rnd = new Random(42);
        for (int y = 0; y < h; y++) {
            for (int x = 0; x < w; x++) {
                int v = (y < 100) ? ((x / 7 + y / 3) & 0xFF) : rnd.nextInt(256);
                img.getRaster().setSample(x, y, 0, v);
            }
        }
        ByteArrayOutputStream bos = new ByteArrayOutputStream();
        ImageWriter writer = ImageIO.getImageWritersByFormatName("gif").next();
        try (ImageOutputStream ios = ImageIO.createImageOutputStream(bos)) {
            writer.setOutput(ios);
            writer.write(new IIOImage(img, null, null));
        }
        byte[] bytes = bos.toByteArray();
        GifDecoder d = open(bytes);
        byte[] mine = new byte[w * h];
        d.decodeIndices(0, mine);
        ImageReader reader = ImageIO.getImageReadersByFormatName("gif").next();
        try (ImageInputStream iis = ImageIO.createImageInputStream(new ByteArrayInputStream(bytes))) {
            reader.setInput(iis);
            BufferedImage ref = reader.read(0);
            int diffs = 0;
            for (int y = 0; y < h; y++) {
                for (int x = 0; x < w; x++) {
                    if ((mine[y * w + x] & 0xFF) != ref.getRaster().getSample(x, y, 0)) diffs++;
                }
            }
            check("lzwAgainstImageIO: indices equal ImageIO's (" + diffs + " differ)", diffs == 0);
        }
    }

    private static void delayRule() throws Exception {
        List<Frame> frames = new ArrayList<>();
        int[] cs = {0, 1, 2, 10};
        for (int c : cs) {
            Frame f = new Frame(0, 0, 1, 1);
            f.delayCs = c;
            frames.add(f);
        }
        GifDecoder d = open(gif(1, 1, new int[]{K, W}, true, frames));
        check("delayRule: 0 cs -> 100 ms", d.delayMs(0) == 100);
        check("delayRule: 1 cs -> 100 ms", d.delayMs(1) == 100);
        check("delayRule: 2 cs -> 20 ms", d.delayMs(2) == 20);
        check("delayRule: 10 cs -> 100 ms", d.delayMs(3) == 100);
    }

    private static void timeline() {
        GifTimeline t = new GifTimeline(new int[]{100, 20, 100});
        check("timeline: duration", t.durationMs() == 220);
        check("timeline: frame count", t.frameCount() == 3);
        check("timeline: start of 2", t.startOf(2) == 120);
        check("timeline: 0 ms", t.frameAt(0) == 0);
        check("timeline: 99 ms", t.frameAt(99) == 0);
        check("timeline: 100 ms", t.frameAt(100) == 1);
        check("timeline: 119 ms", t.frameAt(119) == 1);
        check("timeline: 219 ms", t.frameAt(219) == 2);
        check("timeline: wraps at 220 ms", t.frameAt(220) == 0);
        check("timeline: wraps at 2*220+105", t.frameAt(545) == 1);
        check("timeline: negative wraps", t.frameAt(-1) == 2);
    }

    /** Disposal 0-3, local palettes, transparency, interlace and partial frames. */
    static List<Frame> disposalFrames(int n) {
        List<Frame> frames = new ArrayList<>();
        Random rnd = new Random(7);
        frames.add(new Frame(0, 0, 16, 12).fill(1));
        for (int i = 1; i < n; i++) {
            int w = 1 + rnd.nextInt(10), h = 1 + rnd.nextInt(8);
            Frame f = new Frame(rnd.nextInt(16 - w + 1), rnd.nextInt(12 - h + 1), w, h);
            for (int p = 0; p < f.idx.length; p++) f.idx[p] = (byte) rnd.nextInt(4);
            f.disposal = rnd.nextInt(4);
            if (rnd.nextBoolean()) f.transparent = rnd.nextInt(4);
            if (rnd.nextInt(3) == 0) f.local = new int[]{rnd.nextInt(0x1000000), rnd.nextInt(0x1000000), W, K};
            f.interlace = rnd.nextInt(3) == 0;
            frames.add(f);
        }
        return frames;
    }

    private static void seekMatchesSequential() throws Exception {
        byte[] bytes = gif(16, 12, new int[]{R, G, B, W}, true, disposalFrames(40));
        GifDecoder d = open(bytes);
        int px = 16 * 12;
        int[][] sequential = new int[d.frameCount()][px];
        GifCompositor seq = new GifCompositor(d, Long.MAX_VALUE / 4);
        for (int k = 0; k < d.frameCount(); k++) seq.render(k, sequential[k]);
        int[][] reference = referenceFrames(bytes, 16, 12);
        boolean refOk = true;
        for (int k = 0; k < d.frameCount(); k++) refOk &= Arrays.equals(reference[k], sequential[k]);
        check("seekMatchesSequential: sequential pass equals a straightforward model", refOk);
        // small budget: checkpoints every few frames
        GifCompositor small = new GifCompositor(d, 4L * px * 6);
        Random rnd = new Random(3);
        int[] out = new int[px];
        boolean ok = true;
        for (int i = 0; i < 300; i++) {
            int k = rnd.nextInt(d.frameCount());
            small.render(k, out);
            ok &= Arrays.equals(out, sequential[k]);
        }
        check("seekMatchesSequential: random seeks equal the sequential pass", ok);
    }

    /** Independent, naive model of GIF composition used as the reference. */
    private static int[][] referenceFrames(byte[] bytes, int sw, int sh) throws IOException {
        GifDecoder d = open(bytes);
        int[] canvas = new int[sw * sh];
        int[][] out = new int[d.frameCount()][];
        int[] before = null;
        for (int k = 0; k < d.frameCount(); k++) {
            if (k > 0) {
                GifDecoder.FrameInfo p = d.frame(k - 1);
                if (p.disposal == 2) {
                    for (int y = p.y; y < Math.min(sh, p.y + p.h); y++)
                        for (int x = p.x; x < Math.min(sw, p.x + p.w); x++) canvas[y * sw + x] = 0;
                } else if (p.disposal == 3 && before != null) {
                    canvas = before.clone();
                }
            }
            GifDecoder.FrameInfo f = d.frame(k);
            before = canvas.clone();
            byte[] idx = new byte[f.w * f.h];
            d.decodeIndices(k, idx);
            int[] pal = d.palette(k);
            for (int y = 0; y < f.h; y++) {
                for (int x = 0; x < f.w; x++) {
                    int cx = f.x + x, cy = f.y + y;
                    if (cx >= sw || cy >= sh) continue;
                    int v = idx[y * f.w + x] & 0xFF;
                    if (v == f.transparent) continue;
                    canvas[cy * sw + cx] = v < pal.length ? pal[v] : 0xFF000000;
                }
            }
            out[k] = canvas.clone();
        }
        return out;
    }

    private static void checkpointBudget() throws Exception {
        byte[] bytes = gif(64, 64, new int[]{R, G, B, W}, true, bigFrames(120));
        GifDecoder d = open(bytes);
        long budget = 64L * 64 * 4 * 10;
        GifCompositor c = new GifCompositor(d, budget);
        int[] out = new int[64 * 64];
        for (int k = 0; k < d.frameCount(); k++) c.render(k, out);
        c.render(5, out);
        check("checkpointBudget: retained " + c.retainedBytes() + " <= " + budget, c.retainedBytes() <= budget);
        check("checkpointBudget: keeps some checkpoints", c.checkpointCount() >= 2);
        GifCompositor all = new GifCompositor(d, Long.MAX_VALUE / 4);
        for (int k = 0; k < d.frameCount(); k++) all.render(k, out);
        check("checkpointBudget: a large budget keeps every frame's base", all.checkpointCount() == d.frameCount());
    }

    private static List<Frame> bigFrames(int n) {
        List<Frame> frames = new ArrayList<>();
        for (int i = 0; i < n; i++) {
            Frame f = new Frame(0, 0, 64, 64);
            for (int p = 0; p < f.idx.length; p++) f.idx[p] = (byte) ((p + i) & 3);
            f.disposal = i % 4;
            frames.add(f);
        }
        return frames;
    }

    private static GifProbe.Result probe(byte[] bytes, long size) throws IOException {
        return GifProbe.check(new ByteArrayInputStream(bytes), size);
    }

    private static List<Frame> frames(int n, int w, int h) {
        List<Frame> list = new ArrayList<>();
        for (int i = 0; i < n; i++) list.add(new Frame(0, 0, w, h));
        return list;
    }

    private static void probeLimits() throws Exception {
        int[] pal = {K, W};
        byte[] ok = gif(4, 4, pal, true, frames(3, 4, 4));
        GifProbe.Result r = probe(ok, ok.length);
        check("probeLimits: animated is eligible (" + r.reason + ")", r.eligible && r.frames == 3 && r.width == 4 && r.durationMs == 300);
        byte[] one = gif(4, 4, pal, false, frames(1, 4, 4));
        check("probeLimits: 1 frame is not eligible", !probe(one, one.length).eligible);
        byte[] wide = gif(4097, 1, pal, true, frames(2, 1, 1));
        check("probeLimits: 4097 px wide is not eligible", !probe(wide, wide.length).eligible);
        byte[] tall = gif(1, 4097, pal, true, frames(2, 1, 1));
        check("probeLimits: 4097 px tall is not eligible", !probe(tall, tall.length).eligible);
        byte[] max = gif(4096, 1, pal, true, frames(2, 1, 1));
        check("probeLimits: 4096 px wide is eligible", probe(max, max.length).eligible);
        byte[] many = gif(1, 1, pal, true, frames(5001, 1, 1));
        check("probeLimits: 5001 frames is not eligible", !probe(many, many.length).eligible);
        byte[] limit = gif(1, 1, pal, true, frames(5000, 1, 1));
        check("probeLimits: 5000 frames is eligible", probe(limit, limit.length).eligible);
        check("probeLimits: over 100 MB is not eligible", !probe(ok, 100L * 1024 * 1024 + 1).eligible);
        byte[] garbage = new byte[500];
        new Random(1).nextBytes(garbage);
        GifProbe.Result g = probe(garbage, garbage.length);
        check("probeLimits: garbage is not eligible with a reason", !g.eligible && g.reason != null && !g.reason.isEmpty());
    }

    private static boolean quick(byte[] bytes, long size) throws IOException {
        InputStream in = new ByteArrayInputStream(bytes, 0, Math.min(bytes.length, 64 * 1024));
        return GifProbe.quick(in, size);
    }

    /** Leaving the page stops the worker's file walks at the next read instead of after the whole file. */
    private static void cancelledOpen() throws Exception {
        byte[] bytes = gif(64, 64, new int[]{R, G, B, W}, true, bigFrames(10));
        int[] reads = {0};
        boolean[] closed = {false};
        java.util.function.BooleanSupplier cancelled = () -> closed[0];
        InputStream counting = new java.io.FilterInputStream(new ByteArrayInputStream(bytes)) {
            @Override public int read(byte[] b, int off, int len) throws IOException {
                reads[0]++;
                if (reads[0] == 2) closed[0] = true;
                return super.read(b, off, Math.min(len, 64));
            }
        };
        boolean stopped = false;
        try {
            GifProbe.check(GifCancel.stream(counting, cancelled), bytes.length);
        } catch (java.util.concurrent.CancellationException expected) {
            stopped = true;
        }
        check("cancelledOpen: the probe stops when the session closes", stopped);
        check("cancelledOpen: the probe read no further (" + reads[0] + " reads)", reads[0] <= 3);
        GifDecoder.SeekableSource src = new GifDecoder.SeekableSource() {
            @Override public int read(long pos, byte[] b, int off, int len) {
                if (pos >= bytes.length) return -1;
                int n = (int) Math.min(len, bytes.length - pos);
                System.arraycopy(bytes, (int) pos, b, off, n);
                return n;
            }
            @Override public long size() { return bytes.length; }
        };
        stopped = false;
        try {
            GifDecoder.open(GifCancel.source(src, () -> true));
        } catch (java.util.concurrent.CancellationException expected) {
            stopped = true;
        }
        check("cancelledOpen: the decoder's index walk stops when the session closes", stopped);
        GifDecoder open = GifDecoder.open(GifCancel.source(src, () -> false));
        check("cancelledOpen: an open session reads normally", open.frameCount() == 10);
    }

    private static void quickLimits() throws Exception {
        int[] pal = {K, W};
        byte[] still = gif(4, 4, pal, false, frames(1, 4, 4));
        check("quickLimits: still image is false", !quick(still, still.length));
        byte[] animated = gif(4, 4, pal, false, frames(2, 4, 4));
        check("quickLimits: two frames is true", quick(animated, animated.length));
        byte[] looped = gif(300, 300, pal, true, frames(2, 300, 300));
        check("quickLimits: loop extension is true", quick(looped, looped.length));
        byte[] wide = gif(4097, 1, pal, true, frames(2, 1, 1));
        check("quickLimits: 4097 px is false", !quick(wide, wide.length));
        check("quickLimits: over 100 MB is false", !quick(animated, 100L * 1024 * 1024 + 1));
        check("quickLimits: garbage is false", !quick(new byte[]{1, 2, 3}, 3));
        byte[] stillLooped = gif(4, 4, pal, true, frames(1, 4, 4));
        check("quickLimits: one frame with a loop extension is false", !quick(stillLooped, stillLooped.length));
        // The 64 KiB window ends inside the first frame of a larger file: the loop extension decides.
        int cut = looped.length / 3; // two equal frames: a third of the file is inside the first one
        check("quickLimits: window ends after a loop extension is true",
                GifProbe.quick(new ByteArrayInputStream(looped, 0, cut), 10L * 1024 * 1024));
        byte[] plain = gif(300, 300, pal, false, frames(2, 300, 300));
        check("quickLimits: window ends without a loop extension is false",
                !GifProbe.quick(new ByteArrayInputStream(plain, 0, plain.length / 3), 10L * 1024 * 1024));
    }

    private static void truncatedFile() throws Exception {
        byte[] full = gif(64, 64, new int[]{R, G, B, W}, true, bigFrames(10));
        byte[] half = Arrays.copyOf(full, full.length / 2);
        GifProbe.Result r = probe(half, half.length);
        check("truncatedFile: probe rejects (" + r.reason + ")", !r.eligible);
        boolean threw = false;
        try {
            open(half);
        } catch (IOException expected) {
            threw = true;
        }
        check("truncatedFile: decoder open throws IOException", threw);
    }

    private static void badLzwCode() throws Exception {
        byte[] bytes = gif(4, 4, new int[]{K, W}, true, frames(2, 4, 4));
        // The first frame's data: find the image descriptor, then corrupt the first code after the clear.
        int at = indexOfImage(bytes, 0) + 10 + 1; // descriptor (10) + min code size (1) -> first sub-block length
        bytes[at + 2] = (byte) 0xFF; // codes 9 bits: second code now has high bits set (> next code)
        bytes[at + 3] = (byte) 0xFF;
        GifDecoder d = open(bytes);
        boolean threw = false;
        try {
            d.decodeIndices(0, new byte[16]);
        } catch (IOException expected) {
            threw = true;
        }
        check("badLzwCode: decoding throws IOException", threw);
    }

    /** A frame larger than 4096 on a side is refused even on a small screen (no huge index buffer). */
    private static void frameTooLarge() throws Exception {
        List<Frame> list = new ArrayList<>();
        Frame big = new Frame(0, 0, 1, 1);
        big.w = 4097; // declared width only; the data is tiny
        big.idx = new byte[0];
        list.add(big);
        list.add(new Frame(0, 0, 1, 1));
        byte[] bytes = gif(4, 4, new int[]{K, W}, true, list);
        check("frameTooLarge: probe rejects", !probe(bytes, bytes.length).eligible);
        boolean threw = false;
        try {
            open(bytes);
        } catch (IOException expected) {
            threw = true;
        }
        check("frameTooLarge: decoder open throws IOException", threw);
    }

    /** The memory budget holds only up to 2.5 M pixels per canvas. */
    private static void areaLimit() throws Exception {
        int[] pal = {K, W};
        byte[] big = gif(1600, 1600, pal, true, frames(2, 1, 1));
        check("areaLimit: 1600x1600 is not eligible", !probe(big, big.length).eligible);
        check("areaLimit: quick says no for 1600x1600", !quick(big, big.length));
        byte[] ok = gif(1500, 1500, pal, true, frames(2, 1, 1));
        check("areaLimit: 1500x1500 is eligible", probe(ok, ok.length).eligible);
    }

    private static void probeReadsInBlocks() throws Exception {
        byte[] bytes = gif(64, 64, new int[]{R, G, B, W}, true, bigFrames(60));
        int[] singleReads = {0};
        InputStream counting = new ByteArrayInputStream(bytes) {
            @Override public synchronized int read() { singleReads[0]++; return super.read(); }
        };
        check("probeReadsInBlocks: eligible", GifProbe.check(counting, bytes.length).eligible);
        check("probeReadsInBlocks: no byte-by-byte reads (" + singleReads[0] + ")", singleReads[0] == 0);
    }

    private static void interruptedRender() throws Exception {
        byte[] bytes = gif(16, 12, new int[]{R, G, B, W}, true, disposalFrames(40));
        GifDecoder d = open(bytes);
        int px = 16 * 12;
        GifCompositor reference = new GifCompositor(d, Long.MAX_VALUE / 4);
        int[] expected = new int[px];
        reference.render(39, expected);
        GifCompositor c = new GifCompositor(d, 4L * px * 6);
        c.interrupt();
        boolean cancelled = false;
        try {
            c.render(39, new int[px]);
        } catch (java.util.concurrent.CancellationException e) {
            cancelled = true;
        }
        check("interruptedRender: an interrupted render stops", cancelled);
        int[] out = new int[px];
        c.render(39, out);
        check("interruptedRender: the next render is still correct", Arrays.equals(out, expected));
    }

    private static int indexOfImage(byte[] b, int from) {
        for (int i = from; i < b.length; i++) if (b[i] == 0x2C && i > 13) return i;
        return -1;
    }
}

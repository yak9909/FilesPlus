package app.filesplus.extension.media.gif;

import java.io.EOFException;
import java.io.IOException;
import java.util.ArrayList;
import java.util.List;

/** Parses a GIF's structure once and decodes single frames' colour indices on demand. Android-free. */
public final class GifDecoder {
    /** Random-access bytes. {@code read} returns -1 at the end. */
    public interface SeekableSource {
        int read(long pos, byte[] b, int off, int len) throws IOException;
        long size() throws IOException;
    }

    public static final class FrameInfo {
        public final int x, y, w, h, disposal, transparent, delayMs;
        final boolean interlace;
        final int[] localPalette;
        final long dataPos;

        FrameInfo(int x, int y, int w, int h, boolean interlace, int[] localPalette,
                  int disposal, int transparent, int delayMs, long dataPos) {
            this.x = x; this.y = y; this.w = w; this.h = h;
            this.interlace = interlace; this.localPalette = localPalette;
            this.disposal = disposal; this.transparent = transparent; this.delayMs = delayMs; this.dataPos = dataPos;
        }
    }

    private static final int[] NO_PALETTE = new int[0];

    private final SeekableSource source;
    private int width, height;
    private int[] global;
    private final List<FrameInfo> frames = new ArrayList<>();

    private GifDecoder(SeekableSource source) {
        this.source = source;
    }

    public static GifDecoder open(SeekableSource source) throws IOException {
        GifDecoder d = new GifDecoder(source);
        GifParser.walk(new SourceIn(source, 0), new GifParser.Listener() {
            @Override public boolean screen(int w, int h, int[] palette) throws IOException {
                if (w <= 0 || h <= 0 || w > GifParser.MAX_SIDE || h > GifParser.MAX_SIDE) {
                    throw new IOException("unsupported size " + w + "x" + h);
                }
                d.width = w;
                d.height = h;
                d.global = palette;
                return true;
            }
            @Override public boolean application(String id) { return true; }
            @Override public boolean image(int x, int y, int w, int h, boolean interlace, int[] local,
                                           int disposal, int transparent, int delayMs, long dataPos) throws IOException {
                if (d.frames.size() >= GifParser.MAX_FRAMES) throw new IOException("too many frames");
                d.frames.add(new FrameInfo(x, y, w, h, interlace, local, disposal, transparent, delayMs, dataPos));
                return true;
            }
        }, true);
        if (d.frames.isEmpty()) throw new IOException("no frames");
        return d;
    }

    public int width() { return width; }
    public int height() { return height; }
    public int frameCount() { return frames.size(); }
    public int delayMs(int i) { return frames.get(i).delayMs; }
    public FrameInfo frame(int i) { return frames.get(i); }

    /** The frame's colour table as opaque ARGB (local, else global, else empty). */
    public int[] palette(int i) {
        FrameInfo f = frames.get(i);
        if (f.localPalette != null) return f.localPalette;
        return global != null ? global : NO_PALETTE;
    }

    /**
     * Decodes frame {@code i}'s colour indices into {@code out} (row-major, display order, {@code w*h}).
     * Pixels missing from a short data stream get the transparent index (or 0).
     */
    public void decodeIndices(int i, byte[] out) throws IOException {
        FrameInfo f = frames.get(i);
        int total = f.w * f.h;
        if (out.length < total) throw new IllegalArgumentException("buffer too small");
        SourceIn in = new SourceIn(source, f.dataPos);
        int minCode = in.u8();
        byte[] stream = f.interlace ? new byte[total] : out;
        int got = lzw(new SubBlocks(in), minCode, stream, total);
        byte fill = (byte) Math.max(0, f.transparent);
        for (int p = got; p < total; p++) stream[p] = fill;
        if (f.interlace) deinterlace(stream, out, f.w, f.h);
    }

    private static void deinterlace(byte[] stream, byte[] out, int w, int h) {
        int row = 0;
        int[][] passes = {{0, 8}, {4, 8}, {2, 4}, {1, 2}};
        for (int[] p : passes) {
            for (int y = p[0]; y < h; y += p[1]) {
                System.arraycopy(stream, row * w, out, y * w, w);
                row++;
            }
        }
    }

    /** @return the number of pixels written */
    static int lzw(SubBlocks bits, int minCode, byte[] out, int total) throws IOException {
        int clear = 1 << minCode;
        int end = clear + 1;
        short[] prefix = new short[4096];
        byte[] suffix = new byte[4096];
        byte[] stack = new byte[4097];
        for (int c = 0; c < clear; c++) suffix[c] = (byte) c;
        int width = minCode + 1;
        int next = clear + 2;
        int prev = -1;
        int first = 0;
        int p = 0;
        while (p < total) {
            int code = bits.read(width);
            if (code < 0) break;
            if (code == clear) {
                width = minCode + 1;
                next = clear + 2;
                prev = -1;
                continue;
            }
            if (code == end) break;
            if (prev < 0) {
                if (code >= clear) throw new IOException("bad LZW code " + code);
                out[p++] = suffix[code];
                prev = code;
                first = code;
                continue;
            }
            int sp = 0;
            int c = code;
            if (code >= next) {
                if (code > next || next >= 4096) throw new IOException("bad LZW code " + code);
                stack[sp++] = (byte) first;
                c = prev;
            }
            while (c >= clear) {
                if (c == end || sp >= 4096) throw new IOException("bad LZW chain");
                stack[sp++] = suffix[c];
                c = prefix[c];
            }
            stack[sp++] = suffix[c];
            first = suffix[c] & 0xFF;
            if (next < 4096) {
                prefix[next] = (short) prev;
                suffix[next] = (byte) first;
                next++;
                if (next == (1 << width) && width < 12) width++;
            }
            while (sp > 0 && p < total) out[p++] = stack[--sp];
            prev = code;
        }
        return p;
    }

    /** Reads LSB-first codes across data sub-blocks. */
    static final class SubBlocks {
        private final GifParser.In in;
        private int left;
        private boolean done;
        private int acc, count;

        SubBlocks(GifParser.In in) { this.in = in; }

        /** @return the next code, or -1 when the data ends */
        int read(int width) throws IOException {
            while (count < width) {
                if (done) return -1;
                if (left == 0) {
                    left = in.u8();
                    if (left == 0) {
                        done = true;
                        return -1;
                    }
                }
                acc |= in.u8() << count;
                count += 8;
                left--;
            }
            int code = acc & ((1 << width) - 1);
            acc >>>= width;
            count -= width;
            return code;
        }
    }

    /** Buffered reader over a {@link SeekableSource}. */
    static final class SourceIn implements GifParser.In {
        private final SeekableSource src;
        private final byte[] buf = new byte[8192];
        private long bufStart;
        private int bufLen;
        private long pos;

        SourceIn(SeekableSource src, long pos) {
            this.src = src;
            this.pos = pos;
            this.bufStart = pos;
        }

        @Override public int u8() throws IOException {
            if (pos < bufStart || pos >= bufStart + bufLen) {
                bufStart = pos;
                bufLen = 0;
                int n = src.read(pos, buf, 0, buf.length);
                if (n <= 0) throw new EOFException();
                bufLen = n;
            }
            return buf[(int) (pos++ - bufStart)] & 0xFF;
        }

        @Override public long position() { return pos; }

        @Override public void skip(int n) throws IOException {
            if (n < 0) throw new IOException("bad skip");
            if (pos + n > src.size()) {
                pos = src.size();
                throw new EOFException();
            }
            pos += n;
        }
    }
}

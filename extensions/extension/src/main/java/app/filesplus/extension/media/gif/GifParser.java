package app.filesplus.extension.media.gif;

import java.io.EOFException;
import java.io.IOException;

/** Walks the block structure of a GIF (no pixel decoding). Shared by the decoder and the probe. */
final class GifParser {
    private GifParser() {}

    static final int MAX_SIDE = 4096;
    static final int MAX_FRAMES = 5000;
    /** Canvas pixels: the player keeps about four canvases, which must fit its 48 MiB budget. */
    static final int MAX_AREA = 2_500_000;

    static boolean sizeOk(int w, int h) {
        return w > 0 && h > 0 && w <= MAX_SIDE && h <= MAX_SIDE && (long) w * h <= MAX_AREA;
    }

    /** A byte source that knows its position. {@link #u8()} throws {@link EOFException} at the end. */
    interface In {
        int u8() throws IOException;
        long position();
        void skip(int n) throws IOException;
    }

    interface Listener {
        /** @return false to stop walking */
        boolean screen(int width, int height, int[] globalPalette) throws IOException;
        /** @return false to stop walking */
        boolean application(String id) throws IOException;
        /** @return false to stop walking */
        boolean image(int x, int y, int w, int h, boolean interlace, int[] localPalette,
                      int disposal, int transparent, int delayMs, long dataPos) throws IOException;
    }

    /** GIF delays of 0 or 1 hundredths are shown as 100 ms (like the app's Glide). */
    static int delayMs(int centiseconds) {
        return centiseconds <= 1 ? 100 : centiseconds * 10;
    }

    /**
     * Walks blocks until the trailer, a listener stop, or the end of the input. An end of input exactly where a
     * new block would start counts as the end (many files lack the trailer); an end inside a block throws.
     *
     * @param readPalettes false to skip colour tables without allocating them
     */
    static void walk(In in, Listener listener, boolean readPalettes) throws IOException {
        if (in.u8() != 'G' || in.u8() != 'I' || in.u8() != 'F' || in.u8() != '8') throw new IOException("not a GIF");
        int v = in.u8();
        if ((v != '7' && v != '9') || in.u8() != 'a') throw new IOException("not a GIF");
        int width = u16(in);
        int height = u16(in);
        int flags = in.u8();
        in.u8(); // background
        in.u8(); // aspect
        int[] global = (flags & 0x80) != 0 ? palette(in, 2 << (flags & 7), readPalettes) : null;
        if (!listener.screen(width, height, global)) return;

        int disposal = 0, transparent = -1, delay = 0;
        while (true) {
            int block;
            try {
                block = in.u8();
            } catch (EOFException end) {
                return;
            }
            if (block == 0x3B) return;
            if (block == 0x21) {
                int label = in.u8();
                if (label == 0xF9) {
                    int size = in.u8();
                    if (size < 4) throw new IOException("bad graphic control extension");
                    int f = in.u8();
                    delay = u16(in);
                    int t = in.u8();
                    in.skip(size - 4);
                    skipSubBlocks(in);
                    disposal = (f >> 2) & 7;
                    if (disposal > 3) disposal = 0;
                    transparent = (f & 1) != 0 ? t : -1;
                } else if (label == 0xFF) {
                    int size = in.u8();
                    StringBuilder id = new StringBuilder();
                    for (int i = 0; i < size; i++) id.append((char) in.u8());
                    skipSubBlocks(in);
                    if (!listener.application(id.toString())) return;
                } else {
                    skipSubBlocks(in);
                }
            } else if (block == 0x2C) {
                int x = u16(in), y = u16(in), w = u16(in), h = u16(in);
                int f = in.u8();
                if (w > MAX_SIDE || h > MAX_SIDE) throw new IOException("frame too large " + w + "x" + h);
                int[] local = (f & 0x80) != 0 ? palette(in, 2 << (f & 7), readPalettes) : null;
                long dataPos = in.position();
                int minCode = in.u8();
                if (minCode < 1 || minCode > 11) throw new IOException("bad LZW minimum code size " + minCode);
                skipSubBlocks(in);
                boolean more = listener.image(x, y, w, h, (f & 0x40) != 0, local, disposal, transparent,
                        delayMs(delay), dataPos);
                disposal = 0;
                transparent = -1;
                delay = 0;
                if (!more) return;
            } else {
                throw new IOException("bad block 0x" + Integer.toHexString(block));
            }
        }
    }

    static int u16(In in) throws IOException {
        int lo = in.u8();
        return lo | (in.u8() << 8);
    }

    private static int[] palette(In in, int size, boolean read) throws IOException {
        if (!read) {
            in.skip(size * 3);
            return null;
        }
        int[] colors = new int[size];
        for (int i = 0; i < size; i++) colors[i] = 0xFF000000 | (in.u8() << 16) | (in.u8() << 8) | in.u8();
        return colors;
    }

    static void skipSubBlocks(In in) throws IOException {
        int n;
        while ((n = in.u8()) != 0) in.skip(n);
    }
}

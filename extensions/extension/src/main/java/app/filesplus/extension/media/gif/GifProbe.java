package app.filesplus.extension.media.gif;

import java.io.EOFException;
import java.io.IOException;
import java.io.InputStream;

/** Decides whether a GIF plays as video. Reads only block headers, never pixels. */
public final class GifProbe {
    private GifProbe() {}

    public static final long MAX_BYTES = 100L * 1024 * 1024;
    static final int QUICK_BYTES = 64 * 1024;

    public static final class Result {
        public final boolean eligible;
        public final String reason;
        public final int width, height, frames;
        public final long durationMs;

        Result(boolean eligible, String reason, int width, int height, int frames, long durationMs) {
            this.eligible = eligible; this.reason = reason;
            this.width = width; this.height = height; this.frames = frames; this.durationMs = durationMs;
        }
    }

    /**
     * Fast check for the main thread: at most the first 64 KiB. True when the size is within limits and a second
     * image is found there, or when the window runs out after a loop extension (the worker's full check decides
     * then). A file that ends after one image is a still image, loop extension or not; anything unreadable is
     * false.
     */
    public static boolean quick(InputStream first64KiB, long fileSize) {
        if (fileSize <= 0 || fileSize > MAX_BYTES) return false;
        final boolean[] looped = {false};
        final int[] images = {0};
        try {
            GifParser.walk(new StreamIn(first64KiB, QUICK_BYTES), new GifParser.Listener() {
                @Override public boolean screen(int w, int h, int[] palette) {
                    return GifParser.sizeOk(w, h);
                }
                @Override public boolean application(String id) {
                    if ("NETSCAPE2.0".equals(id) || "ANIMEXTS1.0".equals(id)) looped[0] = true;
                    return true;
                }
                @Override public boolean image(int x, int y, int w, int h, boolean interlace, int[] local,
                                               int disposal, int transparent, int delayMs, long dataPos) {
                    images[0]++;
                    return images[0] < 2;
                }
            }, false);
        } catch (Throwable t) {
            // The window ended inside a block: a second image or a loop extension in a longer file is enough here.
            return images[0] >= 2 || (looped[0] && fileSize > QUICK_BYTES);
        }
        return images[0] >= 2;
    }

    /** Full eligibility check (all frame headers). Run off the main thread. */
    public static Result check(InputStream in, long fileSize) {
        if (fileSize > MAX_BYTES) return new Result(false, "larger than 100 MB", 0, 0, 0, 0);
        final int[] size = {0, 0};
        final int[] frames = {0};
        final long[] duration = {0};
        final String[] reject = {null};
        try {
            GifParser.walk(new StreamIn(in, Long.MAX_VALUE), new GifParser.Listener() {
                @Override public boolean screen(int w, int h, int[] palette) {
                    size[0] = w;
                    size[1] = h;
                    if (!GifParser.sizeOk(w, h)) {
                        reject[0] = "size " + w + "x" + h + " over the limit";
                        return false;
                    }
                    return true;
                }
                @Override public boolean application(String id) { return true; }
                @Override public boolean image(int x, int y, int w, int h, boolean interlace, int[] local,
                                               int disposal, int transparent, int delayMs, long dataPos) {
                    frames[0]++;
                    duration[0] += delayMs;
                    if (frames[0] > GifParser.MAX_FRAMES) {
                        reject[0] = "more than " + GifParser.MAX_FRAMES + " frames";
                        return false;
                    }
                    return true;
                }
            }, false);
        } catch (EOFException e) {
            return new Result(false, "truncated", size[0], size[1], frames[0], duration[0]);
        } catch (IOException e) {
            return new Result(false, String.valueOf(e.getMessage()), size[0], size[1], frames[0], duration[0]);
        } catch (java.util.concurrent.CancellationException cancelled) {
            throw cancelled; // the player session was released: not a verdict on the file
        } catch (Throwable t) {
            return new Result(false, "unreadable: " + t, size[0], size[1], frames[0], duration[0]);
        }
        if (reject[0] != null) return new Result(false, reject[0], size[0], size[1], frames[0], duration[0]);
        if (frames[0] < 2) return new Result(false, "single frame", size[0], size[1], frames[0], duration[0]);
        return new Result(true, "ok", size[0], size[1], frames[0], duration[0]);
    }

    /** Sequential reader with its own buffer and a byte limit; past the limit it reports the end. */
    static final class StreamIn implements GifParser.In {
        private final InputStream in;
        private final long limit;
        private final byte[] buf = new byte[8192];
        private int at, len;
        private long pos;

        StreamIn(InputStream in, long limit) {
            this.in = in;
            this.limit = limit;
        }

        private boolean fill() throws IOException {
            long room = limit - pos;
            if (room <= 0) return false;
            int n = in.read(buf, 0, (int) Math.min(buf.length, room));
            if (n <= 0) return false;
            at = 0;
            len = n;
            return true;
        }

        @Override public int u8() throws IOException {
            if (at >= len && !fill()) throw new EOFException();
            pos++;
            return buf[at++] & 0xFF;
        }

        @Override public long position() { return pos; }

        @Override public void skip(int n) throws IOException {
            while (n > 0) {
                if (at >= len && !fill()) throw new EOFException();
                int k = Math.min(n, len - at);
                at += k;
                pos += k;
                n -= k;
            }
        }
    }
}

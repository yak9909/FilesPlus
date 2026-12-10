package app.filesplus.extension.media.gif;

import java.io.IOException;
import java.util.Arrays;
import java.util.concurrent.CancellationException;

/**
 * Composes GIF frames (disposal 0-3, transparency, partial frames) on an ARGB canvas. Alpha is kept; the caller
 * draws over its background. For seeking it keeps "bases" — the canvas a frame is drawn on, after the previous
 * frame's disposal — every {@code interval} frames, as many as the byte budget allows.
 */
public final class GifCompositor {
    private final GifDecoder decoder;
    private final int sw, sh;
    private final long canvasBytes;
    private final int interval;
    private final int[][] bases;
    private int stored;

    private final int[] state;
    private int[] saved;
    private final byte[] indices;
    /** The frame drawn last on {@link #state}, or -1. */
    private int current = -1;
    private volatile boolean interrupted;

    public GifCompositor(GifDecoder decoder, long budgetBytes) {
        this.decoder = decoder;
        sw = decoder.width();
        sh = decoder.height();
        canvasBytes = 4L * sw * sh;
        int maxFrame = 0;
        for (int i = 0; i < decoder.frameCount(); i++) {
            GifDecoder.FrameInfo f = decoder.frame(i);
            maxFrame = Math.max(maxFrame, f.w * f.h);
        }
        state = new int[sw * sh];
        indices = new byte[maxFrame];
        long working = 2 * canvasBytes + maxFrame;
        long slots = Math.max(0, (budgetBytes - working) / Math.max(1, canvasBytes));
        int frames = decoder.frameCount();
        int n = 1;
        // Bases needed with interval n: frames n, 2n, ... below the count (frame 0's base is the empty canvas).
        while (n < frames && (frames - 1) / n > slots) n++;
        interval = n;
        bases = new int[(frames - 1) / n + 1][];
    }

    /** Writes frame {@code frame}'s composed canvas (row-major ARGB, alpha kept) into {@code out}. */
    public void render(int frame, int[] out) throws IOException {
        if (frame < 0 || frame >= decoder.frameCount()) throw new IndexOutOfBoundsException("frame " + frame);
        if (frame != current) {
            int start = (frame / interval) * interval;
            while (start > 0 && bases[start / interval] == null) start -= interval;
            if (!(current >= start && current < frame)) {
                current = -1;
                if (start == 0) Arrays.fill(state, 0); else System.arraycopy(bases[start / interval], 0, state, 0, state.length);
                draw(start);
            }
            for (int j = current + 1; j <= frame; j++) {
                checkInterrupt();
                dispose(j - 1);
                draw(j);
            }
        }
        System.arraycopy(state, 0, out, 0, state.length);
    }

    /** Makes a running (or the next) {@link #render} stop between frames with a CancellationException. */
    public void interrupt() {
        interrupted = true;
    }

    private void checkInterrupt() {
        if (interrupted) {
            interrupted = false;
            throw new CancellationException("GIF render interrupted");
        }
    }

    /** Bytes held by this compositor: working canvases plus stored bases. */
    public long retainedBytes() {
        long working = canvasBytes + (saved != null ? canvasBytes : 0) + indices.length;
        return working + (long) stored * canvasBytes;
    }

    /** Frames whose base is known without replaying (frame 0 counts). */
    public int checkpointCount() {
        return 1 + stored;
    }

    private void dispose(int j) {
        GifDecoder.FrameInfo f = decoder.frame(j);
        if (f.disposal == 2) {
            if (f.x >= sw) return;
            int x1 = Math.min(sw, f.x + f.w), y1 = Math.min(sh, f.y + f.h);
            for (int y = f.y; y < y1; y++) Arrays.fill(state, y * sw + f.x, y * sw + Math.max(f.x, x1), 0);
        } else if (f.disposal == 3 && saved != null) {
            System.arraycopy(saved, 0, state, 0, state.length);
        }
    }

    private void draw(int j) throws IOException {
        if (j > 0 && j % interval == 0 && bases[j / interval] == null) {
            bases[j / interval] = state.clone();
            stored++;
        }
        GifDecoder.FrameInfo f = decoder.frame(j);
        if (f.disposal == 3) {
            if (saved == null) saved = new int[state.length];
            System.arraycopy(state, 0, saved, 0, state.length);
        }
        decoder.decodeIndices(j, indices);
        int[] palette = decoder.palette(j);
        for (int y = 0; y < f.h; y++) {
            int cy = f.y + y;
            if (cy >= sh) break;
            for (int x = 0; x < f.w; x++) {
                int cx = f.x + x;
                if (cx >= sw) break;
                int v = indices[y * f.w + x] & 0xFF;
                if (v == f.transparent) continue;
                state[cy * sw + cx] = v < palette.length ? palette[v] : 0xFF000000;
            }
        }
        current = j;
    }
}

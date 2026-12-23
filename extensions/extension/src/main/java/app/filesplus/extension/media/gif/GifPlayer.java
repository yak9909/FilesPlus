package app.filesplus.extension.media.gif;

import android.content.Context;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.view.Surface;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import app.filesplus.extension.DiagLog;

import java.io.BufferedInputStream;
import java.io.FileInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.channels.Channels;
import java.nio.channels.FileChannel;

/**
 * Plays an animated GIF on the video page's own SurfaceView: decoding and drawing on a worker thread, a
 * monotonic clock with speed and seek, endless loop, transparency over black. Control methods are called on
 * the main thread by the generated player bridge.
 */
public final class GifPlayer implements SurfaceHolder.Callback {
    static final long BUDGET_BYTES = 48L * 1024 * 1024;
    private static final String TAG = "GifAsVideo";

    private final GifPlayerState state;
    private final SurfaceView view;
    private final String uri;
    private final Handler main = new Handler(Looper.getMainLooper());

    // Guarded by `this` (main thread writes, worker reads).
    private final GifClock clock = new GifClock();

    private HandlerThread thread;
    private Handler worker;
    private Session session;

    // Surface, guarded by surfaceLock; surfaceDestroyed waits for a running draw.
    private final Object surfaceLock = new Object();
    private SurfaceHolder holder;
    private boolean surfaceValid;
    private boolean callbackAdded;

    public GifPlayer(GifPlayerState.Host host, SurfaceView view, String uri) {
        this.state = new GifPlayerState(main::post, host);
        this.view = view;
        this.uri = uri;
    }

    // ---- control (main thread) ----

    /** Opens and prepares (again); the previous session is released first. */
    public void prepare() {
        release();
        // The page prepares the same player again after the screen comes back on; like a new player it starts
        // paused at 0 and the page then seeks and plays.
        synchronized (this) { clock.reset(); }
        int gen = state.begin();
        GifHooks.playerCreated();
        thread = new HandlerThread("FilesPlus-GIF");
        thread.start();
        worker = new Handler(thread.getLooper());
        Session s = new Session(gen);
        session = s;
        SurfaceHolder h = view.getHolder();
        synchronized (surfaceLock) {
            holder = h;
            Surface surface = h.getSurface();
            surfaceValid = surface != null && surface.isValid();
        }
        h.addCallback(this);
        callbackAdded = true;
        Context context = view.getContext().getApplicationContext();
        worker.post(() -> s.open(context));
    }

    public void release() {
        synchronized (this) { clock.pause(SystemClock.uptimeMillis()); }
        state.release();
        if (callbackAdded) {
            view.getHolder().removeCallback(this);
            callbackAdded = false;
        }
        Session s = session;
        session = null;
        if (s != null) {
            s.closed = true;
            s.interruptRender();
        }
        HandlerThread t = thread;
        thread = null;
        if (t != null) {
            Handler w = worker;
            w.removeCallbacksAndMessages(null);
            w.post(() -> {
                s.close();
                t.quit();
            });
        }
        worker = null;
        synchronized (surfaceLock) {
            holder = null;
            surfaceValid = false;
        }
    }

    public void play() {
        synchronized (this) { clock.play(SystemClock.uptimeMillis()); }
        state.play();
        kick();
    }

    public void pause() {
        synchronized (this) { clock.pause(SystemClock.uptimeMillis()); }
        state.pause();
        kick();
    }

    public void seekTo(long ms) {
        synchronized (this) { clock.seek(ms, SystemClock.uptimeMillis()); }
        kick();
    }

    public void setSpeed(float speed) {
        synchronized (this) { clock.setSpeed(speed, SystemClock.uptimeMillis()); }
        kick();
    }

    public synchronized float speed() { return clock.speed(); }

    public synchronized long positionMs() { return clock.positionMs(SystemClock.uptimeMillis()); }

    public synchronized long durationMs() { return clock.durationMs(); }

    private void kick() {
        Handler w = worker;
        Session s = session;
        if (w != null && s != null) {
            if (s.rendering) s.interruptRender();
            w.removeCallbacks(s.tick);
            w.post(s.tick);
        }
    }

    // ---- surface (main thread) ----

    @Override public void surfaceCreated(SurfaceHolder h) {
        synchronized (surfaceLock) {
            holder = h;
            surfaceValid = true;
        }
        Session s = session;
        if (s != null) s.dirty = true;
        kick();
    }

    @Override public void surfaceChanged(SurfaceHolder h, int format, int width, int height) {
        surfaceCreated(h);
    }

    @Override public void surfaceDestroyed(SurfaceHolder h) {
        synchronized (surfaceLock) {
            surfaceValid = false;
        }
    }

    // ---- worker ----

    private final class Session {
        final int gen;
        volatile boolean closed;
        volatile boolean dirty = true;
        volatile boolean rendering;
        volatile GifCompositor active;
        ParcelFileDescriptor pfd;
        FileChannel channel;
        GifCompositor compositor;
        GifTimeline timeline;
        Bitmap bitmap;
        int[] pixels;
        int shown = -1;
        final Paint paint = new Paint(Paint.FILTER_BITMAP_FLAG);
        final Runnable tick = this::tick;

        Session(int gen) { this.gen = gen; }

        void open(Context context) {
            try {
                pfd = context.getContentResolver().openFileDescriptor(Uri.parse(uri), "r");
                if (pfd == null) throw new IOException("no file descriptor");
                long size = pfd.getStatSize();
                channel = new FileInputStream(pfd.getFileDescriptor()).getChannel();
                channel.position(0);
                // Not closed: closing it would close the channel. pfd.close() releases the descriptor.
                // Every read checks `closed`, so leaving the page stops these walks over a large file early.
                java.util.function.BooleanSupplier cancelled = () -> closed;
                InputStream in = new BufferedInputStream(
                        GifCancel.stream(Channels.newInputStream(channel), cancelled), 65536);
                GifProbe.Result probe = GifProbe.check(in, size < 0 ? channel.size() : size);
                if (closed) return;
                if (!probe.eligible) throw new IOException("not playable: " + probe.reason);
                GifDecoder decoder = GifDecoder.open(GifCancel.source(new ChannelSource(channel), cancelled));
                if (closed) return; // before the large allocations below
                int w = decoder.width(), h = decoder.height();
                long frameBytes = 8L * w * h;
                compositor = new GifCompositor(decoder, Math.max(0, BUDGET_BYTES - frameBytes));
                active = compositor;
                int[] delays = new int[decoder.frameCount()];
                for (int i = 0; i < delays.length; i++) delays[i] = decoder.delayMs(i);
                timeline = new GifTimeline(delays);
                bitmap = Bitmap.createBitmap(w, h, Bitmap.Config.ARGB_8888);
                pixels = new int[w * h];
                synchronized (GifPlayer.this) {
                    // A released session must not touch the clock that prepare() has reset for the next one.
                    if (closed) return;
                    clock.setDuration(timeline.durationMs(), SystemClock.uptimeMillis());
                }
                DiagLog.i(TAG, "Prepared " + w + "x" + h + ", " + delays.length + " frames, "
                        + timeline.durationMs() + " ms, checkpoints for " + compositor.checkpointCount() + " frame(s)");
                state.prepared(gen, timeline.durationMs(), w, h);
                tick();
            } catch (java.util.concurrent.CancellationException released) {
                // The page released this session while it was opening; the posted close() frees what was taken.
            } catch (Throwable t) {
                if (closed) return; // a released session's error is nobody's business
                DiagLog.e(TAG, "Could not prepare the GIF", t);
                GifHooks.recordFailure(t);
                state.failed(gen, t);
            }
        }

        void tick() {
            if (closed || compositor == null) return;
            try {
                long now = SystemClock.uptimeMillis();
                long pos;
                long wait;
                synchronized (GifPlayer.this) {
                    pos = clock.positionMs(now);
                    int frame = timeline.frameAt(pos);
                    long next = frame + 1 < timeline.frameCount() ? timeline.startOf(frame + 1) : timeline.durationMs();
                    wait = clock.wallUntil(next, now);
                }
                int frame = timeline.frameAt(pos);
                if (frame != shown) {
                    rendering = true;
                    try {
                        compositor.render(frame, pixels);
                    } finally {
                        rendering = false;
                    }
                    bitmap.setPixels(pixels, 0, bitmap.getWidth(), 0, 0, bitmap.getWidth(), bitmap.getHeight());
                    shown = frame;
                    dirty = true;
                }
                if (dirty) draw();
                if (wait != Long.MAX_VALUE && !closed) {
                    Handler w = worker;
                    if (w != null) w.postDelayed(tick, Math.max(4, Math.min(wait, 1000)));
                }
            } catch (java.util.concurrent.CancellationException interrupted) {
                // A newer seek, play or release: start over with the current position.
                Handler w = worker;
                if (!closed && w != null) {
                    w.removeCallbacks(tick);
                    w.post(tick);
                }
            } catch (Throwable t) {
                DiagLog.e(TAG, "GIF playback failed", t);
                GifHooks.recordFailure(t);
                closed = true;
                state.failed(gen, t);
            }
        }

        void draw() {
            synchronized (surfaceLock) {
                if (!surfaceValid || holder == null || closed) return;
                Canvas canvas = null;
                try {
                    canvas = holder.lockHardwareCanvas();
                    if (canvas == null) return;
                    canvas.drawColor(Color.BLACK);
                    canvas.drawBitmap(bitmap, null, fit(canvas.getWidth(), canvas.getHeight()), paint);
                    dirty = false;
                } finally {
                    if (canvas != null) holder.unlockCanvasAndPost(canvas);
                }
            }
        }

        Rect fit(int cw, int ch) {
            int bw = bitmap.getWidth(), bh = bitmap.getHeight();
            if ((long) cw * bh > (long) ch * bw) {
                int w = (int) ((long) ch * bw / bh);
                return new Rect((cw - w) / 2, 0, (cw - w) / 2 + w, ch);
            }
            int h = (int) ((long) cw * bh / bw);
            return new Rect(0, (ch - h) / 2, cw, (ch - h) / 2 + h);
        }

        void interruptRender() {
            GifCompositor c = active;
            if (c != null) c.interrupt();
        }

        void close() {
            closed = true;
            if (bitmap != null) bitmap.recycle();
            bitmap = null;
            compositor = null;
            try { if (channel != null) channel.close(); } catch (IOException ignored) { }
            try { if (pfd != null) pfd.close(); } catch (IOException ignored) { }
        }
    }

    /** Positional reads through a FileChannel (thread-confined to the worker). */
    static final class ChannelSource implements GifDecoder.SeekableSource {
        private final FileChannel channel;

        ChannelSource(FileChannel channel) { this.channel = channel; }

        @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
            return channel.read(ByteBuffer.wrap(b, off, len), pos);
        }

        @Override public long size() throws IOException { return channel.size(); }
    }
}

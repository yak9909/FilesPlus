package app.filesplus.extension.media.vlc;

import android.content.Context;
import android.graphics.Rect;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.os.ParcelFileDescriptor;
import android.os.SystemClock;
import android.provider.DocumentsContract;
import android.view.SurfaceHolder;
import android.view.SurfaceView;

import app.filesplus.extension.DiagLog;
import app.filesplus.extension.smb.SmbReadFailures;
import app.filesplus.extension.smb.SmbRoots;

import org.videolan.libvlc.LibVLC;
import org.videolan.libvlc.Media;
import org.videolan.libvlc.MediaPlayer;
import org.videolan.libvlc.interfaces.IMedia;
import org.videolan.libvlc.interfaces.IVLCVout;

import java.io.EOFException;
import java.io.IOException;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;
import java.util.concurrent.Executor;
import java.util.concurrent.LinkedBlockingQueue;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

/**
 * Plays one file with libVLC on the video page's SurfaceView. Everything public is for the main thread; opening the
 * file and stopping libVLC, which can wait for the file or the picture output, happen on one worker thread per view, in
 * order: a new opening never meets the old one on the same Surface, and a stuck file holds up no other page.
 */
final class VlcPlayer implements SurfaceHolder.Callback {
    private static final String TAG = "Vlc";
    /**
     * How much libVLC reads before it shows anything, for files on the network. When a read takes longer than this,
     * libVLC 3 starts its decoder afresh and shows grey pictures up to the next key frame. Every start and seek
     * waits for as much, so no longer than needed.
     */
    private static final int NETWORK_CACHING_MS = 2_000;
    /** Main thread only. */
    private static final Map<SurfaceView, Executor> workers = new WeakHashMap<>();

    private final Handler main = new Handler(Looper.getMainLooper());
    private final VlcState state;
    private final SurfaceView view;
    private final String uri;
    /** The document id of a file on SMB, null for any other. */
    private final String remote;
    /** The last failure was the connection's, not libVLC's. */
    private boolean lost;
    private float volume = 1f;
    private final Executor worker;
    private Session session;

    static Executor worker(String name) {
        ThreadPoolExecutor one = new ThreadPoolExecutor(1, 1, 30, TimeUnit.SECONDS, new LinkedBlockingQueue<>(),
                task -> new Thread(task, name));
        one.allowCoreThreadTimeOut(true);
        return one;
    }

    VlcPlayer(VlcState.Host host, SurfaceView view, String uri) {
        this.state = new VlcState(host, SystemClock::elapsedRealtime);
        this.view = view;
        this.uri = uri;
        Uri parsed = Uri.parse(uri);
        this.remote = SmbRoots.isProviderUri(parsed, view.getContext()) ? DocumentsContract.getDocumentId(parsed) : null;
        this.worker = workers.computeIfAbsent(view, v -> worker("FilesPlus-VLC"));
    }

    void open(long positionMs, boolean play, float speed, float volume) {
        release();
        this.volume = volume;
        Session s = new Session();
        session = s;
        view.getHolder().addCallback(this);
        state.begin(positionMs, play, speed);
        Context context = view.getContext().getApplicationContext();
        worker.execute(() -> s.open(context));
    }

    void release() {
        Session s = session;
        session = null;
        if (s == null) return;
        view.getHolder().removeCallback(this);
        s.closed = true;
        if (s.started) {
            s.player.setEventListener(null);
            s.player.getVLCVout().detachViews();
        }
        worker.execute(s::close);
    }

    void play() {
        if (state.wantPlay(true)) reopen();
        else if (started()) session.play();
    }

    void pause() {
        state.wantPlay(false);
        if (started()) session.pause();
    }

    void seekTo(long ms) {
        if (state.seek(ms)) reopen();
        else if (started()) session.seek();
    }

    void setSpeed(float speed) {
        state.speed(speed);
        if (started()) session.player.setRate(speed);
    }

    void setVolume(float volume) {
        this.volume = volume;
        if (started()) session.volume();
    }

    float speed() { return state.speed(); }

    long positionMs() { return state.positionMs(); }

    boolean lostFile() { return lost; }

    boolean wantsPlay() { return state.wantsPlay(); }

    private boolean started() { return session != null && session.started; }

    private void reopen() {
        open(state.resumeMs(), state.wantsPlay(), state.speed(), volume);
    }

    // ---- surface ----

    @Override public void surfaceCreated(SurfaceHolder holder) {}

    @Override public void surfaceChanged(SurfaceHolder holder, int format, int width, int height) {
        try {
            if (started() && width > 0 && height > 0) session.player.getVLCVout().setWindowSize(width, height);
        } catch (Throwable t) {
            VlcHooks.hookError(t);
        }
    }

    @Override public void surfaceDestroyed(SurfaceHolder holder) {}

    // ----

    private final class Session {
        /** Set on the main thread, read by the worker. */
        volatile boolean closed;
        /** Main thread only. */
        boolean started;
        boolean paused;
        /** Playing without sound for a moment while the page is paused, to show the picture at a new position. */
        boolean peeking;
        // Made by the worker before `start` is posted, and closed by it after everything else.
        ParcelFileDescriptor file;
        Media media;
        MediaPlayer player;

        void open(Context context) {
            try {
                if (closed) return;
                LibVLC vlc = VlcLibrary.get(context);
                if (remote != null) SmbReadFailures.forget(remote);
                file = context.getContentResolver().openFileDescriptor(Uri.parse(uri), "r");
                if (file == null) throw new IOException("no file descriptor");
                media = new Media(vlc, file.getFileDescriptor());
                media.setHWDecoderEnabled(false, false);
                // To libVLC the descriptor is a local file.
                if (remote != null) media.addOption(":file-caching=" + NETWORK_CACHING_MS);
                player = new MediaPlayer(vlc);
                main.post(this::start);
            } catch (Throwable t) {
                main.post(() -> {
                    lost = remote != null && t instanceof IOException;
                    fail(t);
                });
            }
        }

        void start() {
            if (closed) return;
            try {
                long at = state.resumeMs();
                if (at > 0) media.addOption(String.format(Locale.ROOT, ":start-time=%.3f", at / 1000.0));
                if (!state.wantsPlay()) media.addOption(":start-paused");
                player.setMedia(media);
                player.setEventListener(this::event);
                IVLCVout output = player.getVLCVout();
                started = true;
                output.setVideoView(view);
                Rect frame = view.getHolder().getSurfaceFrame();
                if (frame.width() > 0 && frame.height() > 0) output.setWindowSize(frame.width(), frame.height());
                output.attachViews();
                player.play();
            } catch (Throwable t) {
                fail(t);
            }
        }

        void event(MediaPlayer.Event event) {
            if (closed) return;
            try {
                switch (event.type) {
                    case MediaPlayer.Event.Buffering:
                        state.buffering(event.getBuffering());
                        break;
                    case MediaPlayer.Event.Playing:
                        paused = false;
                        if (peeking) break;
                        volume();
                        if (state.speed() != 1f) player.setRate(state.speed());
                        if (!state.wantsPlay()) pause();
                        state.playing();
                        break;
                    case MediaPlayer.Event.Paused:
                        paused = true;
                        if (state.wantsPlay()) play();
                        state.paused();
                        break;
                    case MediaPlayer.Event.TimeChanged:
                        state.time(event.getTimeChanged());
                        if (peeking && !state.seeking()) {
                            peeking = false;
                            pause();
                            volume();
                        }
                        break;
                    case MediaPlayer.Event.LengthChanged:
                        state.length(event.getLengthChanged());
                        break;
                    case MediaPlayer.Event.Vout:
                    case MediaPlayer.Event.ESSelected:
                        size();
                        break;
                    case MediaPlayer.Event.EndReached:
                        if (remote != null && state.cutShort() && SmbReadFailures.pending(remote)) {
                            lost = true;
                            fail(new EOFException("The file could not be read to its end"));
                        } else {
                            state.ended();
                        }
                        break;
                    case MediaPlayer.Event.EncounteredError:
                        fail(new IOException("libVLC could not play the file"));
                        break;
                    default:
                }
            } catch (Throwable t) {
                VlcHooks.hookError(t);
            }
        }

        void play() {
            if (peeking) {
                peeking = false;
                volume();
                // Its Playing event may have come and gone.
                if (state.speed() != 1f) player.setRate(state.speed());
                state.playing();
            }
            player.play();
        }

        void seek() {
            player.setTime(state.resumeMs(), false);
            // A paused libVLC 3 seeks but keeps showing the old picture.
            if (!state.wantsPlay() && !peeking && paused) {
                peeking = true;
                player.setVolume(0);
                player.play();
            }
        }

        /** libVLC's pause is a switch: asking twice would start it again. */
        void pause() {
            if (paused) return;
            paused = true;
            player.pause();
        }

        void volume() {
            if (peeking) return;
            player.setVolume(Math.round(Math.max(0f, Math.min(1f, volume)) * 100));
        }

        void size() {
            IMedia.VideoTrack track = player.getCurrentVideoTrack();
            if (track == null || track.width <= 0 || track.height <= 0) return;
            int width = track.width;
            if (track.sarNum > 0 && track.sarDen > 0) width = (int) ((long) width * track.sarNum / track.sarDen);
            boolean turned = track.orientation >= IMedia.VideoTrack.Orientation.LeftTop;
            state.size(turned ? track.height : width, turned ? width : track.height);
        }

        void fail(Throwable t) {
            if (closed) return;
            DiagLog.e(TAG, "Playing with libVLC failed", t);
            release();
            state.failed(t);
        }

        /** Worker thread, after the views were detached. */
        void close() {
            try {
                if (media != null) {
                    IMedia.Stats stats = media.getStats();
                    if (stats != null) VlcHooks.played(stats.displayedPictures, stats.lostPictures);
                }
            } catch (Throwable t) {
                VlcHooks.hookError(t);
            }
            try {
                if (player != null) {
                    player.stop();
                    player.release();
                }
                if (media != null) media.release();
            } catch (Throwable t) {
                VlcHooks.hookError(t);
            }
            try {
                if (file != null) file.close();
            } catch (IOException ignored) {
                // Only read from.
            }
        }
    }
}

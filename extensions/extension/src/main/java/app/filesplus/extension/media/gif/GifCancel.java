package app.filesplus.extension.media.gif;

import java.io.FilterInputStream;
import java.io.IOException;
import java.io.InputStream;
import java.util.concurrent.CancellationException;
import java.util.function.BooleanSupplier;

/**
 * Reads that stop with a {@link CancellationException} once the player session is released, so leaving the page
 * stops the worker's walks over a large file at the next read instead of at the end of the file.
 */
public final class GifCancel {
    private GifCancel() {}

    public static InputStream stream(InputStream in, BooleanSupplier cancelled) {
        return new FilterInputStream(in) {
            @Override public int read() throws IOException {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                return super.read();
            }

            @Override public int read(byte[] b, int off, int len) throws IOException {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                return super.read(b, off, len);
            }

            @Override public long skip(long n) throws IOException {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                return super.skip(n);
            }
        };
    }

    public static GifDecoder.SeekableSource source(GifDecoder.SeekableSource src, BooleanSupplier cancelled) {
        return new GifDecoder.SeekableSource() {
            @Override public int read(long pos, byte[] b, int off, int len) throws IOException {
                if (cancelled.getAsBoolean()) throw new CancellationException();
                return src.read(pos, b, off, len);
            }

            @Override public long size() throws IOException { return src.size(); }
        };
    }
}

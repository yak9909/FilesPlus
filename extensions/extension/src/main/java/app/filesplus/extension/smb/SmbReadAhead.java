package app.filesplus.extension.smb;

import java.io.IOException;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.Map;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Reads one remote file for one file descriptor, in blocks. Blocks are kept in a cache shared by all readers, so a
 * player that closes and reopens the file for every seek finds what it had already read. While a file is read in
 * order, the next blocks are fetched in parallel, because one request at a time is limited by the network's delay.
 * No Android types here: the JVM tests run this class.
 *
 * <p>{@link #read} and {@link #close} belong to one thread; the fetches run on a shared pool.
 */
final class SmbReadAhead {
    static final int BLOCK = 128 * 1024;
    /** Reading ahead starts once this much was read in order: a look at a header fetches nothing extra. */
    static final int SEQUENTIAL_START = 64 * 1024;
    static final int MAX_AHEAD = 16;
    /** Few, so that on a slow network a jump does not wait long for blocks of the old place. */
    private static final int THREADS = 4;
    private static final long CACHE_IDLE_SEC = 120;

    /** An open remote file. Reads may come from several threads at once. */
    interface Source {
        /** Returns the bytes read, 0 or less at the end of the file. */
        int readAt(long offset, byte[] buffer, int start, int length) throws IOException;

        void close();
    }

    interface Opener {
        /** Opens the same file again; fails when it changed since the reader was created. */
        Source open() throws IOException;
    }

    // ---- shared state ----

    private static final ScheduledThreadPoolExecutor POOL = pool();
    static final Cache CACHE = new Cache(Math.max(8L << 20, Math.min(24L << 20, Runtime.getRuntime().maxMemory() / 10)));

    private static final AtomicLong HITS = new AtomicLong();
    private static final AtomicLong WAITS = new AtomicLong();
    private static final AtomicLong DIRECT = new AtomicLong();
    private static final AtomicLong AHEAD = new AtomicLong();
    private static final AtomicLong BYTES = new AtomicLong();
    private static int openReaders;
    private static ScheduledFuture<?> clearing;
    private static volatile String lastFirstRead = "-";

    private static ScheduledThreadPoolExecutor pool() {
        ScheduledThreadPoolExecutor pool = new ScheduledThreadPoolExecutor(THREADS, runnable -> {
            Thread thread = new Thread(runnable, "filesplus-smb-read");
            thread.setDaemon(true);
            return thread;
        });
        pool.setKeepAliveTime(30, TimeUnit.SECONDS);
        pool.allowCoreThreadTimeOut(true);
        pool.setRemoveOnCancelPolicy(true);
        return pool;
    }

    /** One line for the diagnostics page. */
    static String report() {
        return "Read-ahead: cached=" + HITS + " waited=" + WAITS + " direct=" + DIRECT + " ahead=" + AHEAD
                + " network=" + (BYTES.get() >> 10) + "KB cache=" + (CACHE.bytes() >> 10) + "KB"
                + "\nLast open to first data: " + lastFirstRead;
    }

    private static synchronized void readerOpened() {
        openReaders++;
        if (clearing != null) clearing.cancel(false);
        clearing = null;
    }

    private static synchronized void readerClosed() {
        if (--openReaders == 0) {
            clearing = POOL.schedule(() -> {
                synchronized (SmbReadAhead.class) {
                    if (openReaders == 0) CACHE.clear();
                }
            }, CACHE_IDLE_SEC, TimeUnit.SECONDS);
        }
    }

    /** Least recently used blocks of all files, up to a number of bytes. */
    static final class Cache {
        private final long capacity;
        private final LinkedHashMap<String, byte[]> blocks = new LinkedHashMap<>(64, 0.75f, true);
        private long bytes;

        Cache(long capacity) {
            this.capacity = capacity;
        }

        synchronized byte[] get(String key) {
            return blocks.get(key);
        }

        synchronized boolean contains(String key) {
            return blocks.containsKey(key);
        }

        synchronized void put(String key, byte[] data) {
            byte[] old = blocks.put(key, data);
            bytes += data.length - (old == null ? 0 : old.length);
            java.util.Iterator<Map.Entry<String, byte[]>> oldest = blocks.entrySet().iterator();
            while (bytes > capacity && oldest.hasNext()) {
                bytes -= oldest.next().getValue().length;
                oldest.remove();
            }
        }

        synchronized long bytes() {
            return bytes;
        }

        synchronized void clear() {
            blocks.clear();
            bytes = 0;
        }
    }

    // ---- one reader ----

    private final String file;
    private final long size;
    private final Opener opener;
    private final Cache cache;
    private final long created = System.nanoTime();
    private volatile Source source;

    /** Fetches that are queued or running, by block. Guarded by itself, like the fields of {@link Fetch}. */
    private final Map<Long, Fetch> fetches = new HashMap<>();
    private boolean closed;

    // Only the reading thread uses these.
    /** The end of what was read in order. */
    private long next = -1;
    private long inOrder;
    private boolean answered;

    /** file names this version of the file (connection, path, size, time, id): blocks are shared under it. */
    SmbReadAhead(String file, long size, Source source, Opener opener, Cache cache) {
        this.file = file;
        this.size = size;
        this.source = source;
        this.opener = opener;
        this.cache = cache;
        readerOpened();
    }

    private final class Fetch implements Runnable {
        final long index;
        boolean started;
        boolean dropped;
        boolean done;
        byte[] data;
        Source used;

        Fetch(long index) {
            this.index = index;
        }

        @Override
        public void run() {
            synchronized (fetches) {
                if (dropped) return;
                started = true;
                used = source;
            }
            byte[] loaded = null;
            try {
                loaded = load(used, index);
            } catch (Throwable ignored) {
                // The reader asks for the block itself when it gets there, and reports the failure then.
            }
            synchronized (fetches) {
                data = loaded;
                done = true;
                fetches.remove(index, this);
                fetches.notifyAll();
            }
        }
    }

    /** Copies up to length bytes at the offset; fewer only at the end of the file. */
    int read(long offset, byte[] data, int length) throws IOException {
        if (offset < 0 || offset >= size || length <= 0) return 0;
        int wanted = (int) Math.min(length, size - offset);
        plan(offset, wanted);
        int total = 0;
        while (total < wanted) {
            long at = offset + total;
            byte[] block = block(at / BLOCK);
            int from = (int) (at % BLOCK);
            int count = Math.min(wanted - total, block.length - from);
            if (count <= 0) break; // The file became shorter.
            System.arraycopy(block, from, data, total, count);
            total += count;
        }
        if (!answered) {
            answered = true;
            lastFirstRead = (System.nanoTime() - created) / 1_000_000 + "ms";
        }
        return total;
    }

    /** Queues the blocks after this read while the file is read in order; forgets them after a jump. */
    private void plan(long offset, int length) {
        // The kernel's own read-ahead may skip or repeat a little.
        boolean sequential = next >= 0 && offset >= next - BLOCK && offset <= next + BLOCK;
        // Only bytes not seen before count: reading a header again and again is not reading on.
        long end = offset + length;
        inOrder = sequential ? inOrder + Math.max(0, end - Math.max(offset, next)) : length;
        next = sequential ? Math.max(next, end) : end;
        long first = (next + BLOCK - 1) / BLOCK;
        long ahead = inOrder <= SEQUENTIAL_START ? 0 : Math.min(MAX_AHEAD, 2 * ((inOrder + BLOCK - 1) / BLOCK));
        long last = Math.min(first + ahead, (size + BLOCK - 1) / BLOCK);
        synchronized (fetches) {
            if (closed) return;
            if (!sequential) dropQueued();
            // The blocks of this read itself are fetched side by side with the ones after it.
            long begin = ahead == 0 ? first : offset / BLOCK;
            for (long index = begin; index < last; index++) {
                if (fetches.containsKey(index) || cache.contains(key(index))) continue;
                Fetch fetch = new Fetch(index);
                fetches.put(index, fetch);
                AHEAD.incrementAndGet();
                POOL.execute(fetch);
            }
        }
    }

    /** Called with the fetches locked. A running fetch ends by itself and its block stays useful. */
    private void dropQueued() {
        fetches.values().removeIf(fetch -> {
            if (fetch.started) return false;
            fetch.dropped = true;
            return true;
        });
    }

    private byte[] block(long index) throws IOException {
        byte[] cached = cache.get(key(index));
        if (cached != null) {
            HITS.incrementAndGet();
            return cached;
        }
        boolean lost = false;
        synchronized (fetches) {
            Fetch fetch = fetches.get(index);
            if (fetch != null && !fetch.started) {
                // Still behind other work: fetch it here instead.
                fetch.dropped = true;
                fetches.remove(index);
            } else if (fetch != null && fetch.used != source) {
                // Asked on a handle that was given up since: its answer may take a whole timeout.
                fetches.remove(index);
            } else if (fetch != null) {
                WAITS.incrementAndGet();
                try {
                    while (!fetch.done) fetches.wait();
                } catch (InterruptedException e) {
                    Thread.currentThread().interrupt();
                    throw new IOException("Interrupted", e);
                }
                if (fetch.data != null) return fetch.data;
                // It may have failed after a long timeout: asking the same handle again could cost another one.
                lost = fetch.used == source;
            }
        }
        // It may have arrived between the two looks above.
        cached = cache.get(key(index));
        if (cached != null) return cached;
        DIRECT.incrementAndGet();
        IOException failure = null;
        if (!lost) {
            try {
                return load(source, index);
            } catch (IOException e) {
                failure = e;
            }
        }
        // The server may have dropped the connection or the handle (long pause): once more on a new one.
        Source fresh;
        try {
            fresh = opener.open();
        } catch (IOException | RuntimeException e) {
            if (failure == null) throw e;
            failure.addSuppressed(e);
            throw failure;
        }
        Source old = source;
        source = fresh;
        // Closing asks the server, and a dead one answers only with a timeout.
        Thread closer = new Thread(old::close, "filesplus-smb-close");
        closer.setDaemon(true);
        try {
            closer.start();
        } catch (Throwable t) {
            // No memory for another thread: the file must still be closed.
            old.close();
        }
        return load(fresh, index);
    }

    private byte[] load(Source from, long index) throws IOException {
        long start = index * BLOCK;
        byte[] block = new byte[(int) Math.min(BLOCK, size - start)];
        int total = 0;
        while (total < block.length) {
            int count = from.readAt(start + total, block, total, block.length - total);
            if (count <= 0) break;
            total += count;
        }
        BYTES.addAndGet(total);
        // A short block means the file changed: hand out what there is, but do not keep it.
        if (total < block.length) return java.util.Arrays.copyOf(block, total);
        cache.put(key(index), block);
        return block;
    }

    private String key(long index) {
        return file + '\n' + index;
    }

    /** Closes the remote file. Blocks stay in the cache for the next reader. */
    void close() {
        synchronized (fetches) {
            if (closed) return;
            closed = true;
            dropQueued();
        }
        try {
            readerClosed();
        } finally {
            source.close();
        }
    }
}

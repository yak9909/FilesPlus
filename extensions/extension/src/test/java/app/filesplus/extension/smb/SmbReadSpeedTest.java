package app.filesplus.extension.smb;

import com.hierynomus.msdtyp.AccessMask;
import com.hierynomus.mssmb2.SMB2CreateDisposition;
import com.hierynomus.mssmb2.SMB2ShareAccess;
import com.hierynomus.security.bc.BCSecurityProvider;
import com.hierynomus.smbj.SMBClient;
import com.hierynomus.smbj.SmbConfig;
import com.hierynomus.smbj.auth.AuthenticationContext;
import com.hierynomus.smbj.auth.NtlmAuthenticator;
import com.hierynomus.smbj.connection.Connection;
import com.hierynomus.smbj.share.DiskShare;
import com.hierynomus.smbj.share.File;

import java.io.IOException;
import java.net.InetAddress;
import java.net.Socket;
import java.util.Arrays;
import java.util.EnumSet;

import javax.net.SocketFactory;

/**
 * Times the reads a player makes on a long AVI (header, index at the end, start of the data, a skip forward and one
 * back) against a real server: one request after the other as before, and through SmbReadAhead. Compares the bytes.
 * Args: host port share user password path.
 */
public final class SmbReadSpeedTest {
    private static final int K = 1024;

    /** The part of a reader the player sees. */
    private interface Fd {
        int read(long offset, byte[] data, int length) throws IOException;
        void close();
    }

    private interface Open {
        Fd open() throws IOException;
    }

    public static void main(String[] args) throws Exception {
        SmbConfig config = SmbConfig.builder().withAuthenticators(new NtlmAuthenticator.Factory())
                .withSecurityProvider(new BCSecurityProvider()).withSocketFactory(new NoDelay()).build();
        boolean ok;
        try (SMBClient client = new SMBClient(config);
             Connection connection = client.connect(args[0], Integer.parseInt(args[1]))) {
            DiskShare share = (DiskShare) connection.authenticate(new AuthenticationContext(args[3], args[4].toCharArray(), ""))
                    .connectShare(args[2]);
            String path = args[5];
            Open before = () -> {
                share.getFileInformation(path); // openDocument asked for the size first.
                File file = open(share, path);
                return new Fd() {
                    @Override public int read(long offset, byte[] data, int length) {
                        int total = 0;
                        while (total < length) {
                            int count = file.read(data, offset + total, total, length - total);
                            if (count <= 0) break;
                            total += count;
                        }
                        return total;
                    }
                    @Override public void close() { file.close(); }
                };
            };
            SmbReadAhead.Cache cache = new SmbReadAhead.Cache(24L << 20);
            Open after = () -> {
                File file = open(share, path);
                long size = file.getFileInformation().getStandardInformation().getEndOfFile();
                SmbReadAhead reader = new SmbReadAhead(path, size, new SmbReadAhead.Source() {
                    @Override public int readAt(long offset, byte[] buffer, int start, int length) throws IOException {
                        try {
                            return file.read(buffer, offset, start, length);
                        } catch (RuntimeException e) {
                            throw new IOException(e);
                        }
                    }
                    @Override public void close() { file.close(); }
                }, () -> { throw new IOException("no reopen"); }, cache);
                return new Fd() {
                    @Override public int read(long offset, byte[] data, int length) throws IOException {
                        return reader.read(offset, data, length);
                    }
                    @Override public void close() { reader.close(); }
                };
            };
            int[] a = run("before", before);
            int[] b = run("after ", after);
            ok = Arrays.equals(a, b);
            System.out.println((ok ? "PASS " : "FAIL ") + "same bytes");
        }
        System.exit(ok ? 0 : 1);
    }

    private static File open(DiskShare share, String path) {
        return share.openFile(path, EnumSet.of(AccessMask.GENERIC_READ), null, SMB2ShareAccess.ALL,
                SMB2CreateDisposition.FILE_OPEN, null);
    }

    /** The offsets and sizes come from a recording of the app playing the test AVI. */
    private static int[] run(String name, Open open) throws IOException {
        long start = System.nanoTime();
        int[] sums = new int[5];
        sums[0] = part(open, 0, 48 * K);
        sums[1] = part(open, 1_075_527_680L, 3_700_000);
        sums[2] = part(open, 8192, 320 * K);
        long opened = System.nanoTime();
        part(open, 8192 + 320 * K, 4096 * K); // Playing on.
        long played = System.nanoTime();
        sums[3] = part(open, 100_000_000L, 320 * K);
        long forward = System.nanoTime();
        sums[4] = part(open, 1_000_000L, 320 * K);
        long back = System.nanoTime();
        System.out.printf("%s start=%d ms, 4 MB in order=%d ms, skip forward=%d ms, skip back=%d ms%n", name,
                (opened - start) / 1_000_000, (played - opened) / 1_000_000, (forward - played) / 1_000_000,
                (back - forward) / 1_000_000);
        return sums;
    }

    private static int part(Open open, long offset, int length) throws IOException {
        Fd fd = open.open();
        byte[] all = new byte[length];
        byte[] piece = new byte[128 * K];
        int step = 4 * K;
        for (int at = 0; at < length; ) {
            int count = fd.read(offset + at, piece, Math.min(step, length - at));
            if (count <= 0) throw new IOException("ended at " + (offset + at));
            System.arraycopy(piece, 0, all, at, count);
            at += count;
            step = step == 4 * K ? 64 * K : 128 * K;
        }
        fd.close();
        return Arrays.hashCode(all);
    }

    private static final class NoDelay extends SocketFactory {
        private static Socket set(Socket socket) throws IOException {
            socket.setTcpNoDelay(true);
            return socket;
        }
        @Override public Socket createSocket(String h, int p) throws IOException { return set(new Socket(h, p)); }
        @Override public Socket createSocket(String h, int p, InetAddress l, int q) throws IOException { return set(new Socket(h, p, l, q)); }
        @Override public Socket createSocket(InetAddress h, int p) throws IOException { return set(new Socket(h, p)); }
        @Override public Socket createSocket(InetAddress h, int p, InetAddress l, int q) throws IOException { return set(new Socket(h, p, l, q)); }
    }
}

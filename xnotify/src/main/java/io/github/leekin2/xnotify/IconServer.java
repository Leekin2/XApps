package io.github.leekin2.xnotify;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.io.OutputStream;
import java.net.Inet4Address;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.NetworkInterface;
import java.net.ServerSocket;
import java.net.Socket;
import java.net.SocketTimeoutException;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.security.SecureRandom;
import java.util.ArrayDeque;
import java.util.Collections;
import java.util.Deque;
import java.util.Enumeration;
import java.util.concurrent.ArrayBlockingQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.RejectedExecutionException;
import java.util.concurrent.ScheduledFuture;
import java.util.concurrent.ScheduledThreadPoolExecutor;
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;
import javax.crypto.Mac;
import javax.crypto.spec.SecretKeySpec;

/**
 * Icons are too large for Xiaomi's notification link, so the phone serves them on the local
 * network for a few minutes. The tablet learns the address and a one-time key from the app list
 * and fetches the icons once. Only the icon list is served, and only for the right key.
 */
final class IconServer {
    private static final long LIFETIME_NS = TimeUnit.MINUTES.toNanos(10);
    private static final int CLIENT_READ_TIMEOUT_MS = 3_000;
    private static final int CLIENT_WRITE_TIMEOUT_MS = 15_000;
    private static final int CONNECT_TIMEOUT_MS = 5_000;
    private static final int FETCH_READ_TIMEOUT_MS = 15_000;
    private static final long FETCH_TOTAL_TIMEOUT_NS = TimeUnit.SECONDS.toNanos(30);
    private static final int MAX_TOKEN_LINE_BYTES = 128;
    private static final int MAX_HEADER_LINE_BYTES = 128;
    private static final String HMAC_ALG = "HmacSHA256";
    private static final String HMAC_HEADER_PREFIX = "HMAC-SHA256:";
    private static final int HMAC_BYTES = 32;
    static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ACTIVE_TOKENS = 4;
    private static final int MAX_WORKERS = 2;
    private static final int MAX_QUEUE = 4;
    private static final int MAX_CONSECUTIVE_ACCEPT_ERRORS = 20;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static final class TokenEntry {
        final byte[] token;
        final byte[] macKey;

        TokenEntry(byte[] token, byte[] macKey) {
            this.token = token;
            this.macKey = macKey;
        }
    }

    private static final class AuthorizedPayload {
        final byte[] body;
        final byte[] macKey;

        AuthorizedPayload(byte[] body, byte[] macKey) {
            this.body = body;
            this.macKey = macKey;
        }
    }

    private static ServerSocket server;
    private static String boundHost;
    private static final Deque<TokenEntry> tokens = new ArrayDeque<>(MAX_ACTIVE_TOKENS);
    private static byte[] payload;
    private static long expiresAtNanos;
    private static ThreadPoolExecutor workers;
    private static ScheduledThreadPoolExecutor writeWatchdog;

    /** Starts (or refreshes) serving and returns "host:port/token", or null without Wi-Fi. */
    static synchronized String serve(String icons) {
        String host = wifiAddress();
        if (host == null) return null;
        return serveOn(host, icons);
    }

    /** Package-private entrypoint for serving on a specific local IPv4 address (also used by tests). */
    static synchronized String serveOn(String host, String icons) {
        if (host == null || host.isEmpty() || icons == null || icons.isEmpty()) return null;
        byte[] bytes = icons.getBytes(StandardCharsets.UTF_8);
        if (bytes.length == 0 || bytes.length > MAX_PAYLOAD_BYTES) return null;
        byte[] raw = new byte[16];
        RANDOM.nextBytes(raw);
        String newToken = toHex(raw);
        byte[] macKey = new byte[HMAC_BYTES];
        RANDOM.nextBytes(macKey);
        String macHex = toHex(macKey);

        ServerSocket created = null;
        try {
            boolean expired = server != null && (expiresAtNanos - System.nanoTime()) <= 0L;
            if (server != null && (server.isClosed() || expired || !host.equals(boundHost))) {
                closeQuietly(server);
                server = null;
                boundHost = null;
                tokens.clear();
            }
            if (server == null || server.isClosed()) {
                created = new ServerSocket();
                created.bind(new InetSocketAddress(InetAddress.getByName(host), 0), 8);
                server = created;
                boundHost = host;
                ensureWorkers();
                expiresAtNanos = System.nanoTime() + LIFETIME_NS;
                ServerSocket current = server;
                Thread accept = new Thread(() -> acceptLoop(current), "xnotify-icons");
                accept.setDaemon(true);
                accept.start();
                created = null;
            } else {
                expiresAtNanos = System.nanoTime() + LIFETIME_NS;
            }
            payload = bytes;
            while (tokens.size() >= MAX_ACTIVE_TOKENS) tokens.removeFirst();
            tokens.addLast(new TokenEntry(newToken.getBytes(StandardCharsets.US_ASCII), macKey));
            return host + ":" + server.getLocalPort() + "/" + newToken + "#" + macHex;
        } catch (Exception e) {
            closeQuietly(created);
            return null;
        }
    }

    /** Stops the server and releases all buffered icon payloads and tokens. */
    static synchronized void shutdown() {
        ServerSocket current = server;
        server = null;
        boundHost = null;
        payload = null;
        tokens.clear();
        expiresAtNanos = 0L;
        ThreadPoolExecutor pool = workers;
        workers = null;
        ScheduledThreadPoolExecutor wd = writeWatchdog;
        writeWatchdog = null;
        closeQuietly(current);
        if (pool != null) pool.shutdownNow();
        if (wd != null) wd.shutdownNow();
    }

    private static void ensureWorkers() {
        if (workers == null || workers.isShutdown()) {
            workers = new ThreadPoolExecutor(
                    MAX_WORKERS,
                    MAX_WORKERS,
                    5L,
                    TimeUnit.SECONDS,
                    new ArrayBlockingQueue<>(MAX_QUEUE),
                    r -> {
                        Thread t = new Thread(r, "xnotify-icons-worker");
                        t.setDaemon(true);
                        return t;
                    },
                    new ThreadPoolExecutor.AbortPolicy());
            workers.allowCoreThreadTimeOut(true);
        }
        if (writeWatchdog == null || writeWatchdog.isShutdown()) {
            ScheduledThreadPoolExecutor wd = new ScheduledThreadPoolExecutor(1, r -> {
                Thread t = new Thread(r, "xnotify-icons-watchdog");
                t.setDaemon(true);
                return t;
            });
            wd.setRemoveOnCancelPolicy(true);
            wd.setKeepAliveTime(5L, TimeUnit.SECONDS);
            wd.allowCoreThreadTimeOut(true);
            writeWatchdog = wd;
        }
    }

    private static void detachServerLocked(ServerSocket socket, ThreadPoolExecutor[] poolOut,
            ScheduledThreadPoolExecutor[] wdOut) {
        if (server == socket) {
            server = null;
            boundHost = null;
            payload = null;
            tokens.clear();
            expiresAtNanos = 0L;
            poolOut[0] = workers;
            workers = null;
            wdOut[0] = writeWatchdog;
            writeWatchdog = null;
        }
    }

    private static void acceptLoop(ServerSocket socket) {
        ThreadPoolExecutor[] poolToStop = new ThreadPoolExecutor[1];
        ScheduledThreadPoolExecutor[] wdToStop = new ScheduledThreadPoolExecutor[1];
        int consecutiveIoErrors = 0;
        try {
            while (!socket.isClosed()) {
                long remainingMs;
                synchronized (IconServer.class) {
                    if (server != socket) break;
                    long remainingNs = expiresAtNanos - System.nanoTime();
                    if (remainingNs <= 0L) {
                        // Atomically detach before releasing the lock so serveOn() can never
                        // reuse a socket that acceptLoop is about to close (eliminates TOCTOU).
                        detachServerLocked(socket, poolToStop, wdToStop);
                        break;
                    }
                    remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs));
                }
                try {
                    socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, remainingMs));
                    Socket client = socket.accept();
                    consecutiveIoErrors = 0;
                    ExecutorService pool;
                    synchronized (IconServer.class) {
                        pool = server == socket ? workers : null;
                    }
                    if (pool == null) {
                        closeQuietly(client);
                        break;
                    }
                    try {
                        pool.execute(() -> handleClient(socket, client));
                    } catch (RejectedExecutionException busy) {
                        closeQuietly(client);
                    }
                } catch (SocketTimeoutException idle) {
                    consecutiveIoErrors = 0;
                    // Re-check absolute deadline on the next iteration (serve() may have extended it).
                } catch (IOException e) {
                    if (socket.isClosed()) break;
                    consecutiveIoErrors++;
                    if (consecutiveIoErrors >= MAX_CONSECUTIVE_ACCEPT_ERRORS) break;
                    long backoffMs = Math.min(2_000L, 50L << Math.min(consecutiveIoErrors - 1, 5));
                    try {
                        Thread.sleep(backoffMs);
                    } catch (InterruptedException interrupted) {
                        Thread.currentThread().interrupt();
                        break;
                    }
                } catch (Exception ignored) { }
            }
        } finally {
            synchronized (IconServer.class) {
                detachServerLocked(socket, poolToStop, wdToStop);
            }
            closeQuietly(socket);
            if (poolToStop[0] != null) poolToStop[0].shutdown();
            if (wdToStop[0] != null) wdToStop[0].shutdown();
        }
    }

    private static void handleClient(ServerSocket owner, Socket client) {
        ScheduledFuture<?> watchdog = null;
        try (Socket c = client) {
            c.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
            byte[] asked = readBoundedLine(c, c.getInputStream(), MAX_TOKEN_LINE_BYTES,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLIENT_READ_TIMEOUT_MS), CLIENT_READ_TIMEOUT_MS);
            if (asked == null || asked.length == 0) return;
            AuthorizedPayload auth = authorize(owner, asked);
            if (auth != null) {
                byte[] mac = hmacSha256(auth.macKey, auth.body);
                if (mac == null) return;
                c.setSoTimeout(CLIENT_WRITE_TIMEOUT_MS);
                watchdog = scheduleWriteTimeout(c);
                if (watchdog == null) return;
                OutputStream out = c.getOutputStream();
                out.write((HMAC_HEADER_PREFIX + toHex(mac) + "\n").getBytes(StandardCharsets.US_ASCII));
                out.write(auth.body);
                out.flush();
            }
        } catch (Exception ignored) {
        } finally {
            if (watchdog != null) watchdog.cancel(false);
        }
    }

    private static ScheduledFuture<?> scheduleWriteTimeout(Socket client) {
        ScheduledThreadPoolExecutor wd;
        synchronized (IconServer.class) {
            wd = writeWatchdog;
        }
        if (wd == null || wd.isShutdown() || wd.isTerminating() || wd.isTerminated()) return null;
        try {
            return wd.schedule(() -> closeQuietly(client), CLIENT_WRITE_TIMEOUT_MS, TimeUnit.MILLISECONDS);
        } catch (RejectedExecutionException ignored) {
            return null;
        }
    }

    private static AuthorizedPayload authorize(ServerSocket owner, byte[] asked) {
        synchronized (IconServer.class) {
            if (server != owner || payload == null || System.nanoTime() - expiresAtNanos > 0L) return null;
            TokenEntry matched = null;
            for (TokenEntry candidate : tokens) {
                if (MessageDigest.isEqual(candidate.token, asked)) matched = candidate;
            }
            if (matched == null) return null;
            tokens.removeFirstOccurrence(matched);
            return new AuthorizedPayload(payload, matched.macKey);
        }
    }

    /** Reads a single LF/CRLF-terminated line up to {@code maxBytes} within {@code deadlineNanos}; returns null if exceeded or empty. */
    private static byte[] readBoundedLine(Socket socket, InputStream in, int maxBytes, long deadlineNanos, int maxReadTimeoutMs) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int lastTimeoutMs = -1;
        int b;
        while (true) {
            long remainingNs = deadlineNanos - System.nanoTime();
            if (remainingNs <= 0L) return null;
            int timeoutMs = (int) Math.min(maxReadTimeoutMs, Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
            if (lastTimeoutMs < 0 || Math.abs(lastTimeoutMs - timeoutMs) >= 100 || timeoutMs < lastTimeoutMs && timeoutMs <= 100) {
                socket.setSoTimeout(timeoutMs);
                lastTimeoutMs = timeoutMs;
            }
            b = in.read();
            if (b == -1 || b == '\n') break;
            if (buf.size() >= maxBytes) return null;
            buf.write(b);
        }
        byte[] raw = buf.toByteArray();
        int len = raw.length;
        if (len > 0 && raw[len - 1] == '\r') len--;
        if (len == 0) return null;
        if (len == raw.length) return raw;
        byte[] trimmed = new byte[len];
        System.arraycopy(raw, 0, trimmed, 0, len);
        return trimmed;
    }

    /** Fetches the icons from "host:port/token#hmacKey" on the local LAN; null on any failure. */
    static String fetch(String address) {
        return fetch(address, false);
    }

    /** Package-private fetch allowing loopback for unit tests. */
    static String fetch(String address, boolean allowLoopback) {
        if (address == null || address.isEmpty()) return null;
        try {
            int slash = address.indexOf('/');
            if (slash <= 0 || slash >= address.length() - 1) return null;
            int colon = address.lastIndexOf(':', slash);
            if (colon <= 0 || colon >= slash - 1) return null;
            int hash = address.indexOf('#', slash + 1);
            if (hash <= slash + 1 || hash >= address.length() - 1) return null;
            String host = address.substring(0, colon);
            byte[] ipv4 = parseIpv4(host);
            if (ipv4 == null) return null;
            InetAddress addr = InetAddress.getByAddress(ipv4);
            if (addr.isLinkLocalAddress()) return null;
            if (!addr.isSiteLocalAddress() && !(allowLoopback && addr.isLoopbackAddress())) {
                return null;
            }
            int port = Integer.parseInt(address.substring(colon + 1, slash));
            if (port < 1024 || port > 65535) return null;
            String key = address.substring(slash + 1, hash);
            if (!isValidToken(key)) return null;
            byte[] macKey = parseHex(address.substring(hash + 1), HMAC_BYTES);
            if (macKey == null) return null;

            long deadline = System.nanoTime() + FETCH_TOTAL_TIMEOUT_NS;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(FETCH_READ_TIMEOUT_MS);
                OutputStream out = socket.getOutputStream();
                out.write((key + "\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                try { socket.shutdownOutput(); } catch (IOException ignored) { }

                InputStream in = socket.getInputStream();
                byte[] headerBytes = readBoundedLine(socket, in, MAX_HEADER_LINE_BYTES, deadline, FETCH_READ_TIMEOUT_MS);
                if (headerBytes == null) return null;
                String header = new String(headerBytes, StandardCharsets.US_ASCII);
                if (!header.startsWith(HMAC_HEADER_PREFIX)) return null;
                byte[] expectedMac = parseHex(header.substring(HMAC_HEADER_PREFIX.length()), HMAC_BYTES);
                if (expectedMac == null) return null;

                ByteArrayOutputStream body = new ByteArrayOutputStream();
                byte[] buf = new byte[16384];
                int total = 0;
                while (true) {
                    long remainingNs = deadline - System.nanoTime();
                    if (remainingNs <= 0L) return null;
                    int timeoutMs = (int) Math.min(FETCH_READ_TIMEOUT_MS,
                            Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs)));
                    socket.setSoTimeout(timeoutMs);
                    int n = in.read(buf);
                    if (n < 0) break;
                    if (n == 0) continue;
                    total += n;
                    if (total > MAX_PAYLOAD_BYTES) return null;
                    body.write(buf, 0, n);
                }
                if (body.size() == 0) return null;
                byte[] payloadBytes = body.toByteArray();
                byte[] actualMac = hmacSha256(macKey, payloadBytes);
                if (actualMac == null || !MessageDigest.isEqual(expectedMac, actualMac)) return null;
                return new String(payloadBytes, StandardCharsets.UTF_8);
            }
        } catch (Exception e) {
            return null;
        }
    }

    private static byte[] hmacSha256(byte[] key, byte[] data) {
        if (key == null || data == null) return null;
        try {
            Mac mac = Mac.getInstance(HMAC_ALG);
            mac.init(new SecretKeySpec(key, HMAC_ALG));
            return mac.doFinal(data);
        } catch (Exception e) {
            return null;
        }
    }

    private static String toHex(byte[] bytes) {
        StringBuilder sb = new StringBuilder(bytes.length * 2);
        for (byte b : bytes) {
            int v = b & 0xff;
            sb.append(Character.forDigit(v >>> 4, 16));
            sb.append(Character.forDigit(v & 0x0f, 16));
        }
        return sb.toString();
    }

    private static byte[] parseHex(String hex, int expectedBytes) {
        if (hex == null || hex.length() != expectedBytes * 2) return null;
        byte[] out = new byte[expectedBytes];
        for (int i = 0; i < expectedBytes; i++) {
            int hi = Character.digit(hex.charAt(i * 2), 16);
            int lo = Character.digit(hex.charAt(i * 2 + 1), 16);
            if (hi < 0 || lo < 0) return null;
            out[i] = (byte) ((hi << 4) | lo);
        }
        return out;
    }

    /** Parses a strict dotted-decimal IPv4 literal without triggering DNS resolution. */
    static byte[] parseIpv4(String host) {
        if (host == null || host.length() < 7 || host.length() > 15) return null;
        byte[] out = new byte[4];
        int part = 0, val = 0, digits = 0;
        for (int i = 0; i < host.length(); i++) {
            char c = host.charAt(i);
            if (c >= '0' && c <= '9') {
                if (digits > 0 && val == 0) return null; // reject ambiguous leading zeros
                val = val * 10 + (c - '0');
                if (val > 255) return null;
                digits++;
            } else if (c == '.') {
                if (digits == 0 || part >= 3) return null;
                out[part++] = (byte) val;
                val = 0;
                digits = 0;
            } else {
                return null;
            }
        }
        if (digits == 0 || part != 3) return null;
        out[3] = (byte) val;
        return out;
    }

    private static boolean isValidToken(String key) {
        if (key == null || key.isEmpty() || key.length() > 64) return false;
        for (int i = 0; i < key.length(); i++) {
            char c = key.charAt(i);
            boolean alnum = (c >= '0' && c <= '9') || (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z');
            if (!alnum) return false;
        }
        return true;
    }

    private static void closeQuietly(java.io.Closeable c) {
        if (c == null) return;
        try { c.close(); } catch (Exception ignored) { }
    }

    private static String wifiAddress() {
        try {
            Enumeration<NetworkInterface> nifs = NetworkInterface.getNetworkInterfaces();
            if (nifs == null) return null;
            for (NetworkInterface nif : Collections.list(nifs)) {
                if (!nif.isUp() || nif.isLoopback() || !nif.getName().startsWith("wlan")) continue;
                for (InetAddress a : Collections.list(nif.getInetAddresses()))
                    if (a instanceof Inet4Address && a.isSiteLocalAddress()) return a.getHostAddress();
            }
        } catch (Exception ignored) { }
        return null;
    }

    private IconServer() { }
}

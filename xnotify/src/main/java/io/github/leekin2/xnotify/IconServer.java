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
import java.util.concurrent.ThreadPoolExecutor;
import java.util.concurrent.TimeUnit;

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
    static final int MAX_PAYLOAD_BYTES = 16 * 1024 * 1024;
    private static final int MAX_ACTIVE_TOKENS = 4;
    private static final int MAX_WORKERS = 2;
    private static final int MAX_QUEUE = 4;
    private static final SecureRandom RANDOM = new SecureRandom();

    private static ServerSocket server;
    private static String boundHost;
    private static final Deque<byte[]> tokens = new ArrayDeque<>(MAX_ACTIVE_TOKENS);
    private static byte[] payload;
    private static long expiresAtNanos;
    private static ThreadPoolExecutor workers;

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
        StringBuilder t = new StringBuilder(32);
        for (byte b : raw) t.append(String.format("%02x", b));
        String newToken = t.toString();

        ServerSocket created = null;
        try {
            if (server != null && !server.isClosed() && !host.equals(boundHost)) {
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
                ServerSocket current = server;
                Thread accept = new Thread(() -> acceptLoop(current), "xnotify-icons");
                accept.setDaemon(true);
                accept.start();
                created = null;
            }
            payload = bytes;
            while (tokens.size() >= MAX_ACTIVE_TOKENS) tokens.removeFirst();
            tokens.addLast(newToken.getBytes(StandardCharsets.US_ASCII));
            expiresAtNanos = System.nanoTime() + LIFETIME_NS;
            return host + ":" + server.getLocalPort() + "/" + newToken;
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
        closeQuietly(current);
        if (pool != null) pool.shutdownNow();
    }

    private static void ensureWorkers() {
        if (workers != null && !workers.isShutdown()) return;
        workers = new ThreadPoolExecutor(
                0,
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
    }

    private static void acceptLoop(ServerSocket socket) {
        try {
            while (!socket.isClosed()) {
                long remainingMs;
                synchronized (IconServer.class) {
                    if (server != socket) break;
                    long remainingNs = expiresAtNanos - System.nanoTime();
                    if (remainingNs <= 0L) break;
                    remainingMs = Math.max(1L, TimeUnit.NANOSECONDS.toMillis(remainingNs));
                }
                try {
                    socket.setSoTimeout((int) Math.min(Integer.MAX_VALUE, remainingMs));
                    Socket client = socket.accept();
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
                    // Re-check absolute deadline on the next iteration (serve() may have extended it).
                } catch (IOException e) {
                    if (socket.isClosed()) break;
                } catch (Exception ignored) { }
            }
        } finally {
            closeQuietly(socket);
            synchronized (IconServer.class) {
                if (server == socket) {
                    server = null;
                    boundHost = null;
                    payload = null;
                    tokens.clear();
                    expiresAtNanos = 0L;
                    if (workers != null) {
                        workers.shutdown();
                        workers = null;
                    }
                }
            }
        }
    }

    private static void handleClient(ServerSocket owner, Socket client) {
        try (Socket c = client) {
            c.setSoTimeout(CLIENT_READ_TIMEOUT_MS);
            byte[] asked = readBoundedLine(c, c.getInputStream(), MAX_TOKEN_LINE_BYTES,
                    System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(CLIENT_READ_TIMEOUT_MS));
            if (asked == null || asked.length == 0) return;
            byte[] body = authorize(owner, asked);
            if (body != null) {
                c.setSoTimeout(CLIENT_WRITE_TIMEOUT_MS);
                OutputStream out = c.getOutputStream();
                out.write(body);
                out.flush();
            }
        } catch (Exception ignored) { }
    }

    private static byte[] authorize(ServerSocket owner, byte[] asked) {
        synchronized (IconServer.class) {
            if (server != owner || payload == null || System.nanoTime() > expiresAtNanos) return null;
            boolean matched = false;
            for (byte[] candidate : tokens) {
                if (MessageDigest.isEqual(candidate, asked)) matched = true;
            }
            return matched ? payload : null;
        }
    }

    /** Reads a single LF/CRLF-terminated line up to {@code maxBytes} within {@code deadlineNanos}; returns null if exceeded or empty. */
    private static byte[] readBoundedLine(Socket socket, InputStream in, int maxBytes, long deadlineNanos) throws IOException {
        ByteArrayOutputStream buf = new ByteArrayOutputStream(64);
        int b;
        while (true) {
            long remainingMs = TimeUnit.NANOSECONDS.toMillis(deadlineNanos - System.nanoTime());
            if (remainingMs <= 0L) return null;
            socket.setSoTimeout((int) Math.min(CLIENT_READ_TIMEOUT_MS, Math.max(1L, remainingMs)));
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

    /** Fetches the icons from "host:port/token" on the local LAN; null on any failure. */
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
            String host = address.substring(0, colon);
            byte[] ipv4 = parseIpv4(host);
            if (ipv4 == null) return null;
            InetAddress addr = InetAddress.getByAddress(ipv4);
            if (!addr.isSiteLocalAddress() && !addr.isLinkLocalAddress()
                    && !(allowLoopback && addr.isLoopbackAddress())) {
                return null;
            }
            int port = Integer.parseInt(address.substring(colon + 1, slash));
            if (port < 1 || port > 65535) return null;
            String key = address.substring(slash + 1);
            if (!isValidToken(key)) return null;

            long deadline = System.nanoTime() + FETCH_TOTAL_TIMEOUT_NS;
            try (Socket socket = new Socket()) {
                socket.connect(new InetSocketAddress(addr, port), CONNECT_TIMEOUT_MS);
                socket.setSoTimeout(FETCH_READ_TIMEOUT_MS);
                OutputStream out = socket.getOutputStream();
                out.write((key + "\n").getBytes(StandardCharsets.US_ASCII));
                out.flush();
                try { socket.shutdownOutput(); } catch (IOException ignored) { }

                InputStream in = socket.getInputStream();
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
                return body.size() == 0 ? null : body.toString(StandardCharsets.UTF_8.name());
            }
        } catch (Exception e) {
            return null;
        }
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

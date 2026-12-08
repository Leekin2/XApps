package io.github.leekin2.xnotify;

import java.io.OutputStream;
import java.net.InetAddress;
import java.net.InetSocketAddress;
import java.net.ServerSocket;
import java.net.Socket;
import java.util.Arrays;

/** Pure-Java tests for IconServer protocol validation, DoS protections, multi-token serving and shutdown. */
public final class IconServerTest {
    public static void main(String[] args) throws Exception {
        try {
            testIpv4Parsing();
            testServeFetchAndSecurity();
            testSingleUseTokenConsumption();
            testMultiTokenAndEviction();
            testOversizedRequestLineRejected();
            testOversizedResponseRejected();
            testShutdownReleasesServer();
        } finally {
            IconServer.shutdown();
        }
        System.out.println("IconServer tests passed");
    }

    private static void testIpv4Parsing() {
        check(Arrays.equals(IconServer.parseIpv4("192.168.1.42"), new byte[]{(byte) 192, (byte) 168, 1, 42}));
        check(Arrays.equals(IconServer.parseIpv4("10.0.0.1"), new byte[]{10, 0, 0, 1}));
        check(Arrays.equals(IconServer.parseIpv4("127.0.0.1"), new byte[]{127, 0, 0, 1}));
        check(IconServer.parseIpv4(null) == null);
        check(IconServer.parseIpv4("") == null);
        check(IconServer.parseIpv4("example.com") == null);
        check(IconServer.parseIpv4("01.2.3.4") == null);
        check(IconServer.parseIpv4("256.0.0.1") == null);
        check(IconServer.parseIpv4("1.2.3") == null);
        check(IconServer.parseIpv4("1.2.3.4.5") == null);
        check(IconServer.parseIpv4("192.168.1.1 ") == null);
    }

    private static void testServeFetchAndSecurity() {
        check(IconServer.serveOn("127.0.0.1", "") == null);
        check(IconServer.serveOn("127.0.0.1", null) == null);

        String sample = "com.example.chat\tQUJDRA==\ncom.example.mail\tRVZHSA==\n";
        String addr = IconServer.serveOn("127.0.0.1", sample);
        check(addr != null && addr.startsWith("127.0.0.1:"));

        // Production fetch() must reject loopback, public IPs, DNS hostnames, invalid ports, and bad tokens.
        check(IconServer.fetch(addr) == null);
        check(IconServer.fetch("8.8.8.8:8080/deadbeef") == null);
        check(IconServer.fetch("localhost:8080/deadbeef") == null);
        check(IconServer.fetch("192.168.1.1:0/deadbeef") == null);
        check(IconServer.fetch("192.168.1.1:70000/deadbeef") == null);
        check(IconServer.fetch("192.168.1.1:8080/bad\ntoken") == null);
        check(IconServer.fetch(null) == null);

        // Valid loopback test fetch succeeds and returns exact payload.
        check(sample.equals(IconServer.fetch(addr, true)));

        // Wrong token fails cleanly.
        int slash = addr.indexOf('/');
        String wrongAddr = addr.substring(0, slash + 1) + "00000000000000000000000000000000";
        check(IconServer.fetch(wrongAddr, true) == null);
    }

    private static void testSingleUseTokenConsumption() {
        String sample = "com.example.once\tT05DRQ==\n";
        String addr1 = IconServer.serveOn("127.0.0.1", sample);
        String addr2 = IconServer.serveOn("127.0.0.1", sample);
        check(addr1 != null && addr2 != null);

        // First fetch consumes addr1; immediate replay with the exact same token must fail.
        check(sample.equals(IconServer.fetch(addr1, true)));
        check(IconServer.fetch(addr1, true) == null);

        // Second distinct token remains valid once, then is also consumed.
        check(sample.equals(IconServer.fetch(addr2, true)));
        check(IconServer.fetch(addr2, true) == null);
    }

    private static void testMultiTokenAndEviction() {
        String a1 = IconServer.serveOn("127.0.0.1", "com.a\tQQ==\n");
        String a2 = IconServer.serveOn("127.0.0.1", "com.b\tQg==\n");
        check(a1 != null && a2 != null);
        // Both recent tokens remain valid so concurrent tablets do not clobber each other.
        check("com.b\tQg==\n".equals(IconServer.fetch(a1, true)));
        check("com.b\tQg==\n".equals(IconServer.fetch(a2, true)));

        // Issuing 4 more tokens evicts an unused earlier token (ring size = 4).
        String evicted = IconServer.serveOn("127.0.0.1", "com.evict\tRVY=\n");
        check(evicted != null);
        String latest = null;
        for (int i = 0; i < 4; i++) {
            latest = IconServer.serveOn("127.0.0.1", "com.n" + i + "\tTg==\n");
        }
        check(IconServer.fetch(evicted, true) == null);
        check("com.n3\tTg==\n".equals(IconServer.fetch(latest, true)));
    }

    private static void testOversizedRequestLineRejected() throws Exception {
        String payload = "com.example.ok\tT0s=\n";
        String addr = IconServer.serveOn("127.0.0.1", payload);
        check(addr != null);
        int slash = addr.indexOf('/');
        int colon = addr.lastIndexOf(':', slash);
        int port = Integer.parseInt(addr.substring(colon + 1, slash));

        try (Socket attacker = new Socket()) {
            attacker.connect(new InetSocketAddress(InetAddress.getByName("127.0.0.1"), port), 2_000);
            attacker.setSoTimeout(2_000);
            byte[] flood = new byte[4096];
            Arrays.fill(flood, (byte) 'a');
            OutputStream out = attacker.getOutputStream();
            out.write(flood);
            out.flush();
            // Server must reject oversized token line without sending payload.
            check(attacker.getInputStream().read() == -1);
        }

        // Legitimate client must still succeed immediately afterward.
        check(payload.equals(IconServer.fetch(addr, true)));
    }

    private static void testOversizedResponseRejected() throws Exception {
        try (ServerSocket rogue = new ServerSocket(0, 4, InetAddress.getByName("127.0.0.1"))) {
            int port = rogue.getLocalPort();
            Thread t = new Thread(() -> {
                try (Socket client = rogue.accept()) {
                    client.getInputStream().read();
                    OutputStream out = client.getOutputStream();
                    byte[] chunk = new byte[65536];
                    Arrays.fill(chunk, (byte) 'x');
                    int sent = 0;
                    while (sent < IconServer.MAX_PAYLOAD_BYTES + 262_144) {
                        out.write(chunk);
                        sent += chunk.length;
                    }
                    out.flush();
                } catch (Exception ignored) { }
            });
            t.setDaemon(true);
            t.start();

            String result = IconServer.fetch("127.0.0.1:" + port + "/abcdef123456", true);
            check(result == null);
        }
    }

    private static void testShutdownReleasesServer() {
        String addr = IconServer.serveOn("127.0.0.1", "com.example.bye\tQlk=\n");
        String unused = IconServer.serveOn("127.0.0.1", "com.example.bye\tQlk=\n");
        check(addr != null && unused != null);
        check("com.example.bye\tQlk=\n".equals(IconServer.fetch(addr, true)));
        IconServer.shutdown();
        check(IconServer.fetch(unused, true) == null);
    }

    private static void check(boolean value) {
        if (!value) throw new AssertionError();
    }
}

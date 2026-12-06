package io.github.leekin2.xgoogle;

import java.io.ByteArrayOutputStream;
import java.io.IOException;
import java.io.InputStream;
import java.net.HttpURLConnection;
import java.net.URI;
import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONObject;

/** Reads the latest GitHub release of XApps; only runs when the user taps "Check for updates". */
final class UpdateChecker {
    static final String RELEASES = "https://github.com/Leekin2/XApps/releases/latest";
    private static final String API = "https://api.github.com/repos/Leekin2/XApps/releases/latest";
    private static final int MAX_BODY_BYTES = 256 * 1024;

    record Release(String version, String url) { }

    static Release latest() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(API).toURL().openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        connection.setRequestProperty("Accept", "application/vnd.github+json");
        connection.setRequestProperty("User-Agent", "XApps/" + BuildConfig.VERSION_NAME);
        try {
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            String body;
            try (InputStream input = connection.getInputStream()) { body = readBounded(input); }
            JSONObject release = new JSONObject(body);
            String tag = release.getString("tag_name").replaceFirst("^[vV]", "");
            String url = release.isNull("html_url") ? RELEASES : release.optString("html_url", RELEASES);
            if (url == null || !url.startsWith("https://")) url = RELEASES;
            return new Release(tag, url);
        } catch (org.json.JSONException invalid) {
            throw new IOException(invalid);
        } finally {
            connection.disconnect();
        }
    }

    private static String readBounded(InputStream input) throws IOException {
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        byte[] buffer = new byte[4096];
        int total = 0;
        for (int n; (n = input.read(buffer)) >= 0; ) {
            total += n;
            if (total > MAX_BODY_BYTES) throw new IOException("Response too large");
            out.write(buffer, 0, n);
        }
        return new String(out.toByteArray(), StandardCharsets.UTF_8);
    }

    /** Compares dotted versions numerically ("1.2.10" is newer than "1.2.9"). */
    static boolean isNewer(String candidate, String current) {
        if (candidate == null || current == null) return false;
        List<String> a = numericParts(candidate);
        List<String> b = numericParts(current);
        int max = Math.max(a.size(), b.size());
        for (int i = 0; i < max; i++) {
            String x = i < a.size() ? a.get(i) : "0";
            String y = i < b.size() ? b.get(i) : "0";
            int cmp = compareUnsignedDigits(x, y);
            if (cmp != 0) return cmp > 0;
        }
        return false;
    }

    private static List<String> numericParts(String version) {
        List<String> parts = new ArrayList<>();
        int length = version.length();
        int i = 0;
        while (i < length) {
            while (i < length && !isAsciiDigit(version.charAt(i))) i++;
            int start = i;
            while (i < length && isAsciiDigit(version.charAt(i))) i++;
            if (i > start) {
                int firstNonZero = start;
                while (firstNonZero < i - 1 && version.charAt(firstNonZero) == '0') firstNonZero++;
                parts.add(version.substring(firstNonZero, i));
            }
        }
        return parts;
    }

    private static boolean isAsciiDigit(char c) {
        return c >= '0' && c <= '9';
    }

    private static int compareUnsignedDigits(String a, String b) {
        if (a.length() != b.length()) return Integer.compare(a.length(), b.length());
        return a.compareTo(b);
    }
    private UpdateChecker() { }
}

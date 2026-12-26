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

/** Reads the latest XApps release from the repo manifest, falling back to the GitHub API. */
public final class UpdateChecker {
    public static final String RELEASES = "https://github.com/Leekin2/XApps/releases/latest";
    private static final String MANIFEST = "https://raw.githubusercontent.com/Leekin2/XApps/main/update.json";
    private static final String RELEASE_PATH_PREFIX = "/Leekin2/XApps/releases/";
    private static final String API = "https://api.github.com/repos/Leekin2/XApps/releases/latest";
    private static final int MAX_BODY_BYTES = 256 * 1024;

    public record Release(String version, long versionCode, String url) { }

    public static Release latest() throws IOException {
        try {
            return latestFromManifest();
        } catch (IOException | RuntimeException fallback) {
            return latestFromApi();
        }
    }

    private static Release latestFromManifest() throws IOException {
        HttpURLConnection connection = (HttpURLConnection) URI.create(MANIFEST).toURL().openConnection();
        connection.setConnectTimeout(10_000);
        connection.setReadTimeout(10_000);
        connection.setRequestProperty("Accept", "application/json");
        connection.setRequestProperty("User-Agent", "XApps/" + BuildConfig.VERSION_NAME);
        try {
            int code = connection.getResponseCode();
            if (code != 200) throw new IOException("HTTP " + code);
            String body;
            try (InputStream input = connection.getInputStream()) { body = readBounded(input); }
            return parseManifest(body);
        } finally {
            connection.disconnect();
        }
    }

    static Release parseManifest(String body) throws IOException {
        if (body == null) throw new IOException("Empty manifest");
        try {
            JSONObject manifest = new JSONObject(body);
            Object rawVersion = manifest.opt("version");
            if (!(rawVersion instanceof String)) throw new IOException("Missing version");
            String version = ((String) rawVersion).trim().replaceFirst("^[vV]", "");
            if (version.isEmpty()) throw new IOException("Empty version");
            Object rawCode = manifest.opt("versionCode");
            if (!(rawCode instanceof Integer) && !(rawCode instanceof Long)) {
                throw new IOException("Invalid versionCode");
            }
            long versionCode = ((Number) rawCode).longValue();
            if (versionCode <= 0L) throw new IOException("Non-positive versionCode");
            return new Release(version, versionCode, RELEASES);
        } catch (org.json.JSONException invalid) {
            throw new IOException(invalid);
        }
    }

    private static Release latestFromApi() throws IOException {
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
            if (!isValidReleaseUrl(url)) url = RELEASES;
            return new Release(tag, 0L, url);
        } catch (org.json.JSONException invalid) {
            throw new IOException(invalid);
        } finally {
            connection.disconnect();
        }
    }

    public static String displayVersion(String version, long versionCode) {
        if (version == null) return "";
        return versionCode > 0L ? version + " (" + versionCode + ")" : version;
    }

    /** Compares by build number when known, otherwise falls back to SemVer name comparison. */
    public static boolean isNewer(Release release, String currentName, long currentCode) {
        if (release == null) return false;
        if (release.versionCode() > 0L && currentCode > 0L) {
            return release.versionCode() > currentCode;
        }
        return isNewer(release.version(), currentName);
    }

    static boolean isValidReleaseUrl(String url) {
        if (url == null) return false;
        try {
            URI uri = URI.create(url).normalize();
            String rawPath = uri.getRawPath();
            String path = uri.getPath();
            return "https".equalsIgnoreCase(uri.getScheme())
                    && "github.com".equalsIgnoreCase(uri.getHost())
                    && uri.getUserInfo() == null
                    && uri.getPort() == -1
                    && rawPath != null
                    && rawPath.startsWith(RELEASE_PATH_PREFIX)
                    && path != null
                    && path.startsWith(RELEASE_PATH_PREFIX)
                    && !hasDotDotSegment(path);
        } catch (IllegalArgumentException invalid) {
            return false;
        }
    }

    private static boolean hasDotDotSegment(String path) {
        return "/..".equals(path) || path.endsWith("/..") || path.contains("/../");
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

    /**
     * Compares SemVer versions ("1.2.10" > "1.2.9", "1.0.8" > "1.0.8-beta1",
     * "1.0.8-beta2" > "1.0.8-beta1"). Build metadata after '+' is ignored.
     */
    public static boolean isNewer(String candidate, String current) {
        if (candidate == null || current == null) return false;
        ParsedVersion a = parseVersion(candidate);
        ParsedVersion b = parseVersion(current);
        int max = Math.max(a.core.size(), b.core.size());
        for (int i = 0; i < max; i++) {
            String x = i < a.core.size() ? a.core.get(i) : "0";
            String y = i < b.core.size() ? b.core.get(i) : "0";
            int cmp = compareUnsignedDigits(x, y);
            if (cmp != 0) return cmp > 0;
        }
        if (a.preRelease == null && b.preRelease == null) return false;
        if (a.preRelease == null) return true;
        if (b.preRelease == null) return false;
        return comparePreRelease(a.preRelease, b.preRelease) > 0;
    }

    private record ParsedVersion(List<String> core, String preRelease) { }

    private static ParsedVersion parseVersion(String raw) {
        String s = raw.trim();
        if (!s.isEmpty() && (s.charAt(0) == 'v' || s.charAt(0) == 'V')) {
            s = s.substring(1);
        }
        int plus = s.indexOf('+');
        if (plus >= 0) s = s.substring(0, plus);
        int dash = s.indexOf('-');
        String coreStr = dash >= 0 ? s.substring(0, dash) : s;
        String pre = (dash >= 0 && dash + 1 < s.length()) ? s.substring(dash + 1) : null;
        return new ParsedVersion(numericParts(coreStr), pre);
    }

    private static int comparePreRelease(String a, String b) {
        String[] partsA = a.split("\\.");
        String[] partsB = b.split("\\.");
        int min = Math.min(partsA.length, partsB.length);
        for (int i = 0; i < min; i++) {
            int cmp = comparePreIdentifier(partsA[i], partsB[i]);
            if (cmp != 0) return cmp;
        }
        return Integer.compare(partsA.length, partsB.length);
    }

    private static int comparePreIdentifier(String a, String b) {
        boolean aNum = isAllAsciiDigits(a);
        boolean bNum = isAllAsciiDigits(b);
        if (aNum && bNum) return compareUnsignedDigits(stripLeadingZeros(a), stripLeadingZeros(b));
        if (aNum) return -1;
        if (bNum) return 1;
        // Natural comparison for alphanumeric pre-release identifiers (e.g. beta2 < beta10 < rc1).
        int i = 0, j = 0;
        while (i < a.length() && j < b.length()) {
            char ca = a.charAt(i), cb = b.charAt(j);
            if (isAsciiDigit(ca) && isAsciiDigit(cb)) {
                int sa = i, sb = j;
                while (i < a.length() && isAsciiDigit(a.charAt(i))) i++;
                while (j < b.length() && isAsciiDigit(b.charAt(j))) j++;
                int cmp = compareUnsignedDigits(stripLeadingZeros(a.substring(sa, i)), stripLeadingZeros(b.substring(sb, j)));
                if (cmp != 0) return cmp;
            } else {
                if (ca != cb) return Character.compare(ca, cb);
                i++;
                j++;
            }
        }
        return Integer.compare(a.length() - i, b.length() - j);
    }

    private static boolean isAllAsciiDigits(String s) {
        if (s.isEmpty()) return false;
        for (int i = 0; i < s.length(); i++) {
            if (!isAsciiDigit(s.charAt(i))) return false;
        }
        return true;
    }

    private static String stripLeadingZeros(String s) {
        int i = 0;
        while (i < s.length() - 1 && s.charAt(i) == '0') i++;
        return s.substring(i);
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
                parts.add(stripLeadingZeros(version.substring(start, i)));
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

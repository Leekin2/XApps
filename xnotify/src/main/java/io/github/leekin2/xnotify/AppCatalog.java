package io.github.leekin2.xnotify;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Bitmap;
import android.graphics.BitmapFactory;
import android.graphics.Canvas;
import android.graphics.Rect;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.util.Base64;
import android.util.LruCache;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.FileOutputStream;
import java.io.IOException;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The phone's launcher apps, sent to the tablet through the notification link itself so the
 * tablet's app picker can list them. One "package\tlabel" per line.
 */
final class AppCatalog {
    /** Title of the hidden catalogue message; never shown as a notification. */
    static final String MARKER = "XNOTIFY_APP_CATALOG";
    /** First line of the list when the phone serves icons: "#icons\thost:port/key". */
    static final String ICON_LINE = "#icons";
    /** Notification text is not cut when written straight into extras, but the link drops messages whose text is much above 2 KB (encryption and encoding roughly double it). */
    static final int CHUNK = 1_000;
    static final String SELF = "io.github.leekin2.xapps";
    static final String LEGACY_SELF = "io.github.leekin2.xnotify";
    private static final String FILE_PREFIX = "xnotify_apps_";
    private static final String ICONS_FOR_PREFIX = FILE_PREFIX + "iconsfor_";
    private static final String SENT_FOR_PREFIX = FILE_PREFIX + "sentfor_";
    private static final int MAX_PARTS = 512;
    private static final int MAX_PART_BYTES = 16 * 1024;
    private static final int MAX_CATALOG_BYTES = 512 * 1024;
    private static final int MAX_PART_FILES = 600;
    private static final int MAX_ICON_BYTES = 256 * 1024;
    private static final int MAX_ICON_PX = 512;
    private static final int MAX_ICON_RECORDS = 512;
    private static final Object FILE_LOCK = new Object();

    /** Last completed part batch id per device/kind prefix, guarded by FILE_LOCK. */
    private static final Map<String, String> LAST_COMPLETED_ID = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 32; }
    };

    static boolean isSelfPackage(String pkg) {
        return SELF.equals(pkg) || LEGACY_SELF.equals(pkg);
    }

    /** Bounded 16 MiB LRU cache of rendered app icons, lazily allocated on the receiving side. */
    private static final class IconCache {
        static final LruCache<String, Bitmap> INSTANCE = new LruCache<String, Bitmap>(16 * 1024 * 1024) {
            @Override
            protected int sizeOf(String key, Bitmap value) {
                return Math.max(1, value.getAllocationByteCount());
            }
        };
    }
    private static volatile boolean iconCacheInitialized;

    /** Cached package -> label map parsed from saved phone catalogues; invalidated on save(). */
    private static volatile Map<String, String> storedLabels;

    static final class PartHeader {
        final String kind;
        final int index;
        final int count;
        final String id;

        PartHeader(String kind, int index, int count, String id) {
            this.kind = kind;
            this.index = index;
            this.count = count;
            this.id = id;
        }
    }

    /** Rejects path traversal, empty strings, and characters invalid in Android package names. */
    static boolean isValidPackageName(String pkg) {
        if (pkg == null || pkg.isEmpty() || pkg.length() > 255) return false;
        if (pkg.contains("..")) return false;
        char first = pkg.charAt(0);
        if (!((first >= 'a' && first <= 'z') || (first >= 'A' && first <= 'Z') || (first >= '0' && first <= '9'))) {
            return false;
        }
        for (int i = 1; i < pkg.length(); i++) {
            char c = pkg.charAt(i);
            boolean ok = (c >= 'a' && c <= 'z') || (c >= 'A' && c <= 'Z') || (c >= '0' && c <= '9')
                    || c == '.' || c == '_' || c == '-';
            if (!ok) return false;
        }
        return pkg.charAt(pkg.length() - 1) != '.';
    }

    /** Parses and validates a "KIND|index|count|id" part title; returns null if malformed. */
    static PartHeader parsePartHeader(String title) {
        if (title == null) return null;
        String[] f = title.split("\\|", -1);
        if (f.length != 4) return null;
        String kind = f[0].replaceAll("[^A-Za-z0-9_]", "");
        String id = f[3].replaceAll("[^A-Za-z0-9]", "");
        if (kind.isEmpty() || id.isEmpty() || kind.length() > 64 || id.length() > 64) return null;
        int index, count;
        try {
            index = Integer.parseInt(f[1]);
            count = Integer.parseInt(f[2]);
        } catch (NumberFormatException e) {
            return null;
        }
        if (count <= 0 || count > MAX_PARTS || index < 0 || index >= count) return null;
        return new PartHeader(kind, index, count, id);
    }

    /** Whether a notification title is an internal catalogue chunk (including legacy prefixed forms). */
    static boolean isCatalogPartTitle(String title) {
        if (title == null) return false;
        String candidate = title;
        if (!candidate.startsWith(MARKER + "|")) {
            int sep = candidate.indexOf(" · " + MARKER + "|");
            if (sep < 0) return false;
            candidate = candidate.substring(sep + 3);
        }
        PartHeader header = parsePartHeader(candidate);
        return header != null && MARKER.equals(header.kind);
    }

    static String build(Context context) {
        if (context == null) return "";
        PackageManager pm = context.getPackageManager();
        if (pm == null) return "";
        Intent launcher = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
        Map<String, String> apps = new LinkedHashMap<>();
        List<ResolveInfo> resolved = pm.queryIntentActivities(launcher, 0);
        if (resolved != null) {
            for (ResolveInfo r : resolved) {
                if (r == null || r.activityInfo == null) continue;
                String pkg = r.activityInfo.packageName;
                if (!isValidPackageName(pkg) || isSelfPackage(pkg) || apps.containsKey(pkg)) continue;
                CharSequence rawLabel = null;
                try {
                    rawLabel = r.loadLabel(pm);
                } catch (Throwable ignored) { }
                String label = String.valueOf(rawLabel == null ? pkg : rawLabel)
                        .replace('\t', ' ').replace('\n', ' ').replace('\r', ' ');
                apps.put(pkg, label);
            }
        }
        List<Map.Entry<String, String>> sorted = new ArrayList<>(apps.entrySet());
        sorted.sort((a, b) -> a.getValue().compareToIgnoreCase(b.getValue()));
        StringBuilder out = new StringBuilder();
        for (Map.Entry<String, String> e : sorted) out.append(e.getKey()).append('\t').append(e.getValue()).append('\n');
        return out.toString();
    }

    /** package -> label, in the order sent; invalid package names are ignored. */
    static Map<String, String> parse(String payload) {
        Map<String, String> apps = new LinkedHashMap<>();
        if (payload == null || payload.isEmpty()) return apps;
        for (String rawLine : payload.split("\n")) {
            String line = rawLine.endsWith("\r") ? rawLine.substring(0, rawLine.length() - 1) : rawLine;
            int tab = line.indexOf('\t');
            if (tab > 0 && line.charAt(0) != '#') {
                String pkg = line.substring(0, tab);
                if (isValidPackageName(pkg)) apps.put(pkg, line.substring(tab + 1));
            }
        }
        return apps;
    }

    /** The icon address announced in a list, or null. */
    static String iconAddress(String payload) {
        if (payload == null || !payload.startsWith(ICON_LINE + "\t")) return null;
        int end = payload.indexOf('\n');
        String value = payload.substring(ICON_LINE.length() + 1, end < 0 ? payload.length() : end);
        return value.trim();
    }

    /** Whether some listed app has neither a local install nor a stored icon here. */
    static boolean missingIcons(Context context, Collection<String> packages) {
        if (context == null || packages == null || packages.isEmpty()) return false;
        File filesDir = context.getFilesDir();
        PackageManager pm = context.getPackageManager();
        if (filesDir == null || pm == null) return false;
        File dir = new File(filesDir, "xnotify_icons");
        for (String pkg : packages) {
            if (!isValidPackageName(pkg)) continue;
            if (new File(dir, pkg + ".webp").isFile()) continue;
            try { pm.getApplicationInfo(pkg, 0); } catch (PackageManager.NameNotFoundException e) { return true; }
        }
        return false;
    }

    /** Split on line boundaries into parts of at most {@link #CHUNK} characters. */
    static List<String> chunks(String payload) {
        if (payload == null || payload.isEmpty()) return Collections.emptyList();
        List<String> out = new ArrayList<>();
        StringBuilder part = new StringBuilder();
        for (String line : payload.split("\n")) {
            if (part.length() + line.length() + 1 > CHUNK && part.length() > 0) {
                out.add(part.toString());
                part.setLength(0);
            }
            part.append(line).append('\n');
        }
        if (part.length() > 0) out.add(part.toString());
        return out;
    }

    /** Title of one part: KIND|index|count|id. */
    static String partTitle(String kind, int index, int count, String id) {
        return kind + "|" + index + "|" + count + "|" + id;
    }

    /**
     * Stores one received part; once every part of the same list is present, they become the
     * device's catalogue. Returns the merged list, or null while parts are missing.
     */
    static String receivePart(Context context, String deviceId, String title, String payload) {
        if (context == null || deviceId == null || payload == null) return null;
        PartHeader header = parsePartHeader(title);
        if (header == null) return null;
        byte[] partBytes = payload.getBytes(StandardCharsets.UTF_8);
        if (partBytes.length > MAX_PART_BYTES) return null;
        String safeDevice = sanitizeId(deviceId);
        String prefix = safeDevice + "_" + header.kind + "_";
        String batchPrefix = prefix + header.id + "_";

        synchronized (FILE_LOCK) {
            if (header.id.equals(LAST_COMPLETED_ID.get(prefix))) return null;
            File filesDir = context.getFilesDir();
            if (filesDir == null) return null;
            File dir = new File(filesDir, "xnotify_parts");
            dir.mkdirs();
            long dayAgo = System.currentTimeMillis() - 24 * 60 * 60 * 1000L;
            prunePartsDir(dir, dayAgo);
            File partFile = new File(dir, batchPrefix + header.index);
            if (!writeAtomically(partFile, partBytes)) return null;

            int totalBytes = 0;
            StringBuilder merged = new StringBuilder();
            for (int i = 0; i < header.count; i++) {
                File part = new File(dir, batchPrefix + i);
                if (!part.isFile()) return null;
                long partLen = part.length();
                if (partLen > MAX_PART_BYTES || totalBytes + partLen > MAX_CATALOG_BYTES) return null;
                try {
                    byte[] raw = Files.readAllBytes(part.toPath());
                    if (raw.length > MAX_PART_BYTES) return null;
                    totalBytes += raw.length;
                    if (totalBytes > MAX_CATALOG_BYTES) return null;
                    merged.append(new String(raw, StandardCharsets.UTF_8));
                } catch (Exception e) {
                    return null;
                }
            }
            String full = merged.toString();
            LAST_COMPLETED_ID.put(prefix, header.id);
            deletePartsWithPrefix(dir, prefix);
            if (MARKER.equals(header.kind)) {
                String clean = stripIconLines(full);
                if (clean.equals(loadLocked(context, deviceId)) && iconAddress(full) == null) return null;
                saveLocked(context, deviceId, clean);
            }
            return full;
        }
    }

    private static void prunePartsDir(File dir, long dayAgo) {
        File[] files = dir.listFiles();
        if (files == null || files.length == 0) return;
        List<File> kept = new ArrayList<>(files.length);
        for (File x : files) {
            if (!x.isFile()) continue;
            if (x.lastModified() < dayAgo) {
                x.delete();
            } else {
                kept.add(x);
            }
        }
        int excess = kept.size() - (MAX_PART_FILES - 1);
        if (excess <= 0) return;
        List<long[]> order = new ArrayList<>(kept.size());
        for (int i = 0; i < kept.size(); i++) {
            order.add(new long[]{kept.get(i).lastModified(), i});
        }
        order.sort((a, b) -> Long.compare(a[0], b[0]));
        for (int i = 0; i < excess; i++) {
            kept.get((int) order.get(i)[1]).delete();
        }
    }

    private static void deletePartsWithPrefix(File dir, String prefix) {
        File[] files = dir.listFiles();
        if (files == null) return;
        for (File x : files) {
            if (x.getName().startsWith(prefix)) x.delete();
        }
    }

    /** Removes any "#icons\t..." line so one-time icon tokens are never persisted on disk. */
    private static String stripIconLines(String payload) {
        if (payload == null || payload.isEmpty() || !payload.contains(ICON_LINE)) return payload;
        StringBuilder clean = new StringBuilder(payload.length());
        int start = 0;
        int len = payload.length();
        while (start < len) {
            int nl = payload.indexOf('\n', start);
            int end = nl < 0 ? len : nl + 1;
            int lineEnd = nl < 0 ? len : nl;
            if (lineEnd > start && payload.charAt(lineEnd - 1) == '\r') lineEnd--;
            boolean isIconLine = (lineEnd - start == ICON_LINE.length()
                    && payload.regionMatches(start, ICON_LINE, 0, ICON_LINE.length()))
                    || (lineEnd - start > ICON_LINE.length()
                    && payload.regionMatches(start, ICON_LINE, 0, ICON_LINE.length())
                    && payload.charAt(start + ICON_LINE.length()) == '\t');
            if (!isIconLine) {
                clean.append(payload, start, end);
            }
            start = end;
        }
        return clean.toString();
    }

    private static boolean isValidIconBounds(int width, int height) {
        return width > 0 && height > 0 && width <= MAX_ICON_PX && height <= MAX_ICON_PX;
    }

    /** Small launcher icons of the given apps, as "package\tbase64 webp" lines. */
    static String buildIcons(Context context, Collection<String> packages) {
        if (context == null || packages == null || packages.isEmpty()) return "";
        PackageManager pm = context.getPackageManager();
        if (pm == null) return "";
        StringBuilder out = new StringBuilder();
        Bitmap reusable = Bitmap.createBitmap(96, 96, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(reusable);
        ByteArrayOutputStream bytes = new ByteArrayOutputStream(8192);
        Rect savedBounds = new Rect();
        try {
            for (String pkg : packages) {
                if (!isValidPackageName(pkg)) continue;
                try {
                    Drawable d = pm.getApplicationIcon(pkg);
                    if (d == null) continue;
                    reusable.eraseColor(0);
                    d.copyBounds(savedBounds);
                    try {
                        d.setBounds(0, 0, 96, 96);
                        d.draw(canvas);
                    } finally {
                        d.setBounds(savedBounds);
                    }
                    bytes.reset();
                    if (reusable.compress(Bitmap.CompressFormat.WEBP_LOSSY, 90, bytes)) {
                        out.append(pkg).append('\t')
                                .append(Base64.encodeToString(bytes.toByteArray(), Base64.NO_WRAP))
                                .append('\n');
                    }
                } catch (Throwable ignored) { }
            }
        } finally {
            reusable.recycle();
        }
        return out.toString();
    }

    static int saveIcons(Context context, String payload, Collection<String> allowedPackages) {
        if (context == null || payload == null || payload.isEmpty()
                || allowedPackages == null || allowedPackages.isEmpty()) return 0;
        Set<String> allowed = new HashSet<>();
        for (String pkg : allowedPackages) {
            if (isValidPackageName(pkg) && !isSelfPackage(pkg)) allowed.add(pkg);
        }
        if (allowed.isEmpty()) return 0;

        Map<String, String> entries = new LinkedHashMap<>();
        int len = payload.length();
        int start = 0;
        int seenRecords = 0;
        while (start < len) {
            int nl = payload.indexOf('\n', start);
            int end = nl < 0 ? len : nl;
            if (end > start && payload.charAt(end - 1) == '\r') end--;
            if (end > start && payload.charAt(start) != '#') {
                int tab = payload.indexOf('\t', start);
                if (tab > start && tab < end) {
                    if (++seenRecords > MAX_ICON_RECORDS) break;
                    String pkg = payload.substring(start, tab);
                    if (allowed.contains(pkg)) {
                        entries.put(pkg, payload.substring(tab + 1, end));
                    }
                }
            }
            if (nl < 0) break;
            start = nl + 1;
        }
        if (entries.isEmpty()) return 0;

        // Decode and validate icon bounds outside FILE_LOCK so UI reads never stall on CPU decode.
        Map<String, byte[]> validated = new LinkedHashMap<>();
        for (Map.Entry<String, String> e : entries.entrySet()) {
            try {
                byte[] raw = Base64.decode(e.getValue(), Base64.NO_WRAP);
                if (raw == null || raw.length == 0 || raw.length > MAX_ICON_BYTES) continue;
                BitmapFactory.Options opts = new BitmapFactory.Options();
                opts.inJustDecodeBounds = true;
                BitmapFactory.decodeByteArray(raw, 0, raw.length, opts);
                if (!isValidIconBounds(opts.outWidth, opts.outHeight)) continue;
                validated.put(e.getKey(), raw);
            } catch (Exception ignored) { }
        }
        if (validated.isEmpty()) return 0;

        int saved = 0;
        Set<String> updatedPkgs = new HashSet<>(validated.size());
        synchronized (FILE_LOCK) {
            File filesDir = context.getFilesDir();
            if (filesDir == null) return 0;
            File dir = new File(filesDir, "xnotify_icons");
            dir.mkdirs();
            for (Map.Entry<String, byte[]> e : validated.entrySet()) {
                String pkg = e.getKey();
                // Replaceable cached thumbnails use atomic rename without per-file fsync storms.
                if (writeAtomically(new File(dir, pkg + ".webp"), e.getValue(), false)) {
                    updatedPkgs.add(pkg);
                    saved++;
                }
            }
        }
        if (!updatedPkgs.isEmpty()) {
            evictPackages(updatedPkgs);
        }
        return saved;
    }

    /** Fast non-blocking lookup from in-memory IconCache only; returns null on cache miss. */
    static Drawable cachedIcon(Context context, String pkg, int px) {
        if (context == null || !iconCacheInitialized || !isValidPackageName(pkg) || px <= 0) return null;
        int size = Math.min(px, MAX_ICON_PX);
        Bitmap cached = IconCache.INSTANCE.get(pkg + "@" + size);
        if (cached != null && !cached.isRecycled()) {
            return new BitmapDrawable(context.getResources(), cached);
        }
        return null;
    }

    /** The app's icon (this device's own when installed, else the phone's), drawn at {@code px} pixels. */
    static Drawable icon(Context context, String pkg, int px) {
        if (context == null || !isValidPackageName(pkg) || px <= 0) return null;
        int size = Math.min(px, MAX_ICON_PX);
        String cacheKey = pkg + "@" + size;
        iconCacheInitialized = true;
        Bitmap cached = IconCache.INSTANCE.get(cacheKey);
        if (cached != null && !cached.isRecycled()) {
            return new BitmapDrawable(context.getResources(), cached);
        }

        Drawable source = null;
        Bitmap decoded = null;
        boolean localDrawable = false;
        try {
            PackageManager pm = context.getPackageManager();
            if (pm != null) {
                source = pm.getApplicationIcon(pkg);
                localDrawable = source != null;
            }
        } catch (Throwable ignored) { }
        if (source == null) {
            File filesDir = context.getFilesDir();
            if (filesDir == null) return null;
            File f = new File(new File(filesDir, "xnotify_icons"), pkg + ".webp");
            if (f.isFile() && f.length() > 0 && f.length() <= MAX_ICON_BYTES) {
                try {
                    BitmapFactory.Options opts = new BitmapFactory.Options();
                    opts.inJustDecodeBounds = true;
                    BitmapFactory.decodeFile(f.getPath(), opts);
                    if (isValidIconBounds(opts.outWidth, opts.outHeight)) {
                        decoded = BitmapFactory.decodeFile(f.getPath());
                    }
                } catch (Throwable ignored) { }
            }
            if (decoded == null) return null;
            if (decoded.getWidth() == size && decoded.getHeight() == size) {
                decoded.setDensity(context.getResources().getDisplayMetrics().densityDpi);
                IconCache.INSTANCE.put(cacheKey, decoded);
                return new BitmapDrawable(context.getResources(), decoded);
            }
            source = new BitmapDrawable(context.getResources(), decoded);
        }

        Bitmap out = null;
        try {
            out = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
            Canvas canvas = new Canvas(out);
            Rect savedBounds = localDrawable ? source.copyBounds() : null;
            try {
                source.setBounds(0, 0, size, size);
                source.draw(canvas);
            } finally {
                if (savedBounds != null) source.setBounds(savedBounds);
            }
            out.setDensity(context.getResources().getDisplayMetrics().densityDpi);
            IconCache.INSTANCE.put(cacheKey, out);
            Bitmap result = out;
            out = null;
            return new BitmapDrawable(context.getResources(), result);
        } catch (Throwable t) {
            if (out != null && !out.isRecycled()) out.recycle();
            return null;
        } finally {
            if (decoded != null && !decoded.isRecycled()) decoded.recycle();
        }
    }

    /** Looks up a phone app's cached label from saved catalogues without repeated disk reads. */
    static String findStoredLabel(Context context, String pkg) {
        if (context == null || !isValidPackageName(pkg)) return null;
        Map<String, String> cache = storedLabels;
        if (cache != null) return cache.get(pkg);
        synchronized (FILE_LOCK) {
            cache = storedLabels;
            if (cache != null) return cache.get(pkg);
            Map<String, String> loaded = new HashMap<>();
            File dir = context.getFilesDir();
            File[] lists = dir == null ? null : dir.listFiles((d, n) ->
                    n.startsWith(FILE_PREFIX) && !n.startsWith(ICONS_FOR_PREFIX) && !n.startsWith(SENT_FOR_PREFIX));
            if (lists != null) {
                for (File f : lists) {
                    if (!f.isFile() || f.length() > MAX_CATALOG_BYTES) continue;
                    try {
                        String raw = new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
                        loaded.putAll(parse(raw));
                    } catch (Exception ignored) { }
                }
            }
            storedLabels = loaded;
            return loaded.get(pkg);
        }
    }

    static void save(Context context, String deviceId, String payload) {
        if (context == null || deviceId == null || payload == null) return;
        synchronized (FILE_LOCK) {
            saveLocked(context, deviceId, payload);
        }
    }

    static String load(Context context, String deviceId) {
        if (context == null || deviceId == null) return null;
        synchronized (FILE_LOCK) {
            return loadLocked(context, deviceId);
        }
    }

    private static void saveLocked(Context context, String deviceId, String payload) {
        File target = file(context, deviceId);
        if (target == null) return;
        String clean = stripIconLines(payload);
        writeAtomically(target, clean.getBytes(StandardCharsets.UTF_8));
        storedLabels = null;
    }

    private static String loadLocked(Context context, String deviceId) {
        try {
            File f = file(context, deviceId);
            if (f == null || !f.isFile() || f.length() > MAX_CATALOG_BYTES) return null;
            return new String(Files.readAllBytes(f.toPath()), StandardCharsets.UTF_8);
        } catch (Exception e) {
            return null;
        }
    }

    private static void evictPackages(Set<String> pkgs) {
        if (!iconCacheInitialized || pkgs == null || pkgs.isEmpty()) return;
        for (String key : IconCache.INSTANCE.snapshot().keySet()) {
            int at = key.indexOf('@');
            if (at > 0 && pkgs.contains(key.substring(0, at))) {
                IconCache.INSTANCE.remove(key);
            }
        }
    }

    private static boolean writeAtomically(File target, byte[] data) {
        return writeAtomically(target, data, true);
    }

    private static boolean writeAtomically(File target, byte[] data, boolean sync) {
        File parent = target.getParentFile();
        if (parent != null && !parent.isDirectory()) parent.mkdirs();
        File tmp = new File(parent, target.getName() + "." + android.os.Process.myPid() + "." + System.nanoTime() + ".tmp");
        try (FileOutputStream out = new FileOutputStream(tmp)) {
            out.write(data);
            if (sync) out.getFD().sync();
        } catch (IOException e) {
            tmp.delete();
            return false;
        }
        if (tmp.renameTo(target)) return true;
        tmp.delete();
        try (FileOutputStream out = new FileOutputStream(target)) {
            out.write(data);
            return true;
        } catch (IOException e) {
            return false;
        }
    }

    private static String sanitizeId(String deviceId) {
        return deviceId.replaceAll("[^A-Za-z0-9]", "_");
    }

    private static File file(Context context, String deviceId) {
        File filesDir = context.getFilesDir();
        return filesDir == null ? null : new File(filesDir, FILE_PREFIX + sanitizeId(deviceId));
    }

    private AppCatalog() { }
}

package io.github.leekin2.xgoogle;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.channels.OverlappingFileLockException;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.nio.file.StandardOpenOption;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.Properties;
import java.util.Set;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.wrap.DexMethod;

/** One lazy bridge per package initialization; persistent descriptors avoid repeated scans.
 * API reference: https://luckypray.org/DexKit/en/guide/example.html
 */
public final class AppDexTargets implements AutoCloseable {
    private static final int CACHE_SCHEMA = 3;
    private static final long MISS_TTL_MS = 24L * 60L * 60L * 1000L;
    private static final long LOCK_RETRY_MS = 8L;
    private static final long LOCK_MAX_WAIT_MS = 64L;
    private static volatile boolean nativeLoaded;
    private final String apkPath;
    private final String apkKey;
    private final ClassLoader loader;
    private final File cache;
    private final File lockFile;
    private final Properties stored = new Properties();
    private DexKitBridge bridge;
    private FileChannel lockChannel;
    private FileLock fileLock;
    private boolean dirty;

    private record CacheLookup(boolean resolved, List<Method> methods) { }
    private record ScanResult(List<Method> methods, boolean complete) { }

    AppDexTargets(ClassLoader loader, String apkPath, String dataDir) throws IOException {
        if (apkPath == null || apkPath.isEmpty()) throw new IOException("Scoped app APK unavailable");
        this.apkPath = apkPath;
        this.loader = loader;
        cache = dataDir == null ? null : new File(dataDir, "xgoogle_app_targets_v1.cache");
        lockFile = dataDir == null ? null : new File(dataDir, "xgoogle_app_targets.lock");
        File apk = new File(apkPath);
        apkKey = cacheKey(apkPath, apk.lastModified(), apk.length());
        loadCacheFromDisk();
    }

    private void loadCacheFromDisk() {
        stored.clear();
        if (cache != null && cache.isFile() && cache.length() < 65536) {
            try (var input = Files.newInputStream(cache.toPath())) { stored.load(input); }
            catch (IOException | IllegalArgumentException invalid) { stored.clear(); }
        }
        if (!apkKey.equals(stored.getProperty("apk"))) stored.clear();
        stored.setProperty("apk", apkKey);
    }

    List<Method> resolve(String feature) throws ReflectiveOperationException {
        // A revised Lens locator must not reuse the old one's miss for the same Google APK.
        String cacheKey = FeaturePolicy.LENS.equals(feature) ? feature + ".controllers-v8" : feature;
        CacheLookup initial = lookupCached(feature, cacheKey, System.currentTimeMillis());
        if (initial.resolved()) return initial.methods();

        boolean waited = acquireLock();
        if (cache != null && (waited || cache.isFile())) {
            loadCacheFromDisk();
            dirty = false;
            CacheLookup reloaded = lookupCached(feature, cacheKey, System.currentTimeMillis());
            if (reloaded.resolved()) return reloaded.methods();
        }

        if (bridge == null) {
            loadNative();
            bridge = DexKitBridge.create(apkPath);
        }
        ScanResult scan = switch (feature) {
            case FeaturePolicy.LENS -> findLens();
            default -> throw new IllegalArgumentException("Unsupported dynamic feature");
        };
        return recordScanResult(feature, cacheKey, scan.methods(), scan.complete(), System.currentTimeMillis());
    }

    private CacheLookup lookupCached(String feature, String cacheKey, long now) {
        if (!cacheKey.equals(feature) && stored.remove(feature) != null) dirty = true;
        if (FeaturePolicy.LENS.equals(feature)) {
            if (stored.remove(feature + ".controllers-v2") != null) dirty = true;
            if (stored.remove(feature + ".controllers-v6") != null) dirty = true;
            if (stored.remove(feature + ".controllers-v7") != null) dirty = true;
        }
        String missKey = cacheKey + ".miss";
        String saved = stored.getProperty(cacheKey);
        if (saved != null) {
            if (saved.isEmpty()) {
                // Never honor a poisoned empty negative cache written by an unloaded split process.
                stored.remove(cacheKey);
                dirty = true;
            } else {
                try {
                    List<Method> methods = new ArrayList<>();
                    for (String descriptor : saved.split("\n"))
                        methods.add(new DexMethod(descriptor).getMethodInstance(loader));
                    if (valid(feature, methods)) return new CacheLookup(true, methods);
                } catch (ReflectiveOperationException | RuntimeException | LinkageError invalid) {
                    // Stale or incompatible cached targets require a fresh scan.
                }
                stored.remove(cacheKey);
                dirty = true;
            }
        }
        String miss = stored.getProperty(missKey);
        if (miss != null) {
            if (missIsFresh(miss, now)) return new CacheLookup(true, List.of());
            stored.remove(missKey);
            dirty = true;
        }
        return new CacheLookup(false, List.of());
    }

    List<Method> recordScanResult(String feature, String cacheKey, List<Method> methods, boolean complete, long now) {
        String missKey = cacheKey + ".miss";
        if (methods == null || methods.isEmpty() || !valid(feature, methods)) {
            // Only cache a negative result under .miss when no class/method resolution failed.
            if (complete) {
                stored.remove(cacheKey);
                stored.setProperty(missKey, Long.toString(now));
                dirty = true;
            }
            return List.of();
        }
        List<String> descriptors = new ArrayList<>();
        for (Method method : methods) descriptors.add(new DexMethod(method).serialize());
        stored.remove(missKey);
        stored.setProperty(cacheKey, String.join("\n", descriptors));
        dirty = true;
        return methods;
    }

    static boolean missIsFresh(String stored, long now) {
        if (stored == null) return false;
        long timestamp;
        try {
            timestamp = Long.parseLong(stored.trim());
        } catch (NumberFormatException invalid) {
            return false;
        }
        if (timestamp <= 0L || timestamp > now) return false;
        return (now - timestamp) < MISS_TTL_MS;
    }

    private boolean acquireLock() {
        if (lockFile == null || lockChannel != null) return false;
        File parent = lockFile.getParentFile();
        if (parent == null || !parent.isDirectory()) return false;
        FileChannel ch = null;
        boolean waited = false;
        try {
            ch = FileChannel.open(lockFile.toPath(), StandardOpenOption.CREATE, StandardOpenOption.WRITE);
            long waitedMs = 0L;
            while (true) {
                FileLock lock = ch.tryLock();
                if (lock != null) {
                    lockChannel = ch;
                    fileLock = lock;
                    ch = null;
                    return waited;
                }
                if (waitedMs >= LOCK_MAX_WAIT_MS) return waited;
                long step = Math.min(LOCK_RETRY_MS, LOCK_MAX_WAIT_MS - waitedMs);
                try {
                    Thread.sleep(step);
                } catch (InterruptedException interrupted) {
                    Thread.currentThread().interrupt();
                    return waited;
                }
                waited = true;
                waitedMs += step;
            }
        } catch (OverlappingFileLockException busy) {
            return waited;
        } catch (IOException | RuntimeException unavailable) {
            return waited;
        } finally {
            if (ch != null) {
                try { ch.close(); } catch (IOException | RuntimeException ignored) { }
            }
        }
    }

    static String cacheKey(String apkPath, long lastModified, long length) {
        return CACHE_SCHEMA + ":" + BuildConfig.VERSION_NAME + ":" + apkPath + ":" + lastModified + ":" + length;
    }

    private static boolean valid(String feature, List<Method> methods) {
        if (methods.size() < 2 || methods.size() > 515) return false;
        if (FeaturePolicy.LENS.equals(feature)) {
            return LensBinding.predicateCount(methods) >= 2;
        }
        return false;
    }

    private ScanResult findLens() throws ReflectiveOperationException {
        boolean complete = true;
        var anchors = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                // Google changes this diagnostic event number between app builds; the text,
                // coroutine method shape, unique gate, and eligibility graph provide the anchors.
                .returnType("java.lang.Object").paramCount(4)
                .usingStrings(List.of("Checked: %s"))));
        if (anchors.size() != 1) return new ScanResult(List.of(), true);
        MethodData gate = null;
        for (MethodData method : anchors.get(0).getDeclaredClass().getMethods()) {
            if (!method.getReturnTypeName().equals("boolean") || !method.getParamTypeNames().equals(List.of("boolean"))) continue;
            if (gate != null) return new ScanResult(List.of(), true);
            gate = method;
        }
        if (gate == null) return new ScanResult(List.of(), true);
        Map<Method, MethodData> candidates = new LinkedHashMap<>();
        for (MethodData caller : gate.getCallers()) {
            if (caller.isMethod() && caller.getParamCount() == 0 && caller.getReturnTypeName().equals("boolean")) {
                try { candidates.put(caller.getMethodInstance(loader), caller); }
                catch (ReflectiveOperationException | LinkageError unavailable) { complete = false; }
            }
        }
        // Include the gate class's own 0-arg boolean method (e.g. czqp.c()) so callers can be deoptimized too.
        for (MethodData own : gate.getDeclaredClass().getMethods()) {
            if (own.isMethod() && own.getParamCount() == 0 && own.getReturnTypeName().equals("boolean")) {
                try { candidates.putIfAbsent(own.getMethodInstance(loader), own); }
                catch (ReflectiveOperationException | LinkageError unavailable) { complete = false; }
            }
        }
        Class<?> gateClass;
        try {
            gateClass = gate.getClassInstance(loader);
        } catch (ReflectiveOperationException | LinkageError unavailable) {
            return new ScanResult(List.of(), false);
        }
        List<Method> selected = LensBinding.selectTargets(candidates.keySet(), gateClass);
        if (selected.size() < 2) return new ScanResult(List.of(), complete);
        List<Method> result = new ArrayList<>(selected);
        List<MethodData> frontier = new ArrayList<>(selected.size());
        Set<String> visited = new LinkedHashSet<>();
        for (Method target : selected) {
            MethodData data = candidates.get(target);
            if (data != null && visited.add(data.getDescriptor())) {
                frontier.add(data);
            }
        }
        // Follow the eligibility callers (capped at 512 so wide fan-outs never abort lookup).
        for (int depth = 0; depth < 3 && !frontier.isEmpty() && visited.size() < 512; depth++) {
            List<MethodData> next = new ArrayList<>();
            for (MethodData method : frontier) {
                for (MethodData caller : method.getCallers()) {
                    if (visited.size() >= 512) break;
                    if (!caller.isMethod() || Modifier.isAbstract(caller.getModifiers()) || Modifier.isNative(caller.getModifiers())
                            || !visited.add(caller.getDescriptor())) continue;
                    try {
                        result.add(caller.getMethodInstance(loader));
                        next.add(caller);
                    } catch (ReflectiveOperationException | LinkageError unavailable) {
                        complete = false;
                        // Skip callers in unloaded split APKs rather than aborting Lens lookup.
                    }
                }
                if (visited.size() >= 512) break;
            }
            frontier = next;
        }
        return new ScanResult(result, complete);
    }

    public static void loadNative() {
        if (nativeLoaded) return;
        synchronized (AppDexTargets.class) {
            if (!nativeLoaded) { System.loadLibrary("dexkit"); nativeLoaded = true; }
        }
    }

    private void writeCache() {
        if (!dirty || cache == null) return;
        File parent = cache.getParentFile();
        if (parent == null || !parent.isDirectory()) return;
        File temporary = null;
        try {
            temporary = File.createTempFile("xgoogle_google_targets", ".tmp", parent);
            try (var output = Files.newOutputStream(temporary.toPath())) { stored.store(output, "XGoogle DexKit targets"); }
            Files.move(temporary.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING);
            dirty = false;
        } catch (IOException | RuntimeException unavailable) {
            // Unwritable cache must not prevent feature installation.
        } finally {
            if (temporary != null) temporary.delete();
        }
    }

    private void releaseLock() {
        FileLock lock = fileLock;
        fileLock = null;
        if (lock != null) {
            try { lock.release(); } catch (IOException | RuntimeException ignored) { }
        }
        FileChannel channel = lockChannel;
        lockChannel = null;
        if (channel != null) {
            try { channel.close(); } catch (IOException | RuntimeException ignored) { }
        }
    }

    @Override public void close() {
        try {
            if (bridge != null) bridge.close();
        } finally {
            try {
                writeCache();
            } finally {
                releaseLock();
            }
        }
    }
}

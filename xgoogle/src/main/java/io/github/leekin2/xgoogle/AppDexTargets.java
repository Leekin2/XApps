package io.github.leekin2.xgoogle;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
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
    private static volatile boolean nativeLoaded;
    private final String apkPath;
    private final ClassLoader loader;
    private final File cache;
    private final Properties stored = new Properties();
    private DexKitBridge bridge;
    private boolean dirty;

    AppDexTargets(ClassLoader loader, String apkPath, String dataDir) throws IOException {
        if (apkPath == null || apkPath.isEmpty()) throw new IOException("Scoped app APK unavailable");
        this.apkPath = apkPath;
        this.loader = loader;
        cache = dataDir == null ? null : new File(dataDir, "xgoogle_app_targets_v1.cache");
        File apk = new File(apkPath);
        String key = cacheKey(apkPath, apk.lastModified(), apk.length());
        if (cache != null && cache.isFile() && cache.length() < 65536) {
            try (var input = Files.newInputStream(cache.toPath())) { stored.load(input); }
            catch (IOException | IllegalArgumentException invalid) { stored.clear(); }
        }
        if (!key.equals(stored.getProperty("apk"))) stored.clear();
        stored.setProperty("apk", key);
    }

    List<Method> resolve(String feature) throws ReflectiveOperationException {
        // A revised Lens locator must not reuse the old one's miss for the same Google APK.
        String cacheKey = FeaturePolicy.LENS.equals(feature) ? feature + ".controllers-v7" : feature;
        if (!cacheKey.equals(feature) && stored.remove(feature) != null) dirty = true;
        if (FeaturePolicy.LENS.equals(feature)) {
            if (stored.remove(feature + ".controllers-v2") != null) dirty = true;
            if (stored.remove(feature + ".controllers-v6") != null) dirty = true;
        }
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
                    if (valid(feature, methods)) return methods;
                } catch (ReflectiveOperationException | RuntimeException | LinkageError invalid) {
                    // Stale or incompatible cached targets require a fresh scan.
                }
                stored.remove(cacheKey);
                dirty = true;
            }
        }
        if (bridge == null) {
            loadNative();
            bridge = DexKitBridge.create(apkPath);
        }
        List<Method> methods = switch (feature) {
            case FeaturePolicy.LENS -> findLens();
            default -> throw new IllegalArgumentException("Unsupported dynamic feature");
        };
        if (methods.isEmpty()) {
            // Never cache empty misses into shared app dataDir (multi-process split poisoning).
            return methods;
        }
        if (!valid(feature, methods)) return List.of();
        List<String> descriptors = new ArrayList<>();
        for (Method method : methods) descriptors.add(new DexMethod(method).serialize());
        stored.setProperty(cacheKey, String.join("\n", descriptors));
        dirty = true;
        return methods;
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

    private List<Method> findLens() throws ReflectiveOperationException {
        var anchors = bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                // Google changes this diagnostic event number between app builds; the text,
                // coroutine method shape, unique gate, and eligibility graph provide the anchors.
                .returnType("java.lang.Object").paramCount(4)
                .usingStrings(List.of("Checked: %s"))));
        if (anchors.size() != 1) return List.of();
        MethodData gate = null;
        for (MethodData method : anchors.get(0).getDeclaredClass().getMethods()) {
            if (!method.getReturnTypeName().equals("boolean") || !method.getParamTypeNames().equals(List.of("boolean"))) continue;
            if (gate != null) return List.of();
            gate = method;
        }
        if (gate == null) return List.of();
        Map<Method, MethodData> candidates = new LinkedHashMap<>();
        for (MethodData caller : gate.getCallers()) {
            if (caller.isMethod() && caller.getParamCount() == 0 && caller.getReturnTypeName().equals("boolean")) {
                try { candidates.put(caller.getMethodInstance(loader), caller); }
                catch (ReflectiveOperationException | LinkageError unavailable) { }
            }
        }
        // Include the gate class's own 0-arg boolean method (e.g. czqp.c()) so callers can be deoptimized too.
        for (MethodData own : gate.getDeclaredClass().getMethods()) {
            if (own.isMethod() && own.getParamCount() == 0 && own.getReturnTypeName().equals("boolean")) {
                try { candidates.putIfAbsent(own.getMethodInstance(loader), own); }
                catch (ReflectiveOperationException | LinkageError unavailable) { }
            }
        }
        List<Method> selected = LensBinding.selectTargets(candidates.keySet(), gate.getClassInstance(loader));
        if (selected.size() < 2) return List.of();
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
                        // Skip callers in unloaded split APKs rather than aborting Lens lookup.
                    }
                }
                if (visited.size() >= 512) break;
            }
            frontier = next;
        }
        return result;
    }

    public static void loadNative() {
        if (nativeLoaded) return;
        synchronized (AppDexTargets.class) {
            if (!nativeLoaded) { System.loadLibrary("dexkit"); nativeLoaded = true; }
        }
    }

    @Override public void close() {
        try {
            if (bridge != null) bridge.close();
        } finally {
            if (dirty && cache != null) {
                File parent = cache.getParentFile();
                if (parent != null && parent.isDirectory()) {
                    File temporary = null;
                    try {
                        temporary = File.createTempFile("xgoogle_google_targets", ".tmp", parent);
                        try (var output = Files.newOutputStream(temporary.toPath())) { stored.store(output, "XGoogle DexKit targets"); }
                        Files.move(temporary.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING);
                    } catch (IOException | RuntimeException unavailable) {
                        // Unwritable cache must not prevent feature installation.
                    } finally {
                        if (temporary != null) temporary.delete();
                    }
                }
            }
        }
    }
}

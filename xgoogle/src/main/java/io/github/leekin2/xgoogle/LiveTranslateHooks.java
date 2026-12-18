package io.github.leekin2.xgoogle;

import java.io.File;
import java.io.IOException;
import java.lang.reflect.Constructor;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.Set;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.MethodData;

/**
 * Circle to Search live (scroll) translation. Google App offers it only on devices that
 * report CONTEXTUAL_SEARCH_LIVE_TRANSLATE (declared by the companion module) and whose
 * live-translate action reports the capability. The action class is obfuscated, so it is
 * located by the constant it reports from its int getter.
 */
final class LiveTranslateHooks {
    private static final int ACTION_ID = 271520;
    static final String CACHE_PREFIX = "v2:";
    private static boolean done;

    static void install(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) {
        if (apkPath == null || apkPath.isEmpty()) {
            hooks.info("LIVE_TRANSLATE skip: Google App path unavailable");
            return;
        }
        synchronized (LiveTranslateHooks.class) {
            if (done) return;
            done = true;
        }
        try {
            Class<?> action = cachedAction(hooks, loader, apkPath, dataDir);
            if (action == null) {
                hooks.info("LIVE_TRANSLATE skip: action class not uniquely found");
                return;
            }
            Constructor<?> actionCtor = findActionConstructor(action);
            Method visible = findSoleBooleanPredicate(action);
            Method capable = actionCtor == null ? null : findSoleBooleanPredicate(actionCtor.getParameterTypes()[1]);
            if (actionCtor == null || visible == null || capable == null) {
                hooks.info("LIVE_TRANSLATE skip: incompatible action " + action.getName());
                return;
            }
            boolean isStatic = Modifier.isStatic(capable.getModifiers());
            Class<?> owner = capable.getDeclaringClass();
            hooks.install(capable, chain -> {
                if (!FeatureConfig.enabled(FeaturePolicy.LIVE_TRANSLATE)) return chain.proceed();
                if (isStatic) {
                    try { Class.forName(owner.getName(), true, owner.getClassLoader()); }
                    catch (Throwable ignored) { }
                }
                return Boolean.TRUE;
            });
            // The action constructor caches capability into a boolean field, and the visibility
            // predicate reads it; deoptimize both so ART never retains an inlined false check.
            boolean ctorDeoptimized = hooks.deoptimize(actionCtor);
            boolean visibleDeoptimized = hooks.deoptimize(visible);
            hooks.info("LIVE_TRANSLATE READY action=" + action.getName() + " capability=" + capable
                    + " ctorDeoptimized=" + ctorDeoptimized + " visibilityDeoptimized=" + visibleDeoptimized);
        } catch (Throwable error) {
            hooks.error("LIVE_TRANSLATE skip: incompatible Google App", error);
        }
    }

    static String cacheKey(String apkPath, long lastModified, long length) {
        return CACHE_PREFIX + BuildConfig.VERSION_NAME + ":" + apkPath + ":" + lastModified + ":" + length;
    }

    /**
     * Scanning Google App's dex costs a few hundred milliseconds of CPU in every Google process,
     * so the result is kept in the app's own data directory until the APK changes.
     */
    private static Class<?> cachedAction(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir)
            throws ClassNotFoundException {
        File apk = new File(apkPath);
        String key = cacheKey(apkPath, apk.lastModified(), apk.length());
        File cache = dataDir == null ? null : new File(dataDir, "xgoogle_live_translate.cache");
        if (cache != null && cache.isFile() && cache.length() < 65536) {
            try {
                String[] stored = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8).split("\n", -1);
                if (stored.length == 2 && stored[0].equals(key) && !stored[1].isEmpty()) {
                    // A stored class this process cannot load is stale: scan again.
                    Class<?> action = null;
                    try { action = Class.forName(stored[1], false, loader); }
                    catch (ClassNotFoundException | LinkageError stale) { }
                    if (action != null && matchesActionLayout(action)) {
                        hooks.info("LIVE_TRANSLATE cache hit, dex scan skipped");
                        return action;
                    }
                }
            } catch (IOException | RuntimeException | LinkageError unreadable) {
                // Fall through to a fresh scan.
            }
        }
        Class<?> action = findAction(loader, apkPath);
        // Never cache misses: another Google App process (e.g. :interactor without split APKs)
        // would otherwise poison the shared dataDir cache for :search.
        if (action != null && cache != null) {
            File parent = cache.getParentFile();
            if (parent != null && parent.isDirectory()) {
                File temporary = null;
                try {
                    temporary = File.createTempFile("xgoogle_live_translate", ".tmp", parent);
                    Files.write(temporary.toPath(), (key + "\n" + action.getName())
                            .getBytes(StandardCharsets.UTF_8));
                    Files.move(temporary.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException | RuntimeException unwritable) {
                    hooks.info("LIVE_TRANSLATE cache not written: " + unwritable);
                } finally {
                    if (temporary != null) temporary.delete();
                }
            }
        }
        return action;
    }

    private static Class<?> findAction(ClassLoader loader, String apkPath) {
        AppDexTargets.loadNative();
        Set<String> owners = new LinkedHashSet<>();
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            for (MethodData method : bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .returnType("int").paramCount(0).usingNumbers(ACTION_ID)))) {
                owners.add(method.getClassName());
            }
        }
        Class<?> found = null;
        for (String owner : owners) {
            try {
                Class<?> candidate = Class.forName(owner, false, loader);
                if (!matchesActionLayout(candidate)) continue;
                if (found != null) return null;
                found = candidate;
            } catch (ClassNotFoundException | LinkageError unavailable) {
                // Skip unloadable candidates from other splits.
            }
        }
        return found;
    }

    static boolean matchesActionLayout(Class<?> candidate) {
        Constructor<?> ctor = findActionConstructor(candidate);
        return ctor != null && findSoleBooleanPredicate(candidate) != null
                && findSoleBooleanPredicate(ctor.getParameterTypes()[1]) != null;
    }

    /** The action's sole three-argument constructor takes the capability holder second. */
    static Constructor<?> findActionConstructor(Class<?> action) {
        if (action == null) return null;
        Constructor<?> only = null;
        for (Constructor<?> constructor : action.getDeclaredConstructors()) {
            if (constructor.getParameterCount() != 3) continue;
            if (only != null) return null;
            only = constructor;
        }
        return only;
    }

    /** Sole non-static, non-abstract, non-native, non-synthetic 0-arg boolean method declared on type. */
    static Method findSoleBooleanPredicate(Class<?> type) {
        if (type == null || type.isPrimitive()) return null;
        Method found = null;
        for (Method method : type.getDeclaredMethods()) {
            int mods = method.getModifiers();
            if (method.getReturnType() != boolean.class || method.getParameterCount() != 0
                    || Modifier.isStatic(mods) || Modifier.isAbstract(mods) || Modifier.isNative(mods)
                    || method.isSynthetic() || method.isBridge()) {
                continue;
            }
            if (found != null) return null;
            found = method;
        }
        if (found != null) found.setAccessible(true);
        return found;
    }

    private LiveTranslateHooks() {}
}

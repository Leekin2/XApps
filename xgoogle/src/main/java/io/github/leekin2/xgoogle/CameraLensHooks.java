package io.github.leekin2.xgoogle;

import android.app.Activity;
import android.app.KeyguardManager;
import android.content.Intent;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.io.File;
import java.io.IOException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.HashSet;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.function.BooleanSupplier;
import org.luckypray.dexkit.DexKitBridge;
import org.luckypray.dexkit.query.FindMethod;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.result.FieldData;
import org.luckypray.dexkit.result.MethodData;
import org.luckypray.dexkit.result.UsingFieldData;
import org.luckypray.dexkit.wrap.DexMethod;
import static io.github.leekin2.xgoogle.HookInstaller.target;

/**
 * Xiaomi's camera has a Google Lens button in its top bar, shown only on the global ROM: the gate
 * is "not a China build and Lens is installed". On the China ROM let the Google app count, so the
 * button appears; it opens google://lens, which LensHooks routes to Lens.
 */
final class CameraLensHooks {
    private static final String GOOGLE = "com.google.android.googlequicksearchbox";
    static final int CONFIG_AI_DETECT = 242;
    static final int TOP_BAR_SLOTS = 6;
    static final String CACHE_PREFIX = "v2:";
    private static final String TOP_EDITOR_INIT_LOG = "initConfigItem: topBarItems";
    private static final ThreadLocal<Boolean> SUPPRESS_GATE = new ThreadLocal<>();
    private static boolean installed;
    private static volatile Boolean cachedFoldableHardware;
    private static volatile Method systemPropertiesGetIntMethod;

    @FunctionalInterface
    interface ThrowingSupplier {
        Object get() throws Throwable;
    }

    private static final class Targets {
        final Method gate;
        final Method topEditorInit;

        Targets(Method gate, Method topEditorInit) {
            this.gate = gate;
            this.topEditorInit = topEditorInit;
        }
    }

    static void install(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) {
        if (apkPath == null || apkPath.isEmpty()) {
            hooks.error("CAMERA Lens button unavailable: Camera APK unavailable", new IOException("Camera APK unavailable"));
            installLockScreen(hooks);
            return;
        }
        synchronized (CameraLensHooks.class) {
            if (installed) return;
            installed = true;
        }
        try {
            Targets targets = cachedTargets(hooks, loader, apkPath, dataDir);
            if (targets == null || targets.gate == null) throw new NoSuchMethodException("Camera Lens gate not found");
            boolean hasTopEditorGuard = false;
            if (targets.topEditorInit != null) {
                try {
                    hooks.untracked(targets.topEditorInit, chain -> invokeTopEditorInit(
                            chain::proceed,
                            () -> FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS),
                            CameraLensHooks::googleInstalled,
                            hooks));
                    hasTopEditorGuard = true;
                } catch (Throwable guardError) {
                    hooks.error("CAMERA TopEditorHelper guard failed; using foldable fallback", guardError);
                }
            }
            final boolean fallbackGuardOnly = !hasTopEditorGuard;
            hooks.untracked(targets.gate, chain -> {
                if (Boolean.TRUE.equals(SUPPRESS_GATE.get())) return Boolean.FALSE;
                Object shown = chain.proceed();
                if (Boolean.TRUE.equals(shown) || !FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS)) return shown;
                if (fallbackGuardOnly && isFoldableInnerScreen()) return shown;
                return googleInstalled();
            });
            hooks.info("CAMERA Google Lens button enabled"
                    + (hasTopEditorGuard ? " (foldable top-bar guard active)" : " (foldable fallback active)"));
        } catch (Throwable error) {
            hooks.error("CAMERA Lens button unavailable for this camera version", error);
        }
        installLockScreen(hooks);
    }

    /**
     * Layer 1 (primary): lets TopEditorHelper.initConfigItem run untouched on the normal path.
     * On unfolded foldables (PAD_MODE, 2 START slots), adding Lens (242) raises START items from
     * 2 to 3 and causes `new ArrayList(2 - 3)` to throw IllegalArgumentException. Retry once with
     * the Lens gate suppressed so MiuiCamera builds its own valid 6-slot + topMenuData layout, then
     * append 242 to the expanded top menu (index >= 6) so Lens still works and stays editable.
     */
    static Object invokeTopEditorInit(ThrowingSupplier proceed, BooleanSupplier lensEnabled,
            BooleanSupplier googleReady, HookInstaller hooks) throws Throwable {
        try {
            return proceed.get();
        } catch (IllegalArgumentException overflow) {
            if (!lensEnabled.getAsBoolean() || Boolean.TRUE.equals(SUPPRESS_GATE.get())) {
                throw overflow;
            }
            Object fallback;
            SUPPRESS_GATE.set(Boolean.TRUE);
            try {
                fallback = proceed.get();
            } finally {
                SUPPRESS_GATE.remove();
            }
            Object adjusted = appendLensToTopMenu(fallback, googleReady.getAsBoolean());
            if (hooks != null) {
                hooks.info("CAMERA foldable top-bar overflow avoided; Lens placed in top menu");
            }
            return adjusted;
        }
    }

    static boolean isGateSuppressed() {
        return Boolean.TRUE.equals(SUPPRESS_GATE.get());
    }

    static Object appendLensToTopMenu(Object result, boolean googleReady) {
        if (!googleReady || !(result instanceof List<?> raw)) return result;
        if (raw.size() < TOP_BAR_SLOTS || raw.contains(CONFIG_AI_DETECT)) return result;
        if (!raw.isEmpty() && !(raw.get(0) instanceof Integer)) return result;
        if (raw instanceof ArrayList<?>) {
            @SuppressWarnings("unchecked")
            ArrayList<Object> list = (ArrayList<Object>) raw;
            list.add(CONFIG_AI_DETECT);
            return list;
        }
        ArrayList<Object> copy = new ArrayList<>(raw.size() + 1);
        copy.addAll(raw);
        copy.add(CONFIG_AI_DETECT);
        return copy;
    }

    static String cacheKey(String apkPath, long lastModified, long length) {
        return CACHE_PREFIX + BuildConfig.VERSION_NAME + ":" + apkPath + ":" + lastModified + ":" + length;
    }

    static String formatCache(String key, String gateDescriptor, String topEditorDescriptor) {
        return key + "\n" + gateDescriptor + "\n" + (topEditorDescriptor == null ? "" : topEditorDescriptor);
    }

    /** Returns [gateDescriptor, topEditorDescriptorOrEmpty] if cache matches v2 key, else null. */
    static String[] parseCache(String content, String expectedKey) {
        if (content == null || expectedKey == null) return null;
        String[] stored = content.split("\n", -1);
        if (stored.length == 3 && stored[0].equals(expectedKey) && !stored[1].isEmpty()) {
            return new String[]{stored[1], stored[2]};
        }
        return null;
    }

    /** One scan per camera build; every update renames obfuscated classes. */
    private static Targets cachedTargets(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) throws Exception {
        File apk = new File(apkPath);
        String key = cacheKey(apkPath, apk.lastModified(), apk.length());
        File cache = dataDir == null ? null : new File(dataDir, "xgoogle_camera_lens.cache");
        if (cache != null && cache.isFile() && cache.length() < 65536) {
            try {
                String content = new String(Files.readAllBytes(cache.toPath()), StandardCharsets.UTF_8);
                String[] parsed = parseCache(content, key);
                if (parsed != null) {
                    Method gate = new DexMethod(parsed[0]).getMethodInstance(loader);
                    if (fits(gate)) {
                        Method topInit = null;
                        if (!parsed[1].isEmpty()) {
                            topInit = new DexMethod(parsed[1]).getMethodInstance(loader);
                            if (!fitsTopEditorInit(topInit)) topInit = null;
                        }
                        if (parsed[1].isEmpty() || topInit != null) {
                            return new Targets(gate, topInit);
                        }
                    }
                }
            } catch (IOException | ReflectiveOperationException | RuntimeException | LinkageError stale) {
                // Scan again.
            }
        }
        Targets found = findTargets(hooks, loader, apkPath);
        if (found != null && found.gate != null && cache != null) {
            File parent = cache.getParentFile();
            if (parent != null && parent.isDirectory()) {
                File temporary = null;
                try {
                    temporary = File.createTempFile("xgoogle_camera_lens", ".tmp", parent);
                    String serialized = formatCache(key, new DexMethod(found.gate).serialize(),
                            found.topEditorInit == null ? "" : new DexMethod(found.topEditorInit).serialize());
                    Files.write(temporary.toPath(), serialized.getBytes(StandardCharsets.UTF_8));
                    Files.move(temporary.toPath(), cache.toPath(), StandardCopyOption.REPLACE_EXISTING);
                } catch (IOException | RuntimeException unwritable) {
                    hooks.info("CAMERA Lens cache not written: " + unwritable);
                } finally {
                    if (temporary != null) temporary.delete();
                }
            }
        }
        return found;
    }

    /**
     * Single-pass DexKit scan for both targets:
     * 1. The Lens gate: the sole static 0-arg boolean reading the shared single-field lazy value
     *    referenced by every method naming "google://lens".
     * 2. TopEditorHelper.initConfigItem: the sole static (int, Optional) -> List method logging
     *    "initConfigItem: topBarItems" (absent on older HyperOS 2 builds, cached as empty sentinel).
     */
    private static Targets findTargets(HookInstaller hooks, ClassLoader loader, String apkPath) throws ReflectiveOperationException {
        AppDexTargets.loadNative();
        Method gate = null;
        Method topEditorInit = null;
        try (DexKitBridge bridge = DexKitBridge.create(apkPath)) {
            Set<String> shared = null;
            for (MethodData named : bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .usingStrings(List.of("google://lens"), StringMatchType.Equals, false)))) {
                Set<String> read = new HashSet<>();
                for (UsingFieldData using : named.getUsingFields()) {
                    FieldData field = using.getField();
                    if (Modifier.isStatic(field.getModifiers()) && field.getDeclaredClass().getFields().size() == 1)
                        read.add(field.getDescriptor());
                }
                if (shared == null) shared = read; else shared.retainAll(read);
            }
            Set<Method> gates = new LinkedHashSet<>();
            if (shared != null) for (String field : shared) {
                for (MethodData reader : bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                        .paramCount(0).returnType("boolean").addUsingField(field)))) {
                    try {
                        Method method = reader.getMethodInstance(loader);
                        if (fits(method)) gates.add(method);
                    } catch (ReflectiveOperationException | LinkageError unavailable) {
                        // Skip candidates from unloaded splits.
                    }
                }
            }
            if (gates.size() == 1) {
                gate = gates.iterator().next();
            } else {
                hooks.info("CAMERA Lens gate candidates: " + gates.size());
            }

            Set<Method> topInits = new LinkedHashSet<>();
            for (MethodData candidate : bridge.findMethod(FindMethod.create().matcher(MethodMatcher.create()
                    .paramCount(2).usingStrings(List.of(TOP_EDITOR_INIT_LOG), StringMatchType.Contains, false)))) {
                try {
                    Method method = candidate.getMethodInstance(loader);
                    if (fitsTopEditorInit(method)) topInits.add(method);
                } catch (ReflectiveOperationException | LinkageError unavailable) {
                    // Skip candidates from unloaded splits.
                }
            }
            if (topInits.size() == 1) {
                topEditorInit = topInits.iterator().next();
            } else if (topInits.size() > 1) {
                hooks.info("CAMERA TopEditorHelper candidates: " + topInits.size());
            }
        }
        if (gate == null) {
            // Camera builds from before this scan was tested.
            Method old = target(loader, "Xr.m").getDeclaredMethod("b");
            if (fits(old)) gate = old;
        }
        return gate == null ? null : new Targets(gate, topEditorInit);
    }

    private static boolean fits(Method method) {
        return method != null && method.getReturnType() == boolean.class && Modifier.isStatic(method.getModifiers())
                && method.getParameterCount() == 0;
    }

    static boolean fitsTopEditorInit(Method method) {
        if (method == null || !Modifier.isStatic(method.getModifiers()) || method.getParameterCount() != 2) {
            return false;
        }
        Class<?>[] params = method.getParameterTypes();
        return params[0] == int.class && params[1] == Optional.class
                && List.class.isAssignableFrom(method.getReturnType());
    }

    /** Matches MiuiCamera Pe.c.d() foldable hardware detection. */
    static boolean isFoldableHardware(int multiDisplayType, int legacyMultiDisplayType) {
        int type = multiDisplayType & 0xff;
        return type == 3 || type == 5 || legacyMultiDisplayType == 2;
    }

    /** Layer 2 deterministic fallback predicate: foldable hardware currently on unfolded inner screen. */
    static boolean isFoldableInnerScreen(int multiDisplayType, int legacyMultiDisplayType, int smallestScreenWidthDp) {
        return isFoldableInnerScreen(multiDisplayType, legacyMultiDisplayType, false, smallestScreenWidthDp);
    }

    /**
     * Layer 2 deterministic fallback predicate: foldable inner screen OR flat tablet (sw >= 600dp).
     * Phones with small custom DPI (isTablet == false, non-foldable) remain unaffected.
     */
    static boolean isFoldableInnerScreen(
            int multiDisplayType, int legacyMultiDisplayType, boolean isTablet, int smallestScreenWidthDp) {
        return (isFoldableHardware(multiDisplayType, legacyMultiDisplayType) || isTablet)
                && smallestScreenWidthDp >= 600;
    }

    /** Resolves Layer 2 fallback using current DeviceCapabilities tablet detection. */
    static boolean isLargeScreenFallback(int multiDisplayType, int legacyMultiDisplayType, int smallestScreenWidthDp) {
        return isFoldableInnerScreen(
                multiDisplayType, legacyMultiDisplayType, DeviceCapabilities.isTablet(), smallestScreenWidthDp);
    }

    private static boolean isFoldableHardware() {
        Boolean cached = cachedFoldableHardware;
        if (cached != null) return cached;
        boolean foldable = isFoldableHardware(
                readSystemPropertyInt("persist.sys.multi_display_type", 1),
                readSystemPropertyInt("persist.sys.muiltdisplay_type", 0));
        cachedFoldableHardware = foldable;
        return foldable;
    }

    private static boolean isFoldableInnerScreen() {
        if (!isFoldableHardware() && !DeviceCapabilities.isTablet()) return false;
        try {
            android.content.Context context = currentApplication();
            if (context == null || context.getResources() == null || context.getResources().getConfiguration() == null) {
                return false;
            }
            return context.getResources().getConfiguration().smallestScreenWidthDp >= 600;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static int readSystemPropertyInt(String key, int defValue) {
        try {
            Method method = systemPropertiesGetIntMethod;
            if (method == null) {
                method = Class.forName("android.os.SystemProperties").getMethod("getInt", String.class, int.class);
                systemPropertiesGetIntMethod = method;
            }
            Object value = method.invoke(null, key, defValue);
            return value instanceof Integer i ? i : defValue;
        } catch (Throwable ignored) {
            return defValue;
        }
    }

    private static volatile Handler mainHandler;
    private static volatile Runnable pendingDismiss;
    private static boolean dismissing;
    private static volatile Method currentApplicationMethod;

    private static Handler main() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    /**
     * Over the lock screen the camera asks for the lock before opening Lens. Lens shows over the
     * lock screen itself, as from XGoogle's lock screen shortcut (photos stay locked), so open it
     * there. The camera asks for the lock just before it starts Lens: hold each request until the
     * camera's click is done, and drop it when that click opened Lens.
     */
    private static void installLockScreen(HookInstaller hooks) {
        try {
            Method dismiss = KeyguardManager.class.getDeclaredMethod("requestDismissKeyguard",
                    Activity.class, KeyguardManager.KeyguardDismissCallback.class);
            hooks.untracked(dismiss, chain -> {
                KeyguardManager keyguard = (KeyguardManager) chain.getThisObject();
                Activity activity = (Activity) chain.getArg(0);
                if (dismissing || activity == null || Looper.myLooper() != Looper.getMainLooper() || !lockScreenLens()
                        || keyguard == null || !keyguard.isKeyguardLocked()) return chain.proceed();
                KeyguardManager.KeyguardDismissCallback callback = (KeyguardManager.KeyguardDismissCallback) chain.getArg(1);
                Runnable[] laterHolder = new Runnable[1];
                laterHolder[0] = () -> {
                    if (pendingDismiss == laterHolder[0]) pendingDismiss = null;
                    if (activity.isFinishing() || activity.isDestroyed()) return;
                    dismissing = true;
                    try { keyguard.requestDismissKeyguard(activity, callback); }
                    catch (Throwable error) { hooks.error("CAMERA lock request failed", error); }
                    finally { dismissing = false; }
                };
                Runnable later = laterHolder[0];
                Handler handler = main();
                Runnable previous = pendingDismiss;
                if (previous != null) handler.removeCallbacks(previous);
                pendingDismiss = later;
                handler.post(later);
                return null;
            });
            Method start = Activity.class.getDeclaredMethod("startActivityForResult", Intent.class, int.class, Bundle.class);
            hooks.untracked(start, chain -> {
                Intent intent = (Intent) chain.getArg(0);
                Uri data = intent == null ? null : intent.getData();
                String scheme = data == null ? null : data.getScheme();
                String pkg = intent == null ? null : intent.getPackage();
                if (data != null && lockScreenLens()
                        && ("google".equals(scheme) || "googleapp".equals(scheme)) && "lens".equals(data.getHost())
                        && (pkg == null || GOOGLE.equals(pkg)) && chain.getThisObject() instanceof Activity host) {
                    KeyguardManager keyguard = host.getSystemService(KeyguardManager.class);
                    if (keyguard != null && keyguard.isKeyguardLocked()) {
                        Runnable pending = pendingDismiss;
                        if (pending != null) { main().removeCallbacks(pending); pendingDismiss = null; }
                        // Open it as the lock screen shortcut does: googleapp://lens in its own
                        // task (the camera's task closes when the lock screen comes back).
                        intent.setData(Uri.parse("googleapp://lens")).putExtra(LensHooks.KEYGUARD_EXTRA, true)
                                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
                        if (android.os.Build.VERSION.SDK_INT >= 34) {
                            Bundle existing = (Bundle) chain.getArg(2);
                            Bundle merged = existing != null ? new Bundle(existing) : new Bundle();
                            merged.putAll(android.app.ActivityOptions.makeBasic().setShareIdentityEnabled(true).toBundle());
                            Object[] args = chain.getArgs().toArray();
                            args[2] = merged;
                            return chain.proceed(args);
                        }
                    }
                }
                return chain.proceed();
            });
            hooks.info("CAMERA Lens opens over the lock screen");
        } catch (Throwable error) {
            hooks.error("CAMERA lock screen Lens unavailable", error);
        }
    }

    /** Camera Lens works independently of the standalone Lens Talk/Create toggle. */
    private static boolean lockScreenLens() {
        return FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS);
    }

    private static android.content.Context currentApplication() {
        try {
            Method method = currentApplicationMethod;
            if (method == null) {
                method = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                currentApplicationMethod = method;
            }
            return (android.content.Context) method.invoke(null);
        } catch (Throwable unavailable) {
            return null;
        }
    }

    private static boolean googleInstalled() {
        try {
            android.content.Context context = currentApplication();
            if (context == null) return false;
            context.getPackageManager().getPackageInfo(GOOGLE, 0);
            return true;
        } catch (Throwable missing) {
            return false;
        }
    }

    private CameraLensHooks() { }
}

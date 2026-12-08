package io.github.leekin2.xsecurity;

import android.os.Build;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Per-app flagship identity (Xiaomi 18 Pro Max "madrid" on HyperOS 3/4, Xiaomi 15 Ultra
 * "xuanyuan" on HyperOS 2, Xiaomi 14 Ultra "aurora" on HyperOS 1) across Xiaomi media and
 * HyperAI apps — strictly excluding Camera, Phone/Contacts, VoiceAssist, System Framework,
 * Updater, SystemUI, AOD, Joyose, PowerKeeper, and third-party apps so telephony, hotword,
 * camera HAL, OTA, fingerprint, and thermal profiles stay completely untouched.
 *
 * Inside Gallery and Gallery Editor, Build.MODEL and ro.product.marketname are preserved so photo
 * watermarks keep the device's real model name while still unlocking all 26/26 editor whitelists.
 */
final class FlagshipAppHooks {
    static final Set<String> PACKAGES = Set.of(
            "com.miui.mediaeditor",
            "com.miui.gallery",
            "com.xiaomi.aicr",
            "com.miui.notes",
            "com.android.soundrecorder",
            "com.miui.screenrecorder",
            "com.miui.weather2",
            "com.android.fileexplorer",
            "com.miui.player",
            "com.android.thememanager",
            "com.miui.screenshot"
    );

    /** Non-feature helper/sandbox/push processes that should never be spoofed. */
    private static final String[] IGNORED_PROCESS_SUFFIXES = {
            ":sandboxed_process", ":privileged_process", ":webview", ":push", ":mipush",
            ":crash", ":tms", ":channel", ":xg_vip_service", ":remote_push", ":isolated"
    };

    private static final int FEATURE_TYPE_BOOLEAN = 1;
    private static final int MAX_FEATURE_CACHE = 512;
    private static final ConcurrentHashMap<String, Boolean> FEATURE_CACHE = new ConcurrentHashMap<>();

    private final Hooks hooks;
    private final ClassLoader loader;

    FlagshipAppHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    static boolean handles(String pkg) {
        return pkg != null && PACKAGES.contains(pkg);
    }

    static boolean handles(String pkg, String processName) {
        if (!handles(pkg)) return false;
        if (processName == null || processName.equals(pkg)) return true;
        String lower = processName.toLowerCase(Locale.ROOT);
        for (String ignored : IGNORED_PROCESS_SUFFIXES) {
            if (lower.contains(ignored)) return false;
        }
        return true;
    }

    private static String targetDevice() {
        if (Build.VERSION.SDK_INT >= 36) return "madrid";   // Xiaomi 18 Pro Max (HyperOS 3/4)
        if (Build.VERSION.SDK_INT == 35) return "xuanyuan"; // Xiaomi 15 Ultra (HyperOS 2)
        return "aurora";                                    // Xiaomi 14 Ultra (HyperOS 1)
    }

    private static String targetMarketName() {
        if (Build.VERSION.SDK_INT >= 36) return "Xiaomi 18 Pro Max";
        if (Build.VERSION.SDK_INT == 35) return "Xiaomi 15 Ultra";
        return "Xiaomi 14 Ultra";
    }

    private static boolean keepWatermarkModel(String pkg) {
        return "com.miui.mediaeditor".equals(pkg) || "com.miui.gallery".equals(pkg);
    }

    private boolean isTabletOrFoldable() {
        try {
            Class<?> miuiBuild = Class.forName("miui.os.Build", false, loader);
            if (Boolean.TRUE.equals(miuiBuild.getField("IS_TABLET").get(null))) return true;
        } catch (Throwable ignored) { }
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties", false, loader);
            Method get = sp.getMethod("get", String.class, String.class);
            String chars = (String) get.invoke(null, "ro.build.characteristics", "");
            if (chars != null) {
                String lower = chars.toLowerCase(Locale.ROOT);
                if (lower.contains("tablet") || lower.contains("fold")) return true;
            }
            Method getInt = sp.getMethod("getInt", String.class, int.class);
            if (((Integer) getInt.invoke(null, "persist.sys.muiltidisplay_type", 0)) > 0) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    void install(String pkg) {
        if (!Features.enabled(Features.GALLERY_EDITOR_UNLOCK)) return;
        String flagship = targetDevice();
        String marketName = targetMarketName();
        boolean preserveModel = keepWatermarkModel(pkg);
        boolean keepFormFactorIdentity = isTabletOrFoldable();
        int patched = 0;

        // 1. Process-local Build.DEVICE & Build.PRODUCT (skipped on tablets/foldables so pad/fold layouts stay intact).
        if (!keepFormFactorIdentity) {
            boolean buildFallbackLogged = false;
            for (String fieldName : new String[]{"DEVICE", "PRODUCT"}) {
                if (setStaticFinalField(Build.class, fieldName, flagship)) {
                    patched++;
                } else if (!buildFallbackLogged) {
                    hooks.info("flagship Build static fields read-only in " + pkg + "; using SystemProperties hooks");
                    buildFallbackLogged = true;
                }
            }
        }

        // 2. Process-local SystemProperties for device codename, mod_device, Live Photo, and marketname.
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties", false, loader);
            for (Method m : sp.getDeclaredMethods()) {
                if (!"get".equals(m.getName()) || m.getReturnType() != String.class) continue;
                Class<?>[] p = m.getParameterTypes();
                if ((p.length == 1 && p[0] == String.class)
                        || (p.length == 2 && p[0] == String.class && p[1] == String.class)) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        if (arg0 instanceof String key && key.length() > 11 && key.charAt(0) == 'r') {
                            if (!keepFormFactorIdentity && "ro.product.mod_device".equals(key)) {
                                Object orig = chain.proceed();
                                return preserveModDeviceSuffix(orig instanceof String ? (String) orig : null, flagship);
                            }
                            if (keepFormFactorIdentity) {
                                if ("ro.product.camera.livephoto.support".equals(key)) return "3";
                                return chain.proceed();
                            }
                            String override = propOverride(key, flagship, marketName, preserveModel);
                            if (override != null) return override;
                        }
                        return chain.proceed();
                    });
                    patched++;
                }
            }
        } catch (Throwable failure) {
            hooks.error("flagship SystemProperties in " + pkg, failure);
        }

        // 3. Process-local FeatureParser positive AI / editor / audio / voice / leica flags.
        try {
            Class<?> fp = Class.forName("miui.util.FeatureParser", false, loader);
            try {
                Method getBool = fp.getDeclaredMethod("getBoolean", String.class, boolean.class);
                hooks.install(getBool, chain -> {
                    Object arg0 = chain.getArg(0);
                    if (arg0 instanceof String key && isSafeSupportFlagCached(key)) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                });
                patched++;
            } catch (Throwable ignored) { }
            try {
                Method hasFeature = fp.getDeclaredMethod("hasFeature", String.class, int.class);
                hooks.install(hasFeature, chain -> {
                    Object arg0 = chain.getArg(0);
                    Object type = chain.getArg(1);
                    if (arg0 instanceof String key && Integer.valueOf(FEATURE_TYPE_BOOLEAN).equals(type)
                            && isSafeSupportFlagCached(key)) {
                        return Boolean.TRUE;
                    }
                    return chain.proceed();
                });
                patched++;
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }

        hooks.info("flagship mode ready in " + pkg + " (device=" + flagship + ", hooks=" + patched + ")");
    }

    private boolean setStaticFinalField(Class<?> owner, String fieldName, Object value) {
        try {
            Field field = owner.getDeclaredField(fieldName);
            field.setAccessible(true);
            try {
                field.set(null, value);
                return true;
            } catch (IllegalAccessException restricted) {
                Field accessFlags = Field.class.getDeclaredField("accessFlags");
                accessFlags.setAccessible(true);
                accessFlags.setInt(field, field.getModifiers() & ~Modifier.FINAL);
                field.set(null, value);
                return true;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static String preserveModDeviceSuffix(String original, String flagship) {
        if (original != null) {
            int sep = original.indexOf('_');
            if (sep > 0 && sep < original.length() - 1) {
                return flagship + original.substring(sep);
            }
        }
        return flagship;
    }

    private static String propOverride(String key, String flagship, String marketName, boolean preserveModel) {
        if (!key.startsWith("ro.product.")) {
            return "ro.build.product".equals(key) ? flagship : null;
        }
        switch (key) {
            case "ro.product.device":
            case "ro.product.vendor.device":
            case "ro.product.system.device":
            case "ro.product.odm.device":
            case "ro.product.product.device":
            case "ro.product.name":
            case "ro.product.vendor.name":
            case "ro.product.system.name":
            case "ro.product.odm.name":
            case "ro.product.product.name":
                return flagship;
            case "ro.product.marketname":
                return preserveModel ? null : marketName;
            case "ro.product.camera.livephoto.support":
                return "3";
            default:
                return null;
        }
    }

    private static boolean isSafeSupportFlagCached(String key) {
        Boolean cached = FEATURE_CACHE.get(key);
        if (cached != null) return cached;
        boolean result = isSafeSupportFlag(key);
        if (FEATURE_CACHE.size() < MAX_FEATURE_CACHE) {
            FEATURE_CACHE.putIfAbsent(key, result);
        }
        return result;
    }

    private static boolean isSafeSupportFlag(String key) {
        String k = key.toLowerCase(Locale.ROOT);
        if (k.contains("disable") || k.contains("remove") || k.contains("hide")
                || k.contains("unsupport") || k.contains("no_")
                || k.contains("low_end") || k.contains("low_ram") || k.contains("low_mem")
                || k.contains("low_perf") || k.contains("low_level") || k.contains("low_tier")
                || k.contains("is_low") || k.endsWith("_low")
                || k.contains("lite") || k.contains("pad") || k.contains("fold")
                || k.contains("flip") || k.contains("notch") || k.contains("hole")
                || k.contains("subscreen") || k.contains("back_screen") || k.contains("rear")) {
            return false;
        }
        return k.startsWith("support_ai_")
                || k.startsWith("support_photo_")
                || k.startsWith("support_magic_")
                || k.startsWith("support_gallery_")
                || k.startsWith("support_editor_")
                || k.startsWith("support_live_photo")
                || k.startsWith("support_super_resolution")
                || k.startsWith("support_asr")
                || k.startsWith("support_summary")
                || k.startsWith("support_subtitles")
                || k.startsWith("support_audio_")
                || k.startsWith("support_voice_")
                || k.contains("leica");
    }
}

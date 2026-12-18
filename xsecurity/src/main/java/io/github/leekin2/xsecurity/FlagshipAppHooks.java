package io.github.leekin2.xsecurity;

import android.content.Context;
import android.database.ContentObserver;
import android.net.Uri;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.Settings;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import org.luckypray.dexkit.query.enums.StringMatchType;
import org.luckypray.dexkit.query.matchers.FieldMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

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

    static final String PROP_IS_HYPER_AI = "ro.ai.is_hyper_ai";
    private static final int FEATURE_TYPE_BOOLEAN = 1;
    private static final int MAX_FEATURE_CACHE = 512;
    private static final ConcurrentHashMap<String, Boolean> FEATURE_CACHE = new ConcurrentHashMap<>();
    static final String PREF_MOBILE_SIGNAL_STYLE = "mobile_signal_style";
    static final String SETTING_MOBILE_STACKED_STYLE = "status_bar_mobile_stacked_style";
    private static final ThreadLocal<Boolean> IN_SIGNAL_STYLE_SETUP = new ThreadLocal<>();
    private static final java.util.concurrent.atomic.AtomicBoolean SIGNAL_REMOVE_HOOKED =
            new java.util.concurrent.atomic.AtomicBoolean(false);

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
        return targetDeviceForSdk(Build.VERSION.SDK_INT);
    }

    static String targetDeviceForSdk(int sdkInt) {
        if (sdkInt >= 36) return "madrid";   // Xiaomi 18 Pro Max (HyperOS 3/4)
        if (sdkInt == 35) return "xuanyuan"; // Xiaomi 15 Ultra (HyperOS 2)
        return "aurora";                     // Xiaomi 14 Ultra (HyperOS 1)
    }

    private static String targetMarketName() {
        return targetMarketNameForSdk(Build.VERSION.SDK_INT);
    }

    static String targetMarketNameForSdk(int sdkInt) {
        if (sdkInt >= 36) return "Xiaomi 18 Pro Max";
        if (sdkInt == 35) return "Xiaomi 15 Ultra";
        return "Xiaomi 14 Ultra";
    }

    private static boolean keepWatermarkModel(String pkg) {
        return "com.miui.mediaeditor".equals(pkg) || "com.miui.gallery".equals(pkg);
    }

    /**
     * MIUIScreenshot's ShellCatalog / ShellResourceCloudDataManager fetches device frames directly
     * by Build.DEVICE and ro.product.device; preserve real device identity so "Add device frame"
     * always downloads the phone's true shell frame while still unlocking AI/HyperAI flags.
     */
    private static boolean keepDeviceFrame(String pkg) {
        return "com.miui.screenshot".equals(pkg);
    }

    private boolean isTabletOrFoldable() {
        if (DeviceCapabilities.isTablet()) return true;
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
            int multi = (Integer) getInt.invoke(null, "persist.sys.multi_display_type", 1);
            int legacy = (Integer) getInt.invoke(null, "persist.sys.muiltdisplay_type", 0);
            if (isFoldableDisplayType(multi, legacy)) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    static boolean isFoldableDisplayType(int multiDisplayType, int legacyMuiltDisplayType) {
        return multiDisplayType > 1 || legacyMuiltDisplayType > 0;
    }

    void install(String pkg) {
        install(pkg, null, null);
    }

    void install(String pkg, String apkPath, String dataDir) {
        if (!Features.enabled(Features.GALLERY_EDITOR_UNLOCK)) return;
        final String realDevice = Build.DEVICE;
        String flagship = targetDevice();
        String marketName = targetMarketName();
        boolean preserveModel = keepWatermarkModel(pkg);
        boolean keepFormFactorIdentity = isTabletOrFoldable();
        boolean keepDeviceIdentity = keepFormFactorIdentity || keepDeviceFrame(pkg);
        boolean spoofedToMadrid = !keepDeviceIdentity
                && "madrid".equalsIgnoreCase(flagship)
                && !flagship.equalsIgnoreCase(realDevice);
        int patched = 0;

        // 1. Process-local Build.DEVICE & Build.PRODUCT (skipped on tablets/foldables and Screenshot shell frames).
        if (!keepDeviceIdentity) {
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
                String name = m.getName();
                Class<?>[] p = m.getParameterTypes();
                if ("get".equals(name) && m.getReturnType() == String.class
                        && ((p.length == 1 && p[0] == String.class)
                        || (p.length == 2 && p[0] == String.class && p[1] == String.class))) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        if (arg0 instanceof String key && key.length() > 11 && key.charAt(0) == 'r') {
                            if (PROP_IS_HYPER_AI.equals(key)) return "true";
                            if (!keepDeviceIdentity && "ro.product.mod_device".equals(key)) {
                                Object orig = chain.proceed();
                                return preserveModDeviceSuffix(orig instanceof String ? (String) orig : null, flagship);
                            }
                            if (keepDeviceIdentity) {
                                if ("ro.product.camera.livephoto.support".equals(key)) return "3";
                                return chain.proceed();
                            }
                            String override = propOverride(key, flagship, marketName, preserveModel);
                            if (override != null) return override;
                        }
                        return chain.proceed();
                    });
                    patched++;
                } else if ("getBoolean".equals(name) && m.getReturnType() == boolean.class
                        && p.length == 2 && p[0] == String.class && p[1] == boolean.class) {
                    hooks.install(m, chain -> {
                        if (PROP_IS_HYPER_AI.equals(chain.getArg(0))) return Boolean.TRUE;
                        return chain.proceed();
                    });
                    patched++;
                } else if ("getInt".equals(name) && m.getReturnType() == int.class
                        && p.length == 2 && p[0] == String.class && p[1] == int.class) {
                    hooks.install(m, chain -> {
                        if ("ro.product.camera.livephoto.support".equals(chain.getArg(0))) return 3;
                        return chain.proceed();
                    });
                    patched++;
                }
            }
        } catch (Throwable failure) {
            hooks.error("flagship SystemProperties in " + pkg, failure);
        }

        // 2b. MIUIX SystemProperties wrapper (used by HyperOS 4.1 Notes/ThemeManager for ro.ai.is_hyper_ai).
        try {
            Class<?> miuixSp = Class.forName("miuix.core.util.SystemProperties", false, loader);
            for (Method m : miuixSp.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] p = m.getParameterTypes();
                if ("get".equals(name) && m.getReturnType() == String.class
                        && ((p.length == 1 && p[0] == String.class)
                        || (p.length == 2 && p[0] == String.class && p[1] == String.class))) {
                    hooks.install(m, chain -> {
                        if (PROP_IS_HYPER_AI.equals(chain.getArg(0))) return "true";
                        return chain.proceed();
                    });
                    patched++;
                } else if ("getBoolean".equals(name) && m.getReturnType() == boolean.class
                        && p.length == 2 && p[0] == String.class && p[1] == boolean.class) {
                    hooks.install(m, chain -> {
                        if (PROP_IS_HYPER_AI.equals(chain.getArg(0))) return Boolean.TRUE;
                        return chain.proceed();
                    });
                    patched++;
                }
            }
        } catch (Throwable ignored) { }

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
                hooks.deoptimize(getBool);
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
                hooks.deoptimize(hasFeature);
                patched++;
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) { }

        // 4. Per-app bytecode-anchored HyperOS 4.1 AI & hardware/NPU guards (0 hardcoded R8 names).
        patched += installAppSpecificHooks(pkg, apkPath, dataDir, realDevice, spoofedToMadrid);

        hooks.info(formatReadyLog(pkg, realDevice, flagship, keepDeviceIdentity, patched));
    }

    static String formatReadyLog(String pkg, String realDevice, String flagship,
            boolean keepFormFactorIdentity, int patched) {
        String deviceLabel = keepFormFactorIdentity
                ? (realDevice == null || realDevice.isEmpty() ? "unknown" : realDevice) + " (form-factor preserved)"
                : flagship;
        return "flagship mode ready in " + pkg + " (device=" + deviceLabel + ", hooks=" + patched + ")";
    }

    private int installAppSpecificHooks(String pkg, String apkPath, String dataDir,
            String realDevice, boolean spoofedToMadrid) {
        if (apkPath == null || apkPath.isEmpty()) return 0;
        boolean needsDex = "com.xiaomi.aicr".equals(pkg)
                || "com.miui.notes".equals(pkg)
                || "com.android.soundrecorder".equals(pkg)
                || "com.miui.screenrecorder".equals(pkg)
                || ("com.miui.mediaeditor".equals(pkg) && spoofedToMadrid);
        if (!needsDex) return 0;
        int patched = 0;
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            if ("com.xiaomi.aicr".equals(pkg)) {
                patched += hookAicrSearchDevices(targets);
            } else if ("com.miui.notes".equals(pkg)) {
                patched += hookNotesAiRecorder(targets);
            } else if ("com.android.soundrecorder".equals(pkg)) {
                patched += hookSoundRecorderTriState(targets);
            } else if ("com.miui.screenrecorder".equals(pkg)) {
                patched += hookScreenRecorderIsland(targets);
            } else if ("com.miui.mediaeditor".equals(pkg)) {
                patched += hookMediaEditorHardwareGuards(targets, realDevice);
            }
        } catch (Throwable failure) {
            hooks.error("flagship app-specific hooks in " + pkg, failure);
        }
        return patched;
    }

    /**
     * Fixes AICR 4.14.0 AI Search regression without spoofing Build.SOC_MODEL: resolves the
     * SearchDevicesUtils class by its device-list anchors and unlocks its 0-arg boolean gate (sv9.b).
     */
    private int hookAicrSearchDevices(DexTargets targets) throws ReflectiveOperationException {
        Class<?> searchUtils = targets.classUsing("aicr_search_devices_cls_v1",
                "SearchDevicesUtils", "sofia", "dallas", "chengde", "darwin");
        if (searchUtils == null) return 0;
        List<Method> checks = targets.matching("aicr_search_high_end_v1", () ->
                MethodMatcher.create()
                        .declaredClass(searchUtils.getName())
                        .returnType("boolean")
                        .paramCount(0)
                        .addUsingField(FieldMatcher.create()
                                .declaredClass(searchUtils.getName())
                                .name("HIGH_END_DEVICES")));
        if (checks.isEmpty()) {
            checks = targets.matching("aicr_search_high_end_dev_v1", () ->
                    MethodMatcher.create()
                            .declaredClass(searchUtils.getName())
                            .returnType("boolean")
                            .paramCount(0)
                            .addUsingField(FieldMatcher.create()
                                    .declaredClass("android.os.Build")
                                    .name("DEVICE")));
        }
        int count = 0;
        for (Method m : checks) {
            hooks.constant(m, true);
            hooks.deoptimize(m);
            count++;
        }
        return count;
    }

    /** Unlocks Notes 3.4.1.1 AI Recorder special-list gate (AIRecorderDeviceUtil / isIsSupportInSpecialList). */
    private int hookNotesAiRecorder(DexTargets targets) throws ReflectiveOperationException {
        List<Method> methods = targets.matching("notes_ai_recorder_v1", () ->
                MethodMatcher.create()
                        .returnType("boolean")
                        .paramCount(1)
                        .usingStrings(List.of("AIRecorderDeviceUtil", "isIsSupportInSpecialList"),
                                StringMatchType.Contains, false));
        int count = 0;
        for (Method m : methods) {
            hooks.constant(m, true);
            hooks.deoptimize(m);
            count++;
        }
        return count;
    }

    /** Upgrades cached SoundRecorder 8.2.6 tri-state 0 -> 1 when HyperAI is enabled. */
    private int hookSoundRecorderTriState(DexTargets targets) throws ReflectiveOperationException {
        List<Method> methods = targets.matching("soundrecorder_ai_tristate_v1", () ->
                MethodMatcher.create()
                        .returnType("int")
                        .paramCount(1)
                        .usingStrings(List.of("soundrecorder_ai_capability", "queryAiCapabilityTriState"),
                                StringMatchType.Contains, false));
        int count = 0;
        for (Method m : methods) {
            hooks.install(m, chain -> resolveSoundRecorderTriState(chain.proceed()));
            hooks.deoptimize(m);
            count++;
        }
        return count;
    }

    static Object resolveSoundRecorderTriState(Object original) {
        if (original instanceof Integer v && v == 0) return 1;
        return original;
    }

    /**
     * Unlocks ScreenRecorder's HyperIsland CN-region gate ({@code IslandCompat}) on Global ROMs
     * without mutating {@code IS_INTERNATIONAL_BUILD}. SystemUI metadata and notification checks
     * remain intact so devices whose SystemUI lacks ScreenRecorder HyperIsland stay unaffected.
     */
    private int hookScreenRecorderIsland(DexTargets targets) throws ReflectiveOperationException {
        Class<?> islandCompat = targets.classUsing("screenrecorder_island_compat_v1",
                "IslandCompat", "miui.systemui.support_screen_recorder_island");
        if (islandCompat == null) return 0;
        Method regionGate = resolveIslandRegionGate(islandCompat);
        if (regionGate == null) return 0;
        hooks.constant(regionGate, true);
        hooks.deoptimize(regionGate);
        for (Method m : islandCompat.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (Modifier.isStatic(m.getModifiers()) && m.getReturnType() == boolean.class
                    && p.length == 1 && p[0] == Context.class) {
                hooks.deoptimize(m);
            }
        }
        return 1;
    }

    /**
     * Resolves the unique 0-arg static boolean CN-region gate inside ScreenRecorder's
     * {@code IslandCompat} class without hardcoded R8 method names.
     */
    static Method resolveIslandRegionGate(Class<?> islandCompatCls) {
        if (islandCompatCls == null) return null;
        Method match = null;
        for (Method m : islandCompatCls.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isStatic(mods) || Modifier.isAbstract(mods) || m.isSynthetic() || m.isBridge()) continue;
            if (m.getReturnType() == boolean.class && m.getParameterCount() == 0) {
                if (match != null) return null; // Ambiguous
                match = m;
            }
        }
        return match;
    }

    /**
     * Preserves real SoC / NPU model selection inside MediaEditor 2.11.30+ when spoofing "madrid":
     * Xiaomi classifies "madrid" in both the Auto Video MTK list and the XRING O1/O2 NPU list
     * (mt.k0 / qt.c / qt.a), which would otherwise make Snapdragon & MediaTek devices download
     * XRING NPU models (ai_remover_xring / image_magic_matting_xring) and skip libmace.so.
     */
    private int hookMediaEditorHardwareGuards(DexTargets targets, String realDevice)
            throws ReflectiveOperationException {
        String socModel = Build.SOC_MODEL;
        String socManufacturer = Build.SOC_MANUFACTURER;
        String hardware = Build.HARDWARE;
        if (isRealXringHardware(realDevice, socModel, socManufacturer, hardware)) {
            return 0;
        }
        int count = 0;

        // 1. Auto Video SNPE HTP model selection (covers SM8850/8750/8650/8635/8550).
        String autoVideo = autoVideoModelForSoc(socModel);
        if (autoVideo != null) {
            List<Method> autoVideoMethods = targets.matching("mediaeditor_autovideo_soc_v1", () ->
                    MethodMatcher.create()
                            .returnType("java.lang.String")
                            .paramCount(0)
                            .usingStrings(List.of("auto_video_mtk", "auto_video_8850"),
                                    StringMatchType.Equals, false));
            for (Method m : autoVideoMethods) {
                hooks.constant(m, autoVideo);
                hooks.deoptimize(m);
                count++;
            }
        }

        // 2. XRING native-library gate (mt.k0.a): prevent non-XRING devices from skipping libmace.so
        //    and loading XRING-only libdmabufheap/libmnn_wrapper in MattingAlgorithm & Remover4Algorithm.
        List<Method> xringFlagMethods = targets.matching("mediaeditor_xring_flag_v1", () ->
                MethodMatcher.create()
                        .returnType("boolean")
                        .paramCount(0)
                        .addUsingField(FieldMatcher.create()
                                .declaredClass("android.os.Build")
                                .name("DEVICE"))
                        .addCaller(MethodMatcher.create()
                                .usingStrings(List.of("load xRingDownloadLibraryList failed"),
                                        StringMatchType.Equals, false)));
        for (Method m : xringFlagMethods) {
            hooks.constant(m, false);
            hooks.deoptimize(m);
            count++;
        }

        // 3. Magic Matting model download key (qt.a.a): route Snapdragon/MediaTek to their real NPU model.
        String mattingModel = mediaEditorMattingModel(realDevice, socModel, socManufacturer, hardware);
        if (mattingModel != null) {
            List<Method> mattingMethods = targets.matching("mediaeditor_matting_model_v1", () ->
                    MethodMatcher.create()
                            .returnType("java.lang.String")
                            .paramCount(0)
                            .usingStrings(List.of("image_magic_matting_sd_high", "image_magic_matting_xring"),
                                    StringMatchType.Equals, false));
            for (Method m : mattingMethods) {
                hooks.constant(m, mattingModel);
                hooks.deoptimize(m);
                count++;
            }
        }

        // 4. AI Remover / Eraser model download key (qt.a.b): route Snapdragon/MediaTek to their real NPU model.
        String removerModel = mediaEditorRemoverModel(realDevice, socModel, socManufacturer, hardware);
        if (removerModel != null) {
            List<Method> removerMethods = targets.matching("mediaeditor_remover_model_v1", () ->
                    MethodMatcher.create()
                            .returnType("java.lang.String")
                            .paramCount(0)
                            .usingStrings(List.of("ai_remover_sd_high_v2", "ai_remover_xring"),
                                    StringMatchType.Equals, false));
            for (Method m : removerMethods) {
                hooks.constant(m, removerModel);
                hooks.deoptimize(m);
                count++;
            }
        }

        return count;
    }

    static boolean isRealXringHardware(String realDevice, String socModel,
            String socManufacturer, String hardware) {
        if (realDevice != null) {
            String dev = realDevice.toLowerCase(Locale.ROOT);
            if ("lhasa".equals(dev) || "yingtian".equals(dev)) return true;
        }
        return containsIgnoreCase(socModel, "xring")
                || containsIgnoreCase(socManufacturer, "xring")
                || containsIgnoreCase(hardware, "xring");
    }

    static boolean isQualcommHardware(String socModel, String socManufacturer, String hardware) {
        if (containsIgnoreCase(socManufacturer, "qualcomm") || containsIgnoreCase(socManufacturer, "qti")) {
            return true;
        }
        if (containsIgnoreCase(hardware, "qcom")) return true;
        if (socModel != null) {
            String s = socModel.toUpperCase(Locale.ROOT);
            return s.startsWith("SM") || s.startsWith("SDM") || s.startsWith("QCS") || s.startsWith("QCM");
        }
        return false;
    }

    static boolean isMediaTekHardware(String socModel, String socManufacturer, String hardware) {
        if (containsIgnoreCase(socManufacturer, "mediatek")) return true;
        if (hardware != null && hardware.toLowerCase(Locale.ROOT).startsWith("mt")) return true;
        if (socModel != null) {
            String s = socModel.toUpperCase(Locale.ROOT);
            return s.startsWith("MT") || s.contains("DIMENSITY");
        }
        return false;
    }

    static String mediaEditorMattingModel(String realDevice, String socModel,
            String socManufacturer, String hardware) {
        if (isRealXringHardware(realDevice, socModel, socManufacturer, hardware)) return null;
        if (isQualcommHardware(socModel, socManufacturer, hardware)) return "image_magic_matting_sd_high";
        if (isMediaTekHardware(socModel, socManufacturer, hardware)) return "image_magic_matting_mtk_high";
        return null;
    }

    static String mediaEditorRemoverModel(String realDevice, String socModel,
            String socManufacturer, String hardware) {
        if (isRealXringHardware(realDevice, socModel, socManufacturer, hardware)) return null;
        if (isQualcommHardware(socModel, socManufacturer, hardware)) return "ai_remover_sd_high_v2";
        if (isMediaTekHardware(socModel, socManufacturer, hardware)) return "ai_remover_mtk_high_v2";
        return null;
    }

    static String autoVideoModelForSoc(String socModel) {
        if (socModel == null || socModel.isEmpty()) return null;
        if (socModel.contains("8850")) return "auto_video_8850";
        if (socModel.contains("8750")) return "auto_video_8750";
        if (socModel.contains("8650")) return "auto_video_8650";
        if (socModel.contains("8635")) return "auto_video_8635";
        if (socModel.contains("8550")) return "auto_video_8550";
        if (socModel.contains("8475")) return "auto_video_8475";
        if (socModel.contains("8450")) return "auto_video_8450";
        if (socModel.contains("7675")) return "auto_video_7675";
        if (socModel.contains("7635")) return "auto_video_7635";
        if (socModel.contains("7475")) return "auto_video_7475";
        return null;
    }

    private static boolean containsIgnoreCase(String value, String needle) {
        return value != null && value.toLowerCase(Locale.ROOT).contains(needle);
    }

    /**
     * HyperOS 4.1 / 18 Pro Max software unlocks inside com.android.settings (reuses existing Settings scope):
     * - InternalDeviceUtils.isAiSupportedInternal(Context) -> true (Xiaomi HyperAI Settings entry)
     * - IconDisplayCustomizationSettings.setupMobileSignalStyle() -> ThreadLocal-guarded removePreference
     *   override + reflection completion on Global ROMs (zero global Build mutation).
     */
    void installSettings() {
        if (!Features.enabled(Features.GALLERY_EDITOR_UNLOCK)) return;
        int patched = 0;
        try {
            Class<?> devUtils = Class.forName("com.android.settings.InternalDeviceUtils", false, loader);
            Method aiSupported = devUtils.getDeclaredMethod("isAiSupportedInternal", Context.class);
            if (aiSupported.getReturnType() == boolean.class) {
                hooks.constant(aiSupported, true);
                hooks.deoptimize(aiSupported);
                patched++;
            }
        } catch (Throwable ignored) { }

        if (shouldHookMobileSignalStyle(Features.allowTelephony())) {
            try {
                Class<?> iconSettings = Class.forName("com.android.settings.IconDisplayCustomizationSettings", false, loader);
                Method setup = iconSettings.getDeclaredMethod("setupMobileSignalStyle");
                if (SIGNAL_REMOVE_HOOKED.compareAndSet(false, true)) {
                    Class<?> prefGroup = Class.forName("androidx.preference.PreferenceGroup", false, loader);
                    Class<?> prefCls = Class.forName("androidx.preference.Preference", false, loader);
                    Method removePref = prefGroup.getDeclaredMethod("removePreference", prefCls);
                    Method getKey = prefCls.getMethod("getKey");
                    hooks.install(removePref, chain -> {
                        if (Boolean.TRUE.equals(IN_SIGNAL_STYLE_SETUP.get())) {
                            Object pref = chain.getArg(0);
                            if (pref != null) {
                                try {
                                    Object key = getKey.invoke(pref);
                                    if (key instanceof String k && shouldBlockSignalStyleRemoval(true, k)) {
                                        return Boolean.FALSE;
                                    }
                                } catch (Throwable ignored) { }
                            }
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(removePref);
                }
                hooks.install(setup, chain -> {
                    IN_SIGNAL_STYLE_SETUP.set(Boolean.TRUE);
                    try {
                        Object res = chain.proceed();
                        if (isInternationalBuild(loader)) {
                            completeMobileSignalStyleSetup(chain.getThisObject(), loader);
                        }
                        return res;
                    } finally {
                        IN_SIGNAL_STYLE_SETUP.remove();
                    }
                });
                hooks.deoptimize(setup);
                patched++;
            } catch (Throwable ignored) { }
        }

        if (patched > 0) {
            hooks.info("flagship Settings unlocks ready (hooks=" + patched + ")");
        }
    }

    static boolean shouldHookMobileSignalStyle(boolean hasTelephony) {
        return hasTelephony;
    }

    static boolean shouldBlockSignalStyleRemoval(boolean inSetup, String prefKey) {
        return inSetup && (PREF_MOBILE_SIGNAL_STYLE.equals(prefKey)
                || SETTING_MOBILE_STACKED_STYLE.equals(prefKey));
    }

    private static void completeMobileSignalStyleSetup(Object fragment, ClassLoader loader) {
        if (fragment == null) return;
        try {
            Class<?> cls = fragment.getClass();
            Field styleField = cls.getDeclaredField("mMobileSignalStyle");
            styleField.setAccessible(true);
            if (styleField.get(fragment) != null) return; // Stock already configured it (e.g. CN ROM).

            Method findPref = cls.getMethod("findPreference", CharSequence.class);
            Object pref = findPref.invoke(fragment, PREF_MOBILE_SIGNAL_STYLE);
            if (pref == null) return;
            styleField.set(fragment, pref);

            Method getRes = cls.getMethod("getResources");
            android.content.res.Resources res = (android.content.res.Resources) getRes.invoke(fragment);
            if (res == null) return;

            int entriesId = res.getIdentifier("mobile_signal_style_entries", "array", "com.android.settings");
            int valuesId = res.getIdentifier("mobile_signal_style_values", "array", "com.android.settings");
            int iconsId = res.getIdentifier("mobile_signal_style_icons", "array", "com.android.settings");
            if (entriesId == 0 || valuesId == 0) return;

            String[] entries = res.getStringArray(entriesId);
            String[] values = res.getStringArray(valuesId);
            pref.getClass().getMethod("setEntries", CharSequence[].class).invoke(pref, (Object) entries);
            pref.getClass().getMethod("setEntryValues", CharSequence[].class).invoke(pref, (Object) values);
            try {
                Field valsField = cls.getDeclaredField("mMobileSignalStyleValues");
                valsField.setAccessible(true);
                valsField.set(fragment, values);
            } catch (Throwable ignored) { }

            if (iconsId != 0) {
                try {
                    android.content.res.TypedArray ta = res.obtainTypedArray(iconsId);
                    try {
                        int[] icons = new int[ta.length()];
                        for (int i = 0; i < icons.length; i++) icons[i] = ta.getResourceId(i, 0);
                        pref.getClass().getMethod("setEntryIcons", int[].class).invoke(pref, (Object) icons);
                        pref.getClass().getMethod("setIconOnlyEnabled", boolean.class).invoke(pref, true);
                    } finally {
                        ta.recycle();
                    }
                } catch (Throwable ignored) { }
            }

            Class<?> listenerIf = Class.forName("androidx.preference.Preference$OnPreferenceChangeListener", false, loader);
            Method getCr = cls.getMethod("getContentResolver");
            Method setIcon = pref.getClass().getMethod("setIcon", int.class);
            Method iconResMethod = null;
            try {
                iconResMethod = cls.getDeclaredMethod("signalStyleIconRes", int.class);
                iconResMethod.setAccessible(true);
            } catch (Throwable ignored) { }
            Method resolvedIconRes = iconResMethod;
            try {
                android.content.ContentResolver initCr = (android.content.ContentResolver) getCr.invoke(fragment);
                int curVal = initCr != null ? Settings.System.getInt(initCr, SETTING_MOBILE_STACKED_STYLE, 0) : 0;
                try {
                    pref.getClass().getMethod("setValue", String.class).invoke(pref, String.valueOf(curVal));
                } catch (Throwable ignored) { }
                if (resolvedIconRes != null) {
                    int initIcon = (Integer) resolvedIconRes.invoke(fragment, curVal);
                    if (initIcon != 0) setIcon.invoke(pref, initIcon);
                }
            } catch (Throwable ignored) { }
            Object proxy = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{listenerIf}, (p, m, args) -> {
                String mName = m.getName();
                if ("onPreferenceChange".equals(mName) && args != null && args.length == 2) {
                    try {
                        int val = Integer.parseInt(String.valueOf(args[1]));
                        android.content.ContentResolver cr = (android.content.ContentResolver) getCr.invoke(fragment);
                        if (cr != null) {
                            Settings.System.putInt(cr, SETTING_MOBILE_STACKED_STYLE, val);
                        }
                        if (resolvedIconRes != null) {
                            int iconRes = (Integer) resolvedIconRes.invoke(fragment, val);
                            if (iconRes != 0) setIcon.invoke(pref, iconRes);
                        }
                        return Boolean.TRUE;
                    } catch (Throwable ignored) {
                        return Boolean.FALSE;
                    }
                }
                if ("hashCode".equals(mName)) return System.identityHashCode(p);
                if ("equals".equals(mName)) return args != null && args.length == 1 && p == args[0];
                if ("toString".equals(mName)) return "XSecurityMobileSignalStyleListener";
                return null;
            });
            pref.getClass().getMethod("setOnPreferenceChangeListener", listenerIf).invoke(pref, proxy);
        } catch (Throwable ignored) { }
    }

    /**
     * HyperOS 4.1 (OS4.0.100.1+) software unlock inside com.android.systemui:
     * directly syncs MiuiStackedModeRepository._userSettingEnabled from status_bar_mobile_stacked_style
     * on Global ROMs without mutating global miui.os.Build.IS_INTERNATIONAL_BUILD.
     */
    void installSystemUi() {
        if (!Features.enabled(Features.GALLERY_EDITOR_UNLOCK)) return;
        if (!shouldHookMobileSignalStyle(Features.allowTelephony())) return;
        int patched = 0;
        try {
            String repoName = "com.android.systemui.statusbar.pipeline.mobile.data.repository.MiuiStackedModeRepository";
            Class<?> repo = Class.forName(repoName, false, loader);
            Set<Class<?>> hookedObservers = ConcurrentHashMap.newKeySet();
            for (Constructor<?> ctor : repo.getDeclaredConstructors()) {
                hooks.install(ctor, chain -> {
                    Object res = chain.proceed();
                    Object instance = chain.getThisObject();
                    if (isInternationalBuild(loader)) {
                        syncStackedModeStateFlow(instance);
                        registerGlobalStackedObserver(instance);
                    }
                    hookStackedObservers(instance, hookedObservers);
                    return res;
                });
                hooks.deoptimize(ctor);
                patched++;
            }
        } catch (Throwable ignored) { }

        if (patched > 0) {
            hooks.info("flagship SystemUI stacked signal unlock ready (hooks=" + patched + ")");
        }
    }

    private void hookStackedObservers(Object repoInstance, Set<Class<?>> hookedObservers) {
        if (repoInstance == null) return;
        for (Field f : repoInstance.getClass().getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType().isPrimitive()) continue;
            if (!ContentObserver.class.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Object obs = f.get(repoInstance);
                if (obs == null) continue;
                Class<?> obsCls = obs.getClass();
                if (!hookedObservers.add(obsCls)) continue;
                boolean hookedAny = false;
                for (Method m : obsCls.getDeclaredMethods()) {
                    if (!"onChange".equals(m.getName()) || Modifier.isAbstract(m.getModifiers())) continue;
                    Class<?>[] p = m.getParameterTypes();
                    boolean oneArg = p.length == 1 && p[0] == boolean.class;
                    boolean twoArg = p.length == 2 && p[0] == boolean.class && p[1] == Uri.class;
                    if (!oneArg && !twoArg) continue;
                    hooks.install(m, chain -> {
                        Object res = chain.proceed();
                        if (isInternationalBuild(loader)) {
                            Object owner = findEnclosingRepo(chain.getThisObject(), repoInstance.getClass());
                            if (owner != null) syncStackedModeStateFlow(owner);
                        }
                        return res;
                    });
                    hooks.deoptimize(m);
                    hookedAny = true;
                }
                if (!hookedAny) hookedObservers.remove(obsCls);
            } catch (Throwable ignored) { }
        }
    }

    /**
     * On Global/EEA ROMs, MiuiStackedModeRepository's constructor returns early before registering
     * its own ContentObserver; attach a weak-referenced observer so toggling mobile_signal_style
     * in Settings updates SystemUI live without restarting SystemUI.
     */
    private static void registerGlobalStackedObserver(Object repoInstance) {
        if (repoInstance == null) return;
        try {
            Field ctxField = repoInstance.getClass().getDeclaredField("context");
            ctxField.setAccessible(true);
            Object ctxObj = ctxField.get(repoInstance);
            if (!(ctxObj instanceof Context ctx)) return;
            android.content.ContentResolver cr = ctx.getContentResolver();
            if (cr == null) return;
            Uri uri = Settings.System.getUriFor(SETTING_MOBILE_STACKED_STYLE);
            if (uri == null) return;
            WeakReference<Object> repoRef = new WeakReference<>(repoInstance);
            ContentObserver observer = new ContentObserver(new Handler(Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    onChange(selfChange, null);
                }

                @Override
                public void onChange(boolean selfChange, Uri changedUri) {
                    Object repo = repoRef.get();
                    if (repo == null) {
                        try { cr.unregisterContentObserver(this); } catch (Throwable ignored) { }
                        return;
                    }
                    syncStackedModeStateFlow(repo);
                }
            };
            try {
                Method regForUser = cr.getClass().getMethod("registerContentObserver",
                        Uri.class, boolean.class, ContentObserver.class, int.class);
                regForUser.invoke(cr, uri, false, observer, -1); // UserHandle.USER_ALL
            } catch (Throwable fallback) {
                cr.registerContentObserver(uri, false, observer);
            }
        } catch (Throwable ignored) { }
    }

    private static Object findEnclosingRepo(Object observer, Class<?> repoCls) {
        if (observer == null || repoCls == null) return null;
        for (Field f : observer.getClass().getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers()) && repoCls.isAssignableFrom(f.getType())) {
                try {
                    f.setAccessible(true);
                    return f.get(observer);
                } catch (Throwable ignored) { }
            }
        }
        return null;
    }

    /**
     * Reads MiuiStackedModeRepository's user stacked-signal setting (via loadSetting() or Settings.System)
     * and writes it directly into _userSettingEnabled (StateFlowImpl.setValue).
     */
    static boolean syncStackedModeStateFlow(Object repoInstance) {
        if (repoInstance == null) return false;
        try {
            Class<?> cls = repoInstance.getClass();
            Boolean enabled = readStackedSetting(repoInstance, cls);
            if (enabled == null) return false;
            Field flowField = cls.getDeclaredField("_userSettingEnabled");
            flowField.setAccessible(true);
            Object flow = flowField.get(repoInstance);
            if (flow == null) return false;
            try {
                Method setValue = flow.getClass().getMethod("setValue", Object.class);
                setValue.invoke(flow, enabled);
                return true;
            } catch (NoSuchMethodException fallback) {
                for (Method m : flow.getClass().getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (m.getName().startsWith("updateState") && p.length == 2
                            && p[0] == Object.class && p[1] == Object.class) {
                        m.setAccessible(true);
                        m.invoke(flow, null, enabled);
                        return true;
                    }
                }
                return false;
            }
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Boolean readStackedSetting(Object repoInstance, Class<?> cls) {
        try {
            Method load = cls.getDeclaredMethod("loadSetting");
            if (load.getReturnType() == boolean.class) {
                load.setAccessible(true);
                return (Boolean) load.invoke(repoInstance);
            }
        } catch (Throwable ignored) { }
        try {
            Field ctxField = cls.getDeclaredField("context");
            Field userField = cls.getDeclaredField("currentUserId");
            ctxField.setAccessible(true);
            userField.setAccessible(true);
            Object ctxObj = ctxField.get(repoInstance);
            if (!(ctxObj instanceof Context ctx)) return null;
            int userId = userField.getInt(repoInstance);
            Method getIntForUser = android.provider.Settings.System.class.getMethod(
                    "getIntForUser", android.content.ContentResolver.class, String.class, int.class, int.class);
            int val = (Integer) getIntForUser.invoke(null, ctx.getContentResolver(), SETTING_MOBILE_STACKED_STYLE, 0, userId);
            return val == 1;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean isInternationalBuild(ClassLoader loader) {
        try {
            Class<?> miuiBuild = Class.forName("miui.os.Build", false, loader);
            return Boolean.TRUE.equals(miuiBuild.getField("IS_INTERNATIONAL_BUILD").get(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static volatile long cachedArtFieldOffsetOffset = -1L;

    private boolean setStaticFinalField(Class<?> owner, String fieldName, Object value) {
        Field field;
        try {
            field = owner.getDeclaredField(fieldName);
            field.setAccessible(true);
        } catch (Throwable ignored) {
            return false;
        }
        try {
            field.set(null, value);
            return true;
        } catch (Throwable ignored) { }
        try {
            Field accessFlags = Field.class.getDeclaredField("accessFlags");
            accessFlags.setAccessible(true);
            accessFlags.setInt(field, field.getModifiers() & ~Modifier.FINAL);
            field.set(null, value);
            return true;
        } catch (Throwable ignored) { }
        return putStaticFinalObjectViaUnsafe(field, value);
    }

    /**
     * Writes a static final Object field via sun.misc.Unsafe on Android 16/17 (API 37) ART where
     * Field.accessFlags is hidden/read-only, with JVM staticFieldBase/staticFieldOffset support.
     */
    static boolean putStaticFinalObjectViaUnsafe(Field field, Object value) {
        if (field == null || field.getType().isPrimitive() || !Modifier.isStatic(field.getModifiers())) {
            return false;
        }
        try {
            field.setAccessible(true);
            field.get(null); // Ensure declaring class <clinit> ran and field offset is resolved.
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeCls.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Object u = theUnsafe.get(null);
            if (u == null) return false;
            Method putObject = unsafeCls.getMethod("putObject", Object.class, long.class, Object.class);
            try {
                Method staticBase = unsafeCls.getMethod("staticFieldBase", Field.class);
                Method staticOff = unsafeCls.getMethod("staticFieldOffset", Field.class);
                Object base = staticBase.invoke(u, field);
                long offset = ((Number) staticOff.invoke(u, field)).longValue();
                putObject.invoke(u, base, offset, value);
                return true;
            } catch (NoSuchMethodException artHasNoStaticFieldOffset) {
                // Android ART stores static fields inside the declaring Class object at Field.offset.
            }
            Method getInt = unsafeCls.getMethod("getInt", Object.class, long.class);
            Method putInt = unsafeCls.getMethod("putInt", Object.class, long.class, int.class);
            Method objectFieldOffset = unsafeCls.getMethod("objectFieldOffset", Field.class);
            long offsetOfOffset = resolveArtFieldOffsetOffset(u, getInt, putInt, objectFieldOffset);
            if (offsetOfOffset < 0L) return false;
            long fieldOffset = Integer.toUnsignedLong(((Number) getInt.invoke(u, field, offsetOfOffset)).intValue());
            putObject.invoke(u, field.getDeclaringClass(), fieldOffset, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static synchronized long resolveArtFieldOffsetOffset(
            Object u, Method getInt, Method putInt, Method objectFieldOffset) {
        if (cachedArtFieldOffsetOffset >= 0L) return cachedArtFieldOffsetOffset;
        try {
            long off = ((Number) objectFieldOffset.invoke(u, Field.class.getDeclaredField("offset"))).longValue();
            cachedArtFieldOffsetOffset = off;
            return off;
        } catch (Throwable hidden) {
            // Probe java.lang.reflect.Field object layout via android.graphics.Point.x/y.
        }
        try {
            Field probeX = android.graphics.Point.class.getDeclaredField("x");
            Field probeY = android.graphics.Point.class.getDeclaredField("y");
            int realX = ((Number) objectFieldOffset.invoke(u, probeX)).intValue();
            int realY = ((Number) objectFieldOffset.invoke(u, probeY)).intValue();
            long limit = 48L;
            try {
                Field objSize = Class.class.getDeclaredField("objectSize");
                objSize.setAccessible(true);
                int sz = objSize.getInt(Field.class);
                if (sz >= 16 && sz <= 128) limit = sz;
            } catch (Throwable ignored) { }
            for (long at = 8L; at + 4L <= limit; at += 4L) {
                if (((Number) getInt.invoke(u, probeX, at)).intValue() != realX
                        || ((Number) getInt.invoke(u, probeY, at)).intValue() != realY) continue;
                int seen;
                putInt.invoke(u, probeX, at, ~realX);
                try {
                    seen = ((Number) objectFieldOffset.invoke(u, probeX)).intValue();
                } finally {
                    putInt.invoke(u, probeX, at, realX);
                }
                if (seen == ~realX) {
                    cachedArtFieldOffsetOffset = at;
                    return at;
                }
            }
        } catch (Throwable ignored) { }
        return -1L;
    }

    static String preserveModDeviceSuffix(String original, String flagship) {
        if (original != null) {
            int sep = original.indexOf('_');
            if (sep > 0 && sep < original.length() - 1) {
                return flagship + original.substring(sep);
            }
        }
        return flagship;
    }

    static String propOverride(String key, String flagship, String marketName, boolean preserveModel) {
        if (PROP_IS_HYPER_AI.equals(key)) return "true";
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

    static boolean isSafeSupportFlag(String key) {
        if (key == null || key.isEmpty()) return false;
        String k = key.toLowerCase(Locale.ROOT);
        if (k.contains("disable") || k.contains("remove") || k.contains("hide")
                || k.contains("unsupport") || k.contains("no_") || k.contains("not_")
                || k.contains("low_end") || k.contains("low_ram") || k.contains("low_mem")
                || k.contains("low_perf") || k.contains("low_level") || k.contains("low_tier")
                || k.contains("is_low") || k.endsWith("_low")
                || k.contains("lite") || k.contains("pad") || k.contains("fold")
                || k.contains("flip") || k.contains("notch") || k.contains("hole")
                || k.contains("subscreen") || k.contains("back_screen") || k.contains("rear")
                || "support_ai_hd_icon".equals(k)) {
            return false;
        }
        return k.startsWith("support_ai_")
                || k.startsWith("support_global_ai_")
                || k.startsWith("support_service_search_ai")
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
                || "support_hd_record_param".equals(k)
                || "support_record_param".equals(k)
                || "support_voip_record".equals(k)
                || k.contains("leica");
    }
}

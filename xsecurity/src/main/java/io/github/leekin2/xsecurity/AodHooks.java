package io.github.leekin2.xsecurity;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.hardware.TriggerEvent;
import android.hardware.TriggerEventListener;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;
import java.util.WeakHashMap;

/**
 * Always-on display (com.miui.aod) options matching HyperOS AOD mod behavior: hidden features,
 * grayscale, lunar date, template unlock, fullscreen AOD, flagship performance level, screen state,
 * standard sensors, smart AOD via proximity/motion sensors, burn-in shift, timeout, battery cutoff,
 * dark-off, and AOD overlays.
 */
final class AodHooks {
    private static final float MAX_PROXIMITY_CM = 5.0f;
    /** TemplateHide bits cleared to unlock region/language/lite/model templates while keeping pad/MAX_VALUE intact. */
    private static final int TEMPLATE_UNLOCK_MASK = 1 | 2 | 16 | 32 | 256; // 307
    private static final java.util.concurrent.atomic.AtomicBoolean FULLSCREEN_FP_HOOKED =
            new java.util.concurrent.atomic.AtomicBoolean(false);
    private static final WeakHashMap<ClassLoader, Runnable> STEP_BRIDGE_LISTENERS = new WeakHashMap<>();
    private static volatile IntentFilter batteryFilter;
    private static volatile IntentFilter screenOnFilter;

    private static IntentFilter batteryFilter() {
        IntentFilter f = batteryFilter;
        if (f == null) { f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED); batteryFilter = f; }
        return f;
    }

    private static IntentFilter screenOnFilter() {
        IntentFilter f = screenOnFilter;
        if (f == null) { f = new IntentFilter(Intent.ACTION_SCREEN_ON); screenOnFilter = f; }
        return f;
    }

    private final Hooks hooks;
    private final ClassLoader loader;

    AodHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    static boolean shouldInstallDozeHooks() {
        return Features.allowAodHardware();
    }

    static boolean shouldInstallEditorFeature(String key) {
        if (Features.AOD_EDITOR_UNLOCK.equals(key)
                || Features.AOD_LUNAR.equals(key)
                || Features.AOD_KITS.equals(key)) {
            return true;
        }
        return Features.allowAodHardware();
    }

    void install() {
        if (!shouldInstallDozeHooks()) return;
        if (Features.enabled(Features.AOD_ALL)) run("AOD hidden features", this::allFeatures);
        if (Features.enabled(Features.AOD_GRAYSCALE)) run("AOD grayscale", () -> {
            Method m = bool(utils("isNeedToGrayScale"));
            hooks.constant(m, true);
            hooks.deoptimize(m);
        });
        if (Features.enabled(Features.AOD_LUNAR)) run("AOD lunar date in every language", this::lunarDate);
        if (Features.enabled(Features.AOD_EDITOR_UNLOCK)) run("AOD editor templates unlocked", this::editorUnlock);
        if (Features.enabled(Features.AOD_FULLSCREEN)) run("full screen AOD (app only)", this::fullscreenAod);
        if (Features.enabled(Features.AOD_FLAGSHIP)) run("AOD performance level", this::flagship);
        if (Features.enabled(Features.AOD_SCREEN_STATE)) run("AOD screen state", this::screenState);
        if (Features.enabled(Features.AOD_STANDARD_SENSORS)) run("standard AOD sensors", () -> AodStandardSensors.install(hooks, loader));
        if (Features.enabled(Features.AOD_SMART_SENSOR)) run("smart AOD with sensors", this::smartSensors);
        if (Features.enabled(Features.AOD_BURNIN)) run("AOD burn-in shift " + Features.intValue(Features.AOD_BURNIN_SECONDS, 10) + " s", this::burnInShift);
        if (Features.enabled(Features.AOD_TIMEOUT) || Features.enabled(Features.AOD_BATTERY_CUTOFF) || Features.enabled(Features.AOD_DARK_OFF))
            run("AOD timer, battery cutoff and darkness", this::guard);
        if (Features.enabled(Features.AOD_GLOW) || Features.enabled(Features.AOD_CHARGING)
                || Features.enabled(Features.AOD_NOW_PLAYING) || Features.enabled(Features.AOD_KITS)
                || Features.enabled(Features.AOD_GRAYSCALE)) {
            run("AOD extras", () -> new AodOverlay(hooks, loader).install());
        }
    }

    /** In the lock screen editor's own process: hidden features, flagship effects, template unlock, fullscreen, kits. */
    void installEditor() {
        boolean aodHw = Features.allowAodHardware();
        boolean flagshipInstalled = aodHw && Features.enabled(Features.AOD_FLAGSHIP);
        if (aodHw && Features.enabled(Features.AOD_ALL)) run("AOD editor hidden features", this::allFeatures);
        if (flagshipInstalled) run("AOD editor performance level", this::flagship);
        if (aodHw && Features.enabled(Features.AOD_FULLSCREEN)) run("AOD editor full screen", this::fullscreenAod);
        if (Features.enabled(Features.AOD_LUNAR)) runOptional("AOD editor lunar date", this::lunarDate, aodHw);
        if (Features.enabled(Features.AOD_EDITOR_UNLOCK)) {
            run("AOD editor templates unlocked", this::editorUnlock);
            if (shouldInstallEditorVisualEffects(aodHw, DeviceCapabilities.isTablet(), flagshipInstalled)) {
                runOptional("AOD editor visual effects", () -> editorVisualEffects(aodHw), false);
            }
        }
        if (Features.enabled(Features.AOD_KITS)) run("lock screen editor kits", () -> EditorKits.install(hooks, loader));
    }

    private interface Step { void run() throws Throwable; }

    private void run(String name, Step step) {
        try {
            step.run();
            hooks.info(name + " ready");
        } catch (Throwable failure) {
            hooks.error(name + " unavailable; stock behaviour kept", failure);
        }
    }

    private void runOptional(String name, Step step, boolean reportMissingClass) {
        try {
            step.run();
            hooks.info(name + " ready");
        } catch (ClassNotFoundException absent) {
            if (reportMissingClass) hooks.error(name + " unavailable; stock behaviour kept", absent);
        } catch (Throwable failure) {
            hooks.error(name + " unavailable; stock behaviour kept", failure);
        }
    }

    /** Only a method that really returns boolean is answered with one (a wrong type would crash System UI). */
    private static Method bool(Method m) throws NoSuchMethodException {
        if (m.getReturnType() != boolean.class) throw new NoSuchMethodException(m.getName() + " returns " + m.getReturnType());
        return m;
    }

    /** Only classes of the AOD code itself: the same name in System UI must not change all of System UI. */
    private Class<?> own(Class<?> c) throws ClassNotFoundException {
        if (c.getClassLoader() != loader) throw new ClassNotFoundException(c.getName() + " is not the AOD's own class");
        return c;
    }

    private Method utils(String name, Class<?>... types) throws ReflectiveOperationException {
        return Class.forName("com.miui.aod.Utils", false, loader).getDeclaredMethod(name, types);
    }

    private void lunarDate() throws Throwable {
        Class<?> settings = Class.forName("com.miui.aod.widget.AODSettings", false, loader);
        Method dual = settings.getDeclaredMethod("isDualClock", Context.class);
        dual.setAccessible(true);
        Method lunar = bool(settings.getDeclaredMethod("supportShowLunarDate", Context.class));
        hooks.install(lunar, chain -> !Boolean.TRUE.equals(dual.invoke(null, chain.getArg(0))));
        hooks.deoptimize(lunar);
    }

    /** Clears region/Chinese/lite/model hide bits while keeping MAX_VALUE and tablet/version guards intact. */
    static int unmaskTemplateFlags(int flags) {
        return (flags > 0 && flags != Integer.MAX_VALUE) ? (flags & ~TEMPLATE_UNLOCK_MASK) : flags;
    }

    private void editorUnlock() throws Throwable {
        Class<?> hide = Class.forName("com.miui.keyguard.editor.utils.TemplateHide", false, loader);
        Method shouldHide = bool(hide.getDeclaredMethod("shouldHide", int.class));
        hooks.install(shouldHide, chain -> {
            Object arg0 = chain.getArg(0);
            if (arg0 instanceof Integer) {
                int raw = (Integer) arg0;
                int unmasked = unmaskTemplateFlags(raw);
                if (unmasked != raw) {
                    Object[] args = chain.getArgs().toArray();
                    args[0] = unmasked;
                    return chain.proceed(args);
                }
            }
            return chain.proceed();
        });
        hooks.deoptimize(shouldHide);
    }

    /**
     * On LCD tablets (e.g. Pad 8 Pro / Pad 9 Pro Max), {@link #flagship()} is skipped because
     * Doze/AOD hardware is absent, yet {@code :keyguardeditor} still gates Home blur, glass
     * animations, and high-tier editor templates on {@code DeviceUtil}.
     */
    static boolean shouldUnlockTabletEditorLite(boolean aodHw, boolean isTablet) {
        return !aodHw && isTablet;
    }

    /**
     * Only install :keyguardeditor GPU blur/glass visual hooks via AOD_EDITOR_UNLOCK on LCD tablets
     * (where flagship() is skipped due to absent AOD hardware); OLED/low-mid phones rely strictly
     * on AOD_FLAGSHIP so AOD_EDITOR_UNLOCK never forces GPU blur or double-hooks DeviceUtil.
     */
    static boolean shouldInstallEditorVisualEffects(boolean aodHw, boolean isTablet, boolean flagshipInstalled) {
        return !flagshipInstalled && shouldUnlockTabletEditorLite(aodHw, isTablet);
    }

    static boolean isEditorVisualMethod(String name, boolean unlockTabletLite) {
        if ("supportHomeBlur".equals(name) || "supportGlassAnim".equals(name)) {
            return true;
        }
        return unlockTabletLite
                && ("isLiteDevice".equals(name) || "isLowComputeDevice".equals(name));
    }

    static boolean editorVisualReturnValue(String name) {
        return "supportHomeBlur".equals(name) || "supportGlassAnim".equals(name);
    }

    private void editorVisualEffects(boolean aodHw) throws Throwable {
        Class<?> util = own(Class.forName("com.miui.keyguard.editor.utils.DeviceUtil", false, loader));
        boolean unlockTabletLite = shouldUnlockTabletEditorLite(aodHw, DeviceCapabilities.isTablet());
        int hooked = 0;
        for (Method m : util.getDeclaredMethods()) {
            if (m.getParameterCount() != 0 || m.getReturnType() != boolean.class) continue;
            String name = m.getName();
            if (!isEditorVisualMethod(name, unlockTabletLite)) continue;
            hooks.constant(m, editorVisualReturnValue(name));
            hooks.deoptimize(m);
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("DeviceUtil visual checks not found");
    }

    /** FeatureParser keys that gate HyperOS Full Screen AOD across SystemUI, MiuiAod, Editor, and Settings. */
    static boolean isFullscreenAodFeatureKey(String key) {
        return "support_aod_fullscreen".equals(key) || "inner_screen_support_aod_fullscreen".equals(key);
    }

    /**
     * Hooks miui.util.FeatureParser.getBoolean(...) once per process so MiuiConfigs.SUPPORT_FULL_AOD
     * and com.miui.aod.Utils.SUPPORT_FULL_AOD evaluate to true from class initialization.
     */
    static void installFullscreenFeatureFlag(Hooks hooks, ClassLoader loader) {
        if (!Features.allowAodHardware()) return;
        if (!FULLSCREEN_FP_HOOKED.compareAndSet(false, true)) return;
        try {
            Class<?> fp = Class.forName("miui.util.FeatureParser", false, loader);
            int hooked = 0;
            for (Method m : fp.getDeclaredMethods()) {
                if (!"getBoolean".equals(m.getName()) || m.getReturnType() != boolean.class) continue;
                Class<?>[] params = m.getParameterTypes();
                if (params.length >= 1 && params[0] == String.class) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        if (arg0 instanceof String && isFullscreenAodFeatureKey((String) arg0)) {
                            return true;
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(m);
                    hooked++;
                }
            }
            if (hooked > 0) hooks.info("Full screen AOD FeatureParser ready (" + hooked + ")");
            else FULLSCREEN_FP_HOOKED.set(false);
        } catch (Throwable failure) {
            FULLSCREEN_FP_HOOKED.set(false);
            hooks.error("Full screen AOD FeatureParser unavailable", failure);
        }
    }

    /**
     * Matches MiuiConfigs.supportFullAod(Context) -> boolean (OS4.0.100+ gate).
     * Never matches isFlagshipDevice() so FullAodTextColorOverlayController keeps its lightweight
     * text-color overlay path on non-flagship devices.
     */
    static boolean isSystemUiFullscreenSupportMethod(String name, Class<?> returnType, Class<?>[] paramTypes) {
        return "supportFullAod".equals(name)
                && returnType == boolean.class
                && paramTypes != null
                && paramTypes.length == 1
                && paramTypes[0] == Context.class;
    }

    /**
     * Enables HyperOS 3/4 Full Screen AOD inside com.android.systemui: hooks FeatureParser before
     * MiuiConfigs.<clinit> runs (without prematurely triggering <clinit>), hooks OS4.0.100+
     * MiuiConfigs.supportFullAod(Context) before MiuiFullAodManager.<init> runs, forces Dagger to
     * instantiate the real MiuiFullAodManager instead of the no-op stub, and guarantees
     * MiuiFullAodManager.isDeviceSupport = true.
     */
    static void installSystemUiFullscreenAod(Hooks hooks, ClassLoader systemUi) {
        if (!Features.allowAodHardware()) return;
        installFullscreenFeatureFlag(hooks, systemUi);
        int hooked = 0;
        // 0. OS4.0.100+ gates MiuiFullAodManager.<init> (setting observers + full_screen_aod_support)
        // on MiuiConfigs.supportFullAod(Context). Hook only supportFullAod, never isFlagshipDevice.
        try {
            Class<?> configs = Class.forName("com.miui.utils.configs.MiuiConfigs", false, systemUi);
            for (Method m : configs.getDeclaredMethods()) {
                if (isSystemUiFullscreenSupportMethod(m.getName(), m.getReturnType(), m.getParameterTypes())) {
                    hooks.constant(m, true);
                    hooks.deoptimize(m);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }
        // 1. Ensure MiuiKeyguardModule factory never substitutes the no-op IMiuiFullAodManager stub.
        try {
            Class<?> factory = Class.forName(
                    "com.miui.keyguard.dagger.MiuiKeyguardModule_Companion_ProvidesMiuiFullAodManagerFactory",
                    false, systemUi);
            for (Method m : factory.getDeclaredMethods()) {
                if ("providesMiuiFullAodManager".equals(m.getName()) && m.getParameterCount() == 1) {
                    hooks.install(m, chain -> {
                        try {
                            Object lazy = chain.getArg(0);
                            if (lazy != null) {
                                Method get = lazy.getClass().getMethod("get");
                                get.setAccessible(true);
                                Object real = get.invoke(lazy);
                                if (real != null) return real;
                            }
                        } catch (Throwable ignored) { }
                        return chain.proceed();
                    });
                    hooks.deoptimize(m);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }
        // 2. Guarantee MiuiFullAodManager.isDeviceSupport is true even if constructed before flag flip.
        try {
            Class<?> mgr = Class.forName("com.android.keyguard.fullaod.MiuiFullAodManager", false, systemUi);
            Field devSupport = findField(mgr, "isDeviceSupport");
            if (devSupport != null && devSupport.getType() == boolean.class) {
                for (Constructor<?> ctor : mgr.getDeclaredConstructors()) {
                    hooks.install(ctor, chain -> {
                        Object res = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self != null) {
                            try {
                                if (!devSupport.getBoolean(self)) devSupport.setBoolean(self, true);
                            } catch (Throwable ignored) { }
                        }
                        return res;
                    });
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }
        hooks.info("SystemUI full screen AOD ready (hooks=" + hooked + ")");
    }

    private void fullscreenAod() throws Throwable {
        if (!Features.allowAodHardware()) return;
        installFullscreenFeatureFlag(hooks, loader);
        Class<?> utilsCls = Class.forName("com.miui.aod.Utils", false, loader);
        int hooked = 0;
        try {
            Method support = bool(utilsCls.getDeclaredMethod("isFullAodSupport", Context.class));
            hooks.constant(support, true);
            hooks.deoptimize(support);
            hooked++;
        } catch (NoSuchMethodException ignored) { }
        try {
            Method fs = bool(utilsCls.getDeclaredMethod("isSupportFsAod"));
            hooks.constant(fs, true);
            hooks.deoptimize(fs);
            hooked++;
        } catch (NoSuchMethodException ignored) { }
        try {
            Method inner = bool(utilsCls.getDeclaredMethod("isInnerScreenSupportFsAod"));
            hooks.constant(inner, true);
            hooks.deoptimize(inner);
            hooked++;
        } catch (NoSuchMethodException ignored) { }
        try {
            Method cur = bool(utilsCls.getDeclaredMethod("isCurrentScreenSupportFsAod", Context.class));
            hooks.constant(cur, true);
            hooks.deoptimize(cur);
            hooked++;
        } catch (NoSuchMethodException ignored) { }
        // OS4.0.100+ (DEV-2466.1.0.1) gates Utils.isSupportFsAod() on isAodFeatureAllowedForDevice().
        try {
            Method allowed = bool(utilsCls.getDeclaredMethod("isAodFeatureAllowedForDevice"));
            hooks.constant(allowed, true);
            hooks.deoptimize(allowed);
            hooked++;
        } catch (NoSuchMethodException ignored) { }
        // OS4.0.100+ restricts Fullscreen AOD modes/durations on LTPS panels via needLimitFullAodCapability().
        try {
            Class<?> settingsCls = Class.forName("com.miui.aod.widget.AODSettings", false, loader);
            Method limit = bool(settingsCls.getDeclaredMethod("needLimitFullAodCapability"));
            hooks.constant(limit, false);
            hooks.deoptimize(limit);
            hooked++;
        } catch (ClassNotFoundException | NoSuchMethodException ignored) { }
        for (String deoptName : new String[] {"isFsAodSameToLock", "getFsAodStyle", "isCurrentFullAod"}) {
            try {
                hooks.deoptimize(utilsCls.getDeclaredMethod(deoptName, Context.class));
            } catch (Throwable ignored) { }
        }
        if (hooked == 0) throw new NoSuchMethodException("isFullAodSupport / isSupportFsAod not found");
    }

    private void burnInShift() throws Throwable {
        Class<?> position = Class.forName("com.miui.aod.AODUpdatePositionController", false, loader);
        Field delay = position.getDeclaredField("UPDATE_POSITION_DELAY");
        delay.setAccessible(true);
        final long delayMs = Math.max(5, Math.min(3600, Features.intValue(Features.AOD_BURNIN_SECONDS, 10))) * 1000L;
        applyPositionDelay(delay, delayMs);
        // Re-apply right before updateCanMove() schedules the alarm so <clinit> or resets cannot revert it.
        try {
            Method update = position.getDeclaredMethod("updateCanMove");
            hooks.install(update, chain -> {
                try { applyPositionDelay(delay, delayMs); } catch (Throwable ignored) { }
                return chain.proceed();
            });
        } catch (NoSuchMethodException ignored) { }
    }

    private static void applyPositionDelay(Field delay, long delayMs) throws ReflectiveOperationException {
        if (delay.getType() == long.class) {
            delay.setLong(null, delayMs);
        } else if (delay.getType() == int.class) {
            delay.setInt(null, (int) delayMs);
        } else {
            throw new NoSuchFieldException("UPDATE_POSITION_DELAY has unsupported type " + delay.getType());
        }
    }

    // --- Cached Application & reflection helpers ------------------------------------------------

    private static volatile Method currentAppMethod;
    private static volatile Context cachedApp;

    private static Context currentApp() {
        Context app = cachedApp;
        if (app != null) return app;
        try {
            Method m = currentAppMethod;
            if (m == null) {
                m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                m.setAccessible(true);
                currentAppMethod = m;
            }
            Object result = m.invoke(null);
            if (result instanceof Context) {
                app = (Context) result;
                cachedApp = app;
                return app;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static Field findField(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    private static Object getField(Object target, String name) {
        if (target == null) return null;
        try {
            Field f = findField(target.getClass(), name);
            return f == null ? null : f.get(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void setField(Object target, String name, Object value) {
        if (target == null) return;
        try {
            Field f = findField(target.getClass(), name);
            if (f != null) f.set(target, value);
        } catch (Throwable ignored) { }
    }

    /** The feature checks answered with a fixed value: class, method, answer. */
    private static final String[][] ALL = {
            {"com.miui.aod.Utils", "isSupportAodAnimateDevice", "true"},
            {"com.miui.aod.Utils", "isSupportLinkageStyle", "true"},
            {"com.miui.aod.Utils", "supportAod", "true"},
            {"com.miui.aod.Utils", "supportDisplayModePage", "true"},
            {"com.miui.aod.other.step.StepUtils", "supportStepComponent", "true"},
            {"com.miui.aod.widget.AODSettings", "isSupportAodWallpaper", "true"},
            {"com.miui.aod.widget.AODSettings", "isSupportedSmartCoverDevice", "true"},
            {"com.miui.aod.widget.AODSettings", "onlySupportKeycodeGoto", "false"},
            {"com.miui.keyguard.editor.utils.CommonUtils", "checkThemeSupportDownload", "true"},
            {"com.miui.keyguard.editor.utils.DeviceUtil", "supportAod", "true"},
            {"com.miui.keyguard.editor.utils.FileUtil", "isSupportVideoDepth", "true"},
    };

    /** Step counter, AOD wallpaper, video depth wallpapers, linkage styles and theme downloads. */
    private void allFeatures() throws Throwable {
        if (!Features.allowAodHardware()) return;
        int hooked = 0;
        for (String[] f : ALL) {
            try {
                for (Method m : Class.forName(f[0], false, loader).getDeclaredMethods()) {
                    if (!m.getName().equals(f[1]) || m.getReturnType() != boolean.class) continue;
                    hooks.constant(m, Boolean.parseBoolean(f[2]));
                    hooks.deoptimize(m);
                    hooked++;
                }
            } catch (ClassNotFoundException ignored) { }
        }
        if (hooked == 0) throw new NoSuchMethodException("AOD feature checks not found");
        stepComponentBridge();
    }

    /** Same-class StepUtils methods deoptimized so Android 16/17 ART cannot inline isHealthProviderExist/stepActive. */
    static boolean shouldDeoptimizeStepUtilsMethod(String name) {
        return "isHealthProviderExist".equals(name)
                || "isStepPathValid".equals(name)
                || "queryStep".equals(name)
                || "queryStepGoal".equals(name)
                || "registerContentObserver".equals(name)
                || "stepActive".equals(name)
                || "hasAchieveTarget".equals(name);
    }

    /**
     * Resolves the step count for stock HyperOS AOD StepWidget when CN Mi Health is absent:
     * uses the live fallback step count when available, or 0 while waiting for the first
     * 1-shot hardware sensor burst so StepWidget stays visible instead of View.GONE.
     */
    static int resolveBridgeStepCount(int fallbackSteps, boolean hasStepSource) {
        if (fallbackSteps >= 0) return fallbackSteps;
        return hasStepSource ? 0 : -1;
    }

    /**
     * Bridges HyperOS AOD's built-in StepWidget (StepUtils) to LockKits' multi-source step reader
     * (com.miui.providers.steps -> hardware TYPE_STEP_COUNTER) whenever CN Mi Health
     * (com.mi.health.provider.main) is absent or inactive (e.g. Global Play Store Mi Fitness).
     */
    private void stepComponentBridge() {
        try {
            Class<?> stepUtils = Class.forName("com.miui.aod.other.step.StepUtils", false, loader);
            Class<?> stepBeanCls = Class.forName("com.miui.aod.other.step.StepBean", false, loader);
            Constructor<?> stepBeanCtor = stepBeanCls.getDeclaredConstructor(
                    String.class, String.class, String.class, String.class, String.class, String.class, String.class);
            stepBeanCtor.setAccessible(true);
            Field beanCodeField = findField(stepBeanCls, "code");

            Constructor<?> goalBeanCtor = null;
            try {
                Class<?> goalBeanCls = Class.forName("com.miui.aod.other.step.GoalLiveData$GoalBean", false, loader);
                goalBeanCtor = goalBeanCls.getDeclaredConstructor(int.class);
                goalBeanCtor.setAccessible(true);
            } catch (Throwable ignored) { }
            final Constructor<?> finalGoalBeanCtor = goalBeanCtor;

            int hooked = 0;
            for (Method m : stepUtils.getDeclaredMethods()) {
                String mn = m.getName();
                Class<?>[] params = m.getParameterTypes();
                if ("isHealthProviderExist".equals(mn) && m.getReturnType() == boolean.class
                        && params.length == 1 && params[0] == Context.class) {
                    hooks.install(m, chain -> {
                        Object real = chain.proceed();
                        if (Boolean.TRUE.equals(real)) return true;
                        Object arg0 = chain.getArg(0);
                        Context ctx = arg0 instanceof Context ? (Context) arg0 : currentApp();
                        return LockKits.hasAnyStepSource(ctx);
                    });
                    hooked++;
                } else if ("isStepPathValid".equals(mn) && m.getReturnType() == boolean.class
                        && params.length == 1 && params[0] == Context.class) {
                    hooks.install(m, chain -> {
                        Object real = chain.proceed();
                        if (Boolean.TRUE.equals(real)) return true;
                        Object arg0 = chain.getArg(0);
                        Context ctx = arg0 instanceof Context ? (Context) arg0 : currentApp();
                        return LockKits.hasAnyStepSource(ctx);
                    });
                    hooked++;
                } else if ("queryStep".equals(mn) && m.getReturnType() == stepBeanCls
                        && params.length == 1 && params[0] == Context.class) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        Context ctx = arg0 instanceof Context ? (Context) arg0 : currentApp();
                        Object stock = null;
                        if (hasStockHealthProvider(ctx)) {
                            stock = chain.proceed();
                            if (isStepBeanActive(stock, beanCodeField)) return stock;
                        }
                        LockKits.StepData data = LockKits.readStepData(ctx);
                        int steps = resolveBridgeStepCount(
                                data != null ? data.steps : -1,
                                LockKits.hasAnyStepSource(ctx));
                        if (steps < 0) return stock;
                        ensureStepLiveDataBridge(loader);
                        try {
                            // unit must be "" (never null) because StepWidget concatenates content + unit.
                            return stepBeanCtor.newInstance("0", "", String.valueOf(steps), "", null, null, null);
                        } catch (Throwable ignored) {
                            return stock;
                        }
                    });
                    hooked++;
                } else if ("queryStepGoal".equals(mn) && finalGoalBeanCtor != null
                        && params.length == 1 && params[0] == Context.class) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        Context ctx = arg0 instanceof Context ? (Context) arg0 : currentApp();
                        if (hasStockHealthProvider(ctx)) {
                            Object stock = chain.proceed();
                            if (stock != null) return stock;
                        }
                        if (!LockKits.hasAnyStepSource(ctx)) return null;
                        try {
                            return finalGoalBeanCtor.newInstance(10000);
                        } catch (Throwable ignored) {
                            return null;
                        }
                    });
                    hooked++;
                } else if ("registerContentObserver".equals(mn) && params.length == 3
                        && params[0] == Context.class && params[2] == String.class) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        Context ctx = arg0 instanceof Context ? (Context) arg0 : currentApp();
                        if (hasStockHealthProvider(ctx)) {
                            try { return chain.proceed(); } catch (Throwable ignored) { }
                        }
                        // CN Mi Health absent: avoid SecurityException on missing com.mi.health.provider.main,
                        // wire hardware sensor updates, and observe com.miui.providers.steps when present.
                        ensureStepLiveDataBridge(loader);
                        Object obs = chain.getArg(1);
                        if (ctx != null && obs instanceof android.database.ContentObserver) {
                            try (android.content.ContentProviderClient cpc =
                                    ctx.getContentResolver().acquireContentProviderClient("com.miui.providers.steps")) {
                                if (cpc != null) {
                                    ctx.getContentResolver().registerContentObserver(
                                            android.net.Uri.parse("content://com.miui.providers.steps/item"),
                                            false, (android.database.ContentObserver) obs);
                                }
                            } catch (Throwable ignored) { }
                        }
                        return null;
                    });
                    hooked++;
                }
                if (shouldDeoptimizeStepUtilsMethod(mn)) {
                    hooks.deoptimize(m);
                }
            }
            // Also deoptimize StepLiveData / GoalLiveData and UI/AOD callers of supportStepComponent() against ART inlining.
            deoptimizeStepSupportCallers();
            if (hooked > 0) hooks.info("AOD StepUtils bridge ready (" + hooked + ")");
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable failure) {
            hooks.error("AOD StepUtils bridge unavailable", failure);
        }
    }

    /**
     * Matches BaseStyleSelectView step-component callers without hardcoding R8 lambda hashes:
     * includes named setup methods plus boolean-parameterized synthetic $r8$lambda$ toggle handlers.
     */
    static boolean shouldDeoptimizeBaseStyleMethod(String name, Class<?>[] paramTypes) {
        if (name == null) return false;
        if ("initStyleInfoSelected".equals(name)
                || "initStyleInfoSelectedInner".equals(name)
                || "configSelectView".equals(name)
                || "onCheckedChanged".equals(name)) {
            return true;
        }
        if (name.startsWith("$r8$lambda$") && paramTypes != null) {
            for (Class<?> p : paramTypes) {
                if (p == boolean.class) return true;
            }
        }
        return false;
    }

    private void deoptimizeStepSupportCallers() {
        String[][] targets = {
                {"com.miui.aod.other.step.StepLiveData", "registerObserver", "unRegisterObserver", "needEventBus", "startPolling", "freshData"},
                {"com.miui.aod.other.step.GoalLiveData", "registerObserver", "unRegisterObserver", "needEventBus", "freshData"},
                {"com.miui.aod.AODView", "onAttachedToWindow"},
                {"com.miui.aod.components.view.AodContainerView", "showStepWidget", "setupStepWidget"},
                {"com.miui.aod.common.StyleInfo", "isStepComponentSwitchOn"},
                {"com.miui.aod.components.widget.WidgetSwitcherGroup", "enableByStyleInfo"}
        };
        for (String[] spec : targets) {
            try {
                Class<?> cls = Class.forName(spec[0], false, loader);
                for (Method m : cls.getDeclaredMethods()) {
                    String mn = m.getName();
                    for (int i = 1; i < spec.length; i++) {
                        if (spec[i].equals(mn)) {
                            hooks.deoptimize(m);
                            break;
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }
        try {
            Class<?> baseStyle = Class.forName("com.miui.aod.components.view.BaseStyleSelectView", false, loader);
            for (Method m : baseStyle.getDeclaredMethods()) {
                if (shouldDeoptimizeBaseStyleMethod(m.getName(), m.getParameterTypes())) {
                    hooks.deoptimize(m);
                }
            }
        } catch (Throwable ignored) { }
    }

    static boolean hasStockHealthProvider(Context context) {
        if (context == null) return false;
        try (android.content.ContentProviderClient cpc =
                context.getContentResolver().acquireContentProviderClient("com.mi.health.provider.main")) {
            return cpc != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isStepBeanActive(Object bean, Field codeField) {
        if (bean == null || codeField == null) return false;
        try {
            return "0".equals(codeField.get(bean));
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Triggers StepLiveData.getInstance().freshData(); when force==true, clears
     * ComponentLiveData.mLastFreshData first so its 2-second throttle never drops a 1-shot sensor update.
     */
    static void refreshStepLiveData(ClassLoader aodLoader, boolean force) {
        if (aodLoader == null) return;
        try {
            Class<?> liveCls = Class.forName("com.miui.aod.other.step.StepLiveData", false, aodLoader);
            Object inst = liveCls.getMethod("getInstance").invoke(null);
            if (inst == null) return;
            if (force) {
                Field lastFresh = findField(inst.getClass(), "mLastFreshData");
                if (lastFresh != null && lastFresh.getType() == long.class) {
                    lastFresh.setLong(inst, 0L);
                }
            }
            liveCls.getMethod("freshData").invoke(inst);
        } catch (Throwable ignored) { }
    }

    /** Keeps one strong listener per AOD ClassLoader so hardware sensor updates refresh StepLiveData immediately. */
    private static void ensureStepLiveDataBridge(ClassLoader aodLoader) {
        if (aodLoader == null) return;
        Runnable listener;
        synchronized (STEP_BRIDGE_LISTENERS) {
            if (STEP_BRIDGE_LISTENERS.containsKey(aodLoader)) return;
            final WeakReference<ClassLoader> loaderRef = new WeakReference<>(aodLoader);
            listener = () -> refreshStepLiveData(loaderRef.get(), true);
            STEP_BRIDGE_LISTENERS.put(aodLoader, listener);
        }
        LockKits.addStepUpdateListener(listener);
    }

    /** Maps XApps AOD perf tier (1=balanced, 2=balanced+effects, 3=flagship) to HyperOS 4 computilityV2 level. */
    static int computilityLevelV2ForPerfLevel(int perfLevel) {
        if (perfLevel >= 3) return 4;
        if (perfLevel >= 2) return 3;
        return 2;
    }

    /** Animations, clock transform and effect templates of a flagship, whatever the phone reports. */
    private void flagship() throws Throwable {
        Class<?> device = own(Class.forName("miuix.device.DeviceUtils", false, loader));
        // 1 balanced, 2 balanced with flagship effects, 3 flagship.
        int level = Features.intValue(Features.AOD_PERF_LEVEL, 3);
        Field tier = device.getDeclaredField(level >= 3 ? "HIGH" : "MIDDLE");
        tier.setAccessible(true);
        final int tierValue = tier.getInt(null);
        for (Method m : device.getDeclaredMethods()) {
            if (!m.getName().startsWith("getDeviceLevel") || m.getReturnType() != int.class) continue;
            hooks.constant(m, tierValue);
            hooks.deoptimize(m);
        }
        // OS4.0.100+ (DEV-2466.1.0.1) adds DeviceUtils.getComputilityLevelV2() inside com.miui.aod's own copy.
        try {
            Method compuV2 = device.getDeclaredMethod("getComputilityLevelV2");
            if (compuV2.getReturnType() == int.class) {
                hooks.constant(compuV2, computilityLevelV2ForPerfLevel(level));
                hooks.deoptimize(compuV2);
            }
        } catch (NoSuchMethodException ignored) { }
        try {
            Class<?> util = own(Class.forName("com.miui.keyguard.editor.utils.DeviceUtil", false, loader));
            boolean effects = level >= 2;
            String[][] specs = {
                    {"isCpuAndGpuHighLevel", String.valueOf(effects)},
                    {"isLiteDevice", "false"},
                    {"isLowComputeDevice", "false"},
                    {"supportHomeBlur", "true"},
                    {"supportGlassAnim", "true"},
            };
            for (String[] spec : specs) {
                try {
                    Method m = bool(util.getDeclaredMethod(spec[0]));
                    hooks.constant(m, Boolean.parseBoolean(spec[1]));
                    hooks.deoptimize(m);
                } catch (NoSuchMethodException ignored) { }
            }
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable failure) {
            hooks.error("AOD DeviceUtil flagship hooks unavailable", failure);
        }
    }

    /**
     * The display state the AOD asks for while dozing: Doze, Doze suspend (stock) or plain On,
     * which keeps an LCD lit when it shows black in doze.
     */
    private void screenState() throws Throwable {
        int rawWanted = Features.intValue(Features.AOD_SCREEN_STATE_VALUE, 4);
        // Only valid Display states: 2 = ON (LCD), 3 = DOZE, 4 = DOZE_SUSPEND (stock OLED).
        final int wanted = (rawWanted == 2 || rawWanted == 3 || rawWanted == 4) ? rawWanted : 4;
        Class<?> state = Class.forName("com.miui.aod.doze.DozeMachine$State", false, loader);
        Method screen = state.getDeclaredMethod("screenState");
        if (screen.getReturnType() != int.class) throw new NoSuchMethodException("screenState does not return int");
        hooks.install(screen, chain -> {
            Object value = chain.proceed();
            if (value instanceof Integer) {
                int v = (Integer) value;
                if (v == 3 || v == 4) return wanted;
            }
            return value;
        });
        hooks.deoptimize(screen);
    }

    // --- Smart AOD without the attention camera ------------------------------------------------

    private static final long SMART_MOTION_WINDOW_MS = 4000L;
    private static final long SMART_TRIGGER_DEBOUNCE_MS = 1500L;
    private static final int XM_PICKUP_SENSOR = 33171036;
    private static final int TYPE_PICK_UP_GESTURE = 25;
    private static final int TYPE_MOTION_DETECT = 30;
    private static final int TYPE_SIGNIFICANT_MOTION = 17;

    private static final WeakHashMap<Object, SmartSession> SMART_SESSIONS = new WeakHashMap<>();
    private static volatile boolean emulate;

    /**
     * Smart mode asks an attention camera whether someone looks at the phone. Where there is none,
     * proximity + pickup/motion sensors stand in: uncovered and recently moved/picked up counts as
     * present. Phones with real AON hardware keep using it.
     */
    private void smartSensors() throws Throwable {
        Class<?> manager = Class.forName("com.miui.aod.attention.AttentionManager", false, loader);
        Class<?> callback = Class.forName("com.miui.aod.attention.AttentionManager$AttentionCallback", false, loader);
        Class<?> connCallback = null;
        try { connCallback = Class.forName("com.miui.aod.attention.AttentionManager$ConnectionCallback", false, loader); }
        catch (ClassNotFoundException ignored) { }

        Method directOnSuccess = null;
        for (Method m : callback.getMethods()) {
            if ("onSuccess".equals(m.getName())) {
                directOnSuccess = m;
                if (m.getParameterCount() == 3) break;
            }
        }
        if (directOnSuccess == null) throw new NoSuchMethodException("AttentionCallback.onSuccess not found");
        directOnSuccess.setAccessible(true);

        Constructor<?> stubCtor = null;
        Method stubOnSuccess = null;
        try {
            Class<?> stubCls = Class.forName("com.miui.aod.attention.AttentionManager$IAttentionCallbackStub", false, loader);
            Class<?> wakeLockCls = Class.forName("com.miui.aod.util.wakelock.WakeLock", false, loader);
            stubCtor = stubCls.getDeclaredConstructor(Handler.class, callback, wakeLockCls);
            stubCtor.setAccessible(true);
            stubOnSuccess = stubCls.getDeclaredMethod("onSuccess", int.class, long.class);
            stubOnSuccess.setAccessible(true);
        } catch (Throwable ignored) { }

        final Constructor<?> finalStubCtor = stubCtor;
        final Method finalStubOnSuccess = stubOnSuccess;
        final Method finalDirectOnSuccess = directOnSuccess;
        final Class<?> finalConnCallback = connCallback;

        Method support = bool(manager.getDeclaredMethod("supportAttention", Context.class));
        hooks.install(support, chain -> {
            Object real = chain.proceed();
            if (Boolean.TRUE.equals(real)) return true;
            Object arg0 = chain.getArg(0);
            if (arg0 instanceof Context && hasProximitySensor((Context) arg0)) {
                emulate = true;
                return true;
            }
            return false;
        });
        hooks.deoptimize(support);

        int hookedCheck = 0;
        for (Method m : manager.getDeclaredMethods()) {
            String name = m.getName();
            if ("bind".equals(name)) {
                final boolean hasConnArg = finalConnCallback != null
                        && m.getParameterCount() == 1 && m.getParameterTypes()[0] == finalConnCallback;
                hooks.install(m, chain -> {
                    Object self = chain.getThisObject();
                    if (!shouldEmulate(self)) return chain.proceed();
                    Object cb = hasConnArg ? chain.getArg(0) : null;
                    if (cb != null) setField(self, "mConnectionCallback", cb);
                    SmartSession session = getOrCreateSession(self, finalStubCtor, finalStubOnSuccess, finalDirectOnSuccess);
                    if (session == null) return chain.proceed();
                    session.start();
                    if (cb != null) {
                        Handler h = session.handler();
                        h.post(() -> {
                            try {
                                Method recon = cb.getClass().getMethod("onReconnected");
                                recon.setAccessible(true);
                                recon.invoke(cb);
                            } catch (Throwable ignored) { }
                        });
                    }
                    return null;
                });
            } else if ("unbind".equals(name)) {
                hooks.install(m, chain -> {
                    Object self = chain.getThisObject();
                    SmartSession removed;
                    synchronized (SMART_SESSIONS) { removed = SMART_SESSIONS.remove(self); }
                    if (removed != null) {
                        removed.stop();
                        return null;
                    }
                    return chain.proceed();
                });
            } else if ("cancelAttentionCheck".equals(name)) {
                hooks.install(m, chain -> {
                    Object self = chain.getThisObject();
                    SmartSession session;
                    synchronized (SMART_SESSIONS) { session = SMART_SESSIONS.get(self); }
                    if (session != null) {
                        session.cancelPending();
                        return null;
                    }
                    return chain.proceed();
                });
            } else if ("checkAttention".equals(name) && m.getParameterCount() >= 1 && m.getParameterTypes()[0] == callback) {
                hookedCheck++;
                hooks.install(m, chain -> {
                    Object self = chain.getThisObject();
                    if (!shouldEmulate(self)) return chain.proceed();
                    Object cb = chain.getArg(0);
                    if (cb == null) return null;
                    SmartSession session = getOrCreateSession(self, finalStubCtor, finalStubOnSuccess, finalDirectOnSuccess);
                    if (session == null) return chain.proceed();
                    Object stub = session.checkNow(cb);
                    return m.getReturnType() == void.class ? null : stub;
                });
            }
        }
        if (hookedCheck == 0) throw new NoSuchMethodException("checkAttention not found");
    }

    private static boolean hasProximitySensor(Context context) {
        try {
            SensorManager sm = context.getSystemService(SensorManager.class);
            return sm != null && (sm.getDefaultSensor(Sensor.TYPE_PROXIMITY, true) != null
                    || sm.getDefaultSensor(Sensor.TYPE_PROXIMITY) != null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean shouldEmulate(Object attentionManager) {
        if (!emulate || attentionManager == null) return false;
        // If real Xiaomi AON service is bound, never intercept.
        return getField(attentionManager, "mAttentionService") == null;
    }

    private static SmartSession getOrCreateSession(Object attentionManager, Constructor<?> stubCtor,
            Method stubOnSuccess, Method directOnSuccess) {
        synchronized (SMART_SESSIONS) {
            SmartSession existing = SMART_SESSIONS.get(attentionManager);
            if (existing != null) return existing;
            Object ctxObj = getField(attentionManager, "mContext");
            Context ctx = ctxObj instanceof Context ? (Context) ctxObj : currentApp();
            if (ctx == null) return null;
            SensorManager sm = ctx.getSystemService(SensorManager.class);
            if (sm == null) return null;
            SmartSession created = new SmartSession(attentionManager, sm, stubCtor, stubOnSuccess, directOnSuccess);
            SMART_SESSIONS.put(attentionManager, created);
            return created;
        }
    }

    /** Per-AttentionManager proximity + pickup/motion session emulating attention presence. */
    private static final class SmartSession implements SensorEventListener {
        private final WeakReference<Object> managerRef;
        private final SensorManager sm;
        private final Constructor<?> stubCtor;
        private final Method stubOnSuccess;
        private final Method directOnSuccess;
        private Sensor prox;
        private Sensor motion;
        private boolean oneShot;
        private volatile boolean near;
        private boolean firstCheck = true;
        private long lastMotion;
        private long lastTrigger;
        private Object lastCallback;
        private Runnable pending;
        private volatile boolean started;

        private final TriggerEventListener trigger = new TriggerEventListener() {
            @Override public void onTrigger(TriggerEvent event) {
                onMotionDetected();
                synchronized (SmartSession.this) {
                    if (started && motion != null && oneShot) {
                        try { sm.requestTriggerSensor(this, motion); } catch (Throwable ignored) { }
                    }
                }
            }
        };

        SmartSession(Object manager, SensorManager sm, Constructor<?> stubCtor,
                Method stubOnSuccess, Method directOnSuccess) {
            this.managerRef = new WeakReference<>(manager);
            this.sm = sm;
            this.stubCtor = stubCtor;
            this.stubOnSuccess = stubOnSuccess;
            this.directOnSuccess = directOnSuccess;
        }

        Handler handler() {
            Object h = getField(managerRef.get(), "mHandler");
            return h instanceof Handler ? (Handler) h : mainHandler();
        }

        synchronized void start() {
            firstCheck = true;
            near = false;
            lastMotion = SystemClock.elapsedRealtime();
            if (started) return;
            started = true;
            if (prox == null) {
                prox = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY, true);
                if (prox == null) prox = sm.getDefaultSensor(Sensor.TYPE_PROXIMITY);
            }
            Handler h = handler();
            if (prox != null) {
                try { sm.registerListener(this, prox, SensorManager.SENSOR_DELAY_NORMAL, h); }
                catch (Throwable ignored) { }
            }
            if (motion == null) {
                int[] candidates = {XM_PICKUP_SENSOR, TYPE_PICK_UP_GESTURE, TYPE_MOTION_DETECT, TYPE_SIGNIFICANT_MOTION};
                for (int type : candidates) {
                    Sensor s = sm.getDefaultSensor(type, true);
                    if (s != null) { motion = s; break; }
                }
                oneShot = motion != null && motion.getReportingMode() == Sensor.REPORTING_MODE_ONE_SHOT;
            }
            if (motion != null) {
                try {
                    if (oneShot) sm.requestTriggerSensor(trigger, motion);
                    else sm.registerListener(this, motion, SensorManager.SENSOR_DELAY_NORMAL, h);
                } catch (Throwable ignored) { }
            }
        }

        synchronized void stop() {
            started = false;
            cancelPending();
            try { sm.unregisterListener(this); } catch (Throwable ignored) { }
            if (motion != null && oneShot) {
                try { sm.cancelTriggerSensor(trigger, motion); } catch (Throwable ignored) { }
            }
            lastCallback = null;
        }

        synchronized void cancelPending() {
            if (pending != null) {
                handler().removeCallbacks(pending);
                pending = null;
            }
            lastCallback = null;
        }

        synchronized Object checkNow(Object callback) {
            lastCallback = callback;
            if (!started) start();
            Object stub = newStub(callback);
            int present = (near || (!firstCheck && SystemClock.elapsedRealtime() - lastMotion >= SMART_MOTION_WINDOW_MS)) ? 0 : 1;
            firstCheck = false;
            Handler h = handler();
            if (pending != null) h.removeCallbacks(pending);
            final Object deliveryTarget = stub != null ? stub : callback;
            final boolean isStub = stub != null;
            final int result = present;
            final Runnable[] holder = new Runnable[1];
            Runnable task = () -> {
                synchronized (SmartSession.this) {
                    if (pending != holder[0] || !started || lastCallback == null) return;
                    pending = null;
                }
                deliver(deliveryTarget, isStub, result);
            };
            holder[0] = task;
            pending = task;
            h.postDelayed(task, 250L);
            return stub;
        }

        private Object newStub(Object callback) {
            if (stubCtor == null) return null;
            Object mgr = managerRef.get();
            if (mgr == null) return null;
            try {
                Object h = getField(mgr, "mHandler");
                Object wl = getField(mgr, "mWakeLock");
                return stubCtor.newInstance(h instanceof Handler ? h : mainHandler(), callback, wl);
            } catch (Throwable t) {
                Log.w("XSecurity", "smart AOD stub", t);
                return null;
            }
        }

        private void deliver(Object target, boolean isStub, int result) {
            try {
                long now = SystemClock.elapsedRealtime();
                if (isStub && stubOnSuccess != null) {
                    stubOnSuccess.invoke(target, result, now);
                } else if (directOnSuccess.getParameterCount() == 3) {
                    directOnSuccess.invoke(target, null, result, now);
                } else if (directOnSuccess.getParameterCount() == 2) {
                    directOnSuccess.invoke(target, result, now);
                }
            } catch (Throwable t) {
                Log.w("XSecurity", "smart AOD deliver", t);
            }
        }

        private void onMotionDetected() {
            long now = SystemClock.elapsedRealtime();
            Object cb;
            synchronized (this) {
                lastMotion = now;
                if (near || lastCallback == null || now - lastTrigger < SMART_TRIGGER_DEBOUNCE_MS) return;
                lastTrigger = now;
                cb = lastCallback;
            }
            Object stub = newStub(cb);
            deliver(stub != null ? stub : cb, stub != null, 1);
        }

        @Override public void onSensorChanged(SensorEvent event) {
            if (event == null || event.sensor == null || event.values == null || event.values.length == 0) return;
            if (event.sensor.getType() != Sensor.TYPE_PROXIMITY) {
                onMotionDetected();
                return;
            }
            float val = event.values[0];
            if (!Float.isFinite(val) || val < 0f) return;
            float maxRange = event.sensor.getMaximumRange();
            boolean nowNear = val < maxRange && val < MAX_PROXIMITY_CM;
            boolean wasNear = near;
            near = nowNear;
            if (wasNear && !nowNear) onMotionDetected();
        }

        @Override public void onAccuracyChanged(Sensor sensor, int accuracy) { }
    }

    // --- Auto-off timer and battery cutoff ------------------------------------------------------

    private static volatile Handler mainHandler;
    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) { h = new Handler(Looper.getMainLooper()); mainHandler = h; }
        return h;
    }
    private static final ThreadLocal<Boolean> HIDING_FOR_DARK = new ThreadLocal<>();
    private static Runnable pendingHide;
    private static BroadcastReceiver screenOnReceiver;
    private static Context screenOnContext;

    /**
     * The AOD hides itself a while after it appears (until the screen is woken again), and does not
     * appear below the chosen battery level unless the phone is charging.
     */
    private void guard() throws Throwable {
        Class<?> controller = Class.forName("com.miui.aod.doze.MiuiShowStyleController", false, loader);
        Method show = controller.getDeclaredMethod("onShowDoze", boolean.class, boolean.class);
        show.setAccessible(true);
        Method hide = controller.getDeclaredMethod("hideDoze");
        hide.setAccessible(true);
        boolean timer = Features.enabled(Features.AOD_TIMEOUT);
        boolean cutoff = Features.enabled(Features.AOD_BATTERY_CUTOFF);
        boolean dark = Features.enabled(Features.AOD_DARK_OFF);
        long timeout = Math.max(5, Features.intValue(Features.AOD_TIMEOUT_SECONDS, 60)) * 1000L;
        int level = Math.max(1, Math.min(100, Features.intValue(Features.AOD_BATTERY_CUTOFF_PERCENT, 15)));
        hooks.install(hide, chain -> {
            if (!Boolean.TRUE.equals(HIDING_FOR_DARK.get())) {
                cancelPendingHide();
                if (dark) stopDarkness(true);
            }
            return chain.proceed();
        });
        hooks.install(show, chain -> {
            boolean visible = (boolean) chain.getArg(0);
            Object self = chain.getThisObject();
            Context ctx = controllerContext(self);
            if (!visible) {
                // Only keep darkness sensors/timeout alive when hideDoze() itself triggered this
                // onShowDoze(false) under HIDING_FOR_DARK; any external onShowDoze(false) ends the
                // AOD session and must stop wake-up sensors immediately.
                if (!Boolean.TRUE.equals(HIDING_FOR_DARK.get())) {
                    cancelPendingHide();
                    if (dark) stopDarkness(true);
                }
                return chain.proceed();
            }
            if (cutoff && lowBattery(ctx, level)) {
                cancelPendingHide();
                if (dark) stopDarkness(true);
                Object[] args = chain.getArgs().toArray();
                args[0] = false;
                return chain.proceed(args);
            }
            if (dark) watchDarkness(ctx, self, show, hide, true);
            if (dark && inDark) {
                if (timer) armTimeoutOnce(self, ctx, hide, true, timeout);
                Object[] args = chain.getArgs().toArray();
                args[0] = false;
                return chain.proceed(args);
            }
            Object result = chain.proceed();
            // Arm the timeout once per AOD session (do not reset on periodic onShowDoze(true) refreshes).
            if (timer) {
                armTimeoutOnce(self, ctx, hide, dark, timeout);
            }
            return result;
        });
    }

    private static void armTimeoutOnce(Object self, Context ctx, Method hide, boolean dark, long timeout) {
        synchronized (AodHooks.class) {
            if (pendingHide != null) return;
        }
        WeakReference<Object> selfRef = new WeakReference<>(self);
        WeakReference<Context> ctxRef = new WeakReference<>(ctx);
        final Runnable[] holder = new Runnable[1];
        Runnable later = () -> {
            BroadcastReceiver toUnreg = null;
            Context toUnregCtx = null;
            synchronized (AodHooks.class) {
                if (pendingHide != holder[0]) return;
                pendingHide = null;
                if (darkListener == null) {
                    toUnreg = screenOnReceiver;
                    toUnregCtx = screenOnContext;
                    screenOnReceiver = null;
                    screenOnContext = null;
                }
            }
            unregisterScreenOnQuietly(toUnregCtx, toUnreg);
            if (dark) stopDarkness(true);
            Context c = ctxRef.get();
            if (c == null) c = currentApp();
            if (c != null && screenOn(c)) return;
            Object target = selfRef.get();
            if (target == null) return;
            try { hide.invoke(target); } catch (Throwable t) { Log.w("XSecurity", "AOD timer", t); }
        };
        holder[0] = later;
        boolean armed = false;
        synchronized (AodHooks.class) {
            if (pendingHide == null) {
                pendingHide = later;
                armed = true;
            }
        }
        if (armed) {
            ensureScreenOnReceiver(ctx);
            runLater(ctx, later, timeout);
        }
    }

    private static Context controllerContext(Object controller) {
        Object c = getField(controller, "mContext");
        return c instanceof Context ? (Context) c : currentApp();
    }

    private static void cancelPendingHide() {
        Runnable old;
        BroadcastReceiver toUnreg = null;
        Context toUnregCtx = null;
        synchronized (AodHooks.class) {
            old = pendingHide;
            pendingHide = null;
            if (darkListener == null) {
                toUnreg = screenOnReceiver;
                toUnregCtx = screenOnContext;
                screenOnReceiver = null;
                screenOnContext = null;
            }
        }
        unregisterScreenOnQuietly(toUnregCtx, toUnreg);
        if (old != null) cancelLater(old);
    }

    /** Watches ACTION_SCREEN_ON only while a timeout alarm or darkness sensor is active (Binder IPC outside lock). */
    private static void ensureScreenOnReceiver(Context context) {
        if (context == null) return;
        synchronized (AodHooks.class) {
            if (screenOnReceiver != null || (pendingHide == null && darkListener == null)) return;
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                cancelPendingHide();
                stopDarkness(true);
            }
        };
        try {
            app.registerReceiver(receiver, screenOnFilter(), Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable ignored) {
            return;
        }
        boolean keep = false;
        synchronized (AodHooks.class) {
            if (screenOnReceiver == null && (pendingHide != null || darkListener != null)) {
                screenOnReceiver = receiver;
                screenOnContext = app;
                keep = true;
            }
        }
        if (!keep) unregisterScreenOnQuietly(app, receiver);
    }

    private static void unregisterScreenOnQuietly(Context app, BroadcastReceiver receiver) {
        if (receiver != null && app != null) {
            try { app.unregisterReceiver(receiver); } catch (Throwable ignored) { }
        }
    }

    // --- A timer that also runs in doze -----------------------------------------------------------

    private static final Map<Runnable, AlarmManager.OnAlarmListener> ALARMS = new HashMap<>();
    private static final Map<Runnable, WeakReference<AlarmManager>> ALARM_MANAGERS = new HashMap<>();

    /**
     * Handler delays use uptime, which stands still while the phone dozes, so the AOD could stay
     * on for hours. A wake-up alarm on the elapsed clock fires on time; the handler is only the
     * fallback when no alarm can be set.
     */
    private static void runLater(Context context, Runnable task, long delay) {
        Context ctx = context != null ? context : currentApp();
        AlarmManager alarms = ctx == null ? null : ctx.getSystemService(AlarmManager.class);
        if (alarms == null) {
            mainHandler().postDelayed(task, delay);
            return;
        }
        AlarmManager.OnAlarmListener listener = () -> {
            synchronized (ALARMS) {
                ALARMS.remove(task);
                ALARM_MANAGERS.remove(task);
            }
            task.run();
        };
        long triggerAt = SystemClock.elapsedRealtime() + delay;
        synchronized (ALARMS) {
            ALARMS.put(task, listener);
            ALARM_MANAGERS.put(task, new WeakReference<>(alarms));
        }
        try {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, "xapps:aod-timeout", listener, mainHandler());
        } catch (SecurityException noExact) {
            try {
                alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, "xapps:aod-timeout", listener, mainHandler());
            } catch (Throwable t) {
                synchronized (ALARMS) { ALARMS.remove(task); ALARM_MANAGERS.remove(task); }
                mainHandler().postDelayed(task, delay);
            }
        } catch (Throwable t) {
            synchronized (ALARMS) { ALARMS.remove(task); ALARM_MANAGERS.remove(task); }
            mainHandler().postDelayed(task, delay);
        }
    }

    private static void cancelLater(Runnable task) {
        mainHandler().removeCallbacks(task);
        AlarmManager.OnAlarmListener listener;
        WeakReference<AlarmManager> amRef;
        synchronized (ALARMS) {
            listener = ALARMS.remove(task);
            amRef = ALARM_MANAGERS.remove(task);
        }
        if (listener == null) return;
        try {
            AlarmManager alarms = amRef == null ? null : amRef.get();
            if (alarms == null) {
                Context context = currentApp();
                alarms = context == null ? null : context.getSystemService(AlarmManager.class);
            }
            if (alarms != null) alarms.cancel(listener);
        } catch (Throwable ignored) { }
    }

    // --- Screen off in darkness or a pocket -----------------------------------------------------

    private static volatile boolean inDark;
    private static SensorEventListener darkListener;
    private static Runnable darkChange;
    private static SensorManager darkSensors;
    private static WeakReference<Object> darkController;

    private static void stopDarkness(boolean resetState) {
        SensorEventListener oldListener;
        SensorManager oldSensors;
        Runnable oldChange;
        BroadcastReceiver toUnreg = null;
        Context toUnregCtx = null;
        synchronized (AodHooks.class) {
            oldListener = darkListener;
            oldSensors = darkSensors;
            oldChange = darkChange;
            darkListener = null;
            darkSensors = null;
            darkChange = null;
            darkController = null;
            if (resetState) inDark = false;
            if (pendingHide == null) {
                toUnreg = screenOnReceiver;
                toUnregCtx = screenOnContext;
                screenOnReceiver = null;
                screenOnContext = null;
            }
        }
        unregisterScreenOnQuietly(toUnregCtx, toUnreg);
        if (oldChange != null) cancelLater(oldChange);
        if (oldListener != null && oldSensors != null) {
            try { oldSensors.unregisterListener(oldListener); } catch (Throwable ignored) { }
        }
    }

    private static boolean screenOn(Context context) {
        try {
            PowerManager pm = context == null ? null : context.getSystemService(PowerManager.class);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * While the AOD may show, the light and proximity sensors are watched: in a dark room or a
     * pocket for two seconds the AOD hides, and it comes back when it is light again.
     */
    private static void watchDarkness(Context context, Object controller, Method show, Method hide, boolean visible) {
        if (context == null) context = currentApp();
        if (context == null) return;
        if (screenOn(context) || !visible) {
            stopDarkness(true);
            return;
        }
        synchronized (AodHooks.class) {
            if (darkListener != null && darkController != null && darkController.get() == controller) return;
        }
        stopDarkness(false);
        final Context ctx = context;
        try {
            SensorManager sensors = ctx.getSystemService(SensorManager.class);
            if (sensors == null) return;
            Sensor light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT, false);
            if (light == null) light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT, true);
            Sensor near = sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY, true);
            if (near == null) near = sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY, false);
            if (light == null && near == null) return;
            final float proxThreshold;
            if (near != null) {
                float maxRange = near.getMaximumRange();
                proxThreshold = maxRange > 0f ? Math.min(maxRange, MAX_PROXIMITY_CM) : 0f;
            } else {
                proxThreshold = 0f;
            }
            final WeakReference<Object> ctrlRef = new WeakReference<>(controller);
            final float[] lux = {100f};
            final boolean[] hasLight = {false};
            final boolean[] covered = {false};
            final SensorEventListener listener = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) {
                    if (e == null || e.sensor == null || e.values == null || e.values.length == 0) return;
                    if (screenOn(ctx)) { stopDarkness(true); return; }
                    float val = e.values[0];
                    if (!Float.isFinite(val) || val < 0f) return;
                    if (e.sensor.getType() == Sensor.TYPE_LIGHT) {
                        lux[0] = val;
                        hasLight[0] = true;
                    } else {
                        covered[0] = val < proxThreshold;
                    }
                    boolean dimLight = hasLight[0]
                            ? (inDark ? (lux[0] < 3.5f) : (lux[0] < 1.5f))
                            : inDark;
                    boolean nowDark = dimLight || covered[0];
                    Runnable toCancel = null;
                    Runnable toSchedule = null;
                    synchronized (AodHooks.class) {
                        if (darkListener != this) return;
                        if (nowDark == inDark) {
                            toCancel = darkChange;
                            darkChange = null;
                        } else if (darkChange == null) {
                            final SensorEventListener selfListener = this;
                            toSchedule = new Runnable() {
                                @Override public void run() {
                                    if (screenOn(ctx)) {
                                        stopDarkness(true);
                                        return;
                                    }
                                    Object ctrl;
                                    synchronized (AodHooks.class) {
                                        if (darkListener != selfListener || darkChange != this) return;
                                        darkChange = null;
                                        ctrl = ctrlRef.get();
                                        if (ctrl != null) inDark = nowDark;
                                    }
                                    if (ctrl == null) {
                                        stopDarkness(true);
                                        return;
                                    }
                                    try {
                                        if (nowDark) {
                                            HIDING_FOR_DARK.set(Boolean.TRUE);
                                            try { hide.invoke(ctrl); } finally { HIDING_FOR_DARK.remove(); }
                                        } else {
                                            show.invoke(ctrl, true, true);
                                        }
                                    } catch (Throwable t) {
                                        Log.w("XSecurity", "AOD darkness", t);
                                    }
                                }
                            };
                            darkChange = toSchedule;
                        }
                    }
                    if (toCancel != null) cancelLater(toCancel);
                    if (toSchedule != null) runLater(ctx, toSchedule, 2000L);
                }
                @Override public void onAccuracyChanged(Sensor s, int a) { }
            };
            synchronized (AodHooks.class) {
                darkSensors = sensors;
                darkListener = listener;
                darkController = ctrlRef;
            }
            ensureScreenOnReceiver(ctx);
            boolean anyRegistered = false;
            try {
                if (light != null) anyRegistered |= sensors.registerListener(listener, light, SensorManager.SENSOR_DELAY_NORMAL, mainHandler());
                if (near != null) anyRegistered |= sensors.registerListener(listener, near, SensorManager.SENSOR_DELAY_NORMAL, mainHandler());
            } catch (Throwable t) {
                try { sensors.unregisterListener(listener); } catch (Throwable ignored) { }
                throw t;
            }
            boolean stale;
            BroadcastReceiver toUnreg = null;
            Context toUnregCtx = null;
            synchronized (AodHooks.class) {
                stale = (darkListener != listener);
                if (!anyRegistered && !stale) {
                    darkListener = null;
                    darkSensors = null;
                    darkController = null;
                    if (pendingHide == null) {
                        toUnreg = screenOnReceiver;
                        toUnregCtx = screenOnContext;
                        screenOnReceiver = null;
                        screenOnContext = null;
                    }
                }
            }
            unregisterScreenOnQuietly(toUnregCtx, toUnreg);
            if (stale) {
                try { sensors.unregisterListener(listener); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            stopDarkness(false);
            Log.w("XSecurity", "AOD darkness sensors", t);
        }
    }

    private static boolean lowBattery(Context context, int level) {
        try {
            Context ctx = context != null ? context : currentApp();
            if (ctx == null) return false;
            BatteryManager bm = ctx.getSystemService(BatteryManager.class);
            if (bm != null) {
                if (bm.isCharging()) return false;
                int cap = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CAPACITY);
                if (cap >= 0 && cap <= 100) return cap < level;
            }
            Intent battery = ctx.registerReceiver(null, batteryFilter());
            if (battery == null) return false;
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
            if (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL) return false;
            if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return false;
            int rawLevel = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            if (rawLevel < 0) return false;
            int now = rawLevel * 100 / Math.max(1, battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
            return now < level;
        } catch (Throwable t) {
            return false;
        }
    }
}

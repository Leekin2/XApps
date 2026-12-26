package io.github.leekin2.xsecurity;

import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;

/**
 * Security app features from kashi's modded Security Center (Mods Center, used with the author's
 * permission). Kashi's code is not included: each feature is written anew as a hook on the stock
 * app, at the places his patch changes.
 */
final class KashiSecurityHooks {
    private final Hooks hooks;
    private final ClassLoader loader;

    KashiSecurityHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    /** The security scan always shows 100 and never asks to fix anything to raise it. */
    void lockScore(DexTargets targets) throws Throwable {
        int hooked = 0;
        // The stored score and the points taken off it.
        for (Method m : targets.usingStrings("kashi_score_stored", "int", "key_score_in_security")) { hooks.constant(m, 100); hooked++; }
        for (Method m : targets.usingStrings("kashi_score_minus", "int", "key_minus_score_in_security_exclude_virus")) { hooks.constant(m, 0); hooked++; }
        for (Method m : targets.usingStrings("kashi_score_predict", "int", "getMinusPredictScore------------------------------------------------ ")) { hooks.constant(m, 0); hooked++; }
        Class<?> manager = Class.forName("com.miui.securityscan.scanner.ScoreManager", false, loader);
        // The live sum of risky items: an int() method that walks GroupModel.getModelList() and sums AbsModel.getScore().
        boolean riskSumHooked = false;
        try {
            List<Method> riskSums = targets.matching("kashi_score_risk_sum", () ->
                    org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                            .declaredClass(manager.getName())
                            .returnType("int").paramCount(0)
                            .addInvoke(org.luckypray.dexkit.query.matchers.MethodMatcher.create().name("getModelList"))
                            .addInvoke(org.luckypray.dexkit.query.matchers.MethodMatcher.create().name("getScore")));
            for (Method m : riskSums) {
                hooks.constant(m, 0);
                hooked++;
                riskSumHooked = true;
            }
        } catch (Throwable ignored) { }
        if (!riskSumHooked) {
            try {
                Method m = manager.getDeclaredMethod("l");
                if (m.getReturnType() == int.class) { hooks.constant(m, 0); hooked++; }
            } catch (NoSuchMethodException ignored) { }
        }
        Class<?> text = Class.forName("com.miui.common.customview.ScoreTextView", false, loader);
        hooks.install(text.getDeclaredMethod("setScore", int.class), chain -> {
            Object[] args = chain.getArgs().toArray();
            args[0] = 100;
            return chain.proceed(args);
        });
        hooked++;
        if (hooked < 3) throw new NoSuchMethodException("Score methods not found (" + hooked + ")");
    }

    /**
     * Frosted glass blur on Game Turbo and Video Toolbox panels (kashi's KashiPanelGlass.apply).
     * Hooks BlurUtils (com.miui.common.utils.n) so panel blur always activates with translucent
     * glass blend colors instead of falling back to an opaque solid background.
     */
    void panelGlassBlur(DexTargets targets) throws Throwable {
        List<Class<?>> blurClasses = targets.classesUsing("kashi_panel_blur", "setMiBackgroundBlendColors", "setPassWindowBlurEnabled");
        if (blurClasses.isEmpty()) {
            try { blurClasses = List.of(Class.forName("com.miui.common.utils.n", false, loader)); }
            catch (ClassNotFoundException ignored) { }
        }
        int hooked = 0;
        for (Class<?> blur : blurClasses) {
            // Only hook BlurUtils classes that own the 3-arg (ViewGroup, int, Context) helper;
            // excludes MIUIX generic blur helpers such as oq.m.
            if (!isBlurUtilsClass(blur)) continue;
            for (Method m : blur.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == boolean.class && p.length == 1 && p[0] == android.content.Context.class) {
                    hooks.constant(m, true);
                    hooked++;
                } else if (m.getReturnType() == void.class && p.length == 3
                        && android.view.ViewGroup.class.isAssignableFrom(p[0])
                        && p[1] == int.class && p[2] == android.content.Context.class) {
                    hooks.install(m, chain -> {
                        Object res = chain.proceed();
                        try {
                            android.view.ViewGroup vg = (android.view.ViewGroup) chain.getArg(0);
                            android.content.Context ctx = (android.content.Context) chain.getArg(2);
                            if (vg != null && ctx != null) applyGlass(vg, ctx);
                        } catch (Throwable ignored) { }
                        return res;
                    });
                    hooked++;
                }
            }
        }
        if (hooked == 0) throw new NoSuchMethodException("Toolbox blur helper not found");
    }

    static boolean isBlurUtilsClass(Class<?> cls) {
        if (cls == null) return false;
        for (Method m : cls.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == void.class && p.length == 3
                    && android.view.ViewGroup.class.isAssignableFrom(p[0])
                    && p[1] == int.class && p[2] == android.content.Context.class) {
                return true;
            }
        }
        return false;
    }

    private static volatile boolean glassMethodsInit;
    private static Method mPassWindowBlur, mBgBlurMode, mBgBlurRadius, mViewBlurMode, mBgBlendColors;

    private static void initGlassMethods() {
        if (glassMethodsInit) return;
        synchronized (KashiSecurityHooks.class) {
            if (glassMethodsInit) return;
            Class<?> vc = android.view.View.class;
            try { mPassWindowBlur = vc.getMethod("setPassWindowBlurEnabled", boolean.class); } catch (Throwable ignored) { }
            try { mBgBlurMode = vc.getMethod("setMiBackgroundBlurMode", int.class); } catch (Throwable ignored) { }
            try { mBgBlurRadius = vc.getMethod("setMiBackgroundBlurRadius", int.class); } catch (Throwable ignored) { }
            try { mViewBlurMode = vc.getMethod("setMiViewBlurMode", int.class); } catch (Throwable ignored) { }
            try { mBgBlendColors = vc.getMethod("setMiBackgroundBlendColors", java.util.ArrayList.class); } catch (Throwable ignored) { }
            glassMethodsInit = true;
        }
    }

    private static void applyGlass(android.view.ViewGroup view, android.content.Context ctx) {
        try {
            initGlassMethods();
            boolean dark = (ctx.getResources().getConfiguration().uiMode
                    & android.content.res.Configuration.UI_MODE_NIGHT_MASK)
                    == android.content.res.Configuration.UI_MODE_NIGHT_YES;
            if (mPassWindowBlur != null) try { mPassWindowBlur.invoke(view, true); } catch (Throwable ignored) { }
            if (mBgBlurMode != null) try { mBgBlurMode.invoke(view, 1); } catch (Throwable ignored) { }
            if (mBgBlurRadius != null) try { mBgBlurRadius.invoke(view, 80); } catch (Throwable ignored) { }
            if (mViewBlurMode != null) try { mViewBlurMode.invoke(view, 1); } catch (Throwable ignored) { }
            if (mBgBlendColors != null) {
                java.util.ArrayList<android.graphics.Point> blend = new java.util.ArrayList<>(2);
                if (dark) {
                    blend.add(new android.graphics.Point(0x88181A1E, 3));
                    blend.add(new android.graphics.Point(0x28FFFFFF, 15));
                } else {
                    blend.add(new android.graphics.Point(0xB8F5F7FA, 3));
                    blend.add(new android.graphics.Point(0x24000000, 15));
                }
                try { mBgBlendColors.invoke(view, blend); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    // --- Hidden features turned on (version-independent via DexKit) -----------------------------

    /** Answers every feature check of one group across Security 13.6-13.9+ via DexKit. */
    void flags(String group, DexTargets targets) throws Throwable {
        if ("CALL".equals(group) && !Features.allowTelephony()) {
            return;
        }
        java.util.Map<Method, Object> resolved = KashiFlags.resolveGroup(group, targets, loader);
        if (resolved.isEmpty()) throw new NoSuchMethodException("No " + group + " feature checks found");
        int hooked = 0;
        for (java.util.Map.Entry<Method, Object> entry : resolved.entrySet()) {
            Object val = entry.getValue();
            if (val instanceof KashiFlags.SensorGate gate) {
                hooks.install(entry.getKey(), chain -> gate.isSatisfied() ? Boolean.TRUE : chain.proceed());
                hooks.deoptimize(entry.getKey());
            } else {
                hooks.constant(entry.getKey(), val);
            }
            hooked++;
        }
        if ("ADS".equals(group)) {
            hooked += disableTelemetryAndAdsNops(targets);
        } else if ("GAME".equals(group)) {
            keepGameToolboxOpenOnSubpanels(targets);
            hooked += gyroBoostGlobalHighlight(targets);
        } else if ("CALL".equals(group)) {
            clearStaleCallCamProps();
            hooked += hookCallTranslationSiProp(targets);
        }
        hooks.info(group + " features: " + hooked + " on");
    }

    /** Stops SecurityCenter's built-in analytics/ad trackers, monthly report opt-in, and MiSafetyDetect upload. */
    private int disableTelemetryAndAdsNops(DexTargets targets) {
        String[][] nops = {
                {"com.miui.analytics.StatManager", "adTrack", "3"},
                {"com.miui.analytics.StatManager", "setAccessNetworkEnable", "1"},
                {"com.miui.analytics.StatManager", "track", "1"},
                {"com.miui.analytics.StatManager", "track", "2"},
                {"com.miui.analytics.StatManager", "track", "3"},
                {"com.miui.analytics.StatManager", "trackAppMan", "2"},
                {"com.miui.analytics.StatManager", "trackNetworkAssistant", "2"},
                {"com.miui.analytics.StatManager", "trackPluginEvent", "4"},
                {"com.miui.analytics.StatManager", "trackV2", "1"},
                {"com.miui.analytics.StatManager", "trackV2", "2"},
        };
        int count = 0;
        for (String[] entry : nops) {
            try {
                Class<?> cls = Class.forName(entry[0], false, loader);
                int argc = Integer.parseInt(entry[2]);
                for (Method m : cls.getDeclaredMethods()) {
                    if (m.getName().equals(entry[1]) && m.getParameterCount() == argc && m.getReturnType() == void.class) {
                        hooks.constant(m, null);
                        count++;
                        break;
                    }
                }
            } catch (Throwable ignored) { }
        }
        // Version-independent void setters for appmanager ads, update notify, and monthly report opt-in.
        for (String[] spec : new String[][] {
                {"kf_nop_am_ads", "am_ads_enable"},
                {"kf_nop_am_upd", "am_update_app_notify"},
                {"kf_nop_month_rep", "key_month_report_enabled"},
        }) {
            try {
                for (Method m : targets.usingStrings(spec[0], "void", spec[1])) {
                    if (m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class) {
                        hooks.constant(m, null);
                        count++;
                    }
                }
            } catch (Throwable ignored) { }
        }
        try {
            Class<?> safety = Class.forName("com.xiaomi.security.xsof.MiSafetyDetectService", false, loader);
            Method onBind = safety.getDeclaredMethod("onBind", android.content.Intent.class);
            if (android.os.IBinder.class.isAssignableFrom(onBind.getReturnType())) {
                hooks.constant(onBind, null);
                count++;
            }
        } catch (Throwable ignored) { }
        return count;
    }

    /**
     * HyperOS 4.1 SimultaneousInterpretationUtils sysprop gate: unlocks call translation only when
     * the real com.xiaomi.aiasst.vision.call.translation ContentProvider resolves on the device.
     */
    private int hookCallTranslationSiProp(DexTargets targets) {
        int count = 0;
        try {
            Class<?> siCompanion = targets.classUsing("kf_cls_w8_ha", "isSupportCallTranslation", "ruyi", "rothko");
            if (siCompanion == null) return 0;
            for (Method m : targets.inClassUsing("kf_call_w8h_si_prop", siCompanion, "boolean", 0,
                    "persist.sys.translate.state.supportCallTranslation")) {
                hooks.install(m, chain -> isCallTranslationProviderAvailable() ? true : chain.proceed());
                hooks.deoptimize(m);
                count++;
            }
        } catch (Throwable ignored) { }
        return count;
    }

    private static volatile Boolean cachedCallTranslationProvider;

    private static boolean isCallTranslationProviderAvailable() {
        Boolean cached = cachedCallTranslationProvider;
        if (cached != null) return cached;
        try {
            android.content.Context app = (android.content.Context) Class.forName("android.app.ActivityThread")
                    .getMethod("currentApplication").invoke(null);
            if (app == null) return false;
            android.content.pm.ProviderInfo info = app.getPackageManager()
                    .resolveContentProvider("com.xiaomi.aiasst.vision.call.translation", 0);
            boolean ok = info != null && "com.xiaomi.aiasst.vision".equals(info.packageName);
            cachedCallTranslationProvider = ok;
            return ok;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Clears stale video-call camera props left stuck on devices without hardware face-tracking/gesture support. */
    private static void clearStaleCallCamProps() {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties");
            Method get = sp.getMethod("get", String.class, String.class);
            Method set = sp.getMethod("set", String.class, String.class);
            String[][] groups = {
                    {"persist.vendor.camera.facetracker.support", "persist.vendor.camera.facetracker.active", "persist.vendor.camera.facetracker.enable"},
                    {"persist.vendor.camera.gesture.emoji.support", "persist.vendor.camera.gesture.emoji.active", "persist.vendor.camera.gesture.emoji.enable"},
            };
            for (String[] g : groups) {
                String supported = (String) get.invoke(null, g[0], "");
                if ("true".equalsIgnoreCase(supported) || "1".equals(supported)) continue;
                for (int i = 1; i < g.length; i++) {
                    String v = (String) get.invoke(null, g[i], "");
                    if ("true".equalsIgnoreCase(v) || "1".equals(v)) {
                        try { set.invoke(null, g[i], "false"); } catch (Throwable ignored) { }
                    }
                }
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Prevents Game Turbo from auto-closing its side panel when opening Enhanced Visuals,
     * Performance Config, Smotion, or AI Net Accelerate across both CN and Global builds.
     */
    private void keepGameToolboxOpenOnSubpanels(DexTargets targets) {
        try {
            Class<?> itemEnum = targets.classUsing("kf_gb_func_enum",
                    "PERFORMANCE_CONFIG", "GAME_DISPLAY_ENHANCE", "SMOTION", "AI_NET_ACCELERATE");
            if (itemEnum == null) return;
            List<Method> closers = targets.matching("kf_gb_subpanel_close", () -> org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                    .returnType("void").paramTypes("android.content.Context", itemEnum.getName()));
            for (Method closeCheck : closers) {
                if (!java.lang.reflect.Modifier.isStatic(closeCheck.getModifiers())) continue;
                hooks.install(closeCheck, chain -> {
                    Object item = chain.getArg(1);
                    if (item != null && shouldKeepGameToolboxOpen(item.toString())) {
                        return null;
                    }
                    return chain.proceed();
                });
            }
        } catch (Throwable ignored) { }
    }

    static boolean shouldKeepGameToolboxOpen(String itemName) {
        return "PERFORMANCE_CONFIG".equals(itemName)
                || "GAME_DISPLAY_ENHANCE".equals(itemName)
                || "SMOTION".equals(itemName)
                || "AI_NET_ACCELERATE".equals(itemName)
                || "COOLING_FAN".equals(itemName);
    }

    /**
     * Fixes Xiaomi's Global ROM UI bug in {@code GyroBoostHelper} where toggling Gyro Boost skips
     * updating the button's selected icon/text highlight when {@code Build.IS_INTERNATIONAL_BUILD}
     * is true. Resolves both the toggle {@code (String, View) -> boolean} and highlight
     * {@code (View, boolean) -> void} methods purely by signature (0 hardcoded R8 names).
     */
    private int gyroBoostGlobalHighlight(DexTargets targets) {
        try {
            Class<?> helper = targets.classUsing("kf_gb_gyro_helper_v1",
                    "GyroBoostHelper", "ro.miui.support.gyroboost");
            if (helper == null) return 0;
            Method toggle = resolveGyroToggleMethod(helper);
            Method highlight = resolveGyroHighlightMethod(helper);
            if (toggle == null || highlight == null) return 0;
            highlight.setAccessible(true);
            hooks.install(toggle, chain -> {
                Object result = chain.proceed();
                if (isInternationalBuild(loader)
                        && result instanceof Boolean state
                        && chain.getArg(1) instanceof android.view.View view) {
                    try {
                        highlight.invoke(null, view, state);
                    } catch (Throwable ignored) { }
                }
                return result;
            });
            hooks.deoptimize(toggle);
            return 1;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** Resolves unique static {@code (String, View) -> boolean} toggle method on GyroBoostHelper. */
    static Method resolveGyroToggleMethod(Class<?> helper) {
        if (helper == null) return null;
        Method match = null;
        for (Method m : helper.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!java.lang.reflect.Modifier.isStatic(mods) || java.lang.reflect.Modifier.isAbstract(mods)
                    || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == boolean.class && p.length == 2
                    && p[0] == String.class && p[1] == android.view.View.class) {
                if (match != null) return null; // Ambiguous
                match = m;
            }
        }
        return match;
    }

    /** Resolves unique static {@code (View, boolean) -> void} highlight method on GyroBoostHelper. */
    static Method resolveGyroHighlightMethod(Class<?> helper) {
        if (helper == null) return null;
        Method match = null;
        for (Method m : helper.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!java.lang.reflect.Modifier.isStatic(mods) || java.lang.reflect.Modifier.isAbstract(mods)
                    || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == void.class && p.length == 2
                    && p[0] == android.view.View.class && p[1] == boolean.class) {
                if (match != null) return null; // Ambiguous
                match = m;
            }
        }
        return match;
    }

    private static boolean isInternationalBuild(ClassLoader loader) {
        try {
            return Class.forName("miui.os.Build", false, loader)
                    .getField("IS_INTERNATIONAL_BUILD")
                    .getBoolean(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    // --- App info: MIUI permission editor ------------------------------------------------------

    /**
     * App info shows the "Permissions" row of the MIUI (China) permission editor for every app,
     * not only for the few Xiaomi lists it is meant for. Scoped strictly to com.miui.appmanager.*
     * so HyperAI's AgentPrivacy-Utils (se.o) is never hooked.
     */
    void forceCnPermissions(DexTargets targets) throws Throwable {
        int hooked = 0;
        for (Method m : targets.matching("kashi_am_lists_v2", () ->
                org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                        .declaredClass(org.luckypray.dexkit.query.matchers.ClassMatcher.create()
                                .className("com.miui.appmanager.",
                                        org.luckypray.dexkit.query.enums.StringMatchType.StartsWith)
                                .usingStrings(List.of("com.miui.greenguard", "com.android.browser")))
                        .modifiers(java.lang.reflect.Modifier.STATIC)
                        .returnType("boolean")
                        .paramCount(1)
                        .paramTypes("java.lang.String"))) {
            if (!isCnPermissionConfigClass(m.getDeclaringClass().getName())) continue;
            hooks.constant(m, true);
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("Permission editor row check not found");
    }

    static boolean isCnPermissionConfigClass(String className) {
        return className != null && className.startsWith("com.miui.appmanager.");
    }

    // --- Game Turbo: block the shade from the toolbox -------------------------------------------

    /** Toolbox item id; Game Turbo uses 100200xx and 1003xxxx for its own. */
    static final int SHADE_ITEM = 10029901;
    private static final String SHADE_PREF = "pref_function_shiled_pull_notification_bar";
    private static final String SHADE_STATE_SETTING = "xsecurity_game_shade_pkgs";
    private static volatile Object shadeService;
    private static volatile boolean restartingShade;
    private static volatile android.database.ContentObserver shadeObserver;
    private static Method shadeStart, shadeStop, shadeRead, shadeGet, shadeSet;

    /**
     * A "Block shade" button in the game toolbox switches Game Turbo's own "no notification shade
     * in games" setting, and applies it to the running game at once.
     */
    void gameShade(DexTargets targets) throws Throwable {
        // The toolbox list: (Context, String, int) -> List, with Game Turbo's own item ids.
        List<Method> lists = targets.matching("kashi_toolbox_list", () -> org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                .returnType("java.util.List").paramTypes("android.content.Context", "java.lang.String", "int").usingNumbers(10020200));
        if (lists.isEmpty()) throw new NoSuchMethodException("Toolbox list not found");
        Class<?> item = resolveToolboxItemClass(targets, lists.get(0));
        java.lang.reflect.Constructor<?> make = item.getDeclaredConstructor(int.class, String.class, int.class);
        make.setAccessible(true);
        final String itemName = item.getName();
        // Tapping the button: (String, int, item, Context, View) -> boolean handles toolbox taps.
        List<Method> clicks = targets.matching("kashi_toolbox_click", () -> org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                .returnType("boolean").paramTypes("java.lang.String", "int", itemName, "android.content.Context", "android.view.View"));
        if (clicks.isEmpty()) throw new NoSuchMethodException("Toolbox click not found");
        // Resolve the 0-arg int id getter statically from clicks' call graph (NEVER instantiate item
        // during onPackageReady, because item.<init> triggers GameBooster static initializers before Application exists).
        final Method[] idRef = { resolveToolboxItemIdGetterStatic(targets, item, clicks) };
        for (Method m : lists) hooks.install(m, chain -> {
            Object result = chain.proceed();
            if (result instanceof List) {
                try {
                    android.content.Context context = chain.getArg(0) instanceof android.content.Context c ? c : app();
                    if (context == null) return result;
                    @SuppressWarnings("unchecked") List<Object> list = (List<Object>) result;
                    Method id = ensureToolboxItemIdGetter(idRef, item, make);
                    if (id == null) return result;
                    for (Object existing : list) {
                        if (existing != null && item.isInstance(existing) && (int) id.invoke(existing) == SHADE_ITEM) return result;
                    }
                    int icon = context.getResources().getIdentifier("game_toolbox_slow_charge_notification_icon", "drawable", context.getPackageName());
                    // Before the Settings item, which Game Turbo keeps last.
                    int at = Math.max(0, list.size() - 1);
                    list.add(at, make.newInstance(SHADE_ITEM, shadeTitle(), icon));
                } catch (Throwable t) {
                    android.util.Log.w("XSecurity", "game shade list inject", t);
                }
            }
            return result;
        });

        // Game Turbo keeps the setting in its own settings provider; use its static getter and setter.
        for (Method m : targets.usingStrings("kashi_shade_get", "boolean", SHADE_PREF))
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class) shadeGet = m;
        for (Method m : targets.usingStrings("kashi_shade_set", "void", SHADE_PREF))
            if (java.lang.reflect.Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1 && m.getParameterTypes()[0] == boolean.class) shadeSet = m;
        if (shadeGet == null || shadeSet == null) throw new NoSuchMethodException("Game shade setting not found");
        shadeGet.setAccessible(true); shadeSet.setAccessible(true);

        // The service that applies the setting when a game starts and stops.
        List<Method> start = targets.usingStrings("kashi_shade_start", "void", "misShieldPullNotificationBar...start ");
        List<Method> stop = targets.usingStrings("kashi_shade_stop", "void", "misShieldPullNotificationBar...stop");
        if (start.isEmpty() || stop.isEmpty()) throw new NoSuchMethodException("Game shade service not found");
        shadeStart = start.get(0);
        shadeStop = stop.get(0);
        // Locate the exact settings-reader method on the shade service class (invokes shadeGet or references SHADE_PREF).
        Class<?> shadeOwner = shadeStart.getDeclaringClass();
        String shadeGetDesc = new org.luckypray.dexkit.wrap.DexMethod(shadeGet).serialize();
        List<Method> readers = targets.matching("kashi_shade_read", () -> org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                .declaredClass(shadeOwner.getName())
                .returnType("void").paramCount(0)
                .addInvoke(org.luckypray.dexkit.query.matchers.MethodMatcher.create().descriptor(shadeGetDesc)));
        for (Method m : readers) {
            if (!m.equals(shadeStart) && !m.equals(shadeStop)) { shadeRead = m; break; }
        }
        if (shadeRead == null) {
            List<Method> prefReaders = targets.matching("kashi_shade_read_pref", () -> org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                    .declaredClass(shadeOwner.getName())
                    .returnType("void").paramCount(0)
                    .usingStrings(List.of(SHADE_PREF)));
            for (Method m : prefReaders) {
                if (!m.equals(shadeStart) && !m.equals(shadeStop)) { shadeRead = m; break; }
            }
        }
        if (shadeRead == null) {
            // Safe fallback only when there is a single unambiguous public void () candidate.
            List<Method> fallback = new ArrayList<>();
            for (Method m : shadeOwner.getDeclaredMethods()) {
                int mod = m.getModifiers();
                if (m.getReturnType() == void.class && m.getParameterCount() == 0
                        && java.lang.reflect.Modifier.isPublic(mod) && !java.lang.reflect.Modifier.isStatic(mod)
                        && !m.equals(shadeStart) && !m.equals(shadeStop)) {
                    fallback.add(m);
                }
            }
            if (fallback.size() == 1) shadeRead = fallback.get(0);
        }
        if (shadeRead == null) throw new NoSuchMethodException("Game shade settings reader not found");
        shadeStart.setAccessible(true); shadeStop.setAccessible(true); shadeRead.setAccessible(true);
        hooks.install(shadeStart, chain -> {
            shadeService = chain.getThisObject();
            android.content.Context ctx = app();
            String pkg = currentGamePkg(ctx);
            activeGamePkg = pkg;
            if (ctx != null && !restartingShade) {
                registerShadeObserver(ctx);
            }
            if (ctx != null && pkg != null) {
                try {
                    Boolean saved = readPerGameShadePref(ctx, pkg);
                    if (saved != null) {
                        shadeSet.invoke(null, saved);
                        shadeRead.invoke(shadeService);
                        applyStatusBarShade(ctx, saved);
                    }
                } catch (Throwable ignored) { }
            }
            return chain.proceed();
        });
        hooks.install(shadeStop, chain -> {
            Object r = chain.proceed();
            if (!restartingShade) {
                android.content.Context ctx = app();
                unregisterShadeObserver(ctx);
                applyStatusBarShade(ctx, false);
                activeGamePkg = null;
                shadeService = null;
            }
            return r;
        });

        for (Method m : clicks) hooks.install(m, chain -> {
            // Other buttons run outside the try: a tap that fails must not be repeated.
            if (!isShadeItem(chain.getArg(2), idRef, item, make)) return chain.proceed();
            try {
                android.content.Context context = chain.getArg(3) instanceof android.content.Context c ? c : app();
                if (context == null) return true;
                boolean on = !shadeBlocked(context);
                setShadeBlocked(context, on);
                showShade(chain.getArg(4), on);
                android.widget.Toast.makeText(context, shadeTitle() + ": " + shadeStateLabel(on), android.widget.Toast.LENGTH_SHORT).show();
                return true;
            } catch (Throwable t) {
                android.util.Log.w("XSecurity", "game shade click", t);
                return chain.proceed();
            }
        });

        // The newer toolbox panel handles taps itself: (..., holder, item) on GameToolboxMainView.
        try {
            Class<?> main = Class.forName("com.miui.gamebooster.windowmanager.newbox.GameToolboxMainView", false, loader);
            for (Method m : main.getDeclaredMethods()) {
                Class<?>[] types = m.getParameterTypes();
                if (m.getReturnType() != void.class || types.length < 3 || types[types.length - 1] != item) continue;
                hooks.install(m, chain -> {
                    Object[] args = chain.getArgs().toArray();
                    if (!isShadeItem(args[args.length - 1], idRef, item, make)) return chain.proceed();
                    try {
                        Object self = chain.getThisObject();
                        android.content.Context context = self instanceof android.view.View v ? v.getContext() : app();
                        if (context == null) return null;
                        boolean on = !shadeBlocked(context);
                        setShadeBlocked(context, on);
                        Object holder = args[args.length - 2];
                        android.view.View itemView = findHolderItemView(holder);
                        if (itemView != null) showShade(itemView, on);
                        android.widget.Toast.makeText(context, shadeTitle() + ": " + shadeStateLabel(on), android.widget.Toast.LENGTH_SHORT).show();
                        return null;
                    } catch (Throwable t) {
                        android.util.Log.w("XSecurity", "game shade main view tap", t);
                        return chain.proceed();
                    }
                });
            }
        } catch (ClassNotFoundException ignored) { }

        // Showing the button selected while the shade is blocked: (item, holder) binds a toolbox cell.
        List<Method> binds = targets.matching("kashi_toolbox_bind", () -> org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                .returnType("void").paramCount(2).paramTypes(itemName, null));
        for (Method m : binds) {
            if (!isRecyclerViewHolderType(m.getParameterTypes()[1])) continue;
            hooks.install(m, chain -> {
                Object result = chain.proceed();
                try {
                    Object bound = chain.getArg(0);
                    Method id = ensureToolboxItemIdGetter(idRef, item, make);
                    if (bound != null && id != null && item.isInstance(bound) && (int) id.invoke(bound) == SHADE_ITEM) {
                        android.view.View view = findHolderItemView(chain.getArg(1));
                        if (view != null) {
                            android.content.Context ctx = view.getContext() != null ? view.getContext() : app();
                            if (ctx != null) showShade(view, shadeBlocked(ctx));
                        }
                    }
                } catch (Throwable t) {
                    android.util.Log.w("XSecurity", "game shade bind", t);
                }
                return result;
            });
        }
    }

    /** Validates that a candidate class matches the GameBoxFunctionItem constructor and 0-arg int id getter contract. */
    static boolean isValidToolboxItemClass(Class<?> cand) {
        if (cand == null || cand.isInterface() || cand.isEnum() || java.lang.reflect.Modifier.isAbstract(cand.getModifiers())) {
            return false;
        }
        try {
            cand.getDeclaredConstructor(int.class, String.class, int.class);
        } catch (NoSuchMethodException missingCtor) {
            return false;
        }
        for (Method m : cand.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!java.lang.reflect.Modifier.isStatic(mod) && !java.lang.reflect.Modifier.isAbstract(mod)
                    && !m.isSynthetic() && !m.isBridge()
                    && m.getReturnType() == int.class && m.getParameterCount() == 0) {
                return true;
            }
        }
        return false;
    }

    /** Walks the full superclass chain so intermediate ViewHolder base classes are recognized. */
    static boolean isRecyclerViewHolderType(Class<?> cls) {
        for (Class<?> c = cls; c != null && c != Object.class; c = c.getSuperclass()) {
            if (c.getName().contains("RecyclerView")) return true;
        }
        return false;
    }

    /** Safely reads RecyclerView.ViewHolder.itemView across public or superclass-declared fields. */
    static android.view.View findHolderItemView(Object holder) {
        if (holder == null) return null;
        try {
            Object val = holder.getClass().getField("itemView").get(holder);
            if (val instanceof android.view.View v) return v;
        } catch (Throwable ignored) { }
        for (Class<?> c = holder.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                java.lang.reflect.Field f = c.getDeclaredField("itemView");
                f.setAccessible(true);
                Object val = f.get(holder);
                if (val instanceof android.view.View v) return v;
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                break;
            }
        }
        return null;
    }

    /** Finds the Game Turbo toolbox item model class version-independently across CN and EEA Global builds. */
    private Class<?> resolveToolboxItemClass(DexTargets targets, Method listMethod) throws ClassNotFoundException {
        try {
            Class<?> anchored = targets.classUsing("kashi_toolbox_item_v2", "GameBoxFunctionItem{", "mFunctionId=");
            if (isValidToolboxItemClass(anchored)) return anchored;
        } catch (Throwable ignored) { }
        try {
            Class<?> main = Class.forName("com.miui.gamebooster.windowmanager.newbox.GameToolboxMainView", false, loader);
            for (Method m : main.getDeclaredMethods()) {
                Class<?>[] types = m.getParameterTypes();
                if (m.getReturnType() != void.class || types.length < 3) continue;
                Class<?> cand = types[types.length - 1];
                if (cand.getName().startsWith("com.miui.gamebooster.model.") && isValidToolboxItemClass(cand)) {
                    return cand;
                }
            }
        } catch (Throwable ignored) { }
        try {
            Class<?> fallback = Class.forName("com.miui.gamebooster.model.n", false, loader);
            if (isValidToolboxItemClass(fallback)) return fallback;
        } catch (Throwable ignored) { }
        throw new ClassNotFoundException("GameBoxFunctionItem model class not found");
    }

    /** Statically finds the 0-arg int id getter invoked by toolbox click handlers without instantiating item. */
    private static Method resolveToolboxItemIdGetterStatic(DexTargets targets, Class<?> item, List<Method> clicks) {
        try {
            for (int i = 0; i < clicks.size(); i++) {
                for (Method called : targets.invokedBy("kashi_toolbox_id_getter_" + i, clicks.get(i))) {
                    if (called.getDeclaringClass() == item && called.getReturnType() == int.class
                            && called.getParameterCount() == 0
                            && !java.lang.reflect.Modifier.isStatic(called.getModifiers())) {
                        called.setAccessible(true);
                        return called;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static boolean isShadeItem(Object tapped, Method[] idRef, Class<?> item, java.lang.reflect.Constructor<?> make) {
        if (!item.isInstance(tapped)) return false;
        try {
            Method id = ensureToolboxItemIdGetter(idRef, item, make);
            return id != null && (int) id.invoke(tapped) == SHADE_ITEM;
        } catch (Throwable unreadable) {
            return false;
        }
    }

    /** Lazily resolves the 0-arg int id getter at runtime (after Application exists) if static lookup missed. */
    private static Method ensureToolboxItemIdGetter(Method[] idRef, Class<?> item, java.lang.reflect.Constructor<?> make) {
        Method m = idRef[0];
        if (m != null) return m;
        synchronized (idRef) {
            if (idRef[0] != null) return idRef[0];
            try {
                Object probe = make.newInstance(SHADE_ITEM, "", 0);
                for (Method cand : item.getDeclaredMethods()) {
                    if (cand.getReturnType() == int.class && cand.getParameterCount() == 0
                            && !java.lang.reflect.Modifier.isStatic(cand.getModifiers())) {
                        cand.setAccessible(true);
                        if ((int) cand.invoke(probe) == SHADE_ITEM) {
                            idRef[0] = cand;
                            return cand;
                        }
                    }
                }
            } catch (Throwable ignored) { }
            try {
                Method fallback = item.getDeclaredMethod("e");
                fallback.setAccessible(true);
                idRef[0] = fallback;
                return fallback;
            } catch (NoSuchMethodException ignored) {
                return null;
            }
        }
    }

    private static String shadeStateLabel(boolean on) {
        return switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr" -> on ? "Açık" : "Kapalı";
            case "ru" -> on ? "Вкл" : "Выкл";
            case "es" -> on ? "Activado" : "Desactivado";
            case "zh" -> on ? "开启" : "关闭";
            default -> on ? "On" : "Off";
        };
    }

    private static String shadeTitle() {
        switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr": return "Paneli engelle";
            case "ru": return "Блок шторки";
            case "es": return "Bloquear panel";
            case "zh": return "禁止下拉";
            default: return "Block shade";
        }
    }

    private static final String SHADE_PREFS = "xsecurity_game_shade";
    private static volatile String activeGamePkg;

    private static String currentGamePkg(android.content.Context context) {
        android.content.Context resolved = context != null ? context : app();
        if (resolved != null) {
            try {
                String live = android.provider.Settings.Secure.getString(resolved.getContentResolver(), "gb_boosting_pkg_name");
                if (live != null && !live.isEmpty()) return live;
            } catch (Throwable ignored) { }
        }
        String p = activeGamePkg;
        return (p != null && !p.isEmpty()) ? p : null;
    }

    private static Boolean readPerGameShadePref(android.content.Context context, String pkg) {
        if (context == null || pkg == null || pkg.isEmpty()) return null;
        try {
            String raw = android.provider.Settings.Global.getString(context.getContentResolver(), SHADE_STATE_SETTING);
            if (raw != null && !raw.isEmpty()) {
                for (String token : raw.split(",")) {
                    int eq = token.indexOf('=');
                    if (eq > 0 && eq < token.length() - 1 && pkg.equals(token.substring(0, eq))) {
                        return "1".equals(token.substring(eq + 1));
                    }
                }
            }
        } catch (Throwable ignored) { }
        try {
            android.content.Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            android.content.SharedPreferences sp = appCtx.getSharedPreferences(SHADE_PREFS, android.content.Context.MODE_PRIVATE);
            if (sp.contains("g_" + pkg)) return sp.getBoolean("g_" + pkg, false);
        } catch (Throwable ignored) { }
        return null;
    }

    private static void writePerGameShadePref(android.content.Context context, String pkg, boolean on) {
        if (context == null || pkg == null || pkg.isEmpty()) return;
        try {
            String raw = android.provider.Settings.Global.getString(context.getContentResolver(), SHADE_STATE_SETTING);
            java.util.LinkedHashMap<String, String> map = new java.util.LinkedHashMap<>();
            if (raw != null && !raw.isEmpty()) {
                for (String token : raw.split(",")) {
                    int eq = token.indexOf('=');
                    if (eq > 0 && eq < token.length() - 1) {
                        map.put(token.substring(0, eq), token.substring(eq + 1));
                    }
                }
            }
            map.remove(pkg);
            map.put(pkg, on ? "1" : "0");
            while (map.size() > 64) {
                java.util.Iterator<String> it = map.keySet().iterator();
                if (it.hasNext()) { it.next(); it.remove(); } else break;
            }
            StringBuilder sb = new StringBuilder();
            for (java.util.Map.Entry<String, String> e : map.entrySet()) {
                if (sb.length() > 0) sb.append(',');
                sb.append(e.getKey()).append('=').append(e.getValue());
            }
            android.provider.Settings.Global.putString(context.getContentResolver(), SHADE_STATE_SETTING, sb.toString());
        } catch (Throwable ignored) { }
        try {
            android.content.Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            appCtx.getSharedPreferences(SHADE_PREFS, android.content.Context.MODE_PRIVATE)
                    .edit().putBoolean("g_" + pkg, on).apply();
        } catch (Throwable ignored) { }
    }

    private static synchronized void registerShadeObserver(android.content.Context context) {
        if (shadeObserver != null || context == null) return;
        try {
            android.content.Context resolved = context.getApplicationContext();
            final android.content.Context obsCtx = resolved != null ? resolved : context;
            android.database.ContentObserver obs = new android.database.ContentObserver(
                    new android.os.Handler(android.os.Looper.getMainLooper())) {
                @Override
                public void onChange(boolean selfChange) {
                    if (restartingShade) return;
                    Object service = shadeService;
                    if (service == null) return;
                    String pkg = currentGamePkg(obsCtx);
                    if (pkg == null) return;
                    Boolean want = readPerGameShadePref(obsCtx, pkg);
                    if (want == null) return;
                    restartShadeService(obsCtx, service, want);
                }
            };
            obsCtx.getContentResolver().registerContentObserver(
                    android.provider.Settings.Global.getUriFor(SHADE_STATE_SETTING), false, obs);
            shadeObserver = obs;
        } catch (Throwable ignored) { }
    }

    private static synchronized void unregisterShadeObserver(android.content.Context context) {
        android.database.ContentObserver obs = shadeObserver;
        shadeObserver = null;
        if (obs == null || context == null) return;
        try {
            android.content.Context appCtx = context.getApplicationContext();
            if (appCtx == null) appCtx = context;
            appCtx.getContentResolver().unregisterContentObserver(obs);
        } catch (Throwable ignored) { }
    }

    private static void restartShadeService(android.content.Context context, Object service, boolean on) {
        if (service == null) return;
        restartingShade = true;
        try {
            shadeSet.invoke(null, on);
            shadeStop.invoke(service);
            shadeRead.invoke(service);
            shadeStart.invoke(service);
        } catch (Throwable t) {
            android.util.Log.w("XSecurity", "game shade could not be applied now", t);
        } finally {
            restartingShade = false;
            applyStatusBarShade(context, on);
        }
    }

    private static boolean shadeBlocked(android.content.Context context) {
        String pkg = currentGamePkg(context);
        Boolean saved = readPerGameShadePref(context, pkg);
        if (saved != null) return saved;
        try { return (boolean) shadeGet.invoke(null, false); } catch (Throwable t) { return false; }
    }

    private static void setShadeBlocked(android.content.Context context, boolean on) {
        String pkg = currentGamePkg(context);
        if (context != null && pkg != null) {
            writePerGameShadePref(context, pkg, on);
        }
        try { shadeSet.invoke(null, on); } catch (Throwable t) { android.util.Log.w("XSecurity", "game shade setting not saved", t); return; }
        applyStatusBarShade(context, on);
        Object service = shadeService;
        if (service == null) return;
        // Restart the running game's shield with the new setting: stop, read settings, start.
        restartShadeService(context, service, on);
    }

    /** Enforces or clears StatusBarManager DISABLE_EXPAND directly as backup to Game Turbo's service. */
    private static void applyStatusBarShade(android.content.Context context, boolean block) {
        if (context == null) return;
        try {
            Object sbm = context.getSystemService("statusbar");
            if (sbm == null) return;
            Method disable = sbm.getClass().getMethod("disable", int.class);
            // StatusBarManager.DISABLE_EXPAND = 0x00010000; DISABLE_NONE = 0
            disable.invoke(sbm, block ? 0x00010000 : 0);
        } catch (Throwable ignored) { }
    }

    /** Selected look for a toolbox cell: icon selected and the text in Game Turbo's accent colour. */
    private static void showShade(Object cell, boolean on) {
        if (!(cell instanceof android.view.View)) return;
        android.view.View view = (android.view.View) cell;
        android.content.Context context = view.getContext();
        android.content.res.Resources res = context.getResources();
        String pkg = "com.miui.securitycenter";
        android.view.View icon = view.findViewById(res.getIdentifier("function_icon", "id", pkg));
        android.view.View title = view.findViewById(res.getIdentifier("function_title", "id", pkg));
        if (icon != null) icon.setSelected(on);
        if (title instanceof android.widget.TextView) {
            int color = res.getIdentifier(on ? "game_toolbox_color_selected" : "gamebox_func_text", "color", pkg);
            if (color != 0) ((android.widget.TextView) title).setTextColor(res.getColor(color, null));
        }
    }

    // --- Game toolbox media controls -----------------------------------------------------------

    /** The song playing now, with previous / play-pause / next, at the bottom of the game toolbox. */
    void gameMedia(DexTargets targets) throws Throwable {
        int hooked = 0;
        for (Method m : targets.usingStrings("kashi_toolbox_init", "void", "init GameToolboxMainView gamePkg: ")) {
            if (m.getParameterCount() != 0) continue;
            hooks.install(m, chain -> {
                Object result = chain.proceed();
                android.view.ViewGroup root = (android.view.ViewGroup) chain.getThisObject();
                try { attachMedia(root); } catch (Throwable t) { android.util.Log.w("XSecurity", "game media controls", t); }
                return result;
            });
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("Game toolbox init not found");
    }

    private static final String MEDIA_TAG = "xsecurity.media";

    private static void attachMedia(android.view.ViewGroup root) {
        if (root.findViewWithTag(MEDIA_TAG) != null) return;
        android.view.ViewGroup list = findVertical(root);
        if (list == null) return;
        android.content.Context context = root.getContext();
        float dp = context.getResources().getDisplayMetrics().density;

        android.widget.LinearLayout capsule = new android.widget.LinearLayout(context);
        capsule.setTag(MEDIA_TAG);
        capsule.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        capsule.setGravity(android.view.Gravity.CENTER_VERTICAL);
        capsule.setPadding((int) (10 * dp), (int) (8 * dp), (int) (8 * dp), (int) (8 * dp));
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0x24FFFFFF);
        bg.setCornerRadius(18 * dp);
        capsule.setBackground(bg);
        android.widget.LinearLayout.LayoutParams lp = new android.widget.LinearLayout.LayoutParams(-1, (int) (56 * dp));
        lp.setMargins((int) (12 * dp), (int) (8 * dp), (int) (12 * dp), (int) (8 * dp));
        capsule.setLayoutParams(lp);

        int artSize = (int) (40 * dp);
        android.widget.FrameLayout artBox = new android.widget.FrameLayout(context);
        android.graphics.drawable.GradientDrawable artBg = new android.graphics.drawable.GradientDrawable();
        artBg.setColor(0x28FFFFFF);
        artBg.setCornerRadius(12 * dp);
        artBox.setBackground(artBg);
        artBox.setClipToOutline(true);
        android.widget.ImageView note = new android.widget.ImageView(context);
        note.setImageDrawable(new MediaGlyph(MediaGlyph.NOTE, 0xCCFFFFFF));
        int notePad = (int) (9 * dp);
        note.setPadding(notePad, notePad, notePad, notePad);
        artBox.addView(note, new android.widget.FrameLayout.LayoutParams(-1, -1));
        android.widget.ImageView art = new android.widget.ImageView(context);
        art.setScaleType(android.widget.ImageView.ScaleType.CENTER_CROP);
        art.setVisibility(android.view.View.GONE);
        artBox.addView(art, new android.widget.FrameLayout.LayoutParams(-1, -1));
        android.widget.LinearLayout.LayoutParams artLp = new android.widget.LinearLayout.LayoutParams(artSize, artSize);
        artLp.rightMargin = (int) (10 * dp);
        capsule.addView(artBox, artLp);

        android.widget.TextView title = new android.widget.TextView(context);
        title.setTextColor(0xFFFFFFFF);
        title.setTextSize(13);
        title.setSingleLine(true);
        title.setEllipsize(android.text.TextUtils.TruncateAt.END);
        title.setPadding(0, 0, (int) (6 * dp), 0);
        capsule.addView(title, new android.widget.LinearLayout.LayoutParams(0, -2, 1f));
        android.widget.ImageButton prev = mediaButton(context, MediaGlyph.PREV, dp);
        android.widget.ImageButton play = mediaButton(context, MediaGlyph.PLAY, dp);
        android.widget.ImageButton next = mediaButton(context, MediaGlyph.NEXT, dp);
        capsule.addView(prev); capsule.addView(play); capsule.addView(next);
        // Place right under the FPS/CPU/RAM header (index 1), matching kashi's Game Turbo layout.
        list.addView(capsule, Math.min(1, list.getChildCount()));

        android.media.session.MediaSessionManager sessions = context.getSystemService(android.media.session.MediaSessionManager.class);
        android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        MediaGlyph playGlyph = new MediaGlyph(MediaGlyph.PLAY, 0xFFFFFFFF);
        MediaGlyph pauseGlyph = new MediaGlyph(MediaGlyph.PAUSE, 0xFFFFFFFF);
        android.media.session.MediaController[] current = new android.media.session.MediaController[1];
        Runnable[] pickRef = new Runnable[1];
        android.media.session.MediaController.Callback update = new android.media.session.MediaController.Callback() {
            @Override public void onPlaybackStateChanged(android.media.session.PlaybackState state) { showMedia(current[0], art, note, title, play, playGlyph, pauseGlyph); }
            @Override public void onMetadataChanged(android.media.MediaMetadata metadata) { showMedia(current[0], art, note, title, play, playGlyph, pauseGlyph); }
            @Override public void onSessionDestroyed() { if (capsule.isAttachedToWindow() && pickRef[0] != null) pickRef[0].run(); }
        };
        Runnable pick = () -> {
            android.media.session.MediaController chosen = null;
            if (sessions != null) {
                try {
                    List<android.media.session.MediaController> active = sessions.getActiveSessions(null);
                    if (active != null) {
                        for (android.media.session.MediaController c : active) {
                            if (chosen == null) chosen = c;
                            android.media.session.PlaybackState s = c.getPlaybackState();
                            if (s != null && s.getState() == android.media.session.PlaybackState.STATE_PLAYING) { chosen = c; break; }
                        }
                    }
                } catch (Throwable t) {
                    android.util.Log.w("XSecurity", "media sessions unavailable", t);
                }
            }
            if (current[0] != null) try { current[0].unregisterCallback(update); } catch (Throwable ignored) { }
            current[0] = chosen;
            if (chosen != null) try { chosen.registerCallback(update, mainHandler); } catch (Throwable ignored) { }
            showMedia(chosen, art, note, title, play, playGlyph, pauseGlyph);
        };
        pickRef[0] = pick;
        prev.setOnClickListener(v -> {
            android.media.session.MediaController c = current[0];
            if (c != null) try { c.getTransportControls().skipToPrevious(); } catch (Throwable ignored) { }
        });
        next.setOnClickListener(v -> {
            android.media.session.MediaController c = current[0];
            if (c != null) try { c.getTransportControls().skipToNext(); } catch (Throwable ignored) { }
        });
        play.setOnClickListener(v -> {
            android.media.session.MediaController c = current[0];
            if (c == null) return;
            try {
                android.media.session.PlaybackState s = c.getPlaybackState();
                if (s != null && s.getState() == android.media.session.PlaybackState.STATE_PLAYING) c.getTransportControls().pause();
                else c.getTransportControls().play();
            } catch (Throwable ignored) { }
        });
        capsule.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View v) { pick.run(); }
            @Override public void onViewDetachedFromWindow(android.view.View v) {
                if (current[0] != null) try { current[0].unregisterCallback(update); } catch (Throwable ignored) { }
                current[0] = null;
            }
        });
        if (capsule.isAttachedToWindow()) pick.run(); else showMedia(null, art, note, title, play, playGlyph, pauseGlyph);
    }

    /** The scroll view's vertical list inside the toolbox (panel on top, tools under it). */
    private static android.view.ViewGroup findVertical(android.view.ViewGroup group) {
        for (int i = 0; i < group.getChildCount(); i++) {
            android.view.View child = group.getChildAt(i);
            if (child instanceof android.widget.ScrollView || child.getClass().getName().endsWith("NestedScrollView")) {
                android.view.View inner = ((android.view.ViewGroup) child).getChildAt(0);
                if (inner instanceof android.widget.LinearLayout) return (android.view.ViewGroup) inner;
            }
            if (child instanceof android.view.ViewGroup) {
                android.view.ViewGroup found = findVertical((android.view.ViewGroup) child);
                if (found != null) return found;
            }
        }
        return null;
    }

    private static android.widget.ImageButton mediaButton(android.content.Context context, int kind, float dp) {
        android.widget.ImageButton button = new android.widget.ImageButton(context);
        button.setImageDrawable(new MediaGlyph(kind, 0xFFFFFFFF));
        button.setBackground(null);
        int pad = (int) (9 * dp);
        button.setPadding(pad, pad, pad, pad);
        button.setLayoutParams(new android.widget.LinearLayout.LayoutParams((int) (36 * dp), (int) (36 * dp)));
        return button;
    }

    private static void showMedia(android.media.session.MediaController controller, android.widget.ImageView art,
                                  android.view.View note, android.widget.TextView title, android.widget.ImageButton play,
                                  MediaGlyph playGlyph, MediaGlyph pauseGlyph) {
        android.media.MediaMetadata meta = controller == null ? null : controller.getMetadata();
        CharSequence song = meta == null ? null : meta.getText(android.media.MediaMetadata.METADATA_KEY_TITLE);
        CharSequence artist = meta == null ? null : meta.getText(android.media.MediaMetadata.METADATA_KEY_ARTIST);
        if (controller == null || android.text.TextUtils.isEmpty(song)) {
            boolean tr = "tr".equals(java.util.Locale.getDefault().getLanguage());
            title.setText(tr ? "Şarkı yok..." : "No songs...");
            title.setTextColor(0xB3FFFFFF);
            art.setVisibility(android.view.View.GONE);
            note.setVisibility(android.view.View.VISIBLE);
            play.setImageDrawable(playGlyph);
            return;
        }
        title.setTextColor(0xFFFFFFFF);
        title.setText(android.text.TextUtils.isEmpty(artist) ? song : song + " · " + artist);
        android.graphics.Bitmap cover = meta.getBitmap(android.media.MediaMetadata.METADATA_KEY_ALBUM_ART);
        if (cover == null) cover = meta.getBitmap(android.media.MediaMetadata.METADATA_KEY_ART);
        if (cover != null) {
            art.setImageBitmap(cover);
            art.setVisibility(android.view.View.VISIBLE);
            note.setVisibility(android.view.View.GONE);
        } else {
            art.setVisibility(android.view.View.GONE);
            note.setVisibility(android.view.View.VISIBLE);
        }
        android.media.session.PlaybackState s = controller.getPlaybackState();
        boolean playing = s != null && s.getState() == android.media.session.PlaybackState.STATE_PLAYING;
        play.setImageDrawable(playing ? pauseGlyph : playGlyph);
    }

    /** Crisp custom vector icons for the Game Turbo media bar (note, prev, play, pause, next). */
    private static final class MediaGlyph extends android.graphics.drawable.Drawable {
        static final int NOTE = 0, PREV = 1, PLAY = 2, PAUSE = 3, NEXT = 4;
        private final int kind;
        private final android.graphics.Paint fill = new android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path path = new android.graphics.Path();

        MediaGlyph(int kind, int color) {
            this.kind = kind;
            fill.setColor(color);
            fill.setStyle(android.graphics.Paint.Style.FILL);
        }

        @Override public void draw(android.graphics.Canvas c) {
            float w = getBounds().width(), h = getBounds().height();
            float s = Math.min(w, h);
            if (s <= 0) return;
            float l = getBounds().left + (w - s) / 2f, t = getBounds().top + (h - s) / 2f;
            path.rewind();
            switch (kind) {
                case NOTE: {
                    float stemW = s * 0.11f;
                    c.drawCircle(l + s * 0.40f, t + s * 0.72f, s * 0.16f, fill);
                    c.drawRect(l + s * 0.48f, t + s * 0.16f, l + s * 0.48f + stemW, t + s * 0.72f, fill);
                    path.moveTo(l + s * 0.48f, t + s * 0.16f);
                    path.lineTo(l + s * 0.80f, t + s * 0.24f);
                    path.lineTo(l + s * 0.80f, t + s * 0.37f);
                    path.lineTo(l + s * 0.48f, t + s * 0.29f);
                    path.close();
                    c.drawPath(path, fill);
                    break;
                }
                case PREV:
                    c.drawRoundRect(l + s * 0.16f, t + s * 0.18f, l + s * 0.28f, t + s * 0.82f, s * 0.04f, s * 0.04f, fill);
                    path.moveTo(l + s * 0.32f, t + s * 0.50f);
                    path.lineTo(l + s * 0.82f, t + s * 0.18f);
                    path.lineTo(l + s * 0.82f, t + s * 0.82f);
                    path.close();
                    c.drawPath(path, fill);
                    break;
                case NEXT:
                    path.moveTo(l + s * 0.18f, t + s * 0.18f);
                    path.lineTo(l + s * 0.68f, t + s * 0.50f);
                    path.lineTo(l + s * 0.18f, t + s * 0.82f);
                    path.close();
                    c.drawPath(path, fill);
                    c.drawRoundRect(l + s * 0.72f, t + s * 0.18f, l + s * 0.84f, t + s * 0.82f, s * 0.04f, s * 0.04f, fill);
                    break;
                case PAUSE:
                    c.drawRoundRect(l + s * 0.20f, t + s * 0.16f, l + s * 0.40f, t + s * 0.84f, s * 0.06f, s * 0.06f, fill);
                    c.drawRoundRect(l + s * 0.60f, t + s * 0.16f, l + s * 0.80f, t + s * 0.84f, s * 0.06f, s * 0.06f, fill);
                    break;
                default: // PLAY
                    path.moveTo(l + s * 0.24f, t + s * 0.16f);
                    path.lineTo(l + s * 0.84f, t + s * 0.50f);
                    path.lineTo(l + s * 0.24f, t + s * 0.84f);
                    path.close();
                    c.drawPath(path, fill);
                    break;
            }
        }

        @Override public void setAlpha(int alpha) { fill.setAlpha(alpha); }
        @Override public void setColorFilter(android.graphics.ColorFilter cf) { fill.setColorFilter(cf); }
        @Override public int getOpacity() { return android.graphics.PixelFormat.TRANSLUCENT; }
    }

    // --- Game session summary --------------------------------------------------------------------

    private static long sessionStart;
    private static int sessionBattery = -1;
    private static int sessionPeak; // tenths of a degree
    private static String sessionGame;
    private static android.content.BroadcastReceiver sessionWatch;

    /** After a game, a notification shows how long it was played, the battery used and the peak temperature. */
    void gameSession(DexTargets targets) throws Throwable {
        List<Method> boosting = targets.usingStrings("kashi_game_boosting", "void", "gb_boosting", "gb_boosting_pkg_name");
        int hooked = 0;
        for (Method m : boosting) {
            if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != int.class) continue;
            hooks.install(m, chain -> {
                Object result = chain.proceed();
                int state = (int) chain.getArg(0);
                try {
                    if (state == 1) sessionStarted(); else if (state == 0) sessionEnded();
                } catch (Throwable t) {
                    android.util.Log.w("XSecurity", "game session summary", t);
                }
                return result;
            });
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("Game boosting state not found");
    }

    private static synchronized void sessionStarted() {
        android.content.Context context = app();
        if (context == null || sessionStart != 0) return;
        sessionStart = android.os.SystemClock.elapsedRealtime();
        sessionGame = android.provider.Settings.Secure.getString(context.getContentResolver(), "gb_boosting_pkg_name");
        sessionPeak = 0;
        android.content.BroadcastReceiver watcher = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context c, android.content.Intent intent) {
                if (intent == null) return;
                int temp = intent.getIntExtra(android.os.BatteryManager.EXTRA_TEMPERATURE, 0);
                synchronized (KashiSecurityHooks.class) { if (temp > sessionPeak) sessionPeak = temp; }
            }
        };
        android.content.IntentFilter filter = new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED);
        try {
            android.content.Intent sticky = android.os.Build.VERSION.SDK_INT >= 33
                    ? context.registerReceiver(watcher, filter, android.content.Context.RECEIVER_NOT_EXPORTED)
                    : context.registerReceiver(watcher, filter);
            sessionWatch = watcher;
            sessionBattery = level(sticky);
        } catch (Throwable ignored) {
            sessionWatch = null;
            sessionBattery = -1;
        }
    }

    private static int level(android.content.Intent battery) {
        if (battery == null) return -1;
        int level = battery.getIntExtra(android.os.BatteryManager.EXTRA_LEVEL, -1);
        int scale = battery.getIntExtra(android.os.BatteryManager.EXTRA_SCALE, 100);
        return level < 0 || scale <= 0 ? -1 : level * 100 / scale;
    }

    private static synchronized void sessionEnded() {
        android.content.Context context = app();
        if (context == null || sessionStart == 0) return;
        long played = android.os.SystemClock.elapsedRealtime() - sessionStart;
        sessionStart = 0;
        if (sessionWatch != null) {
            try { context.unregisterReceiver(sessionWatch); } catch (Throwable ignored) { }
            sessionWatch = null;
        }
        if (played < 60_000) return;
        int now = level(context.registerReceiver(null, new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED)));
        int used = sessionBattery >= 0 && now >= 0 ? Math.max(0, sessionBattery - now) : -1;

        String game = sessionGame;
        CharSequence label = game;
        if (game != null) {
            try { label = context.getPackageManager().getApplicationLabel(context.getPackageManager().getApplicationInfo(game, 0)); } catch (Throwable ignored) { }
        }
        long minutes = played / 60_000;
        String time = minutes >= 60 ? (minutes / 60) + ":" + String.format(java.util.Locale.ROOT, "%02d", minutes % 60) : minutes + "'";
        String[] words = sessionWords();
        StringBuilder text = new StringBuilder(words[1]).append(' ').append(time);
        if (used >= 0) text.append(" · ").append(words[2]).append(' ').append(LockKits.percent(used));
        if (sessionPeak > 0) text.append(" · ").append(words[3]).append(' ').append(String.format(java.util.Locale.ROOT, "%.1f °C", sessionPeak / 10f));

        android.app.NotificationManager manager = context.getSystemService(android.app.NotificationManager.class);
        if (manager == null) return;
        String channel = "xsecurity_game_session";
        manager.createNotificationChannel(new android.app.NotificationChannel(channel, words[0], android.app.NotificationManager.IMPORTANCE_LOW));
        android.app.Notification notification = new android.app.Notification.Builder(context, channel)
                .setSmallIcon(context.getApplicationInfo().icon)
                .setContentTitle(label != null ? label : words[0])
                .setContentText(text)
                .setSubText(words[0])
                .setAutoCancel(true)
                .build();
        manager.notify("xsecurity_game_session", 1, notification);
    }

    /** Title, then the labels for play time, battery used and peak temperature. */
    private static String[] sessionWords() {
        switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr": return new String[] {"Oyun özeti", "Oynandı", "Pil", "En yüksek"};
            case "ru": return new String[] {"Итоги игры", "Сыграно", "Заряд", "Пик"};
            case "es": return new String[] {"Resumen de partida", "Jugado", "Batería", "Pico"};
            case "zh": return new String[] {"游戏总结", "游戏时长", "耗电", "最高温度"};
            default: return new String[] {"Game session", "Played", "Battery", "Peak"};
        }
    }

    // --- No heads-up during videos (Off / Landscape / Always + Video Toolbox quick button) ----

    private static final String HEADS_UP = "heads_up_notifications_enabled";
    /** Kept in Settings too, so heads-up comes back even if Security is killed mid-video. */
    private static final String HEADS_UP_SAVED = "xsecurity_saved_heads_up";
    /** Cross-process runtime override formatted as "<featuresBase>:<overrideMode>" so XApps settings stay authoritative when changed. */
    private static final String HEADS_UP_RUNTIME_OVERRIDE = "xsecurity_video_headsup_override";
    /** Mode constants: 0 = Off, 1 = Landscape only (default), 2 = Always in video apps. */
    static final int MODE_OFF = 0, MODE_LANDSCAPE = 1, MODE_ALWAYS = 2;
    private static volatile boolean videoOn;
    /** Heads-up value saved when we turned it off, or null when we did not. */
    private static volatile Integer savedHeadsUp;
    private static android.content.ComponentCallbacks rotation;
    private static android.hardware.display.DisplayManager.DisplayListener displayListener;
    private static android.database.ContentObserver modeObserver;

    private static int clampHeadsUpMode(int v) {
        return Math.max(MODE_OFF, Math.min(MODE_ALWAYS, v));
    }

    static int videoHeadsUpMode(android.content.Context context) {
        int base = clampHeadsUpMode(Features.intValue(Features.VIDEO_HEADSUP_MODE, MODE_LANDSCAPE));
        if (context != null) {
            try {
                String raw = android.provider.Settings.Global.getString(context.getContentResolver(), HEADS_UP_RUNTIME_OVERRIDE);
                if (raw != null && !raw.isEmpty()) {
                    int sep = raw.indexOf(':');
                    if (sep > 0 && sep < raw.length() - 1) {
                        int savedBase = Integer.parseInt(raw.substring(0, sep));
                        int overrideMode = Integer.parseInt(raw.substring(sep + 1));
                        if (savedBase == base && overrideMode >= MODE_OFF && overrideMode <= MODE_ALWAYS) {
                            return overrideMode;
                        }
                    }
                    // Features setting changed (or value malformed): drop stale runtime override.
                    try {
                        android.provider.Settings.Global.putString(context.getContentResolver(), HEADS_UP_RUNTIME_OVERRIDE, null);
                    } catch (Throwable ignored) { }
                }
            } catch (Throwable ignored) { }
        }
        return base;
    }

    static int cycleVideoHeadsUpMode(android.content.Context context) {
        int base = clampHeadsUpMode(Features.intValue(Features.VIDEO_HEADSUP_MODE, MODE_LANDSCAPE));
        int next = (videoHeadsUpMode(context) + 1) % 3;
        if (context != null) {
            try {
                String val = (next == base) ? null : (base + ":" + next);
                android.provider.Settings.Global.putString(context.getContentResolver(), HEADS_UP_RUNTIME_OVERRIDE, val);
            } catch (Throwable ignored) { }
            applyHeadsUp(context, context.getResources().getConfiguration());
        }
        return next;
    }

    static String videoHeadsUpModeLabel(int mode) {
        String lang = java.util.Locale.getDefault().getLanguage();
        return switch (mode) {
            case MODE_OFF -> switch (lang) {
                case "tr" -> "Uyarı engeli: Kapalı";
                case "ru" -> "Всплывающие: вкл";
                case "es" -> "Banners: activados";
                case "zh" -> "悬浮通知：正常";
                default -> "No heads-up: Off";
            };
            case MODE_ALWAYS -> switch (lang) {
                case "tr" -> "Uyarı engeli: Her zaman";
                case "ru" -> "Без баннеров: всегда";
                case "es" -> "Sin banners: siempre";
                case "zh" -> "屏蔽悬浮通知：始终";
                default -> "No heads-up: Always";
            };
            default -> switch (lang) {
                case "tr" -> "Uyarı engeli: Yatay";
                case "ru" -> "Без баннеров: альбом";
                case "es" -> "Sin banners: horizontal";
                case "zh" -> "屏蔽悬浮通知：横屏";
                default -> "No heads-up: Landscape";
            };
        };
    }

    /**
     * While the video toolbox is active (in landscape or always, depending on mode), new
     * notifications do not pop up over the video. They still arrive in the shade.
     */
    void videoHeadsUp(DexTargets targets) throws Throwable {
        List<Method> start = targets.usingStrings("kashi_video_start", "void", "startVideoBox: isDuringVideoBoxMode=");
        if (start.isEmpty()) throw new NoSuchMethodException("Video toolbox start not found");
        Class<?> manager = start.get(0).getDeclaringClass();
        for (Method m : start) hooks.install(m, chain -> { Object r = chain.proceed(); videoStarted(); return r; });
        int stops = 0;
        for (Method m : targets.usingStrings("kashi_video_exit", "void", "video box exit app...")) {
            if (m.getDeclaringClass() != manager) continue;
            hooks.install(m, chain -> { videoStopped(); return chain.proceed(); });
            stops++;
        }
        for (Method m : targets.usingStrings("kashi_video_close", "void", "VideoBoxServiceManager", "close")) {
            if (m.getDeclaringClass() != manager || m.getParameterCount() != 0) continue;
            hooks.install(m, chain -> { videoStopped(); return chain.proceed(); });
            stops++;
        }
        if (stops == 0) throw new NoSuchMethodException("Video toolbox stop not found");
    }

    /**
     * Puts heads-up back if Security died during a video while it was off. Runs at every start
     * of Security's main process, also when the switch has been turned off since. If called during
     * onPackageReady before Application exists, defers to Application.onCreate().
     */
    static void restoreHeadsUp(Hooks hooks) {
        android.content.Context context = app();
        if (context != null) {
            restoreHeadsUpWithContext(context);
            return;
        }
        if (hooks == null) return;
        try {
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            hooks.install(android.app.Application.class.getDeclaredMethod("onCreate"), chain -> {
                Object res = chain.proceed();
                if (done.compareAndSet(false, true) && chain.getThisObject() instanceof android.content.Context ctx) {
                    restoreHeadsUpWithContext(ctx);
                }
                return res;
            });
        } catch (Throwable ignored) { }
    }

    private static int bootCount(android.content.Context context) {
        try {
            return android.provider.Settings.Global.getInt(context.getContentResolver(),
                    android.provider.Settings.Global.BOOT_COUNT, 0);
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static synchronized void restoreHeadsUpWithContext(android.content.Context context) {
        if (videoOn) return;
        try {
            String left = android.provider.Settings.Global.getString(context.getContentResolver(), HEADS_UP_SAVED);
            if (left == null || left.isEmpty()) return;
            String[] parts = left.split(":");
            int savedVal;
            if (parts.length == 3) {
                int savedBoot = Integer.parseInt(parts[0]);
                int savedPid = Integer.parseInt(parts[1]);
                savedVal = Integer.parseInt(parts[2]);
                int currentBoot = bootCount(context);
                // If another sibling process in this same boot still owns an active video session, do not interfere.
                if (savedBoot == currentBoot && savedPid != android.os.Process.myPid()
                        && new java.io.File("/proc/" + savedPid).exists()) {
                    return;
                }
            } else {
                savedVal = Integer.parseInt(left);
            }
            android.provider.Settings.Global.putInt(context.getContentResolver(), HEADS_UP, savedVal);
            android.provider.Settings.Global.putString(context.getContentResolver(), HEADS_UP_SAVED, null);
        } catch (Throwable ignored) { }
    }

    private static android.content.Context app() {
        try {
            return (android.content.Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static synchronized void videoStarted() {
        android.content.Context context = app();
        if (context == null || videoOn) return;
        videoOn = true;
        rotation = new android.content.ComponentCallbacks() {
            @Override public void onConfigurationChanged(android.content.res.Configuration config) { applyHeadsUp(context, config); }
            @Override public void onLowMemory() { }
        };
        context.registerComponentCallbacks(rotation);
        try {
            android.hardware.display.DisplayManager dm = context.getSystemService(android.hardware.display.DisplayManager.class);
            if (dm != null) {
                displayListener = new android.hardware.display.DisplayManager.DisplayListener() {
                    @Override public void onDisplayAdded(int id) { }
                    @Override public void onDisplayRemoved(int id) { }
                    @Override public void onDisplayChanged(int id) {
                        if (id == android.view.Display.DEFAULT_DISPLAY && videoOn) {
                            applyHeadsUp(context, context.getResources().getConfiguration());
                        }
                    }
                };
                dm.registerDisplayListener(displayListener, new android.os.Handler(android.os.Looper.getMainLooper()));
            }
        } catch (Throwable ignored) { }
        try {
            modeObserver = new android.database.ContentObserver(new android.os.Handler(android.os.Looper.getMainLooper())) {
                @Override public void onChange(boolean selfChange) {
                    if (videoOn) applyHeadsUp(context, context.getResources().getConfiguration());
                }
            };
            context.getContentResolver().registerContentObserver(
                    android.provider.Settings.Global.getUriFor(HEADS_UP_RUNTIME_OVERRIDE), false, modeObserver);
        } catch (Throwable ignored) { }
        applyHeadsUp(context, context.getResources().getConfiguration());
    }

    private static synchronized void videoStopped() {
        android.content.Context context = app();
        if (context == null || !videoOn) return;
        videoOn = false;
        if (rotation != null) {
            try { context.unregisterComponentCallbacks(rotation); } catch (Throwable ignored) { }
            rotation = null;
        }
        if (displayListener != null) {
            try {
                android.hardware.display.DisplayManager dm = context.getSystemService(android.hardware.display.DisplayManager.class);
                if (dm != null) dm.unregisterDisplayListener(displayListener);
            } catch (Throwable ignored) { }
            displayListener = null;
        }
        if (modeObserver != null) {
            try { context.getContentResolver().unregisterContentObserver(modeObserver); } catch (Throwable ignored) { }
            modeObserver = null;
        }
        restoreHeadsUp(context);
    }

    private static synchronized void applyHeadsUp(android.content.Context context, android.content.res.Configuration config) {
        int mode = videoHeadsUpMode(context);
        boolean landscape = config.orientation == android.content.res.Configuration.ORIENTATION_LANDSCAPE;
        boolean shouldBlock = videoOn && (mode == MODE_ALWAYS || (mode == MODE_LANDSCAPE && landscape));
        if (shouldBlock) {
            if (savedHeadsUp != null) return;
            try {
                savedHeadsUp = android.provider.Settings.Global.getInt(context.getContentResolver(), HEADS_UP, 1);
                String marker = bootCount(context) + ":" + android.os.Process.myPid() + ":" + savedHeadsUp;
                android.provider.Settings.Global.putString(context.getContentResolver(), HEADS_UP_SAVED, marker);
                android.provider.Settings.Global.putInt(context.getContentResolver(), HEADS_UP, 0);
            } catch (Throwable t) {
                savedHeadsUp = null;
                android.util.Log.w("XSecurity", "heads-up could not be paused", t);
            }
        } else {
            restoreHeadsUp(context);
        }
    }

    private static synchronized void restoreHeadsUp(android.content.Context context) {
        Integer saved = savedHeadsUp;
        if (saved == null) return;
        savedHeadsUp = null;
        try {
            android.provider.Settings.Global.putInt(context.getContentResolver(), HEADS_UP, saved);
            android.provider.Settings.Global.putString(context.getContentResolver(), HEADS_UP_SAVED, null);
        } catch (Throwable t) {
            android.util.Log.w("XSecurity", "heads-up could not be restored", t);
        }
    }

    /**
     * Battery protection and smart charging stop at the chosen level instead of 80%. Also rewrites
     * the Charge Protection summary text ("80%") to show the chosen stop percentage.
     */
    void chargeLimit(DexTargets targets) throws Throwable {
        List<Method> open = targets.usingStrings("kashi_charge_open", "void", "openCommonProtectMode:");
        List<Method> openProtect = new ArrayList<>();
        try {
            openProtect.addAll(targets.usingStrings("kashi_charge_open_protect_v1", "void", "openProtectCharge:"));
        } catch (Throwable ignored) { }
        int hooked = 0;
        for (int i = 0; i < open.size(); i++) {
            Method m = open.get(i);
            if (m.getParameterCount() != 1 || m.getParameterTypes()[0] != int.class) continue;
            hooks.install(m, chain -> {
                int requested = (int) chain.getArg(0);
                int effective = rewriteChargeLimit(requested, Features.chargeLimit());
                if (effective == requested) return chain.proceed();
                Object[] args = chain.getArgs().toArray();
                args[0] = effective;
                return chain.proceed(args);
            });
            hooks.deoptimize(m);
            deoptimizeMethodCallers(targets, "kashi_charge_open_callers_v1_" + i, m);
            hooked++;
        }
        for (int i = 0; i < openProtect.size(); i++) {
            Method m = openProtect.get(i);
            Class<?>[] params = m.getParameterTypes();
            if (params.length != 2 || params[0] != String.class || params[1] != int.class) continue;
            hooks.install(m, chain -> {
                String type = chain.getArg(0) instanceof String s ? s : null;
                int requested = (int) chain.getArg(1);
                int effective = rewriteProtectChargeLimit(type, requested, Features.chargeLimit());
                if (effective == requested) return chain.proceed();
                Object[] args = chain.getArgs().toArray();
                args[1] = effective;
                return chain.proceed(args);
            });
            hooks.deoptimize(m);
            deoptimizeMethodCallers(targets, "kashi_charge_open_protect_callers_v1_" + i, m);
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("Charge protection mode not found");
        // Rewrite ChargeProtectFragment summary and charge-protection notification strings that
        // format 80% so the UI and notifications show the chosen stop level. Resolve entry names
        // lazily on first call because Application/Resources are not yet created during onPackageReady.
        try {
            Method getString = android.content.res.Resources.class.getDeclaredMethod("getString", int.class, Object[].class);
            final java.util.Set<Integer> matchedIds = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
            final java.util.Set<Integer> skippedIds = java.util.Collections.newSetFromMap(new java.util.concurrent.ConcurrentHashMap<>());
            hooks.install(getString, chain -> {
                int limit = Features.chargeLimit();
                if (limit == 80) return chain.proceed();
                int resId = (int) chain.getArg(0);
                if (resId == 0 || skippedIds.contains(resId)) return chain.proceed();
                boolean match = matchedIds.contains(resId);
                if (!match && chain.getThisObject() instanceof android.content.res.Resources res) {
                    try {
                        String entry = res.getResourceEntryName(resId);
                        if (entry != null && (entry.contains("charge_protect")
                                || entry.contains("smart_charge")
                                || entry.contains("night_charge")
                                || entry.contains("long_time_charge"))) {
                            matchedIds.add(resId);
                            match = true;
                        } else {
                            if (skippedIds.size() < 4096) skippedIds.add(resId);
                        }
                    } catch (Throwable ignored) {
                        if (skippedIds.size() < 4096) skippedIds.add(resId);
                    }
                }
                if (match && chain.getArg(1) instanceof Object[] origArgs) {
                    if (origArgs.length > 0) {
                        boolean changed = false;
                        Object[] patched = origArgs.clone();
                        for (int i = 0; i < patched.length; i++) {
                            if (patched[i] instanceof Integer && ((Integer) patched[i]) == 80) {
                                patched[i] = limit;
                                changed = true;
                            } else if (patched[i] instanceof String s) {
                                String replaced = rewriteChargeLimitArgString(s, limit);
                                if (!replaced.equals(s)) {
                                    patched[i] = replaced;
                                    changed = true;
                                }
                            }
                        }
                        if (changed) {
                            Object[] callArgs = chain.getArgs().toArray();
                            callArgs[1] = patched;
                            return chain.proceed(callArgs);
                        }
                    }
                }
                return chain.proceed();
            });
        } catch (Throwable ignored) { }
    }

    private void deoptimizeMethodCallers(DexTargets targets, String cacheKey, Method callee) {
        if (targets == null || callee == null) return;
        try {
            String descriptor = new org.luckypray.dexkit.wrap.DexMethod(callee).serialize();
            List<Method> callers = targets.matching(cacheKey, () ->
                    org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                            .addInvoke(org.luckypray.dexkit.query.matchers.MethodMatcher.create().descriptor(descriptor)));
            for (Method caller : callers) {
                int mods = caller.getModifiers();
                if (!java.lang.reflect.Modifier.isAbstract(mods) && !java.lang.reflect.Modifier.isNative(mods)) {
                    hooks.deoptimize(caller);
                }
            }
        } catch (Throwable ignored) { }
    }

    private static final java.util.regex.Pattern LIMIT_80_PATTERN = java.util.regex.Pattern.compile("\\b80\\b");

    static String rewriteChargeLimitArgString(String s, int limit) {
        if (s == null || !s.contains("80")) return s;
        return LIMIT_80_PATTERN.matcher(s).replaceAll(String.valueOf(limit));
    }

    static int rewriteChargeLimit(int requested, int customLimit) {
        int clamped = Math.max(60, Math.min(100, customLimit));
        return (clamped == 80 || requested != 80) ? requested : clamped;
    }

    static boolean isCustomLimitProtectType(String protectType) {
        return "always".equals(protectType)
                || "high_temp".equals(protectType)
                || "handle".equals(protectType);
    }

    static int rewriteProtectChargeLimit(String protectType, int requested, int customLimit) {
        if (!isCustomLimitProtectType(protectType)) return requested;
        return rewriteChargeLimit(requested, customLimit);
    }
}

package io.github.leekin2.xsecurity;

import android.graphics.Insets;
import android.inputmethodservice.InputMethodService;
import android.os.Build;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.inputmethod.EditorInfo;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Unlocks HyperOS's enhanced keyboard bottom toolbar (clipboard, phrases, keyboard switcher,
 * cursor/selection bar) for Gboard and other third-party keyboards.
 * Approach based on RC1844/MIUI_IME_Unlock and HyperCeiler (AGPL-3.0).
 */
final class EnhancedKeyboardHooks {
    private static final Set<String> STOCK_MIUI_IMES = Set.of(
            "com.iflytek.inputmethod.miui",
            "com.sohu.inputmethod.sogou.xiaomi",
            "com.baidu.input_mi",
            "com.xiaomi.type",
            "com.miui.catcherpatch"
    );

    /** Non-IME packages that share XApps's LSPosed scope and must never run IME hooks. */
    private static final Set<String> NON_IME_PACKAGES = Set.of(
            "android", "com.android.camera", "com.android.vending", "com.google.android.apps.maps",
            "com.google.android.apps.photos", "com.google.android.googlequicksearchbox",
            "com.milink.service", "com.miui.aod", "com.miui.securitycore", "com.xiaomi.scanner",
            "io.github.leekin2.xapps"
    );

    /** Known third-party keyboards; any other app in XApps's scope never gets these hooks. */
    private static final Set<String> KEYBOARDS = Set.of(
            "com.google.android.inputmethod.latin",
            "com.touchtype.swiftkey",
            "com.touchtype.swiftkey.beta",
            "ru.yandex.androidkeyboard",
            "com.samsung.android.honeyboard",
            "com.syntellia.fleksy.keyboard",
            "org.futo.inputmethod.latin",
            "helium314.keyboard",
            "com.simplemobiletools.keyboard"
    );

    static boolean isCandidateIme(String pkg) {
        return pkg != null && KEYBOARDS.contains(pkg) && !STOCK_MIUI_IMES.contains(pkg) && !NON_IME_PACKAGES.contains(pkg);
    }

    private final Hooks hooks;
    private static final Set<ClassLoader> HOOKED_LOADERS = Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));
    private static final AtomicBoolean INSET_DISPATCH_HOOKED = new AtomicBoolean();
    private static final AtomicBoolean COLOR_SYNC_HOOKED = new AtomicBoolean();
    private static final InsetGuard SHARED_INSET_GUARD = new InsetGuard();
    private static final ThreadLocal<Boolean> APPLYING_BAR_COLOR = ThreadLocal.withInitial(() -> Boolean.FALSE);
    private static volatile WeakReference<Window> trackedImeWindow = new WeakReference<>(null);
    private static volatile Method cachedCustomizeBottomColor;
    private static volatile Method cachedPhraseThemeFollow;
    private static volatile int lastImeNavColor;
    private static volatile boolean imeWindowVisible;
    private static volatile boolean allowLightTransition = true;
    private volatile Field cachedImmField;
    private volatile Method cachedEnabledImesMethod;

    static float relativeLuminance(int argb) {
        double r = linearizeChannel(((argb >>> 16) & 0xFF) / 255.0);
        double g = linearizeChannel(((argb >>> 8) & 0xFF) / 255.0);
        double b = linearizeChannel((argb & 0xFF) / 255.0);
        return (float) (0.2126 * r + 0.7152 * g + 0.0722 * b);
    }

    private static double linearizeChannel(double c) {
        return c <= 0.03928 ? c / 12.92 : Math.pow((c + 0.055) / 1.055, 2.4);
    }

    static boolean isDarkColor(int argb) {
        return ((argb >>> 24) & 0xFF) > 0 && relativeLuminance(argb) < 0.45f;
    }

    static boolean isNearWhite(int argb) {
        int a = (argb >>> 24) & 0xFF;
        int r = (argb >>> 16) & 0xFF;
        int g = (argb >>> 8) & 0xFF;
        int b = argb & 0xFF;
        return a >= 230 && r >= 240 && g >= 240 && b >= 240;
    }

    static int[] iconColorsForBackground(int bgColor) {
        return isDarkColor(bgColor)
                ? new int[] {0xCCFFFFFF, 0x38FFFFFF}
                : new int[] {0x99000000, 0x1E000000};
    }

    /**
     * Rejects transient pure-white nav-bar overwrites (e.g. Gboard's white floating "Voice input
     * not supported here" pill or popup sampling) while the IME window is already visible in a
     * dark theme and no new input/theme transition has occurred.
     */
    static boolean shouldRejectWhiteNavBarFlip(int previousColor, int candidateColor,
                                               boolean windowVisible, boolean allowLight) {
        return previousColor != 0
                && isDarkColor(previousColor)
                && isNearWhite(candidateColor)
                && windowVisible
                && !allowLight;
    }

    static int resolveEffectiveBarColor(int previousColor, int candidateColor,
                                        boolean windowVisible, boolean allowLight) {
        if (((candidateColor >>> 24) & 0xFF) == 0) return previousColor;
        if (shouldRejectWhiteNavBarFlip(previousColor, candidateColor, windowVisible, allowLight)) {
            return previousColor;
        }
        return candidateColor;
    }

    EnhancedKeyboardHooks(Hooks hooks) {
        this.hooks = hooks;
    }

    /** Installs the IME-process hooks (called when the process is a third-party keyboard). */
    void installIme(String pkg, ClassLoader loader) {
        if (!Features.enabled(Features.ENHANCED_KEYBOARD) || STOCK_MIUI_IMES.contains(pkg)) return;
        try {
            Class<?> injector = findClass("android.inputmethodservice.InputMethodServiceInjector", loader);
            if (injector == null) injector = findClass("android.inputmethodservice.InputMethodServiceStubImpl", loader);
            if (injector != null) {
                hookSupport(injector);
                hookXiaoAiOff(injector);
                cacheColorMethods(injector);
            }
            Class<?> imeUtil = findClass("android.inputmethodservice.InputMethodUtil", loader);
            if (imeUtil != null) {
                hookSupport(imeUtil);
            }
            if (COLOR_SYNC_HOOKED.compareAndSet(false, true)) {
                hookNavImmersiveOff(loader);
                hookImeWindowColorSync(loader);
            }
            Class<?> moduleMgr = findClass("android.inputmethodservice.InputMethodModuleManager", loader);
            if (moduleMgr != null) {
                Method loadDex = moduleMgr.getDeclaredMethod("loadDex", ClassLoader.class, String.class);
                hooks.install(loadDex, chain -> {
                    Object result = chain.proceed();
                    Object arg = chain.getArg(0);
                    if (arg instanceof ClassLoader) {
                        ClassLoader imeLoader = (ClassLoader) arg;
                        if (HOOKED_LOADERS.add(imeLoader)) {
                            try {
                                hookBottomPlugin(imeLoader);
                            } catch (Throwable failure) {
                                HOOKED_LOADERS.remove(imeLoader);
                                hooks.error("enhanced keyboard bottom plugin hook failed", failure);
                            }
                        }
                    }
                    return result;
                });
            }
            hooks.info("enhanced keyboard ready in " + pkg);
        } catch (Throwable failure) {
            hooks.error("enhanced keyboard unavailable in " + pkg, failure);
        }
    }

    private void hookBottomPlugin(ClassLoader imeLoader) {
        Class<?> manager = findClass("com.miui.inputmethod.InputMethodBottomManager", imeLoader);
        if (manager == null) return;
        hookSupport(manager);
        hookXiaoAiOff(manager);
        hookAllImesList(manager);
        hookInsets(manager);
        hookBottomColorSync(manager);
        if (Features.flag(COMPACT_BAR_FLAG, true)) hookCompactBar(manager);
        hooks.info("enhanced keyboard bottom plugin hooked");
    }

    private static void cacheColorMethods(Class<?> owner) {
        try {
            Method m = owner.getDeclaredMethod("customizeBottomViewColor", boolean.class, int.class, int.class, int.class);
            if (Modifier.isStatic(m.getModifiers())) {
                m.setAccessible(true);
                cachedCustomizeBottomColor = m;
            }
        } catch (Throwable ignored) { }
        try {
            Method m = owner.getDeclaredMethod("setMiuiPhraseThemeFollowInputMethod", int.class);
            if (Modifier.isStatic(m.getModifiers())) {
                m.setAccessible(true);
                cachedPhraseThemeFollow = m;
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Disables HyperOS's pixel-sampling NavigationBarImmersiveController inside third-party IME
     * processes so transient white pills/tooltips above the spacebar are never sampled and painted
     * across the IME navigation bar.
     */
    private void hookNavImmersiveOff(ClassLoader loader) {
        Class<?> nbi = findClass("com.android.internal.policy.NavigationBarImmersiveController", loader);
        if (nbi == null) return;
        for (Method m : nbi.getDeclaredMethods()) {
            String name = m.getName();
            if (("setNavigationBarColorFromImmersive".equals(name)
                    || "startFindAndUpdateNavigationBarColor".equals(name))
                    && m.getReturnType() == void.class
                    && !Modifier.isAbstract(m.getModifiers())) {
                try {
                    hooks.constant(m, null);
                } catch (Throwable ignored) { }
            }
        }
    }

    private void hookImeWindowColorSync(ClassLoader loader) {
        try {
            Method onStartInputView = InputMethodService.class.getDeclaredMethod(
                    "onStartInputView", EditorInfo.class, boolean.class);
            hooks.install(onStartInputView, chain -> {
                allowLightTransition = true;
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof InputMethodService ims && ims.getWindow() != null) {
                        Window w = ims.getWindow().getWindow();
                        if (w != null) trackedImeWindow = new WeakReference<>(w);
                    }
                } catch (Throwable ignored) { }
                return chain.proceed();
            });
        } catch (Throwable ignored) { }

        Class<?> phoneWindow = findClass("com.android.internal.policy.PhoneWindow", loader);
        if (phoneWindow == null) return;
        try {
            Method setNav = phoneWindow.getDeclaredMethod("setNavigationBarColor", int.class);
            hooks.install(setNav, chain -> {
                Object self = chain.getThisObject();
                Object rawColor = chain.getArg(0);
                if (!(self instanceof Window window) || !(rawColor instanceof Integer colorObj)) {
                    return chain.proceed();
                }
                if (!isTrackedImeWindow(window)) {
                    return chain.proceed();
                }
                int color = colorObj;
                if (((color >>> 24) & 0xFF) == 0) {
                    return chain.proceed();
                }
                int prev = lastImeNavColor;
                if (shouldRejectWhiteNavBarFlip(prev, color, imeWindowVisible, allowLightTransition)) {
                    syncBottomBarColor(prev);
                    return chain.proceed(new Object[] {prev});
                }
                lastImeNavColor = color;
                allowLightTransition = false;
                Object result = chain.proceed();
                syncBottomBarColor(color);
                return result;
            });
        } catch (Throwable failure) {
            hooks.error("enhanced keyboard nav-bar color sync unavailable", failure);
        }
    }

    private static boolean isTrackedImeWindow(Window window) {
        Window tracked = trackedImeWindow.get();
        if (tracked != null) return window == tracked;
        try {
            WindowManager.LayoutParams lp = window.getAttributes();
            if (lp != null && lp.type == WindowManager.LayoutParams.TYPE_INPUT_METHOD) {
                trackedImeWindow = new WeakReference<>(window);
                return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private void hookBottomColorSync(Class<?> manager) {
        cacheColorMethods(manager);
        for (Method m : manager.getDeclaredMethods()) {
            String name = m.getName();
            if ("addMiuiBottomView".equals(name)) {
                hooks.install(m, chain -> {
                    Object result = chain.proceed();
                    try {
                        List<Object> args = chain.getArgs();
                        if (args.size() > 7 && args.get(7) instanceof InputMethodService ims
                                && ims.getWindow() != null) {
                            Window w = ims.getWindow().getWindow();
                            if (w != null) trackedImeWindow = new WeakReference<>(w);
                        }
                        int color = lastImeNavColor;
                        if (((color >>> 24) & 0xFF) != 0) syncBottomBarColor(color);
                    } catch (Throwable ignored) { }
                    return result;
                });
            } else if ("onWindowShown".equals(name)) {
                hooks.install(m, chain -> {
                    imeWindowVisible = true;
                    Object result = chain.proceed();
                    int color = lastImeNavColor;
                    if (((color >>> 24) & 0xFF) != 0) syncBottomBarColor(color);
                    return result;
                });
            } else if ("onWindowHidden".equals(name)) {
                hooks.install(m, chain -> {
                    imeWindowVisible = false;
                    allowLightTransition = true;
                    return chain.proceed();
                });
            } else if ("setBottomColor".equals(name) && m.getParameterCount() == 4) {
                hooks.install(m, chain -> {
                    if (Boolean.TRUE.equals(APPLYING_BAR_COLOR.get())) return chain.proceed();
                    int prev = lastImeNavColor;
                    if (((prev >>> 24) & 0xFF) == 0) return chain.proceed();
                    Object arg0 = chain.getArg(0);
                    Object arg1 = chain.getArg(1);
                    boolean isCustom = arg0 instanceof Boolean b && b;
                    int candidate = arg1 instanceof Integer c ? c : 0;
                    if (!isCustom || shouldRejectWhiteNavBarFlip(prev, candidate, imeWindowVisible, allowLightTransition)) {
                        int[] icons = iconColorsForBackground(prev);
                        return chain.proceed(new Object[] {Boolean.TRUE, prev, icons[0], icons[1]});
                    }
                    return chain.proceed();
                });
            }
        }
    }

    private static void syncBottomBarColor(int bgColor) {
        if (((bgColor >>> 24) & 0xFF) == 0) return;
        Method customize = cachedCustomizeBottomColor;
        if (customize == null) return;
        if (Boolean.TRUE.equals(APPLYING_BAR_COLOR.get())) return;
        APPLYING_BAR_COLOR.set(Boolean.TRUE);
        try {
            int[] icons = iconColorsForBackground(bgColor);
            customize.invoke(null, Boolean.TRUE, bgColor, icons[0], icons[1]);
            Method follow = cachedPhraseThemeFollow;
            if (follow != null) {
                follow.invoke(null, isDarkColor(bgColor) ? 2 : 1);
            }
        } catch (Throwable ignored) {
        } finally {
            APPLYING_BAR_COLOR.remove();
        }
    }

    /** Stored switch for the slimmer bottom bar (on unless turned off). */
    static final String COMPACT_BAR_FLAG = "enhanced_keyboard_compact";
    /** Stock bar is 55dp (com.miui.phrase input_bottom_height); 36dp still fits its 30dp buttons. */
    private static final int COMPACT_BAR_DP = 36;

    /**
     * Shrinks Xiaomi's bottom bar under the keyboard. Only touches the bar's own views after the
     * stock code has added them, found by resource name, so a changed layout is left as it is.
     */
    private void hookCompactBar(Class<?> manager) {
        for (Method m : manager.getDeclaredMethods()) {
            if (!m.getName().equals("addMiuiBottomView")) continue;
            hooks.install(m, chain -> {
                Object result = chain.proceed();
                try {
                    List<Object> args = chain.getArgs();
                    if (args.size() > 5 && args.get(5) instanceof ViewGroup area) CompactBar.attach(area);
                } catch (Throwable failure) {
                    hooks.error("compact keyboard bar skipped", failure);
                }
                return result;
            });
        }
    }

    private static final class CompactBar implements View.OnLayoutChangeListener {
        private static final String[] BUTTONS = {"input_bottom_button_left", "input_bottom_button_right"};
        private static final String[] SCALED = {"red_point_left", "red_point_right", "mec_logo",
                "input_bottom_seek_bar", "guide_rec_img", "guide_cir_img"};
        private static final java.util.Map<ViewGroup, CompactBar> ATTACHED = new WeakHashMap<>();

        static void attach(ViewGroup area) {
            CompactBar bar;
            synchronized (ATTACHED) {
                bar = ATTACHED.get(area);
                if (bar == null) {
                    bar = new CompactBar();
                    ATTACHED.put(area, bar);
                    area.addOnLayoutChangeListener(bar);
                }
            }
            bar.apply(area);
        }

        @Override
        public void onLayoutChange(View v, int l, int t, int r, int b, int ol, int ot, int or, int ob) {
            if (v instanceof ViewGroup area) apply(area);
        }

        /** Idempotent: only writes layout params that differ, so it never loops on layout. */
        void apply(ViewGroup area) {
            if (area.getChildCount() == 0) return;
            View root = area.getChildAt(0);
            android.content.res.Resources res = root.getResources();
            float density = res.getDisplayMetrics().density;
            String pkg = root.getContext().getPackageName();
            int stock = dimen(res, pkg, "input_bottom_height");
            if (stock <= 0) {
                pkg = "com.miui.phrase";
                stock = dimen(res, pkg, "input_bottom_height");
            }
            ViewGroup.LayoutParams rootLp = root.getLayoutParams();
            if (stock <= 0 || rootLp == null) return;
            int target = Math.round(COMPACT_BAR_DP * density);
            if (target >= stock) return;
            boolean changed = false;
            if (rootLp.height != target) {
                rootLp.height = target;
                changed = true;
            }
            int button = dimen(res, pkg, "input_bottom_button_height");
            int buttonTop = Math.max(0, (target - (button > 0 ? button : Math.round(30 * density))) / 2);
            for (String name : BUTTONS) changed |= setTop(root, res, pkg, name, buttonTop);
            int stockTop = dimen(res, pkg, "input_bottom_button_margin_top");
            for (String name : SCALED) {
                View view = find(root, res, pkg, name);
                if (view == null || !(view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp)) continue;
                int original = view.getTag(TAG_KEY) instanceof Integer saved ? saved : mlp.topMargin;
                view.setTag(TAG_KEY, original);
                int scaled = name.startsWith("red_point") ? buttonTop - (stockTop - original)
                        : Math.round(original * (float) target / stock);
                changed |= setTop(view, Math.max(0, scaled));
            }
            if (changed) root.requestLayout();
        }

        private static final int TAG_KEY = 0x7e0a11b5;

        private static boolean setTop(View root, android.content.res.Resources res, String pkg, String name, int top) {
            View view = find(root, res, pkg, name);
            return view != null && setTop(view, top);
        }

        private static boolean setTop(View view, int top) {
            if (!(view.getLayoutParams() instanceof ViewGroup.MarginLayoutParams mlp) || mlp.topMargin == top) return false;
            mlp.topMargin = top;
            view.setLayoutParams(mlp);
            return true;
        }

        private static View find(View root, android.content.res.Resources res, String pkg, String name) {
            int id = res.getIdentifier(name, "id", pkg);
            return id == 0 ? null : root.findViewById(id);
        }

        private static int dimen(android.content.res.Resources res, String pkg, String name) {
            try {
                int id = res.getIdentifier(name, "dimen", pkg);
                return id == 0 ? 0 : res.getDimensionPixelSize(id);
            } catch (Throwable ignored) {
                return 0;
            }
        }
    }

    private void hookSupport(Class<?> owner) {
        Field imeCache = null;
        try {
            imeCache = owner.getDeclaredField("sIsImeSupport");
            if (Modifier.isStatic(imeCache.getModifiers())) {
                imeCache.setAccessible(true);
                imeCache.set(null, 1);
            } else {
                imeCache = null;
            }
        } catch (Throwable ignored) {
            imeCache = null;
        }
        // Global/EEA ROMs and tablets where ro.miui.support_miui_ime_bottom != 1 initialize
        // sIsMiuiBottomSupport = false, blocking InputMethodServiceInjector.isCanLoadPlugin().
        Field bottomCache = null;
        try {
            bottomCache = owner.getDeclaredField("sIsMiuiBottomSupport");
            if (Modifier.isStatic(bottomCache.getModifiers()) && bottomCache.getType() == boolean.class) {
                bottomCache.setAccessible(true);
                try {
                    bottomCache.setBoolean(null, true);
                } catch (Throwable finalRestricted) {
                    SecurityHooks.setStaticFinalBoolean(bottomCache, true);
                }
            } else {
                bottomCache = null;
            }
        } catch (Throwable ignored) {
            bottomCache = null;
        }
        try {
            for (Method m : owner.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers()) || m.getReturnType() != boolean.class) continue;
                String name = m.getName();
                if ("isImeSupport".equals(name)
                        || "isCanLoadPlugin".equals(name)
                        || "isSupportMiuiBottom".equals(name)) {
                    hooks.constant(m, true);
                    hooks.deoptimize(m);
                }
            }
        } catch (Throwable ignored) { }
        if (imeCache != null || bottomCache != null) {
            Field fIme = imeCache;
            Field fBottom = bottomCache;
            try {
                for (Method m : owner.getDeclaredMethods()) {
                    if ("addMiuiBottomView".equals(m.getName()) && !Modifier.isAbstract(m.getModifiers())) {
                        hooks.install(m, chain -> {
                            try {
                                if (fIme != null && !Integer.valueOf(1).equals(fIme.get(null))) {
                                    fIme.set(null, 1);
                                }
                                if (fBottom != null && !fBottom.getBoolean(null)) {
                                    try { fBottom.setBoolean(null, true); }
                                    catch (Throwable restricted) { SecurityHooks.setStaticFinalBoolean(fBottom, true); }
                                }
                            } catch (Throwable ignored) { }
                            return chain.proceed();
                        });
                    }
                }
            } catch (Throwable ignored) { }
        }
    }

    private void hookXiaoAiOff(Class<?> owner) {
        for (Method m : owner.getDeclaredMethods()) {
            if (m.getName().equals("isXiaoAiEnable") && m.getReturnType() == boolean.class) {
                hooks.constant(m, false);
            }
        }
    }

    /** Show every enabled keyboard in the bottom-bar switcher, not just Xiaomi's CN whitelist. */
    private void hookAllImesList(Class<?> manager) {
        try {
            Field helperField = manager.getDeclaredField("sBottomViewHelper");
            helperField.setAccessible(true);
            for (Method m : manager.getDeclaredMethods()) {
                if (!m.getName().equals("getSupportIme")) continue;
                hooks.install(m, chain -> {
                    try {
                        Object helper = helperField.get(null);
                        if (helper != null) {
                            Field immField = cachedImmField;
                            if (immField == null || immField.getDeclaringClass() != helper.getClass()) {
                                immField = helper.getClass().getDeclaredField("mImm");
                                immField.setAccessible(true);
                                cachedImmField = immField;
                            }
                            Object imm = immField.get(helper);
                            if (imm != null) {
                                Method enabledMethod = cachedEnabledImesMethod;
                                if (enabledMethod == null || !enabledMethod.getDeclaringClass().isInstance(imm)) {
                                    enabledMethod = imm.getClass().getMethod("getEnabledInputMethodList");
                                    cachedEnabledImesMethod = enabledMethod;
                                }
                                Object list = enabledMethod.invoke(imm);
                                if (list != null) return list;
                            }
                        }
                    } catch (Throwable ignored) { }
                    return chain.proceed();
                });
            }
        } catch (Throwable ignored) { }
    }

    /** Prevents duplicate bottom navigation bar inset on Android 15+ (Gboard / third-party IMEs). */
    private void hookInsets(Class<?> manager) {
        if (Build.VERSION.SDK_INT < 35) return;
        InsetGuard guard = SHARED_INSET_GUARD;
        try {
            for (Method m : manager.getDeclaredMethods()) {
                if (m.getName().equals("addMiuiBottomView")) {
                    hooks.install(m, chain -> {
                        Object result = chain.proceed();
                        List<Object> args = chain.getArgs();
                        if (args.size() > 5 && args.get(3) instanceof ViewGroup && args.get(5) instanceof ViewGroup) {
                            guard.bind((ViewGroup) args.get(3), (ViewGroup) args.get(5));
                        }
                        return result;
                    });
                } else if (m.getName().equals("onWindowShown")) {
                    hooks.install(m, chain -> {
                        Object result = chain.proceed();
                        guard.requestApplyInsets();
                        return result;
                    });
                }
            }
            if (INSET_DISPATCH_HOOKED.compareAndSet(false, true)) {
                Method viewDispatch = View.class.getDeclaredMethod("dispatchApplyWindowInsets", WindowInsets.class);
                Method groupDispatch = ViewGroup.class.getDeclaredMethod("dispatchApplyWindowInsets", WindowInsets.class);
                for (Method dispatch : new Method[] {viewDispatch, groupDispatch}) {
                    hooks.install(dispatch, chain -> {
                        Object arg0 = chain.getArg(0);
                        Object self = chain.getThisObject();
                        if (arg0 instanceof WindowInsets original && self instanceof View view) {
                            WindowInsets filtered = guard.filter(view, original);
                            if (filtered != original) return chain.proceed(new Object[]{filtered});
                        }
                        return chain.proceed();
                    });
                }
            }
        } catch (Throwable failure) {
            hooks.error("enhanced keyboard inset guard unavailable", failure);
        }
    }

    private static Class<?> findClass(String name, ClassLoader loader) {
        try { return Class.forName(name, false, loader); }
        catch (Throwable ignored) {
            try { return Class.forName(name); }
            catch (Throwable ignored2) { return null; }
        }
    }

    private static final class InsetGuard {
        private WeakReference<ViewGroup> inputFrame = new WeakReference<>(null);
        private WeakReference<ViewGroup> bottomArea = new WeakReference<>(null);
        private WeakReference<ViewTreeObserver> observer = new WeakReference<>(null);
        private boolean bottomReady;
        private final ViewTreeObserver.OnGlobalLayoutListener listener = () -> {
            ViewGroup area = bottomArea.get();
            boolean ready = area != null && area.getVisibility() == View.VISIBLE && area.getChildCount() > 0;
            boolean changed = ready != bottomReady;
            bottomReady = ready;
            if (changed) requestApplyInsets();
        };

        void bind(ViewGroup frame, ViewGroup area) {
            if (frame.getContext().getApplicationInfo().targetSdkVersion < 35) return;
            clear();
            inputFrame = new WeakReference<>(frame);
            bottomArea = new WeakReference<>(area);
            ViewTreeObserver vto = area.getViewTreeObserver();
            observer = new WeakReference<>(vto);
            if (vto.isAlive()) vto.addOnGlobalLayoutListener(listener);
            frame.requestApplyInsets();
        }

        void requestApplyInsets() {
            ViewGroup frame = inputFrame.get();
            if (frame != null) frame.requestApplyInsets();
        }

        WindowInsets filter(View view, WindowInsets original) {
            ViewGroup frame = inputFrame.get();
            ViewGroup area = bottomArea.get();
            if (frame == null || area == null || view.getParent() != frame
                    || area.getVisibility() != View.VISIBLE || area.getChildCount() == 0) return original;
            int type = WindowInsets.Type.navigationBars();
            Insets visible = original.getInsets(type);
            Insets stable = original.getInsetsIgnoringVisibility(type);
            if (visible.bottom == 0 && stable.bottom == 0) return original;
            return new WindowInsets.Builder(original)
                    .setInsets(type, Insets.of(visible.left, visible.top, visible.right, 0))
                    .setInsetsIgnoringVisibility(type, Insets.of(stable.left, stable.top, stable.right, 0))
                    .build();
        }

        void clear() {
            ViewTreeObserver vto = observer.get();
            if (vto != null && vto.isAlive()) vto.removeOnGlobalLayoutListener(listener);
            ViewGroup area = bottomArea.get();
            if (area != null) {
                ViewTreeObserver currentVto = area.getViewTreeObserver();
                if (currentVto != null && currentVto.isAlive()) currentVto.removeOnGlobalLayoutListener(listener);
            }
            observer.clear();
            inputFrame.clear();
            bottomArea.clear();
            bottomReady = false;
        }
    }
}

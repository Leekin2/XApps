package io.github.leekin2.xsecurity;

import android.app.Instrumentation;
import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.net.Uri;
import android.os.Binder;
import android.os.SystemClock;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * Launcher hooks: HyperCeiler rules/home/DisablePrestart and rules/home/title/HideReportText
 * (AGPL-3.0, see NOTICE) plus HyperOS 4 dock Search pill redirection to Google Search even when
 * Mi Search is frozen.
 */
final class HomeHooks {
    static final String HOME_PKG = "com.miui.home";
    static final String MI_SEARCH_PKG = "com.android.quicksearchbox";
    static final String GOOGLE_SEARCH_PKG = "com.google.android.googlequicksearchbox";
    static final String ACTION_GLOBAL_SEARCH = "android.search.action.GLOBAL_SEARCH";
    static final String PRE_LAUNCH_APP_UTIL = "com.miui.home.isolate.Utils.PreLaunchAppUtil";
    static final String PRE_LAUNCH_PROCESS_METHOD = "preLaunchProcess";
    static final String FIELD_IS_ENABLE_TOUCH_DOWN = "isEnableTouchDown";
    private static final String ACTION_QSB_CORPUS = "com.android.quicksearchbox.action.QSB_AND_SELECT_CORPUS";
    private static final String ACTION_APP_SETTINGS = "miui.intent.action.APP_SETTINGS";
    private static final int PER_USER_RANGE = 100000;
    private static final int FIRST_APPLICATION_UID = 10000;
    private static final int SYSTEM_UID = 1000;
    private static final long UID_RETRY_BACKOFF_MS = 10_000L;

    private final Hooks hooks;
    private final ClassLoader loader;
    private final ThreadLocal<Integer> uninstallDepth = ThreadLocal.withInitial(() -> 0);
    private static final Set<String> PRESTART = Set.of("persist.sys.usap_pool_enabled", "persist.sys.dynamic_usap_enabled",
            "persist.sys.prestart.proc", "persist.sys.prestart.feedback.enable", "persist.sys.launch_response_optimization.enable");
    private static final AtomicBoolean HOME_UID_RESOLVING = new AtomicBoolean();
    private static final AtomicLong LAST_HOME_UID_ATTEMPT_MS = new AtomicLong();
    private static volatile int cachedHomeAppId = -1;

    HomeHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        if (Features.enabled(Features.HOME_PRESTART)) {
            try {
                prestart();
            } catch (ClassNotFoundException nativeLauncher) {
                hooks.info("Launcher preload skipped (native/Flutter launcher without Java class)");
            } catch (Throwable failure) {
                hooks.error("Launcher preload target unavailable; stock behaviour retained", failure);
            }
        }
        if (Features.enabled(Features.HOME_REPORT)) {
            try {
                report();
            } catch (ClassNotFoundException nativeLauncher) {
                hooks.info("Launcher uninstall-report skipped (native/Flutter launcher without Java class)");
            } catch (Throwable failure) {
                hooks.error("Launcher uninstall-report target unavailable; stock behaviour retained", failure);
            }
        }
        if (Features.enabled(Features.HOME_SEARCH_GOOGLE)) {
            try { searchGoogleClient(); } catch (Throwable failure) { hooks.error("Launcher client Google search hook unavailable", failure); }
        }
    }

    /**
     * System-server hooks for HyperOS 4's native Rust/Flutter launcher ({@code libapp_launcher.so}),
     * which invokes {@code ActivityTaskManagerService} and {@code IPackageManager} directly over
     * {@code libbinder_ndk}. Also covers HyperOS 2/3 Java launchers cleanly.
     */
    static void installSystemServer(Hooks hooks, ClassLoader loader) {
        if (!Features.enabled(Features.HOME_SEARCH_GOOGLE)) return;
        scheduleHomeUidResolution();
        int hooked = 0;
        try {
            hooked += hookAtmsStartActivity(hooks, loader);
        } catch (Throwable failure) {
            hooks.error("Home Google search ATMS hook unavailable", failure);
        }
        try {
            hooked += hookPmResolveIntent(hooks, loader);
        } catch (Throwable failure) {
            hooks.error("Home Google search PM hook unavailable", failure);
        }
        if (hooked > 0) {
            hooks.info("Launcher Search pill -> Google Search ready in system_server (" + hooked + " hooks)");
        }
    }

    static boolean isMiSearchIntentParts(String action, String pkg, String componentPkg,
                                         String componentClass, String scheme) {
        if (ACTION_APP_SETTINGS.equals(action)) return false;
        if (componentClass != null && componentClass.contains(".preferences.")) return false;
        if (GOOGLE_SEARCH_PKG.equals(pkg) || GOOGLE_SEARCH_PKG.equals(componentPkg)) return false;
        if (MI_SEARCH_PKG.equals(pkg) || MI_SEARCH_PKG.equals(componentPkg)) return true;
        if (ACTION_GLOBAL_SEARCH.equals(action) || ACTION_QSB_CORPUS.equals(action)) {
            return pkg == null || pkg.isEmpty() || MI_SEARCH_PKG.equals(pkg);
        }
        if ((Intent.ACTION_SEARCH.equals(action) || Intent.ACTION_VIEW.equals(action))
                && ("qsb".equals(scheme) || "qsb.corpus".equals(scheme))) {
            return true;
        }
        return false;
    }

    static boolean isMiSearchIntent(Intent intent) {
        if (intent == null) return false;
        ComponentName cmp = intent.getComponent();
        Uri data = intent.getData();
        return isMiSearchIntentParts(
                intent.getAction(),
                intent.getPackage(),
                cmp == null ? null : cmp.getPackageName(),
                cmp == null ? null : cmp.getClassName(),
                data == null ? null : data.getScheme());
    }

    static Intent buildGoogleSearchIntent(Intent original) {
        Intent rewritten = original == null ? new Intent() : new Intent(original);
        rewritten.setAction(ACTION_GLOBAL_SEARCH);
        rewritten.setPackage(GOOGLE_SEARCH_PKG);
        rewritten.setComponent(null);
        rewritten.setSelector(null);
        rewritten.setDataAndType(null, null);
        Set<String> categories = rewritten.getCategories();
        if (categories != null && !categories.isEmpty()) {
            for (String category : new java.util.ArrayList<>(categories)) {
                rewritten.removeCategory(category);
            }
        }
        return rewritten;
    }

    static boolean shouldKeepRewrittenStartResult(Object result) {
        return !(result instanceof Integer code) || code >= 0;
    }

    static int appIdOf(int uid) {
        return uid < 0 ? -1 : uid % PER_USER_RANGE;
    }

    static void learnHomeUid(int uid) {
        int appId = appIdOf(uid);
        // Never allow root/SYSTEM_UID (1000) or reserved system UIDs (< 10000) to poison cachedHomeAppId.
        if (appId >= FIRST_APPLICATION_UID) cachedHomeAppId = appId;
    }

    static boolean matchesCachedHomeUid(int uid) {
        int cached = cachedHomeAppId;
        return cached > 0 && appIdOf(uid) == cached;
    }

    static boolean isHomeCaller(Object callingPkg, int callingUid) {
        if (HOME_PKG.equals(callingPkg)) return true;
        return (callingPkg == null || "".equals(callingPkg)) && matchesCachedHomeUid(callingUid);
    }

    /** A start that names com.miui.home only counts when it also comes from the launcher's own uid. */
    private static boolean startedByHome(Object callingPkg, int callingUid) {
        if (!HOME_PKG.equals(callingPkg)) return isHomeCaller(callingPkg, callingUid);
        int cached = cachedHomeAppId;
        if (cached <= 0) {
            scheduleHomeUidResolution();
            return true;
        }
        int callerAppId = appIdOf(callingUid);
        return callerAppId == cached || callerAppId == SYSTEM_UID;
    }

    static void resetHomeUidCacheForTest() {
        cachedHomeAppId = -1;
        LAST_HOME_UID_ATTEMPT_MS.set(0L);
    }

    /** Resolves com.miui.home's UID off-thread so PM/ATMS binder hooks never risk lock inversion. */
    private static void scheduleHomeUidResolution() {
        if (cachedHomeAppId > 0) return;
        long now = SystemClock.elapsedRealtime();
        long prev = LAST_HOME_UID_ATTEMPT_MS.get();
        if (prev != 0L && now - prev < UID_RETRY_BACKOFF_MS) return;
        if (!HOME_UID_RESOLVING.compareAndSet(false, true)) return;
        LAST_HOME_UID_ATTEMPT_MS.set(now);
        Thread worker = new Thread(() -> {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object app = at.getMethod("currentApplication").invoke(null);
                if (app instanceof Context ctx) {
                    PackageManager pm = ctx.getPackageManager();
                    if (pm != null) {
                        learnHomeUid(pm.getPackageUid(HOME_PKG, 0));
                    }
                }
            } catch (Throwable ignored) {
            } finally {
                HOME_UID_RESOLVING.set(false);
            }
        }, "xsecurity-home-uid");
        worker.setDaemon(true);
        worker.start();
    }

    private static int hookAtmsStartActivity(Hooks hooks, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> atms = loader.loadClass("com.android.server.wm.ActivityTaskManagerService");
        int hooked = 0;
        for (Method method : atms.getDeclaredMethods()) {
            String name = method.getName();
            if (!"startActivity".equals(name) && !"startActivityAsUser".equals(name)) continue;
            Class<?>[] params = method.getParameterTypes();
            int callingPkgIdx = -1;
            int intentIdx = -1;
            for (int i = 0; i < params.length; i++) {
                if (params[i] == Intent.class) {
                    intentIdx = i;
                    break;
                }
                if (callingPkgIdx < 0 && params[i] == String.class) {
                    callingPkgIdx = i;
                }
            }
            if (callingPkgIdx < 0 || intentIdx < 0) continue;
            final int pkgIndex = callingPkgIdx;
            final int intentIndex = intentIdx;
            final int resolvedTypeIdx = (intentIdx + 1 < params.length && params[intentIdx + 1] == String.class)
                    ? intentIdx + 1 : -1;
            hooks.install(method, chain -> {
                // Only the Google attempt may fall back to the stock call; the stock call itself runs once.
                Object[] google = null;
                try {
                    if (startedByHome(chain.getArg(pkgIndex), Binder.getCallingUid())
                            && Features.enabled(Features.HOME_SEARCH_GOOGLE)
                            && chain.getArg(intentIndex) instanceof Intent intent && isMiSearchIntent(intent)) {
                        Object[] args = chain.getArgs().toArray();
                        args[intentIndex] = buildGoogleSearchIntent(intent);
                        if (resolvedTypeIdx >= 0) args[resolvedTypeIdx] = null;
                        google = args;
                    }
                } catch (Throwable ignored) { }
                if (google != null) {
                    try {
                        Object res = chain.proceed(google);
                        if (shouldKeepRewrittenStartResult(res)) return res;
                    } catch (Throwable ignored) { }
                }
                return chain.proceed();
            });
            hooked++;
        }
        return hooked;
    }

    private static int hookPmResolveIntent(Hooks hooks, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> pmBase = loader.loadClass("com.android.server.pm.IPackageManagerBase");
        int hooked = 0;
        for (Method method : pmBase.getDeclaredMethods()) {
            String name = method.getName();
            if (!"resolveIntent".equals(name) && !"queryIntentActivities".equals(name)) continue;
            Class<?>[] params = method.getParameterTypes();
            if (params.length < 2 || params[0] != Intent.class) continue;
            final boolean hasResolvedType = params[1] == String.class;
            final boolean isQueryList = "queryIntentActivities".equals(name);
            hooks.install(method, chain -> {
                Object[] google = null;
                try {
                    if (cachedHomeAppId <= 0) scheduleHomeUidResolution();
                    if (matchesCachedHomeUid(Binder.getCallingUid())
                            && Features.enabled(Features.HOME_SEARCH_GOOGLE)
                            && chain.getArg(0) instanceof Intent intent && isMiSearchIntent(intent)) {
                        Object[] args = chain.getArgs().toArray();
                        args[0] = buildGoogleSearchIntent(intent);
                        if (hasResolvedType) args[1] = null;
                        google = args;
                    }
                } catch (Throwable ignored) { }
                if (google != null) {
                    try {
                        Object res = chain.proceed(google);
                        if (res != null && (!isQueryList || !isEmptyParceledSlice(res))) return res;
                    } catch (Throwable ignored) { }
                }
                return chain.proceed();
            });
            hooked++;
        }
        return hooked;
    }

    private static boolean isEmptyParceledSlice(Object slice) {
        try {
            Method getList = slice.getClass().getMethod("getList");
            Object list = getList.invoke(slice);
            return list instanceof List<?> l && l.isEmpty();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void searchGoogleClient() throws Throwable {
        int hooked = 0;
        for (Method method : Instrumentation.class.getDeclaredMethods()) {
            if (!"execStartActivity".equals(method.getName())) continue;
            Class<?>[] params = method.getParameterTypes();
            int intentIdx = -1;
            for (int i = 0; i < params.length; i++) {
                if (params[i] == Intent.class) { intentIdx = i; break; }
            }
            if (intentIdx < 0) continue;
            final int idx = intentIdx;
            hooks.install(method, chain -> {
                if (!Features.enabled(Features.HOME_SEARCH_GOOGLE)) return chain.proceed();
                Object raw = chain.getArg(idx);
                if (raw instanceof Intent intent && isMiSearchIntent(intent)) {
                    Object[] args = chain.getArgs().toArray();
                    args[idx] = buildGoogleSearchIntent(intent);
                    try {
                        return chain.proceed(args);
                    } catch (ActivityNotFoundException ignored) {
                        // Fall back to the original intent if Google Search is unavailable.
                    }
                }
                return chain.proceed();
            });
            hooked++;
        }
        if (hooked > 0) hooks.info("Launcher client Google search redirect ready (" + hooked + " hooks)");
    }

    static Class<?> loadClassIfPresent(ClassLoader classLoader, String className) {
        if (classLoader == null || className == null || className.isEmpty()) return null;
        try {
            return classLoader.loadClass(className);
        } catch (ClassNotFoundException | LinkageError absent) {
            return null;
        }
    }

    static List<Method> resolvePreLaunchProcessMethods(Class<?> preLaunchUtil) {
        if (preLaunchUtil == null) return List.of();
        List<Method> matches = new ArrayList<>();
        for (Method method : preLaunchUtil.getDeclaredMethods()) {
            if (!PRE_LAUNCH_PROCESS_METHOD.equals(method.getName())) continue;
            if (Modifier.isAbstract(method.getModifiers())) continue;
            Class<?> ret = method.getReturnType();
            if (ret == boolean.class || ret == Boolean.class || ret == void.class) {
                matches.add(method);
            }
        }
        return matches;
    }

    static boolean disableTouchDownPreLaunchField(Class<?> preLaunchUtil) {
        if (preLaunchUtil == null) return false;
        try {
            Field field = preLaunchUtil.getDeclaredField(FIELD_IS_ENABLE_TOUCH_DOWN);
            if (!Modifier.isStatic(field.getModifiers())) return false;
            field.setAccessible(true);
            if (field.getType() == boolean.class) {
                if (field.getBoolean(null)) {
                    field.setBoolean(null, false);
                    return true;
                }
                return false;
            }
            if (field.getType() == Boolean.class) {
                if (Boolean.TRUE.equals(field.get(null))) {
                    field.set(null, Boolean.FALSE);
                    return true;
                }
                return false;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private int preLaunchMethods() {
        Class<?> preLaunchUtil = loadClassIfPresent(loader, PRE_LAUNCH_APP_UTIL);
        AtomicBoolean touchDownOff = new AtomicBoolean();
        int hooked = 0;
        for (Method method : resolvePreLaunchProcessMethods(preLaunchUtil)) {
            try {
                Object suppressedValue = method.getReturnType() == void.class ? null : Boolean.FALSE;
                hooks.install(method, chain -> {
                    if (!Features.enabled(Features.HOME_PRESTART)) return chain.proceed();
                    // Touching the field while the launcher starts would initialise its class too early.
                    if (touchDownOff.compareAndSet(false, true)) disableTouchDownPreLaunchField(preLaunchUtil);
                    return suppressedValue;
                });
                hooks.deoptimizeReported(method);
                hooked++;
            } catch (Throwable failure) {
                hooks.error("Launcher PreLaunchAppUtil hook failed: " + method.getName(), failure);
            }
        }
        if (hooked > 0) hooks.info("Launcher PreLaunchAppUtil preload disabled (methods=" + hooked + ")");
        return hooked;
    }

    /** Newer launchers start apps early through PreLaunchAppUtil, others read the properties; some do both. */
    private void prestart() throws Throwable {
        int preLaunch = preLaunchMethods();
        Method method;
        try {
            method = loader.loadClass("com.miui.launcher.utils.SystemProperties").getDeclaredMethod("getBoolean", String.class, boolean.class);
            if (method.getReturnType() != boolean.class || !Modifier.isStatic(method.getModifiers())) throw new NoSuchMethodException("Launcher property getter");
        } catch (ReflectiveOperationException | LinkageError absent) {
            if (preLaunch > 0) return;
            throw absent;
        }
        hooks.install(method, chain -> Features.enabled(Features.HOME_PRESTART) && chain.getArg(0) instanceof String key
                && PRESTART.contains(key) ? false : chain.proceed());
        hooks.deoptimizeReported(method);
        hooks.info("Launcher preload property reads ready; system properties unchanged");
    }

    private void report() throws Throwable {
        Class<?> dialog = loader.loadClass("com.miui.home.launcher.uninstall.BaseUninstallDialog");
        Method installer = loader.loadClass("com.miui.home.launcher.ShortcutInfo").getDeclaredMethod("getInstallerPackageName");
        if (installer.getReturnType() != String.class || Modifier.isStatic(installer.getModifiers())) throw new NoSuchMethodException("Shortcut installer getter");
        java.util.ArrayList<Method> initializers = new java.util.ArrayList<>();
        for (Method method : dialog.getDeclaredMethods()) {
            Class<?>[] args = method.getParameterTypes();
            if (method.getName().equals("init") && method.getReturnType() == void.class && !Modifier.isStatic(method.getModifiers())
                    && (args.length == 2 || args.length == 3) && args[0] == Context.class && args[1] == List.class
                    && (args.length == 2 || args[2] == String.class)) initializers.add(method);
        }
        if (initializers.isEmpty()) throw new NoSuchMethodException("Launcher uninstall dialog initialization");
        hooks.install(installer, chain -> Features.enabled(Features.HOME_REPORT) && uninstallDepth.get() > 0 ? "com.xiaomi.market" : chain.proceed());
        hooks.deoptimizeReported(installer);
        for (Method method : initializers) {
            hooks.install(method, chain -> {
                if (!Features.enabled(Features.HOME_REPORT)) return chain.proceed();
                int previous = uninstallDepth.get();
                uninstallDepth.set(previous + 1);
                try { return chain.proceed(); }
                finally { if (previous == 0) uninstallDepth.remove(); else uninstallDepth.set(previous); }
            });
            hooks.deoptimizeReported(method);
        }
        hooks.info("Launcher uninstall report text ready; installer identity outside dialog unchanged");
    }
}

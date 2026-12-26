package io.github.leekin2.xsecurity;

import android.app.BroadcastOptions;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ActivityInfo;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.graphics.Point;
import android.graphics.Rect;
import android.hardware.display.DisplayManager;
import android.os.Build;
import android.os.Bundle;
import android.provider.Settings;
import android.system.Os;
import android.view.Display;
import android.view.WindowManager;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.io.BufferedReader;
import java.io.File;
import java.io.FileInputStream;
import java.io.FileOutputStream;
import java.io.InputStreamReader;
import java.io.OutputStreamWriter;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.nio.charset.StandardCharsets;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;

/**
 * Hooks in Joyose (com.xiaomi.joyose), Xiaomi's game tuning service:
 * - GPU tuner switch, cloud sync off, frame-rate cap off
 * - Universal Qualcomm GPP hardware Super Resolution (AIS 1.5x) & Frame Interpolation (G-FRC+ 2x)
 *   for all games, with calibrated maxw/maxh input bounds and half-refresh dynamic FPS pacing
 *   to prevent VPP bypass/reconfig micro-stutters, plus automatic whitelist syncing on install.
 */
final class JoyoseHooks {
    private static final String GPP_PROD_LIST = "/product/etc/displayconfig/gpp_app_list";
    private static final String GPP_SYSEXT_LIST = "/system_ext/etc/gpp_app_list";
    private static final String MCD_DF_FILE = "/data/system/mcd/df";
    private static final String XAPPS_PKG = "io.github.leekin2.xapps";
    private static final String XAPPS_RECEIVER = "io.github.leekin2.xapps.GameInstallReceiver";
    private static final String ACTION_SYNC_GPP = "io.github.leekin2.xapps.SYNC_GPP_GAMES";
    private static final String EXTRA_NO_KILL = "no_kill";
    private static final String PREFS_NAME = "xapps_gpp_enhance_state";

    private static final int STATUS_OFF = 0;
    private static final int STATUS_FI = 1;
    private static final int STATUS_SR = 2;
    private static final int STATUS_FISR = 4;
    private static final long GAME_CACHE_TTL_MS = 60_000L;
    private static final java.util.regex.Pattern VALID_PKG =
            java.util.regex.Pattern.compile("^[a-zA-Z][a-zA-Z0-9_]*(\\.[a-zA-Z][a-zA-Z0-9_]*)+$");

    private static final class GameCacheEntry {
        final boolean isGame;
        final long cachedAtMs;
        GameCacheEntry(boolean isGame, long cachedAtMs) {
            this.isGame = isGame;
            this.cachedAtMs = cachedAtMs;
        }
    }

    private static volatile Method sysPropGet;
    private static volatile Method sysPropSet;
    private static volatile Method currentAppMethod;
    private static volatile boolean reflectionInit;
    private static volatile String cachedPlatform;

    private final Hooks hooks;
    private final ClassLoader loader;
    private final Object gppListLock = new Object();
    private final Object watcherLock = new Object();
    private final Object gppStateLock = new Object();

    private volatile Context appContext;
    private volatile boolean pkgReceiverRegistered;
    private volatile String currentForegroundPkg;
    private volatile String activeGppPkg;
    private volatile int activeGppStatus = STATUS_OFF;
    private volatile boolean activeFpsCapped;
    private volatile Object gpuTunerStub;
    private volatile Method resolvedIsSupportMethod;
    private final ThreadLocal<Boolean> probingStock = new ThreadLocal<>();
    private final Set<String> stockSupportedPkgs = ConcurrentHashMap.newKeySet();
    private final Set<String> stockCheckedPkgs = ConcurrentHashMap.newKeySet();
    private final Set<String> syncedPkgsThisSession = ConcurrentHashMap.newKeySet();
    private final ConcurrentHashMap<String, GameCacheEntry> installedGameCache = new ConcurrentHashMap<>();
    private final ConcurrentHashMap<String, Boolean> dualProcessGameCache = new ConcurrentHashMap<>();
    private volatile Set<String> cachedGppList = Set.of();
    private volatile String cachedGppListStamp = "";

    private volatile Method resolvedDfWriteMethod;

    JoyoseHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install(String apkPath, String dataDir) {
        boolean gpu = Features.enabled(Features.JOYOSE_GPU);
        boolean cloud = Features.enabled(Features.JOYOSE_CLOUD_OFF);
        boolean frameControl = Features.enabled(Features.JOYOSE_NO_FC);
        boolean gameEnhance = Features.enabled(Features.GT_SUPER_RES);
        if (!gpu && !cloud && !frameControl && !gameEnhance) return;
        DexTargets targets = null;
        try {
            if (apkPath != null && !apkPath.isEmpty()) {
                targets = new DexTargets(loader, apkPath, dataDir);
            }
        } catch (Throwable failure) {
            hooks.error("Joyose scan unavailable", failure);
        }
        try {
            if (gameEnhance && isGppHardwareSupported()) {
                final DexTargets scan = targets;
                run("universal GPP SR & frame interpolation", () -> installUniversalGppEnhance(scan));
            }
            if (targets == null || (!gpu && !cloud && !frameControl)) return;
            if (gpu) {
                final DexTargets scan = targets;
                run("GPU tuner", () -> {
                    List<Method> methods = scan.usingStrings("gpu_tuner", "boolean", "GPUTUNER_SWITCH");
                    if (methods.isEmpty()) throw new NoSuchMethodException("GPU tuner switch not found");
                    for (Method method : methods) {
                        hooks.constant(method, true);
                        hooks.deoptimize(method);
                    }
                });
            }
            if (cloud) {
                final DexTargets scan = targets;
                run("Joyose cloud sync off", () -> {
                    List<Method> methods = scan.usingStrings("joyose_sync", "void", "job exist, sync local...");
                    if (methods.isEmpty()) throw new NoSuchMethodException("Joyose cloud sync not found");
                    for (Method method : methods) {
                        hooks.install(method, chain -> null);
                        hooks.deoptimize(method);
                    }
                });
            }
            // Joyose caps a game's frame rate through SurfaceFlinger ("FC"); from kashi's FPS patcher.
            if (frameControl) {
                final DexTargets scan = targets;
                run("Joyose frame cap off", () -> {
                    List<Method> methods = scan.usingStrings("joyose_fc", "void", "start FC");
                    if (methods.isEmpty()) throw new NoSuchMethodException("Joyose frame control not found");
                    for (Method method : methods) {
                        hooks.install(method, chain -> null);
                        hooks.deoptimize(method);
                    }
                });
            }
        } finally {
            if (targets != null) targets.close();
        }
    }

    private void installUniversalGppEnhance(DexTargets targets) throws Throwable {
        // Resolve every target method up front — including the foreground app-switch guard —
        // so we never partially hook GPUTunerService or enable GPP without an exit guard.
        Class<?> serviceClass = Class.forName("com.xiaomi.joyose.securitycenter.GPUTunerService", false, loader);
        Class<?> stubImplClass = resolveGpuTunerStubClass(serviceClass);
        Field outerField = findOuterServiceField(stubImplClass, serviceClass);
        Method onBindMethod = serviceClass.getDeclaredMethod("onBind", Intent.class);
        Method mIsSupport = stubImplClass.getDeclaredMethod("isSupportGameEnhancePkg", String.class);
        Method mGetSupportType = stubImplClass.getDeclaredMethod("getPictureEnhanceSupportType", String.class);
        Method mIsSupportSrFi = stubImplClass.getDeclaredMethod("isSupportSuperResolutionWithFrameInsert", String.class);
        Method mEnableSrFi = stubImplClass.getDeclaredMethod("enableSuperResolutionWithFrameInsert", String.class);
        Method mGetEnhance = stubImplClass.getDeclaredMethod("getPictureEnhancement", String.class);
        Method mGetType = stubImplClass.getDeclaredMethod("getFrameInsertingOrSuperResolution", String.class);
        Method mSetType = stubImplClass.getDeclaredMethod("setFrameInsertingOrSuperResolution", String.class, int.class);
        Method mSetEnhance = stubImplClass.getDeclaredMethod("setPictureEnhancement", String.class, boolean.class);
        Method fgGuardMethod = resolvePackageChangeGuard(targets);
        if (fgGuardMethod == null) {
            throw new NoSuchMethodException("GPP foreground guard not found; refusing to enable universal GPP");
        }
        resolvedDfWriteMethod = resolveDfWriteMethod(targets);
        resolvedIsSupportMethod = mIsSupport;
        mIsSupport.setAccessible(true);

        // Hook isFrameInsertWorking (and its enhance.a dispatcher) so GameThermalMonitor (u0.t) and
        // GamePidMonitor (u0.o) see active XApps FRC and do not race /data/system/mcd/df every 10s.
        List<Method> fiWorkingMethods = resolveFrameInsertWorkingMethods(targets);
        for (Method fiMethod : fiWorkingMethods) {
            hooks.install(fiMethod, chain -> {
                String pkg = (String) chain.getArg(0);
                if (pkg != null && isXAppsFrameInsertActive(pkg)) {
                    return Boolean.TRUE;
                }
                return chain.proceed();
            });
            hooks.deoptimize(fiMethod);
        }
        if (!fiWorkingMethods.isEmpty()) {
            hooks.info("GPP isFrameInsertWorking hooked: " + fiWorkingMethods.size());
        }

        // Foreground app switch safety: let stock Joyose notifyPackageChange run first so it never
        // overwrites our GPP props right after we apply them, then disable/restore XApps GPP cleanly.
        hooks.install(fgGuardMethod, chain -> {
            String forePkg = (String) chain.getArg(0);
            Object res = chain.proceed();
            onForegroundChanged(forePkg);
            return res;
        });
        hooks.deoptimize(fgGuardMethod);
        hooks.info("GPP foreground guard hooked: " + fgGuardMethod.getDeclaringClass().getName() + "." + fgGuardMethod.getName());

        // Capture Context & stub IBinder, and register dynamic PACKAGE_* watcher when GPUTunerService binds.
        hooks.install(onBindMethod, chain -> {
            if (chain.getThisObject() instanceof Context ctx) {
                captureContext(ctx);
            }
            Object binder = chain.proceed();
            if (binder != null && stubImplClass.isInstance(binder)) {
                gpuTunerStub = binder;
            }
            return binder;
        });

        hooks.install(mIsSupport, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            if (Boolean.TRUE.equals(probingStock.get())) {
                return chain.proceed();
            }
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            int stock = (Integer) chain.proceed();
            if (pkg != null && stockCheckedPkgs.size() < 256) stockCheckedPkgs.add(pkg);
            if (stock > 0) {
                if (pkg != null) stockSupportedPkgs.add(pkg);
                return stock;
            }
            if (isGameTarget(ctx, pkg)) {
                if (ctx != null && isInstalledGameCached(ctx, pkg)) {
                    ensureInGppWhitelist(ctx, pkg);
                }
                return getPanelMaxRefreshRate(ctx);
            }
            return 0;
        });

        hooks.install(mGetSupportType, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            int[] stock = (int[]) chain.proceed();
            if (stock != null && stock.length >= 2 && (stock[0] != 0 || stock[1] != 0)) {
                if (pkg != null) {
                    stockSupportedPkgs.add(pkg);
                    if (stockCheckedPkgs.size() < 256) stockCheckedPkgs.add(pkg);
                }
                return stock;
            }
            if (isGameTarget(ctx, pkg)) {
                return new int[]{STATUS_FI, STATUS_SR};
            }
            return stock != null ? stock : new int[2];
        });

        hooks.install(mIsSupportSrFi, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            boolean stock = (Boolean) chain.proceed();
            if (stock) {
                if (pkg != null) {
                    stockSupportedPkgs.add(pkg);
                    if (stockCheckedPkgs.size() < 256) stockCheckedPkgs.add(pkg);
                }
                return true;
            }
            return isGameTarget(ctx, pkg) && !stockSupportedPkgs.contains(pkg);
        });

        hooks.install(mEnableSrFi, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            boolean stock = (Boolean) chain.proceed();
            if (stock) {
                if (pkg != null) {
                    stockSupportedPkgs.add(pkg);
                    if (stockCheckedPkgs.size() < 256) stockCheckedPkgs.add(pkg);
                }
                return true;
            }
            return isGameTarget(ctx, pkg) && !stockSupportedPkgs.contains(pkg);
        });

        hooks.install(mGetEnhance, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            if (pkg == null || isStockSupported(stub, pkg) || isDualProcessRenderGame(ctx, pkg)) {
                return chain.proceed();
            }
            return isSavedOn(ctx, pkg);
        });

        hooks.install(mGetType, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            if (pkg == null || isStockSupported(stub, pkg) || isDualProcessRenderGame(ctx, pkg)) {
                return chain.proceed();
            }
            return savedType(ctx, pkg);
        });

        hooks.install(mSetType, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            if (pkg == null || isStockSupported(stub, pkg) || isDualProcessRenderGame(ctx, pkg)) {
                return chain.proceed();
            }
            if (!isValidGamePkg(pkg) || !(chain.getArg(1) instanceof Integer rawType)) return null;
            int type = normalizeGppStatus(rawType);
            saveType(ctx, pkg, type);
            if (type == STATUS_OFF) {
                boolean wasOn = isSavedOn(ctx, pkg);
                saveOn(ctx, pkg, false);
                if (pkg.equals(activeGppPkg) || activeFpsCapped || wasOn) {
                    applyHardwareGpp(ctx, null, STATUS_OFF, true);
                }
                return chain.proceed();
            } else if (isSavedOn(ctx, pkg)) {
                ensureInGppWhitelist(ctx, pkg);
                if (isForegroundOrActiveGame(ctx, pkg)) {
                    applyHardwareGpp(ctx, pkg, type, false);
                }
            }
            hooks.info("GPP setType pkg=" + pkg + " type=" + type + " on=" + isSavedOn(ctx, pkg));
            return null;
        });

        hooks.install(mSetEnhance, chain -> {
            Object stub = chain.getThisObject();
            if (stub != null) gpuTunerStub = stub;
            Context ctx = contextFromStub(stub, outerField);
            String pkg = (String) chain.getArg(0);
            boolean enable = (Boolean) chain.getArg(1);
            if (!enable) {
                // Never swallow setPictureEnhancement(pkg, false): always clean up any XApps GPP/DF
                // state and proceed so stock Joyose also turns off its own native FRC/SR state.
                if (pkg != null && isValidGamePkg(pkg)) {
                    boolean wasOn = isSavedOn(ctx, pkg);
                    saveOn(ctx, pkg, false);
                    if (pkg.equals(activeGppPkg) || activeFpsCapped || wasOn) {
                        applyHardwareGpp(ctx, null, STATUS_OFF, true);
                    }
                }
                return chain.proceed();
            }
            if (pkg == null || isStockSupported(stub, pkg) || isDualProcessRenderGame(ctx, pkg)) {
                return chain.proceed();
            }
            if (!isValidGamePkg(pkg)) return null;
            saveOn(ctx, pkg, true);
            ensureInGppWhitelist(ctx, pkg);
            int type = savedType(ctx, pkg);
            if (type != STATUS_OFF && isForegroundOrActiveGame(ctx, pkg)) {
                applyHardwareGpp(ctx, pkg, type, false);
            }
            hooks.info("GPP setEnable pkg=" + pkg + " enable=true type=" + type);
            return null;
        });

        // Try capturing Application context immediately so boot-time game launches restore GPP
        // and newly installed games sync even before GPUTunerService.onBind is called.
        resolveContext();
    }

    private Class<?> resolveGpuTunerStubClass(Class<?> serviceClass) throws ClassNotFoundException {
        String base = serviceClass.getName();
        for (int i = 1; i <= 5; i++) {
            try {
                Class<?> cand = Class.forName(base + "$" + i, false, loader);
                cand.getDeclaredMethod("isSupportGameEnhancePkg", String.class);
                return cand;
            } catch (Throwable ignored) { }
        }
        for (Class<?> inner : serviceClass.getDeclaredClasses()) {
            try {
                inner.getDeclaredMethod("isSupportGameEnhancePkg", String.class);
                return inner;
            } catch (NoSuchMethodException ignored) { }
        }
        return Class.forName(base + "$1", false, loader);
    }

    private Method resolvePackageChangeGuard(DexTargets targets) {
        if (targets == null) return null;
        try {
            List<Method> candidates = targets.matching("joyose_fg_dispatcher_v2", () ->
                    org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                            .returnType("void")
                            .paramTypes("java.lang.String", "java.lang.String")
                            .addInvoke(org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                                    .name("notifyPackageChange")
                                    .paramTypes("java.lang.String", "java.lang.String")));
            return selectPackageChangeDispatcher(candidates);
        } catch (Throwable failure) {
            hooks.error("GPP foreground guard DexKit lookup failed", failure);
            return null;
        }
    }

    /**
     * Picks the single top-level dispatcher method calling {@code notifyPackageChange(String, String)}
     * while excluding concrete backend implementations of the enhance interface.
     */
    static Method selectPackageChangeDispatcher(List<Method> candidates) {
        if (candidates == null || candidates.isEmpty()) return null;
        List<Method> dispatchers = new java.util.ArrayList<>();
        for (Method m : candidates) {
            if (m == null) continue;
            int mod = m.getModifiers();
            Class<?> owner = m.getDeclaringClass();
            if (java.lang.reflect.Modifier.isAbstract(mod) || owner.isInterface()
                    || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] params = m.getParameterTypes();
            if (m.getReturnType() != void.class || params.length != 2
                    || params[0] != String.class || params[1] != String.class) continue;
            if (implementsNotifyPackageChangeInterface(owner)) continue;
            dispatchers.add(m);
        }
        if (dispatchers.size() == 1) return dispatchers.get(0);
        if (dispatchers.size() > 1) {
            List<Method> narrowed = new java.util.ArrayList<>();
            for (Method m : dispatchers) {
                if (m.getDeclaringClass().getName().startsWith("com.xiaomi.joyose.enhance.")
                        && !"notifyPackageChange".equals(m.getName())) {
                    narrowed.add(m);
                }
            }
            if (narrowed.size() == 1) return narrowed.get(0);
        }
        return null;
    }

    private static boolean implementsNotifyPackageChangeInterface(Class<?> cls) {
        for (Class<?> cur = cls; cur != null && cur != Object.class; cur = cur.getSuperclass()) {
            for (Class<?> iface : cur.getInterfaces()) {
                if (declaresNotifyPackageChange(iface)) return true;
            }
        }
        return false;
    }

    private static boolean declaresNotifyPackageChange(Class<?> iface) {
        try {
            iface.getDeclaredMethod("notifyPackageChange", String.class, String.class);
            return true;
        } catch (NoSuchMethodException ignored) { }
        for (Class<?> parent : iface.getInterfaces()) {
            if (declaresNotifyPackageChange(parent)) return true;
        }
        return false;
    }

    private List<Method> resolveFrameInsertWorkingMethods(DexTargets targets) {
        if (targets == null) return List.of();
        List<Method> result = new java.util.ArrayList<>();
        try {
            List<Method> dispatchers = targets.matching("joyose_fi_working_dispatch_v1", () ->
                    org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                            .returnType("boolean")
                            .paramTypes("java.lang.String")
                            .addInvoke(org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                                    .name("isFrameInsertWorking")
                                    .paramTypes("java.lang.String")));
            for (Method m : dispatchers) {
                int mod = m.getModifiers();
                if (!java.lang.reflect.Modifier.isAbstract(mod) && !m.getDeclaringClass().isInterface()
                        && !m.isSynthetic() && !m.isBridge() && !result.contains(m)) {
                    result.add(m);
                }
            }
        } catch (Throwable ignored) { }
        try {
            for (Method m : targets.named("joyose_fi_working_impl_v1", "isFrameInsertWorking")) {
                int mod = m.getModifiers();
                Class<?>[] p = m.getParameterTypes();
                if (!java.lang.reflect.Modifier.isAbstract(mod) && !m.getDeclaringClass().isInterface()
                        && !m.isSynthetic() && !m.isBridge()
                        && m.getReturnType() == boolean.class && p.length == 1 && p[0] == String.class
                        && !result.contains(m)) {
                    result.add(m);
                }
            }
        } catch (Throwable ignored) { }
        return result;
    }

    private boolean isXAppsFrameInsertActive(String pkg) {
        return activeFpsCapped && pkg != null && pkg.equals(activeGppPkg)
                && (activeGppStatus == STATUS_FI || activeGppStatus == STATUS_FISR);
    }

    private boolean isStockSupported(Object stub, String pkg) {
        if (pkg == null) return false;
        if (stockSupportedPkgs.contains(pkg)) return true;
        Object targetStub = stub != null ? stub : gpuTunerStub;
        Method isSupport = resolvedIsSupportMethod;
        if (targetStub == null || isSupport == null || stockCheckedPkgs.contains(pkg)) return false;
        if (Boolean.TRUE.equals(probingStock.get())) return false;
        probingStock.set(Boolean.TRUE);
        try {
            Object res = isSupport.invoke(targetStub, pkg);
            if (stockCheckedPkgs.size() < 256) stockCheckedPkgs.add(pkg);
            if (res instanceof Integer v && v > 0) {
                stockSupportedPkgs.add(pkg);
                return true;
            }
        } catch (Throwable ignored) {
        } finally {
            probingStock.remove();
        }
        return false;
    }

    static boolean isKnownDualProcessGame(String pkg) {
        return "com.mobile.legends".equals(pkg);
    }

    private boolean isDualProcessRenderGame(Context ctx, String pkg) {
        if (pkg == null) return false;
        if (isKnownDualProcessGame(pkg)) return true;
        Boolean cached = dualProcessGameCache.get(pkg);
        if (cached != null) return cached;
        Context resolved = ctx != null ? ctx : resolveContext();
        if (resolved == null) return false;
        boolean result = detectDualProcessRenderGame(resolved, pkg);
        if (dualProcessGameCache.size() >= 256) dualProcessGameCache.clear();
        dualProcessGameCache.put(pkg, result);
        return result;
    }

    private static boolean detectDualProcessRenderGame(Context ctx, String pkg) {
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return false;
            String childPrefix = pkg + ":";
            Intent launch = pm.getLaunchIntentForPackage(pkg);
            if (launch != null) {
                ResolveInfo ri = pm.resolveActivity(launch, 0);
                if (ri != null && ri.activityInfo != null && ri.activityInfo.processName != null
                        && ri.activityInfo.processName.startsWith(childPrefix)) {
                    return true;
                }
            }
            PackageInfo pi = pm.getPackageInfo(pkg, PackageManager.GET_ACTIVITIES);
            if (pi != null && pi.activities != null) {
                for (ActivityInfo ai : pi.activities) {
                    if (ai == null || ai.processName == null || !ai.processName.startsWith(childPrefix)) continue;
                    String lower = ai.processName.substring(childPrefix.length()).toLowerCase(java.util.Locale.ROOT);
                    if (lower.contains("unity") || lower.contains("unreal")
                            || lower.contains("render") || lower.contains("vulkan")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private Method resolveDfWriteMethod(DexTargets targets) {
        if (targets == null) return null;
        try {
            Class<?> dfClass = targets.classUsing("joyose_df_class_v2", MCD_DF_FILE, "SmartPhoneTag_MiDFUtils");
            return findStaticDfWriteMethod(dfClass);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Finds the unique static {@code (Context, String, int, int) -> void} writer on MiDFUtils. */
    static Method findStaticDfWriteMethod(Class<?> dfClass) {
        if (dfClass == null) return null;
        Method match = null;
        for (Method m : dfClass.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!java.lang.reflect.Modifier.isStatic(mod) || java.lang.reflect.Modifier.isAbstract(mod)
                    || m.isSynthetic() || m.isBridge()) continue;
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == void.class && p.length == 4
                    && p[0] == Context.class && p[1] == String.class
                    && p[2] == int.class && p[3] == int.class) {
                if (match != null) return null;
                match = m;
            }
        }
        if (match != null) match.setAccessible(true);
        return match;
    }

    private boolean isForegroundOrActiveGame(Context ctx, String pkg) {
        if (!isValidGamePkg(pkg)) return false;
        String fore = currentForegroundPkg;
        if (pkg.equals(activeGppPkg)) return true;
        if (fore != null) return pkg.equals(fore);
        return isGameTarget(ctx, pkg);
    }

    static int normalizeGppStatus(int rawType) {
        if (rawType == STATUS_FI || rawType == STATUS_SR || rawType == STATUS_FISR) return rawType;
        if (rawType == (STATUS_FI | STATUS_SR)) return STATUS_FISR;
        return STATUS_OFF;
    }

    private void onForegroundChanged(String forePkg) {
        synchronized (gppStateLock) {
            currentForegroundPkg = forePkg;
            Context ctx = resolveContext();
            String active = activeGppPkg;
            boolean wantRestore = forePkg != null
                    && !isStockSupported(gpuTunerStub, forePkg)
                    && !isDualProcessRenderGame(ctx, forePkg)
                    && ctx != null && isSavedOn(ctx, forePkg);
            int restoreType = wantRestore ? normalizeGppStatus(savedType(ctx, forePkg)) : STATUS_OFF;
            if (wantRestore && restoreType != STATUS_OFF) {
                ensureInGppWhitelist(ctx, forePkg);
                if (!forePkg.equals(active) || restoreType != activeGppStatus) {
                    applyHardwareGppLocked(ctx, forePkg, restoreType, false);
                    hooks.info("GPP restored on foreground: pkg=" + forePkg + " type=" + restoreType);
                }
                return;
            }
            if (active != null && !active.equals(forePkg)) {
                applyHardwareGppLocked(ctx, null, STATUS_OFF, true);
                hooks.info("GPP stopped on leave: prev=" + active + " fore=" + forePkg);
            }
        }
    }

    private void applyHardwareGpp(Context ctx, String pkg, int status, boolean forceDisable) {
        synchronized (gppStateLock) {
            applyHardwareGppLocked(ctx, pkg, status, forceDisable);
        }
    }

    static boolean shouldApplyFrameInsertion(int panelHz) {
        return panelHz > 60;
    }

    static int computeFrcHalfFps(int panelHz) {
        return shouldApplyFrameInsertion(panelHz) ? Math.max(30, panelHz / 2) : -1;
    }

    static String upscaleRatioValue(boolean newerQcom, boolean wantSr) {
        if (!wantSr) return "0";
        return newerQcom ? "1" : "1.5";
    }

    private void applyHardwareGppLocked(Context ctx, String pkg, int status, boolean forceDisable) {
        // Idempotent guard: avoid rewriting vendor.gpp.* if state is unchanged, because every write
        // triggers a VPP session reconfiguration stall (~200ms) inside gppservice.
        if (!forceDisable && status == activeGppStatus && ((pkg == null && activeGppPkg == null)
                || (pkg != null && pkg.equals(activeGppPkg)))) {
            return;
        }

        String platform = cachedPlatform;
        if (platform == null) {
            platform = getProp("ro.board.platform", "");
            cachedPlatform = platform;
        }
        boolean newerQcom = usesNewerGfrcProps(platform, getProp("ro.vendor.gpp.gfrc.support", ""));
        String interpProp = newerQcom ? "vendor.gpp.gfrc.interp.rate" : "vendor.gpp.frc.interp.factor";
        String upscaleProp = newerQcom ? "vendor.gpp.gfrc.upscale.ratio" : "vendor.gpp.frc.upscale.ratio";
        String clearedDim = newerQcom ? "0" : "";

        if (pkg == null || status == STATUS_OFF || isDualProcessRenderGame(ctx, pkg)) {
            setDynamicRenderFps(ctx, null, -1);
            activeFpsCapped = false;
            setProp(interpProp, "0");
            setProp(upscaleProp, "0");
            setProp("vendor.gpp.maxw", clearedDim);
            setProp("vendor.gpp.maxh", clearedDim);
            setProp("vendor.gpp.frc.enable", "0x21");
            activeGppPkg = null;
            activeGppStatus = STATUS_OFF;
            return;
        }

        boolean wantFi = (status == STATUS_FI || status == STATUS_FISR);
        boolean wantSr = (status == STATUS_SR || status == STATUS_FISR);

        // Match stock Joyose (o/a & m/g): never engage FRC when panel refresh rate is <= 60 Hz
        // (avoids halving 60 Hz gameplay down to 30 FPS).
        int panelHz = wantFi ? getPanelMaxRefreshRate(ctx) : 0;
        boolean effectiveFi = wantFi && shouldApplyFrameInsertion(panelHz);
        if (wantFi && !effectiveFi) {
            hooks.info("GPP FRC skipped: panelHz=" + panelHz + " <= 60 for pkg=" + pkg);
        }
        if (!effectiveFi && !wantSr) {
            setDynamicRenderFps(ctx, null, -1);
            activeFpsCapped = false;
            setProp(interpProp, "0");
            setProp(upscaleProp, "0");
            setProp("vendor.gpp.maxw", clearedDim);
            setProp("vendor.gpp.maxh", clearedDim);
            setProp("vendor.gpp.frc.enable", "0x21");
            activeGppPkg = null;
            activeGppStatus = STATUS_OFF;
            return;
        }

        // 1. Frame Interpolation (2x G-FRC+): pace native game rendering to half of the panel refresh rate
        // via Xiaomi's MiDFUtils (/data/system/mcd/df). When wantFi is false (e.g. SR-only), ALWAYS keep
        // /data/system/mcd/df empty and NEVER write vendor.gpp.frc.enable=0x22.
        if (effectiveFi) {
            int halfFps = computeFrcHalfFps(panelHz);
            setDynamicRenderFps(ctx, pkg, halfFps);
            activeFpsCapped = true;
        } else {
            setDynamicRenderFps(ctx, null, -1);
            activeFpsCapped = false;
        }

        // 2. Super Resolution (AIS 1.5x): set calibrated 16px-aligned maxw/maxh input bounds so Hexagon DSP
        // never overflows its per-frame resolution budget on WQHD (3200x1440) panels (matching Xiaomi's
        // own 1920x864 profile on WQHD and 1600x720 on FHD+). Newer GFRC (canoe/art) expects integer 1/2.
        if (wantSr) {
            int[] bounds = computeSafeSrBounds(ctx);
            setProp("vendor.gpp.maxw", String.valueOf(bounds[0]));
            setProp("vendor.gpp.maxh", String.valueOf(bounds[1]));
            setProp(upscaleProp, upscaleRatioValue(newerQcom, true));
        } else {
            setProp("vendor.gpp.maxw", clearedDim);
            setProp("vendor.gpp.maxh", clearedDim);
            setProp(upscaleProp, "0");
        }

        if (effectiveFi) {
            setProp(interpProp, "1");
            setProp("vendor.gpp.frc.enable", "0x22");
        } else {
            setProp(interpProp, "0");
            if ("0x22".equalsIgnoreCase(getProp("vendor.gpp.frc.enable", ""))) {
                setProp("vendor.gpp.frc.enable", "0x21");
            }
        }
        activeGppPkg = pkg;
        activeGppStatus = effectiveFi ? (wantSr ? STATUS_FISR : STATUS_FI) : STATUS_SR;
        hooks.info("GPP applied: pkg=" + pkg + " fi=" + effectiveFi + " sr=" + wantSr
                + " maxw=" + getProp("vendor.gpp.maxw", "") + " maxh=" + getProp("vendor.gpp.maxh", ""));
    }

    /**
     * Computes safe 16-pixel-aligned landscape input bounds (maxw x maxh) for 1.5x AI Super Resolution.
     * On 3200x1440 (WQHD+) -> 1920x864 (exact match to Xiaomi's xuanyuan profile).
     * On 2712x1220 (1.5K)  -> 1808x800.
     * On 2400x1080 (FHD+)  -> 1600x720.
     */
    @SuppressWarnings("deprecation")
    private static int[] computeSafeSrBounds(Context ctx) {
        int longSide = 2400;
        int shortSide = 1080;
        try {
            if (ctx != null) {
                int w = 0, h = 0;
                DisplayManager dm = ctx.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    Display.Mode mode = display.getMode();
                    if (mode != null && mode.getPhysicalWidth() > 0 && mode.getPhysicalHeight() > 0) {
                        w = mode.getPhysicalWidth();
                        h = mode.getPhysicalHeight();
                    }
                }
                if (w <= 0 || h <= 0) {
                    WindowManager wm = (WindowManager) ctx.getSystemService(Context.WINDOW_SERVICE);
                    if (wm != null) {
                        if (Build.VERSION.SDK_INT >= 30) {
                            Rect bounds = wm.getMaximumWindowMetrics().getBounds();
                            w = bounds.width();
                            h = bounds.height();
                        } else {
                            Display d = wm.getDefaultDisplay();
                            if (d != null) {
                                Point p = new Point();
                                d.getRealSize(p);
                                w = p.x;
                                h = p.y;
                            }
                        }
                    }
                }
                if (w > 0 && h > 0) {
                    longSide = Math.max(w, h);
                    shortSide = Math.min(w, h);
                }
            }
        } catch (Throwable ignored) { }
        return computeSafeSrBoundsForSize(longSide, shortSide);
    }

    static int[] computeSafeSrBoundsForSize(int w, int h) {
        int longSide = (w > 0 && h > 0) ? Math.max(w, h) : 2400;
        int shortSide = (w > 0 && h > 0) ? Math.min(w, h) : 1080;
        int targetW = ((int) (longSide / 1.5f)) & ~15;
        int targetH = ((int) (shortSide / 1.5f)) & ~15;
        if (targetW > 1920) {
            targetH = ((int) (targetH * (1920.0f / targetW))) & ~15;
            targetW = 1920;
        }
        return new int[]{Math.max(1280, targetW), Math.max(576, targetH)};
    }

    static boolean usesNewerGfrcProps(String platform, String gfrcSupportProp) {
        return "canoe".equals(platform) || "art".equals(platform)
                || "kera".equals(platform) || "kaanapali".equals(platform)
                || "true".equalsIgnoreCase(gfrcSupportProp);
    }

    static int clampPanelRefreshRate(int hz) {
        return (hz >= 60 && hz <= 240) ? hz : 0;
    }

    private static int getPanelMaxRefreshRate(Context ctx) {
        try {
            if (ctx != null) {
                int rate = clampPanelRefreshRate(
                        Settings.Secure.getInt(ctx.getContentResolver(), "user_refresh_rate", 0));
                if (rate > 0) return rate;
                // HyperOS "Default / Dynamic" refresh rate stores 0: query the active panel's max mode.
                DisplayManager dm = ctx.getSystemService(DisplayManager.class);
                Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
                if (display != null) {
                    float maxHz = 0f;
                    for (Display.Mode mode : display.getSupportedModes()) {
                        if (mode.getRefreshRate() > maxHz) maxHz = mode.getRefreshRate();
                    }
                    int rounded = clampPanelRefreshRate(Math.round(maxHz));
                    if (rounded > 0) return rounded;
                }
            }
        } catch (Throwable ignored) { }
        return 120;
    }

    /**
     * Sets or clears the per-game native render FPS target using Joyose's MiDFUtils (com.xiaomi.joyose.utils.w.i),
     * falling back to direct /data/system/mcd/df write if the helper method name changes.
     */
    private void setDynamicRenderFps(Context ctx, String pkg, int fps) {
        if (pkg != null && !isValidPkgName(pkg)) return;
        int safeFps = (pkg != null && fps > 0) ? Math.min(fps, 240) : -1;
        boolean clearing = (pkg == null || safeFps <= 0);
        try {
            Method write = resolvedDfWriteMethod;
            if (ctx != null && write != null) {
                int reason = clearing ? 3 : 2;
                write.invoke(null, ctx, pkg, safeFps, reason);
                if (!clearing || new File(MCD_DF_FILE).length() == 0L) {
                    return;
                }
            }
        } catch (Throwable ignored) { }
        // Direct fallback for /data/system/mcd/df (system-writable node used by MCD/SurfaceFlinger).
        try (OutputStreamWriter out = new OutputStreamWriter(new FileOutputStream(MCD_DF_FILE, false), StandardCharsets.UTF_8)) {
            if (!clearing) {
                out.write(pkg + " " + safeFps);
            } else {
                out.write("");
            }
            out.flush();
        } catch (Throwable ignored) { }
        try {
            Os.chmod(MCD_DF_FILE, 0666);
        } catch (Throwable ignored) { }
    }

    private void captureContext(Context ctx) {
        if (ctx == null) return;
        Context app = ctx.getApplicationContext();
        if (app == null) app = ctx;
        appContext = app;
        registerGameInstallWatcher(app);
    }

    private Context resolveContext() {
        Context ctx = appContext;
        if (ctx != null) return ctx;
        try {
            initReflection();
            Method m = currentAppMethod;
            Object app = m == null ? null : m.invoke(null);
            if (app instanceof Context) {
                captureContext((Context) app);
                return appContext;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private Context contextFromStub(Object stub, Field outerField) {
        Context ctx = appContext;
        if (ctx != null) return ctx;
        if (stub != null && outerField != null) {
            try {
                Object outer = outerField.get(stub);
                if (outer instanceof Context) {
                    captureContext((Context) outer);
                    return appContext;
                }
            } catch (Throwable ignored) { }
        }
        return resolveContext();
    }

    private static Field findOuterServiceField(Class<?> stubImplClass, Class<?> serviceClass) {
        for (Field f : stubImplClass.getDeclaredFields()) {
            if (serviceClass.isAssignableFrom(f.getType())) {
                f.setAccessible(true);
                return f;
            }
        }
        return null;
    }

    /**
     * Watches for newly installed games directly inside the persistent Joyose process.
     * As soon as a game is installed, signals XApps to append it to gpp_app_list and reload gppservice.
     */
    private void registerGameInstallWatcher(Context ctx) {
        if (pkgReceiverRegistered) return;
        synchronized (watcherLock) {
            if (pkgReceiverRegistered) return;
            try {
                IntentFilter filter = new IntentFilter(Intent.ACTION_PACKAGE_ADDED);
                filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
                filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
                filter.addDataScheme("package");
                BroadcastReceiver receiver = new BroadcastReceiver() {
                    @Override
                    public void onReceive(Context c, Intent intent) {
                        if (intent == null || intent.getData() == null) return;
                        String pkg = intent.getData().getSchemeSpecificPart();
                        if (pkg != null) {
                            installedGameCache.remove(pkg);
                            dualProcessGameCache.remove(pkg);
                            stockCheckedPkgs.remove(pkg);
                        }
                        if (Intent.ACTION_PACKAGE_REMOVED.equals(intent.getAction())) {
                            if (pkg != null) {
                                syncedPkgsThisSession.remove(pkg);
                                stockSupportedPkgs.remove(pkg);
                                boolean replacing = intent.getBooleanExtra(Intent.EXTRA_REPLACING, false);
                                synchronized (gppStateLock) {
                                    if (!replacing) {
                                        clearSavedState(c, pkg);
                                    }
                                    // Only the running game's own update ends its session, not any other app's.
                                    if (pkg.equals(activeGppPkg)) {
                                        applyHardwareGppLocked(c, null, STATUS_OFF, true);
                                    }
                                }
                            }
                            return;
                        }
                        if (!isValidGamePkg(pkg) || isDualProcessRenderGame(c, pkg)) return;
                        if (isInstalledGame(c, pkg)) {
                            installedGameCache.put(pkg, new GameCacheEntry(true, android.os.SystemClock.elapsedRealtime()));
                            hooks.info("New game installed, syncing GPP whitelist: " + pkg);
                            if (requestGppWhitelistSync(c, pkg)) {
                                syncedPkgsThisSession.add(pkg);
                            }
                        }
                    }
                };
                if (Build.VERSION.SDK_INT >= 33) {
                    ctx.registerReceiver(receiver, filter, Context.RECEIVER_EXPORTED);
                } else {
                    ctx.registerReceiver(receiver, filter);
                }
                pkgReceiverRegistered = true;
                hooks.info("GPP auto-sync watcher registered for newly installed games");
            } catch (Throwable failure) {
                hooks.error("GPP install watcher unavailable", failure);
            }
        }
    }

    private boolean isGameTarget(Context ctx, String pkg) {
        if (!isValidGamePkg(pkg)) return false;
        Context resolved = ctx != null ? ctx : resolveContext();
        if (isDualProcessRenderGame(resolved, pkg)) return false;
        if (isPkgInGppList(pkg)) return true;
        return resolved != null && isInstalledGameCached(resolved, pkg);
    }

    private boolean isInstalledGameCached(Context ctx, String pkg) {
        long now = android.os.SystemClock.elapsedRealtime();
        GameCacheEntry cached = installedGameCache.get(pkg);
        if (cached != null && now - cached.cachedAtMs < GAME_CACHE_TTL_MS) {
            return cached.isGame;
        }
        boolean result = isInstalledGame(ctx, pkg);
        if (installedGameCache.size() >= 256) {
            installedGameCache.entrySet().removeIf(e -> now - e.getValue().cachedAtMs >= GAME_CACHE_TTL_MS);
            if (installedGameCache.size() >= 256) installedGameCache.clear();
        }
        installedGameCache.put(pkg, new GameCacheEntry(result, now));
        return result;
    }

    private static boolean isInstalledGame(Context ctx, String pkg) {
        if (ctx == null || pkg == null) return false;
        try {
            PackageManager pm = ctx.getPackageManager();
            if (pm == null) return false;
            ApplicationInfo ai = pm.getApplicationInfo(pkg, 0);
            if (Build.VERSION.SDK_INT >= 26 && ai.category == ApplicationInfo.CATEGORY_GAME) return true;
            return (ai.flags & ApplicationInfo.FLAG_IS_GAME) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void ensureInGppWhitelist(Context ctx, String pkg) {
        if (ctx == null || pkg == null) return;
        if (syncedPkgsThisSession.contains(pkg) || isPkgInGppList(pkg)) return;
        if (requestGppWhitelistSync(ctx, pkg)) {
            syncedPkgsThisSession.add(pkg);
        }
    }

    private boolean requestGppWhitelistSync(Context ctx, String pkg) {
        try {
            Intent intent = new Intent(ACTION_SYNC_GPP);
            intent.setClassName(XAPPS_PKG, XAPPS_RECEIVER);
            if (pkg != null) intent.putExtra("pkg", pkg);
            // Never kill gppservice while a game may be opening or running in foreground.
            intent.putExtra(EXTRA_NO_KILL, true);
            intent.addFlags(Intent.FLAG_INCLUDE_STOPPED_PACKAGES);
            if (Build.VERSION.SDK_INT >= 34) {
                Bundle opts = BroadcastOptions.makeBasic().setShareIdentityEnabled(true).toBundle();
                ctx.sendBroadcast(intent, null, opts);
            } else {
                ctx.sendBroadcast(intent);
            }
            return true;
        } catch (Throwable failure) {
            hooks.error("GPP whitelist sync broadcast failed", failure);
            return false;
        }
    }

    private boolean isPkgInGppList(String pkg) {
        File file = new File(GPP_PROD_LIST);
        if (!file.exists()) file = new File(GPP_SYSEXT_LIST);
        if (!file.exists()) return false;
        String stamp = file.getPath() + ":" + file.lastModified() + ":" + file.length();
        Set<String> set = cachedGppList;
        if (!stamp.equals(cachedGppListStamp)) {
            synchronized (gppListLock) {
                if (!stamp.equals(cachedGppListStamp)) {
                    Set<String> parsed = new HashSet<>();
                    try (BufferedReader br = new BufferedReader(new InputStreamReader(new FileInputStream(file), StandardCharsets.UTF_8))) {
                        String line;
                        while ((line = br.readLine()) != null) {
                            String trimmed = line.trim();
                            if (!trimmed.isEmpty() && !trimmed.startsWith("#")) parsed.add(trimmed);
                        }
                        cachedGppList = Collections.unmodifiableSet(parsed);
                        cachedGppListStamp = stamp;
                    } catch (Throwable ignored) { }
                }
                set = cachedGppList;
            }
        }
        return set.contains(pkg);
    }

    private static boolean isGppHardwareSupported() {
        return isGppHardwareSupported(
                DeviceCapabilities.isXringSoc() || DeviceCapabilities.isMediaTekSoc(),
                "true".equals(getProp("ro.vendor.display.gppservice.support", "")),
                new File("/system_ext/bin/gppservice").exists(),
                new File(GPP_PROD_LIST).exists(),
                new File(GPP_SYSEXT_LIST).exists()
        );
    }

    /**
     * Pure Qualcomm GPP hardware guard.
     * Standalone {@code ro.vendor.gpp.frc.support=true} is excluded because XRING O3 devices
     * (e.g. Pad 9 Pro Max) reuse it for XRING FISR without Qualcomm {@code gppservice} or
     * {@code gpp_app_list}.
     */
    static boolean isGppHardwareSupported(
            boolean xringSoc,
            boolean gppServiceProp,
            boolean hasGppServiceBin,
            boolean hasProdList,
            boolean hasSysExtList
    ) {
        if (xringSoc) return false;
        return gppServiceProp || hasGppServiceBin || hasProdList || hasSysExtList;
    }

    static boolean isValidPkgName(String pkg) {
        return pkg != null && pkg.length() <= 255 && VALID_PKG.matcher(pkg).matches();
    }

    static boolean isValidGamePkg(String pkg) {
        return isValidPkgName(pkg) && !pkg.startsWith("com.miui.") && !pkg.equals("android");
    }

    private static SharedPreferences prefs(Context ctx) {
        return ctx == null ? null : ctx.getSharedPreferences(PREFS_NAME, Context.MODE_PRIVATE);
    }

    private static boolean isSavedOn(Context ctx, String pkg) {
        SharedPreferences p = prefs(ctx);
        return p != null && p.getBoolean("on_" + pkg, false);
    }

    private static void saveOn(Context ctx, String pkg, boolean on) {
        SharedPreferences p = prefs(ctx);
        if (p != null) p.edit().putBoolean("on_" + pkg, on).apply();
    }

    private static int savedType(Context ctx, String pkg) {
        SharedPreferences p = prefs(ctx);
        return p == null ? STATUS_OFF : p.getInt("type_" + pkg, STATUS_OFF);
    }

    private static void saveType(Context ctx, String pkg, int type) {
        SharedPreferences p = prefs(ctx);
        if (p != null) p.edit().putInt("type_" + pkg, type).apply();
    }

    private static void clearSavedState(Context ctx, String pkg) {
        SharedPreferences p = prefs(ctx);
        if (p != null) p.edit().remove("on_" + pkg).remove("type_" + pkg).apply();
    }

    private static void initReflection() {
        if (reflectionInit) return;
        synchronized (JoyoseHooks.class) {
            if (reflectionInit) return;
            try {
                Class<?> sp = Class.forName("android.os.SystemProperties");
                sysPropGet = sp.getMethod("get", String.class, String.class);
                sysPropSet = sp.getMethod("set", String.class, String.class);
            } catch (Throwable ignored) { }
            try {
                currentAppMethod = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
            } catch (Throwable ignored) { }
            reflectionInit = true;
        }
    }

    private static String getProp(String key, String fallback) {
        try {
            initReflection();
            Method get = sysPropGet;
            if (get == null) return fallback;
            Object val = get.invoke(null, key, fallback);
            return val instanceof String ? (String) val : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static void setProp(String key, String value) {
        try {
            initReflection();
            Method set = sysPropSet;
            if (set != null) set.invoke(null, key, value);
        } catch (Throwable ignored) { }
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
}

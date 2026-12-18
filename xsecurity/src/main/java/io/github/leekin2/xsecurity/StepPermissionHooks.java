package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.pm.ProviderInfo;
import android.os.SystemClock;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicLong;

/**
 * On HyperOS Android 17 (e.g. Xiaomi 17 Pro Max), Xiaomi removed android.permission.ACTIVITY_RECOGNITION
 * from com.android.systemui while keeping it on com.miui.aod. That causes System UI's lock screen
 * step kit to fail with SecurityException when querying content://com.miui.providers.steps/item.
 * Grants ACTIVITY_RECOGNITION checks and com.miui.providers.steps access strictly to
 * com.android.systemui when lock screen kits are enabled.
 */
final class StepPermissionHooks {
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String MIUI_AOD = "com.miui.aod";
    private static final String STEPS_AUTHORITY = "com.miui.providers.steps";
    private static final String ACTIVITY_RECOGNITION = "android.permission.ACTIVITY_RECOGNITION";
    static final int OP_ACTIVITY_RECOGNITION = 79;
    private static final long UID_RETRY_BACKOFF_MS = 30_000L;
    static final int MAX_AOD_RESOLVE_ATTEMPTS = 3;
    private static final int BOOT_WARMUP_MAX_ATTEMPTS = 10;
    private static final long BOOT_WARMUP_SLEEP_MS = 2_000L;
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static final String[] PERM_CLASSES = {
            "com.android.server.permission.access.permission.PermissionService",
            "com.android.server.pm.permission.PermissionManagerService",
            "com.android.server.pm.permission.PermissionManagerServiceImpl",
            "com.android.server.pm.permission.PermissionManagerService$PermissionManagerServiceInternalImpl",
    };

    static boolean isSystemUiName(String name) {
        return SYSTEM_UI.equals(name) || (name != null && name.startsWith(SYSTEM_UI + ":"))
                || MIUI_AOD.equals(name) || (name != null && name.startsWith(MIUI_AOD + ":"));
    }

    static boolean isActivityRecognitionOp(Object opArg) {
        return opArg instanceof Integer code && code == OP_ACTIVITY_RECOGNITION;
    }

    static boolean isTargetPermissionPair(Object a0, Object a1) {
        return (a0 instanceof String s0 && isSystemUiName(s0) && ACTIVITY_RECOGNITION.equals(a1))
                || (ACTIVITY_RECOGNITION.equals(a0) && a1 instanceof String s1 && isSystemUiName(s1));
    }

    static boolean stepGrantEnabled() {
        return Features.enabled(Features.AOD_KITS) || Features.enabled(Features.AOD_ALL);
    }

    static boolean shouldGiveUpAodResolve(int sysUiAppId, int miuiAodAppId, int missingAttempts) {
        return sysUiAppId > 0 && miuiAodAppId <= 0 && missingAttempts >= MAX_AOD_RESOLVE_ATTEMPTS;
    }

    private final Hooks hooks;
    private final ClassLoader loader;
    private volatile int systemUiAppId = -1;
    private volatile int aodAppId = -1;
    private volatile int aodMissingAttempts = 0;
    private volatile boolean aodConfirmedAbsent = false;
    private final AtomicBoolean resolvingUids = new AtomicBoolean();
    private final AtomicLong lastUidResolveAtMs = new AtomicLong();
    private volatile Context cachedContext;
    private volatile Constructor<?> syncNotedAppOpCtor;
    private volatile Method attrGetUid, attrGetPkg, attrGetTag, attrGetNext;
    private volatile Field stateUidField, statePkgField, stateTagField, stateNextField;

    StepPermissionHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        if (!stepGrantEnabled()) return;
        if (!INSTALLED.compareAndSet(false, true)) return;
        int hooked = 0;
        hooked += hookContentProviderHelper();
        hooked += hookPermissionManager();
        hooked += hookAppOps();
        if (hooked > 0) {
            scheduleUidResolution(null, true);
            hooks.info("system_server: lock screen step provider access ready (" + hooked + ")");
        } else {
            INSTALLED.set(false);
            hooks.error("system_server: lock screen step provider hooks unavailable", null);
        }
    }

    private int hookContentProviderHelper() {
        int count = 0;
        try {
            Class<?> helper = loader.loadClass("com.android.server.am.ContentProviderHelper");
            for (Method m : helper.getDeclaredMethods()) {
                if (!"checkContentProviderPermission".equals(m.getName())
                        || m.getReturnType() != String.class
                        || Modifier.isAbstract(m.getModifiers())) continue;
                Class<?>[] params = m.getParameterTypes();
                int cpiIdx = -1, uidIdx = -1, appNameIdx = -1;
                for (int i = 0; i < params.length; i++) {
                    if (cpiIdx < 0 && params[i] == ProviderInfo.class) cpiIdx = i;
                    else if (params[i] == int.class && uidIdx < 0 && i >= 2) uidIdx = i;
                    else if (params[i] == String.class) appNameIdx = i;
                }
                // Standard AOSP signature: (ProviderInfo cpi, int callingPid, int callingUid, int userId, boolean checkUser, String appName)
                if (cpiIdx != 0 || uidIdx < 0) continue;
                final int finalUidIdx = uidIdx;
                final int finalAppNameIdx = appNameIdx;
                hooks.install(m, chain -> {
                    try {
                        Object arg0 = chain.getArg(0);
                        if (arg0 instanceof ProviderInfo cpi && STEPS_AUTHORITY.equals(cpi.authority)
                                && stepGrantEnabled()) {
                            Object appName = finalAppNameIdx >= 0 ? chain.getArg(finalAppNameIdx) : null;
                            Object uidObj = chain.getArg(finalUidIdx);
                            if (uidObj instanceof Integer uid && isSystemUiUid(uid, chain.getThisObject())) return null;
                            // AMS internal ProcessRecord.processName fallback while PM UID warmup finishes on early boot.
                            if (systemUiAppId <= 0 && appName instanceof String s && isSystemUiName(s)) return null;
                        }
                    } catch (Throwable ignored) { }
                    return chain.proceed();
                });
                count++;
            }
        } catch (Throwable failure) {
            hooks.error("system_server: step ContentProviderHelper hook unavailable", failure);
        }
        return count;
    }

    private int hookPermissionManager() {
        int count = 0;
        for (String name : PERM_CLASSES) {
            try {
                Class<?> cls = loader.loadClass(name);
                for (Method m : cls.getDeclaredMethods()) {
                    String mn = m.getName();
                    if ((!"checkPermission".equals(mn) && !"checkUidPermission".equals(mn))
                            || m.getReturnType() != int.class
                            || Modifier.isAbstract(m.getModifiers())) continue;
                    Class<?>[] params = m.getParameterTypes();
                    if ("checkUidPermission".equals(mn) && params.length >= 2) {
                        int uidIdx = -1, permIdx = -1;
                        if (params[0] == int.class && params[1] == String.class) {
                            uidIdx = 0; permIdx = 1;
                        } else if (params[0] == String.class && params[1] == int.class) {
                            permIdx = 0; uidIdx = 1;
                        }
                        if (uidIdx < 0) continue;
                        final int uIdx = uidIdx, pIdx = permIdx;
                        hooks.install(m, chain -> {
                            if (!ACTIVITY_RECOGNITION.equals(chain.getArg(pIdx))) return chain.proceed();
                            try {
                                if (stepGrantEnabled()) {
                                    Object uidObj = chain.getArg(uIdx);
                                    if (uidObj instanceof Integer uid && isSystemUiUid(uid, chain.getThisObject())) {
                                        return PackageManager.PERMISSION_GRANTED;
                                    }
                                }
                            } catch (Throwable ignored) { }
                            return chain.proceed();
                        });
                        count++;
                    } else if ("checkPermission".equals(mn) && params.length >= 2
                            && params[0] == String.class && params[1] == String.class) {
                        hooks.install(m, chain -> {
                            try {
                                if (isTargetPermissionPair(chain.getArg(0), chain.getArg(1)) && stepGrantEnabled()) {
                                    return PackageManager.PERMISSION_GRANTED;
                                }
                            } catch (Throwable ignored) { }
                            return chain.proceed();
                        });
                        count++;
                    }
                }
            } catch (ClassNotFoundException ignored) {
            } catch (Throwable failure) {
                hooks.error("system_server: step PermissionManager hook failed on " + name, failure);
            }
        }
        return count;
    }

    /**
     * Android 15-17 PermissionChecker validates both PermissionManager and AppOps (OP_ACTIVITY_RECOGNITION=79)
     * when querying content://com.miui.providers.steps/item (via noteProxyOperation/noteOperation)
     * or registering TYPE_STEP_COUNTER (via startOperation/startProxyOperation).
     */
    private int hookAppOps() {
        int count = 0;
        try {
            initSyncNotedAndAttributionCache();
            Class<?> cls = loader.loadClass("com.android.server.appop.AppOpsService");
            for (Method m : cls.getDeclaredMethods()) {
                String mn = m.getName();
                if (Modifier.isAbstract(m.getModifiers()) || Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] params = m.getParameterTypes();
                if (("checkOperation".equals(mn) || "checkOperationRaw".equals(mn)
                        || "checkOperationImpl".equals(mn) || "checkOperationForDevice".equals(mn)
                        || "checkOperationRawForDevice".equals(mn))
                        && m.getReturnType() == int.class && params.length >= 3
                        && params[0] == int.class && params[1] == int.class && params[2] == String.class) {
                    hooks.install(m, chain -> {
                        if (!isActivityRecognitionOp(chain.getArg(0))) return chain.proceed();
                        int uid = chain.getArg(1) instanceof Integer u ? u : -1;
                        Object pkgArg = chain.getArg(2);
                        try {
                            Object res = chain.proceed();
                            try {
                                if (stepGrantEnabled()
                                        && matchesVerifiedTarget(pkgArg, uid, chain.getThisObject())) {
                                    return android.app.AppOpsManager.MODE_ALLOWED;
                                }
                            } catch (Throwable ignored) { }
                            return res;
                        } catch (SecurityException se) {
                            if (stepGrantEnabled()
                                    && matchesVerifiedTarget(pkgArg, uid, chain.getThisObject())) {
                                return android.app.AppOpsManager.MODE_ALLOWED;
                            }
                            throw se;
                        }
                    });
                    count++;
                } else if (("noteOperation".equals(mn) || "noteOperationForDevice".equals(mn))
                        && "android.app.SyncNotedAppOp".equals(m.getReturnType().getName())
                        && params.length >= 3
                        && params[0] == int.class && params[1] == int.class && params[2] == String.class) {
                    final boolean hasTag = params.length > 3 && params[3] == String.class;
                    hooks.install(m, chain -> {
                        if (!isActivityRecognitionOp(chain.getArg(0))) return chain.proceed();
                        int uid = chain.getArg(1) instanceof Integer u ? u : -1;
                        Object pkgArg = chain.getArg(2);
                        try {
                            Object res = chain.proceed();
                            try {
                                if (stepGrantEnabled()
                                        && matchesVerifiedTarget(pkgArg, uid, chain.getThisObject())) {
                                    String tag = hasTag && chain.getArg(3) instanceof String t ? t : null;
                                    String pkg = pkgArg instanceof String p ? p : SYSTEM_UI;
                                    Object allowed = newAllowedSyncNotedAppOp(tag, pkg);
                                    if (allowed != null) return allowed;
                                }
                            } catch (Throwable ignored) { }
                            return res;
                        } catch (SecurityException se) {
                            if (stepGrantEnabled()
                                    && matchesVerifiedTarget(pkgArg, uid, chain.getThisObject())) {
                                String tag = hasTag && chain.getArg(3) instanceof String t ? t : null;
                                String pkg = pkgArg instanceof String p ? p : SYSTEM_UI;
                                Object allowed = newAllowedSyncNotedAppOp(tag, pkg);
                                if (allowed != null) return allowed;
                            }
                            throw se;
                        }
                    });
                    count++;
                } else if (("startOperation".equals(mn) || "startOperationForDevice".equals(mn))
                        && "android.app.SyncNotedAppOp".equals(m.getReturnType().getName())
                        && params.length >= 4
                        && params[1] == int.class && params[2] == int.class && params[3] == String.class) {
                    final boolean hasTag = params.length > 4 && params[4] == String.class;
                    hooks.install(m, chain -> {
                        if (!isActivityRecognitionOp(chain.getArg(1))) return chain.proceed();
                        int uid = chain.getArg(2) instanceof Integer u ? u : -1;
                        Object pkgArg = chain.getArg(3);
                        try {
                            Object res = chain.proceed();
                            try {
                                if (stepGrantEnabled()
                                        && matchesVerifiedTarget(pkgArg, uid, chain.getThisObject())) {
                                    String tag = hasTag && chain.getArg(4) instanceof String t ? t : null;
                                    String pkg = pkgArg instanceof String p ? p : SYSTEM_UI;
                                    Object allowed = newAllowedSyncNotedAppOp(tag, pkg);
                                    if (allowed != null) return allowed;
                                }
                            } catch (Throwable ignored) { }
                            return res;
                        } catch (SecurityException se) {
                            if (stepGrantEnabled()
                                    && matchesVerifiedTarget(pkgArg, uid, chain.getThisObject())) {
                                String tag = hasTag && chain.getArg(4) instanceof String t ? t : null;
                                String pkg = pkgArg instanceof String p ? p : SYSTEM_UI;
                                Object allowed = newAllowedSyncNotedAppOp(tag, pkg);
                                if (allowed != null) return allowed;
                            }
                            throw se;
                        }
                    });
                    count++;
                } else if (("noteProxyOperation".equals(mn) || "noteProxyOperationWithState".equals(mn)
                        || "startProxyOperation".equals(mn) || "startProxyOperationWithState".equals(mn))
                        && "android.app.SyncNotedAppOp".equals(m.getReturnType().getName())) {
                    int opIdx = -1, attrIdx = -1;
                    for (int i = 0; i < Math.min(params.length, 4); i++) {
                        if (opIdx < 0 && params[i] == int.class) opIdx = i;
                        else if (attrIdx < 0 && ("android.content.AttributionSource".equals(params[i].getName())
                                || "android.content.AttributionSourceState".equals(params[i].getName()))) {
                            attrIdx = i;
                        }
                    }
                    if (opIdx < 0 || attrIdx < 0) continue;
                    final int fOpIdx = opIdx;
                    final int fAttrIdx = attrIdx;
                    hooks.install(m, chain -> {
                        if (!isActivityRecognitionOp(chain.getArg(fOpIdx))) return chain.proceed();
                        Object attrArg = chain.getArg(fAttrIdx);
                        try {
                            Object res = chain.proceed();
                            try {
                                if (stepGrantEnabled()) {
                                    String[] matched = matchAttributionChain(attrArg, chain.getThisObject());
                                    if (matched != null) {
                                        Object allowed = newAllowedSyncNotedAppOp(matched[1], matched[0]);
                                        if (allowed != null) return allowed;
                                    }
                                }
                            } catch (Throwable ignored) { }
                            return res;
                        } catch (SecurityException se) {
                            if (stepGrantEnabled()) {
                                String[] matched = matchAttributionChain(attrArg, chain.getThisObject());
                                if (matched != null) {
                                    Object allowed = newAllowedSyncNotedAppOp(matched[1], matched[0]);
                                    if (allowed != null) return allowed;
                                }
                            }
                            throw se;
                        }
                    });
                    count++;
                }
            }
        } catch (ClassNotFoundException ignored) {
        } catch (Throwable failure) {
            hooks.error("system_server: step AppOps hook unavailable", failure);
        }
        return count;
    }

    private void initSyncNotedAndAttributionCache() {
        try {
            Class<?> syncCls = loader.loadClass("android.app.SyncNotedAppOp");
            Constructor<?> c = syncCls.getDeclaredConstructor(int.class, int.class, String.class, String.class);
            c.setAccessible(true);
            syncNotedAppOpCtor = c;
        } catch (Throwable ignored) { }
        try {
            Class<?> attrCls = loader.loadClass("android.content.AttributionSource");
            attrGetUid = attrCls.getMethod("getUid");
            attrGetPkg = attrCls.getMethod("getPackageName");
            attrGetTag = attrCls.getMethod("getAttributionTag");
            attrGetNext = attrCls.getMethod("getNext");
        } catch (Throwable ignored) { }
        try {
            Class<?> stateCls = loader.loadClass("android.content.AttributionSourceState");
            stateUidField = stateCls.getField("uid");
            statePkgField = stateCls.getField("packageName");
            stateTagField = stateCls.getField("attributionTag");
            stateNextField = stateCls.getField("next");
        } catch (Throwable ignored) { }
    }

    private Object newAllowedSyncNotedAppOp(String tag, String pkg) {
        Constructor<?> ctor = syncNotedAppOpCtor;
        if (ctor == null) return null;
        try {
            return ctor.newInstance(android.app.AppOpsManager.MODE_ALLOWED,
                    OP_ACTIVITY_RECOGNITION, tag, pkg != null ? pkg : SYSTEM_UI);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Pure predicate: requires a PM-verified SystemUI/MiuiAod cached UID (never trusts an unverified
     * package name string alone) and ensures any supplied package name also matches SystemUI/MiuiAod.
     */
    boolean matchesVerifiedUidAndPkg(Object pkgObj, int uid) {
        if (!matchesCachedUid(uid)) return false;
        return pkgObj == null || (pkgObj instanceof String s && isSystemUiName(s));
    }

    private boolean matchesVerifiedTarget(Object pkgObj, int uid, Object owner) {
        if (uid <= 0 || !isSystemUiUid(uid, owner)) return false;
        return pkgObj == null || (pkgObj instanceof String s && isSystemUiName(s));
    }

    /** Returns {packageName, attributionTag} if any link in an AttributionSource/State chain has a PM-verified SystemUI/MiuiAod UID. */
    private String[] matchAttributionChain(Object attr, Object owner) {
        if (attr == null) return null;
        String clsName = attr.getClass().getName();
        if ("android.content.AttributionSource".equals(clsName)) {
            Method mUid = attrGetUid, mPkg = attrGetPkg, mTag = attrGetTag, mNext = attrGetNext;
            if (mUid == null || mPkg == null) return null;
            Object cur = attr;
            for (int depth = 0; cur != null && depth < 6; depth++) {
                try {
                    Object pkgObj = mPkg.invoke(cur);
                    Object uidObj = mUid.invoke(cur);
                    int uid = uidObj instanceof Integer u ? u : -1;
                    if (matchesVerifiedTarget(pkgObj, uid, owner)) {
                        String pkg = pkgObj instanceof String p ? p : SYSTEM_UI;
                        String tag = mTag != null && mTag.invoke(cur) instanceof String t ? t : null;
                        return new String[]{pkg, tag};
                    }
                    cur = mNext != null ? mNext.invoke(cur) : null;
                } catch (Throwable ignored) {
                    return null;
                }
            }
        } else if ("android.content.AttributionSourceState".equals(clsName)) {
            Field fUid = stateUidField, fPkg = statePkgField, fTag = stateTagField, fNext = stateNextField;
            if (fUid == null || fPkg == null) return null;
            Object cur = attr;
            for (int depth = 0; cur != null && depth < 6; depth++) {
                try {
                    Object pkgObj = fPkg.get(cur);
                    int uid = fUid.getInt(cur);
                    if (matchesVerifiedTarget(pkgObj, uid, owner)) {
                        String pkg = pkgObj instanceof String p ? p : SYSTEM_UI;
                        String tag = fTag != null && fTag.get(cur) instanceof String t ? t : null;
                        return new String[]{pkg, tag};
                    }
                    Object nextArr = fNext != null ? fNext.get(cur) : null;
                    if (nextArr instanceof Object[] arr && arr.length > 0) cur = arr[0];
                    else cur = null;
                } catch (Throwable ignored) {
                    return null;
                }
            }
        }
        return null;
    }

    /** Registers PM-verified SystemUI/MiuiAod appIds (also used by unit tests; never called from untrusted AppOps args). */
    void learnUidFromPackage(String pkg, int uid) {
        if (pkg == null || uid <= 0) return;
        int appId = uid % 100_000;
        if (appId <= 0) return;
        if (SYSTEM_UI.equals(pkg) || pkg.startsWith(SYSTEM_UI + ":")) {
            if (systemUiAppId <= 0) systemUiAppId = appId;
        } else if (MIUI_AOD.equals(pkg) || pkg.startsWith(MIUI_AOD + ":")) {
            if (aodAppId <= 0) aodAppId = appId;
        }
    }

    boolean matchesCachedUid(int uid) {
        if (uid <= 0) return false;
        int appId = uid % 100_000;
        int cachedSysUi = systemUiAppId;
        int cachedAod = aodAppId;
        return (cachedSysUi > 0 && appId == cachedSysUi) || (cachedAod > 0 && appId == cachedAod);
    }

    private boolean isSystemUiUid(int uid, Object owner) {
        if (uid <= 0) return false;
        if (matchesCachedUid(uid)) return true;
        if (systemUiAppId > 0 && (aodAppId > 0 || aodConfirmedAbsent)) return false;
        scheduleUidResolution(owner, false);
        return false;
    }

    /**
     * Resolves SystemUI/MiuiAod appIds strictly off-thread via PackageManager.getPackageUid() so
     * PM is never invoked while AppOpsService, PermissionService, or ActivityManagerService holds locks.
     * Stops spawning threads once SystemUI is resolved and MiuiAod is either resolved or confirmed absent.
     */
    private void scheduleUidResolution(Object owner, boolean bootWarmup) {
        if (systemUiAppId > 0 && (aodAppId > 0 || aodConfirmedAbsent)) return;
        long now = SystemClock.elapsedRealtime();
        long prev = lastUidResolveAtMs.get();
        if (!bootWarmup && prev > 0 && now - prev < UID_RETRY_BACKOFF_MS) return;
        if (!resolvingUids.compareAndSet(false, true)) return;
        lastUidResolveAtMs.set(now);
        final Object ownerRef = owner;
        Thread t = new Thread(() -> {
            try {
                int attempts = bootWarmup ? BOOT_WARMUP_MAX_ATTEMPTS : 1;
                for (int i = 0; i < attempts; i++) {
                    Context ctx = resolveContext(ownerRef);
                    PackageManager pm = ctx != null ? ctx.getPackageManager() : null;
                    if (pm != null) {
                        if (systemUiAppId <= 0) {
                            try {
                                int resolved = pm.getPackageUid(SYSTEM_UI, 0) % 100_000;
                                if (resolved > 0) systemUiAppId = resolved;
                            } catch (Throwable ignored) { }
                        }
                        if (aodAppId <= 0 && !aodConfirmedAbsent) {
                            try {
                                int resolved = pm.getPackageUid(MIUI_AOD, 0) % 100_000;
                                if (resolved > 0) aodAppId = resolved;
                            } catch (PackageManager.NameNotFoundException notInstalled) {
                                if (systemUiAppId > 0) {
                                    int count = aodMissingAttempts + 1;
                                    aodMissingAttempts = count;
                                    if (shouldGiveUpAodResolve(systemUiAppId, aodAppId, count)) {
                                        aodConfirmedAbsent = true;
                                    }
                                }
                            } catch (Throwable ignored) { }
                        }
                    }
                    if (systemUiAppId > 0 && (aodAppId > 0 || aodConfirmedAbsent)) break;
                    if (i + 1 < attempts) {
                        try { Thread.sleep(BOOT_WARMUP_SLEEP_MS); } catch (InterruptedException ie) { break; }
                    }
                }
                if (systemUiAppId <= 0 && aodAppId <= 0) {
                    lastUidResolveAtMs.set(0L);
                }
            } catch (Throwable ignored) {
                lastUidResolveAtMs.set(0L);
            } finally {
                resolvingUids.set(false);
            }
        }, "XSecurity-StepUid");
        t.setDaemon(true);
        t.start();
    }

    private Context resolveContext(Object owner) {
        Context ctx = cachedContext;
        if (ctx != null) return ctx;
        if (owner != null) {
            for (Class<?> c = owner.getClass(); c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Context.class.isAssignableFrom(f.getType())) {
                        try {
                            f.setAccessible(true);
                            Object v = f.get(owner);
                            if (v instanceof Context found) {
                                cachedContext = found;
                                return found;
                            }
                        } catch (Throwable ignored) { }
                    }
                }
            }
        }
        try {
            Object at = Class.forName("android.app.ActivityThread").getMethod("currentActivityThread").invoke(null);
            if (at != null) {
                Object sc = at.getClass().getMethod("getSystemContext").invoke(at);
                if (sc instanceof Context found) {
                    cachedContext = found;
                    return found;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }
}

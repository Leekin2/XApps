package io.github.leekin2.xsecurity;

import android.content.Context;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * The Guard Provider (com.miui.guardprovider) uploads the installed app list and remote APK
 * collection packages to Xiaomi's servers. This turns those upload paths into safe no-ops.
 *
 * Ported from HyperCeiler (AGPL-3.0) rule guardprovider/DisableUploadAppListNew, rewritten against
 * this module's hook API across HyperOS 4's MiEngineNG automatic-update path, HyperOS 4.1's
 * separated HTTP/manager classes, and EEA/Global ReportStore. See NOTICE.
 */
final class GuardHooks {
    static final String UPLOAD_HTTP_ANCHOR = "https://flash.sec.miui.com/detect/app";
    static final String UPLOAD_MGR_TAG = "AntiDefraudAppManager";
    static final String UPLOAD_MGR_ERR = "getAllUnSystemAppsStatus error, ";
    static final String MI_ENGINE_NG = "com.miui.guardprovider.engine.mi.MiEngineNG";
    static final String UPDATE_ALL_DETECT_APPS_ERR = "updateAllDetectApps error";
    static final String REPORT_STORE_TAG = "ReportStore";
    static final String REPORT_STORE_PERSIST_ERR = "Failed to persist report";
    static final String REPORT_STORE_UPLOAD_ERR = ": unexpected upload error, drop";
    static final String ROOT_MANAGER_ANCHOR = "root manager found: ";
    static final String ROOT_LEGACY_ANCHOR = "/system/bin/";
    private static final String COLLECT_PACKAGES_ACTION = "com.miui.guardprovider.action.impl.CollectPackagesAction";

    private final Hooks hooks;
    private final ClassLoader loader;

    GuardHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install(String apkPath, String dataDir) {
        boolean blockUpload = Features.enabled(Features.APPLIST_UPLOAD_OFF);
        boolean blockRootCheck = Features.enabled(Features.ROOT_CHECK_OFF);
        if (!blockUpload && !blockRootCheck) return;
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            if (blockUpload) {
                installAppListUploadOff(targets);
            }
            if (blockRootCheck) {
                installRootCheckOff(targets);
            }
        } catch (Throwable failure) {
            hooks.error("guard provider hooks unavailable; stock behaviour kept", failure);
        }
    }

    private void installAppListUploadOff(DexTargets targets) {
        try {
            Set<Method> uploadMethods = new LinkedHashSet<>();
            // Primary (CN): HTTP upload method using the detect/app endpoint (e.g. on1.d in 3.1.11).
            try {
                uploadMethods.addAll(targets.usingStrings("guard_upload_http_v2", "java.lang.String", UPLOAD_HTTP_ANCHOR));
            } catch (Throwable ignored) { }
            // Complementary (CN): AntiDefraudAppManager app-list collection helper.
            try {
                uploadMethods.addAll(targets.usingStrings("guard_upload_mgr_v2", "java.lang.String", UPLOAD_MGR_TAG, UPLOAD_MGR_ERR));
            } catch (Throwable ignored) { }
            int uploadBlocked = 0;
            for (Method method : uploadMethods) {
                if (method == null) continue;
                try {
                    Object value = defaultValue(method.getReturnType());
                    hooks.constant(method, value);
                    uploadBlocked++;
                } catch (Throwable ignored) { }
            }
            // HyperOS 4 CN: MiEngineNG automatic app-list update scoped via ThreadLocal so user-initiated scans still work.
            int autoUpdateBlocked = blockAutoUpdateUpload(targets);
            // Fallback (EEA/Global): GuardProvider Global uses ReportStore for persist + coroutine upload.
            int reportBlocked = (uploadBlocked == 0 && autoUpdateBlocked == 0) ? blockGlobalReportStore(targets) : 0;
            int collectBlocked = blockCollectPackagesAction();
            if (uploadBlocked == 0 && autoUpdateBlocked == 0 && reportBlocked == 0 && collectBlocked == 0) {
                hooks.info("app list upload target absent on this build; stock behaviour kept");
                return;
            }
            hooks.info("app list upload off ready (upload=" + uploadBlocked
                    + ", autoUpdate=" + autoUpdateBlocked
                    + ", report=" + reportBlocked + ", collect=" + collectBlocked + ")");
        } catch (Throwable failure) {
            hooks.error("app list upload hook unavailable; stock behaviour kept", failure);
        }
    }

    private void installRootCheckOff(DexTargets targets) {
        try {
            List<Method> managerMatches = List.of();
            try {
                managerMatches = targets.usingStrings("guard_root_manager_v1", "boolean", ROOT_MANAGER_ANCHOR);
            } catch (Throwable ignored) { }
            List<Method> legacyMatches = List.of();
            if (selectUniqueMethod(managerMatches) == null) {
                try {
                    legacyMatches = targets.usingStrings("guard_root_legacy_v1", "boolean", ROOT_LEGACY_ANCHOR);
                } catch (Throwable ignored) { }
            }
            List<Method> selected = selectGuardRootCheckMethods(managerMatches, legacyMatches);
            if (selected.isEmpty()) {
                hooks.info("guard root check targets absent on this build; stock behaviour kept");
                return;
            }
            int hooked = 0;
            for (Method method : selected) {
                try {
                    hooks.constant(method, false);
                    hooked++;
                } catch (Throwable ignored) { }
            }
            if (hooked == 0) {
                hooks.info("guard root check targets could not be hooked; stock behaviour kept");
            } else {
                hooks.info("guard root check off ready (hooks=" + hooked + ")");
            }
        } catch (Throwable failure) {
            hooks.info("guard root check off skipped: " + failure.getMessage());
        }
    }

    static List<Method> selectGuardRootCheckMethods(List<Method> managerMatches, List<Method> legacyMatches) {
        Method uniqueManager = selectUniqueMethod(managerMatches);
        if (uniqueManager != null) return List.of(uniqueManager);
        if (legacyMatches == null || legacyMatches.isEmpty()) return List.of();
        List<Method> result = new java.util.ArrayList<>();
        for (Method method : legacyMatches) {
            if (method != null) result.add(method);
        }
        return result;
    }

    static MethodMatcher os4UpdateAppListMatcher() {
        return MethodMatcher.create()
                .usingStrings(List.of(UPLOAD_MGR_TAG, UPDATE_ALL_DETECT_APPS_ERR))
                .addCaller(MethodMatcher.create().declaredClass(MI_ENGINE_NG))
                .paramTypes("android.content.Context")
                .returnType("void");
    }

    static MethodMatcher os4AutoUpdateMatcher(Method updateMethod) {
        return MethodMatcher.create()
                .declaredClass(MI_ENGINE_NG)
                .addInvoke(MethodMatcher.create()
                        .declaredClass(updateMethod.getDeclaringClass().getName())
                        .name(updateMethod.getName())
                        .paramTypes("android.content.Context")
                        .returnType("void"))
                .paramCount(1)
                .returnType("void");
    }

    static Method selectUniqueMethod(List<Method> methods) {
        return methods != null && methods.size() == 1 ? methods.get(0) : null;
    }

    /** Thread-local scope guarding HyperOS 4's shared update method during MiEngineNG auto-updates. */
    static final class AutoUpdateScope {
        private final ThreadLocal<Boolean> active = new ThreadLocal<>();

        boolean enter() {
            if (Boolean.TRUE.equals(active.get())) return false;
            active.set(Boolean.TRUE);
            return true;
        }

        void exit() {
            active.remove();
        }

        boolean shouldSuppress(boolean featureEnabled) {
            return featureEnabled && Boolean.TRUE.equals(active.get());
        }
    }

    private int blockAutoUpdateUpload(DexTargets targets) {
        try {
            Method updateMethod = selectUniqueMethod(targets.matching(
                    "guard_upload_os4_update_v1", GuardHooks::os4UpdateAppListMatcher));
            if (updateMethod == null) {
                hooks.info("MiEngineNG automatic app-list upload absent on this build; skipped");
                return 0;
            }
            Method autoUpdateMethod = selectUniqueMethod(targets.matching(
                    "guard_upload_os4_auto_v1", () -> os4AutoUpdateMatcher(updateMethod)));
            if (autoUpdateMethod == null) {
                hooks.info("MiEngineNG automatic update trigger absent on this build; skipped");
                return 0;
            }
            AutoUpdateScope scope = new AutoUpdateScope();
            hooks.install(updateMethod, chain ->
                    scope.shouldSuppress(Features.enabled(Features.APPLIST_UPLOAD_OFF)) ? null : chain.proceed());
            hooks.install(autoUpdateMethod, chain -> {
                if (!Features.enabled(Features.APPLIST_UPLOAD_OFF) || !scope.enter()) {
                    return chain.proceed();
                }
                try {
                    return chain.proceed();
                } finally {
                    scope.exit();
                }
            });
            return 1;
        } catch (Throwable failure) {
            hooks.info("MiEngineNG automatic app-list upload skipped: " + failure.getMessage());
            return 0;
        }
    }

    /**
     * Blocks EEA/Global GuardProvider's ReportStore persistence and upload pipeline without
     * hardcoded R8 names. For the suspend upload method, resolves the declaring class's nested
     * Result enum constant named {@code Success} so callers' Kotlin {@code when} branches stay valid.
     */
    private int blockGlobalReportStore(DexTargets targets) {
        int blocked = 0;
        try {
            List<Method> persistMethods = targets.matching("guard_report_persist_v1", () -> MethodMatcher.create()
                    .returnType("void")
                    .paramCount(1)
                    .usingStrings(List.of(REPORT_STORE_TAG, REPORT_STORE_PERSIST_ERR)));
            for (Method m : persistMethods) {
                hooks.constant(m, null);
                blocked++;
            }
        } catch (Throwable ignored) { }
        try {
            List<Method> uploadMethods = targets.matching("guard_report_upload_v1", () -> MethodMatcher.create()
                    .returnType("java.lang.Object")
                    .paramCount(2)
                    .usingStrings(List.of(REPORT_STORE_TAG, REPORT_STORE_UPLOAD_ERR)));
            for (Method m : uploadMethods) {
                Object successEnum = resolveReportStoreSuccessEnum(m.getDeclaringClass());
                if (successEnum != null) {
                    hooks.constant(m, successEnum);
                    blocked++;
                }
            }
        } catch (Throwable ignored) { }
        return blocked;
    }

    /**
     * Finds the nested enum constant named {@code Success} inside a ReportStore class so the
     * hooked suspend upload method returns a type-safe result without hardcoded R8 inner names.
     */
    static Object resolveReportStoreSuccessEnum(Class<?> reportStoreClass) {
        if (reportStoreClass == null) return null;
        Object found = null;
        for (Class<?> nested : reportStoreClass.getDeclaredClasses()) {
            if (!nested.isEnum()) continue;
            Object[] constants = nested.getEnumConstants();
            if (constants == null) continue;
            for (Object constant : constants) {
                if (constant instanceof Enum<?> e && "Success".equals(e.name())) {
                    if (found != null) return null; // Ambiguous
                    found = constant;
                }
            }
        }
        return found;
    }

    /** Blocks remote APK upload action (CollectPackagesAction -> virus-collect.sec.miui.com/apk/upload) if present. */
    private int blockCollectPackagesAction() {
        int count = 0;
        try {
            Class<?> actionCls = Class.forName(COLLECT_PACKAGES_ACTION, false, loader);
            Method exec = resolveCollectActionMethod(actionCls);
            if (exec != null) {
                Method errorFactory = findActionErrorFactory(exec.getReturnType());
                hooks.install(exec, chain -> {
                    if (errorFactory != null) {
                        try {
                            return errorFactory.invoke(null, "blocked");
                        } catch (Throwable ignored) { }
                    }
                    return defaultValue(exec.getReturnType());
                });
                count++;
            }
        } catch (Throwable ignored) { }
        return count;
    }

    /** Finds CollectPackagesAction's (Context, non-primitive) -> ActionResult method without hardcoded R8 names. */
    static Method resolveCollectActionMethod(Class<?> actionCls) {
        if (actionCls == null) return null;
        Method match = null;
        for (Method m : actionCls.getDeclaredMethods()) {
            if (Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) continue;
            Class<?>[] p = m.getParameterTypes();
            Class<?> ret = m.getReturnType();
            if (p.length == 2 && p[0] == Context.class && !p[1].isPrimitive()
                    && ret != void.class && !ret.isPrimitive() && ret != String.class) {
                if (match != null) return null;
                match = m;
            }
        }
        return match;
    }

    /** Finds the static (String) -> Result factory on ActionResult so blocking returns a valid non-null result. */
    static Method findActionErrorFactory(Class<?> resultCls) {
        if (resultCls == null || resultCls.isPrimitive() || resultCls == void.class) return null;
        Method match = null;
        for (Method m : resultCls.getDeclaredMethods()) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            Class<?>[] p = m.getParameterTypes();
            if (p.length == 1 && p[0] == String.class && m.getReturnType() == resultCls) {
                if (match != null) return null;
                m.setAccessible(true);
                match = m;
            }
        }
        return match;
    }

    static Object defaultValue(Class<?> type) {
        if (type == boolean.class) return Boolean.FALSE;
        if (type == int.class) return 0;
        if (type == long.class) return 0L;
        if (type == float.class) return 0f;
        if (type == double.class) return 0d;
        if (type == short.class) return (short) 0;
        if (type == byte.class) return (byte) 0;
        if (type == char.class) return '\0';
        return null;
    }
}

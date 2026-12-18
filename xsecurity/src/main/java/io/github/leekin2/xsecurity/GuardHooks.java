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
 * this module's hook API and split across HyperOS 4.1's separated HTTP/manager classes. See NOTICE.
 */
final class GuardHooks {
    static final String UPLOAD_HTTP_ANCHOR = "https://flash.sec.miui.com/detect/app";
    static final String UPLOAD_MGR_TAG = "AntiDefraudAppManager";
    static final String UPLOAD_MGR_ERR = "getAllUnSystemAppsStatus error, ";
    static final String REPORT_STORE_TAG = "ReportStore";
    static final String REPORT_STORE_PERSIST_ERR = "Failed to persist report";
    static final String REPORT_STORE_UPLOAD_ERR = ": unexpected upload error, drop";
    private static final String COLLECT_PACKAGES_ACTION = "com.miui.guardprovider.action.impl.CollectPackagesAction";

    private final Hooks hooks;
    private final ClassLoader loader;

    GuardHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install(String apkPath, String dataDir) {
        if (!Features.enabled(Features.APPLIST_UPLOAD_OFF)) return;
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            Set<Method> uploadMethods = new LinkedHashSet<>();
            // Primary (CN): HTTP upload method using the detect/app endpoint (e.g. on1.d in 3.1.11).
            uploadMethods.addAll(targets.usingStrings("guard_upload_http_v2", "java.lang.String", UPLOAD_HTTP_ANCHOR));
            // Complementary (CN): AntiDefraudAppManager app-list collection helper.
            uploadMethods.addAll(targets.usingStrings("guard_upload_mgr_v2", "java.lang.String", UPLOAD_MGR_TAG, UPLOAD_MGR_ERR));
            for (Method method : uploadMethods) {
                Object value = defaultValue(method.getReturnType());
                hooks.constant(method, value);
            }
            // Fallback (EEA/Global): GuardProvider Global uses ReportStore for persist + coroutine upload.
            int reportBlocked = uploadMethods.isEmpty() ? blockGlobalReportStore(targets) : 0;
            int collectBlocked = blockCollectPackagesAction();
            if (uploadMethods.isEmpty() && reportBlocked == 0 && collectBlocked == 0) {
                hooks.info("app list upload target absent on this build; stock behaviour kept");
                return;
            }
            hooks.info("app list upload off ready (upload=" + uploadMethods.size()
                    + ", report=" + reportBlocked + ", collect=" + collectBlocked + ")");
        } catch (Throwable failure) {
            hooks.error("app list upload hook unavailable; stock behaviour kept", failure);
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

package io.github.leekin2.xsecurity;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;

import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Hooks in the Theme Manager (com.android.thememanager). Lets themes that did not come from
 * Xiaomi's own store be applied, by answering the theme-rights check with "allowed" — the same
 * change HyperCeiler's "Allow to use third-party themes" makes.
 */
final class ThemeHooks {
    static final String DRM_RESULT_CLASS = "miui.drm.DrmManager$DrmResult";
    static final String GLOBAL_ANCHOR_TAG = "DrmService";
    static final String GLOBAL_ANCHOR_LOG = "check rights file: ";
    static final String MAML_DRM_UTIL_CLASS = "com.miui.maml.widget.edit.MamlDrmUtilKt";

    private final Hooks hooks;
    private final ClassLoader loader;
    private final String apkPath;
    private final String dataDir;

    ThemeHooks(Hooks hooks, ClassLoader loader, String apkPath, String dataDir) {
        this.hooks = hooks;
        this.loader = loader;
        this.apkPath = apkPath;
        this.dataDir = dataDir;
    }

    void install() {
        if (!Features.enabled(Features.THEME_THIRD_PARTY)) return;
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            int hooked = allowThirdParty(targets);
            hooks.info("theme: third-party themes ready (" + hooked + " hooks)");
        } catch (Throwable failure) {
            hooks.error("third-party themes", failure);
        }
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    private int allowThirdParty(DexTargets targets) throws Throwable {
        // Primary (CN): the rights check logs "check rights isLegal: " and reads /system.
        List<Method> methods = targets.matching("theme_rights", () -> MethodMatcher.create()
                .usingStrings(List.of("theme", "ThemeManagerTag", "/system", "check rights isLegal: ")));
        // Fallback (EEA/Global): DrmService inlines the check and logs "check rights file: " returning DrmResult.
        if (methods.isEmpty()) {
            methods = targets.matching("theme_rights_global_v1", () -> MethodMatcher.create()
                    .returnType(DRM_RESULT_CLASS)
                    .usingStrings(List.of(GLOBAL_ANCHOR_TAG, GLOBAL_ANCHOR_LOG)));
        }
        Class<?> drmResult = Class.forName(DRM_RESULT_CLASS, false, loader);
        Object success = Enum.valueOf((Class<Enum>) drmResult, "DRM_SUCCESS");
        int primaryHooked = 0;
        for (Method method : methods) {
            Class<?> ret = method.getReturnType();
            if (ret == boolean.class) {
                hooks.constant(method, true);
                hooks.deoptimize(method);
                primaryHooked++;
            } else if (ret == drmResult) {
                hooks.constant(method, success);
                hooks.deoptimize(method);
                primaryHooked++;
            }
        }
        int mamlHooked = hookMamlDrmOptional(drmResult, success);
        if (primaryHooked == 0) {
            throw new NoSuchMethodException("theme rights check not found (maml=" + mamlHooked + ")");
        }
        return primaryHooked + mamlHooked;
    }

    private int hookMamlDrmOptional(Class<?> drmResult, Object success) {
        int hooked = 0;
        try {
            Class<?> mamlUtil = Class.forName(MAML_DRM_UTIL_CLASS, false, loader);
            for (Method m : resolveMamlLegalMethods(mamlUtil, drmResult)) {
                if (m.getReturnType() == boolean.class) {
                    hooks.constant(m, true);
                    hooks.deoptimize(m);
                    hooked++;
                } else if (m.getReturnType() == drmResult) {
                    hooks.constant(m, success);
                    hooks.deoptimize(m);
                    hooked++;
                }
            }
        } catch (Throwable ignored) {
            // Optional MAML widget DRM helper; absent on some builds.
        }
        return hooked;
    }

    /** Resolves static isLegal(...) DRM helper methods on MamlDrmUtilKt without hardcoded signatures. */
    static List<Method> resolveMamlLegalMethods(Class<?> mamlUtil, Class<?> drmResultClass) {
        List<Method> result = new ArrayList<>();
        if (mamlUtil == null) return result;
        for (Method m : mamlUtil.getDeclaredMethods()) {
            if (!"isLegal".equals(m.getName())) continue;
            if (Modifier.isAbstract(m.getModifiers()) || m.isSynthetic() || m.isBridge()) continue;
            Class<?> ret = m.getReturnType();
            if (ret == boolean.class || (drmResultClass != null && ret == drmResultClass)) {
                result.add(m);
            }
        }
        return result;
    }
}

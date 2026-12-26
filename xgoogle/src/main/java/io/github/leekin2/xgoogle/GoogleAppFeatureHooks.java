package io.github.leekin2.xgoogle;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Supplies native system feature declarations queried by the Google App (from Coogle 1.4.0):
 * - GEMINI_POWER_MENU so Gemini can invoke the system power menu.
 * - CAMERA_INTEGRATION / IMAGE_INTEGRATION + OEM package properties for Xiaomi Camera & Gallery Lens.
 * - CONTEXTUAL_SEARCH_LIVE_TRANSLATE for scroll translation in Circle to Search (from Coogle 1.6.0).
 */
final class GoogleAppFeatureHooks {
    private static final String CAMERA_INTEGRATION = "com.google.lens.feature.CAMERA_INTEGRATION";
    private static final String IMAGE_INTEGRATION = "com.google.lens.feature.IMAGE_INTEGRATION";
    private static final String GEMINI_POWER_MENU = "com.google.android.feature.GEMINI_POWER_MENU";
    /** Also declared by the module's xgoogle-hyperos.xml; this covers a module that is not mounted. */
    private static final String LIVE_TRANSLATE = "com.google.android.feature.CONTEXTUAL_SEARCH_LIVE_TRANSLATE";
    private static final String CAMERA_PROPERTY = "ro.com.google.lens.oem_camera_package";
    private static final String IMAGE_PROPERTY = "ro.com.google.lens.oem_image_package";
    private static final String OPA_ELIGIBLE = "ro.opa.eligible_device";
    private static final String XIAOMI_CAMERA = "com.android.camera";
    private static final String XIAOMI_GALLERY = "com.miui.gallery";
    private static boolean done;

    static void install(HookInstaller hooks, ClassLoader loader) {
        synchronized (GoogleAppFeatureHooks.class) {
            if (done) return;
            done = true;
        }
        int mark = hooks.mark();
        try {
            Class<?> pm = HookInstaller.target(loader, "android.app.ApplicationPackageManager");
            boolean installed = false;
            for (Method method : pm.getDeclaredMethods()) {
                if (!"hasSystemFeature".equals(method.getName()) || Modifier.isAbstract(method.getModifiers())
                        || method.getReturnType() != boolean.class
                        || method.getParameterCount() < 1 || method.getParameterCount() > 2
                        || method.getParameterTypes()[0] != String.class) continue;
                boolean versioned = method.getParameterCount() == 2;
                if (versioned && method.getParameterTypes()[1] != int.class) continue;
                hooks.install(method, chain -> {
                    String name = (String) chain.getArg(0);
                    boolean enabled = name != null && switch (name) {
                        case CAMERA_INTEGRATION -> FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS);
                        case IMAGE_INTEGRATION -> FeatureConfig.enabled(FeaturePolicy.LENS);
                        case GEMINI_POWER_MENU -> FeatureConfig.enabled(FeaturePolicy.NAVIGATION)
                                || FeatureConfig.enabled(FeaturePolicy.POWER_KEY);
                        case LIVE_TRANSLATE -> FeatureConfig.enabled(FeaturePolicy.LIVE_TRANSLATE);
                        default -> false;
                    };
                    if (enabled) return true;
                    return chain.proceed();
                });
                installed = true;
            }
            if (!installed) throw new NoSuchMethodException("Google feature query missing");
            Class<?> sp = HookInstaller.target(loader, "android.os.SystemProperties");
            io.github.libxposed.api.XposedInterface.Hooker propHook = chain -> {
                Object name = chain.getArg(0);
                if (OPA_ELIGIBLE.equals(name) && isOpaFeatureEnabled()) return "true";
                if (IMAGE_PROPERTY.equals(name) && FeatureConfig.enabled(FeaturePolicy.LENS)) {
                    Object original = chain.proceed();
                    return append(original instanceof String s ? s : null, XIAOMI_GALLERY);
                }
                if (CAMERA_PROPERTY.equals(name) && FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS)) {
                    Object original = chain.proceed();
                    return append(original instanceof String s ? s : null, XIAOMI_CAMERA);
                }
                return chain.proceed();
            };
            Method property = sp.getDeclaredMethod("get", String.class, String.class);
            hooks.install(property, propHook);
            try {
                hooks.install(sp.getDeclaredMethod("get", String.class), propHook);
            } catch (NoSuchMethodException ignored) { }
            try {
                Method getBool = sp.getDeclaredMethod("getBoolean", String.class, boolean.class);
                hooks.install(getBool, chain -> OPA_ELIGIBLE.equals(chain.getArg(0)) && isOpaFeatureEnabled()
                        ? (Object) true : chain.proceed());
            } catch (NoSuchMethodException ignored) { }
            hooks.info("Google App feature declarations installed (Gemini power menu + Lens integration)");
        } catch (Throwable failure) {
            synchronized (GoogleAppFeatureHooks.class) { done = false; }
            hooks.unhookSince(mark);
            hooks.error("Google App feature declarations unavailable", failure);
        }
    }

    private static boolean isOpaFeatureEnabled() {
        return FeatureConfig.enabled(FeaturePolicy.NAVIGATION)
                || FeatureConfig.enabled(FeaturePolicy.POWER_KEY)
                || FeatureConfig.enabled(FeaturePolicy.HEY_GOOGLE)
                || FeatureConfig.enabled(FeaturePolicy.LENS);
    }

    private static String append(String value, String caller) {
        if (value == null || value.isEmpty()) return caller;
        for (String entry : value.split(",")) if (caller.equals(entry.trim())) return value;
        return value + "," + caller;
    }

    private GoogleAppFeatureHooks() { }
}

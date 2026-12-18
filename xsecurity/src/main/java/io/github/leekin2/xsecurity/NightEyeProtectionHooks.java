package io.github.leekin2.xsecurity;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Unlocks HyperOS 4.1's Night Eye Protection (soft screen-wake dimming,
 * {@code support_night_wakeup_mode} / {@code support_night_wakeup_mode_setting}) in
 * {@code system_server} ({@code NightWakeController} / {@code DisplayPowerControllerImpl}) and
 * {@code com.android.settings} ({@code SettingsFeatures.isSupportNightEyeProtection}).
 *
 * Strictly opt-in via {@link Features#NIGHT_EYE_PROTECTION} so stock display power behavior stays
 * untouched unless the user enables it.
 */
final class NightEyeProtectionHooks {
    static final String KEY_NIGHT_WAKEUP_MODE = "support_night_wakeup_mode";
    static final String KEY_NIGHT_WAKEUP_SETTING = "support_night_wakeup_mode_setting";
    private static final int FEATURE_TYPE_BOOLEAN = 1;

    static boolean isNightEyeFeatureKey(String key) {
        return KEY_NIGHT_WAKEUP_MODE.equals(key) || KEY_NIGHT_WAKEUP_SETTING.equals(key);
    }

    static void installSystemServer(Hooks hooks, ClassLoader loader) {
        if (!Features.enabled(Features.NIGHT_EYE_PROTECTION)) return;
        int patched = hookFeatureParser(hooks, loader);
        if (patched > 0) {
            hooks.info("Night Eye Protection system_server ready (hooks=" + patched + ")");
        }
    }

    static void installSettings(Hooks hooks, ClassLoader loader) {
        if (!Features.enabled(Features.NIGHT_EYE_PROTECTION)) return;
        int patched = hookFeatureParser(hooks, loader);
        try {
            Class<?> settingsFeatures = Class.forName(
                    "com.android.settings.utils.SettingsFeatures", false, loader);
            for (Method m : settingsFeatures.getDeclaredMethods()) {
                if ("isSupportNightEyeProtection".equals(m.getName())
                        && m.getReturnType() == boolean.class
                        && m.getParameterCount() == 0
                        && !Modifier.isAbstract(m.getModifiers())) {
                    hooks.constant(m, true);
                    hooks.deoptimize(m);
                    patched++;
                }
            }
        } catch (Throwable ignored) {
            // Optional on pre-HyperOS 4.1 Settings builds.
        }
        if (patched > 0) {
            hooks.info("Night Eye Protection Settings ready (hooks=" + patched + ")");
        }
    }

    private static int hookFeatureParser(Hooks hooks, ClassLoader loader) {
        int patched = 0;
        try {
            Class<?> fp = Class.forName("miui.util.FeatureParser", false, loader);
            for (Method m : fp.getDeclaredMethods()) {
                String name = m.getName();
                Class<?>[] p = m.getParameterTypes();
                if ("getBoolean".equals(name) && m.getReturnType() == boolean.class
                        && p.length >= 1 && p[0] == String.class) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        if (arg0 instanceof String key && isNightEyeFeatureKey(key)) {
                            return Boolean.TRUE;
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(m);
                    patched++;
                } else if ("hasFeature".equals(name) && m.getReturnType() == boolean.class
                        && p.length == 2 && p[0] == String.class && p[1] == int.class) {
                    hooks.install(m, chain -> {
                        Object arg0 = chain.getArg(0);
                        Object type = chain.getArg(1);
                        if (arg0 instanceof String key
                                && Integer.valueOf(FEATURE_TYPE_BOOLEAN).equals(type)
                                && isNightEyeFeatureKey(key)) {
                            return Boolean.TRUE;
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(m);
                    patched++;
                }
            }
        } catch (Throwable failure) {
            hooks.error("Night Eye Protection FeatureParser unavailable", failure);
        }
        return patched;
    }

    private NightEyeProtectionHooks() { }
}

package io.github.leekin2.xsecurity;

import android.os.VibrationEffect;
import java.lang.reflect.Method;

/**
 * One short buzz for notifications that use the system's default vibration. Runs in system_server.
 * Insistent notifications (calls, alarms) and apps with their own pattern are left as they are.
 */
final class NotificationVibrationHooks {
    private static final long BUZZ_MS = 70;
    private final Hooks hooks;
    private final ClassLoader loader;

    NotificationVibrationHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        if (!Features.allowVibrator(Features.currentApplication())) return;
        try {
            Class<?> helper = Class.forName("com.android.server.notification.VibratorHelper", false, loader);
            int hooked = 0;
            for (Method method : helper.getDeclaredMethods()) {
                String name = method.getName();
                if (!"createDefaultVibration".equals(name) && !"createFallbackVibration".equals(name)) continue;
                Class<?>[] p = method.getParameterTypes();
                if (p.length < 1 || p[0] != boolean.class) continue;
                if (!VibrationEffect.class.isAssignableFrom(method.getReturnType())) continue;
                if (java.lang.reflect.Modifier.isAbstract(method.getModifiers())) continue;
                hooks.install(method, chain -> Boolean.TRUE.equals(chain.getArg(0)) ? chain.proceed()
                        : VibrationEffect.createOneShot(BUZZ_MS, VibrationEffect.DEFAULT_AMPLITUDE));
                hooks.deoptimize(method);
                hooked++;
            }
            if (hooked == 0) throw new NoSuchMethodException("VibratorHelper default/fallback methods not found");
            hooks.info("Notification vibration: short buzz set (" + hooked + " hooks)");
        } catch (Throwable failure) {
            hooks.error("Notification vibration unavailable", failure);
        }
    }
}

package io.github.leekin2.xsecurity;

import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Removes the high volume warning and its limit. Runs in system_server: both places that give the
 * safe volume index answer a value no volume reaches, and Android 14-17 EEA CSD (Computed Sound
 * Dose / MEL) warning and RS1 auto-lower paths are disabled, so no warning or volume drop triggers.
 * Idea from HyperCeiler's VolumeDisableSafe (https://github.com/ReChronoRain/HyperCeiler), written anew.
 */
final class VolumeSafetyHooks {
    private static final int NEVER_REACHED = Integer.MAX_VALUE - 1;
    private static final String SOUND_DOSE_HELPER = "com.android.server.audio.SoundDoseHelper";
    private final Hooks hooks;
    private final ClassLoader loader;

    VolumeSafetyHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        hook(SOUND_DOSE_HELPER, "safeMediaVolumeIndex");
        hook("com.android.server.audio.SoundDoseHelperStubImpl", "updateSafeMediaVolumeIndex");
        hookCsd(SOUND_DOSE_HELPER);
    }

    /** Disables Android 14-17 EEA CSD (Computed Sound Dose) warnings and RS1 auto-volume lowering. */
    private void hookCsd(String className) {
        try {
            Class<?> cls = Class.forName(className, false, loader);
            Field enableCsdField = null;
            try {
                enableCsdField = cls.getDeclaredField("mEnableCsd");
                enableCsdField.setAccessible(true);
            } catch (NoSuchFieldException ignored) { }
            final Field csdField = enableCsdField;
            int hooked = 0;

            if (csdField != null) {
                for (Constructor<?> ctor : cls.getDeclaredConstructors()) {
                    hooks.install(ctor, chain -> {
                        Object res = chain.proceed();
                        disableCsdFlag(csdField, chain.getThisObject());
                        return res;
                    });
                    hooked++;
                }
            }

            for (Method m : cls.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) continue;
                String name = m.getName();
                Class<?> ret = m.getReturnType();
                if (("isCsdEnabled".equals(name) || "isCsdAsAFeatureEnabled".equals(name)
                        || "isCsdAsAFeatureAvailable".equals(name))
                        && ret == boolean.class && m.getParameterCount() == 0) {
                    hooks.constant(m, false);
                    hooks.deoptimize(m);
                    hooked++;
                } else if (("postDisplayCsdWarning".equals(name)
                        || "displayCsdWarning".equals(name)
                        || "postLowerVolumeToRs1".equals(name)
                        || "lowerVolumeToRs1".equals(name)
                        || "onMomentaryExposure".equals(name)
                        || "onNewCsdValue".equals(name))
                        && ret == void.class) {
                    hooks.constant(m, null);
                    hooks.deoptimize(m);
                    hooked++;
                } else if (csdField != null && ("initCsd".equals(name)
                        || "updateCsdEnabled".equals(name)
                        || "setCsdEnabled".equals(name)
                        || "onConfigureSafeMedia".equals(name))) {
                    hooks.install(m, chain -> {
                        Object res = chain.proceed();
                        disableCsdFlag(csdField, chain.getThisObject());
                        return res;
                    });
                    hooks.deoptimize(m);
                    hooked++;
                }
            }
            if (hooked > 0) {
                hooks.info("Volume safety: CSD warning & RS1 lower disabled (" + hooked + " hooks)");
            }
        } catch (Throwable failure) {
            hooks.error("Volume safety: CSD hooks unavailable", failure);
        }
    }

    private static void disableCsdFlag(Field csdField, Object instance) {
        if (csdField == null || instance == null) return;
        try {
            if (csdField.getType() == boolean.class) {
                csdField.setBoolean(instance, false);
            } else {
                Object val = csdField.get(instance);
                if (val instanceof AtomicBoolean ab) {
                    ab.set(false);
                }
            }
        } catch (Throwable ignored) { }
    }

    private void hook(String className, String methodName) {
        try {
            Class<?> cls = Class.forName(className, false, loader);
            Method method = cls.getDeclaredMethod(methodName, int.class);
            if (method.getReturnType() != int.class) {
                throw new NoSuchMethodException(methodName + " return type changed: " + method.getReturnType().getName());
            }
            hooks.constant(method, NEVER_REACHED);
            hooks.deoptimize(method);
            for (Method caller : cls.getDeclaredMethods()) {
                if (shouldDeoptimizeCaller(caller.getName())) {
                    hooks.deoptimize(caller);
                }
            }
            hooks.info("Volume safety: " + methodName + " answered");
        } catch (Throwable failure) {
            hooks.error("Volume safety: " + methodName + " unavailable", failure);
        }
    }

    static boolean shouldDeoptimizeCaller(String name) {
        return "checkSafeMediaVolume".equals(name)
                || "checkSafeMediaVolume_l".equals(name)
                || "enforceSafeMediaVolume".equals(name)
                || "onCheckMusicActive".equals(name)
                || "getSafeMediaVolumeIndex".equals(name)
                || "configureSafeMedia".equals(name)
                || "initSafeMediaVolumeIndex".equals(name);
    }
}

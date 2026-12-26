package io.github.leekin2.xsecurity;

import android.content.Context;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.provider.Settings;
import java.lang.reflect.Method;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Set;
import org.luckypray.dexkit.query.enums.OpCodeMatchType;
import org.luckypray.dexkit.query.matchers.ClassMatcher;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/** Device-list compatibility; retain the ROM's required sensors and its actual enabled state. */
final class CarSicknessHooks {
    static final String SETTINGS_FRAGMENT =
            "com.miui.carsickness.ui.CarSicknessReliefSettingsActivity$MotionSicknessReliefSettingsFragment";
    static final String SERVICE_CLASS = "com.miui.carsickness.service.CarSicknessService";
    static final String REMIND_TIME_SETTING = "motion_sickness_relief_remind_time";
    static final int DRIVING_SENSOR_TYPE = 33171091;
    static final int REMIND_WHILE_DRIVING = 0;
    static final int REMIND_ALWAYS = 1;

    private final Hooks hooks;
    private final ClassLoader loader;
    CarSicknessHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install(DexTargets targets) throws ReflectiveOperationException {
        if (!Features.enabled(Features.CAR_SICKNESS)) return;
        // A capability hook cannot supply an implementation removed from a port ROM.
        loader.loadClass("com.miui.carsickness.ui.CarSicknessReliefSettingsActivity");
        loader.loadClass(SERVICE_CLASS);
        loader.loadClass("com.miui.carsick.services.AntiCarsickManager");
        Set<Method> support = new LinkedHashSet<>();
        Set<Method> state = new LinkedHashSet<>();
        for (Method method : targets.usingStrings("carsick_legacy_support_v3", "boolean", "is_support_carsick")) {
            if (contextCheck(method)) support.add(method);
        }
        for (Class<?> owner : targets.classesUsing("carsick_utils_v3", "CarSicknessUtils", "pref_car_sickness_support_devices")) {
            // On the inspected HyperOS APK the support method checks a device/cloud list, then
            // linear-acceleration and gyroscope sensors. It does not use is_support_carsick.
            for (Method method : targets.usingStrings("carsick_sensor_support_v3", "boolean", "sensor")) {
                if (method.getDeclaringClass() == owner && contextCheck(method)) support.add(method);
            }
            for (Method method : targets.usingStrings("carsick_enabled_state_v3", "boolean", "settings_car_sickness_mode")) {
                if (method.getDeclaringClass() == owner && contextCheck(method)) state.add(method);
            }
        }
        if (support.isEmpty()) throw new NoSuchMethodException("No verified car-sickness support check");
        for (Method method : support) {
            hooks.install(method, chain -> {
                Object original = chain.proceed();
                if (Boolean.TRUE.equals(original) || !Features.enabled(Features.CAR_SICKNESS)) return original;
                return chain.getArg(0) instanceof Context context && hasRequiredSensors(context);
            });
            hooks.deoptimizeReported(method);
        }
        for (Method method : state) {
            hooks.install(method, chain -> {
                Object original = chain.proceed();
                if (!Features.enabled(Features.CAR_SICKNESS) || !(chain.getArg(0) instanceof Context context)
                        || !hasRequiredSensors(context)) return original;
                // MediaTek builds gate this read behind another device flag. Keep the actual
                // user's stored switch instead of returning true for the enabled-state getter.
                return Settings.System.getInt(context.getContentResolver(), "settings_car_sickness_mode", 0) == 1;
            });
            hooks.deoptimizeReported(method);
        }
        hooks.info("car sickness: verified support checks=" + support.size() + "; required sensors retained");
        installRemindTimingHooks(targets);
    }

    private void installRemindTimingHooks(DexTargets targets) {
        boolean timingReaderHooked = false;
        try {
            Method getTiming = selectUniqueMethod(targets.matching(
                    "carsick_remind_timing_get_os4_v1", CarSicknessHooks::getRemindTimingMatcher));
            if (getTiming == null) {
                hooks.info("car sickness remind timing getter absent on this build; stock behaviour kept");
            } else {
                hooks.install(getTiming, chain -> {
                    if (!Features.enabled(Features.CAR_SICKNESS)
                            || !(chain.getArg(0) instanceof Context context)
                            || !supportsDrivingReminder(context)) {
                        return chain.proceed();
                    }
                    var resolver = context.getContentResolver();
                    if (resolver == null) return chain.proceed();
                    int stored = Settings.System.getInt(resolver, REMIND_TIME_SETTING, REMIND_ALWAYS);
                    return resolveRemindTiming(stored);
                });
                hooks.deoptimizeReported(getTiming);
                timingReaderHooked = true;
                hooks.info("car sickness remind timing getter ready");
            }
        } catch (Throwable failure) {
            hooks.info("car sickness remind timing getter skipped: " + failure.getMessage());
        }

        if (!timingReaderHooked) return;
        try {
            Method unlockTiming = selectUniqueMethod(targets.matching(
                    "carsick_remind_timing_unlock_os4_v1", CarSicknessHooks::unlockRemindTimingMatcher));
            if (unlockTiming == null) {
                hooks.info("car sickness remind timing setting check absent on this build; stock behaviour kept");
            } else {
                hooks.install(unlockTiming, chain -> {
                    Object original = chain.proceed();
                    boolean originalResult = Boolean.TRUE.equals(original);
                    if (originalResult || !Features.enabled(Features.CAR_SICKNESS)) return original;
                    boolean hasSensor = chain.getArg(0) instanceof Context context
                            && supportsDrivingReminder(context);
                    return shouldShowRemindTimingSetting(originalResult, true, hasSensor);
                });
                hooks.deoptimizeReported(unlockTiming);
                hooks.info("car sickness remind timing setting ready");
            }
        } catch (Throwable failure) {
            hooks.info("car sickness remind timing setting skipped: " + failure.getMessage());
        }
    }

    static ClassMatcher carSicknessUtilsClassMatcher() {
        return ClassMatcher.create().usingStrings(List.of("CarSicknessUtils", REMIND_TIME_SETTING));
    }

    static MethodMatcher getRemindTimingMatcher() {
        return MethodMatcher.create()
                .declaredClass(carSicknessUtilsClassMatcher())
                .addCaller(MethodMatcher.create()
                        .declaredClass(SETTINGS_FRAGMENT)
                        .name("onPreferenceChange")
                        .usingStrings(List.of("miui.carsickness.remind_always", "miui.carsickness.remind_driving")))
                .addCaller(MethodMatcher.create()
                        .declaredClass(SERVICE_CLASS))
                .opNames(List.of("const/4", "return"), OpCodeMatchType.Equals)
                .usingNumbers(REMIND_ALWAYS)
                .returnType("int")
                .paramTypes("android.content.Context");
    }

    static MethodMatcher unlockRemindTimingMatcher() {
        return MethodMatcher.create()
                .declaredClass(carSicknessUtilsClassMatcher())
                .addCaller(MethodMatcher.create()
                        .declaredClass(SETTINGS_FRAGMENT)
                        .name("onCreatePreferences")
                        .usingStrings(List.of("remind_time_setting")))
                .returnType("boolean")
                .paramTypes("android.content.Context");
    }

    static int resolveRemindTiming(int storedSetting) {
        return storedSetting == REMIND_WHILE_DRIVING ? REMIND_WHILE_DRIVING : REMIND_ALWAYS;
    }

    static boolean shouldShowRemindTimingSetting(boolean original, boolean featureEnabled, boolean hasDrivingSensor) {
        return original || (featureEnabled && hasDrivingSensor);
    }

    static boolean supportsDrivingReminder(Context context) {
        if (context == null) return false;
        Object service = context.getSystemService(Context.SENSOR_SERVICE);
        return service instanceof SensorManager sensors
                && sensors.getDefaultSensor(DRIVING_SENSOR_TYPE, true) != null;
    }

    static Method selectUniqueMethod(List<Method> methods) {
        return methods != null && methods.size() == 1 ? methods.get(0) : null;
    }

    static boolean hasRequiredSensors(Context context) {
        Object service = context.getSystemService(Context.SENSOR_SERVICE);
        return service instanceof SensorManager sensors
                && sensors.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null
                && sensors.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
    }

    private static boolean contextCheck(Method method) {
        return method.getReturnType() == boolean.class && method.getParameterCount() == 1
                && method.getParameterTypes()[0] == Context.class;
    }
}

package io.github.leekin2.xsecurity;

import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Map;
import java.util.WeakHashMap;

/** Uses the stock doze listener lifecycle with Android sensors when the Xiaomi sensors are missing. */
final class AodStandardSensors {
    /** Standard AOSP 5 cm cap so continuous/ToF proximity sensors do not stay falsely "near". */
    private static final float MAX_PROXIMITY_CM = 5.0f;
    private static final float[] MULTI_LUX_THRESHOLDS = {3f, 15f, 60f, 250f, 1000f};
    private static final Map<Object, Reading> READINGS = new WeakHashMap<>();

    private AodStandardSensors() {}

    static void install(Hooks hooks, ClassLoader loader) throws Throwable {
        String name = "com.miui.aod.doze.MiuiDozeScreenBrightnessController";
        Class<?> controller = Class.forName(name, false, loader);
        Field manager = findField(controller, "mSensorManager");
        Field light = findField(controller, "mLightSensor");
        Field prox = findField(controller, "mNonUiSensor");
        Field lightListener = findField(controller, "mSensorEventListener");
        Field proxListener = findField(controller, "mNonUISensorEventListener");
        Field blocked = findField(controller, "shouldBlockSensor");
        Method react = findMethod(controller, "sensorReactChange", int.class);

        // Stock pocket-mode fields and methods (optional; fall back to sensorReactChange if absent).
        Field pocketField = findFieldOptional(controller, "isPocketMode");
        Field lightFlagField = findFieldOptional(controller, "mLight");
        Field pendingValField = findFieldOptional(controller, "mValue");
        Field fpPressedField = findFieldOptional(controller, "mIsFingerprintPressed");
        Field machineField = findFieldOptional(controller, "mMachine");
        Field serviceField = findFieldOptional(controller, "mService");
        Field pauserField = findFieldOptional(controller, "mDozePauser");
        Method stopNotifAnim = findMethodOptional(controller, "stopNotificationAnimForSensor");
        Method scheduleOff = findMethodOptional(controller, "scheduleScreenOff");

        Field lightValuesField = null;
        try {
            Class<?> utils = Class.forName("com.miui.aod.Utils", false, loader);
            lightValuesField = findFieldOptional(utils, "sLightValues");
        } catch (Throwable ignored) { }
        final Field finalLightValuesField = lightValuesField;

        Class<?> stateEnum = null;
        Object stAod = null, stPaused = null, stPausing = null, stPulsing = null;
        try {
            stateEnum = Class.forName("com.miui.aod.doze.DozeMachine$State", false, loader);
            stAod = enumConstant(stateEnum, "DOZE_AOD");
            stPaused = enumConstant(stateEnum, "DOZE_AOD_PAUSED");
            stPausing = enumConstant(stateEnum, "DOZE_AOD_PAUSING");
            stPulsing = enumConstant(stateEnum, "DOZE_PULSING");
        } catch (Throwable ignored) { }
        final Object stateAod = stAod, statePaused = stPaused, statePausing = stPausing, statePulsing = stPulsing;
        final Class<?> finalStateEnum = stateEnum;

        // Reset cached sensor readings when the controller transitions out of AOD or unregisters
        // so the next AOD session always receives its initial light and proximity state.
        for (Method m : controller.getDeclaredMethods()) {
            String methodName = m.getName();
            String lower = methodName.toLowerCase(Locale.ROOT);
            if ("transitionTo".equals(methodName) && m.getParameterCount() == 2) {
                try {
                    hooks.install(m, chain -> {
                        Object result = chain.proceed();
                        Object next = chain.getArg(1);
                        String nextName = next != null ? next.toString() : "";
                        if ("DOZE".equals(nextName) || "FINISH".equals(nextName) || "DOZE_INTO_COVERMODE".equals(nextName)) {
                            Reading r;
                            synchronized (READINGS) { r = READINGS.get(chain.getThisObject()); }
                            if (r != null) r.reset();
                        }
                        return result;
                    });
                } catch (Throwable ignored) { }
            } else if (lower.contains("unregister") || lower.contains("release")) {
                try {
                    hooks.install(m, chain -> {
                        Object result = chain.proceed();
                        Reading r;
                        synchronized (READINGS) { r = READINGS.get(chain.getThisObject()); }
                        if (r != null) r.reset();
                        return result;
                    });
                } catch (Throwable ignored) { }
            }
        }

        // New listeners are installed before the stock registration task first runs. Both sensor
        // fields, and their corresponding listeners, travel together through registration/cleanup.
        for (Constructor<?> ctor : controller.getDeclaredConstructors()) {
            hooks.install(ctor, chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                if (self == null) return result;
                synchronized (READINGS) {
                    if (READINGS.containsKey(self)) return result;
                }
                SensorManager sensors = (SensorManager) manager.get(self);
                if (sensors == null) return result;
                // Prefer non-wake-up light to avoid spurious AP wakeups in Doze Suspend;
                // prefer wake-up proximity so taking the phone out of a pocket wakes the AOD.
                Sensor fallbackLight = light.get(self) == null ? find(sensors, Sensor.TYPE_LIGHT, false) : null;
                Sensor fallbackProx = prox.get(self) == null ? find(sensors, Sensor.TYPE_PROXIMITY, true) : null;
                if (fallbackLight == null && fallbackProx == null) return result;
                Reading reading = new Reading();
                synchronized (READINGS) { READINGS.put(self, reading); }
                if (fallbackLight != null) {
                    replace(self, light, lightListener, fallbackLight, blocked, reading, event -> {
                        float lux = event.values[0];
                        if (!Float.isFinite(lux) || lux < 0f) return;
                        int lightValuesLen = readLightValuesLength(finalLightValuesField);
                        boolean darkOff = Features.enabled(Features.AOD_DARK_OFF);
                        int nextBucket;
                        boolean inPocket;
                        synchronized (reading) {
                            nextBucket = mapLuxBucket(lux, reading.light, lightValuesLen, darkOff);
                            if (reading.light == nextBucket) return;
                            reading.light = nextBucket;
                            inPocket = reading.near;
                        }
                        boolean controllerPocket = inPocket || readBoolean(pocketField, self, false);
                        if (controllerPocket) {
                            // Mirror stock mSensorEventListener: defer light update until phone leaves pocket.
                            setInt(pendingValField, self, nextBucket);
                            setBoolean(lightFlagField, self, nextBucket != 1 && nextBucket != 2 && nextBucket != 3);
                            return;
                        }
                        react.invoke(self, nextBucket);
                    });
                }
                if (fallbackProx != null) {
                    float maxRange = fallbackProx.getMaximumRange();
                    float threshold = maxRange > 0f ? Math.min(maxRange, MAX_PROXIMITY_CM) : 0f;
                    replace(self, prox, proxListener, fallbackProx, blocked, reading, event -> {
                        float distance = event.values[0];
                        if (!Float.isFinite(distance) || distance < 0f) return;
                        boolean near = distance < threshold;
                        int fallbackCode;
                        synchronized (reading) {
                            if (reading.proxKnown && near == reading.near) return;
                            reading.proxKnown = true;
                            reading.near = near;
                            fallbackCode = near ? 1 : (reading.light > 0 ? reading.light : 5);
                        }
                        if (!applyPocketTransition(self, near, pocketField, lightFlagField, pendingValField,
                                fpPressedField, machineField, serviceField, pauserField,
                                stopNotifAnim, scheduleOff, react,
                                finalStateEnum, stateAod, statePaused, statePausing, statePulsing)) {
                            react.invoke(self, fallbackCode);
                        }
                    });
                }
                hooks.info("AOD standard sensor fallback: light=" + (fallbackLight != null) + ", proximity=" + (fallbackProx != null));
                return result;
            });
        }
    }

    /** Mirrors stock MiuiDozeScreenBrightnessController.mNonUISensorEventListener pocket handling. */
    private static boolean applyPocketTransition(Object self, boolean near,
            Field pocketField, Field lightFlagField, Field pendingValField, Field fpPressedField,
            Field machineField, Field serviceField, Field pauserField,
            Method stopNotifAnim, Method scheduleOff, Method react,
            Class<?> stateEnum, Object stateAod, Object statePaused, Object statePausing, Object statePulsing) {
        if (pocketField == null || machineField == null || serviceField == null
                || stateEnum == null || stateAod == null || statePausing == null) {
            return false;
        }
        try {
            Object machine = machineField.get(self);
            Object service = serviceField.get(self);
            if (machine == null || service == null) return false;
            Method getState = findMethodOptional(machine.getClass(), "getState");
            Method requestState = findMethodOptional(service.getClass(), "requestState", stateEnum);
            if (getState == null || requestState == null) return false;
            Object state = getState.invoke(machine);
            if (near) {
                boolean fpPressed = readBoolean(fpPressedField, self, false);
                if (state == statePulsing && fpPressed) return true;
                pocketField.setBoolean(self, true);
                if (state == stateAod || state == statePulsing) {
                    if (pauserField != null) {
                        Object pauser = pauserField.get(self);
                        if (pauser != null) {
                            Method setDelay = findMethodOptional(pauser.getClass(), "setDelayPausedMils", long.class);
                            if (setDelay != null) setDelay.invoke(pauser, 5000L);
                        }
                    }
                    requestState.invoke(service, statePausing);
                    if (stopNotifAnim != null) stopNotifAnim.invoke(self);
                }
            } else {
                pocketField.setBoolean(self, false);
                if (!readBoolean(lightFlagField, self, true) && scheduleOff != null) {
                    scheduleOff.invoke(self);
                }
                if (state == statePaused || state == statePausing) {
                    requestState.invoke(service, stateAod);
                }
                int pending = readInt(pendingValField, self, -1);
                if (pending != -1) {
                    setInt(pendingValField, self, -1);
                    react.invoke(self, pending);
                }
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Maps ambient lux to HyperOS AOD brightness codes:
     * 3 = dark (low brightness + scheduled off),
     * 4..9 = multi-step brightness table indices when Utils.sLightValues.length >= 6,
     * 5 = dim (< 30 lux) and 4 = bright (>= 30 lux) for 2-level panels, with hysteresis.
     */
    static int mapLuxBucket(float lux, int prevBucket, int lightValuesLen, boolean darkOff) {
        if (!Float.isFinite(lux) || lux < 0f) return prevBucket;
        float darkEnter = darkOff ? 1.0f : 0.5f;
        float darkExit = darkOff ? 2.0f : 1.5f;
        if (prevBucket == 3 && lux <= darkExit) return 3;
        if (lux <= darkEnter) return 3;
        if (lightValuesLen >= 6) {
            int idx = 0;
            while (idx < MULTI_LUX_THRESHOLDS.length && lux >= MULTI_LUX_THRESHOLDS[idx]) idx++;
            return 4 + Math.min(idx, lightValuesLen - 1);
        }
        if (prevBucket < 0) return lux < 30f ? 5 : 4;
        if (prevBucket == 4) return lux >= 25f ? 4 : 5;
        return lux >= 35f ? 4 : 5;
    }

    private static int readLightValuesLength(Field field) {
        if (field == null) return 0;
        try {
            Object v = field.get(null);
            return v instanceof int[] ? ((int[]) v).length : 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    private static Object enumConstant(Class<?> enumClass, String name) {
        Object[] constants = enumClass.getEnumConstants();
        if (constants == null) return null;
        for (Object c : constants) {
            if (name.equals(c.toString())) return c;
        }
        return null;
    }

    private static boolean readBoolean(Field f, Object obj, boolean fallback) {
        if (f == null) return fallback;
        try { return f.getBoolean(obj); } catch (Throwable ignored) { return fallback; }
    }

    private static void setBoolean(Field f, Object obj, boolean value) {
        if (f == null) return;
        try { f.setBoolean(obj, value); } catch (Throwable ignored) { }
    }

    private static int readInt(Field f, Object obj, int fallback) {
        if (f == null) return fallback;
        try { return f.getInt(obj); } catch (Throwable ignored) { return fallback; }
    }

    private static void setInt(Field f, Object obj, int value) {
        if (f == null) return;
        try { f.setInt(obj, value); } catch (Throwable ignored) { }
    }

    private static Sensor find(SensorManager manager, int type, boolean preferWakeup) {
        Sensor primary = manager.getDefaultSensor(type, preferWakeup);
        return primary != null ? primary : manager.getDefaultSensor(type, !preferWakeup);
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    private static Field findFieldOptional(Class<?> type, String name) {
        try { return findField(type, name); } catch (NoSuchFieldException ignored) { return null; }
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) { }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }

    private static Method findMethodOptional(Class<?> type, String name, Class<?>... params) {
        try { return findMethod(type, name, params); } catch (NoSuchMethodException ignored) { return null; }
    }

    private static void replace(Object controller, Field field, Field listener, Sensor sensor,
            Field blocked, Reading reading, Delivery delivery) throws IllegalAccessException {
        SensorEventListener original = (SensorEventListener) listener.get(controller);
        listener.set(controller, new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent event) {
                if (event == null || event.sensor != sensor || event.values == null || event.values.length == 0) return;
                try {
                    if (blocked.getBoolean(controller)) {
                        reading.reset();
                        return;
                    }
                    delivery.accept(event);
                } catch (ReflectiveOperationException | RuntimeException ignored) {
                    // Drop this sample and let the next sensor event retry.
                }
            }

            @Override public void onAccuracyChanged(Sensor reported, int accuracy) {
                if (original != null) original.onAccuracyChanged(reported, accuracy);
            }
        });
        try {
            field.set(controller, sensor);
        } catch (IllegalAccessException | RuntimeException failure) {
            listener.set(controller, original);
            throw failure;
        }
    }

    private interface Delivery { void accept(SensorEvent event) throws ReflectiveOperationException; }

    private static final class Reading {
        int light = -1;
        boolean near;
        boolean proxKnown;

        synchronized void reset() {
            light = -1;
            near = false;
            proxKnown = false;
        }
    }
}

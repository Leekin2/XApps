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
        // Reset cached sensor readings when the controller unregisters so the next AOD session
        // always receives its initial light and proximity state instead of suppressing it as unchanged.
        for (Method m : controller.getDeclaredMethods()) {
            String lower = m.getName().toLowerCase(Locale.ROOT);
            if (lower.contains("unregister") || lower.contains("release")) {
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
                        int nextBucket;
                        synchronized (reading) {
                            nextBucket = reading.lightBucket(lux);
                            if (reading.light == nextBucket) return;
                            reading.light = nextBucket;
                            if (reading.near) return;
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
                        int code;
                        synchronized (reading) {
                            if (reading.proxKnown && near == reading.near) return;
                            reading.proxKnown = true;
                            reading.near = near;
                            code = near ? 1 : (reading.light > 0 ? reading.light : 5);
                        }
                        react.invoke(self, code);
                    });
                }
                hooks.info("AOD standard sensor fallback: light=" + (fallbackLight != null) + ", proximity=" + (fallbackProx != null));
                return result;
            });
        }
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

        /** Maps lux to HyperOS AOD brightness buckets (3 dark, 5 dim, 4 bright) with hysteresis. */
        int lightBucket(float lux) {
            if (light < 0) return lux <= 0.5f ? 3 : lux < 30f ? 5 : 4;
            if (light == 3) {
                if (lux <= 1.5f) return 3;
                return lux >= 35f ? 4 : 5;
            }
            if (light == 4) {
                if (lux >= 25f) return 4;
                return lux <= 0.5f ? 3 : 5;
            }
            // Currently dim (5)
            if (lux <= 0.5f) return 3;
            if (lux >= 35f) return 4;
            return 5;
        }
    }
}

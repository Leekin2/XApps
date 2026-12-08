package io.github.leekin2.xsecurity;

import android.app.AlarmManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.hardware.Sensor;
import android.hardware.SensorEvent;
import android.hardware.SensorEventListener;
import android.hardware.SensorManager;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.HashMap;
import java.util.Map;

/**
 * Always-on display (com.miui.aod) options from kashi's HyperOS AOD mod (Mods Center, used with
 * the author's permission). Kashi's code is not included: each option is written anew as a hook
 * at the place his patch changes.
 */
final class AodHooks {
    private static final float MAX_PROXIMITY_CM = 5.0f;
    private static final IntentFilter BATTERY_FILTER = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
    private static final IntentFilter SCREEN_ON_FILTER = new IntentFilter(Intent.ACTION_SCREEN_ON);

    private final Hooks hooks;
    private final ClassLoader loader;

    AodHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        if (Features.enabled(Features.AOD_ALL)) run("AOD hidden features", this::allFeatures);
        if (Features.enabled(Features.AOD_GRAYSCALE)) run("AOD grayscale", () -> hooks.constant(bool(utils("isNeedToGrayScale")), true));
        if (Features.enabled(Features.AOD_LUNAR)) run("AOD lunar date in every language", () -> {
            Class<?> settings = Class.forName("com.miui.aod.widget.AODSettings", false, loader);
            Method dual = settings.getDeclaredMethod("isDualClock", Context.class);
            dual.setAccessible(true);
            hooks.install(bool(settings.getDeclaredMethod("supportShowLunarDate", Context.class)),
                    chain -> !Boolean.TRUE.equals(dual.invoke(null, chain.getArg(0))));
        });
        if (Features.enabled(Features.AOD_EDITOR_UNLOCK)) run("AOD editor templates unlocked", () -> {
            Class<?> hide = Class.forName("com.miui.keyguard.editor.utils.TemplateHide", false, loader);
            hooks.constant(bool(hide.getDeclaredMethod("shouldHide", int.class)), false);
        });
        if (Features.enabled(Features.AOD_FULLSCREEN)) run("full screen AOD (app only)", () ->
                hooks.constant(bool(utils("isFullAodSupport", Context.class)), true));
        if (Features.enabled(Features.AOD_FLAGSHIP)) run("AOD performance level", this::flagship);
        if (Features.enabled(Features.AOD_SCREEN_STATE)) run("AOD screen state", this::screenState);
        if (Features.enabled(Features.AOD_STANDARD_SENSORS)) run("standard AOD sensors", () -> AodStandardSensors.install(hooks, loader));
        if (Features.enabled(Features.AOD_SMART_SENSOR)) run("smart AOD with sensors", this::smartSensors);
        if (Features.enabled(Features.AOD_BURNIN)) run("AOD burn-in shift " + Features.intValue(Features.AOD_BURNIN_SECONDS, 10) + " s", () -> {
            Class<?> position = Class.forName("com.miui.aod.AODUpdatePositionController", false, loader);
            Field delay = position.getDeclaredField("UPDATE_POSITION_DELAY");
            delay.setAccessible(true);
            // A plain (not final) static the controller reads each time; clamped to 5 s .. 1 h.
            long delayMs = Math.max(5, Math.min(3600, Features.intValue(Features.AOD_BURNIN_SECONDS, 10))) * 1000L;
            if (delay.getType() == long.class) {
                delay.setLong(null, delayMs);
            } else if (delay.getType() == int.class) {
                delay.setInt(null, (int) delayMs);
            } else {
                throw new NoSuchFieldException("UPDATE_POSITION_DELAY has unsupported type " + delay.getType());
            }
        });
        if (Features.enabled(Features.AOD_TIMEOUT) || Features.enabled(Features.AOD_BATTERY_CUTOFF) || Features.enabled(Features.AOD_DARK_OFF))
            run("AOD timer, battery cutoff and darkness", this::guard);
        if (Features.enabled(Features.AOD_GLOW) || Features.enabled(Features.AOD_CHARGING) || Features.enabled(Features.AOD_NOW_PLAYING) || Features.enabled(Features.AOD_KITS))
            run("AOD extras", () -> new AodOverlay(hooks, loader).install());
    }

    /** In the lock screen editor's own process: its template unlock and the kits in the preview. */
    void installEditor() {
        if (Features.enabled(Features.AOD_ALL)) run("AOD editor hidden features", this::allFeatures);
        if (Features.enabled(Features.AOD_EDITOR_UNLOCK)) run("AOD editor templates unlocked", () -> {
            Class<?> hide = Class.forName("com.miui.keyguard.editor.utils.TemplateHide", false, loader);
            hooks.constant(bool(hide.getDeclaredMethod("shouldHide", int.class)), false);
        });
        if (Features.enabled(Features.AOD_KITS)) run("lock screen editor kits", () -> EditorKits.install(hooks, loader));
    }

    private interface Step { void run() throws Throwable; }

    private void run(String name, Step step) {
        try {
            step.run();
            hooks.info(name + " ready");
        } catch (Throwable failure) {
            hooks.error(name + " unavailable; stock behaviour kept", failure);
        }
    }

    /** Only a method that really returns boolean is answered with one (a wrong type would crash System UI). */
    private static Method bool(Method m) throws NoSuchMethodException {
        if (m.getReturnType() != boolean.class) throw new NoSuchMethodException(m.getName() + " returns " + m.getReturnType());
        return m;
    }

    /** Only classes of the AOD code itself: the same name in System UI must not change all of System UI. */
    private Class<?> own(Class<?> c) throws ClassNotFoundException {
        if (c.getClassLoader() != loader) throw new ClassNotFoundException(c.getName() + " is not the AOD's own class");
        return c;
    }

    /** Skips a call while the motion sensor stands in for the attention camera; void/boolean methods only. */
    private void skipWhenEmulated(Method m, Runnable onEmulated) {
        if (m.getReturnType() == void.class) {
            hooks.install(m, chain -> {
                if (!emulate) return chain.proceed();
                if (onEmulated != null) onEmulated.run();
                return null;
            });
        } else if (m.getReturnType() == boolean.class) {
            hooks.install(m, chain -> {
                if (!emulate) return chain.proceed();
                if (onEmulated != null) onEmulated.run();
                return false;
            });
        }
    }

    private Method utils(String name, Class<?>... types) throws ReflectiveOperationException {
        return Class.forName("com.miui.aod.Utils", false, loader).getDeclaredMethod(name, types);
    }

    // --- Cached Application lookup --------------------------------------------------------------

    private static volatile Method currentAppMethod;
    private static volatile Context cachedApp;

    private static Context currentApp() {
        Context app = cachedApp;
        if (app != null) return app;
        try {
            Method m = currentAppMethod;
            if (m == null) {
                m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                m.setAccessible(true);
                currentAppMethod = m;
            }
            Object result = m.invoke(null);
            if (result instanceof Context) {
                app = (Context) result;
                cachedApp = app;
                return app;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    /** The checks kashi's AOD mod answers with a fixed value: class, method, answer. */
    private static final String[][] ALL = {
            {"com.miui.aod.Utils", "isSupportAodAnimateDevice", "true"},
            {"com.miui.aod.Utils", "isSupportLinkageStyle", "true"},
            {"com.miui.aod.Utils", "supportAod", "true"},
            {"com.miui.aod.Utils", "supportDisplayModePage", "true"},
            {"com.miui.aod.other.step.StepUtils", "supportStepComponent", "true"},
            {"com.miui.aod.widget.AODSettings", "isSupportAodWallpaper", "true"},
            {"com.miui.aod.widget.AODSettings", "isSupportedSmartCoverDevice", "true"},
            {"com.miui.aod.widget.AODSettings", "onlySupportKeycodeGoto", "false"},
            {"com.miui.keyguard.editor.utils.CommonUtils", "checkThemeSupportDownload", "true"},
            {"com.miui.keyguard.editor.utils.DeviceUtil", "supportAod", "true"},
            {"com.miui.keyguard.editor.utils.FileUtil", "isSupportVideoDepth", "true"},
    };

    /** Step counter, AOD wallpaper, video depth wallpapers, linkage styles and the rest, as in kashi's mod. */
    private void allFeatures() throws Throwable {
        int hooked = 0;
        for (String[] f : ALL) {
            try {
                for (Method m : Class.forName(f[0], false, loader).getDeclaredMethods()) {
                    if (!m.getName().equals(f[1]) || m.getReturnType() != boolean.class) continue;
                    hooks.constant(m, Boolean.parseBoolean(f[2]));
                    hooked++;
                }
            } catch (ClassNotFoundException ignored) { }
        }
        if (hooked == 0) throw new NoSuchMethodException("AOD feature checks not found");
    }

    /** Animations, clock transform and effect templates of a flagship, whatever the phone reports. */
    private void flagship() throws Throwable {
        Class<?> device = own(Class.forName("miuix.device.DeviceUtils", false, loader));
        // 1 balanced, 2 balanced with flagship effects, 3 flagship (kashi's levels).
        int level = Features.intValue(Features.AOD_PERF_LEVEL, 3);
        Field tier = device.getDeclaredField(level >= 3 ? "HIGH" : "MIDDLE");
        tier.setAccessible(true);
        final int tierValue = tier.getInt(null);
        for (Method m : device.getDeclaredMethods()) {
            if (!m.getName().startsWith("getDeviceLevel") || m.getReturnType() != int.class) continue;
            hooks.constant(m, tierValue);
        }
        Class<?> util = own(Class.forName("com.miui.keyguard.editor.utils.DeviceUtil", false, loader));
        boolean effects = level >= 2;
        hooks.constant(bool(util.getDeclaredMethod("isCpuAndGpuHighLevel")), effects);
        hooks.constant(bool(util.getDeclaredMethod("isLiteDevice")), false);
        hooks.constant(bool(util.getDeclaredMethod("isLowComputeDevice")), false);
    }

    /**
     * The display state the AOD asks for while dozing: Doze, Doze suspend (stock) or plain On,
     * which keeps an LCD lit when it shows black in doze.
     */
    private void screenState() throws Throwable {
        int rawWanted = Features.intValue(Features.AOD_SCREEN_STATE_VALUE, 4);
        // Only valid Display states: 2 = ON (LCD), 3 = DOZE, 4 = DOZE_SUSPEND (stock OLED).
        final int wanted = (rawWanted == 2 || rawWanted == 3 || rawWanted == 4) ? rawWanted : 4;
        Class<?> state = Class.forName("com.miui.aod.doze.DozeMachine$State", false, loader);
        Method screen = state.getDeclaredMethod("screenState");
        if (screen.getReturnType() != int.class) throw new NoSuchMethodException("screenState does not return int");
        hooks.install(screen, chain -> {
            Object value = chain.proceed();
            if (value instanceof Integer) {
                int v = (Integer) value;
                if (v == 3 || v == 4) return wanted;
            }
            return value;
        });
    }

    // --- Smart AOD without the attention camera ------------------------------------------------

    private static volatile boolean emulate;
    private static SensorManager smartSensors;
    private static SensorEventListener smartListener;
    private static Runnable smartTimeout;

    /**
     * Smart mode asks an attention camera whether someone looks at the phone. Where there is none,
     * the motion sensor answers: a phone held up (not lying flat) or just moved counts as looked at.
     * Phones with the camera keep it.
     */
    private void smartSensors() throws Throwable {
        Class<?> manager = Class.forName("com.miui.aod.attention.AttentionManager", false, loader);
        Class<?> callback = Class.forName("com.miui.aod.attention.AttentionManager$AttentionCallback", false, loader);
        Method success = null;
        for (Method m : callback.getMethods()) {
            if (m.getName().equals("onSuccess")) {
                success = m;
                if (m.getParameterCount() == 3) break;
            }
        }
        if (success == null) throw new NoSuchMethodException("Attention callback");
        success.setAccessible(true);
        final Method onSuccess = success;
        final int argCount = onSuccess.getParameterCount();
        hooks.install(bool(manager.getDeclaredMethod("supportAttention", Context.class)), chain -> {
            Object real = chain.proceed();
            if (Boolean.TRUE.equals(real)) return true;
            emulate = true;
            return true;
        });
        int hookedCheck = 0;
        for (Method m : manager.getDeclaredMethods()) {
            String name = m.getName();
            if ("bind".equals(name)) {
                skipWhenEmulated(m, null);
            } else if ("unbind".equals(name) || "cancelAttentionCheck".equals(name)) {
                skipWhenEmulated(m, AodHooks::cancelLooked);
            } else if ("checkAttention".equals(name) && m.getParameterCount() >= 1 && m.getParameterTypes()[0] == callback) {
                hookedCheck++;
                hooks.install(m, chain -> {
                    if (!emulate || m.getReturnType() != void.class) return chain.proceed();
                    Object cb = chain.getArg(0);
                    if (cb == null) return null;
                    Context context = currentApp();
                    looked(context, held -> {
                        try {
                            long now = SystemClock.elapsedRealtime();
                            if (argCount == 3) onSuccess.invoke(cb, null, held ? 1 : 0, now);
                            else if (argCount == 2) onSuccess.invoke(cb, held ? 1 : 0, now);
                        } catch (Throwable t) {
                            Log.w("XSecurity", "smart AOD", t);
                        }
                    });
                    return null;
                });
            }
        }
        if (hookedCheck == 0) throw new NoSuchMethodException("checkAttention not found");
    }

    private interface Answer { void held(boolean held); }

    private static void cancelLooked() {
        Runnable oldTimeout;
        SensorEventListener oldListener;
        SensorManager oldSensors;
        synchronized (AodHooks.class) {
            oldTimeout = smartTimeout;
            oldListener = smartListener;
            oldSensors = smartSensors;
            smartTimeout = null;
            smartListener = null;
            smartSensors = null;
        }
        if (oldTimeout != null) MAIN.removeCallbacks(oldTimeout);
        if (oldListener != null && oldSensors != null) {
            try { oldSensors.unregisterListener(oldListener); } catch (Throwable ignored) { }
        }
    }

    /** Reads the accelerometer briefly: tilted up or moving means the phone is in hand. */
    private static void looked(Context context, Answer answer) {
        cancelLooked();
        SensorManager sensors = context == null ? null : context.getSystemService(SensorManager.class);
        Sensor accel = sensors == null ? null : sensors.getDefaultSensor(Sensor.TYPE_ACCELEROMETER);
        if (accel == null) { MAIN.post(() -> answer.held(true)); return; }
        final float[] min = {Float.MAX_VALUE};
        final float[] max = {-Float.MAX_VALUE};
        final float[] last = {0f, 0f, 9.8f};
        final int[] samples = {0};
        final boolean[] finished = {false};
        final SensorEventListener[] holder = new SensorEventListener[1];
        final Runnable finish = () -> {
            boolean deliver = false;
            boolean held = false;
            Runnable oldTimeout = null;
            synchronized (AodHooks.class) {
                if (!finished[0] && smartListener == holder[0]) {
                    finished[0] = true;
                    deliver = true;
                    oldTimeout = smartTimeout;
                    smartTimeout = null;
                    smartListener = null;
                    smartSensors = null;
                    boolean tilted = samples[0] > 0 && Math.abs(last[2]) < 8.0f; // not lying flat
                    boolean moving = samples[0] >= 2 && (max[0] - min[0]) > 1.2f;
                    held = tilted || moving;
                }
            }
            if (deliver) {
                if (oldTimeout != null) MAIN.removeCallbacks(oldTimeout);
                try { sensors.unregisterListener(holder[0]); } catch (Throwable ignored) { }
                answer.held(held);
            }
        };
        SensorEventListener listener = new SensorEventListener() {
            @Override public void onSensorChanged(SensorEvent e) {
                if (e == null || e.values == null || e.values.length < 3) return;
                float x = e.values[0], y = e.values[1], z = e.values[2];
                if (!Float.isFinite(x) || !Float.isFinite(y) || !Float.isFinite(z)) return;
                float g = (float) Math.sqrt(x * x + y * y + z * z);
                boolean earlyPositive = false;
                synchronized (AodHooks.class) {
                    if (finished[0] || smartListener != this) return;
                    min[0] = Math.min(min[0], g);
                    max[0] = Math.max(max[0], g);
                    last[0] = x;
                    last[1] = y;
                    last[2] = z;
                    samples[0]++;
                    // Early-exit as soon as the phone is clearly held or moving, saving sensor time.
                    if (samples[0] >= 2 && (Math.abs(z) < 7.8f || (max[0] - min[0]) > 1.2f)) {
                        earlyPositive = true;
                    }
                }
                if (earlyPositive) finish.run();
            }
            @Override public void onAccuracyChanged(Sensor s, int a) { }
        };
        holder[0] = listener;
        synchronized (AodHooks.class) {
            smartSensors = sensors;
            smartListener = listener;
            smartTimeout = finish;
        }
        boolean registered = false;
        try {
            registered = sensors.registerListener(listener, accel, SensorManager.SENSOR_DELAY_UI, MAIN);
        } catch (Throwable ignored) { }
        if (!registered) {
            boolean wasCurrent;
            synchronized (AodHooks.class) {
                wasCurrent = (smartListener == listener);
                if (wasCurrent) {
                    smartTimeout = null;
                    smartListener = null;
                    smartSensors = null;
                }
            }
            if (wasCurrent) MAIN.post(() -> answer.held(true));
            return;
        }
        boolean stale;
        synchronized (AodHooks.class) {
            stale = (smartListener != listener);
        }
        if (stale) {
            try { sensors.unregisterListener(listener); } catch (Throwable ignored) { }
            return;
        }
        MAIN.postDelayed(finish, 500);
    }

    // --- Auto-off timer and battery cutoff ------------------------------------------------------

    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final ThreadLocal<Boolean> HIDING_FOR_DARK = new ThreadLocal<>();
    private static Runnable pendingHide;
    private static BroadcastReceiver screenOnReceiver;
    private static Context screenOnContext;

    /**
     * The AOD hides itself a while after it appears (until the screen is woken again), and does not
     * appear below the chosen battery level unless the phone is charging.
     */
    private void guard() throws Throwable {
        Class<?> controller = Class.forName("com.miui.aod.doze.MiuiShowStyleController", false, loader);
        Method show = controller.getDeclaredMethod("onShowDoze", boolean.class, boolean.class);
        Method hide = controller.getDeclaredMethod("hideDoze");
        hide.setAccessible(true);
        boolean timer = Features.enabled(Features.AOD_TIMEOUT);
        boolean cutoff = Features.enabled(Features.AOD_BATTERY_CUTOFF);
        boolean dark = Features.enabled(Features.AOD_DARK_OFF);
        long timeout = Math.max(5, Features.intValue(Features.AOD_TIMEOUT_SECONDS, 60)) * 1000L;
        int level = Math.max(1, Math.min(100, Features.intValue(Features.AOD_BATTERY_CUTOFF_PERCENT, 15)));
        hooks.install(hide, chain -> {
            if (!Boolean.TRUE.equals(HIDING_FOR_DARK.get())) {
                cancelPendingHide();
                if (dark) stopDarkness(true);
            }
            return chain.proceed();
        });
        hooks.install(show, chain -> {
            boolean visible = (boolean) chain.getArg(0);
            Object self = chain.getThisObject();
            cancelPendingHide();
            if (visible && cutoff && lowBattery(level)) {
                if (dark) stopDarkness(true);
                Object[] args = chain.getArgs().toArray();
                args[0] = false;
                return chain.proceed(args);
            }
            if (dark) watchDarkness(self, show, hide, visible);
            if (visible && dark && inDark) {
                Object[] args = chain.getArgs().toArray();
                args[0] = false;
                return chain.proceed(args);
            }
            Object result = chain.proceed();
            if (visible && timer) {
                WeakReference<Object> selfRef = new WeakReference<>(self);
                final Runnable[] holder = new Runnable[1];
                Runnable later = () -> {
                    synchronized (AodHooks.class) {
                        if (pendingHide != holder[0]) return;
                        pendingHide = null;
                        maybeUnregisterScreenOnLocked();
                    }
                    // Stop darkness sensors once AOD times out so they never drain overnight or resurrect AOD.
                    if (dark) stopDarkness(true);
                    Context ctx = currentApp();
                    if (ctx != null && screenOn(ctx)) return;
                    Object target = selfRef.get();
                    if (target == null) return;
                    try { hide.invoke(target); } catch (Throwable t) { Log.w("XSecurity", "AOD timer", t); }
                };
                holder[0] = later;
                synchronized (AodHooks.class) {
                    pendingHide = later;
                    ensureScreenOnReceiverLocked(currentApp());
                }
                runLater(later, timeout);
            }
            return result;
        });
    }

    private static void cancelPendingHide() {
        Runnable old;
        synchronized (AodHooks.class) {
            old = pendingHide;
            pendingHide = null;
            maybeUnregisterScreenOnLocked();
        }
        if (old != null) cancelLater(old);
    }

    /** Watches ACTION_SCREEN_ON only while a timeout alarm or darkness sensor is active. */
    private static void ensureScreenOnReceiverLocked(Context context) {
        if (screenOnReceiver != null || context == null) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent i) {
                cancelPendingHide();
                stopDarkness(true);
            }
        };
        try {
            app.registerReceiver(receiver, SCREEN_ON_FILTER, Context.RECEIVER_NOT_EXPORTED);
            screenOnReceiver = receiver;
            screenOnContext = app;
        } catch (Throwable ignored) { }
    }

    private static void maybeUnregisterScreenOnLocked() {
        if (pendingHide != null || darkListener != null) return;
        BroadcastReceiver receiver = screenOnReceiver;
        Context app = screenOnContext;
        screenOnReceiver = null;
        screenOnContext = null;
        if (receiver != null && app != null) {
            try { app.unregisterReceiver(receiver); } catch (Throwable ignored) { }
        }
    }

    // --- A timer that also runs in doze -----------------------------------------------------------

    private static final Map<Runnable, AlarmManager.OnAlarmListener> ALARMS = new HashMap<>();

    /**
     * Handler delays use uptime, which stands still while the phone dozes, so the AOD could stay
     * on for hours. A wake-up alarm on the elapsed clock fires on time; the handler is only the
     * fallback when no alarm can be set.
     */
    private static void runLater(Runnable task, long delay) {
        Context context = currentApp();
        AlarmManager alarms = context == null ? null : context.getSystemService(AlarmManager.class);
        if (alarms == null) {
            MAIN.postDelayed(task, delay);
            return;
        }
        AlarmManager.OnAlarmListener listener = () -> {
            synchronized (ALARMS) { ALARMS.remove(task); }
            task.run();
        };
        long triggerAt = SystemClock.elapsedRealtime() + delay;
        synchronized (ALARMS) { ALARMS.put(task, listener); }
        try {
            alarms.setExact(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, "xapps:aod-timeout", listener, MAIN);
        } catch (SecurityException noExact) {
            try {
                alarms.set(AlarmManager.ELAPSED_REALTIME_WAKEUP, triggerAt, "xapps:aod-timeout", listener, MAIN);
            } catch (Throwable t) {
                synchronized (ALARMS) { ALARMS.remove(task); }
                MAIN.postDelayed(task, delay);
            }
        } catch (Throwable t) {
            synchronized (ALARMS) { ALARMS.remove(task); }
            MAIN.postDelayed(task, delay);
        }
    }

    private static void cancelLater(Runnable task) {
        MAIN.removeCallbacks(task);
        AlarmManager.OnAlarmListener listener;
        synchronized (ALARMS) { listener = ALARMS.remove(task); }
        if (listener == null) return;
        try {
            Context context = currentApp();
            AlarmManager alarms = context == null ? null : context.getSystemService(AlarmManager.class);
            if (alarms != null) alarms.cancel(listener);
        } catch (Throwable ignored) { }
    }

    // --- Screen off in darkness or a pocket -----------------------------------------------------

    private static volatile boolean inDark;
    private static SensorEventListener darkListener;
    private static Runnable darkChange;
    private static SensorManager darkSensors;
    private static WeakReference<Object> darkController;

    private static void stopDarkness(boolean resetState) {
        SensorEventListener oldListener;
        SensorManager oldSensors;
        Runnable oldChange;
        synchronized (AodHooks.class) {
            oldListener = darkListener;
            oldSensors = darkSensors;
            oldChange = darkChange;
            darkListener = null;
            darkSensors = null;
            darkChange = null;
            darkController = null;
            if (resetState) inDark = false;
            maybeUnregisterScreenOnLocked();
        }
        if (oldChange != null) MAIN.removeCallbacks(oldChange);
        if (oldListener != null && oldSensors != null) {
            try { oldSensors.unregisterListener(oldListener); } catch (Throwable ignored) { }
        }
    }

    private static boolean screenOn(Context context) {
        try {
            PowerManager pm = context == null ? null : context.getSystemService(PowerManager.class);
            return pm != null && pm.isInteractive();
        } catch (Throwable t) {
            return false;
        }
    }

    /**
     * While the AOD may show, the light and proximity sensors are watched: in a dark room or a
     * pocket for two seconds the AOD hides, and it comes back when it is light again.
     */
    private static void watchDarkness(Object controller, Method show, Method hide, boolean visible) {
        Context context = currentApp();
        if (context == null) return;
        // Sensors only while the AOD is shown with the screen off, and for the latest controller.
        if (screenOn(context) || (!visible && !inDark)) {
            stopDarkness(true);
            return;
        }
        synchronized (AodHooks.class) {
            if (darkListener != null && darkController != null && darkController.get() == controller) return;
        }
        stopDarkness(false);
        try {
            SensorManager sensors = context.getSystemService(SensorManager.class);
            if (sensors == null) return;
            // Prefer non-wake-up light (avoids AP wakeups in Doze Suspend) and wake-up proximity (pocket pull-out).
            Sensor light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT, false);
            if (light == null) light = sensors.getDefaultSensor(Sensor.TYPE_LIGHT, true);
            Sensor near = sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY, true);
            if (near == null) near = sensors.getDefaultSensor(Sensor.TYPE_PROXIMITY, false);
            if (light == null && near == null) return;
            final float proxThreshold;
            if (near != null) {
                float maxRange = near.getMaximumRange();
                proxThreshold = maxRange > 0f ? Math.min(maxRange, MAX_PROXIMITY_CM) : 0f;
            } else {
                proxThreshold = 0f;
            }
            final WeakReference<Object> ctrlRef = new WeakReference<>(controller);
            final float[] lux = {100f};
            final boolean[] covered = {false};
            final SensorEventListener listener = new SensorEventListener() {
                @Override public void onSensorChanged(SensorEvent e) {
                    if (e == null || e.sensor == null || e.values == null || e.values.length == 0) return;
                    if (screenOn(context)) { stopDarkness(true); return; }
                    float val = e.values[0];
                    if (!Float.isFinite(val) || val < 0f) return;
                    if (e.sensor.getType() == Sensor.TYPE_LIGHT) lux[0] = val;
                    else covered[0] = val < proxThreshold;
                    // Hysteresis on light: enter dark below 1.5 lux, exit dark above 3.5 lux.
                    boolean dimLight = inDark ? (lux[0] < 3.5f) : (lux[0] < 1.5f);
                    boolean nowDark = dimLight || covered[0];
                    Runnable toCancel = null;
                    Runnable toSchedule = null;
                    synchronized (AodHooks.class) {
                        if (darkListener != this) return;
                        if (nowDark == inDark) {
                            toCancel = darkChange;
                            darkChange = null;
                        } else if (darkChange == null) {
                            final SensorEventListener selfListener = this;
                            toSchedule = new Runnable() {
                                @Override public void run() {
                                    // Never bring the AOD back over a screen that is already on.
                                    if (screenOn(context)) {
                                        stopDarkness(true);
                                        return;
                                    }
                                    Object ctrl;
                                    synchronized (AodHooks.class) {
                                        if (darkListener != selfListener || darkChange != this) return;
                                        darkChange = null;
                                        ctrl = ctrlRef.get();
                                        if (ctrl != null) inDark = nowDark;
                                    }
                                    if (ctrl == null) {
                                        stopDarkness(true);
                                        return;
                                    }
                                    try {
                                        if (nowDark) {
                                            // Keep AOD_TIMEOUT pending so darkness sensors still stop when the AOD timeout expires.
                                            HIDING_FOR_DARK.set(Boolean.TRUE);
                                            try { hide.invoke(ctrl); } finally { HIDING_FOR_DARK.remove(); }
                                        } else {
                                            show.invoke(ctrl, true, true);
                                        }
                                    } catch (Throwable t) {
                                        Log.w("XSecurity", "AOD darkness", t);
                                    }
                                }
                            };
                            darkChange = toSchedule;
                        }
                    }
                    if (toCancel != null) MAIN.removeCallbacks(toCancel);
                    if (toSchedule != null) MAIN.postDelayed(toSchedule, 2000);
                }
                @Override public void onAccuracyChanged(Sensor s, int a) { }
            };
            synchronized (AodHooks.class) {
                darkSensors = sensors;
                darkListener = listener;
                darkController = ctrlRef;
                ensureScreenOnReceiverLocked(context);
            }
            boolean anyRegistered = false;
            try {
                if (light != null) anyRegistered |= sensors.registerListener(listener, light, SensorManager.SENSOR_DELAY_NORMAL, MAIN);
                if (near != null) anyRegistered |= sensors.registerListener(listener, near, SensorManager.SENSOR_DELAY_NORMAL, MAIN);
            } catch (Throwable t) {
                try { sensors.unregisterListener(listener); } catch (Throwable ignored) { }
                throw t;
            }
            boolean stale;
            synchronized (AodHooks.class) {
                stale = (darkListener != listener);
                if (!anyRegistered && !stale) {
                    darkListener = null;
                    darkSensors = null;
                    darkController = null;
                    maybeUnregisterScreenOnLocked();
                }
            }
            if (stale) {
                try { sensors.unregisterListener(listener); } catch (Throwable ignored) { }
            }
        } catch (Throwable t) {
            stopDarkness(false);
            Log.w("XSecurity", "AOD darkness sensors", t);
        }
    }

    private static boolean lowBattery(int level) {
        try {
            Context context = currentApp();
            if (context == null) return false;
            Intent battery = context.registerReceiver(null, BATTERY_FILTER);
            if (battery == null) return false;
            int status = battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
            if (status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL) return false;
            if (battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return false;
            int rawLevel = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            if (rawLevel < 0) return false;
            int now = rawLevel * 100 / Math.max(1, battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
            return now < level;
        } catch (Throwable t) {
            return false;
        }
    }
}

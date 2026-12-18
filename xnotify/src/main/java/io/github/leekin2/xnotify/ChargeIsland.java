package io.github.leekin2.xnotify;

import android.animation.Animator;
import android.animation.ValueAnimator;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.os.BatteryManager;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Locale;

/**
 * HyperOS's charging island shows the charger's rated maximum ("120W MAX"), and only above 50 W;
 * otherwise just "Charging". Show the power actually going into the battery instead, live, every
 * second while the island is up, and keep a wired island up for 10 seconds instead of 5.
 */
final class ChargeIsland {
    private static final String TAG = "XNotify";
    private static final String LISTENER = "com.android.systemui.devicenotification.listener.DeviceNotificationListenerImpl";
    static final long WIRED_MS = 10_000, WIRELESS_MS = 15_000, STOCK_WIRELESS_MS = 10_000;
    private static final long TICK_MS = 1_000, DUPLICATE_DEBOUNCE_MS = 500;
    static final long POWER_CACHE_TTL_MS = 500L;
    private static final Object POWER_CACHE_LOCK = new Object();
    private static long powerCachedAtMs = -1L;
    private static String cachedPower;
    private static int cachedPlugged;
    private static final class BatteryFilter {
        static final IntentFilter INSTANCE = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
    }

    private final XposedInterface xposed;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Object stateLock = new Object();
    private final Runnable tickTask = this::tick;

    private Field context, showing, animator, leftField, textParamsField, textField, turnAnimField;
    private Method model, bundle, handle;
    // The last island HyperOS built: its owner, battery text, mode and status (guarded by stateLock).
    private WeakReference<Object> ownerRef;
    private Object status;
    private String percent;
    private int mode;
    private boolean wireless;
    private boolean bundleHookSeen;
    private long shownAt;
    private boolean ticking;

    ChargeIsland(XposedInterface xposed) {
        this.xposed = xposed;
    }

    void install(ClassLoader loader) throws Exception {
        // Initialize before hooking static structBundleForCharge so ART <clinit>/FixupStaticTrampolines
        // completes first and does not overwrite our static method hook.
        Class<?> listener = Class.forName(LISTENER, true, loader);
        Class<?> statusType = Class.forName("com.miui.systemui.charge.BatteryStatus", false, loader);
        model = listener.getDeclaredMethod("structModelForCharge", String.class, int.class, statusType);
        bundle = listener.getDeclaredMethod("structBundleForCharge", boolean.class);
        Class<?> modelType = model.getReturnType();
        handle = listener.getDeclaredMethod("handleDeviceNotification", Bundle.class, modelType);
        context = field(listener, "context");
        showing = field(listener, "chargeIslandShowing");
        try { animator = field(listener, "valueAnimator"); } catch (NoSuchFieldException ignored) { }
        leftField = field(modelType, "left");
        textParamsField = field(leftField.getType(), "textParams");
        textField = field(textParamsField.getType(), "text");
        try { turnAnimField = field(textParamsField.getType(), "turnAnim"); } catch (NoSuchFieldException ignored) { }
        model.setAccessible(true);
        bundle.setAccessible(true);
        handle.setAccessible(true);

        xposed.hook(model).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object built = chain.proceed();
            if (built == null) return null;
            Object self = chain.getThisObject();
            String nextPercent = chain.getArg(0) instanceof String s ? s : null;
            int nextMode = chain.getArg(1) instanceof Integer i ? i : 0;
            Object nextStatus = chain.getArg(2);
            synchronized (stateLock) {
                if (self != null) ownerRef = new WeakReference<>(self);
                percent = nextPercent;
                mode = nextMode;
                status = nextStatus;
            }
            Object rawCtx = self == null ? null : context.get(self);
            Context ctx = rawCtx instanceof Context c ? c : null;
            String power = power(ctx);
            if (power != null) {
                Object left = leftField.get(built);
                Object params = left == null ? null : textParamsField.get(left);
                if (params != null) {
                    textField.set(params, power);
                    // The flip animation would blank the number on every one-second update.
                    if (turnAnimField != null) turnAnimField.set(params, Boolean.FALSE);
                }
            }
            return built;
        });

        xposed.hook(bundle).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object rawBuilt = chain.proceed();
            boolean isWireless = Boolean.TRUE.equals(chain.getArg(0));
            synchronized (stateLock) {
                bundleHookSeen = true;
                wireless = isWireless;
            }
            if (rawBuilt instanceof Bundle built) built.putLong("duration", isWireless ? WIRELESS_MS : WIRED_MS);
            return rawBuilt;
        });

        xposed.hook(handle).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object args = chain.getArg(0);
            if (!(args instanceof Bundle b) || !"charge".equals(b.getString("notifyId"))) return chain.proceed();
            Object self = chain.getThisObject();
            if (self == null) return chain.proceed();
            boolean wasShowing = Boolean.TRUE.equals(showing.get(self));
            long currentShownAt;
            long total;
            synchronized (stateLock) {
                if (!wasShowing && !bundleHookSeen) {
                    // Fallback if ART static-method trampoline fixup bypassed structBundleForCharge.
                    // Stock wireless puts 10_000L (wired puts 5_000L), and cachedPlugged gives exact type.
                    int plugged;
                    synchronized (POWER_CACHE_LOCK) {
                        plugged = cachedPlugged;
                    }
                    wireless = detectWirelessFromFallback(b.getLong("duration", 0L), plugged);
                }
                total = wireless ? WIRELESS_MS : WIRED_MS;
                currentShownAt = shownAt;
            }
            if (!wasShowing) {
                invalidatePowerCache();
            }
            if (wasShowing && currentShownAt > 0L) {
                // HyperOS computes islandTimeout = duration / 1000 (integer seconds), and treats
                // 0 as "+5 seconds" (delayDeleted(key, 5L)); keep a >= 1000 ms floor so it never
                // truncates to 0 and accidentally extends the island.
                b.putLong("duration", computeRemainingDurationMs(total, currentShownAt, SystemClock.elapsedRealtime()));
            } else if (!wasShowing) {
                b.putLong("duration", total);
            }
            Object result = chain.proceed();
            // HyperOS may call twice within a few ms before marking the island as showing:
            // debounce rapid back-to-back calls, while allowing a prompt replug to restart cleanly.
            Object rawCtx = context.get(self);
            boolean interactive = isInteractive(rawCtx instanceof Context c ? c : null);
            long now = SystemClock.elapsedRealtime();
            boolean shouldSchedule = false;
            synchronized (stateLock) {
                if (!wasShowing && (shownAt == 0L || !ticking || now - shownAt > DUPLICATE_DEBOUNCE_MS)) {
                    ownerRef = new WeakReference<>(self);
                    shownAt = now;
                    ticking = interactive;
                    shouldSchedule = interactive;
                    if (!interactive) {
                        status = null;
                        percent = null;
                    }
                } else if (wasShowing && interactive && !ticking && shownAt > 0L && (total - (now - shownAt)) >= TICK_MS) {
                    ownerRef = new WeakReference<>(self);
                    ticking = true;
                    shouldSchedule = true;
                }
            }
            if (shouldSchedule) {
                main.removeCallbacks(tickTask);
                main.postDelayed(tickTask, TICK_MS);
            } else if (!interactive) {
                main.removeCallbacks(tickTask);
            }
            return result;
        });
        // structBundleForCharge (static) and structModelForCharge/handleDeviceNotification (final)
        // can be inlined by Android 16/17 ART into their same-class and inner-listener callers.
        for (Method m : listener.getDeclaredMethods()) {
            String n = m.getName();
            if ("startAnimationForChargeNumber".equals(n)
                    || "setStatus".equals(n)
                    || "onIslandStateChanged".equals(n)) {
                try { xposed.deoptimize(m); } catch (Throwable ignored) { }
            }
        }
        deoptimizeUpdateListeners(listener, loader);
    }

    private void deoptimizeUpdateListeners(Class<?> listener, ClassLoader loader) {
        boolean foundAnim = false;
        boolean foundBattery = false;
        try {
            for (Class<?> inner : listener.getDeclaredClasses()) {
                if (ValueAnimator.AnimatorUpdateListener.class.isAssignableFrom(inner)) {
                    try {
                        xposed.deoptimize(inner.getDeclaredMethod("onAnimationUpdate", ValueAnimator.class));
                        foundAnim = true;
                    } catch (Throwable ignored) { }
                }
                if (inner.getName().contains("BatteryListener")) {
                    for (Method m : inner.getDeclaredMethods()) {
                        if ("onRefreshBatteryInfo".equals(m.getName())) {
                            try {
                                xposed.deoptimize(m);
                                foundBattery = true;
                            } catch (Throwable ignored) { }
                        }
                    }
                }
            }
        } catch (Throwable ignored) { }
        if (!foundAnim && loader != null) {
            try {
                Class<?> animListener = Class.forName(LISTENER + "$startAnimationForChargeNumber$1", false, loader);
                xposed.deoptimize(animListener.getDeclaredMethod("onAnimationUpdate", ValueAnimator.class));
            } catch (Throwable ignored) { }
        }
        if (!foundBattery && loader != null) {
            try {
                Class<?> batteryListener = Class.forName(LISTENER + "$initBatteryListener$1", false, loader);
                for (Method m : batteryListener.getDeclaredMethods()) {
                    if ("onRefreshBatteryInfo".equals(m.getName())) {
                        try { xposed.deoptimize(m); } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }
        }
    }

    private static boolean isInteractive(Context ctx) {
        PowerManager powerManager = ctx == null ? null : ctx.getSystemService(PowerManager.class);
        return powerManager == null || powerManager.isInteractive();
    }

    private void pauseTicking() {
        synchronized (stateLock) {
            ticking = false;
        }
        main.removeCallbacks(tickTask);
    }

    private void stopTicking() {
        synchronized (stateLock) {
            ticking = false;
            shownAt = 0L;
            status = null;
            percent = null;
        }
        main.removeCallbacks(tickTask);
    }

    /** Refreshes the power while the island is up, within its own display time. */
    private void tick() {
        try {
            Object owner;
            boolean isWireless;
            long currentShownAt;
            String currentPercent;
            int currentMode;
            Object currentStatus;
            synchronized (stateLock) {
                if (!ticking) return;
                owner = ownerRef == null ? null : ownerRef.get();
                isWireless = wireless;
                currentShownAt = shownAt;
                currentPercent = percent;
                currentMode = mode;
                currentStatus = status;
            }
            if (owner == null || !Boolean.TRUE.equals(showing.get(owner))) {
                stopTicking();
                return;
            }
            Object rawCtx = context.get(owner);
            Context ctx = rawCtx instanceof Context c ? c : null;
            if (!isInteractive(ctx)) {
                pauseTicking();
                return;
            }
            long remaining = (isWireless ? WIRELESS_MS : WIRED_MS) - (SystemClock.elapsedRealtime() - currentShownAt);
            if (remaining < TICK_MS) {
                stopTicking();
                return;
            }
            // HyperOS's own percentage animation refreshes the island itself while it runs.
            Object currentAnimator = animator == null ? null : animator.get(owner);
            boolean animRunning = currentAnimator instanceof Animator a
                    ? a.isRunning()
                    : currentAnimator != null;
            if (!animRunning && currentPercent != null && currentStatus != null) {
                Object refreshed = model.invoke(owner, currentPercent, currentMode, currentStatus);
                if (refreshed != null) {
                    // Each update restarts HyperOS's timer: give it only the time that is left.
                    Object receiver = Modifier.isStatic(bundle.getModifiers()) ? null : owner;
                    Object rawArgs = bundle.invoke(receiver, isWireless);
                    if (rawArgs instanceof Bundle args) {
                        args.putLong("duration", remaining);
                        handle.invoke(owner, args, refreshed);
                    }
                }
            }
            boolean keepTicking;
            synchronized (stateLock) {
                keepTicking = ticking;
            }
            if (keepTicking) {
                main.removeCallbacks(tickTask);
                main.postDelayed(tickTask, TICK_MS);
            }
        } catch (Throwable t) {
            stopTicking();
            Log.w(TAG, "Charge island: live power stopped", t);
        }
    }

    /** Computes remaining island duration with a >= 1000 ms floor so duration/1000 never becomes 0. */
    static long computeRemainingDurationMs(long totalMs, long shownAtMs, long nowMs) {
        long elapsed = Math.max(0L, nowMs - shownAtMs);
        long remaining = totalMs - elapsed;
        return Math.max(1_000L, remaining);
    }

    /** Fallback wireless detection when structBundleForCharge was not observed. */
    static boolean detectWirelessFromFallback(long stockDurationMs, int pluggedExtra) {
        if (pluggedExtra == BatteryManager.BATTERY_PLUGGED_WIRELESS) return true;
        if (pluggedExtra > 0) return false;
        return stockDurationMs >= STOCK_WIRELESS_MS;
    }

    static boolean isPowerCacheFresh(long cachedAtMs, long nowMs) {
        return cachedAtMs >= 0L && nowMs >= cachedAtMs && (nowMs - cachedAtMs) < POWER_CACHE_TTL_MS;
    }

    static void invalidatePowerCache() {
        synchronized (POWER_CACHE_LOCK) {
            powerCachedAtMs = -1L;
            cachedPower = null;
            cachedPlugged = 0;
        }
    }

    /** Power into the battery as "27 W" or "8.4 W", or null when unreadable or out of range. */
    static String power(Context context) {
        if (context == null) return null;
        long now = SystemClock.elapsedRealtime();
        synchronized (POWER_CACHE_LOCK) {
            if (isPowerCacheFresh(powerCachedAtMs, now)) {
                return cachedPower;
            }
        }
        String formatted = null;
        int plugged = 0;
        try {
            BatteryManager battery = context.getSystemService(BatteryManager.class);
            if (battery != null) {
                Intent sticky = context.registerReceiver(null, BatteryFilter.INSTANCE);
                if (sticky != null) {
                    int status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
                    plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                    if (status == BatteryManager.BATTERY_STATUS_CHARGING && plugged > 0) {
                        int rawCurrent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                        int milliVolts = sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                        formatted = formatPower(rawCurrent, milliVolts);
                    }
                }
            }
        } catch (Throwable ignored) {
            formatted = null;
        }
        synchronized (POWER_CACHE_LOCK) {
            cachedPower = formatted;
            cachedPlugged = plugged;
            powerCachedAtMs = now;
        }
        return formatted;
    }

    /** Pure calculation helper: converts raw kernel current (µA) and voltage (mV) to display watts. */
    static String formatPower(int rawCurrent, int milliVolts) {
        if (rawCurrent == Integer.MIN_VALUE || rawCurrent == 0 || milliVolts <= 0) return null;
        long microAmps = Math.abs((long) rawCurrent);
        // Android's BATTERY_PROPERTY_CURRENT_NOW is in microamperes (µA). Reject tiny (< 20 mA)
        // trickle or transition readings instead of rescaling them into fake ~65 W spikes.
        if (microAmps < 20_000L) return null;
        double watts = (microAmps / 1e6) * (milliVolts / 1e3);
        if (watts < 0.5 || watts > 300.0) return null;
        return String.format(Locale.US, watts >= 10.0 ? "%.0f W" : "%.1f W", watts);
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(owner.getName() + "." + name);
    }
}

package io.github.leekin2.xnotify;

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
    private static final long WIRED_MS = 10_000, WIRELESS_MS = 15_000, TICK_MS = 1_000, DUPLICATE_DEBOUNCE_MS = 500;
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
        Class<?> listener = Class.forName(LISTENER, false, loader);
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
            String nextPercent = (String) chain.getArg(0);
            int nextMode = chain.getArg(1) instanceof Integer i ? i : 0;
            Object nextStatus = chain.getArg(2);
            synchronized (stateLock) {
                if (self != null) ownerRef = new WeakReference<>(self);
                percent = nextPercent;
                mode = nextMode;
                status = nextStatus;
            }
            Context ctx = self == null ? null : (Context) context.get(self);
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
            Bundle built = (Bundle) chain.proceed();
            boolean isWireless = Boolean.TRUE.equals(chain.getArg(0));
            synchronized (stateLock) {
                bundleHookSeen = true;
                wireless = isWireless;
            }
            if (built != null) built.putLong("duration", isWireless ? WIRELESS_MS : WIRED_MS);
            return built;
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
                    wireless = b.getLong("duration", 0L) >= WIRELESS_MS;
                }
                total = wireless ? WIRELESS_MS : WIRED_MS;
                currentShownAt = shownAt;
            }
            if (wasShowing && currentShownAt > 0L) {
                // HyperOS refreshes a showing island on every battery change and restarts its
                // timer each time: give it only what is left, so the island still leaves on time.
                long remaining = total - (SystemClock.elapsedRealtime() - currentShownAt);
                b.putLong("duration", Math.max(300L, remaining));
            } else if (!wasShowing) {
                b.putLong("duration", total);
            }
            Object result = chain.proceed();
            // HyperOS may call twice within a few ms before marking the island as showing:
            // debounce rapid back-to-back calls, while allowing a prompt replug to restart cleanly.
            boolean interactive = isInteractive((Context) context.get(self));
            long now = SystemClock.elapsedRealtime();
            boolean shouldSchedule = false;
            synchronized (stateLock) {
                if (!wasShowing && (shownAt == 0L || !ticking || now - shownAt > DUPLICATE_DEBOUNCE_MS)) {
                    ownerRef = new WeakReference<>(self);
                    shownAt = now;
                    ticking = interactive;
                    shouldSchedule = interactive;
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
            Context ctx = (Context) context.get(owner);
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
            if (currentAnimator == null && currentPercent != null && currentStatus != null) {
                Object refreshed = model.invoke(owner, currentPercent, currentMode, currentStatus);
                if (refreshed != null) {
                    // Each update restarts HyperOS's timer: give it only the time that is left.
                    Object receiver = Modifier.isStatic(bundle.getModifiers()) ? null : owner;
                    Bundle args = (Bundle) bundle.invoke(receiver, isWireless);
                    if (args != null) {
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

    /** Power into the battery as "27 W" or "8.4 W", or null when unreadable or out of range. */
    static String power(Context context) {
        if (context == null) return null;
        try {
            BatteryManager battery = context.getSystemService(BatteryManager.class);
            if (battery == null) return null;
            Intent sticky = context.registerReceiver(null, BatteryFilter.INSTANCE);
            if (sticky == null) return null;
            int status = sticky.getIntExtra(BatteryManager.EXTRA_STATUS, BatteryManager.BATTERY_STATUS_UNKNOWN);
            int plugged = sticky.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
            if (status != BatteryManager.BATTERY_STATUS_CHARGING || plugged <= 0) return null;
            int rawCurrent = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            int milliVolts = sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
            return formatPower(rawCurrent, milliVolts);
        } catch (Throwable t) {
            return null;
        }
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
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }
}

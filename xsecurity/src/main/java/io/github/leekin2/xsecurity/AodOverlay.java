package io.github.leekin2.xsecurity;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.AlarmManager;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.bluetooth.BluetoothA2dp;
import android.bluetooth.BluetoothDevice;
import android.bluetooth.BluetoothHeadset;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.ColorMatrix;
import android.graphics.ColorMatrixColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.RoundedCorner;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.WindowInsets;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Objects;

/**
 * Extras drawn on the always-on display, as in kashi's HyperOS AOD mod: an edge glow when a
 * notification arrives, the charging state and watts while plugged in, and the song playing.
 * They sit in one layer over the AOD and move a little at every time update, against burn-in.
 * Written anew.
 */
final class AodOverlay {
    static final int[] GLOW_COLORS = {0xFF3D8BFF, 0xFF22D3EE, 0xFF34D399, 0xFF6366F1, 0xFFFB923C,
            0xFFF472B6, 0xFFA855F7, 0xFFEF4444, 0xFF14B8A6, 0xFFFACC15};
    private static final String TAG = "xsecurity.aod.overlay";
    private static volatile IntentFilter batteryFilter;
    private static volatile Paint grayPaint;

    private static IntentFilter batteryFilter() {
        IntentFilter f = batteryFilter;
        if (f == null) { f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED); batteryFilter = f; }
        return f;
    }

    private static Paint grayPaint() {
        Paint p = grayPaint;
        if (p == null) {
            p = new Paint();
            ColorMatrix cm = new ColorMatrix();
            cm.setSaturation(0f);
            p.setColorFilter(new ColorMatrixColorFilter(cm));
            grayPaint = p;
        }
        return p;
    }
    private static volatile WeakReference<Layer> keyguardLayer;
    private static volatile WeakReference<Layer> aodLayer;
    /** The lock screen clock's bottom as System UI computes it, without the kits. */
    static volatile int clockBase = -1;
    /** Room the lock screen kits take under the clock; the notifications start below it. */
    static volatile int kitsExtra;
    /** The PIN/pattern screen is up (or coming): the kits step aside for it. */
    static volatile boolean bouncer;
    /** Sent by XApps' kit picker; System UI's copy of the settings does not change by itself. */
    static final String ACTION_KITS = "io.github.leekin2.xapps.LOCK_KITS";
    static final String KITS_PERMISSION = "io.github.leekin2.xapps.permission.LOCK_KITS";
    static volatile List<String> liveOrder;
    static volatile Boolean liveOnAod, liveHideNotif;
    static volatile Integer liveY;
    static volatile Integer liveChargingPos;
    static volatile Integer liveGlowColor;
    static volatile Integer liveNowPlayingStyle;
    static volatile Boolean liveEnabled;
    static volatile String liveCells;
    static volatile String liveStyles;
    /** The lock screen's clock style as last read; null where this system does not tell it. */
    private static volatile String lockStyleKey;

    // Cached reflection handles for hot-path queries.
    private static volatile Method notifGetService;
    private static volatile Method notifGetActive;
    private static volatile boolean notifReflectionFailed;
    private static volatile Method sysPropGet;
    private static volatile boolean sysPropFailed;
    private static volatile Method aodGetHost;
    private static volatile Method aodGetNotifDatas;
    private static volatile Method hostRequestWakelock;
    private static volatile Method clockGetBottom;
    private static volatile Method clockInjectorGetImpl;
    private static volatile Class<?> clockInjectorClass;
    private static volatile boolean clockInjectorFailed;
    private static volatile int lastAodNotifCount = -1;
    private static volatile long wakelockUntilMs;
    private static final int GRAY_TAG_KEY = 0x6B617368;
    private static final int ATTACH_TASK_TAG = 0x6B617369;
    static final long AOD_MINUTE_TICK_DEDUP_MS = 20_000L;

    /**
     * The AOD hears every minute twice (handleUpdateTime and ACTION_TIME_TICK); one refresh is enough.
     * A new minute always counts, also right after the AOD appeared. The keyguard layer is untouched.
     */
    static boolean shouldRunMinuteTick(boolean keyguard, long nowElapsedMs, long lastTickElapsedMs,
            long nowMinute, long lastTickMinute) {
        if (keyguard || lastTickElapsedMs == Long.MIN_VALUE || nowMinute != lastTickMinute) return true;
        long delta = nowElapsedMs - lastTickElapsedMs;
        return delta < 0L || delta >= AOD_MINUTE_TICK_DEDUP_MS;
    }

    /** True when the lock screen is rendered on a tablet in landscape (two-column clock/notification layout). */
    static boolean isTabletLandscape(boolean isTablet, int width, int height) {
        return isTablet && width > 0 && height > 0 && width > height;
    }

    /**
     * Computes left margin for lock screen kits on landscape tablets so kits align cleanly under
     * the left clock column instead of straddling the center divider between clock and notifications.
     * Returns -1 on phones, portrait tablets, and AOD so centered layout is preserved untouched.
     */
    static int computeTabletLandscapeLeftMargin(boolean keyguard, boolean isTablet,
            int screenWidth, int screenHeight, int kitsWidth, int clockCenterX, int edgePad) {
        if (!keyguard || !isTabletLandscape(isTablet, screenWidth, screenHeight)) return -1;
        int pad = Math.max(0, edgePad);
        int half = screenWidth / 2;
        int w = Math.max(0, kitsWidth);
        int center = (clockCenterX > pad && clockCenterX < Math.round(screenWidth * 0.48f))
                ? clockCenterX
                : (half / 2);
        int maxLeft = Math.max(pad, half - w - pad);
        int desired = center - (w / 2);
        return Math.max(pad, Math.min(desired, maxLeft));
    }

    /**
     * Computes vertical top margin (px) for lock screen and AOD kits.
     * When chosenYPermille > 0, honors the user's explicit position freely (including above autoTop)
     * clamped safely inside [6% of screenHeight, 90% of screenHeight - kitsHeight].
     */
    static int computeKitsTop(int screenHeight, int autoTop, int kitsHeight, int chosenYPermille) {
        if (screenHeight <= 0) return 0;
        int minTop = Math.round(screenHeight * 0.06f);
        int maxTop = Math.max(minTop, Math.round(screenHeight * 0.90f) - Math.max(0, kitsHeight));
        int desired = chosenYPermille > 0
                ? Math.round(screenHeight * Math.min(900, chosenYPermille) / 1000f)
                : autoTop;
        return Math.max(minTop, Math.min(desired, maxTop));
    }

    /** {@link #dodgeFodTop} for this phone's sensor; the lock screen, the AOD and the editor place kits alike. */
    static int clearOfFingerprint(int top, int kitsHeight, int screenHeight, int originY, int pad) {
        Layer.ensureFodLoaded();
        int[] xy = Layer.fodXy, wh = Layer.fodWh;
        return xy == null || wh == null ? top
                : dodgeFodTop(top, kitsHeight, screenHeight, xy[1] - originY, wh[1], pad);
    }

    /**
     * Shifts lock/AOD kits out of the under-display fingerprint sensor box when they overlap it.
     * Prefers moving cleanly above the sensor (clamped >= minTop), or below it if no room above.
     */
    static int dodgeFodTop(int top, int kitsHeight, int screenHeight, int fodY, int fodH, int pad) {
        if (screenHeight <= 0 || fodY <= 0 || fodH <= 0) return top;
        int h = Math.max(0, kitsHeight);
        int minTop = Math.round(screenHeight * 0.06f);
        int maxTop = Math.max(minTop, Math.round(screenHeight * 0.90f) - h);
        int safePad = Math.max(0, pad);
        int fodTop = fodY - safePad;
        int fodBottom = fodY + fodH + safePad;
        if (top < fodBottom && top + h > fodTop) {
            int above = fodTop - h;
            if (above >= minTop) return above;
            int below = fodBottom;
            if (below <= maxTop) return below;
            return Math.max(minTop, Math.min(above, maxTop));
        }
        return top;
    }

    /**
     * Keeps lock screen kits clear of visible notification cards or collapsed notification pills.
     * In Auto mode (autoMode=true), keeps kits above cardTop (without crossing above autoTop).
     * In Explicit mode (autoMode=false, y > 0), shifts kits clear only when [top, top+h] intersects
     * [cardTop, cardBottom], preserving the user's chosen height whenever there is no collision.
     */
    static int avoidNotificationOverlap(int top, int kitsHeight, int autoTop, int screenHeight,
            int gap, int cardTop, int cardBottom, boolean autoMode) {
        if (cardTop < 0 || screenHeight <= 0) return top;
        int h = Math.max(0, kitsHeight);
        int g = Math.max(0, gap);
        if (autoMode) {
            if (top + h + g > cardTop) {
                return Math.max(autoTop, cardTop - g - h);
            }
            return top;
        }
        int bottom = cardBottom > cardTop ? cardBottom : cardTop + h;
        if (top < bottom + g && top + h + g > cardTop) {
            int minTop = Math.round(screenHeight * 0.06f);
            // If user placed kits below the clock (top >= autoTop), never shove them up onto the clock.
            int floor = (autoTop > 0 && top >= autoTop) ? Math.max(minTop, autoTop) : minTop;
            int above = cardTop - g - h;
            if (above >= floor) return above;
            int below = bottom + g;
            int maxTop = Math.max(minTop, Math.round(screenHeight * 0.90f) - h);
            if (below <= maxTop) return below;
            if (above >= minTop && autoTop <= 0) return above;
        }
        return top;
    }

    /** Returns true when a keyguard layer should defer doze overlays to an actively visible AODView layer. */
    static boolean shouldDeferToAodLayer(boolean isKeyguard, boolean aodAttached, boolean aodShown,
            int aodW, int aodH, float aodAlpha) {
        return isKeyguard && aodAttached && aodShown && aodW > 0 && aodH > 0 && aodAlpha > 0.05f;
    }

    /**
     * Filters idle ACTION_BATTERY_CHANGED jitter during Doze: when unplugged and neither plugged state
     * nor battery level changed, returns false so we skip refresh() and requestDrawWakelock().
     */
    static boolean shouldHandleBatteryChange(int level, int plugged, int status,
            int lastLevel, int lastPlugged, int lastStatus) {
        if (plugged != lastPlugged) return true;
        if (level != lastLevel) return true;
        if (plugged == 0) return false;
        return status != lastStatus || plugged != 0;
    }

    /** Returns true when a new draw wakelock extends meaningfully beyond the active window. */
    static boolean shouldRequestWakelock(long nowMs, long durationMs, long activeUntilMs) {
        if (durationMs <= 0L) return false;
        return (nowMs + durationMs) > (activeUntilMs + 250L);
    }

    /**
     * Computes charging wattage from Android BATTERY_PROPERTY_CURRENT_NOW (µA) and voltage (mV or µV).
     * Rejects < 20,000 µA (20 mA) trickle/noise near 99–100% so it never spikes as false high wattage.
     */
    static double computeWatts(long rawCurrent, int voltage) {
        if (rawCurrent == Long.MIN_VALUE || rawCurrent == Integer.MIN_VALUE || rawCurrent == 0L || voltage <= 0) {
            return 0.0;
        }
        long absCurrent = Math.abs(rawCurrent);
        if (absCurrent < 20_000L) return 0.0;
        double amps = absCurrent / 1_000_000.0;
        double volts = voltage > 100_000 ? voltage / 1_000_000.0 : voltage / 1000.0;
        double watts = amps * volts;
        return Double.isFinite(watts) ? watts : 0.0;
    }

    private static void applyGrayscale(View aodView) {
        if (aodView == null) return;
        boolean want = Features.enabled(Features.AOD_GRAYSCALE);
        boolean active = Boolean.TRUE.equals(aodView.getTag(GRAY_TAG_KEY));
        if (want && !active) {
            aodView.setLayerType(View.LAYER_TYPE_HARDWARE, grayPaint());
            aodView.setTag(GRAY_TAG_KEY, Boolean.TRUE);
        } else if (!want && active) {
            aodView.setLayerType(View.LAYER_TYPE_NONE, null);
            aodView.setTag(GRAY_TAG_KEY, Boolean.FALSE);
        }
    }

    private static void requestDrawWakelock(ViewGroup aodView, long durationMs, String tag) {
        if (aodView == null) return;
        long now = SystemClock.uptimeMillis();
        if (!shouldRequestWakelock(now, durationMs, wakelockUntilMs)) return;
        try {
            Method getHost = aodGetHost;
            if (getHost == null || !getHost.getDeclaringClass().isInstance(aodView)) {
                getHost = aodView.getClass().getMethod("getHost");
                getHost.setAccessible(true);
                aodGetHost = getHost;
            }
            Object host = getHost.invoke(aodView);
            if (host == null) return;
            Method req = hostRequestWakelock;
            if (req == null || !req.getDeclaringClass().isInstance(host)) {
                req = host.getClass().getMethod("requestDrawWakelock", long.class, String.class);
                req.setAccessible(true);
                hostRequestWakelock = req;
            }
            req.invoke(host, durationMs, tag);
            wakelockUntilMs = now + durationMs;
        } catch (Throwable ignored) { }
    }

    private static int readAodNotifCount(ViewGroup aodView) {
        if (aodView == null) return -1;
        try {
            Method m = aodGetNotifDatas;
            if (m == null || !m.getDeclaringClass().isInstance(aodView)) {
                m = aodView.getClass().getMethod("getNotificationDatas");
                m.setAccessible(true);
                aodGetNotifDatas = m;
            }
            Object res = m.invoke(aodView);
            if (res instanceof Collection<?>) return ((Collection<?>) res).size();
        } catch (Throwable ignored) { }
        return -1;
    }

    /** The kits switch: the live value from XApps when it changed since System UI started. */
    static boolean kitsOn() {
        Boolean live = liveEnabled;
        return live != null ? live : Features.enabled(Features.AOD_KITS);
    }

    private final Hooks hooks;
    private final ClassLoader loader;

    AodOverlay(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() throws Throwable {
        readKitAppearance();
        Class<?> view = Class.forName("com.miui.aod.AODView", false, loader);
        Method attach = view.getDeclaredMethod("onAttachedToWindow");
        Method time = view.getDeclaredMethod("handleUpdateTime");
        hooks.install(attach, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (self instanceof ViewGroup) {
                ViewGroup aodView = (ViewGroup) self;
                Object oldTask = aodView.getTag(ATTACH_TASK_TAG);
                if (oldTask instanceof Runnable) aodView.removeCallbacks((Runnable) oldTask);
                Runnable attachTask = () -> {
                    aodView.setTag(ATTACH_TASK_TAG, null);
                    if (!aodView.isAttachedToWindow()) return;
                    try {
                        lastAodNotifCount = readAodNotifCount(aodView);
                        applyGrayscale(aodView);
                        boolean added = layerOf(aodView) == null;
                        layer(aodView, false);
                        if (added) hooks.info("AOD overlay attached");
                    } catch (Throwable t) { hooks.error("AOD overlay", t); }
                };
                aodView.setTag(ATTACH_TASK_TAG, attachTask);
                aodView.post(attachTask);
            }
            return result;
        });
        try {
            Method detach = view.getDeclaredMethod("onDetachedFromWindow");
            hooks.install(detach, chain -> {
                Object self = chain.getThisObject();
                if (self instanceof ViewGroup) {
                    ViewGroup aodView = (ViewGroup) self;
                    Object pending = aodView.getTag(ATTACH_TASK_TAG);
                    if (pending instanceof Runnable) {
                        aodView.removeCallbacks((Runnable) pending);
                        aodView.setTag(ATTACH_TASK_TAG, null);
                    }
                    lastAodNotifCount = -1;
                    wakelockUntilMs = 0L;
                }
                return chain.proceed();
            });
        } catch (NoSuchMethodException ignored) { }
        hooks.install(time, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (self instanceof ViewGroup) {
                ViewGroup aodView = (ViewGroup) self;
                try {
                    applyGrayscale(aodView);
                    Layer l = layerOf(aodView);
                    if (l != null) l.refreshOnMinuteTick();
                    // Keep stock HyperOS AOD StepWidget fresh every minute during Doze when CN Mi Health is absent.
                    if (Features.enabled(Features.AOD_ALL) && !AodHooks.hasStockHealthProvider(aodView.getContext())) {
                        AodHooks.refreshStepLiveData(loader, false);
                    }
                } catch (Throwable t) { hooks.error("AOD overlay refresh", t); }
            }
            return result;
        });
        if (Features.enabled(Features.AOD_GLOW)) {
            try {
                Method notify = view.getDeclaredMethod("scheduleNotificationAnimation");
                hooks.install(notify, chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    try {
                        ViewGroup aodView = self instanceof ViewGroup ? (ViewGroup) self : null;
                        int count = readAodNotifCount(aodView);
                        boolean shouldPulse = true;
                        if (count >= 0) {
                            int prev = lastAodNotifCount;
                            shouldPulse = prev < 0 ? count > 0 : count > prev;
                            lastAodNotifCount = count;
                        }
                        if (!shouldPulse) return result;
                        if (aodView != null) requestDrawWakelock(aodView, 3400L, "XAodGlow");
                        Layer l = aodView != null ? layerOf(aodView) : null;
                        if (l != null && l.isAttachedToWindow() && l.getWidth() > 0 && l.getHeight() > 0) l.glow();
                        WeakReference<Layer> ref = keyguardLayer;
                        Layer kg = ref == null ? null : ref.get();
                        if (kg != null && kg != l && kg.isAttachedToWindow() && kg.isShown()
                                && kg.getWidth() > 0 && kg.getHeight() > 0) {
                            kg.glow();
                        }
                    } catch (Throwable t) { hooks.error("AOD glow", t); }
                    return result;
                });
            } catch (Throwable t) {
                hooks.error("AOD glow hook unavailable", t);
            }
        }
    }

    private static void readKitAppearance() {
        SharedPreferences prefs = Features.preferences();
        LockKits.grid = LockKits.Grid.read(prefs == null ? null : prefs.getString(Features.AOD_KITS_GRID, null));
        LockKits.square = Features.flag(Features.AOD_KITS_SQUARE, false);
    }

    private static Layer layerOf(ViewGroup aod) {
        View v = aod.findViewWithTag(TAG);
        return v instanceof Layer ? (Layer) v : null;
    }

    /**
     * For System UI's full-screen AOD and lock screen: HyperOS keeps the lock screen
     * (HyperOSKeyguardRootView) visible in doze while AodView stays 0x0 and transparent.
     */
    static void installKeyguard(Hooks hooks, ClassLoader systemUi) throws Throwable {
        readKitAppearance();
        boolean fallbackRoot = false;
        Class<?> view;
        try {
            view = Class.forName("com.android.keyguard.widget.HyperOSKeyguardRootView", false, systemUi);
        } catch (ClassNotFoundException missing) {
            view = Class.forName("com.android.keyguard.clock.KeyguardClockContainer", false, systemUi);
            fallbackRoot = true;
        }
        Method setVis = view.getDeclaredMethod("setVisibility", int.class);
        // The notifications on the lock screen start at the clock's bottom: with kits under the
        // clock, they start below the kits instead (as in kashi's lock screen kits).
        try {
            Class<?> clock = Class.forName("com.android.keyguard.clock.KeyguardClockContainer", false, systemUi);
            Method bottom = clock.getDeclaredMethod("getClockBottom");
            if (bottom.getReturnType() == int.class) hooks.install(bottom, chain -> {
                Object result = chain.proceed();
                if (!(result instanceof Integer)) return result;
                int base = (Integer) result;
                if (base > 0) clockBase = base;
                return base > 0 ? base + kitsExtra : base;
            });
            try {
                hooks.install(clock.getDeclaredMethod("addClockView"), chain -> {
                    Object result = chain.proceed();
                    WeakReference<Layer> ref = keyguardLayer;
                    Layer l = ref == null ? null : ref.get();
                    if (l != null && l.isAttachedToWindow()) l.onClockAdded();
                    return result;
                });
            } catch (NoSuchMethodException ignored) { }
        } catch (Throwable t) { hooks.error("lock screen kits: clock position unavailable", t); }
        try {
            Class<?> manager = Class.forName("com.android.systemui.statusbar.phone.StatusBarKeyguardViewManager", false, systemUi);
            Method update = manager.getDeclaredMethod("updateStates");
            Method showing = manager.getDeclaredMethod("primaryBouncerIsOrWillBeShowing");
            showing.setAccessible(true);
            if (showing.getReturnType() == boolean.class) hooks.install(update, chain -> {
                Object result = chain.proceed();
                try {
                    boolean now = Boolean.TRUE.equals(showing.invoke(chain.getThisObject()));
                    if (now != bouncer) {
                        bouncer = now;
                        WeakReference<Layer> ref = keyguardLayer;
                        Layer l = ref == null ? null : ref.get();
                        if (l != null && l.isAttachedToWindow()) {
                            if (Looper.myLooper() == Looper.getMainLooper()) l.refreshLockKits(false);
                            else l.post(() -> l.refreshLockKits(false));
                        }
                    }
                } catch (Throwable ignored) { }
                return result;
            });
        } catch (Throwable t) { hooks.error("lock screen kits: PIN screen state unavailable", t); }
        hooks.install(setVis, chain -> {
            Object result = chain.proceed();
            if (Integer.valueOf(View.VISIBLE).equals(chain.getArg(0)) && chain.getThisObject() instanceof ViewGroup) {
                attachToKeyguardRoot(hooks, (ViewGroup) chain.getThisObject());
            }
            return result;
        });
        try {
            Method attach = view.getDeclaredMethod("onAttachedToWindow");
            hooks.install(attach, chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof ViewGroup) {
                    ViewGroup root = (ViewGroup) chain.getThisObject();
                    root.post(() -> {
                        if (root.isAttachedToWindow() && root.getVisibility() == View.VISIBLE) {
                            attachToKeyguardRoot(hooks, root);
                        }
                    });
                }
                return result;
            });
        } catch (NoSuchMethodException ignored) { }
        if (fallbackRoot) {
            try {
                Method addClock = view.getDeclaredMethod("addClockView");
                hooks.install(addClock, chain -> {
                    Object result = chain.proceed();
                    if (chain.getThisObject() instanceof ViewGroup) {
                        ViewGroup root = (ViewGroup) chain.getThisObject();
                        if (root.isAttachedToWindow() && root.getVisibility() == View.VISIBLE) {
                            attachToKeyguardRoot(hooks, root);
                        }
                    }
                    return result;
                });
            } catch (NoSuchMethodException ignored) { }
        }
    }

    private static void attachToKeyguardRoot(Hooks hooks, ViewGroup root) {
        try {
            boolean added = layerOf(root) == null;
            Layer l = layer(root, true);
            keyguardLayer = new WeakReference<>(l);
            if (added) {
                root.post(() -> hooks.info("full screen AOD overlay on " + root.getClass().getSimpleName()
                        + " " + root.getWidth() + "x" + root.getHeight() + " shown=" + root.isShown()));
            }
        } catch (Throwable t) { hooks.error("full screen AOD overlay", t); }
    }

    private static Layer layer(ViewGroup aod, boolean keyguard) {
        Layer layer = layerOf(aod);
        if (layer == null) {
            layer = new Layer(aod.getContext(), keyguard);
            layer.setId(View.generateViewId());
            layer.setTag(TAG);
            aod.addView(layer, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            layer.fitTo(aod.getWidth(), aod.getHeight());
        } else {
            int count = aod.getChildCount();
            if (count > 0 && aod.getChildAt(count - 1) != layer) {
                layer.bringToFront();
            }
        }
        if (!keyguard) aodLayer = new WeakReference<>(layer);
        layer.refresh(false, false);
        return layer;
    }

    /** One full-screen layer: glow drawn on the canvas, text rows at the bottom. */
    static final class Layer extends FrameLayout {
        private static final long MIN_FILL_INTERVAL_MS = 5000L;
        private static final long NEGATIVE_LOOKUP_TTL_MS = 2000L;
        private static final float[] GLOW_WIDTHS_DP = {18f, 10f, 4.5f};
        private static final float[] GLOW_ALPHAS = {0.20f, 0.45f, 1.0f};

        /** The lock screen's layer (not the AOD plugin's): it carries the lock screen kits. */
        final boolean keyguard;
        private final float dp;
        private final int rowPadH;
        private final Paint glowPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF bounds = new RectF();
        private final int[] tmpLoc = new int[2];
        private final LinearLayout bottom;
        private final TextView playing;
        private final LinearLayout kits;
        private final TextView charging;
        private final LinearLayout lockKits;
        private final StatusGlyphDrawable boltGlyph;
        private final StatusGlyphDrawable noteGlyph;
        private float glow;
        private int lastGlowColor = Integer.MIN_VALUE;
        private ValueAnimator pulse;
        private int shift;
        private String shownKits = "";
        private KitLayout activeLayout;
        private String activeStyleKey;
        private WeakReference<View> miuiClockView = new WeakReference<>(null);
        private long miuiClockSearchAt;
        private long lastFillAt;
        private long lastMinuteTickElapsedMs = Long.MIN_VALUE;
        private long lastTickMinute;
        private long lastBatteryEventAt;
        private int lastBatteryLevel = Integer.MIN_VALUE;
        private int lastBatteryPlugged = Integer.MIN_VALUE;
        private int lastBatteryStatus = Integer.MIN_VALUE;
        private WeakReference<ViewGroup> parentRef = new WeakReference<>(null);
        private int pendingFitW, pendingFitH;
        private int pendingDodgeMargin;
        private Bitmap lastArtBitmap;
        private String lastSongKey;
        private MediaSessionManager.OnActiveSessionsChangedListener mediaListener;
        private MediaController activeMediaController;
        private final MediaController.Callback mediaCallback = new MediaController.Callback() {
            @Override public void onPlaybackStateChanged(PlaybackState state) { scheduleMediaRefresh(); }
            @Override public void onMetadataChanged(MediaMetadata metadata) { scheduleMediaRefresh(); }
            @Override public void onSessionDestroyed() { scheduleMediaRefresh(); }
        };

        private final View.OnLayoutChangeListener parentFollow =
                (v, l, t, r, b, ol, ot, or, ob) -> fitTo(r - l, b - t);
        private final Runnable fitTask = () -> {
            if (!isAttachedToWindow()) return;
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp == null || pendingFitW <= 0 || pendingFitH <= 0) return;
            if (lp.width != pendingFitW || lp.height != pendingFitH) {
                lp.width = pendingFitW;
                lp.height = pendingFitH;
                setLayoutParams(lp);
            }
        };
        private final Runnable placeTask = this::placeLockKits;
        private final Runnable dodgeTask = () -> dodgeFingerprint(pendingDodgeMargin);
        private final Runnable mediaRefreshTask = this::runMediaRefresh;
        private final Runnable stepRefreshTask = this::runStepRefresh;

        private void runMediaRefresh() {
            if (!isAttachedToWindow() || !isShown()) return;
            try { refresh(false, false); } catch (Throwable ignored) { }
        }

        void refreshOnMinuteTick() {
            long now = SystemClock.elapsedRealtime();
            long minute = System.currentTimeMillis() / 60_000L;
            if (!shouldRunMinuteTick(keyguard, now, lastMinuteTickElapsedMs, minute, lastTickMinute)) return;
            lastMinuteTickElapsedMs = now;
            lastTickMinute = minute;
            refresh(true, true);
        }

        private void runStepRefresh() {
            if (!isAttachedToWindow() || !isShown()) return;
            if (lockKits.getVisibility() == VISIBLE) {
                if (!keyguard && getParent() instanceof ViewGroup) {
                    requestDrawWakelock((ViewGroup) getParent(), 600L, "XAodSteps");
                }
                try { refreshLockKits(true); } catch (Throwable ignored) { }
            }
        }

        Layer(Context context, boolean keyguard) {
            super(context);
            this.keyguard = keyguard;
            this.dp = getResources().getDisplayMetrics().density;
            this.rowPadH = (int) (24 * dp);
            setWillNotDraw(false);
            setClickable(false);
            glowPaint.setStyle(Paint.Style.STROKE);
            glowPaint.setStrokeWidth(5 * dp);
            updateGlowColor();

            bottom = new LinearLayout(context);
            bottom.setOrientation(LinearLayout.VERTICAL);
            bottom.setGravity(Gravity.CENTER_HORIZONTAL);
            int glyphPx = Math.max(1, Math.round(13 * dp));
            boltGlyph = new StatusGlyphDrawable(StatusGlyphDrawable.BOLT, dp, 0xCCFFFFFF);
            boltGlyph.setBounds(0, 0, glyphPx, glyphPx);
            noteGlyph = new StatusGlyphDrawable(StatusGlyphDrawable.NOTE, dp, 0xCCFFFFFF);
            noteGlyph.setBounds(0, 0, glyphPx, glyphPx);
            playing = row(context, rowPadH);
            charging = row(context, rowPadH);
            charging.setCompoundDrawables(boltGlyph, null, null, null);
            charging.setCompoundDrawablePadding(Math.round(5 * dp));
            kits = new LinearLayout(context);
            kits.setOrientation(LinearLayout.HORIZONTAL);
            kits.setGravity(Gravity.CENTER);
            kits.setVisibility(GONE);
            LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            kp.bottomMargin = (int) (10 * dp);
            bottom.addView(kits, kp);
            bottom.addView(playing, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            bottom.addView(charging, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
            lp.bottomMargin = Math.round(chargingPosDp() * dp);
            addView(bottom, lp);

            lockKits = new LinearLayout(context);
            lockKits.setOrientation(LinearLayout.VERTICAL);
            lockKits.setVisibility(GONE);
            addView(lockKits, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        }

        private static int chargingPosDp() {
            Integer live = liveChargingPos;
            int raw = live != null ? live : Features.intValue(Features.AOD_CHARGING_POS, 120);
            return Math.max(40, Math.min(320, raw));
        }

        private void updateGlowColor() {
            Integer live = liveGlowColor;
            int raw = live != null ? live : Features.intValue(Features.AOD_GLOW_COLOR, 0);
            int idx = Math.max(0, Math.min(GLOW_COLORS.length - 1, raw));
            int color = GLOW_COLORS[idx];
            if (color != lastGlowColor) {
                lastGlowColor = color;
                glowPaint.setColor(color);
            }
        }

        /**
         * The lock screen root is a ConstraintLayout, where MATCH_PARENT without constraints
         * measures to 0 wide. Follow the parent's pixel size instead, which every parent honours.
         */
        void fitTo(int width, int height) {
            if (width <= 0 || height <= 0) return;
            ViewGroup.LayoutParams lp = getLayoutParams();
            if (lp == null || (lp.width == width && lp.height == height)) return;
            pendingFitW = width;
            pendingFitH = height;
            removeCallbacks(fitTask);
            post(fitTask);
        }

        private boolean isScreenOn(Context context) {
            try {
                PowerManager pm = context.getSystemService(PowerManager.class);
                return pm == null || pm.isInteractive();
            } catch (Throwable t) {
                return true;
            }
        }

        private boolean isAodLayerActive() {
            if (!keyguard) return false;
            WeakReference<Layer> ref = aodLayer;
            Layer aod = ref == null ? null : ref.get();
            if (aod == null || aod == this) return false;
            return shouldDeferToAodLayer(true, aod.isAttachedToWindow(), aod.isShown(),
                    aod.getWidth(), aod.getHeight(), aod.getAlpha());
        }

        /**
         * Lock screen kits under the clock: on the lock screen, and on the AOD only when chosen;
         * hidden while notifications show if chosen. Rebuilt only when the chosen kits change.
         */
        void refreshLockKits(boolean forceFill) {
            if (!kitsOn() || bouncer) { hideLockKits(); return; }
            Context context = getContext();
            Boolean onAod = liveOnAod;
            boolean aodToo = onAod != null ? onAod : Features.flag(Features.AOD_KITS_ON_AOD, false);
            boolean show;
            if (keyguard) {
                // Only while locked: the unlocked notification shade shows the same clock.
                try {
                    KeyguardManager km = context.getSystemService(KeyguardManager.class);
                    if (km != null && !km.isKeyguardLocked()) { hideLockKits(); return; }
                } catch (Throwable ignored) { }
                boolean awake = isScreenOn(context);
                if (!awake && isAodLayerActive()) { hideLockKits(); return; }
                show = awake || aodToo;
            } else {
                // The AOD app's own screen: kits only when chosen for the AOD.
                show = aodToo;
            }
            // "Hide while notifications show": the cards the lock screen really draws (the AOD
            // app's own screen asks the notification service instead).
            if (show && hideWithNotifications() && (keyguard ? visibleCards() > 0 : hasNotifications(context))) show = false;
            List<String> live = liveOrder;
            List<String> order = LockKits.filterSupported(context, live != null ? live : LockKits.stored(Features.preferences()));
            if (!show || order.isEmpty()) { hideLockKits(); return; }
            int generalY = liveY != null ? liveY : Features.intValue(Features.AOD_KITS_Y, 0);
            String styleKey = readStyleKey();
            String styles = currentStylesText();
            // An AOD clock with a style of its own goes by the lock screen's place, as before.
            String followed = KitLayout.recordKey(styles, lockStyleKey != null, styleKey, lockStyleKey);
            KitLayout resolved = KitLayout.resolve(order, LockKits.grid, generalY,
                    currentCellsText(), styles, followed);
            activeLayout = resolved;
            activeStyleKey = styleKey;
            String key = resolved.grid.name() + ":" + LockKits.square + ":"
                    + KitLayout.writeCells(resolved.cells) + ":" + String.join(",", order);
            long now = SystemClock.uptimeMillis();
            if (!key.equals(shownKits) || lockKits.getChildCount() == 0) {
                LockKits.build(context, lockKits, order, resolved, false);
                shownKits = key;
                lastFillAt = now;
            } else if (forceFill || now - lastFillAt >= MIN_FILL_INTERVAL_MS) {
                List<LockKits.Kit> views = new ArrayList<>();
                collectKits(lockKits, views);
                LockKits.fillKits(context, views, false);
                lastFillAt = now;
            }
            int prevKitsVis = lockKits.getVisibility();
            lockKits.setVisibility(VISIBLE);
            if (!keyguard && prevKitsVis != VISIBLE && getParent() instanceof ViewGroup) {
                requestDrawWakelock((ViewGroup) getParent(), 600L, "XAodKits");
            }
            removeCallbacks(placeTask);
            post(placeTask);
        }

        private boolean hideWithNotifications() {
            Boolean live = liveHideNotif;
            return live != null ? live : Features.flag(Features.AOD_KITS_HIDE_NOTIF, false);
        }

        /** How many notification, media, or zen cards the lock screen shows now. */
        private int visibleCards() {
            if (!(getParent() instanceof ViewGroup)) return 0;
            ViewGroup parent = (ViewGroup) getParent();
            View stack = stack(parent);
            int count = 0;
            if (stack instanceof ViewGroup && stack.isShown()) {
                ViewGroup list = (ViewGroup) stack;
                for (int i = 0; i < list.getChildCount(); i++) {
                    View card = list.getChildAt(i);
                    if (isLockObstruction(card)) count++;
                }
            }
            if (count == 0 && hasLockMediaOrZen(parent.getRootView())) count = 1;
            return count;
        }

        private static boolean isLockObstruction(View card) {
            if (card == null || card.getVisibility() != VISIBLE || card.getAlpha() < 0.05f || card.getHeight() <= 0) {
                return false;
            }
            String name = card.getClass().getName();
            return name.endsWith("ExpandableNotificationRow")
                    || name.endsWith("MediaContainerView")
                    || name.endsWith("UniqueObjectHostView")
                    || name.endsWith("MiuiMediaHeaderView")
                    || name.endsWith("MediaScrollView");
        }

        private boolean hasLockMediaOrZen(View v) {
            if (v == null || v == this || v.getVisibility() != VISIBLE || v.getAlpha() < 0.05f) return false;
            if (v.getHeight() > Math.round(24 * dp)) {
                String cls = v.getClass().getName();
                if (cls.endsWith("MiuiMediaHeaderView") || cls.endsWith("MediaScrollView")
                        || cls.endsWith("UniqueObjectHostView")) {
                    return true;
                }
                if (v.getId() != View.NO_ID) {
                    try {
                        String idName = v.getResources().getResourceEntryName(v.getId());
                        if ("keyguard_media_container".equals(idName) || "zen_view".equals(idName)
                                || ("notification_count_view".equals(idName) && v.getWidth() > 0)) {
                            return true;
                        }
                    } catch (Throwable ignored) { }
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    if (hasLockMediaOrZen(g.getChildAt(i))) return true;
                }
            }
            return false;
        }

        private void hideLockKits() {
            removeCallbacks(placeTask);
            lockKits.setVisibility(GONE);
            // Only the lock screen's own layer owns the notifications' offset.
            if (keyguard) setExtra(0);
        }

        /** Tells System UI the notifications' new start (it lays them out again on root layout). */
        private void setExtra(int extra) {
            if (kitsExtra == extra) return;
            kitsExtra = extra;
            if (getParent() instanceof View) ((View) getParent()).requestLayout();
        }

        /** Redraws every kit (the shape changed). */
        private static void invalidateKits(View v) {
            if (v instanceof LockKits.Kit) { v.invalidate(); return; }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) invalidateKits(g.getChildAt(i));
            }
        }

        private static void collectKits(View v, List<LockKits.Kit> out) {
            if (v instanceof LockKits.Kit) { out.add((LockKits.Kit) v); return; }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) collectKits(g.getChildAt(i), out);
            }
        }

        /** Just below the lock screen clock (the lowest visible clock view in the top half). */
        private void placeLockKits() {
            if (!isAttachedToWindow() || !(getParent() instanceof ViewGroup)) return;
            if (!(lockKits.getLayoutParams() instanceof LayoutParams)) return;
            ViewGroup root = (ViewGroup) getParent();
            int width = getWidth() > 0 ? getWidth() : root.getWidth();
            int height = getHeight() > 0 ? getHeight() : root.getHeight();
            if (height <= 0) return;
            getLocationInWindow(tmpLoc);
            int originX = tmpLoc[0];
            int originY = tmpLoc[1];
            int[] bottomFound = {-1};
            findClockBottom(root, height / 2 + originY, height, bottomFound);
            int gap = Math.round(14 * dp);
            int base = keyguard ? clockBase : -1;
            if (base <= 0 && keyguard) {
                base = readClockContainerBottom();
                if (base > 0) clockBase = base;
            }
            // Below whichever is lower: where System UI starts the notifications, or the clock's
            // own drawn bottom (big clock styles draw past the value System UI reports).
            int seen = bottomFound[0] > 0 ? bottomFound[0] - originY : -1;
            int auto = Math.max(base, seen) > 0 ? Math.max(base, seen) + gap : Math.round(height * 0.32f);
            // Measure kits height on both Lock Screen and AOD so clamping above the bottom tenth works everywhere.
            int h = 0;
            int kitsW = 0;
            boolean tabletLand = keyguard && isTabletLandscape(DeviceCapabilities.isTablet(), width, height);
            int measureWidth = tabletLand ? Math.max(1, width / 2) : (width > 0 ? width : height);
            if (lockKits.getVisibility() == VISIBLE) {
                lockKits.measure(MeasureSpec.makeMeasureSpec(measureWidth, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                h = lockKits.getMeasuredHeight();
                kitsW = lockKits.getMeasuredWidth();
            }
            int clockCenterX = -1;
            if (tabletLand) {
                View clock = resolveClockContainer();
                if (clock != null && clock.isAttachedToWindow() && clock.getWidth() > 0) {
                    clock.getLocationInWindow(tmpLoc);
                    clockCenterX = (tmpLoc[0] - originX) + clock.getWidth() / 2;
                }
            }
            int leftMargin = computeTabletLandscapeLeftMargin(keyguard, DeviceCapabilities.isTablet(),
                    width, height, kitsW, clockCenterX, Math.round(16 * dp));
            int wantGravity = leftMargin >= 0 ? (Gravity.TOP | Gravity.LEFT) : (Gravity.TOP | Gravity.CENTER_HORIZONTAL);
            int wantLeft = Math.max(0, leftMargin);
            // User-chosen vertical offset (0 = Auto under clock; 60..900 = explicit permille, applies on BOTH Lock Screen & AOD).
            KitLayout resolved = activeLayout;
            Integer chosenY = liveY;
            int y = resolved != null ? resolved.y : (chosenY != null ? chosenY : Features.intValue(Features.AOD_KITS_Y, 0));
            int top = computeKitsTop(height, auto, h, y);
            int extra = 0;
            int[] cardBounds = null;
            if (keyguard && lockKits.getVisibility() == VISIBLE) {
                // High on the screen, notifications move down below the kits; on two-column landscape
                // tablets notifications sit in the right column and do not collide with the left clock column.
                if (!tabletLand) {
                    if (top + h + gap <= height * 0.75f) extra = pushFor(top + h + gap, base, h, gap);
                    cardBounds = firstCardBounds(root, originY);
                    if (cardBounds != null) {
                        top = avoidNotificationOverlap(top, h, auto, height, gap, cardBounds[0], cardBounds[1], y <= 0);
                    }
                }
            }
            // Never overlap the under-display fingerprint circle on either Lock Screen or AOD.
            if (lockKits.getVisibility() == VISIBLE) {
                top = clearOfFingerprint(top, h, height, originY, Math.round(24 * dp));
                if (keyguard && cardBounds != null) {
                    top = avoidNotificationOverlap(top, h, auto, height, gap, cardBounds[0], cardBounds[1], y <= 0);
                }
            }
            LayoutParams lp = (LayoutParams) lockKits.getLayoutParams();
            // A few pixels of drift from the cards' own animations do not move the kits.
            boolean moved = Math.abs(lp.topMargin - top) > Math.round(2 * dp)
                    || lp.gravity != wantGravity
                    || lp.leftMargin != wantLeft;
            if (moved) {
                lp.gravity = wantGravity;
                lp.leftMargin = wantLeft;
                lp.topMargin = top;
                lockKits.setLayoutParams(lp);
            }
            if (!keyguard && moved && lockKits.getVisibility() == VISIBLE) {
                requestDrawWakelock(root, 600L, "XAodKits");
            }
            if (keyguard && Log.isLoggable("XAodKits", Log.DEBUG)) {
                Log.d("XAodKits", "top=" + top + " h=" + lockKits.getMeasuredHeight() + " realH=" + lockKits.getHeight()
                        + " base=" + base + " seen=" + seen + " card=" + (cardBounds != null ? cardBounds[0] : -1)
                        + " extra=" + kitsExtra + "->" + extra + " H=" + height);
            }
            if (keyguard) setExtra(lockKits.getVisibility() == VISIBLE ? extra : 0);
        }

        private static int pushFor(int end, int base, int h, int gap) {
            return base > 0 ? Math.max(0, end - base) : h + 2 * gap;
        }

        private WeakReference<View> watchedStack = new WeakReference<>(null);
        private WeakReference<View> watchedNumState = new WeakReference<>(null);
        private WeakReference<View> clockView = new WeakReference<>(null);
        private long clockSearchAt;
        private long stackSearchAt;
        private long numStateSearchAt;
        private long placedAt;
        private Boolean hadCards;
        private boolean trailing;

        /** The lock screen's clock was made again, perhaps in another style. */
        void onClockAdded() {
            post(() -> {
                if (!isAttachedToWindow()) return;
                miuiClockSearchAt = 0L;
                try { refreshLockKits(false); } catch (Throwable ignored) { }
            });
        }

        /** The style of the clock shown here, or null when it is not one of the lock screen styles. */
        private String readStyleKey() {
            if (!keyguard) {
                ViewParent aod = getParent();
                return aod instanceof View ? LockKits.clockStyleKey(resolveMiuiClockView((View) aod)) : null;
            }
            View container = resolveClockContainer();
            String key = LockKits.clockStyleKey(container);
            if (key == null) key = LockKits.clockStyleKey(resolveMiuiClockView(container));
            // Without a clock for a moment (it is being made again) the last style still counts.
            if (key == null) return lockStyleKey;
            lockStyleKey = key;
            return key;
        }

        private static String currentCellsText() {
            String live = liveCells;
            if (live != null) return live;
            SharedPreferences p = Features.preferences();
            if (p == null) return "";
            try {
                String v = p.getString(Features.AOD_KITS_CELLS, "");
                return v == null ? "" : v;
            } catch (Throwable ignored) {
                return "";
            }
        }

        private static String currentStylesText() {
            String live = liveStyles;
            if (live != null) return live;
            SharedPreferences p = Features.preferences();
            if (p == null) return "";
            try {
                String v = p.getString(Features.AOD_KITS_STYLES, "");
                return v == null ? "" : v;
            } catch (Throwable ignored) {
                return "";
            }
        }

        /** The visible MiuiClockView under {@code root}; searched at most every two seconds. */
        private View resolveMiuiClockView(View root) {
            View cached = miuiClockView.get();
            boolean attached = cached != null && cached.isAttachedToWindow();
            if (attached && cached.getVisibility() == VISIBLE) return cached;
            long now = SystemClock.uptimeMillis();
            if (root != null && now - miuiClockSearchAt >= NEGATIVE_LOOKUP_TTL_MS) {
                miuiClockSearchAt = now;
                View found = findVisibleMiuiClock(root);
                if (found != null) {
                    miuiClockView = new WeakReference<>(found);
                    return found;
                }
            }
            // Hidden for a moment, and no other clock took its place.
            return attached ? cached : null;
        }

        private static boolean isMiuiClockView(View v) {
            if (v == null) return false;
            for (Class<?> c = v.getClass(); c != null && c != View.class && c != Object.class; c = c.getSuperclass()) {
                if ("com.miui.clock.MiuiClockView".equals(c.getName())) return true;
            }
            return false;
        }

        private static View findVisibleMiuiClock(View root) {
            if (root == null || root.getVisibility() != VISIBLE) return null;
            if (isMiuiClockView(root)) return root;
            if (root instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) root;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View found = findVisibleMiuiClock(g.getChildAt(i));
                    if (found != null) return found;
                }
            }
            return null;
        }

        private View resolveClockContainer() {
            View clock = clockView.get();
            if (clock != null && clock.isAttachedToWindow()) return clock;
            long now = SystemClock.uptimeMillis();
            if (now - clockSearchAt < NEGATIVE_LOOKUP_TTL_MS) return null;
            clockSearchAt = now;
            View root = getRootView();
            clock = findByName(root, "KeyguardClockContainer");
            if (clock == null && root != null) {
                try {
                    int id = getResources().getIdentifier("miui_keyguard_clock_container", "id", getContext().getPackageName());
                    if (id > 0) clock = root.findViewById(id);
                } catch (Throwable ignored) { }
            }
            if (clock == null) {
                clock = findClockViaInjector(getContext());
            }
            clockView = new WeakReference<>(clock);
            return clock;
        }

        static final String[] INTERFACES_IMPL_MANAGERS = {
                "com.miui.systemui.interfacesmanager.InterfacesImplManager",
                "com.miui.interfaces.InterfacesImplManager"
        };

        static boolean isPermanentClockInjectorFailure(Throwable failure) {
            return failure instanceof ClassNotFoundException || failure instanceof NoSuchMethodException;
        }

        static Class<?> resolveInterfacesImplManager(ClassLoader cl) throws ClassNotFoundException {
            ClassNotFoundException last = null;
            for (String name : INTERFACES_IMPL_MANAGERS) {
                try {
                    return Class.forName(name, false, cl);
                } catch (ClassNotFoundException e) {
                    last = e;
                }
            }
            throw last != null ? last : new ClassNotFoundException(INTERFACES_IMPL_MANAGERS[0]);
        }

        private static View findClockViaInjector(Context context) {
            if (clockInjectorFailed || context == null) return null;
            try {
                Method getImpl = clockInjectorGetImpl;
                Class<?> inj = clockInjectorClass;
                if (getImpl == null || inj == null) {
                    ClassLoader cl = context.getClassLoader();
                    Class<?> mgr = resolveInterfacesImplManager(cl);
                    inj = Class.forName("com.android.keyguard.injector.KeyguardClockInjector", false, cl);
                    getImpl = mgr.getMethod("getImpl", Class.class);
                    getImpl.setAccessible(true);
                    clockInjectorClass = inj;
                    clockInjectorGetImpl = getImpl;
                }
                Object instance = getImpl.invoke(null, inj);
                if (instance == null) return null;
                for (String fieldName : new String[] {"keyguardClockView", "mKeyguardClockView"}) {
                    try {
                        Field f = inj.getDeclaredField(fieldName);
                        f.setAccessible(true);
                        Object v = f.get(instance);
                        if (v instanceof View) return (View) v;
                    } catch (NoSuchFieldException ignored) { }
                }
            } catch (Throwable failure) {
                if (isPermanentClockInjectorFailure(failure)) {
                    clockInjectorFailed = true;
                }
            }
            return null;
        }

        private int readClockContainerBottom() {
            View clock = resolveClockContainer();
            if (clock == null) return -1;
            try {
                Method m = clockGetBottom;
                if (m == null) {
                    m = clock.getClass().getMethod("getClockBottom");
                    m.setAccessible(true);
                    clockGetBottom = m;
                }
                Object r = m.invoke(clock);
                if (r instanceof Integer && (Integer) r > 0) {
                    int reported = (Integer) r;
                    int raw = reported - kitsExtra;
                    return raw > 0 ? raw : reported;
                }
            } catch (Throwable ignored) { }
            return -1;
        }

        /**
         * How visible the lock screen clock is now: it fades out when the shade comes down over
         * the lock screen, and the kits fade with it.
         */
        private float clockAlpha() {
            View clock = resolveClockContainer();
            if (clock == null || clock == getParent()) return 1f;
            float alpha = 1f;
            for (View v = clock; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
                if (v.getVisibility() != VISIBLE) return 0f;
                alpha *= v.getAlpha();
            }
            return alpha;
        }

        /** Cards come and go without a layout of this view: look again at most twice a second. */
        private final ViewTreeObserver.OnPreDrawListener follow = () -> {
            if (!Layer.this.keyguard || !isShown() || !kitsOn()) return true;
            boolean shown = Layer.this.lockKits.getVisibility() == VISIBLE;
            if (shown) {
                try {
                    float alpha = clockAlpha();
                    if (Math.abs(Layer.this.lockKits.getAlpha() - alpha) > 0.01f) Layer.this.lockKits.setAlpha(alpha);
                } catch (Throwable ignored) { }
            }
            if (!shown && !hideWithNotifications()) return true;
            long now = SystemClock.uptimeMillis();
            if (now - placedAt <= 500) {
                // One more look once the window ends, so the last frame of an animation counts.
                if (!Layer.this.trailing) {
                    Layer.this.trailing = true;
                    postDelayed(Layer.this.again, Math.max(16L, 500 - (now - placedAt) + 16));
                }
                return true;
            }
            placedAt = now;
            post(Layer.this.check);
            return true;
        };

        private final Runnable again = () -> {
            trailing = false;
            if (!Layer.this.keyguard || !kitsOn() || !isAttachedToWindow()) return;
            placedAt = SystemClock.uptimeMillis();
            Layer.this.check.run();
        };

        /** Runs from a posted callback inside System UI, so nothing may escape it. */
        private final Runnable check = () -> {
            try {
                if (!Layer.this.keyguard || !kitsOn() || !isAttachedToWindow()) return;
                if (hideWithNotifications()) {
                    boolean has = visibleCards() > 0;
                    if (hadCards == null || hadCards != has) {
                        hadCards = has;
                        refreshLockKits(false);
                        return;
                    }
                }
                if (Layer.this.lockKits.getVisibility() == VISIBLE) {
                    if (!Objects.equals(readStyleKey(), activeStyleKey)) {
                        refreshLockKits(false);
                        return;
                    }
                    placeLockKits();
                }
            } catch (Throwable t) {
                Log.w("XAod", "Lock kits check failed", t);
            }
        };

        /**
         * The top of the first notification card shown below the kits' own top (in this view's
         * coordinates), or -1.
         */
        private View stack(ViewGroup root) {
            View stack = watchedStack.get();
            if (stack == null || !stack.isAttachedToWindow()) {
                long now = SystemClock.uptimeMillis();
                if (now - stackSearchAt < NEGATIVE_LOOKUP_TTL_MS) return null;
                stackSearchAt = now;
                stack = findByName(root.getRootView(), "NotificationStackScrollLayout");
                watchedStack = new WeakReference<>(stack);
            }
            return stack;
        }

        private View numStateView(ViewGroup root) {
            View v = watchedNumState.get();
            if (v == null || !v.isAttachedToWindow()) {
                long now = SystemClock.uptimeMillis();
                if (now - numStateSearchAt < NEGATIVE_LOOKUP_TTL_MS) return null;
                numStateSearchAt = now;
                v = findByName(root.getRootView(), "NotificationNumStateView");
                watchedNumState = new WeakReference<>(v);
            }
            return v;
        }

        private static boolean hasVisibleNonZeroChild(View view) {
            if (!(view instanceof ViewGroup)) return view != null && view.getWidth() > 0 && view.getHeight() > 0;
            ViewGroup g = (ViewGroup) view;
            for (int i = 0; i < g.getChildCount(); i++) {
                View c = g.getChildAt(i);
                if (c != null && c.getVisibility() == VISIBLE && c.getAlpha() >= 0.05f
                        && c.getWidth() > 0 && c.getHeight() > 0) {
                    return true;
                }
            }
            return false;
        }

        private final int[] tmpCardBounds = new int[2];

        private int[] firstCardBounds(ViewGroup root, int originY) {
            int bestTop = -1;
            int bestBottom = -1;
            View stack = stack(root);
            if (stack instanceof ViewGroup && stack.isShown()) {
                ViewGroup list = (ViewGroup) stack;
                for (int i = 0; i < list.getChildCount(); i++) {
                    View card = list.getChildAt(i);
                    if (!isLockObstruction(card)) continue;
                    card.getLocationInWindow(tmpLoc);
                    int top = tmpLoc[1] - originY;
                    int bot = top + card.getHeight();
                    if (bestTop < 0 || top < bestTop) {
                        bestTop = top;
                        bestBottom = bot;
                    }
                }
            }
            View numState = numStateView(root);
            if (numState != null && numState.isShown() && numState.getVisibility() == VISIBLE
                    && numState.getAlpha() >= 0.05f && numState.getWidth() > 0 && numState.getHeight() > 0
                    && hasVisibleNonZeroChild(numState)) {
                numState.getLocationInWindow(tmpLoc);
                int top = tmpLoc[1] - originY;
                int bot = top + numState.getHeight();
                if (bestTop < 0 || top < bestTop) {
                    bestTop = top;
                    bestBottom = bot;
                }
            }
            if (bestTop < 0) return null;
            tmpCardBounds[0] = bestTop;
            tmpCardBounds[1] = bestBottom;
            return tmpCardBounds;
        }

        private static View findByName(View v, String simpleName) {
            if (v == null) return null;
            if (v.getClass().getName().endsWith(simpleName)) return v;
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View found = findByName(g.getChildAt(i), simpleName);
                    if (found != null) return found;
                }
            }
            return null;
        }

        private void findClockBottom(View v, int limit, int screenHeight, int[] bottom) {
            if (v == null || v == this || v.getVisibility() != VISIBLE || v.getAlpha() <= 0.01f) return;
            int vh = v.getHeight();
            int maxClockHeight = Math.min(limit, Math.round(screenHeight * 0.7f));
            if (vh > 60 && vh < maxClockHeight) {
                String name = v.getClass().getName().toLowerCase(Locale.ROOT);
                boolean isClock = name.contains("clock");
                if (!isClock && v.getId() != View.NO_ID) {
                    try {
                        isClock = v.getResources().getResourceEntryName(v.getId()).toLowerCase(Locale.ROOT).contains("clock");
                    } catch (Throwable ignored) { }
                }
                if (isClock) {
                    v.getLocationInWindow(tmpLoc);
                    int b = tmpLoc[1] + vh;
                    if (tmpLoc[1] < limit && b > bottom[0] && b < limit + vh) bottom[0] = b;
                }
            }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) findClockBottom(g.getChildAt(i), limit, screenHeight, bottom);
            }
        }

        /** Whether the lock screen has notifications a person would see (clearable ones). */
        private static boolean hasNotifications(Context context) {
            if (notifReflectionFailed) return false;
            try {
                Method getService = notifGetService;
                if (getService == null) {
                    getService = NotificationManager.class.getMethod("getService");
                    getService.setAccessible(true);
                    notifGetService = getService;
                }
                Object service = getService.invoke(null);
                if (service == null) return false;
                Method getActive = notifGetActive;
                if (getActive == null) {
                    getActive = service.getClass().getMethod("getActiveNotificationsWithAttribution", String.class, String.class);
                    getActive.setAccessible(true);
                    notifGetActive = getActive;
                }
                Object list = getActive.invoke(service, context.getPackageName(), null);
                if (!(list instanceof StatusBarNotification[])) return false;
                for (StatusBarNotification sbn : (StatusBarNotification[]) list) {
                    if (sbn != null && sbn.isClearable() && !sbn.isOngoing()) return true;
                }
            } catch (NoSuchMethodException e) {
                notifReflectionFailed = true;
            } catch (Throwable ignored) { }
            return false;
        }

        private static TextView row(Context context, int padH) {
            TextView t = new TextView(context);
            t.setTextColor(0xCCFFFFFF);
            t.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            t.setGravity(Gravity.CENTER);
            t.setSingleLine(true);
            t.setEllipsize(TextUtils.TruncateAt.END);
            t.setPadding(padH, 0, padH, 0);
            t.setVisibility(GONE);
            return t;
        }

        private BroadcastReceiver ticks, kitChanges;
        private WeakReference<ViewTreeObserver> registeredVto = new WeakReference<>(null);
        private boolean preDrawRegistered;

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (getParent() instanceof ViewGroup) {
                ViewGroup parent = (ViewGroup) getParent();
                parent.removeOnLayoutChangeListener(parentFollow);
                parent.addOnLayoutChangeListener(parentFollow);
                parentRef = new WeakReference<>(parent);
                fitTo(parent.getWidth(), parent.getHeight());
            }
            if (ticks != null) {
                try { getContext().unregisterReceiver(ticks); } catch (Throwable ignored) { }
                ticks = null;
            }
            ticks = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (i == null || !isAttachedToWindow()) return;
                    String action = i.getAction();
                    if (Intent.ACTION_USER_PRESENT.equals(action)) {
                        lastAodNotifCount = -1;
                        cancelGlow();
                        if (keyguard) {
                            hideLockKits();
                            bottom.setVisibility(GONE);
                            charging.setVisibility(GONE);
                            playing.setVisibility(GONE);
                            clearSongArt();
                        }
                        return;
                    }
                    boolean timeTick = Intent.ACTION_TIME_TICK.equals(action);
                    boolean batteryChanged = Intent.ACTION_BATTERY_CHANGED.equals(action);
                    if (batteryChanged) {
                        if (!isShown()) return;
                        if (keyguard && isScreenOn(getContext()) && !kitsOn()) return;
                        int rawLevel = i.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                        int scale = Math.max(1, i.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
                        int level = rawLevel < 0 ? -1 : Math.max(0, Math.min(100, rawLevel * 100 / scale));
                        int plugged = i.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0);
                        int status = i.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
                        if (!shouldHandleBatteryChange(level, plugged, status,
                                lastBatteryLevel, lastBatteryPlugged, lastBatteryStatus)) {
                            return;
                        }
                        long now = SystemClock.uptimeMillis();
                        boolean stateFlip = (plugged != lastBatteryPlugged) || (level != lastBatteryLevel);
                        if (!stateFlip && now - lastBatteryEventAt < 4000L) return;
                        lastBatteryLevel = level;
                        lastBatteryPlugged = plugged;
                        lastBatteryStatus = status;
                        lastBatteryEventAt = now;
                        try { refresh(false, false); } catch (Throwable ignored) { }
                        return;
                    }
                    if ((Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_SCREEN_OFF.equals(action)) && !isShown()) {
                        if (lockKits.getVisibility() == VISIBLE) {
                            try { refreshLockKits(false); } catch (Throwable ignored) { }
                        }
                        if (keyguard && Intent.ACTION_SCREEN_ON.equals(action) && bottom.getVisibility() == VISIBLE) {
                            bottom.setVisibility(GONE);
                            charging.setVisibility(GONE);
                            playing.setVisibility(GONE);
                            clearSongArt();
                        }
                        return;
                    }
                    if (Intent.ACTION_DATE_CHANGED.equals(action)) {
                        LockKits.onDateChanged(getContext());
                        if (isShown()) {
                            try { refresh(true, true); } catch (Throwable ignored) { }
                        }
                        return;
                    }
                    // Ignore ticks, alarms, DND, power, and Bluetooth broadcasts while unlocked and hidden.
                    if (!isShown()) return;
                    try {
                        if (timeTick) refreshOnMinuteTick();
                        else refresh(false, true);
                    } catch (Throwable ignored) { }
                }
            };
            // System broadcasts only: they reach a receiver that is not exported.
            IntentFilter filter = new IntentFilter(Intent.ACTION_TIME_TICK);
            filter.addAction(Intent.ACTION_DATE_CHANGED);
            filter.addAction(Intent.ACTION_TIME_CHANGED);
            filter.addAction(Intent.ACTION_TIMEZONE_CHANGED);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            if (Features.enabled(Features.AOD_CHARGING) || kitsOn()) {
                filter.addAction(Intent.ACTION_BATTERY_CHANGED);
            }
            filter.addAction(AlarmManager.ACTION_NEXT_ALARM_CLOCK_CHANGED);
            filter.addAction(NotificationManager.ACTION_INTERRUPTION_FILTER_CHANGED);
            filter.addAction(BluetoothDevice.ACTION_ACL_CONNECTED);
            filter.addAction(BluetoothDevice.ACTION_ACL_DISCONNECTED);
            filter.addAction("android.bluetooth.device.action.BATTERY_LEVEL_CHANGED");
            filter.addAction(BluetoothHeadset.ACTION_CONNECTION_STATE_CHANGED);
            filter.addAction(BluetoothA2dp.ACTION_CONNECTION_STATE_CHANGED);
            try { getContext().registerReceiver(ticks, filter, Context.RECEIVER_NOT_EXPORTED); } catch (Throwable ignored) { ticks = null; }
            startMediaWatch();
            LockKits.addStepUpdateListener(stepRefreshTask);
            // Kit changes from XApps' picker and the lock screen editor; only senders holding
            // XApps' signature permission (XApps itself, and the system) get through.
            if (kitChanges != null) {
                try { getContext().unregisterReceiver(kitChanges); } catch (Throwable ignored) { }
                kitChanges = null;
            }
            kitChanges = new BroadcastReceiver() {
                @Override public void onReceive(Context c, Intent i) {
                    if (i == null || !isAttachedToWindow()) return;
                    try {
                        String order = i.getStringExtra("order");
                        if (order != null) {
                            List<String> list = new ArrayList<>();
                            for (String raw : order.split(",")) {
                                String id = raw.trim();
                                if (LockKits.known(id) && !list.contains(id)) list.add(id);
                            }
                            liveOrder = Collections.unmodifiableList(list);
                        }
                        if (i.hasExtra("y")) liveY = Math.max(0, Math.min(900, i.getIntExtra("y", 0)));
                        if (i.hasExtra("charging_pos")) liveChargingPos = Math.max(40, Math.min(320, i.getIntExtra("charging_pos", 120)));
                        if (i.hasExtra("glow_color")) liveGlowColor = Math.max(0, Math.min(GLOW_COLORS.length - 1, i.getIntExtra("glow_color", 0)));
                        if (i.hasExtra("now_playing_style")) liveNowPlayingStyle = Math.max(0, Math.min(2, i.getIntExtra("now_playing_style", 0)));
                        if (i.hasExtra("on_aod")) liveOnAod = i.getBooleanExtra("on_aod", false);
                        if (i.hasExtra("hide_notif")) liveHideNotif = i.getBooleanExtra("hide_notif", false);
                        if (i.hasExtra("enabled")) liveEnabled = i.getBooleanExtra("enabled", false);
                        if (i.hasExtra("grid")) LockKits.grid = LockKits.Grid.read(i.getStringExtra("grid"));
                        if (i.hasExtra("cells")) {
                            String cVal = i.getStringExtra("cells");
                            if (cVal != null && cVal.length() <= 4096) liveCells = cVal;
                        }
                        if (i.hasExtra("styles")) {
                            String sVal = i.getStringExtra("styles");
                            if (sVal != null && sVal.length() <= 4096) liveStyles = sVal;
                        }
                        if (i.getBooleanExtra("y_all", false)) {
                            liveStyles = KitLayout.clearStyles(currentStylesText(), true, false);
                        }
                        if (i.getBooleanExtra("grid_all", false)) {
                            liveStyles = KitLayout.clearStyles(currentStylesText(), false, true);
                            liveCells = "";
                        }
                        if (i.hasExtra("square")) {
                            boolean square = i.getBooleanExtra("square", false);
                            if (square != LockKits.square) {
                                LockKits.square = square;
                                invalidateKits(Layer.this);
                            }
                        }
                        refresh(false, true);
                    } catch (Throwable ignored) { }
                }
            };
            try {
                getContext().registerReceiver(kitChanges, new IntentFilter(ACTION_KITS), KITS_PERMISSION, null, Context.RECEIVER_EXPORTED);
            } catch (Throwable ignored) { kitChanges = null; }
            if (keyguard && !preDrawRegistered) {
                ViewTreeObserver vto = getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.addOnPreDrawListener(follow);
                    registeredVto = new WeakReference<>(vto);
                    preDrawRegistered = true;
                }
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (preDrawRegistered) {
                ViewTreeObserver oldVto = registeredVto.get();
                if (oldVto != null && oldVto.isAlive()) oldVto.removeOnPreDrawListener(follow);
                ViewTreeObserver curVto = getViewTreeObserver();
                if (curVto != null && curVto != oldVto && curVto.isAlive()) curVto.removeOnPreDrawListener(follow);
                registeredVto = new WeakReference<>(null);
                preDrawRegistered = false;
            }
            LockKits.removeStepUpdateListener(stepRefreshTask);
            ViewGroup parent = parentRef.get();
            if (parent != null) parent.removeOnLayoutChangeListener(parentFollow);
            parentRef = new WeakReference<>(null);
            removeCallbacks(again);
            removeCallbacks(check);
            removeCallbacks(fitTask);
            removeCallbacks(placeTask);
            removeCallbacks(mediaRefreshTask);
            removeCallbacks(stepRefreshTask);
            bottom.removeCallbacks(dodgeTask);
            trailing = false;
            cancelGlow();
            stopMediaWatch();
            clearSongArt();
            lastMinuteTickElapsedMs = Long.MIN_VALUE;
            if (!keyguard) lastAodNotifCount = -1;
            if (ticks != null) {
                try { getContext().unregisterReceiver(ticks); } catch (Throwable ignored) { }
                ticks = null;
            }
            if (kitChanges != null) {
                try { getContext().unregisterReceiver(kitChanges); } catch (Throwable ignored) { }
                kitChanges = null;
            }
            if (keyguard) {
                setExtra(0);
                WeakReference<Layer> ref = keyguardLayer;
                if (ref != null && ref.get() == this) keyguardLayer = null;
            } else {
                WeakReference<Layer> ref = aodLayer;
                if (ref != null && ref.get() == this) aodLayer = null;
            }
            super.onDetachedFromWindow();
        }

        /**
         * The rows must never cover the under-display fingerprint sensor (its circle shows on
         * the AOD and lock screen). Xiaomi publishes the sensor box in
         * persist.vendor.sys.fp.fod.location.X_Y and .size.width_height; when the rows at the
         * chosen height would overlap it, they move just below it, or above it if there is no room.
         */
        private static volatile boolean fodLoaded;
        private static int[] fodXy, fodWh;

        private static void ensureFodLoaded() {
            if (!fodLoaded) {
                fodXy = pair(prop("persist.vendor.sys.fp.fod.location.X_Y"));
                fodWh = pair(prop("persist.vendor.sys.fp.fod.size.width_height"));
                fodLoaded = true;
            }
        }

        void dodgeFingerprint(int wantMargin) {
            if (!isAttachedToWindow()) return;
            try {
                int h = bottom.getHeight(), screen = getHeight();
                if (h <= 0 || screen <= 0 || !(bottom.getLayoutParams() instanceof LayoutParams)) return;
                ensureFodLoaded();
                int[] xy = fodXy, wh = fodWh;
                int margin = wantMargin;
                if (xy != null && wh != null) {
                    int pad = Math.round(24 * dp);
                    int fodTop = xy[1] - pad, fodBottom = xy[1] + wh[1] + pad;
                    int top = screen - wantMargin - h, bot = screen - wantMargin;
                    if (top < fodBottom && bot > fodTop) {
                        int below = screen - fodBottom - h;
                        margin = below >= pad ? below : Math.max(0, screen - fodTop);
                    }
                }
                LayoutParams lp = (LayoutParams) bottom.getLayoutParams();
                if (lp.bottomMargin != margin) {
                    lp.bottomMargin = margin;
                    bottom.setLayoutParams(lp);
                }
            } catch (Throwable ignored) {
            }
        }

        private static String prop(String key) {
            if (sysPropFailed) return null;
            try {
                Method m = sysPropGet;
                if (m == null) {
                    m = Class.forName("android.os.SystemProperties").getMethod("get", String.class);
                    m.setAccessible(true);
                    sysPropGet = m;
                }
                Object val = m.invoke(null, key);
                return val instanceof String ? (String) val : null;
            } catch (ClassNotFoundException | NoSuchMethodException e) {
                sysPropFailed = true;
                return null;
            } catch (Throwable t) {
                return null;
            }
        }

        private static int[] pair(String value) {
            if (value == null) return null;
            String[] p = value.split(",");
            if (p.length != 2) return null;
            try { return new int[] {Integer.parseInt(p[0].trim()), Integer.parseInt(p[1].trim())}; }
            catch (NumberFormatException e) { return null; }
        }

        private void startMediaWatch() {
            if (!Features.enabled(Features.AOD_NOW_PLAYING) || mediaListener != null) return;
            try {
                Context host = LockKits.hostApplicationContext(getContext());
                MediaSessionManager msm = host == null ? null : host.getSystemService(MediaSessionManager.class);
                if (msm == null) return;
                mediaListener = controllers -> {
                    attachActiveController(controllers);
                    scheduleMediaRefresh();
                };
                msm.addOnActiveSessionsChangedListener(mediaListener, null);
                attachActiveController(msm.getActiveSessions(null));
            } catch (Throwable ignored) {
                mediaListener = null;
            }
        }

        private void stopMediaWatch() {
            if (activeMediaController != null) {
                try { activeMediaController.unregisterCallback(mediaCallback); } catch (Throwable ignored) { }
                activeMediaController = null;
            }
            if (mediaListener != null) {
                try {
                    Context host = LockKits.hostApplicationContext(getContext());
                    MediaSessionManager msm = host == null ? null : host.getSystemService(MediaSessionManager.class);
                    if (msm != null) msm.removeOnActiveSessionsChangedListener(mediaListener);
                } catch (Throwable ignored) { }
                mediaListener = null;
            }
        }

        private void attachActiveController(List<MediaController> controllers) {
            MediaController picked = null;
            if (controllers != null) {
                for (MediaController c : controllers) {
                    if (c == null) continue;
                    PlaybackState s = c.getPlaybackState();
                    if (s != null && s.getState() == PlaybackState.STATE_PLAYING) {
                        picked = c;
                        break;
                    }
                }
                if (picked == null && !controllers.isEmpty()) picked = controllers.get(0);
            }
            if (picked == activeMediaController) return;
            if (activeMediaController != null) {
                try { activeMediaController.unregisterCallback(mediaCallback); } catch (Throwable ignored) { }
            }
            activeMediaController = picked;
            if (picked != null) {
                try { picked.registerCallback(mediaCallback); } catch (Throwable ignored) { }
            }
        }

        private void scheduleMediaRefresh() {
            removeCallbacks(mediaRefreshTask);
            post(mediaRefreshTask);
        }

        void refresh(boolean move, boolean forceFill) {
            Context context = getContext();
            updateGlowColor();
            boolean interactiveLock = keyguard && isScreenOn(context);
            boolean suppressDozeOverlay = interactiveLock || (!interactiveLock && isAodLayerActive());
            int prevBottomVis = bottom.getVisibility();
            int prevChargingVis = charging.getVisibility();
            int prevPlayingVis = playing.getVisibility();
            CharSequence prevChargingText = charging.getText();
            CharSequence prevPlayingText = playing.getText();
            boolean overlayChanged = move;
            // Charging and Now Playing belong to the AOD (doze) display; on the awake lock screen,
            // HyperOS already renders its own charging status and media player.
            if (!suppressDozeOverlay && Features.enabled(Features.AOD_CHARGING)) {
                Intent battery = null;
                try { battery = context.registerReceiver(null, batteryFilter()); } catch (Throwable ignored) { }
                int status = battery == null ? 0 : battery.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
                boolean plugged = battery != null && battery.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0;
                if (plugged) {
                    int rawLevel = battery.getIntExtra(BatteryManager.EXTRA_LEVEL, 0);
                    int scale = Math.max(1, battery.getIntExtra(BatteryManager.EXTRA_SCALE, 100));
                    int level = Math.max(0, Math.min(100, rawLevel * 100 / scale));
                    double watts = 0.0;
                    try {
                        BatteryManager bm = context.getSystemService(BatteryManager.class);
                        if (bm != null) {
                            long current = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                            if (current == Integer.MIN_VALUE || current == 0L) {
                                current = bm.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
                            }
                            if (current == Integer.MIN_VALUE || current == 0L) {
                                current = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                            }
                            int voltage = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                            watts = computeWatts(current, voltage);
                        }
                    } catch (Throwable ignored) { }
                    boolean full = status == BatteryManager.BATTERY_STATUS_FULL || level >= 100;
                    String state = full ? words()[1] : words()[0];
                    boolean showWatts = watts >= 0.5 && watts < 300.0 && !full;
                    String nextCharging = String.format(Locale.getDefault(), "%s · %s%s", LockKits.percent(level), state,
                            showWatts ? String.format(Locale.getDefault(), " · %.1f W", watts) : "");
                    if (!TextUtils.equals(prevChargingText, nextCharging)) {
                        charging.setText(nextCharging);
                        overlayChanged = true;
                    }
                    charging.setVisibility(VISIBLE);
                } else {
                    charging.setVisibility(GONE);
                }
            } else {
                charging.setVisibility(GONE);
            }
            // Now playing (AOD doze only).
            if (!suppressDozeOverlay && Features.enabled(Features.AOD_NOW_PLAYING)) {
                CharSequence song = null;
                Bitmap cover = null;
                try {
                    Context host = LockKits.hostApplicationContext(context);
                    MediaSessionManager sessions = host == null ? null : host.getSystemService(MediaSessionManager.class);
                    List<MediaController> active = sessions == null ? null : sessions.getActiveSessions(null);
                    if (active != null) {
                        for (MediaController c : active) {
                            if (c == null) continue;
                            PlaybackState s = c.getPlaybackState();
                            MediaMetadata m = c.getMetadata();
                            if (s == null || s.getState() != PlaybackState.STATE_PLAYING || m == null) continue;
                            CharSequence title = m.getText(MediaMetadata.METADATA_KEY_TITLE);
                            CharSequence artist = m.getText(MediaMetadata.METADATA_KEY_ARTIST);
                            if (TextUtils.isEmpty(artist)) artist = m.getText(MediaMetadata.METADATA_KEY_ALBUM_ARTIST);
                            if (TextUtils.isEmpty(title)) continue;
                            song = TextUtils.isEmpty(artist) ? title : title + " · " + artist;
                            cover = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                            if (cover == null) cover = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                            if (cover == null) cover = m.getBitmap(MediaMetadata.METADATA_KEY_DISPLAY_ICON);
                            break;
                        }
                    }
                } catch (Throwable ignored) { }
                Integer liveStyle = liveNowPlayingStyle;
                int style = liveStyle != null ? liveStyle : Features.intValue(Features.AOD_NOW_PLAYING_STYLE, 0);
                CharSequence nextPlaying = song == null ? "" : song;
                if (!TextUtils.equals(prevPlayingText, nextPlaying)) {
                    playing.setText(nextPlaying);
                    overlayChanged = true;
                }
                playing.setVisibility(song == null ? GONE : VISIBLE);
                if (styleSong(style, song, cover)) overlayChanged = true;
            } else {
                playing.setVisibility(GONE);
                if (clearSongArt()) overlayChanged = true;
            }
            if (playing.getVisibility() == VISIBLE || charging.getVisibility() == VISIBLE) {
                bottom.setVisibility(VISIBLE);
                ViewGroup.LayoutParams blp = bottom.getLayoutParams();
                if (blp instanceof LayoutParams) {
                    int wantMargin = Math.round(chargingPosDp() * dp);
                    if (((LayoutParams) blp).bottomMargin != wantMargin) {
                        ((LayoutParams) blp).bottomMargin = wantMargin;
                        bottom.setLayoutParams(blp);
                        overlayChanged = true;
                    }
                    // Once measured, step aside from the under-display fingerprint sensor.
                    pendingDodgeMargin = wantMargin;
                    bottom.removeCallbacks(dodgeTask);
                    bottom.post(dodgeTask);
                }
                if (prevBottomVis != VISIBLE || prevChargingVis != charging.getVisibility()
                        || prevPlayingVis != playing.getVisibility()) {
                    overlayChanged = true;
                }
                if (!keyguard && overlayChanged && getParent() instanceof ViewGroup) {
                    requestDrawWakelock((ViewGroup) getParent(), 600L, "XAodOverlay");
                }
            } else {
                bottom.setVisibility(GONE);
                if (!keyguard && prevBottomVis == VISIBLE && getParent() instanceof ViewGroup) {
                    requestDrawWakelock((ViewGroup) getParent(), 600L, "XAodOverlay");
                }
            }
            // The glass kits replace the old text kits everywhere.
            kits.setVisibility(GONE);
            refreshLockKits(forceFill);
            // Burn-in protection: shift both bottom rows and AOD glass kits across a 5x5 grid
            // while dozing on OLED; keep centered on the interactive lock screen.
            if (interactiveLock) {
                if (bottom.getTranslationX() != 0f) bottom.setTranslationX(0f);
                if (bottom.getTranslationY() != 0f) bottom.setTranslationY(0f);
                if (lockKits.getTranslationX() != 0f) lockKits.setTranslationX(0f);
                if (lockKits.getTranslationY() != 0f) lockKits.setTranslationY(0f);
            } else if (move) {
                shift = (shift + 1) % 25;
                float tx = ((shift % 5) - 2) * 3 * dp;
                float ty = ((shift / 5) - 2) * 3 * dp;
                bottom.setTranslationX(tx);
                bottom.setTranslationY(ty);
                if (lockKits.getVisibility() == VISIBLE) {
                    lockKits.setTranslationX(tx);
                    lockKits.setTranslationY(ty);
                }
            }
        }

        private boolean clearSongArt() {
            boolean hadArt = lastSongKey != null || lastArtBitmap != null
                    || playing.getBackground() != null
                    || playing.getCompoundDrawables()[0] != null;
            lastSongKey = null;
            lastArtBitmap = null;
            if (!hadArt) return false;
            playing.setCompoundDrawables(null, null, null, null);
            playing.setBackground(null);
            playing.setPadding(rowPadH, 0, rowPadH, 0);
            ViewGroup.LayoutParams lp = playing.getLayoutParams();
            if (lp != null && lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                playing.setLayoutParams(lp);
            }
            return true;
        }

        /** 0 text only (with vector note glyph); 1 pill with a round cover; 2 rounded square with a square cover. */
        private boolean styleSong(int style, CharSequence song, Bitmap cover) {
            if (song == null) {
                return clearSongArt();
            }
            if (style == 0 || cover == null || cover.isRecycled()
                    || cover.getWidth() <= 0 || cover.getHeight() <= 0) {
                if (lastSongKey == null && lastArtBitmap == null
                        && playing.getBackground() == null
                        && playing.getCompoundDrawables()[0] == noteGlyph) {
                    return false;
                }
                clearSongArt();
                playing.setCompoundDrawables(noteGlyph, null, null, null);
                playing.setCompoundDrawablePadding(Math.round(5 * dp));
                return true;
            }
            String key = style + ":" + song + ":" + cover.getWidth() + "x" + cover.getHeight();
            if (key.equals(lastSongKey)) return false;
            int size = Math.max(1, (int) (28 * dp));
            Bitmap softCopy = null;
            Bitmap scaled = null;
            Bitmap round = null;
            try {
                Bitmap src = cover;
                if (cover.getConfig() == Bitmap.Config.HARDWARE) {
                    softCopy = cover.copy(Bitmap.Config.ARGB_8888, false);
                    if (softCopy == null) { return clearSongArt(); }
                    src = softCopy;
                }
                scaled = Bitmap.createScaledBitmap(src, size, size, true);
                round = Bitmap.createBitmap(size, size, Bitmap.Config.ARGB_8888);
                Canvas c = new Canvas(round);
                Paint p = new Paint(Paint.ANTI_ALIAS_FLAG);
                p.setShader(new BitmapShader(scaled, Shader.TileMode.CLAMP, Shader.TileMode.CLAMP));
                float r = style == 1 ? size / 2f : 6 * dp;
                c.drawRoundRect(new RectF(0, 0, size, size), r, r, p);
                BitmapDrawable art = new BitmapDrawable(getResources(), round);
                art.setBounds(0, 0, size, size);
                playing.setCompoundDrawables(art, null, null, null);
                lastArtBitmap = round;
                round = null; // owned by lastArtBitmap now
                lastSongKey = key;
                playing.setCompoundDrawablePadding((int) (8 * dp));
                GradientDrawable glass = new GradientDrawable();
                glass.setColor(0x1FFFFFFF);
                glass.setCornerRadius(style == 1 ? 24 * dp : 10 * dp);
                playing.setBackground(glass);
                playing.setPadding((int) (6 * dp), (int) (6 * dp), (int) (14 * dp), (int) (6 * dp));
                ViewGroup.LayoutParams lp = playing.getLayoutParams();
                if (lp != null && lp.width != ViewGroup.LayoutParams.WRAP_CONTENT) {
                    lp.width = ViewGroup.LayoutParams.WRAP_CONTENT;
                    playing.setLayoutParams(lp);
                }
                return true;
            } catch (Throwable ignored) {
                return clearSongArt();
            } finally {
                if (scaled != null && scaled != cover && scaled != softCopy && !scaled.isRecycled()) scaled.recycle();
                if (softCopy != null && !softCopy.isRecycled()) softCopy.recycle();
                if (round != null && !round.isRecycled()) round.recycle();
            }
        }

        private void cancelGlow() {
            if (pulse != null) {
                pulse.removeAllUpdateListeners();
                pulse.removeAllListeners();
                pulse.cancel();
                pulse = null;
            }
            glow = 0f;
        }

        /** Two soft hardware-accelerated pulses around the screen edge. */
        void glow() {
            if (Looper.myLooper() != Looper.getMainLooper()) {
                post(this::glow);
                return;
            }
            if (!isAttachedToWindow() || getWidth() <= 0 || getHeight() <= 0) return;
            cancelGlow();
            updateGlowColor();
            ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f, 0.25f, 1f, 0f);
            pulse = animator;
            animator.setDuration(3200);
            animator.addUpdateListener(a -> { glow = (float) a.getAnimatedValue(); invalidate(); });
            animator.addListener(new AnimatorListenerAdapter() {
                @Override public void onAnimationEnd(Animator animation) {
                    if (pulse == animation) pulse = null;
                    glow = 0f;
                    invalidate();
                }
                @Override public void onAnimationCancel(Animator animation) {
                    if (pulse == animation) pulse = null;
                    glow = 0f;
                }
            });
            animator.start();
        }

        private float cornerRadius() {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                try {
                    WindowInsets insets = getRootWindowInsets();
                    if (insets != null) {
                        RoundedCorner rc = insets.getRoundedCorner(RoundedCorner.POSITION_TOP_LEFT);
                        if (rc != null && rc.getRadius() > 0) return rc.getRadius();
                    }
                } catch (Throwable ignored) { }
            }
            return 40 * dp;
        }

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (glow <= 0f) return;
            float w = getWidth(), h = getHeight();
            if (w <= 0f || h <= 0f) return;
            float radius = cornerRadius();
            for (int i = 0; i < GLOW_WIDTHS_DP.length; i++) {
                float sw = GLOW_WIDTHS_DP[i] * dp;
                float inset = sw / 2f;
                bounds.set(inset, inset, w - inset, h - inset);
                glowPaint.setStrokeWidth(sw);
                glowPaint.setAlpha(Math.min(255, Math.max(0, (int) (255f * glow * GLOW_ALPHAS[i]))));
                canvas.drawRoundRect(bounds, radius, radius, glowPaint);
            }
        }
    }

    /** Crisp vector drawable glyphs (lightning bolt & music note) replacing emojis on AOD rows. */
    private static final class StatusGlyphDrawable extends Drawable {
        static final int BOLT = 1;
        static final int NOTE = 2;

        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        StatusGlyphDrawable(int kind, float dp, int color) {
            this.kind = kind;
            paint.setColor(color);
            paint.setStrokeWidth(Math.max(1f, 1.3f * dp));
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            float cx = b.exactCenterX(), cy = b.exactCenterY();
            float r = Math.min(b.width(), b.height()) * 0.45f;
            if (kind == BOLT) {
                paint.setStyle(Paint.Style.FILL);
                path.rewind();
                path.moveTo(cx + r * 0.15f, cy - r);
                path.lineTo(cx - r * 0.6f, cy + r * 0.08f);
                path.lineTo(cx - r * 0.02f, cy + r * 0.08f);
                path.lineTo(cx - r * 0.2f, cy + r);
                path.lineTo(cx + r * 0.6f, cy - r * 0.12f);
                path.lineTo(cx + r * 0.02f, cy - r * 0.12f);
                path.close();
                canvas.drawPath(path, paint);
            } else if (kind == NOTE) {
                paint.setStyle(Paint.Style.STROKE);
                canvas.drawLine(cx - r * 0.25f, cy + r * 0.5f, cx - r * 0.25f, cy - r * 0.65f, paint);
                canvas.drawLine(cx + r * 0.55f, cy + r * 0.35f, cx + r * 0.55f, cy - r * 0.85f, paint);
                canvas.drawLine(cx - r * 0.25f, cy - r * 0.65f, cx + r * 0.55f, cy - r * 0.85f, paint);
                paint.setStyle(Paint.Style.FILL);
                canvas.drawCircle(cx - r * 0.5f, cy + r * 0.55f, r * 0.3f, paint);
                canvas.drawCircle(cx + r * 0.3f, cy + r * 0.4f, r * 0.3f, paint);
            }
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { paint.setColorFilter(colorFilter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    /** Charging, Charged. */
    private static String[] words() {
        switch (Locale.getDefault().getLanguage()) {
            case "tr": return new String[] {"Şarj oluyor", "Doldu"};
            case "ru": return new String[] {"Заряжается", "Заряжено"};
            case "es": return new String[] {"Cargando", "Cargado"};
            case "zh": return new String[] {"充电中", "已充满"};
            default: return new String[] {"Charging", "Charged"};
        }
    }
}

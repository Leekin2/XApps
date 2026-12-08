package io.github.leekin2.xsecurity;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.graphics.Bitmap;
import android.graphics.BitmapShader;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.RectF;
import android.graphics.Shader;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.GradientDrawable;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.BatteryManager;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.service.notification.StatusBarNotification;
import android.text.TextUtils;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Locale;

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
    private static final IntentFilter BATTERY_FILTER = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
    private static volatile WeakReference<Layer> keyguardLayer;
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
    static volatile Boolean liveEnabled;

    // Cached reflection handles for hot-path queries.
    private static volatile Method notifGetService;
    private static volatile Method notifGetActive;
    private static volatile boolean notifReflectionFailed;
    private static volatile Method sysPropGet;
    private static volatile boolean sysPropFailed;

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
        Method notify = view.getDeclaredMethod("scheduleNotificationAnimation");
        hooks.install(attach, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (self instanceof ViewGroup) {
                try { layer((ViewGroup) self, false); hooks.info("AOD overlay attached"); }
                catch (Throwable t) { hooks.error("AOD overlay", t); }
            }
            return result;
        });
        hooks.install(time, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (self instanceof ViewGroup) {
                try { Layer l = layerOf((ViewGroup) self); if (l != null) l.refresh(true, true); }
                catch (Throwable t) { hooks.error("AOD overlay refresh", t); }
            }
            return result;
        });
        if (Features.enabled(Features.AOD_GLOW)) hooks.install(notify, chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            try {
                Layer l = self instanceof ViewGroup ? layerOf((ViewGroup) self) : null;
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
        Class<?> view = Class.forName("com.android.keyguard.widget.HyperOSKeyguardRootView", false, systemUi);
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
                ViewGroup root = (ViewGroup) chain.getThisObject();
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
            return result;
        });
    }

    private static Layer layer(ViewGroup aod, boolean keyguard) {
        Layer layer = layerOf(aod);
        if (layer == null) {
            layer = new Layer(aod.getContext(), keyguard);
            layer.setId(View.generateViewId());
            layer.setTag(TAG);
            aod.addView(layer, new ViewGroup.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT));
            layer.fitTo(aod.getWidth(), aod.getHeight());
        }
        layer.bringToFront();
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
        private float glow;
        private int lastGlowColor = Integer.MIN_VALUE;
        private ValueAnimator pulse;
        private int shift;
        private String shownKits = "";
        private long lastFillAt;
        private WeakReference<ViewGroup> parentRef = new WeakReference<>(null);
        private int pendingFitW, pendingFitH;
        private int pendingDodgeMargin;
        private Bitmap lastArtBitmap;
        private String lastSongKey;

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
            playing = row(context, rowPadH);
            charging = row(context, rowPadH);
            kits = new LinearLayout(context);
            kits.setOrientation(LinearLayout.HORIZONTAL);
            kits.setGravity(Gravity.CENTER);
            kits.setVisibility(GONE);
            LinearLayout.LayoutParams kp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            kp.bottomMargin = (int) (10 * dp);
            bottom.addView(kits, kp);
            bottom.addView(playing);
            bottom.addView(charging);
            LayoutParams lp = new LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.BOTTOM);
            lp.bottomMargin = (int) (Features.intValue(Features.AOD_CHARGING_POS, 120) * dp);
            addView(bottom, lp);

            lockKits = new LinearLayout(context);
            lockKits.setOrientation(LinearLayout.VERTICAL);
            lockKits.setVisibility(GONE);
            addView(lockKits, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.TOP | Gravity.CENTER_HORIZONTAL));
        }

        private void updateGlowColor() {
            int idx = Math.max(0, Math.min(GLOW_COLORS.length - 1, Features.intValue(Features.AOD_GLOW_COLOR, 0)));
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
                show = isScreenOn(context) || aodToo;
            } else {
                // The AOD app's own screen: kits only when chosen for the AOD.
                show = aodToo;
            }
            // "Hide while notifications show": the cards the lock screen really draws (the AOD
            // app's own screen asks the notification service instead).
            if (show && hideWithNotifications() && (keyguard ? visibleCards() > 0 : hasNotifications(context))) show = false;
            List<String> live = liveOrder;
            List<String> order = live != null ? live : LockKits.stored(Features.preferences());
            if (!show || order.isEmpty()) { hideLockKits(); return; }
            String key = LockKits.grid.name() + ":" + LockKits.square + ":" + String.join(",", order);
            long now = SystemClock.uptimeMillis();
            if (!key.equals(shownKits) || lockKits.getChildCount() == 0) {
                LockKits.build(context, lockKits, order, false);
                shownKits = key;
                lastFillAt = now;
            } else if (forceFill || now - lastFillAt >= MIN_FILL_INTERVAL_MS) {
                List<LockKits.Kit> views = new ArrayList<>();
                collectKits(lockKits, views);
                LockKits.fillKits(context, views, false);
                lastFillAt = now;
            }
            lockKits.setVisibility(VISIBLE);
            removeCallbacks(placeTask);
            post(placeTask);
        }

        private boolean hideWithNotifications() {
            Boolean live = liveHideNotif;
            return live != null ? live : Features.flag(Features.AOD_KITS_HIDE_NOTIF, false);
        }

        /** How many notification cards the lock screen shows now. */
        private int visibleCards() {
            if (!(getParent() instanceof ViewGroup)) return 0;
            View stack = stack((ViewGroup) getParent());
            if (!(stack instanceof ViewGroup) || !stack.isShown()) return 0;
            ViewGroup list = (ViewGroup) stack;
            int count = 0;
            for (int i = 0; i < list.getChildCount(); i++) {
                View card = list.getChildAt(i);
                if (card.getVisibility() == VISIBLE && card.getAlpha() >= 0.05f && card.getHeight() > 0
                        && card.getClass().getName().endsWith("ExpandableNotificationRow")) count++;
            }
            return count;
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
            int height = getHeight() > 0 ? getHeight() : root.getHeight();
            if (height <= 0) return;
            getLocationInWindow(tmpLoc);
            int originY = tmpLoc[1];
            int[] bottomFound = {-1};
            findClockBottom(root, height / 2 + originY, bottomFound);
            int gap = Math.round(14 * dp);
            int base = clockBase;
            // Below whichever is lower: where System UI starts the notifications, or the clock's
            // own drawn bottom (big clock styles draw past the value System UI reports).
            int seen = bottomFound[0] > 0 ? bottomFound[0] - originY : -1;
            int auto = Math.max(base, seen) > 0 ? Math.max(base, seen) + gap : Math.round(height * 0.32f);
            int top = auto;
            // Placed by hand in the lock screen editor (never above the clock).
            Integer chosenY = liveY;
            int y = chosenY != null ? chosenY : Features.intValue(Features.AOD_KITS_Y, 0);
            if (y > 0) top = Math.max(top, Math.round(height * Math.min(900, y) / 1000f));
            int extra = 0;
            if (keyguard && lockKits.getVisibility() == VISIBLE) {
                lockKits.measure(MeasureSpec.makeMeasureSpec(getWidth() > 0 ? getWidth() : height, MeasureSpec.AT_MOST),
                        MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
                int h = lockKits.getMeasuredHeight();
                // Never past the bottom tenth (shortcuts, fingerprint), as in the editor.
                top = Math.max(auto, Math.min(top, Math.round(height * 0.9f) - h));
                // The notifications' offset follows only from where the kits want to be, never from
                // where the cards ended up, so the two never chase each other. High on the screen
                // the notifications move down below the kits; low, they stay where they are.
                if (top + h + gap <= height * 0.75f) extra = pushFor(top + h + gap, base, h, gap);
                // System UI keeps the cards above a limit of its own: wherever the first card is,
                // the kits sit just above it (never above the clock).
                int card = firstCardTop(root, originY);
                if (card >= 0 && top + h + gap > card) top = Math.max(auto, card - gap - h);
            }
            LayoutParams lp = (LayoutParams) lockKits.getLayoutParams();
            // A few pixels of drift from the cards' own animations do not move the kits.
            if (Math.abs(lp.topMargin - top) > Math.round(2 * dp)) {
                lp.topMargin = top;
                lockKits.setLayoutParams(lp);
            }
            if (keyguard && Log.isLoggable("XAodKits", Log.DEBUG)) {
                Log.d("XAodKits", "top=" + top + " h=" + lockKits.getMeasuredHeight() + " realH=" + lockKits.getHeight()
                        + " base=" + base + " seen=" + seen + " card=" + firstCardTop(root, originY) + " extra=" + kitsExtra + "->" + extra + " H=" + height);
            }
            if (keyguard) setExtra(lockKits.getVisibility() == VISIBLE ? extra : 0);
        }

        private static int pushFor(int end, int base, int h, int gap) {
            return base > 0 ? Math.max(0, end - base) : h + 2 * gap;
        }

        private WeakReference<View> watchedStack = new WeakReference<>(null);
        private WeakReference<View> clockView = new WeakReference<>(null);
        private long clockSearchAt;
        private long stackSearchAt;
        private long placedAt;
        private Boolean hadCards;
        private boolean trailing;

        /**
         * How visible the lock screen clock is now: it fades out when the shade comes down over
         * the lock screen, and the kits fade with it.
         */
        private float clockAlpha() {
            View clock = clockView.get();
            if (clock == null || !clock.isAttachedToWindow()) {
                long now = SystemClock.uptimeMillis();
                if (now - clockSearchAt < NEGATIVE_LOOKUP_TTL_MS) return 1f;
                clockSearchAt = now;
                clock = findByName(getRootView(), "KeyguardClockContainer");
                clockView = new WeakReference<>(clock);
                if (clock == null) return 1f;
            }
            float alpha = 1f;
            for (View v = clock; v != null; v = v.getParent() instanceof View ? (View) v.getParent() : null) {
                if (v.getVisibility() != VISIBLE) return 0f;
                alpha *= v.getAlpha();
            }
            return alpha;
        }

        /** Cards come and go without a layout of this view: look again at most twice a second. */
        private final ViewTreeObserver.OnPreDrawListener follow = () -> {
            if (!Layer.this.keyguard || !kitsOn() || !isShown()) return true;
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
                if (Layer.this.lockKits.getVisibility() == VISIBLE) placeLockKits();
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

        private int firstCardTop(ViewGroup root, int originY) {
            View stack = stack(root);
            if (!(stack instanceof ViewGroup) || !stack.isShown()) return -1;
            int best = -1;
            ViewGroup list = (ViewGroup) stack;
            for (int i = 0; i < list.getChildCount(); i++) {
                View card = list.getChildAt(i);
                if (card.getVisibility() != VISIBLE || card.getAlpha() < 0.05f || card.getHeight() <= 0
                        || !card.getClass().getName().endsWith("ExpandableNotificationRow")) continue;
                card.getLocationInWindow(tmpLoc);
                int top = tmpLoc[1] - originY;
                if (best < 0 || top < best) best = top;
            }
            return best;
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

        private void findClockBottom(View v, int limit, int[] bottom) {
            if (v == null || v == this || v.getVisibility() != VISIBLE || v.getAlpha() <= 0.01f) return;
            int vh = v.getHeight();
            if (vh > 60 && vh < limit) {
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
                for (int i = 0; i < g.getChildCount(); i++) findClockBottom(g.getChildAt(i), limit, bottom);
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
                        cancelGlow();
                        if (keyguard) hideLockKits();
                        return;
                    }
                    boolean timeTick = Intent.ACTION_TIME_TICK.equals(action);
                    boolean power = Intent.ACTION_POWER_CONNECTED.equals(action) || Intent.ACTION_POWER_DISCONNECTED.equals(action);
                    // Do nothing on ticks or charging broadcasts while unlocked and hidden.
                    if ((timeTick || power) && !isShown()) return;
                    if ((Intent.ACTION_SCREEN_ON.equals(action) || Intent.ACTION_SCREEN_OFF.equals(action)) && !isShown()) {
                        if (lockKits.getVisibility() == VISIBLE) {
                            try { refreshLockKits(false); } catch (Throwable ignored) { }
                        }
                        return;
                    }
                    try { refresh(timeTick, timeTick || power); } catch (Throwable ignored) { }
                }
            };
            // System broadcasts only: they reach a receiver that is not exported.
            IntentFilter filter = new IntentFilter(Intent.ACTION_TIME_TICK);
            filter.addAction(Intent.ACTION_SCREEN_ON);
            filter.addAction(Intent.ACTION_SCREEN_OFF);
            filter.addAction(Intent.ACTION_USER_PRESENT);
            filter.addAction(Intent.ACTION_POWER_CONNECTED);
            filter.addAction(Intent.ACTION_POWER_DISCONNECTED);
            try { getContext().registerReceiver(ticks, filter, Context.RECEIVER_NOT_EXPORTED); } catch (Throwable ignored) { ticks = null; }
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
                        if (i.hasExtra("on_aod")) liveOnAod = i.getBooleanExtra("on_aod", false);
                        if (i.hasExtra("hide_notif")) liveHideNotif = i.getBooleanExtra("hide_notif", false);
                        if (i.hasExtra("enabled")) liveEnabled = i.getBooleanExtra("enabled", false);
                        if (i.hasExtra("grid")) LockKits.grid = LockKits.Grid.read(i.getStringExtra("grid"));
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
                    preDrawRegistered = true;
                }
            }
        }

        @Override protected void onDetachedFromWindow() {
            if (preDrawRegistered) {
                ViewTreeObserver vto = getViewTreeObserver();
                if (vto.isAlive()) vto.removeOnPreDrawListener(follow);
                preDrawRegistered = false;
            }
            ViewGroup parent = parentRef.get();
            if (parent != null) parent.removeOnLayoutChangeListener(parentFollow);
            parentRef = new WeakReference<>(null);
            removeCallbacks(again);
            removeCallbacks(check);
            removeCallbacks(fitTask);
            removeCallbacks(placeTask);
            bottom.removeCallbacks(dodgeTask);
            trailing = false;
            cancelGlow();
            clearSongArt();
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

        void dodgeFingerprint(int wantMargin) {
            if (!isAttachedToWindow()) return;
            try {
                int h = bottom.getHeight(), screen = getHeight();
                if (h <= 0 || screen <= 0 || !(bottom.getLayoutParams() instanceof LayoutParams)) return;
                if (!fodLoaded) {
                    fodXy = pair(prop("persist.vendor.sys.fp.fod.location.X_Y"));
                    fodWh = pair(prop("persist.vendor.sys.fp.fod.size.width_height"));
                    fodLoaded = true;
                }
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

        void refresh(boolean move, boolean forceFill) {
            Context context = getContext();
            updateGlowColor();
            boolean kitsActive = kitsOn();
            boolean hideBottom = keyguard && kitsActive;
            if (hideBottom) {
                charging.setVisibility(GONE);
                playing.setVisibility(GONE);
                clearSongArt();
                bottom.setVisibility(GONE);
            } else {
                // Charging: level, state and watts.
                if (Features.enabled(Features.AOD_CHARGING) && !kitsActive) {
                    Intent battery = null;
                    try { battery = context.registerReceiver(null, BATTERY_FILTER); } catch (Throwable ignored) { }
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
                                long micro = bm.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
                                int voltage = battery.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
                                if (micro != Long.MIN_VALUE && micro != Integer.MIN_VALUE && voltage > 0) {
                                    double milliAmps = Math.abs(micro) > 20_000 ? micro / 1000.0 : micro;
                                    watts = Math.abs(milliAmps) * voltage / 1_000_000.0;
                                }
                            }
                        } catch (Throwable ignored) { }
                        String state = status == BatteryManager.BATTERY_STATUS_FULL ? words()[1] : words()[0];
                        boolean showWatts = watts >= 0.1 && watts < 300.0 && status != BatteryManager.BATTERY_STATUS_FULL;
                        charging.setText(String.format(Locale.getDefault(), "⚡ %s · %s%s", LockKits.percent(level), state,
                                showWatts ? String.format(Locale.getDefault(), " · %.1f W", watts) : ""));
                        charging.setVisibility(VISIBLE);
                    } else {
                        charging.setVisibility(GONE);
                    }
                } else {
                    charging.setVisibility(GONE);
                }
                // Now playing.
                if (Features.enabled(Features.AOD_NOW_PLAYING)) {
                    CharSequence song = null;
                    Bitmap cover = null;
                    try {
                        MediaSessionManager sessions = context.getSystemService(MediaSessionManager.class);
                        List<MediaController> active = sessions == null ? null : sessions.getActiveSessions(null);
                        if (active != null) {
                            for (MediaController c : active) {
                                if (c == null) continue;
                                PlaybackState s = c.getPlaybackState();
                                MediaMetadata m = c.getMetadata();
                                if (s == null || s.getState() != PlaybackState.STATE_PLAYING || m == null) continue;
                                CharSequence title = m.getText(MediaMetadata.METADATA_KEY_TITLE);
                                CharSequence artist = m.getText(MediaMetadata.METADATA_KEY_ARTIST);
                                if (TextUtils.isEmpty(title)) continue;
                                song = TextUtils.isEmpty(artist) ? title : title + " · " + artist;
                                cover = m.getBitmap(MediaMetadata.METADATA_KEY_ALBUM_ART);
                                if (cover == null) cover = m.getBitmap(MediaMetadata.METADATA_KEY_ART);
                                break;
                            }
                        }
                    } catch (Throwable ignored) { }
                    int style = Features.intValue(Features.AOD_NOW_PLAYING_STYLE, 0);
                    playing.setText(song == null ? "" : (style == 0 || cover == null ? "♪ " : "") + song);
                    playing.setVisibility(song == null ? GONE : VISIBLE);
                    styleSong(style, song, cover);
                } else {
                    playing.setVisibility(GONE);
                    clearSongArt();
                }
                bottom.setVisibility(VISIBLE);
                ViewGroup.LayoutParams blp = bottom.getLayoutParams();
                if (blp instanceof LayoutParams && (playing.getVisibility() == VISIBLE || charging.getVisibility() == VISIBLE)) {
                    int wantMargin = (int) (Features.intValue(Features.AOD_CHARGING_POS, 120) * dp);
                    if (((LayoutParams) blp).bottomMargin != wantMargin) {
                        ((LayoutParams) blp).bottomMargin = wantMargin;
                        bottom.setLayoutParams(blp);
                    }
                    // Once measured, step aside from the under-display fingerprint sensor.
                    pendingDodgeMargin = wantMargin;
                    bottom.removeCallbacks(dodgeTask);
                    bottom.post(dodgeTask);
                }
            }
            // The glass kits replace the old text kits everywhere, and their battery kit the
            // charging line, as in kashi's lock screen kits.
            kits.setVisibility(GONE);
            refreshLockKits(forceFill);
            // Burn-in protection: shift both bottom rows and AOD glass kits across a 5x5 grid
            // while dozing on OLED; keep centered on the interactive lock screen.
            boolean interactiveLock = keyguard && isScreenOn(context);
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

        private void clearSongArt() {
            lastSongKey = null;
            playing.setCompoundDrawables(null, null, null, null);
            playing.setBackground(null);
            playing.setPadding(rowPadH, 0, rowPadH, 0);
            ViewGroup.LayoutParams lp = playing.getLayoutParams();
            if (lp != null && lp.width != ViewGroup.LayoutParams.MATCH_PARENT) {
                lp.width = ViewGroup.LayoutParams.MATCH_PARENT;
                playing.setLayoutParams(lp);
            }
            Bitmap old = lastArtBitmap;
            lastArtBitmap = null;
            if (old != null && !old.isRecycled()) old.recycle();
        }

        /** 0 text only; 1 pill with a round cover; 2 rounded square with a square cover. */
        private void styleSong(int style, CharSequence song, Bitmap cover) {
            if (style == 0 || song == null || cover == null || cover.isRecycled()
                    || cover.getWidth() <= 0 || cover.getHeight() <= 0) {
                clearSongArt();
                return;
            }
            String key = style + ":" + song + ":" + cover.getWidth() + "x" + cover.getHeight();
            if (key.equals(lastSongKey)) return;
            int size = Math.max(1, (int) (28 * dp));
            Bitmap softCopy = null;
            Bitmap scaled = null;
            Bitmap round = null;
            try {
                Bitmap src = cover;
                if (cover.getConfig() == Bitmap.Config.HARDWARE) {
                    softCopy = cover.copy(Bitmap.Config.ARGB_8888, false);
                    if (softCopy == null) { clearSongArt(); return; }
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
                Bitmap old = lastArtBitmap;
                playing.setCompoundDrawables(art, null, null, null);
                lastArtBitmap = round;
                round = null; // owned by lastArtBitmap now
                lastSongKey = key;
                if (old != null && old != lastArtBitmap && !old.isRecycled()) old.recycle();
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
            } catch (Throwable ignored) {
                clearSongArt();
            } finally {
                if (scaled != null && scaled != cover && scaled != softCopy && !scaled.isRecycled()) scaled.recycle();
                if (softCopy != null && !softCopy.isRecycled()) softCopy.recycle();
                if (round != null && !round.isRecycled()) round.recycle();
            }
        }

        private void cancelGlow() {
            if (pulse != null) {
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

        @Override protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (glow <= 0f) return;
            float w = getWidth(), h = getHeight();
            if (w <= 0f || h <= 0f) return;
            float radius = 40 * dp;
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

package io.github.leekin2.xnotify;

import android.animation.Animator;
import android.animation.AnimatorListenerAdapter;
import android.animation.ValueAnimator;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewGroupOverlay;
import android.view.animation.LinearInterpolator;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Map;
import java.util.Random;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * "Clear all" erodes each notification card from right to left into fine white dust that drifts
 * up and away, one card after another from the top, then System UI clears them as usual. Only
 * the look changes: System UI's own dismiss-all runs afterwards with the same arguments.
 */
final class ClearParticles {
    private static final String SB = "com.android.systemui.statusbar.";
    /** One card's erosion, the delay between cards, and how long a grain of dust lives. */
    private static final long SWEEP = 700, SINGLE_SWEEP = 500, STAGGER_MAX = 330, STAGGER_SPAN = 700, LIFE_MAX = 900;
    /** Grains per card and in total, so a long list stays smooth. */
    private static final int PER_CARD = 6500, TOTAL = 16000;
    /** Alpha levels the dust is drawn in, one batched draw call each. */
    private static final int LEVELS = 8;
    private static final int BUCKETS = LEVELS * 2;
    private static final class MainHandler {
        static final Handler INSTANCE = new Handler(Looper.getMainLooper());
    }

    private static final class ClipState {
        final Effect owner;
        int shown;

        ClipState(Effect owner, int shown) {
            this.owner = owner;
            this.shown = shown;
        }
    }

    /** Cards being eroded -> how much of their width is still shown (pixels from the left). */
    private static final Map<View, ClipState> SHOWN = new WeakHashMap<>();
    /** Callbacks from duplicate performDismissAllAnimations calls received while an effect is running. */
    private static final List<Runnable> PENDING_DONE = new ArrayList<>();
    private static boolean running;
    /** The row's own clip update, to give a kept card its full clip back. */
    private static volatile Method rowClip;
    private static volatile boolean clipHooked;
    private static volatile Method actualHeightOf;

    private final XposedInterface xposed;

    ClearParticles(XposedInterface xposed) {
        this.xposed = xposed;
    }

    /**
     * One card turns to dust (the swipe menu's delete), then finish runs (System UI's own
     * dismiss, the card already invisible). False when the effect could not start.
     */
    static boolean dissolve(View row, float contentOffset, Runnable finish) {
        if (row == null || finish == null || running || !(row.getParent() instanceof ViewGroup parent)) return false;
        List<View> rows = new ArrayList<>(1);
        rows.add(row);
        return Effect.start(parent, rows, actualHeightOf, contentOffset, SINGLE_SWEEP, effect -> {
            SHOWN.put(row, new ClipState(effect, 0));
            row.setTransitionAlpha(0f);
            try { finish.run(); } catch (Throwable t) { Log.w("XNotify", "Dismiss after dust failed", t); }
            MainHandler.INSTANCE.postDelayed(() -> restore(rows, effect), 1_000);
        });
    }

    /** Keeps an eroded card cut off while the dust runs (the row resets its clip on layout). */
    void installClip(ClassLoader loader) throws Exception {
        if (clipHooked) return;
        Class<?> row = Class.forName(SB + "notification.row.ExpandableNotificationRow", false, loader);
        Method updateClipping = row.getDeclaredMethod("updateClipping");
        updateClipping.setAccessible(true);
        rowClip = updateClipping;
        actualHeightOf = findActualHeight(row);
        xposed.hook(updateClipping).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            View card = (View) chain.getThisObject();
            ClipState state = card == null ? null : SHOWN.get(card);
            if (state != null) applyClip(card, state.shown);
            return result;
        });
        clipHooked = true;
    }

    @SuppressWarnings({"unchecked", "rawtypes"})
    void install(ClassLoader loader) throws Exception {
        Class<?> layout = Class.forName(SB + "notification.stack.NotificationStackScrollLayout", false, loader);
        Class<?> row = Class.forName(SB + "notification.row.ExpandableNotificationRow", false, loader);
        Method dismissAll = findDismissAllMethod(layout);
        if (dismissAll == null) throw new NoSuchMethodException("performDismissAllAnimations");
        boolean runnableCallback = dismissAll.getParameterTypes()[2] == Runnable.class;
        installClip(loader);
        Method actualHeight = findActualHeight(row);
        XposedInterface.Invoker original = xposed.getInvoker(dismissAll).setType(XposedInterface.Invoker.Type.ORIGIN);

        xposed.hook(dismissAll).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (running) {
                Object cb = chain.getArg(2);
                if (runnableCallback && cb instanceof Runnable r) {
                    PENDING_DONE.add(r);
                } else if (!runnableCallback && cb instanceof Consumer c) {
                    PENDING_DONE.add(() -> {
                        try { c.accept(Boolean.TRUE); } catch (Throwable ignored) { }
                    });
                }
                return null;
            }
            if (!(chain.getThisObject() instanceof ViewGroup stack)) return chain.proceed();
            List<View> rows = new ArrayList<>();
            Object list = chain.getArg(0);
            if (list instanceof List<?> items) {
                for (Object view : items) {
                    if (row.isInstance(view) && view instanceof View v && v.isAttachedToWindow()
                            && v.getWidth() > 0 && v.getVisibility() == View.VISIBLE) rows.add(v);
                }
            }
            if (rows.isEmpty()) return chain.proceed();
            // Top card first, as on screen.
            rows.sort((a, b) -> Float.compare(a.getY(), b.getY()));
            Object[] args = chain.getArgs().toArray();
            Object rawDone = args[2];
            // System UI's own dismiss-all (slide-out, removal, closing the shade) runs once the
            // cards are gone; they are invisible by then, so only the end result shows.
            Consumer<Effect> finish = effect -> {
                for (View card : rows) {
                    SHOWN.put(card, new ClipState(effect, 0));
                    card.setTransitionAlpha(0f);
                }
                Runnable safetyRestore = () -> {
                    restore(rows, effect);
                    drainPendingDone();
                };
                long safetyDelayMs = Math.min(6_000L, Math.max(2_000L, 1_500L + rows.size() * 40L));
                if (runnableCallback && rawDone instanceof Runnable doneRun) {
                    args[2] = (Runnable) () -> {
                        MainHandler.INSTANCE.removeCallbacks(safetyRestore);
                        try { doneRun.run(); } finally {
                            restore(rows, effect);
                            drainPendingDone();
                        }
                    };
                    MainHandler.INSTANCE.postDelayed(safetyRestore, safetyDelayMs);
                } else if (!runnableCallback && rawDone instanceof Consumer doneConsumer) {
                    Consumer<Object> done = (Consumer<Object>) doneConsumer;
                    args[2] = (Consumer<Object>) value -> {
                        MainHandler.INSTANCE.removeCallbacks(safetyRestore);
                        try { done.accept(value); } finally {
                            restore(rows, effect);
                            drainPendingDone();
                        }
                    };
                    MainHandler.INSTANCE.postDelayed(safetyRestore, safetyDelayMs);
                } else {
                    MainHandler.INSTANCE.postDelayed(safetyRestore, Math.max(1_000L, safetyDelayMs / 2L));
                }
                try {
                    original.invoke(stack, args);
                } catch (Throwable t) {
                    MainHandler.INSTANCE.removeCallbacks(safetyRestore);
                    restore(rows, effect);
                    if (runnableCallback && rawDone instanceof Runnable doneRun) {
                        try { doneRun.run(); } catch (Throwable ignored) { }
                    } else if (!runnableCallback && rawDone instanceof Consumer doneConsumer) {
                        try { ((Consumer<Object>) doneConsumer).accept(Boolean.TRUE); } catch (Throwable ignored) { }
                    }
                    drainPendingDone();
                }
            };
            if (!Effect.start(stack, rows, actualHeight, 0f, SWEEP, finish)) return chain.proceed();
            return null;
        });
    }

    static Method findDismissAllMethod(Class<?> layout) {
        try {
            return layout.getDeclaredMethod("performDismissAllAnimations", ArrayList.class, boolean.class, Consumer.class);
        } catch (NoSuchMethodException ignored) { }
        for (Method m : layout.getDeclaredMethods()) {
            if (!"performDismissAllAnimations".equals(m.getName()) || m.getParameterCount() != 3) continue;
            Class<?>[] p = m.getParameterTypes();
            if (List.class.isAssignableFrom(p[0]) && p[1] == boolean.class
                    && (p[2] == Consumer.class || p[2] == Runnable.class)) {
                return m;
            }
        }
        return null;
    }

    private static void drainPendingDone() {
        if (PENDING_DONE.isEmpty()) return;
        List<Runnable> callbacks = new ArrayList<>(PENDING_DONE);
        PENDING_DONE.clear();
        for (Runnable cb : callbacks) {
            try { cb.run(); } catch (Throwable ignored) { }
        }
    }

    private static void restore(List<View> rows, Effect expectedOwner) {
        if (rows == null) return;
        for (View card : rows) {
            if (card == null) continue;
            ClipState state = SHOWN.get(card);
            if (state != null && expectedOwner != null && state.owner != expectedOwner) {
                // Card has since been taken over by a newer particle effect; do not clobber it.
                continue;
            }
            if (SHOWN.remove(card) != null) {
                Method clip = rowClip;
                if (clip != null) {
                    try { clip.invoke(card); } catch (Throwable ignored) { card.setClipBounds(null); }
                } else {
                    card.setClipBounds(null);
                }
            }
            card.setTransitionAlpha(1f);
        }
    }

    private static void applyClip(View card, int shown) {
        Rect clip = card.getClipBounds();
        if (clip == null) clip = new Rect(0, 0, card.getWidth(), card.getHeight());
        clip.right = Math.min(clip.right, Math.max(0, shown));
        card.setClipBounds(clip);
    }

    private static Method findActualHeight(Class<?> row) {
        for (Class<?> c = row; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod("getActualHeight");
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        return null;
    }

    /** The erosion front on each card and the dust it leaves, drawn on the shade window's overlay. */
    private static final class Effect extends Drawable {
        private final Paint paint = new Paint();
        private final List<View> cards;
        private final int[] cardWidth;
        private final long[] cardStart;
        // Per grain: origin, the moment the front reaches it, velocity, life, size class, brightness.
        private final float[] x, y, born, vx, vy, life, alpha;
        private final boolean[] small;
        private final int count;
        private final float dot;
        private final long sweepMs;
        // Flat scatter buffers: ~8x smaller than float[16][count * 2], zero allocations inside draw().
        private final float[] tmpX, tmpY, drawBuf;
        private final byte[] tmpBucket;
        private final int[] bucketCount = new int[BUCKETS];
        private final int[] bucketStart = new int[BUCKETS];
        private final int[] bucketCursor = new int[BUCKETS];
        private long now;

        private Effect(List<View> cards, int[] cardWidth, long[] cardStart, float[] x, float[] y,
                float[] born, float[] vx, float[] vy, float[] life, float[] alpha, boolean[] small,
                int count, float dot, long sweepMs) {
            this.cards = cards; this.cardWidth = cardWidth; this.cardStart = cardStart;
            this.x = x; this.y = y; this.born = born; this.vx = vx; this.vy = vy;
            this.life = life; this.alpha = alpha; this.small = small;
            this.count = count; this.dot = dot; this.sweepMs = Math.max(1L, sweepMs);
            this.tmpX = new float[count];
            this.tmpY = new float[count];
            this.tmpBucket = new byte[count];
            this.drawBuf = new float[count * 2];
            paint.setColor(0xFFFFFFFF);
            paint.setStrokeCap(Paint.Cap.SQUARE);
            paint.setAntiAlias(false);
        }

        static boolean start(ViewGroup stack, List<View> rows, Method actualHeight, float contentOffset,
                long sweepMs, Consumer<Effect> finish) {
            ViewGroupOverlay overlay = null;
            Effect effect = null;
            Runnable cleanupRef = null;
            Runnable failsafeToRemove = null;
            try {
                int n = rows == null ? 0 : rows.size();
                if (n == 0 || Looper.myLooper() != Looper.getMainLooper()
                        || !ValueAnimator.areAnimatorsEnabled()
                        || !stack.isAttachedToWindow()
                        || !(stack.getRootView() instanceof ViewGroup root)
                        || !root.isAttachedToWindow()) return false;
                int rootW = root.getWidth(), rootH = root.getHeight();
                if (rootW <= 0 || rootH <= 0) return false;
                float density = stack.getResources().getDisplayMetrics().density;
                if (density <= 0f) density = 1f;
                int[] rootAt = new int[2];
                root.getLocationInWindow(rootAt);
                long stagger = n <= 1 ? 0 : Math.min(STAGGER_MAX, STAGGER_SPAN / (n - 1));
                int perCard = Math.max(1, Math.min(PER_CARD, TOTAL / n));
                int capacity = (int) Math.min(TOTAL, (long) n * perCard);
                float[] x = new float[capacity], y = new float[capacity], born = new float[capacity], vx = new float[capacity];
                float[] vy = new float[capacity], life = new float[capacity], alpha = new float[capacity];
                boolean[] small = new boolean[capacity];
                int[] widths = new int[n];
                long[] starts = new long[n];
                int[] at = new int[2];
                Random random = new Random();
                float radius = 20f * density;
                int count = 0;
                for (int c = 0; c < n; c++) {
                    View view = rows.get(c);
                    if (view == null) continue;
                    int w = view.getWidth();
                    int h = view.getHeight();
                    if (actualHeight != null) {
                        try {
                            Object rawH = actualHeight.invoke(view);
                            if (rawH instanceof Integer iv && iv > 0) h = Math.min(h, iv);
                        } catch (Throwable ignored) { }
                    }
                    Rect clip = view.getClipBounds();
                    int top = clip == null ? 0 : Math.max(0, clip.top);
                    if (clip != null) h = Math.min(h, clip.bottom);
                    starts[c] = c * stagger;
                    view.getLocationInWindow(at);
                    float left = at[0] - rootAt[0], originTop = at[1] - rootAt[1];
                    int right = Math.min(w, Math.round(w + contentOffset));
                    if (clip != null) right = Math.min(right, clip.right);
                    int visibleLeft = Math.max(0, Math.max(Math.round(-left), clip == null ? 0 : clip.left));
                    int visibleWidth = right - visibleLeft;
                    widths[c] = right;
                    int visibleHeight = h - top;
                    if (visibleWidth <= 0 || visibleHeight <= 0) continue;
                    float cornerR = Math.min(radius, Math.min(w, visibleHeight) * 0.5f);
                    for (int k = 0; k < perCard && count < capacity; k++) {
                        float gx = visibleLeft + random.nextFloat() * visibleWidth;
                        float gy = top + random.nextFloat() * visibleHeight;
                        if (outsideCorner(gx, gy - top, w, visibleHeight, cornerR)) continue;
                        x[count] = left + gx;
                        y[count] = originTop + gy;
                        // The front sweeps right to left; a little jitter keeps its edge ragged.
                        float front = (right - gx) / Math.max(1f, right);
                        born[count] = starts[c] + sweepMs * Math.max(0f, Math.min(1f, front + 0.12f * (random.nextFloat() - 0.5f)));
                        // Blown up and to the left, some grains drifting back right; they slow down as they go.
                        vx[count] = density * (40f - 300f * random.nextFloat());
                        vy[count] = -density * (40f + 260f * random.nextFloat());
                        life[count] = 450f + (LIFE_MAX - 450f) * random.nextFloat();
                        alpha[count] = 0.55f + 0.45f * random.nextFloat();
                        small[count] = random.nextFloat() < 0.6f;
                        count++;
                    }
                }
                if (count == 0) return false;
                long total = starts[n - 1] + sweepMs + LIFE_MAX;
                // System UI's own clear starts once the last card is gone; the dust fades meanwhile.
                long handOver = starts[n - 1] + sweepMs + 60;
                effect = new Effect(rows, widths, starts, x, y, born, vx, vy, life, alpha, small, count, density, sweepMs);
                effect.setBounds(0, 0, rootW, rootH);
                overlay = root.getOverlay();
                overlay.add(effect);
                running = true;

                final ViewGroupOverlay finalOverlay = overlay;
                final Effect finalEffect = effect;
                ValueAnimator animator = ValueAnimator.ofFloat(0f, 1f).setDuration(total);
                animator.setInterpolator(new LinearInterpolator());
                boolean[] handed = {false};
                Runnable[] failsafeRef = new Runnable[1];
                View.OnAttachStateChangeListener detachCanceller = new View.OnAttachStateChangeListener() {
                    @Override public void onViewAttachedToWindow(View v) { }
                    @Override public void onViewDetachedFromWindow(View v) {
                        animator.cancel();
                    }
                };
                Runnable cleanupVisuals = () -> {
                    try { root.removeOnAttachStateChangeListener(detachCanceller); } catch (Throwable ignored) { }
                    try { finalOverlay.remove(finalEffect); } catch (Throwable ignored) { }
                };
                cleanupRef = cleanupVisuals;
                Runnable handOff = () -> {
                    if (handed[0]) return;
                    handed[0] = true;
                    if (failsafeRef[0] != null) MainHandler.INSTANCE.removeCallbacks(failsafeRef[0]);
                    try {
                        finish.accept(finalEffect);
                    } catch (Throwable t) {
                        Log.w("XNotify", "ClearParticles handoff failed", t);
                        restore(rows, finalEffect);
                        drainPendingDone();
                    } finally {
                        running = false;
                    }
                };
                Runnable handOffFailsafe = () -> {
                    if (handed[0]) return;
                    Log.w("XNotify", "ClearParticles watchdog triggered; forcing dismiss handoff");
                    cleanupVisuals.run();
                    try { animator.cancel(); } catch (Throwable ignored) { }
                    handOff.run();
                };
                failsafeRef[0] = handOffFailsafe;
                failsafeToRemove = handOffFailsafe;
                root.addOnAttachStateChangeListener(detachCanceller);
                animator.addUpdateListener(a -> {
                    finalEffect.now = a.getCurrentPlayTime();
                    // Once handed over, the cards are System UI's again.
                    if (!handed[0]) finalEffect.updateCards();
                    finalEffect.invalidateSelf();
                    if (finalEffect.now >= handOver) handOff.run();
                });
                animator.addListener(new AnimatorListenerAdapter() {
                    @Override public void onAnimationCancel(Animator animation) {
                        cleanupVisuals.run();
                        handOff.run();
                    }
                    @Override public void onAnimationEnd(Animator animation) {
                        cleanupVisuals.run();
                        handOff.run();
                    }
                });
                animator.start();
                MainHandler.INSTANCE.postDelayed(handOffFailsafe, handOver + 1_000L);
                return true;
            } catch (Throwable t) {
                if (failsafeToRemove != null) {
                    MainHandler.INSTANCE.removeCallbacks(failsafeToRemove);
                }
                if (cleanupRef != null) {
                    cleanupRef.run();
                } else if (overlay != null && effect != null) {
                    try { overlay.remove(effect); } catch (Throwable ignored) { }
                }
                running = false;
                restore(rows, effect);
                return false;
            }
        }

        /** Cuts each card back to the part the front has not reached yet. */
        private void updateCards() {
            for (int c = 0; c < cards.size(); c++) {
                View view = cards.get(c);
                if (view == null) continue;
                float progress = (now - cardStart[c]) / (float) sweepMs;
                if (progress <= 0f) continue;
                int shown = progress >= 1f ? 0 : Math.round(cardWidth[c] * (1f - progress));
                ClipState existing = SHOWN.get(view);
                if (existing == null || existing.owner != this) {
                    SHOWN.put(view, new ClipState(this, shown));
                    applyClip(view, shown);
                } else if (existing.shown != shown) {
                    existing.shown = shown;
                    applyClip(view, shown);
                }
                if (shown == 0) view.setTransitionAlpha(0f);
            }
        }

        static boolean outsideCorner(float cx, float cy, int w, int h, float r) {
            if (r <= 0f) return false;
            float dx = cx < r ? r - cx : cx > w - r ? cx - (w - r) : 0f;
            float dy = cy < r ? r - cy : cy > h - r ? cy - (h - r) : 0f;
            return dx * dx + dy * dy > r * r;
        }

        @Override
        public void draw(Canvas canvas) {
            Arrays.fill(bucketCount, 0);
            int alive = 0;
            for (int i = 0; i < count; i++) {
                float age = now - born[i];
                if (age < 0f || age >= life[i]) continue;
                float t = age / 1000f;
                float k = age / life[i];
                // Drag: the distance grows quickly at first and then levels off.
                // A soft start: grains hang at the edge for a moment before they are blown away.
                float eased = t * t / (t + 0.1f);
                float travel = (1f - (float) Math.exp(-2.2f * eased)) / 2.2f;
                float a = alpha[i] * (1f - k * k);
                int level = Math.min(LEVELS - 1, (int) (a * LEVELS));
                if (level <= 0) continue;
                int bucket = level * 2 + (small[i] ? 1 : 0);
                tmpX[alive] = x[i] + vx[i] * travel;
                tmpY[alive] = y[i] + vy[i] * travel;
                tmpBucket[alive] = (byte) bucket;
                bucketCount[bucket]++;
                alive++;
            }
            if (alive == 0) return;

            int offset = 0;
            for (int b = 2; b < BUCKETS; b++) {
                bucketStart[b] = offset;
                bucketCursor[b] = offset;
                offset += bucketCount[b] * 2;
            }
            for (int i = 0; i < alive; i++) {
                int b = tmpBucket[i];
                int pos = bucketCursor[b];
                drawBuf[pos] = tmpX[i];
                drawBuf[pos + 1] = tmpY[i];
                bucketCursor[b] = pos + 2;
            }
            for (int level = 1; level < LEVELS; level++) {
                paint.setAlpha((255 * level + 255) / LEVELS);
                for (int s = 0; s < 2; s++) {
                    int b = level * 2 + s;
                    int pts = bucketCount[b];
                    if (pts == 0) continue;
                    paint.setStrokeWidth(s == 1 ? 0.9f * dot : 1.4f * dot);
                    canvas.drawPoints(drawBuf, bucketStart[b], pts * 2, paint);
                }
            }
        }

        @Override public void setAlpha(int alpha) { }
        @Override public void setColorFilter(ColorFilter filter) { }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}

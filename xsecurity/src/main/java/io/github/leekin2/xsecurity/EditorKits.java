package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.app.Dialog;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.content.res.Resources;
import android.graphics.Canvas;
import android.graphics.Color;
import android.graphics.Paint;
import android.graphics.Rect;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.ViewParent;
import android.view.ViewTreeObserver;
import android.view.Window;
import android.widget.FrameLayout;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;

/**
 * Lock screen kits inside HyperOS's lock screen editor (long-press the lock screen), as in kashi's
 * HyperOS AOD mod: the kits show in the preview under the clock, framed like the clock's own
 * parts. (−) removes a kit, a tap opens the "Add kit" sheet, a long press then a drag up or down
 * places the kits and a drag sideways reorders them. Written anew for XApps; the editor runs in
 * com.miui.aod's ":keyguardeditor" process, which cannot write XApps' settings, so every change
 * goes to System UI at once and to XApps (KitsProvider), which saves it.
 */
final class EditorKits {
    private static final String TAG = "xapps.editor.kits";
    private static volatile Handler mainHandler;
    private static final ExecutorService SAVER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "XAod-EditorSaver");
        t.setDaemon(true);
        return t;
    });
    private static volatile Uri providerUri;

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) { h = new Handler(Looper.getMainLooper()); mainHandler = h; }
        return h;
    }

    private static Uri providerUri() {
        Uri u = providerUri;
        if (u == null) { u = Uri.parse("content://" + KitsProvider.AUTHORITY); providerUri = u; }
        return u;
    }

    private static List<String> order = new ArrayList<>();
    private static int chosenY;
    private static boolean tipShown;
    /** A gesture that turned into a pinch or a page swipe, passed to the editor to its end. */
    private static boolean handedOff;
    /** The gesture's own DOWN, replayed to the editor when the gesture is handed to it. */
    private static MotionEvent firstDown;
    /** True while that DOWN is replayed, so it goes straight to the editor. */
    private static boolean replaying;
    /** Counts the edits made here, so a slower load never undoes one. */
    private static volatile int edits;
    private static View.OnLayoutChangeListener layouts;
    private static WeakReference<View> layoutsOn = new WeakReference<>(null);
    private static WeakReference<Frame> current = new WeakReference<>(null);
    private static final WeakHashMap<View, Boolean> TEMPLATE_IN_EDITOR = new WeakHashMap<>();
    private static final WeakHashMap<View, Boolean> CLOCK_INIT_LISTENER_SET = new WeakHashMap<>();

    // Cached reflection handles for BaseTemplateView / BaseClockView / MiuiClockView.
    private static volatile Method templateGetClockLayer;
    private static volatile Method clockGetMiuiClockView;
    private static volatile Method clockAddInitListener;
    private static volatile Method miuiClockNotifBottom;

    // Cached com.miui.aod resource IDs (-1 = unresolved, 0 = absent).
    private static int idOverlayLayer = -1;
    private static int idTimeFrame = -1;
    private static int idSigFrame = -1;
    private static int idTextFrame = -1;

    private EditorKits() {
    }

    private static void resolveIds(Resources res) {
        if (idOverlayLayer >= 0 || res == null) return;
        idOverlayLayer = res.getIdentifier("kg_editor_overlay_layer", "id", "com.miui.aod");
        idTimeFrame = res.getIdentifier("kg_time_area_frame", "id", "com.miui.aod");
        idSigFrame = res.getIdentifier("kg_signature_area_frame", "id", "com.miui.aod");
        idTextFrame = res.getIdentifier("kg_text_area_frame", "id", "com.miui.aod");
    }

    private static void clearFirstDown() {
        if (firstDown != null) {
            firstDown.recycle();
            firstDown = null;
        }
    }

    static void install(Hooks hooks, ClassLoader loader) throws Throwable {
        SharedPreferences prefs = Features.preferences();
        order = LockKits.filterSupported(Features.currentApplication(), LockKits.stored(prefs));
        chosenY = Features.intValue(Features.AOD_KITS_Y, 0);
        LockKits.grid = LockKits.Grid.read(prefs == null ? null : prefs.getString(Features.AOD_KITS_GRID, null));
        LockKits.square = Features.flag(Features.AOD_KITS_SQUARE, false);
        // Primary HyperOS 3/4/Android 17 attachment: every lock screen template extends
        // BaseTemplateView and hosts its clock inside getClockLayer() (BaseClockView).
        try {
            Class<?> baseTemplate = Class.forName("com.miui.keyguard.editor.edit.base.BaseTemplateView", false, loader);
            Class<?> homeTemplate = null;
            try { homeTemplate = Class.forName("com.miui.keyguard.editor.edit.base.HomeTemplateView", false, loader); }
            catch (ClassNotFoundException ignored) { }
            final Class<?> finalHomeTemplate = homeTemplate;
            for (String methodName : new String[] {"onAttachedToWindow", "onClockInfoUpdate"}) {
                try {
                    Method m = baseTemplate.getDeclaredMethod(methodName);
                    hooks.install(m, chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        if (self instanceof View && (finalHomeTemplate == null || !finalHomeTemplate.isInstance(self))) {
                            View template = (View) self;
                            reload(template.getContext());
                            template.post(() -> retryTemplateAttach(template, 0));
                        }
                        return result;
                    });
                } catch (NoSuchMethodException ignored) { }
            }
        } catch (Throwable t) {
            hooks.error("editor kits: BaseTemplateView unavailable", t);
        }

        // Secondary fallback for legacy templates that expose kg_editor_overlay_layer.
        try {
            Class<?> fragment = Class.forName("com.miui.keyguard.editor.edit.EditFragment", false, loader);
            Method created = fragment.getDeclaredMethod("onViewCreated", View.class, Bundle.class);
            hooks.install(created, chain -> {
                Object result = chain.proceed();
                Object arg0 = chain.getArg(0);
                if (!(arg0 instanceof View)) return result;
                View view = (View) arg0;
                reload(view.getContext());
                view.post(() -> {
                    try {
                        View root = view.getRootView();
                        if (root == null) return;
                        ensure(root);
                        // One listener at a time, on the newest editor view (its old one goes away with it).
                        View old = layoutsOn.get();
                        if (old != null && layouts != null) old.removeOnLayoutChangeListener(layouts);
                        layouts = (v, l, t, r, b, ol, ot, or, ob) -> {
                            try { ensure(v); } catch (Throwable ignored) { }
                        };
                        root.addOnLayoutChangeListener(layouts);
                        layoutsOn = new WeakReference<>(root);
                    } catch (Throwable t) { hooks.error("editor kits", t); }
                });
                return result;
            });
        } catch (Throwable ignored) { }
        // The editor handles touches over the preview itself; touches on the kits go to them.
        Class<?> combine = Class.forName("com.miui.keyguard.editor.edit.base.CombineEditView", false, loader);
        Method dispatch = combine.getDeclaredMethod("dispatchTouchEvent", MotionEvent.class);
        hooks.install(dispatch, chain -> {
            Object selfObj = chain.getThisObject();
            Object eventObj = chain.getArg(0);
            if (!(selfObj instanceof View) || !(eventObj instanceof MotionEvent)) return chain.proceed();
            View self = (View) selfObj;
            MotionEvent event = (MotionEvent) eventObj;
            if (replaying) return chain.proceed();
            int action = event.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                handedOff = false;
                clearFirstDown();
                firstDown = MotionEvent.obtain(event);
            }
            if (handedOff) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    handedOff = false;
                    clearFirstDown();
                }
                return chain.proceed();
            }
            Frame frame = Frame.tracking;
            if (frame != null && !frame.isAttachedToWindow()) {
                frame.cancelTouch();
                frame = null;
            }
            if (action == MotionEvent.ACTION_DOWN && frame != null) {
                frame.cancelTouch();
                frame = null;
            }
            if (frame != null && !frame.dragging && firstDown != null
                    && (action == MotionEvent.ACTION_POINTER_DOWN || (action == MotionEvent.ACTION_MOVE && frame.movedPastSlop(event)))) {
                // A second finger, or a finger that moves before the long press: a pinch or a
                // page swipe for the editor. It gets the gesture's own DOWN now, then the rest.
                frame.cancelTouch();
                handedOff = true;
                MotionEvent replay = firstDown;
                firstDown = null;
                replaying = true;
                try { self.dispatchTouchEvent(replay); }
                finally {
                    replaying = false;
                    replay.recycle();
                }
                return chain.proceed();
            }
            if (frame == null && action == MotionEvent.ACTION_DOWN) {
                View found = self.findViewWithTag(TAG);
                if (found instanceof Frame && ((Frame) found).contains(event.getRawX(), event.getRawY())) frame = (Frame) found;
            }
            if (frame == null) {
                if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) clearFirstDown();
                return chain.proceed();
            }
            frame.touch(event);
            if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) clearFirstDown();
            return true;
        });
    }

    private static boolean inEditor(View view) {
        for (ViewParent p = view.getParent(); p != null; p = p.getParent()) {
            if (p.getClass().getName().endsWith("CombineEditView")) return true;
        }
        return false;
    }

    private static void retryTemplateAttach(View template, int attempt) {
        if (template == null || !template.isAttachedToWindow()) return;
        if (!TEMPLATE_IN_EDITOR.containsKey(template)) {
            if (!inEditor(template)) {
                if (attempt < 8) template.postDelayed(() -> retryTemplateAttach(template, attempt + 1), 250L);
                return;
            }
            TEMPLATE_IN_EDITOR.put(template, Boolean.TRUE);
        }
        if (attachToTemplate(template)) return;
        if (attempt < 24) template.postDelayed(() -> retryTemplateAttach(template, attempt + 1), 250L);
    }

    private static boolean attachToTemplate(View template) {
        try {
            Object clockLayerObj = callNoArg(template, "getClockLayer", templateGetClockLayer, m -> templateGetClockLayer = m);
            if (!(clockLayerObj instanceof FrameLayout)) return false;
            FrameLayout clockLayer = (FrameLayout) clockLayerObj;
            View miuiClock = getMiuiClockView(clockLayer);
            if (miuiClock == null) return false;
            if (!CLOCK_INIT_LISTENER_SET.containsKey(clockLayer)) {
                CLOCK_INIT_LISTENER_SET.put(clockLayer, Boolean.TRUE);
                try {
                    Method addInit = clockAddInitListener;
                    if (addInit == null) {
                        addInit = clockLayer.getClass().getMethod("addMiuiClockViewInitListener", Runnable.class);
                        addInit.setAccessible(true);
                        clockAddInitListener = addInit;
                    }
                    addInit.invoke(clockLayer, (Runnable) () -> template.post(() -> retryTemplateAttach(template, 0)));
                } catch (Throwable ignored) { }
            }
            // If legacy fallback already placed a Frame on this template's overlay layer, avoid duplicates.
            View existing = template.findViewWithTag(TAG);
            Frame frame;
            if (existing instanceof Frame && existing.getParent() == clockLayer) {
                frame = (Frame) existing;
            } else {
                if (existing instanceof Frame && existing.getParent() instanceof ViewGroup) {
                    ((ViewGroup) existing.getParent()).removeView(existing);
                }
                frame = new Frame(clockLayer.getContext(), clockLayer);
                frame.setTag(TAG);
                clockLayer.addView(frame, new FrameLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                frame.rebuild();
            }
            frame.bindClockView(miuiClock);
            frame.place();
            if (!tipShown && frame.getHeight() > 0) {
                tipShown = true;
                frame.post(frame::tip);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static View getMiuiClockView(View clockLayer) {
        Object v = callNoArg(clockLayer, "getMiuiClockView", clockGetMiuiClockView, m -> clockGetMiuiClockView = m);
        return v instanceof View ? (View) v : null;
    }

    private static Object callNoArg(Object target, String name, Method cached, java.util.function.Consumer<Method> cache) {
        if (target == null) return null;
        try {
            Method m = cached;
            if (m == null || !m.getDeclaringClass().isInstance(target)) {
                m = findMethod(target.getClass(), name);
                if (m == null) return null;
                cache.accept(m);
            }
            return m.invoke(target);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    private static int offsetTop(View child, View ancestor) {
        int top = 0;
        View cur = child;
        while (cur != null && cur != ancestor) {
            top += cur.getTop();
            ViewParent p = cur.getParent();
            cur = p instanceof View ? (View) p : null;
        }
        return top;
    }

    /** Puts the kits frame into the current template's overlay layer if BaseTemplateView didn't attach one. */
    private static void ensure(View root) {
        if (root == null) return;
        if (root.findViewWithTag(TAG) instanceof Frame) {
            Frame existing = (Frame) root.findViewWithTag(TAG);
            existing.place();
            return;
        }
        Context context = root.getContext();
        resolveIds(context.getResources());
        if (idOverlayLayer <= 0) return;
        View layer = root.findViewById(idOverlayLayer);
        if (!(layer instanceof FrameLayout) || layer.getWidth() <= 0) return;
        View mine = layer.findViewWithTag(TAG);
        Frame frame;
        if (mine instanceof Frame) {
            frame = (Frame) mine;
        } else {
            frame = new Frame(layer.getContext(), (FrameLayout) layer);
            frame.setTag(TAG);
            ((FrameLayout) layer).addView(frame, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            frame.rebuild();
        }
        frame.place();
        if (!tipShown && frame.getHeight() > 0) {
            tipShown = true;
            frame.post(frame::tip);
        }
    }

    /**
     * Reads the kits as XApps has them now: this process's own copy of the settings dates from
     * when it started, and the kits may have changed in XApps since.
     */
    static void reload(Context context) {
        if (context == null) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        int before = edits;
        SAVER.execute(() -> {
            Bundle out;
            try { out = app.getContentResolver().call(providerUri(), KitsProvider.LOAD, null, null); } catch (Throwable t) { out = null; }
            if (out == null || !out.getBoolean("loaded")) return;
            List<String> list = new ArrayList<>();
            String text = out.getString("order", "");
            if (text != null) {
                for (String raw : text.split(",")) {
                    String id = raw.trim();
                    if (LockKits.isKitSupported(app, id) && !list.contains(id)) list.add(id);
                }
            }
            int y = Math.max(0, Math.min(900, out.getInt("y", 0)));
            LockKits.Grid grid = LockKits.Grid.read(out.getString("grid"));
            boolean square = out.getBoolean("square", LockKits.square);
            mainHandler().post(() -> {
                if (edits != before) return;
                Frame frame = current.get();
                if (frame != null && (frame.dragging || Frame.tracking == frame)) {
                    // Busy with a kit: look again once the finger is up.
                    frame.scheduleReload(app);
                    return;
                }
                if (list.equals(order) && y == chosenY && grid == LockKits.grid && square == LockKits.square) return;
                LockKits.grid = grid;
                LockKits.square = square;
                order = list;
                chosenY = y;
                if (frame != null && frame.isAttachedToWindow()) {
                    frame.rebuild();
                    frame.place();
                }
            });
        });
    }

    /** System UI shows the change at once; XApps keeps it (see KitsProvider). */
    private static void save(Context context, boolean withY) {
        edits++;
        String text = String.join(",", order);
        int y = chosenY;
        String grid = LockKits.grid.name();
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SAVER.execute(() -> {
            boolean saved = false;
            boolean onAod = false;
            boolean hideNotif = false;
            try {
                Bundle extras = new Bundle();
                extras.putString("order", text);
                extras.putString("grid", grid);
                // The place only when it was changed here, so a stale copy never overwrites it.
                if (withY) extras.putInt("y", y);
                Bundle out = app.getContentResolver().call(providerUri(), KitsProvider.SAVE, null, extras);
                if (out != null && out.getBoolean("saved")) {
                    saved = true;
                    onAod = out.getBoolean("on_aod", Features.flag(Features.AOD_KITS_ON_AOD, false));
                    hideNotif = out.getBoolean("hide_notif", Features.flag(Features.AOD_KITS_HIDE_NOTIF, false));
                }
            } catch (Throwable ignored) { }
            for (String targetPkg : new String[] {"com.android.systemui", "com.miui.aod"}) {
                try {
                    Intent tell = new Intent(AodOverlay.ACTION_KITS).setPackage(targetPkg)
                            .putExtra("order", text).putExtra("grid", grid);
                    // Only include on_aod/hide_notif when KitsProvider.SAVE succeeded so stale
                    // :keyguardeditor prefs never clobber live choices made in KitsActivity.
                    if (saved) {
                        tell.putExtra("on_aod", onAod).putExtra("hide_notif", hideNotif);
                    }
                    if (withY) tell.putExtra("y", y);
                    app.sendBroadcast(tell);
                } catch (Throwable ignored) { }
            }
        });
    }

    /** The kits in the preview: real kits drawn at the preview's scale, with a frame and badges. */
    static final class Frame extends FrameLayout {
        static Frame tracking;
        private final FrameLayout layer;
        private final LinearLayout kits;
        private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG), minus = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<LockKits.Kit> workKits = new ArrayList<>();
        private final float[] workBox = new float[4];
        private final int[] workLoc = new int[2];
        private final float[] workLocal = new float[2];
        private final Rect workRect = new Rect();
        private final float density;
        private float scale = 1f;
        private Context scaled;
        private float downX, downY, startTy;
        private boolean moved, dragging;
        private int removeAt = -1, dragAt = -1;
        private final Runnable longPress = this::startDrag;
        private Runnable reloadTask;
        private WeakReference<View> timeFrameRef = new WeakReference<>(null);
        private WeakReference<View> miuiClockRef = new WeakReference<>(null);
        private WeakReference<TextView> activeTip = new WeakReference<>(null);
        private Dialog activeSheet;
        private WeakReference<ViewTreeObserver> watchedVto = new WeakReference<>(null);
        private boolean watchRegistered;
        private final View.OnLayoutChangeListener clockRelayout = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (t != ot || b != ob) post(this::place);
        };

        Frame(Context context, FrameLayout layer) {
            super(context);
            this.layer = layer;
            this.density = context.getResources().getDisplayMetrics().density;
            resolveIds(context.getResources());
            kits = new LinearLayout(context);
            addView(kits, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            setWillNotDraw(false);
            badge.setColor(Color.WHITE);
            minus.setColor(Color.BLACK);
            minus.setStrokeCap(Paint.Cap.ROUND);
        }

        void scheduleReload(Context app) {
            if (reloadTask != null) removeCallbacks(reloadTask);
            reloadTask = () -> {
                reloadTask = null;
                if (isAttachedToWindow()) reload(app);
            };
            postDelayed(reloadTask, 600);
        }

        void bindClockView(View miuiClock) {
            View prev = miuiClockRef.get();
            if (prev == miuiClock) return;
            if (prev != null) prev.removeOnLayoutChangeListener(clockRelayout);
            miuiClockRef = new WeakReference<>(miuiClock);
            if (miuiClock != null) miuiClock.addOnLayoutChangeListener(clockRelayout);
        }

        private View timeFrame() {
            View v = timeFrameRef.get();
            if (v != null && v.isAttachedToWindow()) return v;
            if (idTimeFrame <= 0) return null;
            v = layer.findViewById(idTimeFrame);
            if (v == null && layer.getRootView() != null) v = layer.getRootView().findViewById(idTimeFrame);
            timeFrameRef = new WeakReference<>(v);
            return v;
        }

        private Boolean shownEditing;
        private float shownAlpha = -1f;
        private final ViewTreeObserver.OnPreDrawListener watch = () -> {
            // The editor fades its parts' frames in and out (edit / full preview) without a
            // layout pass: follow it every frame and redraw when it changes.
            boolean now = editing();
            float a = frameAlpha();
            if (shownEditing == null || shownEditing != now || Math.abs(a - shownAlpha) > 0.01f) {
                shownEditing = now;
                shownAlpha = a;
                invalidate();
            }
            return true;
        };

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            current = new WeakReference<>(this);
            if (!watchRegistered) {
                ViewTreeObserver vto = getViewTreeObserver();
                if (vto.isAlive()) {
                    vto.addOnPreDrawListener(watch);
                    watchedVto = new WeakReference<>(vto);
                    watchRegistered = true;
                }
            }
        }

        @Override
        protected void onDetachedFromWindow() {
            if (watchRegistered) {
                ViewTreeObserver oldVto = watchedVto.get();
                if (oldVto != null && oldVto.isAlive()) oldVto.removeOnPreDrawListener(watch);
                ViewTreeObserver curVto = getViewTreeObserver();
                if (curVto != null && curVto != oldVto && curVto.isAlive()) curVto.removeOnPreDrawListener(watch);
                watchedVto = new WeakReference<>(null);
                watchRegistered = false;
            }
            mainHandler().removeCallbacks(longPress);
            if (reloadTask != null) {
                removeCallbacks(reloadTask);
                reloadTask = null;
            }
            if (tracking == this) {
                tracking = null;
                clearFirstDown();
            }
            dragging = false;
            if (activeSheet != null) {
                try { if (activeSheet.isShowing()) activeSheet.dismiss(); } catch (Throwable ignored) { }
                activeSheet = null;
            }
            TextView tip = activeTip.get();
            if (tip != null && tip.getParent() == layer) {
                layer.removeView(tip);
            }
            activeTip = new WeakReference<>(null);
            View prevClock = miuiClockRef.get();
            if (prevClock != null) prevClock.removeOnLayoutChangeListener(clockRelayout);
            miuiClockRef = new WeakReference<>(null);
            if (current.get() == this) current = new WeakReference<>(null);
            super.onDetachedFromWindow();
        }

        /** The preview is the screen made smaller: draw the kits in a context with that density. */
        private Context scaledContext() {
            int screen = getResources().getDisplayMetrics().widthPixels;
            float s = layer.getWidth() > 0 && screen > 0 ? layer.getWidth() / (float) screen : 0.72f;
            if (scaled == null || Math.abs(s - scale) > 0.01f) {
                scale = s;
                Configuration c = new Configuration(getResources().getConfiguration());
                c.densityDpi = Math.max(80, Math.round(c.densityDpi * s));
                scaled = getContext().createConfigurationContext(c);
            }
            return scaled;
        }

        void rebuild() {
            LockKits.build(scaledContext(), kits, order, true);
            Drawable frame = null;
            View sample = idSigFrame <= 0 ? null : layer.findViewById(idSigFrame);
            if (sample != null && sample.getBackground() != null && sample.getBackground().getConstantState() != null) {
                frame = sample.getBackground().getConstantState().newDrawable().mutate();
            }
            if (frame == null) {
                GradientDrawable g = new GradientDrawable();
                g.setColor(0x14FFFFFF);
                g.setStroke(Math.max(1, Math.round(1.2f * density)), 0x99FFFFFF);
                g.setCornerRadius(16 * density * scale);
                frame = g;
            }
            setBackground(order.isEmpty() ? empty() : frame);
            int pad = Math.round(10 * density * scale);
            setPadding(pad, pad, pad, pad);
            setMinimumHeight(Math.round(56 * density * scale));
            invalidate();
        }

        /** An empty list still shows a frame to tap, with a plus. */
        private Drawable empty() {
            GradientDrawable g = new GradientDrawable();
            g.setColor(0x14FFFFFF);
            g.setStroke(Math.max(1, Math.round(1.2f * density)), 0x99FFFFFF, 8 * density, 6 * density);
            g.setCornerRadius(16 * density * scale);
            return g;
        }

        /** The top for "right under the clock": uses MiuiClockView bottom plus legacy frame fallback. */
        private int autoTop() {
            int pad = Math.round(12 * density * scale);
            int bottom = 0;
            View clock = miuiClockRef.get();
            if (clock == null) clock = getMiuiClockView(layer);
            if (clock != null && clock.getHeight() > 0) {
                int baseOffset = offsetTop(clock, layer);
                int notifBottom = readNotifClockBottom(clock);
                if (notifBottom > 0) bottom = Math.max(bottom, baseOffset + notifBottom);
                int childBottom = visibleContentBottom(clock, this);
                if (childBottom > 0) bottom = Math.max(bottom, baseOffset + childBottom + pad);
                if (bottom == 0) bottom = baseOffset + Math.round(clock.getHeight() * 0.36f);
            }
            bottom = maxVisibleBottom(bottom, idTimeFrame);
            bottom = maxVisibleBottom(bottom, idSigFrame);
            bottom = maxVisibleBottom(bottom, idTextFrame);
            if (bottom == 0) bottom = Math.round(layer.getHeight() * 0.32f);
            return bottom + Math.round(8 * density * scale);
        }

        private static int readNotifClockBottom(View clock) {
            Object v = callNoArg(clock, "getNotificationClockBottom", miuiClockNotifBottom, m -> miuiClockNotifBottom = m);
            if (v instanceof Integer && (Integer) v > 0 && (Integer) v < clock.getHeight() * 0.75f) {
                return (Integer) v;
            }
            return -1;
        }

        private static int visibleContentBottom(View root, View exclude) {
            if (root == null || root == exclude || root.getVisibility() != VISIBLE || root.getAlpha() <= 0.02f) return -1;
            int maxBottom = -1;
            int rootH = root.getHeight();
            if (root instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) root;
                for (int i = 0; i < g.getChildCount(); i++) {
                    View c = g.getChildAt(i);
                    if (c == exclude || c.getVisibility() != VISIBLE || c.getAlpha() <= 0.02f) continue;
                    int h = c.getHeight();
                    if (h <= 0) continue;
                    if (c instanceof ViewGroup && h > rootH * 0.7f) {
                        int sub = visibleContentBottom(c, exclude);
                        if (sub > 0) maxBottom = Math.max(maxBottom, c.getTop() + sub);
                    } else if (h <= rootH * 0.7f) {
                        maxBottom = Math.max(maxBottom, c.getBottom());
                    }
                }
            }
            return maxBottom;
        }

        private int maxVisibleBottom(int currentMax, int id) {
            if (id <= 0) return currentMax;
            View v = layer.findViewById(id);
            return v != null && v.getVisibility() == VISIBLE && v.getHeight() > 0 ? Math.max(currentMax, v.getBottom()) : currentMax;
        }

        private int[] sides() {
            View v = timeFrame();
            if (v != null && v.getWidth() > 0) return new int[] {v.getLeft(), v.getRight()};
            int m = Math.round(layer.getWidth() * 0.03f);
            return new int[] {m, layer.getWidth() - m};
        }

        void place() {
            if (dragging || layer.getWidth() <= 0 || layer.getHeight() <= 0) return;
            if (!(getLayoutParams() instanceof LayoutParams)) return;
            int[] side = sides();
            int auto = autoTop();
            int top = AodOverlay.computeKitsTop(layer.getHeight(), auto, getHeight(), chosenY);
            LayoutParams lp = (LayoutParams) getLayoutParams();
            int width = Math.max(0, side[1] - side[0]);
            if (lp.leftMargin != side[0] || lp.topMargin != top || lp.width != width) {
                lp.leftMargin = side[0];
                lp.topMargin = top;
                lp.width = width;
                setLayoutParams(lp);
            }
        }

        /** How much the editor shrinks the template on screen (it scales the whole page). */
        private float screenScale() {
            if (layer.getWidth() > 0 && layer.getGlobalVisibleRect(workRect) && workRect.width() > 0) {
                return Math.max(0.1f, workRect.width() / (float) layer.getWidth());
            }
            return 1f;
        }

        boolean contains(float rawX, float rawY) {
            if (getVisibility() != VISIBLE || getWidth() == 0 || !editing()) return false;
            getLocationOnScreen(workLoc);
            float k = screenScale(), pad = 10 * density;
            return rawX >= workLoc[0] - pad && rawX <= workLoc[0] + getWidth() * k + pad
                    && rawY >= workLoc[1] - pad && rawY <= workLoc[1] + getHeight() * k + pad;
        }

        /** The clock's own frame's fade, so ours looks the same. */
        private float frameAlpha() {
            View v = timeFrame();
            return v == null ? 1f : Math.max(0f, Math.min(1f, v.getAlpha()));
        }

        /** The editor shows the parts' frames while editing, not in its full preview. */
        private boolean editing() {
            View v = timeFrame();
            return v == null || (v.isShown() && v.getAlpha() > 0.05f);
        }

        private List<LockKits.Kit> kitViews() {
            workKits.clear();
            collect(kits, workKits);
            return workKits;
        }

        private static void collect(View v, List<LockKits.Kit> out) {
            if (v instanceof LockKits.Kit) { out.add((LockKits.Kit) v); return; }
            if (v instanceof ViewGroup) {
                ViewGroup g = (ViewGroup) v;
                for (int i = 0; i < g.getChildCount(); i++) collect(g.getChildAt(i), out);
            }
        }

        /** Fills {@code workBox} with a kit's box in this view's coordinates. */
        private float[] box(View kit) {
            float x = 0, y = 0;
            for (View v = kit; v != this && v != null; v = (View) v.getParent()) {
                x += v.getLeft() + v.getTranslationX();
                y += v.getTop() + v.getTranslationY();
                if (!(v.getParent() instanceof View)) break;
            }
            workBox[0] = x;
            workBox[1] = y;
            workBox[2] = x + kit.getWidth();
            workBox[3] = y + kit.getHeight();
            return workBox;
        }

        private float badgeRadius() { return 9 * density * scale; }

        @Override
        public void draw(Canvas canvas) {
            boolean edit = editing();
            if (getBackground() != null) getBackground().setAlpha(edit ? Math.round(255 * frameAlpha()) : 0);
            super.draw(canvas);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (!editing()) return;
            int alpha = Math.round(255 * frameAlpha());
            if (alpha <= 0) return;
            float r = badgeRadius();
            badge.setAlpha(alpha);
            minus.setColor(Color.BLACK);
            minus.setAlpha(alpha);
            minus.setStrokeWidth(Math.max(1.5f, 2f * density * scale));
            List<LockKits.Kit> views = kitViews();
            for (int i = 0; i < views.size(); i++) {
                float[] b = box(views.get(i));
                float cx = b[2] - r * 0.6f, cy = b[1] + r * 0.6f;
                canvas.drawCircle(cx, cy, r, badge);
                canvas.drawLine(cx - r * 0.45f, cy, cx + r * 0.45f, cy, minus);
            }
            if (order.isEmpty()) {
                float cx = getWidth() / 2f, cy = getHeight() / 2f, s = 10 * density * scale;
                minus.setColor(Color.WHITE);
                minus.setAlpha(alpha);
                canvas.drawLine(cx - s, cy, cx + s, cy, minus);
                canvas.drawLine(cx, cy - s, cx, cy + s, minus);
                minus.setColor(Color.BLACK);
            }
        }

        private int indexAt(float x, float y, boolean badgeOnly) {
            List<LockKits.Kit> views = kitViews();
            float br = badgeRadius();
            float r = br * 1.8f;
            for (int i = 0; i < views.size(); i++) {
                float[] b = box(views.get(i));
                if (badgeOnly) {
                    float cx = b[2] - br * 0.6f, cy = b[1] + br * 0.6f;
                    if ((x - cx) * (x - cx) + (y - cy) * (y - cy) <= r * r) return i;
                } else if (x >= b[0] && x <= b[2] && y >= b[1] - 20 && y <= b[3] + 20) {
                    return i;
                }
            }
            return -1;
        }

        private float[] local(MotionEvent e) {
            getLocationOnScreen(workLoc);
            float k = screenScale();
            workLocal[0] = (e.getRawX() - workLoc[0]) / k;
            workLocal[1] = (e.getRawY() - workLoc[1]) / k;
            return workLocal;
        }

        /** The editor takes over this gesture (a second finger came down before the long press). */
        boolean movedPastSlop(MotionEvent e) {
            int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
            return Math.hypot(e.getRawX() - downX, e.getRawY() - downY) > slop;
        }

        void cancelTouch() {
            mainHandler().removeCallbacks(longPress);
            if (tracking == this) tracking = null;
            if (dragging) {
                dragging = false;
                setTranslationY(0);
                animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start();
            }
            moved = true;
            removeAt = -1;
        }

        @Override
        public void onWindowFocusChanged(boolean hasWindowFocus) {
            super.onWindowFocusChanged(hasWindowFocus);
            // Back from XApps' kit page or from the background: take the kits as stored now.
            if (hasWindowFocus) reload(getContext());
        }

        void touch(MotionEvent e) {
            int slop = ViewConfiguration.get(getContext()).getScaledTouchSlop();
            switch (e.getActionMasked()) {
                case MotionEvent.ACTION_DOWN: {
                    tracking = this;
                    downX = e.getRawX();
                    downY = e.getRawY();
                    moved = false;
                    dragging = false;
                    startTy = getTranslationY();
                    float[] p = local(e);
                    removeAt = indexAt(p[0], p[1], true);
                    dragAt = indexAt(p[0], p[1], false);
                    mainHandler().removeCallbacks(longPress);
                    mainHandler().postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    float k = screenScale();
                    float dx = (e.getRawX() - downX) / k, dy = (e.getRawY() - downY) / k;
                    if (!dragging) {
                        if (Math.abs(dx) > slop || Math.abs(dy) > slop) {
                            moved = true;
                            mainHandler().removeCallbacks(longPress);
                        }
                        break;
                    }
                    if (!(getLayoutParams() instanceof LayoutParams)) break;
                    LayoutParams lp = (LayoutParams) getLayoutParams();
                    float min = Math.round(layer.getHeight() * 0.06f) - lp.topMargin;
                    float max = Math.max(min, layer.getHeight() * 0.9f - getHeight() - lp.topMargin);
                    setTranslationY(Math.max(min, Math.min(max, startTy + dy)));
                    // Sideways: the held kit takes the place of the kit under the finger.
                    float[] p = local(e);
                    int over = indexAt(p[0], p[1] - getTranslationY() + startTy, false);
                    if (dragAt >= 0 && over >= 0 && over != dragAt && dragAt < order.size() && over < order.size()) {
                        String id = order.remove(dragAt);
                        order.add(over, id);
                        int total = 0;
                        for (List<String> r : LockKits.rows(order)) total += r.size();
                        if (total != order.size()) { order.remove(over); order.add(dragAt, id); }
                        else { dragAt = over; rebuild(); performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK); }
                    }
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    mainHandler().removeCallbacks(longPress);
                    if (tracking == this) tracking = null;
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    if (dragging) {
                        endDrag();
                    } else if (up && !moved) {
                        if (removeAt >= 0 && removeAt < order.size()) {
                            order.remove(removeAt);
                            rebuild();
                            place();
                            save(getContext(), false);
                        } else {
                            sheet();
                        }
                    }
                    dragging = false;
                    break;
                }
                default:
                    break;
            }
        }

        private void startDrag() {
            if (moved || !isAttachedToWindow() || tracking != this) return;
            dragging = true;
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            animate().scaleX(1.04f).scaleY(1.04f).alpha(0.9f).setDuration(120).start();
        }

        private void endDrag() {
            animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start();
            if (getLayoutParams() instanceof LayoutParams) {
                LayoutParams lp = (LayoutParams) getLayoutParams();
                int top = Math.round(lp.topMargin + getTranslationY());
                int auto = autoTop();
                chosenY = Math.abs(top - auto) <= Math.round(6 * density)
                        ? 0
                        : Math.max(60, Math.min(900, Math.round(top * 1000f / Math.max(1, layer.getHeight()))));
            }
            setTranslationY(0);
            dragging = false;
            place();
            save(getContext(), true);
        }

        /** A short hint the first time, as in kashi's editor. */
        void tip() {
            if (!isAttachedToWindow() || !(getLayoutParams() instanceof LayoutParams)) return;
            TextView hint = new TextView(getContext());
            hint.setText(words()[0]);
            hint.setTextColor(Color.WHITE);
            hint.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            int h = Math.round(12 * density), v = Math.round(8 * density);
            hint.setPadding(h, v, h, v);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xE6202124);
            bg.setCornerRadius(10 * density);
            hint.setBackground(bg);
            LayoutParams own = (LayoutParams) getLayoutParams();
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(own.width, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = own.leftMargin;
            lp.topMargin = Math.max(0, own.topMargin - Math.round(52 * density));
            layer.addView(hint, lp);
            activeTip = new WeakReference<>(hint);
            hint.postDelayed(() -> {
                if (hint.getParent() == layer) layer.removeView(hint);
            }, 4500);
        }

        /** The "Add kit" sheet over the bottom of the editor. */
        private void sheet() {
            if (!isAttachedToWindow()) return;
            if (activeSheet != null && activeSheet.isShowing()) return;
            Context context = getContext();
            if (context instanceof Activity) {
                Activity a = (Activity) context;
                if (a.isFinishing() || a.isDestroyed()) return;
            }
            Dialog dialog = new Dialog(context);
            dialog.requestWindowFeature(Window.FEATURE_NO_TITLE);
            float dp = density;
            LinearLayout box = new LinearLayout(context);
            box.setOrientation(LinearLayout.VERTICAL);
            int pad = Math.round(18 * dp);
            box.setPadding(pad, Math.round(9 * dp), pad, 0);
            GradientDrawable bg = new GradientDrawable();
            bg.setColor(0xD9202025);
            bg.setCornerRadii(new float[] {28 * dp, 28 * dp, 28 * dp, 28 * dp, 0, 0, 0, 0});

            View grip = new View(context);
            GradientDrawable gripBg = new GradientDrawable();
            gripBg.setColor(0x66FFFFFF);
            gripBg.setCornerRadius(3 * dp);
            grip.setBackground(gripBg);
            LinearLayout.LayoutParams gp = new LinearLayout.LayoutParams(Math.round(36 * dp), Math.round(4 * dp));
            gp.gravity = Gravity.CENTER_HORIZONTAL;
            gp.bottomMargin = Math.round(10 * dp);
            box.addView(grip, gp);

            FrameLayout head = new FrameLayout(context);
            TextView title = new TextView(context);
            title.setText(words()[1]);
            title.setTextColor(Color.WHITE);
            title.setTextSize(TypedValue.COMPLEX_UNIT_SP, 17);
            head.addView(title, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            View close = new CloseGlyphView(context, dp);
            close.setContentDescription("Close");
            close.setOnClickListener(v -> dialog.dismiss());
            int closeSize = Math.round(28 * dp);
            head.addView(close, new FrameLayout.LayoutParams(closeSize, closeSize, Gravity.END | Gravity.CENTER_VERTICAL));
            LinearLayout.LayoutParams hp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
            hp.bottomMargin = Math.round(8 * dp);
            box.addView(head, hp);

            TextView layout = new TextView(context);
            layout.setText(LockKits.gridTitle() + "  " + LockKits.grid.label);
            layout.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            layout.setTextColor(Color.WHITE);
            layout.setPadding(0, 0, 0, Math.round(10 * dp));
            layout.setOnClickListener(v -> LockKits.chooseGrid(context, order, selected -> {
                LockKits.grid = selected;
                layout.setText(LockKits.gridTitle() + "  " + selected.label);
                rebuild();
                place();
                save(context, false);
            }));
            box.addView(layout);
            LinearLayout catalog = new LinearLayout(context);
            catalog.setOrientation(LinearLayout.VERTICAL);
            catalog.setPadding(0, 0, 0, Math.round(22 * dp));
            List<LockKits.Kit> shown = new ArrayList<>();
            List<View> cells = new ArrayList<>();
            List<String> ids = new ArrayList<>();
            LinearLayout row = null;
            int inRow = 0;
            for (String id : LockKits.availableEditorKits(context)) {
                boolean wide = LockKits.wide(id);
                int per = wide ? 2 : 4;
                if (row == null || inRow >= per || (wide && row.getTag() == null) || (!wide && Boolean.TRUE.equals(row.getTag()))) {
                    row = new LinearLayout(context);
                    row.setOrientation(LinearLayout.HORIZONTAL);
                    row.setTag(wide ? Boolean.TRUE : null);
                    LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    rp.bottomMargin = Math.round(14 * dp);
                    catalog.addView(row, rp);
                    inRow = 0;
                }
                LinearLayout cell = new LinearLayout(context);
                cell.setOrientation(LinearLayout.VERTICAL);
                cell.setGravity(Gravity.CENTER_HORIZONTAL);
                LockKits.Kit kit = new LockKits.Kit(context, id);
                int size = Math.round(54 * dp);
                cell.addView(kit, new LinearLayout.LayoutParams(wide ? size * 2 + Math.round(16 * dp) : size, size));
                if (!wide) {
                    TextView name = new TextView(context);
                    name.setText(KitsActivity.name(id));
                    name.setTextColor(0xCCFFFFFF);
                    name.setTextSize(TypedValue.COMPLEX_UNIT_SP, 11);
                    name.setGravity(Gravity.CENTER);
                    name.setMaxLines(2);
                    LinearLayout.LayoutParams np = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                    np.topMargin = Math.round(6 * dp);
                    cell.addView(name, np);
                }
                cell.setOnClickListener(v -> {
                    if (order.contains(id)) { Toast.makeText(context, words()[2], Toast.LENGTH_SHORT).show(); return; }
                    if (!LockKits.fits(order, id)) { Toast.makeText(context, words()[3], Toast.LENGTH_SHORT).show(); return; }
                    order.add(id);
                    rebuild();
                    place();
                    save(context, false);
                    dim(cells, ids);
                    v.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
                });
                row.addView(cell, new LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1));
                shown.add(kit);
                cells.add(cell);
                ids.add(id);
                inRow++;
            }
            LockKits.fillKits(context, shown, true);
            dim(cells, ids);

            ScrollView scroll = new ScrollView(context);
            scroll.setClipToPadding(false);
            scroll.addView(catalog);
            box.addView(scroll, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f));
            dialog.setContentView(box);
            dialog.setOnDismissListener(d -> { if (activeSheet == dialog) activeSheet = null; });
            activeSheet = dialog;
            try {
                dialog.show();
            } catch (Throwable ignored) {
                if (activeSheet == dialog) activeSheet = null;
                return;
            }
            Window window = dialog.getWindow();
            if (window != null) {
                window.setBackgroundDrawable(bg);
                window.setGravity(Gravity.BOTTOM);
                int screen = context.getResources().getDisplayMetrics().heightPixels;
                window.setLayout(ViewGroup.LayoutParams.MATCH_PARENT, Math.round(screen * 0.48f));
                window.setDimAmount(0.09f);
                try { window.setBackgroundBlurRadius(Math.round(18 * dp)); } catch (Throwable ignored) { }
            }
        }

        private static void dim(List<View> cells, List<String> ids) {
            for (int i = 0; i < cells.size(); i++) cells.get(i).setAlpha(order.contains(ids.get(i)) ? 0.35f : 1f);
        }

        /** Tip, title, already added, no space. */
        private static String[] words() {
            switch (Locale.getDefault().getLanguage()) {
                case "tr": return new String[] {"Bir kite uzun basın, sonra kitleri yerleştirmek için yukarı ya da aşağı sürükleyin. Sıralamak için yana sürükleyin.",
                        "Kit ekle", "Bu kit zaten ekli", "Yer kalmadı, önce bir kit kaldırın"};
                case "ru": return new String[] {"Удерживайте виджет, затем перетащите вверх или вниз, чтобы разместить виджеты. Перетащите вбок, чтобы изменить порядок.",
                        "Добавить виджет", "Этот виджет уже добавлен", "Нет места, сначала удалите виджет"};
                case "es": return new String[] {"Mantén pulsado un kit y arrastra arriba o abajo para colocar los kits. Arrastra de lado para reordenar.",
                        "Añadir kit", "Este kit ya está añadido", "No hay espacio, quita un kit primero"};
                case "zh": return new String[] {"长按小组件，然后上下拖动以放置小组件。左右拖动可调整顺序。",
                        "添加小组件", "已添加此小组件", "没有空间了，请先移除一个"};
                default: return new String[] {"Long-press a kit, then drag up or down to place the kits. Drag sideways to reorder.",
                        "Add kit", "This kit is already added", "No space left, remove a kit first"};
            }
        }
    }

    /** Crisp vector close (X) icon button with zero emoji/dingbat characters. */
    private static final class CloseGlyphView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float inset;

        CloseGlyphView(Context context, float dp) {
            super(context);
            paint.setColor(Color.WHITE);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeWidth(Math.max(1.5f, 1.8f * dp));
            paint.setStrokeCap(Paint.Cap.ROUND);
            inset = 7f * dp;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= inset * 2 || h <= inset * 2) return;
            canvas.drawLine(inset, inset, w - inset, h - inset, paint);
            canvas.drawLine(w - inset, inset, inset, h - inset, paint);
        }
    }
}

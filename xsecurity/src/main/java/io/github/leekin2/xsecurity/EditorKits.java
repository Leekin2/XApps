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
import android.graphics.RectF;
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
import java.util.Collections;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Objects;
import java.util.Set;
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
    private static String generalCells = "";
    private static String styles = "";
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
    private static final Set<Frame> ATTACHED_FRAMES = Collections.newSetFromMap(new WeakHashMap<>());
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
        Class<?> combine;
        try {
            combine = Class.forName("com.miui.keyguard.editor.edit.base.CombineEditView", false, loader);
        } catch (ClassNotFoundException missing) {
            hooks.info("editor kits: this HyperOS editor has no kit area; kits are arranged in XApps");
            return;
        }
        SharedPreferences prefs = Features.preferences();
        order = LockKits.filterSupported(Features.currentApplication(), LockKits.stored(prefs));
        chosenY = Math.max(0, Math.min(KitLayout.MAX_Y, Features.intValue(Features.AOD_KITS_Y, 0)));
        LockKits.grid = LockKits.Grid.read(prefs == null ? null : prefs.getString(Features.AOD_KITS_GRID, null));
        generalCells = prefs == null ? "" : safeString(prefs.getString(Features.AOD_KITS_CELLS, ""));
        styles = prefs == null ? "" : safeString(prefs.getString(Features.AOD_KITS_STYLES, ""));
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
            if (frame != null && !frame.isBusyGesture() && firstDown != null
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
            boolean created = false;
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
                created = true;
            }
            frame.bindClockView(miuiClock);
            frame.syncStyleAndLayout(created);
            frame.place();
            showTipOnce(frame);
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
        boolean created = false;
        if (mine instanceof Frame) {
            frame = (Frame) mine;
        } else {
            frame = new Frame(layer.getContext(), (FrameLayout) layer);
            frame.setTag(TAG);
            ((FrameLayout) layer).addView(frame, new FrameLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));
            created = true;
        }
        frame.syncStyleAndLayout(created);
        frame.place();
        showTipOnce(frame);
    }

    /** Shown once the frame has been laid out, so the hint finds its place next to it. */
    private static void showTipOnce(Frame frame) {
        if (tipShown) return;
        frame.post(() -> {
            if (tipShown || frame.getHeight() <= 0) return;
            tipShown = true;
            frame.tip();
        });
    }

    private static String safeString(String value) {
        return value == null ? "" : value;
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
            int y = Math.max(0, Math.min(KitLayout.MAX_Y, out.getInt("y", 0)));
            LockKits.Grid grid = LockKits.Grid.read(out.getString("grid"));
            boolean square = out.getBoolean("square", LockKits.square);
            String cells = safeString(out.getString("cells", ""));
            String stylesText = safeString(out.getString("styles", ""));
            mainHandler().post(() -> {
                if (edits != before) return;
                List<Frame> frames = new ArrayList<>(ATTACHED_FRAMES);
                for (Frame f : frames) {
                    if (f != null && (f.isBusyGesture() || Frame.tracking == f)) {
                        // Busy with a kit: look again once the finger is up.
                        f.scheduleReload(app);
                        return;
                    }
                }
                boolean changed = !list.equals(order) || y != chosenY || grid != LockKits.grid
                        || square != LockKits.square || !cells.equals(generalCells)
                        || !stylesText.equals(styles);
                LockKits.grid = grid;
                LockKits.square = square;
                order = list;
                chosenY = y;
                generalCells = cells;
                styles = stylesText;
                for (Frame f : frames) {
                    if (f != null && f.isAttachedToWindow()) {
                        f.syncStyleAndLayout(changed);
                    }
                }
            });
        });
    }

    /** System UI shows the change at once; XApps keeps it (see KitsProvider). */
    private static void save(Context context, Frame source, boolean withY) {
        edits++;
        String text = String.join(",", order);
        String key = source != null ? source.styleKey : null;
        boolean hasStyle = KitLayout.isValidStyleKey(key);
        KitLayout curLayout = source != null ? source.layout : KitLayout.flow(LockKits.grid, chosenY);
        String gridName = curLayout.grid.name();
        String cellsText = KitLayout.writeCells(curLayout.cells);
        int y = curLayout.y;
        final String updatedStyles;
        if (hasStyle) {
            styles = KitLayout.putStyle(styles, key, curLayout.grid, withY ? Integer.valueOf(y) : null, curLayout.cells);
            updatedStyles = styles;
        } else {
            LockKits.grid = curLayout.grid;
            generalCells = cellsText;
            if (withY) chosenY = y;
            updatedStyles = null;
        }
        // Keep sibling attached preview frames in sync with the new shared order / styles.
        for (Frame other : new ArrayList<>(ATTACHED_FRAMES)) {
            if (other != null && other != source && other.isAttachedToWindow()) {
                other.syncStyleAndLayout(true);
            }
        }
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        SAVER.execute(() -> {
            boolean saved = false;
            boolean onAod = false;
            boolean hideNotif = false;
            String broadcastStyles = updatedStyles;
            try {
                Bundle extras = new Bundle();
                extras.putString("order", text);
                extras.putString("grid", gridName);
                extras.putString("cells", cellsText);
                // The place only when it was changed here, so a stale copy never overwrites it.
                if (withY) extras.putInt("y", y);
                if (hasStyle) extras.putString("style", key);
                Bundle out = app.getContentResolver().call(providerUri(), KitsProvider.SAVE, null, extras);
                if (out != null && out.getBoolean("saved")) {
                    saved = true;
                    onAod = out.getBoolean("on_aod", Features.flag(Features.AOD_KITS_ON_AOD, false));
                    hideNotif = out.getBoolean("hide_notif", Features.flag(Features.AOD_KITS_HIDE_NOTIF, false));
                    if (hasStyle) {
                        String returned = out.getString("styles");
                        if (returned != null) broadcastStyles = returned;
                    }
                }
            } catch (Throwable ignored) { }
            for (String targetPkg : new String[] {"com.android.systemui", "com.miui.aod"}) {
                try {
                    Intent tell = new Intent(AodOverlay.ACTION_KITS).setPackage(targetPkg)
                            .putExtra("order", text);
                    if (hasStyle) {
                        if (broadcastStyles != null) tell.putExtra("styles", broadcastStyles);
                    } else {
                        tell.putExtra("grid", gridName).putExtra("cells", cellsText);
                        if (withY) tell.putExtra("y", y);
                    }
                    // Only include on_aod/hide_notif when KitsProvider.SAVE succeeded so stale
                    // :keyguardeditor prefs never clobber live choices made in KitsActivity.
                    if (saved) {
                        tell.putExtra("on_aod", onAod).putExtra("hide_notif", hideNotif);
                    }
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
        private final Paint badge = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint minus = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint handlePaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint slotPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final List<LockKits.Kit> workKits = new ArrayList<>();
        private final float[] workBox = new float[4];
        private final int[] workLoc = new int[2];
        private final float[] workLocal = new float[2];
        private final Rect workRect = new Rect();
        private final RectF workRectF = new RectF();
        private final float density;
        private float scale = 1f;
        private Context scaled;
        private String styleKey;
        private KitLayout layout = KitLayout.flow(LockKits.grid, chosenY);
        private float downX, downY, startTy;
        private float lastLocalX, lastLocalY;
        private boolean moved, dragging, dragByHandle, resizing, draggingKit;
        private boolean resizeFullToastShown;
        private KitLayout resizeStart = layout;
        private boolean layerClips = true;
        private boolean syncLater, rebuildLater;
        private int removeAt = -1;
        private String dragKitId;
        private View dragKitView;
        private float dragKitOrigX, dragKitOrigY;
        private float dragKitStartLocalX, dragKitStartLocalY;
        /** The cell under the held kit, and the same cell once it is known that the kit can take it. */
        private int askedCell = -1, hoverCell = -1;
        /** The kits' cells when one was picked up, and those they stand on while it is held. */
        private Map<String, Integer> heldCells = Collections.emptyMap(), standing = heldCells;
        private final Runnable longPress = this::onLongPressTimeout;
        private Runnable reloadTask;
        private WeakReference<View> timeFrameRef = new WeakReference<>(null);
        private WeakReference<View> miuiClockRef = new WeakReference<>(null);
        private WeakReference<TextView> activeTip = new WeakReference<>(null);
        private Dialog activeSheet;
        private WeakReference<ViewTreeObserver> watchedVto = new WeakReference<>(null);
        private boolean watchRegistered;
        private final View.OnLayoutChangeListener clockRelayout = (v, l, t, r, b, ol, ot, or, ob) -> {
            if (t != ot || b != ob) post(() -> {
                syncStyleAndLayout(false);
                place();
            });
        };

        Frame(Context context, FrameLayout layer) {
            super(context);
            this.layer = layer;
            this.density = context.getResources().getDisplayMetrics().density;
            resolveIds(context.getResources());
            setClipChildren(false);
            setClipToPadding(false);
            kits = new LinearLayout(context);
            kits.setClipChildren(false);
            kits.setClipToPadding(false);
            addView(kits, new LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT, Gravity.CENTER));
            setWillNotDraw(false);
            badge.setColor(Color.WHITE);
            minus.setColor(Color.BLACK);
            minus.setStrokeCap(Paint.Cap.ROUND);
            handlePaint.setColor(Color.WHITE);
            handlePaint.setStrokeCap(Paint.Cap.ROUND);
        }

        boolean isBusyGesture() {
            return dragging || resizing || draggingKit;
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

        private String readClockStyleKey() {
            View clock = miuiClockRef.get();
            if (clock == null) clock = getMiuiClockView(layer);
            return LockKits.clockStyleKey(clock);
        }

        /** Takes the layout of the clock style this template shows now, or the general one. */
        void syncStyleAndLayout(boolean forceRebuild) {
            if (tracking == this) {
                // Not under the finger: again once it lifts.
                syncLater = true;
                rebuildLater |= forceRebuild;
                return;
            }
            String nextKey = readClockStyleKey();
            KitLayout resolved = KitLayout.resolve(order, LockKits.grid, chosenY, generalCells, styles, nextKey);
            boolean changed = forceRebuild || !Objects.equals(nextKey, styleKey) || !resolved.equals(layout);
            styleKey = nextKey;
            layout = resolved;
            if (changed) {
                rebuild();
                place();
            }
        }

        private void syncAfterTouch() {
            if (!syncLater) return;
            boolean force = rebuildLater;
            syncLater = false;
            rebuildLater = false;
            post(() -> syncStyleAndLayout(force));
        }

        /** An edit made here: shown at once and kept for this clock style. */
        private void apply(KitLayout next) {
            layout = next;
            rebuild();
            place();
            save(getContext(), this, false);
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
            ATTACHED_FRAMES.add(this);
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
            ATTACHED_FRAMES.remove(this);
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
            if (draggingKit) releaseKit();
            dragging = false;
            resizing = false;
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
            LockKits.build(scaledContext(), kits, order, layout, true);
            // The frame is as large as the chosen layout, also where its second row is still empty.
            kits.setMinimumHeight(order.isEmpty() ? 0 : rowsHeight(layout.grid.maxRows));
            disableChildClipping(kits);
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
            int topPad = Math.round(14 * density * scale);
            setPadding(pad, topPad, pad, pad);
            setMinimumHeight(Math.round(56 * density * scale));
            invalidate();
        }

        private static void disableChildClipping(ViewGroup group) {
            group.setClipChildren(false);
            group.setClipToPadding(false);
            for (int i = 0; i < group.getChildCount(); i++) {
                View child = group.getChildAt(i);
                if (child instanceof ViewGroup) disableChildClipping((ViewGroup) child);
            }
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
            if (dragging || draggingKit || layer.getWidth() <= 0 || layer.getHeight() <= 0) return;
            if (!(getLayoutParams() instanceof LayoutParams)) return;
            int[] side = sides();
            int avail = Math.max(0, side[1] - side[0]);
            int auto = autoTop();
            int filled = rowsHeight(kits.getChildCount());
            int top = layout.y > 0
                    // The chosen place is where the kits themselves start, as on the lock screen; kits
                    // dropped on the fingerprint sensor show up above it here too.
                    ? AodOverlay.clearOfFingerprint(
                            AodOverlay.computeKitsTop(layer.getHeight(), auto, filled, layout.y),
                            filled, layer.getHeight(), 0, Math.round(24 * density)) - getPaddingTop()
                    : AodOverlay.computeKitsTop(layer.getHeight(), auto,
                            filled + getPaddingTop() + getPaddingBottom(), 0);
            int width;
            int left;
            if (order.isEmpty()) {
                width = avail;
                left = side[0];
            } else {
                int blockW = LockKits.blockWidthPx(scaledContext(), layout.grid);
                int pad = Math.round(10 * density * scale);
                width = Math.min(avail, blockW + 2 * pad);
                left = side[0] + Math.max(0, (avail - width) / 2);
            }
            LayoutParams lp = (LayoutParams) getLayoutParams();
            if (lp.leftMargin != left || lp.topMargin != top || lp.width != width) {
                lp.leftMargin = left;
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

        private float kitSizePx() {
            return Math.round(64 * scaledContext().getResources().getDisplayMetrics().density);
        }

        private float kitGapPx() {
            return Math.round(12 * scaledContext().getResources().getDisplayMetrics().density);
        }

        private float cellStepPx() {
            return kitSizePx() + kitGapPx();
        }

        private int rowsHeight(int rows) {
            return rows <= 0 ? 0 : Math.round(rows * kitSizePx() + (rows - 1) * kitGapPx());
        }

        private float gridOriginX() {
            int blockW = LockKits.blockWidthPx(scaledContext(), layout.grid);
            return (getWidth() - blockW) / 2f;
        }

        private float gridOriginY() {
            return getPaddingTop();
        }

        private int cellForPoint(float x, float y, boolean wide) {
            LockKits.Grid g = layout.grid;
            float size = kitSizePx();
            float gap = kitGapPx();
            float step = size + gap;
            float ox = gridOriginX();
            float oy = gridOriginY();
            int col = Math.round((x - ox - size / 2f) / step);
            int row = Math.round((y - oy - size / 2f) / step);
            int maxCol = wide ? Math.max(0, g.columns - 2) : Math.max(0, g.columns - 1);
            col = Math.max(0, Math.min(maxCol, col));
            row = Math.max(0, Math.min(g.maxRows - 1, row));
            return row * g.columns + col;
        }

        private boolean hitResizeHandle(float x, float y) {
            if (order.isEmpty()) return false;
            float hit = 26f * density;
            return x >= getWidth() - hit && y >= getHeight() - hit;
        }

        private boolean hitMoveHandle(float x, float y) {
            float halfW = 30f * density;
            return Math.abs(x - getWidth() / 2f) <= halfW
                    && y >= -10f * density
                    && y <= 14f * density;
        }

        @Override
        public void draw(Canvas canvas) {
            boolean edit = editing();
            if (getBackground() != null) getBackground().setAlpha(edit ? Math.round(255 * frameAlpha()) : 0);
            super.draw(canvas);
        }

        @Override
        protected void onDraw(Canvas canvas) {
            super.onDraw(canvas);
            if (!draggingKit || !editing()) return;
            drawGridSlots(canvas, false);
        }

        @Override
        protected void dispatchDraw(Canvas canvas) {
            super.dispatchDraw(canvas);
            if (!editing()) return;
            int alpha = Math.round(255 * frameAlpha());
            if (alpha <= 0) return;

            if (draggingKit) {
                drawGridSlots(canvas, true);
            }

            // Top drag handle pill (28 x 4 dp, centered on the top edge).
            float barW = 28f * density * scale;
            float barH = 4f * density * scale;
            float barTop = Math.max(2f * density * scale, (getPaddingTop() - barH) * 0.45f);
            float cxBar = getWidth() / 2f;
            handlePaint.setStyle(Paint.Style.FILL);
            handlePaint.setColor(Color.WHITE);
            handlePaint.setAlpha(alpha);
            workRectF.set(cxBar - barW / 2f, barTop, cxBar + barW / 2f, barTop + barH);
            canvas.drawRoundRect(workRectF, barH / 2f, barH / 2f, handlePaint);

            // Bottom-right corner resize arc (3 dp stroke, ~14 dp radius).
            if (!order.isEmpty()) {
                float arcR = 14f * density * scale;
                float stroke = Math.max(1.5f, 3f * density * scale);
                float inset = stroke * 0.5f + 2f * density * scale;
                handlePaint.setStyle(Paint.Style.STROKE);
                handlePaint.setStrokeWidth(stroke);
                handlePaint.setAlpha(alpha);
                workRectF.set(getWidth() - inset - 2f * arcR, getHeight() - inset - 2f * arcR,
                        getWidth() - inset, getHeight() - inset);
                canvas.drawArc(workRectF, 0f, 90f, false, handlePaint);
            }

            float r = badgeRadius();
            badge.setAlpha(alpha);
            minus.setColor(Color.BLACK);
            minus.setAlpha(alpha);
            minus.setStrokeWidth(Math.max(1.5f, 2f * density * scale));
            List<LockKits.Kit> views = kitViews();
            for (int i = 0; i < views.size(); i++) {
                LockKits.Kit kv = views.get(i);
                if (draggingKit && kv == dragKitView) continue;
                float[] b = box(kv);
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

        private void drawGridSlots(Canvas canvas, boolean highlightOnly) {
            LockKits.Grid g = layout.grid;
            float size = kitSizePx();
            float gap = kitGapPx();
            float step = size + gap;
            float ox = gridOriginX();
            float oy = gridOriginY();
            float corner = LockKits.square ? size * 0.28f : size / 2f;
            if (!highlightOnly) {
                int total = g.columns * g.maxRows;
                boolean[] occupied = new boolean[total];
                for (Map.Entry<String, Integer> e : standing.entrySet()) {
                    if (e.getKey().equals(dragKitId)) continue;
                    int c = e.getValue();
                    int span = LockKits.slots(e.getKey());
                    for (int k = 0; k < span && c + k < total; k++) occupied[c + k] = true;
                }
                slotPaint.setStyle(Paint.Style.STROKE);
                slotPaint.setStrokeWidth(Math.max(1f, 1.2f * density * scale));
                slotPaint.setColor(0x55FFFFFF);
                for (int r = 0; r < g.maxRows; r++) {
                    for (int c = 0; c < g.columns; c++) {
                        int idx = r * g.columns + c;
                        if (occupied[idx]) continue;
                        float left = ox + c * step;
                        float top = oy + r * step;
                        workRectF.set(left, top, left + size, top + size);
                        canvas.drawRoundRect(workRectF, corner, corner, slotPaint);
                    }
                }
            } else if (hoverCell >= 0 && dragKitId != null) {
                boolean wide = LockKits.wide(dragKitId);
                int r = hoverCell / g.columns;
                int c = hoverCell % g.columns;
                if (wide && c + 2 > g.columns) c = Math.max(0, g.columns - 2);
                float left = ox + c * step;
                float top = oy + r * step;
                float w = wide ? size * 2f + gap : size;
                slotPaint.setStyle(Paint.Style.STROKE);
                slotPaint.setStrokeWidth(Math.max(1.5f, 2f * density * scale));
                slotPaint.setColor(0xE6FFFFFF);
                workRectF.set(left, top, left + w, top + size);
                canvas.drawRoundRect(workRectF, corner, corner, slotPaint);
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

        /** Draws a kit above the others; bringToFront() would move it to the end of its row. */
        private static void raise(View kit, float z) {
            kit.setTranslationZ(z);
            if (kit.getParent() instanceof View) ((View) kit.getParent()).setTranslationZ(z);
        }

        /** Lets go of the held kit: it is back in its own place. */
        private void releaseKit() {
            View kit = dragKitView;
            draggingKit = false;
            dragKitView = null;
            dragKitId = null;
            askedCell = -1;
            hoverCell = -1;
            if (kit != null) {
                kit.animate().cancel();
                kit.setTranslationX(0f);
                kit.setTranslationY(0f);
                kit.setScaleX(1f);
                kit.setScaleY(1f);
                kit.setAlpha(1f);
                raise(kit, 0f);
                standOn(Collections.emptyMap());
                layer.setClipChildren(layerClips);
            }
            invalidate();
        }

        /**
         * Moves the other kits to these cells, or back to their own places when there are none.
         * Centred rows stand between the cells, so while a kit is held the others show theirs.
         */
        private void standOn(Map<String, Integer> cells) {
            standing = cells;
            int columns = layout.grid.columns;
            for (LockKits.Kit kit : kitViews()) {
                if (kit == dragKitView) continue;
                Integer cell = cells.get(kit.id);
                float x = 0f, y = 0f;
                if (cell != null) {
                    float[] b = box(kit);
                    x = gridOriginX() + cell % columns * cellStepPx() - (b[0] - kit.getTranslationX());
                    y = gridOriginY() + cell / columns * cellStepPx() - (b[1] - kit.getTranslationY());
                }
                // The badges are drawn here and follow their kits.
                kit.animate().translationX(x).translationY(y).setDuration(120)
                        .setUpdateListener(a -> invalidate()).start();
            }
        }

        private LockKits.Kit findKitView(String id) {
            if (id == null) return null;
            List<LockKits.Kit> views = kitViews();
            for (int i = 0; i < views.size(); i++) {
                if (id.equals(views.get(i).id)) return views.get(i);
            }
            return null;
        }

        void cancelTouch() {
            mainHandler().removeCallbacks(longPress);
            if (tracking == this) tracking = null;
            if (dragging) dropBlock();
            if (draggingKit) releaseKit();
            if (resizing) endResize(false);
            moved = true;
            removeAt = -1;
            dragKitId = null;
            syncAfterTouch();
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
                    dragByHandle = false;
                    resizing = false;
                    removeAt = -1;
                    if (draggingKit) releaseKit();
                    dragKitId = null;
                    startTy = getTranslationY();
                    float[] p = local(e);
                    lastLocalX = p[0];
                    lastLocalY = p[1];
                    mainHandler().removeCallbacks(longPress);
                    if (hitResizeHandle(p[0], p[1])) {
                        resizing = true;
                        resizeStart = layout;
                        resizeFullToastShown = false;
                        break;
                    }
                    removeAt = indexAt(p[0], p[1], true);
                    if (removeAt < 0 && hitMoveHandle(p[0], p[1])) {
                        dragByHandle = true;
                        startBlockDrag(false);
                        break;
                    }
                    int hit = indexAt(p[0], p[1], false);
                    List<LockKits.Kit> views = kitViews();
                    if (hit >= 0 && hit < views.size()) dragKitId = views.get(hit).id;
                    mainHandler().postDelayed(longPress, ViewConfiguration.getLongPressTimeout());
                    break;
                }
                case MotionEvent.ACTION_MOVE: {
                    float k = screenScale();
                    float dx = (e.getRawX() - downX) / k, dy = (e.getRawY() - downY) / k;
                    float[] p = local(e);
                    lastLocalX = p[0];
                    lastLocalY = p[1];
                    if (Math.abs(dx) > slop || Math.abs(dy) > slop) moved = true;
                    if (resizing) resize(dx, dy);
                    else if (draggingKit) dragKit(p[0], p[1], e.getRawY());
                    else if (dragging) dragBlock(dy);
                    else if (moved) mainHandler().removeCallbacks(longPress);
                    break;
                }
                case MotionEvent.ACTION_UP:
                case MotionEvent.ACTION_CANCEL: {
                    mainHandler().removeCallbacks(longPress);
                    if (tracking == this) tracking = null;
                    boolean up = e.getActionMasked() == MotionEvent.ACTION_UP;
                    boolean tap = up && !moved;
                    if (resizing) {
                        endResize(up);
                    } else if (draggingKit) {
                        String id = dragKitId;
                        int target = up && moved ? hoverCell : -1;
                        releaseKit();
                        Map<String, Integer> cells = target < 0 ? null
                                : KitLayout.move(order, layout.grid, layout.cells, id, target);
                        if (cells != null) apply(new KitLayout(layout.grid, layout.y, cells));
                        tap = false;
                    } else if (dragging) {
                        if (moved) endDrag();
                        else dropBlock();
                        tap &= dragByHandle;
                    } else if (tap && removeAt >= 0) {
                        List<LockKits.Kit> views = kitViews();
                        if (removeAt < views.size()) {
                            order.remove(views.get(removeAt).id);
                            apply(new KitLayout(layout.grid, layout.y,
                                    KitLayout.reconcile(order, layout.grid, layout.cells)));
                        }
                        tap = false;
                    }
                    if (tap) sheet();
                    syncAfterTouch();
                    break;
                }
                default:
                    break;
            }
        }

        /** The corner follows the finger a whole column or row at a time. */
        private void resize(float dx, float dy) {
            float step = Math.max(1f, cellStepPx());
            LockKits.Grid target = KitLayout.resizeTarget(resizeStart.grid, dx / step, dy / step);
            if (target == layout.grid) return;
            if (!LockKits.fitsGrid(order, target)) {
                if (!resizeFullToastShown) {
                    resizeFullToastShown = true;
                    Toast.makeText(getContext(), LockKits.gridFullText(), Toast.LENGTH_SHORT).show();
                }
                return;
            }
            // Counted from where the pull began, so pulling back brings the kits' own places back.
            layout = new KitLayout(target, layout.y, KitLayout.remap(resizeStart.grid, target, resizeStart.cells));
            performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            rebuild();
            place();
        }

        private void endResize(boolean keep) {
            resizing = false;
            if (layout.equals(resizeStart)) return;
            if (keep) {
                save(getContext(), this, false);
            } else {
                layout = resizeStart;
                rebuild();
                place();
            }
        }

        private void onLongPressTimeout() {
            if (moved || !isAttachedToWindow() || tracking != this) return;
            LockKits.Kit held = findKitView(dragKitId);
            if (held == null) {
                startBlockDrag(true);
                return;
            }
            draggingKit = true;
            dragKitView = held;
            float[] b = box(held);
            dragKitOrigX = b[0];
            dragKitOrigY = b[1];
            dragKitStartLocalX = lastLocalX;
            dragKitStartLocalY = lastLocalY;
            // The held kit may leave the frame a little without being cut at its edge.
            layerClips = layer.getClipChildren();
            layer.setClipChildren(false);
            heldCells = layout.cells.isEmpty() ? KitLayout.fromFlow(order, layout.grid) : layout.cells;
            standOn(heldCells);
            raise(held, 1f);
            held.animate().scaleX(1.08f).scaleY(1.08f).alpha(0.82f).setDuration(120).start();
            performHapticFeedback(HapticFeedbackConstants.LONG_PRESS);
            invalidate();
        }

        private void dragKit(float x, float y, float rawY) {
            float step = cellStepPx();
            if (y < -step || y > getHeight() + step) {
                // Well above or below the block: from here on the whole block moves.
                releaseKit();
                downY = rawY;
                startTy = getTranslationY();
                startBlockDrag(true);
                return;
            }
            if (!moved || dragKitView == null || dragKitId == null) return;
            float tx = x - dragKitStartLocalX, ty = y - dragKitStartLocalY;
            dragKitView.setTranslationX(tx);
            dragKitView.setTranslationY(ty);
            float half = kitSizePx() / 2f;
            int cell = cellForPoint(dragKitOrigX + tx + half, dragKitOrigY + ty + half, LockKits.wide(dragKitId));
            if (cell != askedCell) {
                askedCell = cell;
                // Only a place the kit can really take is marked, and the kits in it already make room.
                Map<String, Integer> next = KitLayout.move(order, layout.grid, layout.cells, dragKitId, cell);
                boolean takes = next != null;
                hoverCell = takes ? cell : -1;
                standOn(takes && Objects.equals(next.get(dragKitId), cell) ? next : heldCells);
                if (takes) performHapticFeedback(HapticFeedbackConstants.CLOCK_TICK);
            }
            invalidate();
        }

        private void startBlockDrag(boolean longPressHaptic) {
            if (!isAttachedToWindow() || tracking != this) return;
            dragging = true;
            performHapticFeedback(longPressHaptic ? HapticFeedbackConstants.LONG_PRESS : HapticFeedbackConstants.CLOCK_TICK);
            animate().scaleX(1.04f).scaleY(1.04f).alpha(0.9f).setDuration(120).start();
        }

        private void dragBlock(float dy) {
            if (!(getLayoutParams() instanceof LayoutParams)) return;
            LayoutParams lp = (LayoutParams) getLayoutParams();
            float min = layer.getHeight() * 0.06f - getPaddingTop() - lp.topMargin;
            float max = Math.max(min, layer.getHeight() * 0.9f - rowsHeight(kits.getChildCount())
                    - getPaddingTop() - lp.topMargin);
            setTranslationY(Math.max(min, Math.min(max, startTy + dy)));
        }

        /** Puts the block down where it was. */
        private void dropBlock() {
            dragging = false;
            setTranslationY(0);
            animate().scaleX(1f).scaleY(1f).alpha(1f).setDuration(120).start();
        }

        private void endDrag() {
            int nextY = layout.y;
            if (getLayoutParams() instanceof LayoutParams) {
                float top = ((LayoutParams) getLayoutParams()).topMargin + getTranslationY();
                nextY = Math.abs(top - autoTop()) <= 6 * density
                        ? 0
                        : Math.max(60, Math.min(KitLayout.MAX_Y,
                                Math.round((top + getPaddingTop()) * 1000f / Math.max(1, layer.getHeight()))));
            }
            layout = new KitLayout(layout.grid, nextY, layout.cells);
            dropBlock();
            place();
            save(getContext(), this, true);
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
            int[] side = sides();
            int width = Math.max(1, side[1] - side[0]);
            hint.measure(MeasureSpec.makeMeasureSpec(width, MeasureSpec.EXACTLY),
                    MeasureSpec.makeMeasureSpec(0, MeasureSpec.UNSPECIFIED));
            FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(width, ViewGroup.LayoutParams.WRAP_CONTENT);
            lp.leftMargin = side[0];
            // Under the kits, where it leaves the clock free; above them when they stand low.
            int gap = Math.round(8 * density);
            int top = ((LayoutParams) getLayoutParams()).topMargin;
            int below = top + getHeight() + gap;
            lp.topMargin = below + hint.getMeasuredHeight() <= layer.getHeight() * 0.8f
                    ? below : Math.max(0, top - hint.getMeasuredHeight() - gap);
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

            TextView layoutLabel = new TextView(context);
            layoutLabel.setText(LockKits.gridTitle() + "  " + Frame.this.layout.grid.label);
            layoutLabel.setTextSize(TypedValue.COMPLEX_UNIT_SP, 15);
            layoutLabel.setTextColor(Color.WHITE);
            layoutLabel.setPadding(0, 0, 0, Math.round(10 * dp));
            layoutLabel.setOnClickListener(v -> LockKits.chooseGrid(context, order, Frame.this.layout.grid, selected -> {
                layoutLabel.setText(LockKits.gridTitle() + "  " + selected.label);
                // Choosing a layout also tidies: the kits are centred in their order again.
                apply(KitLayout.flow(selected, Frame.this.layout.y));
            }));
            box.addView(layoutLabel);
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
                    if (!LockKits.fits(order, id, Frame.this.layout.grid)) { Toast.makeText(context, words()[3], Toast.LENGTH_SHORT).show(); return; }
                    order.add(id);
                    KitLayout old = Frame.this.layout;
                    apply(new KitLayout(old.grid, old.y, KitLayout.reconcile(order, old.grid, old.cells)));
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
                case "tr": return new String[] {"Köşeden çekerek boyutlandırın. Bir kite uzun basıp istediğiniz yere taşıyın; üstteki çizgiden tutup hepsini yukarı ya da aşağı kaydırın.",
                        "Kit ekle", "Bu kit zaten ekli", "Yer kalmadı, önce bir kit kaldırın"};
                case "ru": return new String[] {"Потяните за угол, чтобы изменить размер. Удерживайте виджет, чтобы перенести его в любое место; тяните верхнюю линию, чтобы двигать все виджеты вверх или вниз.",
                        "Добавить виджет", "Этот виджет уже добавлен", "Нет места, сначала удалите виджет"};
                case "es": return new String[] {"Arrastra la esquina para cambiar el tamaño. Mantén pulsado un kit para moverlo donde quieras; arrastra la barra superior para subir o bajar todos.",
                        "Añadir kit", "Este kit ya está añadido", "No hay espacio, quita un kit primero"};
                case "zh": return new String[] {"拖动右下角可调整大小。长按小组件可拖到任意位置；拖动顶部横条可整体上下移动。",
                        "添加小组件", "已添加此小组件", "没有空间了，请先移除一个"};
                default: return new String[] {"Drag the corner to resize. Long-press a kit to move it anywhere; drag the top bar to move all kits up or down.",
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

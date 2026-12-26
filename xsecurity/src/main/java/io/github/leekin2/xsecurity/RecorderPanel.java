package io.github.leekin2.xsecurity;

import android.content.ComponentCallbacks;
import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Insets;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.drawable.GradientDrawable;
import android.hardware.display.DisplayManager;
import android.os.Handler;
import android.view.Display;
import android.view.Gravity;
import android.view.MotionEvent;
import android.view.View;
import android.view.ViewConfiguration;
import android.view.ViewGroup;
import android.view.WindowInsets;
import android.view.WindowManager;
import android.view.WindowMetrics;
import android.widget.LinearLayout;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import java.util.Locale;

/**
 * Floating control pill and full-screen annotation canvas for HyperOS Screen Recorder.
 * The pill is hidden from capture via {@link CaptureHidden}; the drawing canvas stays visible in
 * the recording. All UI callbacks are guarded so an unexpected error never interrupts recording.
 */
final class RecorderPanel {
    private static final int PILL_BG = 0xD91C1C1E;
    private static final int COLOR_RED = 0xFFFF3B30;
    private static final int COLOR_ORANGE = 0xFFFF9500;
    private static final int COLOR_YELLOW = 0xFFFFCC00;
    private static final int COLOR_GREEN = 0xFF34C759;
    private static final int COLOR_BLUE = 0xFF0A84FF;
    private static final int COLOR_WHITE = 0xFFFFFFFF;
    private static final int[] PALETTE = {COLOR_RED, COLOR_YELLOW, COLOR_GREEN, COLOR_BLUE, COLOR_WHITE};

    // Remembered in memory across recordings in the same process.
    private static boolean hasSavedPosition;
    private static boolean savedOnRight = true;
    private static float savedYFraction = 0.45f;

    private final Context ctx;
    private final WindowManager wm;
    private final Handler main;
    private final Hooks hooks;
    private final boolean showPause;
    private final boolean showDraw;
    private final Runnable onTogglePause;
    private final float density;
    private final int buttonPx;
    private final int marginPx;
    private final int touchSlop;
    private final String[] labels;

    private final StrokeHistory history = new StrokeHistory();
    private int activeColor = COLOR_RED;
    private boolean paused;
    private boolean drawingOpen;
    private boolean showing;
    private boolean errorLogged;

    private PillContainer pillView;
    private WindowManager.LayoutParams pillParams;
    private CaptureHidden.Handle hiddenHandle;
    private DrawingBoardView boardView;
    private WindowManager.LayoutParams boardParams;
    private GlyphButton pauseBtn;
    private GlyphButton drawBtn;
    private final List<ColorDotButton> colorButtons = new ArrayList<>();
    private ComponentCallbacks configCallbacks;

    /** Pure-Java stroke history (capped at {@link #MAX_STROKES}) for unit-tested undo and clear. */
    static final class StrokeHistory {
        static final int MAX_STROKES = 300;

        static final class Stroke {
            final int color;
            float[] xs;
            float[] ys;
            int count;

            Stroke(int color, float x, float y) {
                this.color = color;
                this.xs = new float[16];
                this.ys = new float[16];
                this.xs[0] = x;
                this.ys[0] = y;
                this.count = 1;
            }

            void add(float x, float y) {
                if (count == xs.length) {
                    int next = xs.length * 2;
                    xs = Arrays.copyOf(xs, next);
                    ys = Arrays.copyOf(ys, next);
                }
                xs[count] = x;
                ys[count] = y;
                count++;
            }
        }

        private final List<Stroke> strokes = new ArrayList<>();
        private Stroke current;

        void begin(int color, float x, float y) {
            if (strokes.size() >= MAX_STROKES) {
                strokes.remove(0);
            }
            Stroke s = new Stroke(color, x, y);
            strokes.add(s);
            current = s;
        }

        void addPoint(float x, float y) {
            if (current == null) return;
            current.add(x, y);
        }

        void end() {
            current = null;
        }

        boolean undo() {
            current = null;
            if (strokes.isEmpty()) return false;
            strokes.remove(strokes.size() - 1);
            return true;
        }

        void clear() {
            current = null;
            strokes.clear();
        }

        int size() {
            return strokes.size();
        }

        boolean isEmpty() {
            return strokes.isEmpty();
        }

        Stroke get(int index) {
            return strokes.get(index);
        }
    }

    /** 0:Pause, 1:Resume, 2:Draw, 3:Undo, 4:Clear, 5:Close, 6:Red, 7:Yellow, 8:Green, 9:Blue, 10:White. */
    static String[] words() {
        return wordsFor(Locale.getDefault().getLanguage());
    }

    static String[] wordsFor(String lang) {
        if (lang == null) lang = "";
        switch (lang) {
            case "tr":
                return new String[]{"Duraklat", "Devam et", "Çizim", "Geri al", "Temizle", "Kapat",
                        "Kırmızı", "Sarı", "Yeşil", "Mavi", "Beyaz"};
            case "ru":
                return new String[]{"Пауза", "Продолжить", "Рисование", "Отменить", "Очистить", "Закрыть",
                        "Красный", "Жёлтый", "Зелёный", "Синий", "Белый"};
            case "es":
                return new String[]{"Pausar", "Reanudar", "Dibujar", "Deshacer", "Borrar", "Cerrar",
                        "Rojo", "Amarillo", "Verde", "Azul", "Blanco"};
            case "zh":
                return new String[]{"暂停", "继续", "画笔", "撤销", "清空", "关闭",
                        "红色", "黄色", "绿色", "蓝色", "白色"};
            default:
                return new String[]{"Pause", "Resume", "Draw", "Undo", "Clear", "Close",
                        "Red", "Yellow", "Green", "Blue", "White"};
        }
    }

    RecorderPanel(Context appContext, Handler main, Hooks hooks,
                  boolean showPause, boolean showDraw, boolean initialPaused, Runnable onTogglePause) {
        this.ctx = createOverlayContext(appContext);
        this.wm = this.ctx.getSystemService(WindowManager.class);
        this.main = main;
        this.hooks = hooks;
        this.showPause = showPause;
        this.showDraw = showDraw;
        this.paused = initialPaused;
        this.onTogglePause = onTogglePause;
        this.density = this.ctx.getResources().getDisplayMetrics().density;
        this.buttonPx = dp(40);
        this.marginPx = dp(10);
        this.touchSlop = ViewConfiguration.get(this.ctx).getScaledTouchSlop();
        this.labels = words();
    }

    private static Context createOverlayContext(Context base) {
        try {
            DisplayManager dm = base.getSystemService(DisplayManager.class);
            Display display = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (display != null) {
                return base.createWindowContext(display, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY, null);
            }
        } catch (Throwable ignored) { }
        return base;
    }

    void show() {
        if (showing || wm == null) return;
        try {
            pillView = new PillContainer(ctx);
            rebuildPillContents();
            pillParams = createPillParams();
            positionPillInitially();
            wm.addView(pillView, pillParams);
            hiddenHandle = CaptureHidden.hidePanelWhenReady(pillView, main, hooks);
            showing = true;
            registerConfigCallbacks();
            pillView.post(this::reclampAndSnap);
        } catch (Throwable t) {
            logOnce("RecorderPanel show failed", t);
            dismiss();
        }
    }

    void setPaused(boolean paused) {
        this.paused = paused;
        try {
            if (pauseBtn != null) {
                pauseBtn.setKind(paused ? GlyphButton.KIND_RESUME : GlyphButton.KIND_PAUSE);
                pauseBtn.setContentDescription(paused ? labels[1] : labels[0]);
                pauseBtn.invalidate();
            }
        } catch (Throwable t) {
            logOnce("RecorderPanel setPaused failed", t);
        }
    }

    void dismiss() {
        showing = false;
        drawingOpen = false;
        history.clear();
        unregisterConfigCallbacks();
        try {
            if (hiddenHandle != null) {
                hiddenHandle.release();
                hiddenHandle = null;
            }
        } catch (Throwable ignored) { }
        removeViewSafe(pillView);
        pillView = null;
        removeViewSafe(boardView);
        boardView = null;
        pauseBtn = null;
        drawBtn = null;
        colorButtons.clear();
    }

    private void removeViewSafe(View v) {
        if (v == null || wm == null) return;
        try {
            wm.removeViewImmediate(v);
        } catch (Throwable ignored) {
            try { wm.removeView(v); } catch (Throwable ignored2) { }
        }
    }

    private void openDrawing() {
        if (!showing || !showDraw || drawingOpen || wm == null) return;
        try {
            drawingOpen = true;
            boardView = new DrawingBoardView(ctx);
            boardParams = createBoardParams();
            wm.addView(boardView, boardParams);

            // Re-add the pill above the drawing board so controls stay reachable.
            if (hiddenHandle != null) {
                hiddenHandle.release();
                hiddenHandle = null;
            }
            removeViewSafe(pillView);
            rebuildPillContents();
            wm.addView(pillView, pillParams);
            hiddenHandle = CaptureHidden.hidePanelWhenReady(pillView, main, hooks);
            pillView.post(this::reclampAndSnap);
        } catch (Throwable t) {
            logOnce("RecorderPanel openDrawing failed", t);
            closeDrawing();
        }
    }

    private void closeDrawing() {
        if (!drawingOpen) return;
        drawingOpen = false;
        try {
            history.clear();
            removeViewSafe(boardView);
            boardView = null;
            if (showing && pillView != null && wm != null) {
                rebuildPillContents();
                pillView.post(this::reclampAndSnap);
            }
        } catch (Throwable t) {
            logOnce("RecorderPanel closeDrawing failed", t);
        }
    }

    private void rebuildPillContents() {
        if (pillView == null) return;
        pillView.removeAllViews();
        colorButtons.clear();
        pauseBtn = null;
        drawBtn = null;

        int padH = dp(6);
        int padV = dp(4);
        pillView.setPadding(padH, padV, padH, padV);
        pillView.setOrientation(LinearLayout.VERTICAL);

        GradientDrawable bg = new GradientDrawable();
        bg.setColor(PILL_BG);
        bg.setCornerRadius(dp(drawingOpen ? 20 : 24));
        pillView.setBackground(bg);

        if (!drawingOpen) {
            LinearLayout row = makeRow();
            if (showPause) {
                pauseBtn = makePauseButton();
                row.addView(pauseBtn);
            }
            if (showDraw) {
                drawBtn = new GlyphButton(ctx, GlyphButton.KIND_DRAW);
                drawBtn.setContentDescription(labels[2]);
                drawBtn.setOnClickListener(v -> safeRun(this::openDrawing));
                row.addView(drawBtn);
            }
            pillView.addView(row);
        } else {
            // Two compact rows fit comfortably within 320 dp width on any screen.
            LinearLayout colorsRow = makeRow();
            for (int i = 0; i < PALETTE.length; i++) {
                final int color = PALETTE[i];
                ColorDotButton dot = new ColorDotButton(ctx, color, color == activeColor);
                dot.setContentDescription(labels[6 + i]);
                dot.setOnClickListener(v -> safeRun(() -> selectColor(color)));
                colorButtons.add(dot);
                colorsRow.addView(dot);
            }
            pillView.addView(colorsRow);

            LinearLayout actionsRow = makeRow();
            if (showPause) {
                pauseBtn = makePauseButton();
                actionsRow.addView(pauseBtn);
            }
            GlyphButton undoBtn = new GlyphButton(ctx, GlyphButton.KIND_UNDO);
            undoBtn.setContentDescription(labels[3]);
            undoBtn.setOnClickListener(v -> safeRun(() -> {
                if (history.undo() && boardView != null) boardView.invalidate();
            }));
            actionsRow.addView(undoBtn);

            GlyphButton clearBtn = new GlyphButton(ctx, GlyphButton.KIND_CLEAR);
            clearBtn.setContentDescription(labels[4]);
            clearBtn.setOnClickListener(v -> safeRun(() -> {
                history.clear();
                if (boardView != null) boardView.invalidate();
            }));
            actionsRow.addView(clearBtn);

            GlyphButton closeBtn = new GlyphButton(ctx, GlyphButton.KIND_CLOSE);
            closeBtn.setContentDescription(labels[5]);
            closeBtn.setOnClickListener(v -> safeRun(this::closeDrawing));
            actionsRow.addView(closeBtn);
            pillView.addView(actionsRow);
        }
    }

    private GlyphButton makePauseButton() {
        GlyphButton btn = new GlyphButton(ctx, paused ? GlyphButton.KIND_RESUME : GlyphButton.KIND_PAUSE);
        btn.setContentDescription(paused ? labels[1] : labels[0]);
        btn.setOnClickListener(v -> safeRun(() -> {
            if (onTogglePause != null) onTogglePause.run();
        }));
        return btn;
    }

    private LinearLayout makeRow() {
        LinearLayout row = new LinearLayout(ctx);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        lp.gravity = Gravity.CENTER_HORIZONTAL;
        row.setLayoutParams(lp);
        return row;
    }

    private void selectColor(int color) {
        activeColor = color;
        for (ColorDotButton dot : colorButtons) {
            dot.setSelectedColor(dot.color == color);
        }
    }

    private WindowManager.LayoutParams createPillParams() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.WRAP_CONTENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_NOT_TOUCH_MODAL
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        // Same full-screen coordinates as safeBounds(), also beside a cutout in landscape.
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.setTitle("XAppsRecorderPanel");
        applyTrustedOverlay(lp);
        return lp;
    }

    private WindowManager.LayoutParams createBoardParams() {
        WindowManager.LayoutParams lp = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE
                        | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN
                        | WindowManager.LayoutParams.FLAG_LAYOUT_NO_LIMITS
                        | WindowManager.LayoutParams.FLAG_HARDWARE_ACCELERATED,
                PixelFormat.TRANSLUCENT);
        lp.gravity = Gravity.TOP | Gravity.START;
        lp.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        lp.setFitInsetsTypes(0);
        lp.setTitle("XAppsRecorderDraw");
        applyTrustedOverlay(lp);
        return lp;
    }

    private void applyTrustedOverlay(WindowManager.LayoutParams lp) {
        // Android 17 refuses the whole window when an app without this permission asks for the flag.
        if (ctx.checkSelfPermission("android.permission.INTERNAL_SYSTEM_WINDOW")
                != PackageManager.PERMISSION_GRANTED) return;
        try {
            Method m = WindowManager.LayoutParams.class.getMethod("setTrustedOverlay");
            m.invoke(lp);
        } catch (Throwable ignored) { }
    }

    private Rect safeBounds() {
        try {
            WindowMetrics metrics = wm.getCurrentWindowMetrics();
            Rect bounds = metrics.getBounds();
            Insets ins = metrics.getWindowInsets().getInsetsIgnoringVisibility(
                    WindowInsets.Type.systemBars() | WindowInsets.Type.displayCutout());
            int left = ins.left + marginPx;
            int top = ins.top + marginPx;
            int right = Math.max(left + buttonPx, bounds.width() - ins.right - marginPx);
            int bottom = Math.max(top + buttonPx, bounds.height() - ins.bottom - marginPx);
            return new Rect(left, top, right, bottom);
        } catch (Throwable ignored) {
            int w = ctx.getResources().getDisplayMetrics().widthPixels;
            int h = ctx.getResources().getDisplayMetrics().heightPixels;
            return new Rect(marginPx, marginPx * 4, Math.max(buttonPx * 2, w - marginPx), Math.max(buttonPx * 2, h - marginPx * 4));
        }
    }

    private void positionPillInitially() {
        Rect safe = safeBounds();
        int estW = Math.min(dp(320), (showPause && showDraw ? 2 : 1) * buttonPx + dp(12));
        int estH = buttonPx + dp(8);
        pillParams.x = savedOnRight ? Math.max(safe.left, safe.right - estW) : safe.left;
        int availH = Math.max(0, safe.height() - estH);
        pillParams.y = safe.top + Math.round(availH * (hasSavedPosition ? savedYFraction : 0.45f));
    }

    private void reclampAndSnap() {
        if (!showing || pillView == null || pillParams == null || wm == null) return;
        try {
            Rect safe = safeBounds();
            int w = pillView.getWidth();
            int h = pillView.getHeight();
            if (w <= 0 || h <= 0) {
                pillView.measure(
                        View.MeasureSpec.makeMeasureSpec(dp(320), View.MeasureSpec.AT_MOST),
                        View.MeasureSpec.makeMeasureSpec(safe.height(), View.MeasureSpec.AT_MOST));
                w = pillView.getMeasuredWidth();
                h = pillView.getMeasuredHeight();
            }
            int minX = safe.left;
            int maxX = Math.max(minX, safe.right - w);
            int minY = safe.top;
            int maxY = Math.max(minY, safe.bottom - h);
            pillParams.x = savedOnRight ? maxX : minX;
            int availH = Math.max(0, maxY - minY);
            pillParams.y = Math.max(minY, Math.min(maxY, minY + Math.round(availH * savedYFraction)));
            wm.updateViewLayout(pillView, pillParams);
        } catch (Throwable ignored) { }
    }

    private void snapAndRemember() {
        if (!showing || pillView == null || pillParams == null || wm == null) return;
        try {
            Rect safe = safeBounds();
            int w = Math.max(1, pillView.getWidth());
            int h = Math.max(1, pillView.getHeight());
            int minX = safe.left;
            int maxX = Math.max(minX, safe.right - w);
            int minY = safe.top;
            int maxY = Math.max(minY, safe.bottom - h);
            int centerX = pillParams.x + w / 2;
            savedOnRight = centerX >= (safe.left + safe.right) / 2;
            pillParams.x = savedOnRight ? maxX : minX;
            pillParams.y = Math.max(minY, Math.min(maxY, pillParams.y));
            int availH = maxY - minY;
            savedYFraction = availH > 0 ? Math.max(0f, Math.min(1f, (pillParams.y - minY) / (float) availH)) : 0f;
            hasSavedPosition = true;
            wm.updateViewLayout(pillView, pillParams);
        } catch (Throwable ignored) { }
    }

    private void registerConfigCallbacks() {
        if (configCallbacks != null) return;
        configCallbacks = new ComponentCallbacks() {
            @Override public void onConfigurationChanged(Configuration newConfig) {
                main.post(() -> safeRun(RecorderPanel.this::reclampAndSnap));
            }
            @Override public void onLowMemory() { }
        };
        try { ctx.registerComponentCallbacks(configCallbacks); } catch (Throwable ignored) { configCallbacks = null; }
    }

    private void unregisterConfigCallbacks() {
        if (configCallbacks == null) return;
        try { ctx.unregisterComponentCallbacks(configCallbacks); } catch (Throwable ignored) { }
        configCallbacks = null;
    }

    private int dp(int value) {
        return Math.max(1, Math.round(value * density));
    }

    private void safeRun(Runnable r) {
        try {
            r.run();
        } catch (Throwable t) {
            logOnce("RecorderPanel action failed", t);
        }
    }

    private void logOnce(String msg, Throwable t) {
        if (!errorLogged) {
            errorLogged = true;
            if (hooks != null) hooks.error(msg, t);
        }
    }

    private final class PillContainer extends LinearLayout {
        private float downRawX;
        private float downRawY;
        private int startX;
        private int startY;
        private boolean dragging;

        PillContainer(Context context) {
            super(context);
        }

        @Override
        protected void onConfigurationChanged(Configuration newConfig) {
            super.onConfigurationChanged(newConfig);
            main.post(() -> safeRun(RecorderPanel.this::reclampAndSnap));
        }

        @Override
        public boolean onInterceptTouchEvent(MotionEvent ev) {
            try {
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downRawX = ev.getRawX();
                    downRawY = ev.getRawY();
                    startX = pillParams != null ? pillParams.x : 0;
                    startY = pillParams != null ? pillParams.y : 0;
                    dragging = false;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    float dx = ev.getRawX() - downRawX;
                    float dy = ev.getRawY() - downRawY;
                    if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                        dragging = true;
                        return true;
                    }
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    dragging = false;
                }
            } catch (Throwable t) {
                logOnce("RecorderPanel intercept touch failed", t);
            }
            return dragging;
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            try {
                if (pillParams == null || wm == null) return false;
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    downRawX = ev.getRawX();
                    downRawY = ev.getRawY();
                    startX = pillParams.x;
                    startY = pillParams.y;
                    dragging = false;
                    return true;
                } else if (action == MotionEvent.ACTION_MOVE) {
                    float dx = ev.getRawX() - downRawX;
                    float dy = ev.getRawY() - downRawY;
                    if (!dragging && Math.hypot(dx, dy) > touchSlop) {
                        dragging = true;
                    }
                    if (dragging) {
                        Rect safe = safeBounds();
                        int maxX = Math.max(safe.left, safe.right - getWidth());
                        int maxY = Math.max(safe.top, safe.bottom - getHeight());
                        pillParams.x = Math.max(safe.left, Math.min(maxX, startX + Math.round(dx)));
                        pillParams.y = Math.max(safe.top, Math.min(maxY, startY + Math.round(dy)));
                        wm.updateViewLayout(this, pillParams);
                    }
                    return true;
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                    if (dragging) {
                        dragging = false;
                        snapAndRemember();
                    }
                    return true;
                }
            } catch (Throwable t) {
                logOnce("RecorderPanel touch failed", t);
            }
            return super.onTouchEvent(ev);
        }
    }

    private final class DrawingBoardView extends View {
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path drawPath = new Path();
        private int pointerId = MotionEvent.INVALID_POINTER_ID;

        DrawingBoardView(Context context) {
            super(context);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            paint.setStrokeWidth(5f * density);
        }

        @Override
        public boolean onTouchEvent(MotionEvent ev) {
            try {
                int action = ev.getActionMasked();
                if (action == MotionEvent.ACTION_DOWN) {
                    pointerId = ev.getPointerId(0);
                    history.begin(activeColor, ev.getX(), ev.getY());
                    invalidate();
                    return true;
                }
                // Follow the first finger only; a second one must not drag the line across the screen.
                int p = ev.findPointerIndex(pointerId);
                if (p < 0) return true;
                if (action == MotionEvent.ACTION_MOVE) {
                    int hist = ev.getHistorySize();
                    for (int h = 0; h < hist; h++) {
                        history.addPoint(ev.getHistoricalX(p, h), ev.getHistoricalY(p, h));
                    }
                    history.addPoint(ev.getX(p), ev.getY(p));
                    invalidate();
                } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL
                        || (action == MotionEvent.ACTION_POINTER_UP && ev.getActionIndex() == p)) {
                    history.addPoint(ev.getX(p), ev.getY(p));
                    history.end();
                    pointerId = MotionEvent.INVALID_POINTER_ID;
                    invalidate();
                }
            } catch (Throwable t) {
                logOnce("DrawingBoard touch failed", t);
            }
            return true;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            try {
                int n = history.size();
                for (int i = 0; i < n; i++) {
                    StrokeHistory.Stroke s = history.get(i);
                    paint.setColor(s.color);
                    if (s.count <= 1) {
                        canvas.drawPoint(s.xs[0], s.ys[0], paint);
                        continue;
                    }
                    drawPath.reset();
                    drawPath.moveTo(s.xs[0], s.ys[0]);
                    if (s.count == 2) {
                        drawPath.lineTo(s.xs[1], s.ys[1]);
                    } else {
                        for (int j = 1; j < s.count - 1; j++) {
                            float midX = (s.xs[j] + s.xs[j + 1]) * 0.5f;
                            float midY = (s.ys[j] + s.ys[j + 1]) * 0.5f;
                            drawPath.quadTo(s.xs[j], s.ys[j], midX, midY);
                        }
                        drawPath.lineTo(s.xs[s.count - 1], s.ys[s.count - 1]);
                    }
                    canvas.drawPath(drawPath, paint);
                }
            } catch (Throwable t) {
                logOnce("DrawingBoard draw failed", t);
            }
        }
    }

    private final class ColorDotButton extends View {
        final int color;
        private boolean selected;
        private final Paint fillPaint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint ringPaint = new Paint(Paint.ANTI_ALIAS_FLAG);

        ColorDotButton(Context context, int color, boolean selected) {
            super(context);
            this.color = color;
            this.selected = selected;
            setClickable(true);
            setLayoutParams(new LinearLayout.LayoutParams(buttonPx, buttonPx));
            fillPaint.setStyle(Paint.Style.FILL);
            fillPaint.setColor(color);
            ringPaint.setStyle(Paint.Style.STROKE);
            ringPaint.setStrokeWidth(2.2f * density);
            ringPaint.setColor(COLOR_WHITE);
        }

        void setSelectedColor(boolean sel) {
            if (this.selected != sel) {
                this.selected = sel;
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float cx = getWidth() * 0.5f;
            float cy = getHeight() * 0.5f;
            float r = 9f * density;
            canvas.drawCircle(cx, cy, r, fillPaint);
            if (selected) {
                canvas.drawCircle(cx, cy, r + 3.5f * density, ringPaint);
            }
        }
    }

    private final class GlyphButton extends View {
        static final int KIND_PAUSE = 0;
        static final int KIND_RESUME = 1;
        static final int KIND_DRAW = 2;
        static final int KIND_UNDO = 3;
        static final int KIND_CLEAR = 4;
        static final int KIND_CLOSE = 5;

        private int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path path = new Path();

        GlyphButton(Context context, int kind) {
            super(context);
            this.kind = kind;
            setClickable(true);
            setLayoutParams(new LinearLayout.LayoutParams(buttonPx, buttonPx));
        }

        void setKind(int kind) {
            this.kind = kind;
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth();
            float h = getHeight();
            float cx = w * 0.5f;
            float cy = h * 0.5f;
            float u = Math.min(w, h) * 0.24f;

            paint.reset();
            paint.setAntiAlias(true);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);

            switch (kind) {
                case KIND_PAUSE: {
                    // Recording indicator dot (red) + white pause bars.
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(COLOR_RED);
                    canvas.drawCircle(w * 0.78f, h * 0.24f, 3.2f * density, paint);
                    paint.setColor(COLOR_WHITE);
                    float barW = u * 0.42f;
                    float gap = u * 0.36f;
                    float top = cy - u * 0.9f;
                    float bottom = cy + u * 0.9f;
                    float r = barW * 0.45f;
                    canvas.drawRoundRect(cx - gap * 0.5f - barW, top, cx - gap * 0.5f, bottom, r, r, paint);
                    canvas.drawRoundRect(cx + gap * 0.5f, top, cx + gap * 0.5f + barW, bottom, r, r, paint);
                    break;
                }
                case KIND_RESUME: {
                    // Paused state: orange indicator dot + orange play triangle.
                    paint.setStyle(Paint.Style.FILL);
                    paint.setColor(COLOR_ORANGE);
                    canvas.drawCircle(w * 0.78f, h * 0.24f, 3.2f * density, paint);
                    path.reset();
                    path.moveTo(cx - u * 0.55f, cy - u * 0.88f);
                    path.lineTo(cx + u * 0.95f, cy);
                    path.lineTo(cx - u * 0.55f, cy + u * 0.88f);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                }
                case KIND_DRAW: {
                    // Angled pencil glyph.
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f * density);
                    paint.setColor(COLOR_WHITE);
                    path.reset();
                    path.moveTo(cx - u * 0.85f, cy + u * 0.85f);
                    path.lineTo(cx - u * 0.65f, cy + u * 0.15f);
                    path.lineTo(cx + u * 0.35f, cy - u * 0.85f);
                    path.lineTo(cx + u * 0.85f, cy - u * 0.35f);
                    path.lineTo(cx - u * 0.15f, cy + u * 0.65f);
                    path.close();
                    canvas.drawPath(path, paint);
                    break;
                }
                case KIND_UNDO: {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2.1f * density);
                    paint.setColor(COLOR_WHITE);
                    path.reset();
                    path.moveTo(cx - u * 0.25f, cy - u * 0.7f);
                    path.lineTo(cx - u * 0.85f, cy - u * 0.15f);
                    path.lineTo(cx - u * 0.25f, cy + u * 0.4f);
                    canvas.drawPath(path, paint);
                    path.reset();
                    path.moveTo(cx - u * 0.8f, cy - u * 0.15f);
                    path.lineTo(cx + u * 0.25f, cy - u * 0.15f);
                    path.quadTo(cx + u * 0.95f, cy - u * 0.15f, cx + u * 0.95f, cy + u * 0.45f);
                    path.quadTo(cx + u * 0.95f, cy + u * 0.85f, cx + u * 0.35f, cy + u * 0.85f);
                    canvas.drawPath(path, paint);
                    break;
                }
                case KIND_CLEAR: {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2f * density);
                    paint.setColor(COLOR_WHITE);
                    canvas.drawLine(cx - u * 0.85f, cy - u * 0.55f, cx + u * 0.85f, cy - u * 0.55f, paint);
                    canvas.drawLine(cx - u * 0.3f, cy - u * 0.85f, cx + u * 0.3f, cy - u * 0.85f, paint);
                    path.reset();
                    path.moveTo(cx - u * 0.6f, cy - u * 0.55f);
                    path.lineTo(cx - u * 0.45f, cy + u * 0.85f);
                    path.lineTo(cx + u * 0.45f, cy + u * 0.85f);
                    path.lineTo(cx + u * 0.6f, cy - u * 0.55f);
                    canvas.drawPath(path, paint);
                    break;
                }
                case KIND_CLOSE: {
                    paint.setStyle(Paint.Style.STROKE);
                    paint.setStrokeWidth(2.2f * density);
                    paint.setColor(COLOR_WHITE);
                    float d = u * 0.65f;
                    canvas.drawLine(cx - d, cy - d, cx + d, cy + d, paint);
                    canvas.drawLine(cx + d, cy - d, cx - d, cy + d, paint);
                    break;
                }
                default:
                    break;
            }
        }
    }
}

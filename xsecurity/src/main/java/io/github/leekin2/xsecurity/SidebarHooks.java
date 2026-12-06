package io.github.leekin2.xsecurity;

import android.app.AlertDialog;
import android.content.ClipData;
import android.content.ClipboardManager;
import android.content.Context;
import android.content.Intent;
import android.content.SharedPreferences;
import android.content.res.ColorStateList;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.RippleDrawable;
import android.os.Handler;
import android.os.Looper;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;

/**
 * Optimized HyperOS 4 Security sidebar tools:
 * - Clipboard history (last 50 texts, pin/unpin/delete, sensitive copies excluded)
 * - Clean 2-column sidebar with a 2x2 rounded glass tool header (screenshot, screen record,
 *   clipboard, Circle to Search) sized to the widened panel, dynamic height calculation
 *   for 2-column rows, and All-Apps drawer width adjustment so nothing clips off-screen.
 */
final class SidebarHooks {
    private static final String HEADER = "xsecurity.sidebar.header";
    private static final String CLIPS = "xsecurity_clipboard";
    private static final int MAX = 50;
    private static final int HEADER_HEIGHT_2X2_DP = 88;
    private static final int HEADER_HEIGHT_SINGLE_DP = 46;
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static volatile boolean listening;
    private static java.lang.ref.WeakReference<android.app.Dialog> activeHistoryDialog = new java.lang.ref.WeakReference<>(null);
    private static volatile boolean blurMethodsInit;
    private static Method mPassWindowBlur, mBgBlurMode, mBgBlurRadius, mViewBlurMode, mBgBlendColors;
    private final Hooks hooks;
    private final ClassLoader loader;
    private final boolean clipboard;
    private final boolean twoColumns;

    SidebarHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
        this.clipboard = Features.enabled(Features.SIDEBAR_CLIPBOARD);
        this.twoColumns = false;
    }

    void install(DexTargets targets) throws Throwable {
        if (clipboard) {
            Class<?> service = Class.forName("com.miui.dock.DockMonitorService", false, loader);
            hooks.install(service.getDeclaredMethod("onCreate"), chain -> {
                Object result = chain.proceed();
                listen((Context) chain.getThisObject());
                return result;
            });
        }
        List<Class<?>> panels = targets.classesUsing("kashi_sidebar_panel", "NewDock updateDockModelList data size: ");
        if (panels.isEmpty()) throw new ClassNotFoundException("Sidebar panel not found");
        for (Class<?> panel : panels) {
            for (Constructor<?> c : panel.getDeclaredConstructors()) {
                hooks.install(c, chain -> {
                    Object result = chain.proceed();
                    ViewGroup view = (ViewGroup) chain.getThisObject();
                    MAIN.post(() -> {
                        try { decorate(view); } catch (Throwable t) { hooks.error("sidebar tools", t); }
                    });
                    return result;
                });
            }
        }
        adjustDockHeight(targets);
        if (twoColumns) {
            widenPanel();
            fitAllAppsDrawer();
        }
    }

    // --- Clipboard history ------------------------------------------------------------------

    private static synchronized void listen(Context context) {
        if (listening || context == null) return;
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        ClipboardManager clip = app.getSystemService(ClipboardManager.class);
        if (clip == null) return;
        Context finalApp = app;
        clip.addPrimaryClipChangedListener(() -> {
            try {
                ClipData data = clip.getPrimaryClip();
                if (data == null || data.getItemCount() == 0) return;
                CharSequence text = data.getItemAt(0).coerceToText(finalApp);
                if (text == null || text.toString().trim().isEmpty()) return;
                // Passwords from password managers are marked sensitive: never kept.
                if (data.getDescription() != null && data.getDescription().getExtras() != null
                        && data.getDescription().getExtras().getBoolean("android.content.extra.IS_SENSITIVE")) return;
                String value = text.toString();
                if (secret(value)) return;
                // Long texts are kept only in part; the file is written off the main thread.
                String kept = value.length() > MAX_CHARS ? value.substring(0, MAX_CHARS) : value;
                WRITER.execute(() -> add(finalApp, kept));
            } catch (Throwable t) {
                android.util.Log.w("XSecurity", "clipboard history", t);
            }
        });
        listening = true;
    }

    /** One entry is kept up to this many characters. */
    private static final int MAX_CHARS = 6000;
    private static final java.util.concurrent.ExecutorService WRITER = java.util.concurrent.Executors.newSingleThreadExecutor();
    private static final java.util.regex.Pattern CODE = java.util.regex.Pattern.compile("\\s*\\d{4,8}\\s*");
    private static final java.util.regex.Pattern IBAN = java.util.regex.Pattern.compile("(?i)\\s*[A-Z]{2}\\d{2}[ A-Z0-9]{11,30}\\s*");
    private static final java.util.regex.Pattern CARD = java.util.regex.Pattern.compile("\\s*(?:\\d[ -]?){13,19}\\s*");

    /** One-time codes, card numbers and IBANs are never kept in the history. */
    private static boolean secret(String text) {
        return CODE.matcher(text).matches() || CARD.matcher(text).matches() || IBAN.matcher(text).matches();
    }

    private static final class Clip {
        String text;
        boolean pinned;
        long time;
    }

    private static synchronized List<Clip> load(Context context) {
        List<Clip> out = new ArrayList<>();
        try {
            JSONArray array = new JSONArray(prefs(context).getString("items", "[]"));
            for (int i = 0; i < array.length(); i++) {
                JSONObject o = array.getJSONObject(i);
                Clip c = new Clip();
                c.text = o.getString("t");
                c.pinned = o.optBoolean("p");
                c.time = o.optLong("d");
                out.add(c);
            }
        } catch (Throwable ignored) { }
        return out;
    }

    private static void save(Context context, List<Clip> clips) {
        JSONArray array = new JSONArray();
        try {
            for (Clip c : clips) array.put(new JSONObject().put("t", c.text).put("p", c.pinned).put("d", c.time));
        } catch (Throwable ignored) { }
        prefs(context).edit().putString("items", array.toString()).apply();
    }

    private static SharedPreferences prefs(Context context) {
        return context.getSharedPreferences(CLIPS, Context.MODE_PRIVATE);
    }

    private static synchronized void add(Context context, String text) {
        List<Clip> clips = load(context);
        boolean pinned = false;
        for (int i = clips.size() - 1; i >= 0; i--) {
            if (clips.get(i).text.equals(text)) { pinned = clips.get(i).pinned; clips.remove(i); }
        }
        Clip c = new Clip();
        c.text = text;
        c.pinned = pinned;
        c.time = System.currentTimeMillis();
        clips.add(0, c);
        int unpinned = 0;
        for (int i = 0; i < clips.size(); i++) {
            if (clips.get(i).pinned) continue;
            if (++unpinned > MAX) { clips.remove(i); i--; }
        }
        save(context, clips);
    }

    /** Title, empty, copied, pin, unpin, delete, clear, clear question, copy. */
    private static String[] words() {
        switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr": return new String[] {"Pano geçmişi", "Henüz kopyalanan bir şey yok", "Kopyalandı", "Sabitle", "Sabitlemeyi kaldır", "Sil", "Temizle", "Sabitlenmemiş tüm kayıtlar silinsin mi?", "Kopyala"};
            case "ru": return new String[] {"История буфера", "Пока ничего не скопировано", "Скопировано", "Закрепить", "Открепить", "Удалить", "Очистить", "Удалить все незакреплённые записи?", "Копировать"};
            case "es": return new String[] {"Historial del portapapeles", "Aún no se ha copiado nada", "Copiado", "Fijar", "Desfijar", "Eliminar", "Borrar", "¿Borrar todo lo no fijado?", "Copiar"};
            case "zh": return new String[] {"剪贴板历史", "还没有复制内容", "已复制", "置顶", "取消置顶", "删除", "清空", "清空所有未置顶的记录？", "复制"};
            default: return new String[] {"Clipboard history", "Nothing copied yet", "Copied", "Pin", "Unpin", "Delete", "Clear", "Clear everything that is not pinned?", "Copy"};
        }
    }

    private static void showHistory(Context context) {
        showHistory(context, null);
    }

    private static void showHistory(Context context, ViewGroup sidebarPanel) {
        android.app.Dialog existing = activeHistoryDialog.get();
        if (existing != null && existing.isShowing()) {
            try { existing.dismiss(); } catch (Throwable ignored) { }
        }
        String[] w = words();
        float dp = context.getResources().getDisplayMetrics().density;
        boolean dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;

        // If Video Toolbox (or another right-hand panel) is open beside the sidebar, temporarily
        // hide it so it does not bleed behind the frosted-glass clipboard panel.
        List<View> hiddenSiblings = new ArrayList<>();
        if (sidebarPanel != null && sidebarPanel.getParent() instanceof ViewGroup) {
            ViewGroup container = (ViewGroup) sidebarPanel.getParent();
            for (int i = 0; i < container.getChildCount(); i++) {
                View child = container.getChildAt(i);
                if (child != sidebarPanel && child.getVisibility() == View.VISIBLE && child.getWidth() > sidebarPanel.getWidth()) {
                    child.setVisibility(View.INVISIBLE);
                    hiddenSiblings.add(child);
                }
            }
        }

        android.app.Dialog dialog = new android.app.Dialog(context, android.R.style.Theme_DeviceDefault_Dialog_NoActionBar);
        dialog.requestWindowFeature(android.view.Window.FEATURE_NO_TITLE);
        dialog.setCanceledOnTouchOutside(true);
        dialog.setOnDismissListener(d -> {
            for (View v : hiddenSiblings) v.setVisibility(View.VISIBLE);
        });

        LinearLayout root = new LinearLayout(context);
        root.setOrientation(LinearLayout.VERTICAL);
        int pad = Math.round(14 * dp);
        root.setPadding(pad, Math.round(16 * dp), pad, pad);
        GradientDrawable panelBg = new GradientDrawable();
        panelBg.setCornerRadius(24 * dp);
        // Ultra-sheer liquid glass tint so the live HyperOS window blur shines through cleanly.
        panelBg.setColor(dark ? 0x1A181A20 : 0x1CFFFFFF);
        panelBg.setStroke(Math.max(1, Math.round(0.75f * dp)), 0x38FFFFFF);
        root.setBackground(panelBg);
        root.setClipToOutline(true);
        applyGlassBlur(root, dark);

        android.widget.TextView title = new android.widget.TextView(context);
        title.setText(w[0]);
        title.setTextColor(0xF5FFFFFF);
        title.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 17);
        title.setTypeface(null, android.graphics.Typeface.BOLD);
        LinearLayout.LayoutParams titleLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
        titleLp.bottomMargin = Math.round(10 * dp);
        titleLp.leftMargin = Math.round(4 * dp);
        root.addView(title, titleLp);

        android.widget.ScrollView scroll = new android.widget.ScrollView(context);
        scroll.setVerticalScrollBarEnabled(false);
        LinearLayout listBox = new LinearLayout(context);
        listBox.setOrientation(LinearLayout.VERTICAL);
        scroll.addView(listBox, new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        LinearLayout.LayoutParams scrollLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, 0, 1f);
        root.addView(scroll, scrollLp);

        android.widget.TextView clearBtn = new android.widget.TextView(context);
        clearBtn.setText(w[6]);
        clearBtn.setTextColor(0xF5FFFFFF);
        clearBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
        clearBtn.setGravity(Gravity.CENTER);
        GradientDrawable clearBg = new GradientDrawable();
        clearBg.setCornerRadius(21 * dp);
        clearBg.setColor(0x26FFFFFF);
        clearBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x44FFFFFF), clearBg, null));
        LinearLayout.LayoutParams clearLp = new LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, Math.round(42 * dp));
        clearLp.topMargin = Math.round(10 * dp);
        root.addView(clearBtn, clearLp);

        Runnable[] populate = new Runnable[1];
        populate[0] = () -> {
            listBox.removeAllViews();
            List<Clip> clips = load(context);
            List<Clip> ordered = new ArrayList<>();
            for (Clip c : clips) if (c.pinned) ordered.add(c);
            for (Clip c : clips) if (!c.pinned) ordered.add(c);
            clearBtn.setVisibility(ordered.isEmpty() ? View.GONE : View.VISIBLE);
            if (ordered.isEmpty()) {
                android.widget.TextView empty = new android.widget.TextView(context);
                empty.setText(w[1]);
                empty.setTextColor(0xB8FFFFFF);
                empty.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 14);
                empty.setGravity(Gravity.CENTER);
                empty.setPadding(0, Math.round(28 * dp), 0, Math.round(28 * dp));
                listBox.addView(empty, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
                return;
            }
            for (int i = 0; i < ordered.size(); i++) {
                final Clip item = ordered.get(i);
                LinearLayout card = new LinearLayout(context);
                card.setOrientation(LinearLayout.VERTICAL);
                int cp = Math.round(12 * dp);
                card.setPadding(cp, Math.round(11 * dp), cp, Math.round(10 * dp));
                GradientDrawable cardBg = new GradientDrawable();
                cardBg.setCornerRadius(16 * dp);
                cardBg.setColor(item.pinned ? 0x2AFFFFFF : 0x16FFFFFF);
                card.setBackground(cardBg);
                LinearLayout.LayoutParams cardLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (i > 0) cardLp.topMargin = Math.round(8 * dp);

                android.widget.TextView tv = new android.widget.TextView(context);
                tv.setText(item.text.trim());
                tv.setTextColor(0xF5FFFFFF);
                tv.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 13.5f);
                tv.setMaxLines(4);
                tv.setEllipsize(android.text.TextUtils.TruncateAt.END);
                tv.setLineSpacing(2 * dp, 1f);
                card.addView(tv, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                LinearLayout actions = new LinearLayout(context);
                actions.setOrientation(LinearLayout.HORIZONTAL);
                actions.setGravity(Gravity.CENTER_VERTICAL);
                LinearLayout.LayoutParams actLp = new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                actLp.topMargin = Math.round(10 * dp);

                int iconBox = Math.round(32 * dp);
                int iconPad = Math.round(6 * dp);

                ImageView pinBtn = new ImageView(context);
                pinBtn.setImageDrawable(new CardIcon(CardIcon.PIN, item.pinned ? 0xFFFFD54F : 0xDCFFFFFF, item.pinned));
                pinBtn.setPadding(iconPad, iconPad, iconPad, iconPad);
                pinBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
                pinBtn.setOnClickListener(v -> {
                    synchronized (SidebarHooks.class) {
                        List<Clip> all = load(context);
                        for (Clip c : all) if (c.text.equals(item.text)) { c.pinned = !c.pinned; break; }
                        save(context, all);
                    }
                    populate[0].run();
                });
                actions.addView(pinBtn, new LinearLayout.LayoutParams(iconBox, iconBox));

                ImageView delBtn = new ImageView(context);
                delBtn.setImageDrawable(new CardIcon(CardIcon.DELETE, 0xDCFFFFFF, false));
                delBtn.setPadding(iconPad, iconPad, iconPad, iconPad);
                delBtn.setScaleType(ImageView.ScaleType.FIT_CENTER);
                delBtn.setOnClickListener(v -> {
                    synchronized (SidebarHooks.class) {
                        List<Clip> all = load(context);
                        for (int k = all.size() - 1; k >= 0; k--) {
                            if (all.get(k).text.equals(item.text)) { all.remove(k); break; }
                        }
                        save(context, all);
                    }
                    populate[0].run();
                });
                LinearLayout.LayoutParams delLp = new LinearLayout.LayoutParams(iconBox, iconBox);
                delLp.leftMargin = Math.round(6 * dp);
                actions.addView(delBtn, delLp);

                actions.addView(new View(context), new LinearLayout.LayoutParams(0, 1, 1f));

                android.widget.TextView copyBtn = new android.widget.TextView(context);
                copyBtn.setText(w[8]);
                copyBtn.setTextColor(0xF5FFFFFF);
                copyBtn.setTextSize(android.util.TypedValue.COMPLEX_UNIT_SP, 12.5f);
                copyBtn.setGravity(Gravity.CENTER);
                copyBtn.setPadding(Math.round(14 * dp), Math.round(5 * dp), Math.round(14 * dp), Math.round(5 * dp));
                GradientDrawable copyBg = new GradientDrawable();
                copyBg.setCornerRadius(14 * dp);
                copyBg.setColor(0x28FFFFFF);
                copyBtn.setBackground(new RippleDrawable(ColorStateList.valueOf(0x50FFFFFF), copyBg, null));
                View.OnClickListener doCopy = v -> {
                    ClipboardManager cm = context.getSystemService(ClipboardManager.class);
                    if (cm != null) cm.setPrimaryClip(ClipData.newPlainText("text", item.text));
                    Toast.makeText(context, w[2], Toast.LENGTH_SHORT).show();
                    dialog.dismiss();
                };
                copyBtn.setOnClickListener(doCopy);
                tv.setOnClickListener(doCopy);
                actions.addView(copyBtn, new LinearLayout.LayoutParams(
                        ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT));

                card.addView(actions, actLp);
                listBox.addView(card, cardLp);
            }
        };
        populate[0].run();

        clearBtn.setOnClickListener(v -> confirm(context, () -> {
            synchronized (SidebarHooks.class) {
                List<Clip> kept = new ArrayList<>();
                for (Clip c : load(context)) if (c.pinned) kept.add(c);
                save(context, kept);
            }
            populate[0].run();
        }));

        dialog.setContentView(root);
        android.view.Window win = dialog.getWindow();
        if (win != null) {
            win.setBackgroundDrawable(new android.graphics.drawable.ColorDrawable(android.graphics.Color.TRANSPARENT));
            win.clearFlags(WindowManager.LayoutParams.FLAG_DIM_BEHIND);
            win.addFlags(WindowManager.LayoutParams.FLAG_BLUR_BEHIND);
            try {
                win.setBackgroundBlurRadius(120);
            } catch (Throwable ignored) { }
            android.util.DisplayMetrics dm = context.getResources().getDisplayMetrics();
            int panelW = Math.min(Math.round(256 * dp), Math.round(dm.widthPixels * 0.68f));
            int panelH = Math.min(Math.round(480 * dp), Math.round(dm.heightPixels * 0.64f));
            win.setLayout(panelW, panelH);
            WindowManager.LayoutParams wlp = win.getAttributes();
            int edgeGap = Math.round(10 * dp);
            if (sidebarPanel != null && sidebarPanel.getWidth() > 0) {
                int[] loc = new int[2];
                sidebarPanel.getLocationOnScreen(loc);
                wlp.gravity = Gravity.TOP | Gravity.START;
                if (loc[0] < dm.widthPixels / 2) {
                    wlp.x = loc[0] + sidebarPanel.getWidth() + edgeGap;
                } else {
                    wlp.x = Math.max(edgeGap, loc[0] - panelW - edgeGap);
                }
                int minY = Math.round(48 * dp);
                int maxY = Math.max(minY, dm.heightPixels - panelH - Math.round(24 * dp));
                int centeredOnSidebar = loc[1] + (sidebarPanel.getHeight() - panelH) / 2;
                wlp.y = Math.max(minY, Math.min(maxY, centeredOnSidebar));
            } else {
                wlp.gravity = Gravity.START | Gravity.CENTER_VERTICAL;
                wlp.x = Math.round(74 * dp);
            }
            try { wlp.setBlurBehindRadius(0); } catch (Throwable ignored) { }
            win.setAttributes(wlp);
        }
        if (showDialog(dialog)) {
            activeHistoryDialog = new java.lang.ref.WeakReference<>(dialog);
        } else {
            for (View v : hiddenSiblings) v.setVisibility(View.VISIBLE);
        }
    }

    private static void initBlurMethods() {
        if (blurMethodsInit) return;
        synchronized (SidebarHooks.class) {
            if (blurMethodsInit) return;
            Class<?> vc = View.class;
            try { mPassWindowBlur = vc.getMethod("setPassWindowBlurEnabled", boolean.class); } catch (Throwable ignored) { }
            try { mBgBlurMode = vc.getMethod("setMiBackgroundBlurMode", int.class); } catch (Throwable ignored) { }
            try { mBgBlurRadius = vc.getMethod("setMiBackgroundBlurRadius", int.class); } catch (Throwable ignored) { }
            try { mViewBlurMode = vc.getMethod("setMiViewBlurMode", int.class); } catch (Throwable ignored) { }
            try { mBgBlendColors = vc.getMethod("setMiBackgroundBlendColors", ArrayList.class); } catch (Throwable ignored) { }
            blurMethodsInit = true;
        }
    }

    private static void applyGlassBlur(View view, boolean dark) {
        try {
            initBlurMethods();
            if (mPassWindowBlur != null) try { mPassWindowBlur.invoke(view, true); } catch (Throwable ignored) { }
            if (mBgBlurMode != null) try { mBgBlurMode.invoke(view, 1); } catch (Throwable ignored) { }
            if (mBgBlurRadius != null) try { mBgBlurRadius.invoke(view, 120); } catch (Throwable ignored) { }
            if (mViewBlurMode != null) try { mViewBlurMode.invoke(view, 1); } catch (Throwable ignored) { }
            if (mBgBlendColors != null) {
                ArrayList<android.graphics.Point> blend = new ArrayList<>(2);
                if (dark) {
                    blend.add(new android.graphics.Point(0x2412141A, 3));
                    blend.add(new android.graphics.Point(0x1EFFFFFF, 15));
                } else {
                    blend.add(new android.graphics.Point(0x1CFFFFFF, 3));
                    blend.add(new android.graphics.Point(0x14FFFFFF, 15));
                }
                try { mBgBlendColors.invoke(view, blend); } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
    }

    /** Crisp pin and trash icons for clipboard cards. */
    private static final class CardIcon extends Drawable {
        static final int PIN = 0, DELETE = 1;
        private final int kind;
        private final boolean filled;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path workPath = new android.graphics.Path();

        CardIcon(int kind, int color, boolean filled) {
            this.kind = kind;
            this.filled = filled;
            stroke.setColor(color);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            fill.setColor(color);
            fill.setStyle(Paint.Style.FILL);
        }

        @Override public void draw(Canvas canvas) {
            float w = getBounds().width(), h = getBounds().height();
            float s = Math.min(w, h);
            if (s <= 0) return;
            float l = getBounds().left + (w - s) / 2f, t = getBounds().top + (h - s) / 2f;
            stroke.setStrokeWidth(s * 0.065f);
            workPath.rewind();
            if (kind == PIN) {
                // Vertical thumbtack: top bar, tapered body, bottom needle
                workPath.moveTo(l + s * 0.30f, t + s * 0.16f);
                workPath.lineTo(l + s * 0.70f, t + s * 0.16f);
                workPath.moveTo(l + s * 0.36f, t + s * 0.16f);
                workPath.lineTo(l + s * 0.36f, t + s * 0.44f);
                workPath.lineTo(l + s * 0.24f, t + s * 0.58f);
                workPath.lineTo(l + s * 0.76f, t + s * 0.58f);
                workPath.lineTo(l + s * 0.64f, t + s * 0.44f);
                workPath.lineTo(l + s * 0.64f, t + s * 0.16f);
                if (filled) canvas.drawPath(workPath, fill);
                canvas.drawPath(workPath, stroke);
                canvas.drawLine(l + s * 0.50f, t + s * 0.58f, l + s * 0.50f, t + s * 0.88f, stroke);
            } else {
                // Exact 24x24 hollow Material trash icon using EVEN_ODD path cutout (never fills center).
                float u = s / 24f;
                workPath.setFillType(android.graphics.Path.FillType.EVEN_ODD);
                // Outer bin (6,7)-(18,21) with bottom corners rounded
                workPath.addRoundRect(l + 6f * u, t + 7f * u, l + 18f * u, t + 21f * u, 1.5f * u, 1.5f * u, android.graphics.Path.Direction.CW);
                // Inner hollow cutout (8,9)-(16,19)
                workPath.addRect(l + 8f * u, t + 9f * u, l + 16f * u, t + 19f * u, android.graphics.Path.Direction.CW);
                canvas.drawPath(workPath, fill);
                // Lid bar (5,4)-(19,6) + top handle (9.5,2.5)-(14.5,4)
                canvas.drawRect(l + 5f * u, t + 4.2f * u, l + 19f * u, t + 6.0f * u, fill);
                canvas.drawRect(l + 9.2f * u, t + 2.6f * u, l + 14.8f * u, t + 4.2f * u, fill);
            }
        }

        @Override public void setAlpha(int a) { stroke.setAlpha(a); fill.setAlpha(a); }
        @Override public void setColorFilter(ColorFilter f) { stroke.setColorFilter(f); fill.setColorFilter(f); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    private static void confirm(Context context, Runnable action) {
        Context themed = new android.view.ContextThemeWrapper(context, android.R.style.Theme_DeviceDefault_Dialog_Alert);
        AlertDialog d = new AlertDialog.Builder(themed).setMessage(words()[7])
                .setPositiveButton(android.R.string.ok, (x, y) -> action.run())
                .setNegativeButton(android.R.string.cancel, null).create();
        showDialog(d);
    }

    /** Window types that sit above the sidebar panel itself (TYPE_DISPLAY_OVERLAY), then the usual overlay. */
    private static final int[] OVERLAY_TYPES = {2026, WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY};

    /**
     * Shows a dialog above the open sidebar. The sidebar panel is a display overlay, so a dialog
     * of the ordinary overlay type opened under it; the higher type is tried first.
     */
    private static boolean showDialog(android.app.Dialog dialog) {
        for (int type : OVERLAY_TYPES) {
            try {
                if (dialog.getWindow() != null) dialog.getWindow().setType(type);
                dialog.show();
                return true;
            } catch (Throwable t) {
                android.util.Log.w("XSecurity", "sidebar dialog type " + type + " refused", t);
            }
        }
        return false;
    }

    // --- Tools on top of the sidebar ----------------------------------------------------------

    private void decorate(ViewGroup panel) {
        if (panel.findViewWithTag(HEADER) != null) return;
        Context context = panel.getContext();
        float dp = context.getResources().getDisplayMetrics().density;
        boolean dark = (context.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        View list = null;
        for (int i = 0; i < panel.getChildCount(); i++) {
            View child = panel.getChildAt(i);
            if (child.getClass().getName().contains("RecyclerView")) list = child;
        }
        if (list == null) return;

        int padH = Math.round(6 * dp);
        int gap = Math.round(6 * dp);
        LinearLayout header = new LinearLayout(context);
        header.setTag(HEADER);
        header.setOrientation(LinearLayout.VERTICAL);
        header.setGravity(Gravity.CENTER_HORIZONTAL);
        header.setPadding(padH, Math.round(4 * dp), padH, Math.round(4 * dp));

        int headerHeight;
        if (twoColumns) {
            int btnH = Math.round(37 * dp);
            LinearLayout row1 = toolRow(context);
            row1.addView(toolButton(context, Glyph.SCREENSHOT, dark, dp, v -> screenshot(panel)), rowCell(btnH, gap / 2));
            row1.addView(toolButton(context, Glyph.RECORD, dark, dp, v -> closeThen(panel, () -> record(context))), rowCell(btnH, gap / 2));

            LinearLayout row2 = toolRow(context);
            if (clipboard) {
                row2.addView(toolButton(context, Glyph.CLIPBOARD, dark, dp, v -> closeThen(panel, () -> showHistory(context))), rowCell(btnH, gap / 2));
            }
            row2.addView(toolButton(context, Glyph.SEARCH, dark, dp, v -> closeThen(panel, () -> circleToSearch(context))), rowCell(btnH, gap / 2));

            header.addView(row1, new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnH));
            LinearLayout.LayoutParams r2p = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, btnH);
            r2p.topMargin = gap;
            header.addView(row2, r2p);
            headerHeight = Math.round(HEADER_HEIGHT_2X2_DP * dp);
        } else if (clipboard) {
            int btnSize = Math.round(44 * dp);
            header.setPadding(padH, 0, padH, 0);
            header.addView(toolButton(context, Glyph.CLIPBOARD, dark, dp, v -> showHistory(context, panel)),
                    new LinearLayout.LayoutParams(btnSize, btnSize));
            headerHeight = btnSize;
        } else {
            return;
        }

        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, headerHeight, Gravity.TOP);
        lp.topMargin = Math.round(10 * dp);
        panel.addView(header, lp);

        if (list.getLayoutParams() instanceof ViewGroup.MarginLayoutParams) {
            ViewGroup.MarginLayoutParams listParams = (ViewGroup.MarginLayoutParams) list.getLayoutParams();
            listParams.topMargin += headerHeight + Math.round(4 * dp);
            list.setLayoutParams(listParams);
        }

        if (twoColumns) {
            int sidePad = Math.round(4 * dp);
            list.setPadding(sidePad, list.getPaddingTop(), sidePad, list.getPaddingBottom());
            try {
                Class<?> grid = Class.forName("androidx.recyclerview.widget.GridLayoutManager", false, list.getClass().getClassLoader());
                Object manager = grid.getConstructor(Context.class, int.class).newInstance(context, 2);
                for (Method m : list.getClass().getMethods()) {
                    if (m.getName().equals("setLayoutManager") && m.getParameterCount() == 1) {
                        m.invoke(list, manager);
                        break;
                    }
                }
            } catch (Throwable t) {
                hooks.error("sidebar two columns", t);
            }
        }
    }

    private static LinearLayout toolRow(Context context) {
        LinearLayout row = new LinearLayout(context);
        row.setOrientation(LinearLayout.HORIZONTAL);
        row.setGravity(Gravity.CENTER);
        return row;
    }

    private static LinearLayout.LayoutParams rowCell(int height, int marginH) {
        LinearLayout.LayoutParams p = new LinearLayout.LayoutParams(0, height, 1f);
        p.leftMargin = marginH;
        p.rightMargin = marginH;
        return p;
    }

    private static View toolButton(Context context, int kind, boolean dark, float dp, View.OnClickListener click) {
        ImageView b = new ImageView(context);
        // HyperOS sidebar uses a frosted glass pill; match the stock bottom all-apps tile
        // (soft translucent squircle, no border stroke, crisp white icon).
        b.setImageDrawable(new Glyph(kind, 0xF5FFFFFF));
        int pad = Math.round(11 * dp);
        b.setPadding(pad, pad, pad, pad);
        b.setScaleType(ImageView.ScaleType.FIT_CENTER);

        GradientDrawable bg = new GradientDrawable();
        bg.setCornerRadius(14 * dp);
        bg.setColor(dark ? 0x28FFFFFF : 0x38FFFFFF);
        b.setBackground(new RippleDrawable(
                ColorStateList.valueOf(0x44FFFFFF), bg, null));
        b.setOnClickListener(click);
        return b;
    }

    /**
     * Closes the sidebar the way a tap beside it does: the panel sits in a full-screen container
     * (sidebar_panel_container) whose click closes it with HyperOS's own animation. Then the tool
     * runs, so the tool's window, recording or Circle to Search capture is never covered by the
     * sidebar. If no container is found, the tool still runs.
     */
    private static void closeThen(ViewGroup panel, Runnable tool) {
        try {
            View container = null;
            for (android.view.ViewParent p = panel.getParent(); p instanceof View; p = p.getParent()) {
                View v = (View) p;
                if (v.getId() != View.NO_ID) {
                    String name = null;
                    try { name = v.getResources().getResourceEntryName(v.getId()); } catch (Throwable ignored) { }
                    if ("sidebar_panel_container".equals(name)) { container = v; break; }
                }
            }
            if (container != null && container.isClickable()) container.performClick();
        } catch (Throwable t) {
            android.util.Log.w("XSecurity", "sidebar close", t);
        }
        MAIN.postDelayed(() -> {
            try { tool.run(); } catch (Throwable t) { android.util.Log.w("XSecurity", "sidebar tool", t); }
        }, 250);
    }

    private static void screenshot(ViewGroup panel) {
        View root = panel.getRootView();
        if (root == null) return;
        root.setAlpha(0f);
        MAIN.postDelayed(() -> {
            try {
                String action = (String) Class.forName("android.content.MiuiIntent").getField("ACTION_CAPTURE_SCREENSHOT").get(null);
                Object current = android.os.UserHandle.class.getField("CURRENT").get(null);
                panel.getContext().sendBroadcastAsUser(new Intent(action), (android.os.UserHandle) current);
            } catch (Throwable t) {
                android.util.Log.w("XSecurity", "sidebar screenshot", t);
            }
        }, 250);
        // After the capture the sidebar closes as after any other tool; it is shown again
        // (alpha back to 1) only once it is gone, so it does not flash back on screen.
        MAIN.postDelayed(() -> closeThen(panel, () -> root.setAlpha(1f)), 1200);
    }

    private static void record(Context context) {
        try {
            Intent intent = new Intent("miui.intent.screenrecorder.RECORDER_SERVICE")
                    .setPackage("com.miui.screenrecorder").putExtra("is_start_immediately", true);
            context.startForegroundService(intent);
        } catch (Throwable t) {
            Toast.makeText(context, "Screen recorder unavailable", Toast.LENGTH_SHORT).show();
        }
    }

    private static void circleToSearch(Context context) {
        Intent ask = new Intent("io.github.leekin2.xgoogle.CIRCLE_TO_SEARCH").setPackage("com.android.systemui");
        context.sendOrderedBroadcast(ask, null, new android.content.BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (getResultCode() == 1) return;
                try {
                    c.startActivity(new Intent(Intent.ACTION_VIEW, android.net.Uri.parse("googleapp://lens"))
                            .setPackage("com.google.android.googlequicksearchbox").addFlags(Intent.FLAG_ACTIVITY_NEW_TASK));
                } catch (Throwable ignored) { }
            }
        }, null, 0, null, null);
    }

    /** Crisp vector icons drawn in theme-adaptive color so every tool button is sharp and visible. */
    private static final class Glyph extends Drawable {
        static final int CLIPBOARD = 0, SEARCH = 1, SCREENSHOT = 2, RECORD = 3;
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final android.graphics.Path outer = new android.graphics.Path();
        private final android.graphics.Path bump = new android.graphics.Path();
        private final android.graphics.Path cutout = new android.graphics.Path();

        Glyph(int kind, int color) {
            this.kind = kind;
            paint.setColor(color);
            paint.setStyle(Paint.Style.STROKE);
            paint.setStrokeCap(Paint.Cap.ROUND);
            paint.setStrokeJoin(Paint.Join.ROUND);
            fill.setColor(kind == RECORD ? 0xFFEF4444 : color);
            fill.setStyle(Paint.Style.FILL);
        }

        @Override public void draw(Canvas canvas) {
            float w = getBounds().width(), h = getBounds().height();
            float s = Math.min(w, h);
            paint.setStrokeWidth(s * 0.065f);
            float l = getBounds().left + (w - s) / 2, t = getBounds().top + (h - s) / 2;
            switch (kind) {
                case SEARCH:
                    canvas.drawCircle(l + s * 0.44f, t + s * 0.44f, s * 0.27f, paint);
                    canvas.drawLine(l + s * 0.64f, t + s * 0.64f, l + s * 0.86f, t + s * 0.86f, paint);
                    break;
                case SCREENSHOT: {
                    float a = s * 0.16f, b = s * 0.36f, c = s * 0.64f, d = s * 0.84f;
                    // Four corner crop brackets
                    canvas.drawLine(l + a, t + b, l + a, t + a, paint);
                    canvas.drawLine(l + a, t + a, l + b, t + a, paint);
                    canvas.drawLine(l + c, t + a, l + d, t + a, paint);
                    canvas.drawLine(l + d, t + a, l + d, t + b, paint);
                    canvas.drawLine(l + a, t + c, l + a, t + d, paint);
                    canvas.drawLine(l + a, t + d, l + b, t + d, paint);
                    canvas.drawLine(l + c, t + d, l + d, t + d, paint);
                    canvas.drawLine(l + d, t + c, l + d, t + d, paint);
                    break;
                }
                case RECORD:
                    canvas.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.36f, paint);
                    canvas.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.18f, fill);
                    break;
                default: {
                    // Exact 24x24 filled Material clipboard glyph with clip ring cutout + 3 text lines.
                    float u = s / 24f;
                    outer.rewind();
                    outer.addRoundRect(l + 3f * u, t + 2f * u, l + 21f * u, t + 22f * u, 2f * u, 2f * u, android.graphics.Path.Direction.CW);
                    bump.rewind();
                    bump.addCircle(l + 12f * u, t + 2.8f * u, 2.8f * u, android.graphics.Path.Direction.CW);
                    outer.op(bump, android.graphics.Path.Op.UNION);
                    cutout.rewind();
                    cutout.moveTo(l + 5f * u, t + 4f * u);
                    cutout.lineTo(l + 7f * u, t + 4f * u);
                    cutout.lineTo(l + 7f * u, t + 7f * u);
                    cutout.lineTo(l + 17f * u, t + 7f * u);
                    cutout.lineTo(l + 17f * u, t + 4f * u);
                    cutout.lineTo(l + 19f * u, t + 4f * u);
                    cutout.lineTo(l + 19f * u, t + 20f * u);
                    cutout.lineTo(l + 5f * u, t + 20f * u);
                    cutout.close();
                    cutout.addCircle(l + 12f * u, t + 2.8f * u, 1.0f * u, android.graphics.Path.Direction.CW);
                    outer.op(cutout, android.graphics.Path.Op.DIFFERENCE);
                    canvas.drawPath(outer, fill);
                    // Three crisp horizontal bars inside the board
                    canvas.drawRect(l + 7.5f * u, t + 10.5f * u, l + 16.5f * u, t + 12.1f * u, fill);
                    canvas.drawRect(l + 7.5f * u, t + 14.0f * u, l + 16.5f * u, t + 15.6f * u, fill);
                    canvas.drawRect(l + 7.5f * u, t + 17.5f * u, l + 13.5f * u, t + 19.1f * u, fill);
                    break;
                }
            }
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); fill.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); fill.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }

    // --- Dynamic height & width sizing ------------------------------------------------------

    /** Adds header height to TurboUtils.getNewDockHeight (y2.c) and clamps cleanly to max dock height. */
    private void adjustDockHeight(DexTargets targets) {
        try {
            List<Method> methods = targets.usingStrings("kashi_sidebar_height", "int", "getNewDockHeight dockModelList: ");
            if (methods.isEmpty()) return;
            Method getHeight = methods.get(0);
            Class<?> util = getHeight.getDeclaringClass();
            Method maxHeightMethod = null;
            for (Method m : util.getDeclaredMethods()) {
                if (m.getParameterCount() == 0 && m.getReturnType() == int.class && m.getName().equals("i")) {
                    m.setAccessible(true);
                    maxHeightMethod = m;
                    break;
                }
            }
            Method maxMethod = maxHeightMethod;
            hooks.install(getHeight, chain -> {
                Object result = chain.proceed();
                if (!(result instanceof Integer)) return result;
                try {
                    int h = (Integer) result;
                    Context app = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
                    if (app == null) return result;
                    float dp = app.getResources().getDisplayMetrics().density;
                    int extra = Math.round((twoColumns ? HEADER_HEIGHT_2X2_DP + 18 : HEADER_HEIGHT_SINGLE_DP + 18) * dp);
                    int out = h + extra;
                    if (maxMethod != null) {
                        int maxH = (Integer) maxMethod.invoke(null);
                        if (maxH > 0) out = Math.min(out, maxH);
                    }
                    return out;
                } catch (Throwable ignored) {
                    return result;
                }
            });
        } catch (Throwable t) {
            hooks.error("sidebar dock height", t);
        }
    }

    /** Doubles dock_panel_width for two columns of icons + 2x2 tool grid. */
    private void widenPanel() throws Throwable {
        Method offset = android.content.res.Resources.class.getDeclaredMethod("getDimensionPixelOffset", int.class);
        Method size = android.content.res.Resources.class.getDeclaredMethod("getDimensionPixelSize", int.class);
        int[] id = {0};
        XposedFriendly hook = chain -> {
            Object value = chain.proceed();
            if (id[0] == 0) {
                // Looked up in the Security app's own resources. The first caller can be the
                // system's resources, where the name does not exist: that answer is not kept,
                // so the lookup is tried again until the app's resources are ready.
                try {
                    Context app = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
                    if (app != null) {
                        int found = app.getResources().getIdentifier("dock_panel_width", "dimen", app.getPackageName());
                        // The app's own answer is final: -1 means this version has no such size.
                        id[0] = found != 0 ? found : -1;
                    }
                } catch (Throwable ignored) { }
            }
            if (id[0] != 0 && (int) chain.getArg(0) == id[0] && value instanceof Integer) {
                float dp = ((android.content.res.Resources) chain.getThisObject()).getDisplayMetrics().density;
                return (Integer) value * 2 - Math.round(8 * dp);
            }
            return value;
        };
        hooks.install(offset, hook::intercept);
        hooks.install(size, hook::intercept);
    }

    /** Shrinks the All-Apps drawer width when opened beside a 2-column sidebar so it never clips off-screen. */
    private void fitAllAppsDrawer() {
        try {
            Class<?> helper = Class.forName("com.miui.dock.allapps.x", false, loader);
            for (Method m : helper.getDeclaredMethods()) {
                if (!m.getName().equals("c") || m.getParameterCount() != 2) continue;
                hooks.install(m, chain -> {
                    Object res = chain.proceed();
                    if (res == null || !(chain.getArg(0) instanceof Context)) return res;
                    try {
                        Context ctx = (Context) chain.getArg(0);
                        int screenW = ctx.getResources().getDisplayMetrics().widthPixels;
                        float dp = ctx.getResources().getDisplayMetrics().density;
                        int dockId = ctx.getResources().getIdentifier("dock_panel_width", "dimen", "com.miui.securitycenter");
                        int dockW = dockId != 0 ? ctx.getResources().getDimensionPixelOffset(dockId) : Math.round(120 * dp);
                        int maxDrawerW = Math.max(Math.round(180 * dp), screenW - dockW - Math.round(32 * dp));
                        // Result object y(columns, width): clamp its int width field if wider than available space.
                        for (Field f : res.getClass().getDeclaredFields()) {
                            if (f.getType() == int.class) {
                                f.setAccessible(true);
                                int v = f.getInt(res);
                                if (v > maxDrawerW) f.setInt(res, maxDrawerW);
                            }
                        }
                    } catch (Throwable ignored) { }
                    return res;
                });
            }
        } catch (Throwable t) {
            hooks.error("sidebar all-apps width", t);
        }
    }

    private interface XposedFriendly {
        Object intercept(io.github.libxposed.api.XposedInterface.Chain chain) throws Throwable;
    }
}

package io.github.leekin2.xsecurity;

import android.app.AlarmManager;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.PixelFormat;
import android.graphics.Rect;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.provider.CalendarContract;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.widget.LinearLayout;
import android.widget.TextView;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Glass kits on the always-on display: date and the next event, alarm, battery, weather, steps
 * and earbuds. Uses clean Canvas vector glyphs (no emojis) and shares LockKits' multi-provider
 * readers for Mi Fitness steps, HyperOS Weather, and Bluetooth earbuds metadata.
 */
final class AodKits {
    static final int ICON_DATE = 1;
    static final int ICON_ALARM = 2;
    static final int ICON_BATTERY = 3;
    static final int ICON_WEATHER = 4;
    static final int ICON_STEPS = 5;
    static final int ICON_BUDS = 6;

    private static volatile IntentFilter batteryFilter;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "XAod-Kits");
        t.setDaemon(true);
        return t;
    });
    private static volatile Handler mainHandler;
    private static final AtomicInteger GENERATION = new AtomicInteger();
    private static volatile Runnable pendingStepRetry;

    private static IntentFilter batteryFilter() {
        IntentFilter f = batteryFilter;
        if (f == null) { f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED); batteryFilter = f; }
        return f;
    }

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) { h = new Handler(Looper.getMainLooper()); mainHandler = h; }
        return h;
    }

    private AodKits() { }

    static void refresh(Context context, LinearLayout row) {
        refresh(context, row, null);
    }

    static void refresh(Context context, LinearLayout row, Runnable onUpdated) {
        if (context == null || row == null) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        WeakReference<LinearLayout> rowRef = new WeakReference<>(row);
        int gen = GENERATION.incrementAndGet();
        WORKER.execute(() -> {
            if (gen != GENERATION.get() || rowRef.get() == null) return;
            List<Item> items = new ArrayList<>();
            add(items, ICON_DATE, date(app));
            add(items, ICON_ALARM, alarm(app));
            add(items, ICON_BATTERY, battery(app));
            add(items, ICON_WEATHER, weather(app));
            String stepText = steps(app);
            add(items, ICON_STEPS, stepText);
            add(items, ICON_BUDS, buds());
            if (TextUtils.isEmpty(stepText)) {
                Runnable prev = pendingStepRetry;
                if (prev != null) LockKits.removeStepUpdateListener(prev);
                final Runnable[] retryHolder = new Runnable[1];
                retryHolder[0] = () -> {
                    LockKits.removeStepUpdateListener(retryHolder[0]);
                    if (pendingStepRetry == retryHolder[0]) pendingStepRetry = null;
                    LinearLayout target = rowRef.get();
                    if (target != null && target.isAttachedToWindow()) {
                        refresh(app, target, onUpdated);
                    }
                };
                pendingStepRetry = retryHolder[0];
                LockKits.addStepUpdateListener(retryHolder[0]);
            }
            mainHandler().post(() -> {
                LinearLayout target = rowRef.get();
                if (target == null || !target.isAttachedToWindow() || gen != GENERATION.get()) return;
                show(target.getContext(), target, items);
                if (onUpdated != null) onUpdated.run();
            });
        });
    }

    private static void add(List<Item> list, int icon, String text) {
        if (!TextUtils.isEmpty(text)) list.add(new Item(icon, text));
    }

    private static void show(Context context, LinearLayout row, List<Item> items) {
        row.removeAllViews();
        if (items.isEmpty()) {
            row.setVisibility(View.GONE);
            return;
        }
        float dp = context.getResources().getDisplayMetrics().density;
        int iconSize = Math.max(1, Math.round(13 * dp));
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout line = null;
        // Three per line keeps them readable; the rest go on a second line.
        for (int i = 0; i < items.size(); i++) {
            if (i % 3 == 0) {
                line = new LinearLayout(context);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.CENTER);
                column.addView(line);
            }
            Item item = items.get(i);
            TextView kit = new TextView(context);
            kit.setText(item.text);
            kit.setTextColor(0xE6FFFFFF);
            kit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            kit.setGravity(Gravity.CENTER_VERTICAL);
            kit.setSingleLine(true);
            kit.setEllipsize(TextUtils.TruncateAt.END);
            kit.setMaxWidth((int) (150 * dp));
            kit.setPadding((int) (10 * dp), (int) (6 * dp), (int) (12 * dp), (int) (6 * dp));
            GlyphDrawable icon = new GlyphDrawable(item.icon, dp, 0xE6FFFFFF);
            icon.setBounds(0, 0, iconSize, iconSize);
            kit.setCompoundDrawables(icon, null, null, null);
            kit.setCompoundDrawablePadding(Math.round(5 * dp));
            GradientDrawable glass = new GradientDrawable();
            glass.setColor(0x1FFFFFFF);
            glass.setStroke((int) Math.max(1, dp), 0x26FFFFFF);
            glass.setCornerRadius(16 * dp);
            kit.setBackground(glass);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(
                    LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
            lp.setMargins((int) (4 * dp), (int) (3 * dp), (int) (4 * dp), (int) (3 * dp));
            line.addView(kit, lp);
        }
        row.addView(column);
        row.setVisibility(View.VISIBLE);
    }

    /** "Wed 25 · Meeting 14:00" for an event in the next 12 hours. */
    private static String date(Context context) {
        String day = DateFormat.format("EEE d", Calendar.getInstance()).toString();
        try {
            long now = System.currentTimeMillis();
            Uri.Builder uri = CalendarContract.Instances.CONTENT_URI.buildUpon();
            ContentUris.appendId(uri, now);
            ContentUris.appendId(uri, now + 12 * 3_600_000L);
            try (Cursor c = context.getContentResolver().query(uri.build(),
                    new String[] {CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN},
                    CalendarContract.Instances.ALL_DAY + "=0 AND " + CalendarContract.Instances.BEGIN + ">=?",
                    new String[] {String.valueOf(now)}, CalendarContract.Instances.BEGIN + " ASC")) {
                if (c != null && c.moveToFirst() && !TextUtils.isEmpty(c.getString(0))) {
                    return day + " · " + c.getString(0) + " " + DateFormat.getTimeFormat(context).format(c.getLong(1));
                }
            }
        } catch (Throwable ignored) { }
        return day;
    }

    private static String alarm(Context context) {
        try {
            AlarmManager am = context.getSystemService(AlarmManager.class);
            if (am == null) return null;
            AlarmManager.AlarmClockInfo next = am.getNextAlarmClock();
            if (next == null) return null;
            long delta = next.getTriggerTime() - System.currentTimeMillis();
            if (delta < 0 || delta > 24 * 3_600_000L) return null;
            return DateFormat.getTimeFormat(context).format(next.getTriggerTime());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String battery(Context context) {
        try {
            Intent b = context.registerReceiver(null, batteryFilter());
            if (b == null || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return null;
            int rawLevel = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            if (rawLevel < 0) return null;
            int level = Math.max(0, Math.min(100, rawLevel * 100 / Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100))));
            return LockKits.percent(level);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Multi-provider Xiaomi Weather reader shared with LockKits. */
    private static String weather(Context context) {
        LockKits.Weather w = LockKits.Weather.read(context);
        if (w == null || TextUtils.isEmpty(w.temp)) return null;
        return TextUtils.isEmpty(w.description) ? w.temp : w.temp + " " + w.description;
    }

    /** Mi Fitness steps with HyperOS system StepProvider fallback. */
    private static String steps(Context context) {
        String value = LockKits.steps(context);
        return TextUtils.isEmpty(value) ? null : value;
    }

    /** Battery of connected earbuds (Fast Pair metadata + HFP level). */
    private static String buds() {
        int level = LockKits.readBudsBattery();
        return level >= 0 ? LockKits.percent(level) : null;
    }

    private static final class Item {
        final int icon;
        final String text;

        Item(int icon, String text) {
            this.icon = icon;
            this.text = text;
        }
    }

    /** Clean line-vector drawable glyphs for AOD kit chips (zero emoji characters). */
    private static final class GlyphDrawable extends Drawable {
        private final int icon;
        private final Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF();
        private final Path path = new Path();

        GlyphDrawable(int icon, float dp, int color) {
            this.icon = icon;
            stroke.setColor(color);
            stroke.setStyle(Paint.Style.STROKE);
            stroke.setStrokeWidth(Math.max(1f, 1.25f * dp));
            stroke.setStrokeCap(Paint.Cap.ROUND);
            stroke.setStrokeJoin(Paint.Join.ROUND);
            fill.setColor(color);
            fill.setStyle(Paint.Style.FILL);
        }

        @Override
        public void draw(Canvas canvas) {
            Rect b = getBounds();
            if (b.isEmpty()) return;
            float cx = b.exactCenterX();
            float cy = b.exactCenterY();
            float r = Math.min(b.width(), b.height()) * 0.42f;
            switch (icon) {
                case ICON_DATE:
                    rect.set(cx - r * 0.9f, cy - r * 0.7f, cx + r * 0.9f, cy + r * 0.9f);
                    canvas.drawRoundRect(rect, r * 0.25f, r * 0.25f, stroke);
                    canvas.drawLine(cx - r * 0.9f, cy - r * 0.2f, cx + r * 0.9f, cy - r * 0.2f, stroke);
                    canvas.drawLine(cx - r * 0.4f, cy - r, cx - r * 0.4f, cy - r * 0.5f, stroke);
                    canvas.drawLine(cx + r * 0.4f, cy - r, cx + r * 0.4f, cy - r * 0.5f, stroke);
                    break;
                case ICON_ALARM:
                    canvas.drawCircle(cx, cy + r * 0.05f, r * 0.85f, stroke);
                    canvas.drawLine(cx, cy + r * 0.05f, cx, cy - r * 0.45f, stroke);
                    canvas.drawLine(cx, cy + r * 0.05f, cx + r * 0.4f, cy + r * 0.05f, stroke);
                    canvas.drawLine(cx - r * 0.85f, cy - r * 0.85f, cx - r * 0.35f, cy - r * 1.1f, stroke);
                    canvas.drawLine(cx + r * 0.85f, cy - r * 0.85f, cx + r * 0.35f, cy - r * 1.1f, stroke);
                    break;
                case ICON_BATTERY:
                    rect.set(cx - r * 0.55f, cy - r * 0.85f, cx + r * 0.55f, cy + r * 0.95f);
                    canvas.drawRoundRect(rect, r * 0.22f, r * 0.22f, stroke);
                    canvas.drawLine(cx - r * 0.22f, cy - r * 1.05f, cx + r * 0.22f, cy - r * 1.05f, stroke);
                    canvas.drawRect(cx - r * 0.3f, cy - r * 0.2f, cx + r * 0.3f, cy + r * 0.65f, fill);
                    break;
                case ICON_WEATHER:
                    canvas.drawCircle(cx - r * 0.25f, cy - r * 0.25f, r * 0.45f, stroke);
                    rect.set(cx - r * 0.45f, cy - r * 0.05f, cx + r * 0.95f, cy + r * 0.9f);
                    canvas.drawArc(rect, 180, 180, false, stroke);
                    canvas.drawLine(cx - r * 0.45f, cy + r * 0.9f, cx + r * 0.95f, cy + r * 0.9f, stroke);
                    break;
                case ICON_STEPS:
                    path.rewind();
                    path.moveTo(cx - r * 0.9f, cy + r * 0.65f);
                    path.lineTo(cx - r * 0.9f, cy - r * 0.55f);
                    path.lineTo(cx - r * 0.15f, cy - r * 0.55f);
                    path.quadTo(cx + r * 0.05f, cy + r * 0.15f, cx + r * 0.95f, cy + r * 0.3f);
                    path.lineTo(cx + r * 0.95f, cy + r * 0.65f);
                    path.close();
                    canvas.drawPath(path, stroke);
                    break;
                case ICON_BUDS:
                    canvas.drawCircle(cx - r * 0.48f, cy - r * 0.3f, r * 0.38f, stroke);
                    canvas.drawLine(cx - r * 0.48f, cy + r * 0.08f, cx - r * 0.48f, cy + r * 0.85f, stroke);
                    canvas.drawCircle(cx + r * 0.48f, cy - r * 0.3f, r * 0.38f, stroke);
                    canvas.drawLine(cx + r * 0.48f, cy + r * 0.08f, cx + r * 0.48f, cy + r * 0.85f, stroke);
                    break;
                default:
                    break;
            }
        }

        @Override public void setAlpha(int alpha) { stroke.setAlpha(alpha); fill.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter colorFilter) { stroke.setColorFilter(colorFilter); fill.setColorFilter(colorFilter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}

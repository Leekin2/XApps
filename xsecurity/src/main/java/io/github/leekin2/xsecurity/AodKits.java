package io.github.leekin2.xsecurity;

import android.app.AlarmManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.database.Cursor;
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
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.List;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicInteger;

/**
 * Glass kits on the always-on display, as in kashi's HyperOS AOD mod: date and the next event,
 * alarm, battery, weather, steps and earbuds. A kit without data stays hidden. Data is read off
 * the main thread once per clock update. Written anew.
 */
final class AodKits {
    private static final IntentFilter BATTERY_FILTER = new IntentFilter(Intent.ACTION_BATTERY_CHANGED);
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "XAod-Kits");
        t.setDaemon(true);
        return t;
    });
    private static final Handler MAIN = new Handler(Looper.getMainLooper());
    private static final AtomicInteger GENERATION = new AtomicInteger();

    private static volatile Method btIsConnected;
    private static volatile Method btGetBatteryLevel;
    private static volatile boolean btReflectionFailed;

    private AodKits() { }

    static void refresh(Context context, LinearLayout row) {
        if (context == null || row == null) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        WeakReference<LinearLayout> rowRef = new WeakReference<>(row);
        int gen = GENERATION.incrementAndGet();
        WORKER.execute(() -> {
            if (gen != GENERATION.get() || rowRef.get() == null) return;
            List<String> texts = new ArrayList<>();
            add(texts, date(app));
            add(texts, alarm(app));
            add(texts, battery(app));
            add(texts, weather(app));
            add(texts, steps(app));
            add(texts, buds());
            MAIN.post(() -> {
                LinearLayout target = rowRef.get();
                if (target == null || !target.isAttachedToWindow() || gen != GENERATION.get()) return;
                show(target.getContext(), target, texts);
            });
        });
    }

    private static void add(List<String> list, String text) {
        if (!TextUtils.isEmpty(text)) list.add(text);
    }

    private static void show(Context context, LinearLayout row, List<String> texts) {
        row.removeAllViews();
        if (texts.isEmpty()) {
            row.setVisibility(View.GONE);
            return;
        }
        float dp = context.getResources().getDisplayMetrics().density;
        LinearLayout column = new LinearLayout(context);
        column.setOrientation(LinearLayout.VERTICAL);
        LinearLayout line = null;
        // Three per line keeps them readable; the rest go on a second line.
        for (int i = 0; i < texts.size(); i++) {
            if (i % 3 == 0) {
                line = new LinearLayout(context);
                line.setOrientation(LinearLayout.HORIZONTAL);
                line.setGravity(Gravity.CENTER);
                column.addView(line);
            }
            TextView kit = new TextView(context);
            kit.setText(texts.get(i));
            kit.setTextColor(0xE6FFFFFF);
            kit.setTextSize(TypedValue.COMPLEX_UNIT_SP, 12);
            kit.setSingleLine(true);
            kit.setEllipsize(TextUtils.TruncateAt.END);
            kit.setMaxWidth((int) (150 * dp));
            kit.setPadding((int) (12 * dp), (int) (6 * dp), (int) (12 * dp), (int) (6 * dp));
            GradientDrawable glass = new GradientDrawable();
            glass.setColor(0x1FFFFFFF);
            glass.setStroke((int) Math.max(1, dp), 0x26FFFFFF);
            glass.setCornerRadius(16 * dp);
            kit.setBackground(glass);
            LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(LinearLayout.LayoutParams.WRAP_CONTENT, LinearLayout.LayoutParams.WRAP_CONTENT);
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
                    return "📅 " + day + " · " + c.getString(0) + " " + DateFormat.getTimeFormat(context).format(c.getLong(1));
                }
            }
        } catch (Throwable ignored) { }
        return "📅 " + day;
    }

    private static String alarm(Context context) {
        try {
            AlarmManager am = context.getSystemService(AlarmManager.class);
            if (am == null) return null;
            AlarmManager.AlarmClockInfo next = am.getNextAlarmClock();
            if (next == null) return null;
            long delta = next.getTriggerTime() - System.currentTimeMillis();
            if (delta < 0 || delta > 24 * 3_600_000L) return null;
            return "⏰ " + DateFormat.getTimeFormat(context).format(next.getTriggerTime());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String battery(Context context) {
        try {
            Intent b = context.registerReceiver(null, BATTERY_FILTER);
            if (b == null || b.getIntExtra(BatteryManager.EXTRA_PLUGGED, 0) != 0) return null; // the charging line shows it
            int rawLevel = b.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
            if (rawLevel < 0) return null;
            int level = Math.max(0, Math.min(100, rawLevel * 100 / Math.max(1, b.getIntExtra(BatteryManager.EXTRA_SCALE, 100))));
            return "🔋 " + LockKits.percent(level);
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Xiaomi Weather's own provider, which the AOD already reads for sunrise. */
    private static String weather(Context context) {
        try (Cursor c = context.getContentResolver().query(Uri.parse("content://weather/weather"), null, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            String temp = column(c, "temperature");
            String desc = column(c, "description");
            if (TextUtils.isEmpty(temp)) return null;
            // Xiaomi Weather writes "8℃" with the single ℃ sign; shown as "8°" like the lock screen.
            temp = temp.replace("℃", "°").replace("℉", "°F").trim();
            if (!temp.contains("°")) temp = temp + "°";
            return "🌤 " + temp + (TextUtils.isEmpty(desc) ? "" : " " + desc);
        } catch (Throwable t) {
            return null;
        }
    }

    private static String column(Cursor c, String name) {
        int i = c.getColumnIndex(name);
        return i < 0 ? null : c.getString(i);
    }

    /** Mi Fitness steps, the provider the AOD's own step style uses. */
    private static String steps(Context context) {
        try (Cursor c = context.getContentResolver().query(Uri.parse("content://com.mi.health.provider.main/widget/steps/simple"),
                new String[] {"content"}, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            String value = c.getString(0);
            return TextUtils.isEmpty(value) ? null : "👣 " + value;
        } catch (Throwable t) {
            return null;
        }
    }

    /** Battery of connected earbuds (Android reports it for most Bluetooth headsets). */
    private static String buds() {
        if (btReflectionFailed) return null;
        try {
            BluetoothAdapter adapter = BluetoothAdapter.getDefaultAdapter();
            if (adapter == null || !adapter.isEnabled()) return null;
            Method connected = btIsConnected;
            Method level = btGetBatteryLevel;
            if (connected == null || level == null) {
                connected = BluetoothDevice.class.getMethod("isConnected");
                level = BluetoothDevice.class.getMethod("getBatteryLevel");
                connected.setAccessible(true);
                level.setAccessible(true);
                btIsConnected = connected;
                btGetBatteryLevel = level;
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded == null) return null;
            for (BluetoothDevice d : bonded) {
                if (d == null || !Boolean.TRUE.equals(connected.invoke(d))) continue;
                Object batObj = level.invoke(d);
                if (batObj instanceof Integer && (Integer) batObj >= 0) {
                    return "🎧 " + LockKits.percent((Integer) batObj);
                }
            }
        } catch (NoSuchMethodException e) {
            btReflectionFailed = true;
        } catch (Throwable ignored) { }
        return null;
    }
}

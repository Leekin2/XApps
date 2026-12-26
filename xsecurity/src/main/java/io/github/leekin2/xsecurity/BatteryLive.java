package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.app.AlertDialog;
import android.content.Context;
import android.content.ContextWrapper;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.res.Configuration;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.os.BatteryManager;
import android.os.Handler;
import android.os.Looper;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.ScrollView;
import android.widget.TextView;
import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Method;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.List;
import java.util.Locale;

/**
 * Enhanced Battery Protection page ({@code ChargeProtectFragment}):
 * - Live current, voltage, power, temperature and time to full (updated every second)
 * - Design capacity (mAh), actual capacity (mAh) and battery health percentage
 * - Daily health history log with a visual circular Battery Health Gauge and History Line Chart
 */
final class BatteryLive {
    private static final String PAGE = "com.miui.powercenter.nightcharge.ChargeProtectFragment";
    private static final String HISTORY = "xsecurity_battery_history";
    private final Hooks hooks;
    private final ClassLoader loader;

    BatteryLive(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() throws Throwable {
        Class<?> fragment = Class.forName(PAGE, false, loader);
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> group = Class.forName("androidx.preference.PreferenceGroup", false, loader);
        Class<?> category = Class.forName("miuix.preference.PreferenceCategory", false, loader);
        Class<?> text = Class.forName("miuix.preference.TextPreference", false, loader);
        Constructor<?> newCategory = category.getConstructor(Context.class, android.util.AttributeSet.class);
        Constructor<?> newText = text.getConstructor(Context.class);
        Method setTitle = preference.getMethod("setTitle", CharSequence.class);
        Method setKey = preference.getMethod("setKey", String.class);
        Method setPersistent = preference.getMethod("setPersistent", boolean.class);
        Method setText = text.getMethod("setText", String.class);
        Method add = group.getMethod("addPreference", preference);
        Method findPreference = fragment.getMethod("findPreference", CharSequence.class);
        Method screen = fragment.getMethod("getPreferenceScreen");
        Method contextOf = fragment.getMethod("getContext");
        Method added = fragment.getMethod("isAdded");
        Method resumed = fragment.getMethod("isResumed");
        Method setOnClick = null;
        for (Method m : preference.getMethods()) {
            if (m.getName().equals("setOnPreferenceClickListener") && m.getParameterCount() == 1) setOnClick = m;
        }
        final Method onClick = setOnClick;
        final Handler main = new Handler(Looper.getMainLooper());

        java.util.Map<Object, Runnable> resumeTick = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
        java.util.Map<Object, Runnable> pauseTick = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
        try {
            hooks.install(fragment.getMethod("onResume"), chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                if (!fragment.isInstance(self)) return result;
                Runnable r = resumeTick.get(self);
                if (r != null) r.run();
                return result;
            });
        } catch (Throwable ignored) { }
        try {
            hooks.install(fragment.getMethod("onPause"), chain -> {
                Object self = chain.getThisObject();
                if (fragment.isInstance(self)) {
                    Runnable r = pauseTick.get(self);
                    if (r != null) r.run();
                }
                return chain.proceed();
            });
        } catch (Throwable ignored) { }

        hooks.install(fragment.getMethod("onCreatePreferences", android.os.Bundle.class, String.class), chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (!fragment.isInstance(self)) return result;
            try {
                Context ctx = (Context) contextOf.invoke(self);
                Object root = screen.invoke(self);
                if (ctx == null || root == null || findPreference.invoke(self, "xsecurity_battery_live") != null) return result;
                String[] w = words();
                recordToday(ctx);

                Object section = newCategory.newInstance(ctx, null);
                setKey.invoke(section, "xsecurity_battery_live");
                setTitle.invoke(section, w[0]);
                add.invoke(root, section);

                // 5 live rows: Current, Voltage, Power, Temperature, Time to full
                Object[] rows = new Object[5];
                int[] titleIdx = {1, 2, 3, 10, 4};
                for (int i = 0; i < rows.length; i++) {
                    rows[i] = newText.newInstance(ctx);
                    setKey.invoke(rows[i], "xsecurity_battery_live_" + i);
                    setPersistent.invoke(rows[i], false);
                    setTitle.invoke(rows[i], w[titleIdx[i]]);
                    add.invoke(section, rows[i]);
                }

                // Capacity rows (Actual / Design mAh)
                long fullCap = normalizeMah(readBatterySysfs("charge_full"));
                long designCap = normalizeMah(readBatterySysfs("charge_full_design"));
                if (designCap > 0) {
                    Object designRow = newText.newInstance(ctx);
                    setKey.invoke(designRow, "xsecurity_battery_design");
                    setPersistent.invoke(designRow, false);
                    setTitle.invoke(designRow, w[8]);
                    setText.invoke(designRow, designCap + " mAh");
                    add.invoke(section, designRow);
                }
                if (fullCap > 0) {
                    Object actualRow = newText.newInstance(ctx);
                    setKey.invoke(actualRow, "xsecurity_battery_actual");
                    setPersistent.invoke(actualRow, false);
                    setTitle.invoke(actualRow, w[9]);
                    String pct = designCap > 0 ? " (" + Math.min(100, Math.round(fullCap * 100.0 / designCap)) + "%)" : "";
                    setText.invoke(actualRow, fullCap + " mAh" + pct);
                    add.invoke(section, actualRow);
                }

                // Health gauge + history dialog row
                Object history = newText.newInstance(ctx);
                setKey.invoke(history, "xsecurity_battery_history");
                setPersistent.invoke(history, false);
                setTitle.invoke(history, w[7]);
                int pctNow = (fullCap > 0 && designCap > 0) ? (int) Math.min(100, Math.round(fullCap * 100.0 / designCap)) : -1;
                int cnt = entries(ctx).size();
                setText.invoke(history, pctNow > 0 ? (pctNow + "% · " + cnt) : String.valueOf(cnt));
                if (onClick != null && onClick.getParameterTypes()[0].isInterface()) {
                    java.lang.ref.WeakReference<Context> clickCtxRef = new java.lang.ref.WeakReference<>(ctx);
                    Object listener = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[] {onClick.getParameterTypes()[0]}, (proxy, m, args) -> {
                        switch (m.getName()) {
                            case "hashCode": return System.identityHashCode(proxy);
                            case "equals": return args != null && args.length == 1 && proxy == args[0];
                            case "toString": return "xsecurity_battery_history";
                            default:
                                Context c = clickCtxRef.get();
                                if (c != null) showHistory(c);
                                return true;
                        }
                    });
                    onClick.invoke(history, listener);
                }
                add.invoke(section, history);

                java.lang.ref.WeakReference<Object> selfRef = new java.lang.ref.WeakReference<>(self);
                java.lang.ref.WeakReference<Context> ctxRef = new java.lang.ref.WeakReference<>(ctx);
                @SuppressWarnings("unchecked")
                java.lang.ref.WeakReference<Object>[] rowRefs = new java.lang.ref.WeakReference[rows.length];
                for (int i = 0; i < rows.length; i++) rowRefs[i] = new java.lang.ref.WeakReference<>(rows[i]);
                Runnable tick = new Runnable() {
                    @Override public void run() {
                        try {
                            Object f = selfRef.get();
                            Context c = ctxRef.get();
                            if (f == null || c == null) return;
                            if (!(Boolean) added.invoke(f) || !(Boolean) resumed.invoke(f)) return;
                            String[] values = live(c, w);
                            for (int i = 0; i < rowRefs.length; i++) {
                                Object rowObj = rowRefs[i].get();
                                if (rowObj != null) setText.invoke(rowObj, values[i]);
                            }
                            main.postDelayed(this, 1000);
                        } catch (Throwable t) {
                            hooks.error("battery live values", t);
                        }
                    }
                };
                Runnable prevStop = pauseTick.put(self, () -> main.removeCallbacks(tick));
                if (prevStop != null) prevStop.run();
                resumeTick.put(self, () -> {
                    main.removeCallbacks(tick);
                    main.post(tick);
                });
                main.post(tick);
            } catch (Throwable failure) {
                hooks.error("battery live setup", failure);
            }
            return result;
        });
    }

    /** 0:Section, 1:Current, 2:Voltage, 3:Power, 4:Time to full, 5:charging, 6:discharging, 7:Health & history, 8:Design cap, 9:Actual cap, 10:Temp, 11:Cycles. */
    static String[] words() {
        switch (Locale.getDefault().getLanguage()) {
            case "tr": return new String[] {"Canlı pil bilgisi", "Akım", "Voltaj", "Güç", "Dolmasına kalan", "şarj oluyor", "boşalıyor", "Sağlık göstergesi ve geçmiş", "Tasarım kapasitesi", "Gerçek kapasite", "Sıcaklık", "Döngü"};
            case "ru": return new String[] {"Батарея сейчас", "Ток", "Напряжение", "Мощность", "До полной зарядки", "заряжается", "разряжается", "Здоровье и история", "Проектная ёмкость", "Текущая ёмкость", "Температура", "Циклы"};
            case "es": return new String[] {"Batería en vivo", "Corriente", "Voltaje", "Potencia", "Tiempo hasta carga completa", "cargando", "descargando", "Salud e historial", "Capacidad de diseño", "Capacidad real", "Temperatura", "Ciclos"};
            case "zh": return new String[] {"实时电池信息", "电流", "电压", "功率", "充满还需", "充电中", "放电中", "健康仪表与历史", "设计容量", "实际容量", "温度", "循环次数"};
            default: return new String[] {"Battery now", "Current", "Voltage", "Power", "Time to full", "charging", "discharging", "Health gauge & history", "Design capacity", "Actual capacity", "Temperature", "Cycles"};
        }
    }

    private static String[] live(Context ctx, String[] w) {
        BatteryManager battery = ctx.getSystemService(BatteryManager.class);
        Intent sticky = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
        long microAmps = readMicroAmps(battery);
        double milliAmps = normalizeMicroAmpsToMilliAmps(microAmps);
        int rawVolts = sticky == null ? 0 : sticky.getIntExtra(BatteryManager.EXTRA_VOLTAGE, 0);
        double milliVolts = normalizeMilliVolts(rawVolts);
        int tempTenths = sticky == null ? Integer.MIN_VALUE
                : sticky.getIntExtra(BatteryManager.EXTRA_TEMPERATURE, Integer.MIN_VALUE);
        int status = sticky == null ? 0 : sticky.getIntExtra(BatteryManager.EXTRA_STATUS, 0);
        boolean charging = status == BatteryManager.BATTERY_STATUS_CHARGING || status == BatteryManager.BATTERY_STATUS_FULL;
        String current;
        String power;
        if (!Double.isNaN(milliAmps)) {
            current = String.format(Locale.getDefault(), "%.0f mA (%s)", Math.abs(milliAmps), charging ? w[5] : w[6]);
            if (milliVolts > 0) {
                double watts = Math.abs(milliAmps) * milliVolts / 1_000_000.0;
                power = String.format(Locale.getDefault(), "%.2f W", watts);
            } else {
                power = "-";
            }
        } else {
            current = "-";
            power = "-";
        }
        String voltage = milliVolts > 0 ? String.format(Locale.getDefault(), "%.3f V", milliVolts / 1000.0) : "-";
        String temp = tempTenths != Integer.MIN_VALUE ? String.format(Locale.getDefault(), "%.1f °C", tempTenths / 10.0) : "-";
        String full = "-";
        if (charging && battery != null) {
            try {
                long left = battery.computeChargeTimeRemaining();
                full = formatRemainingMs(left);
            } catch (Throwable ignored) { }
        }
        return new String[] {current, voltage, power, temp, full};
    }

    /** Reads current in microamps using HyperOS-safe int->long->average fallback chain. */
    private static long readMicroAmps(BatteryManager battery) {
        if (battery == null) return Long.MIN_VALUE;
        try {
            int nowInt = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            if (nowInt != Integer.MIN_VALUE) return nowInt;
        } catch (Throwable ignored) { }
        try {
            long nowLong = battery.getLongProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_NOW);
            if (nowLong != Long.MIN_VALUE && nowLong != Integer.MIN_VALUE) return nowLong;
        } catch (Throwable ignored) { }
        try {
            int avgInt = battery.getIntProperty(BatteryManager.BATTERY_PROPERTY_CURRENT_AVERAGE);
            if (avgInt != Integer.MIN_VALUE) return avgInt;
        } catch (Throwable ignored) { }
        return Long.MIN_VALUE;
    }

    /** Converts Android Health HAL microamps to milliamps; returns NaN for invalid sentinel values. */
    static double normalizeMicroAmpsToMilliAmps(long microAmps) {
        if (microAmps == Long.MIN_VALUE || microAmps == Integer.MIN_VALUE) return Double.NaN;
        return microAmps / 1000.0;
    }

    /** Normalizes battery voltage to millivolts (handles kernels reporting microvolts > 100,000). */
    static double normalizeMilliVolts(int raw) {
        if (raw <= 0) return -1.0;
        return raw > 100_000 ? raw / 1000.0 : raw;
    }

    static String formatRemainingMs(long leftMs) {
        if (leftMs <= 0) return "-";
        long minutes = Math.max(1L, (leftMs + 59_999L) / 60_000L);
        return minutes >= 60 ? (minutes / 60) + ":" + String.format(Locale.ROOT, "%02d", minutes % 60) : minutes + "'";
    }

    private static long readLongFromPath(String path) {
        try (BufferedReader reader = new BufferedReader(new FileReader(path))) {
            String line = reader.readLine();
            return line == null ? -1 : Long.parseLong(line.trim());
        } catch (Throwable unavailable) {
            return -1;
        }
    }

    private static long readBatterySysfs(String name) {
        long val = readLongFromPath("/sys/class/power_supply/battery/" + name);
        if (val < 0) val = readLongFromPath("/sys/class/power_supply/bms/" + name);
        return val;
    }

    private static long readCycleCount(Context ctx) {
        long cycles = readBatterySysfs("cycle_count");
        if (cycles >= 0) return cycles;
        if (ctx != null) {
            try {
                Intent sticky = ctx.registerReceiver(null, new IntentFilter(Intent.ACTION_BATTERY_CHANGED));
                if (sticky != null) {
                    int extra = sticky.getIntExtra(BatteryManager.EXTRA_CYCLE_COUNT, -1);
                    if (extra >= 0) return extra;
                }
            } catch (Throwable ignored) { }
        }
        return -1;
    }

    static long normalizeMah(long raw) {
        if (raw <= 0) return -1;
        return raw > 100_000 ? raw / 1000L : raw;
    }

    /**
     * Security's main process only lives while its window is open, so the once-a-day entry is written from
     * {@code .remote}. The delay counts awake time only: it never wakes a sleeping phone.
     */
    static void recordDaily(Hooks hooks) {
        DailyDataLimit.whenAppReady(hooks, app -> {
            Handler handler = new Handler(Looper.getMainLooper());
            handler.postDelayed(new Runnable() {
                @Override public void run() {
                    new Thread(() -> {
                        try {
                            recordToday(app);
                        } catch (Throwable ignored) { } // storage is still locked; the next hour tries again
                    }, "xsecurity-battery").start();
                    handler.postDelayed(this, 3_600_000L);
                }
            }, 60_000L);
        });
    }

    /** The page and .remote both use this file; the flag rereads it when the other process has written. */
    @SuppressWarnings("deprecation")
    private static SharedPreferences history(Context ctx) {
        return ctx.getSharedPreferences(HISTORY, Context.MODE_MULTI_PROCESS);
    }

    /** One entry per day: "day|capacity mAh|design mAh|cycles". */
    private static void recordToday(Context ctx) {
        long day = System.currentTimeMillis() / 86_400_000L;
        SharedPreferences prefs = history(ctx);
        if (prefs.getLong("last_day", -1) == day) return;
        long full = normalizeMah(readBatterySysfs("charge_full"));
        if (full <= 0) return;
        String entry = day + "|" + full + "|" + normalizeMah(readBatterySysfs("charge_full_design")) + "|" + readCycleCount(ctx);
        String all = prefs.getString("entries", "");
        String[] lines = all.isEmpty() ? new String[0] : all.split("\n");
        StringBuilder kept = new StringBuilder();
        for (int i = Math.max(0, lines.length - 364); i < lines.length; i++) kept.append(lines[i]).append('\n');
        kept.append(entry);
        prefs.edit().putLong("last_day", day).putString("entries", kept.toString()).apply();
    }

    private static List<long[]> entries(Context ctx) {
        String all = history(ctx).getString("entries", "");
        return parseHistoryEntries(all);
    }

    static List<long[]> parseHistoryEntries(String all) {
        List<long[]> out = new ArrayList<>();
        if (all == null || all.isEmpty()) return out;
        for (String line : all.split("\n")) {
            String[] parts = line.split("\\|");
            if (parts.length != 4) continue;
            try {
                long day = Long.parseLong(parts[0].trim());
                long cap = Long.parseLong(parts[1].trim());
                long design = Long.parseLong(parts[2].trim());
                long cycles = Long.parseLong(parts[3].trim());
                if (day <= 0 || cap <= 0) continue;
                out.add(new long[] {day, cap, design, cycles});
            } catch (NumberFormatException ignored) { }
        }
        return out;
    }

    private static Activity findActivity(Context ctx) {
        while (ctx instanceof ContextWrapper) {
            if (ctx instanceof Activity a) return a;
            ctx = ((ContextWrapper) ctx).getBaseContext();
        }
        return null;
    }

    private static void showHistory(Context ctx) {
        Activity act = findActivity(ctx);
        if (act == null || act.isFinishing() || act.isDestroyed()) return;
        List<long[]> list = entries(ctx);
        String[] w = words();
        float dp = ctx.getResources().getDisplayMetrics().density;
        boolean dark = (ctx.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        int ink = dark ? 0xFFF0F2F5 : 0xFF1A1D24;
        int sub = dark ? 0xFFAAB2C0 : 0xFF5A6270;

        long curFull = normalizeMah(readBatterySysfs("charge_full"));
        long curDesign = normalizeMah(readBatterySysfs("charge_full_design"));
        long cycles = readCycleCount(act);
        int pct = (curFull > 0 && curDesign > 0) ? (int) Math.min(100, Math.round(curFull * 100.0 / curDesign)) : -1;

        ScrollView scroll = new ScrollView(act);
        LinearLayout body = new LinearLayout(act);
        body.setOrientation(LinearLayout.VERTICAL);
        body.setGravity(Gravity.CENTER_HORIZONTAL);
        int pad = Math.round(18 * dp);
        body.setPadding(pad, Math.round(12 * dp), pad, pad);

        // 1. Visual circular Battery Health Gauge
        if (pct > 0) {
            HealthGaugeView gauge = new HealthGaugeView(act, pct, curFull, curDesign, cycles, w[11], ink, sub);
            body.addView(gauge, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(168 * dp)));
        }

        // 2. Visual Health History Line Chart (when >= 2 data points exist)
        if (list.size() >= 2) {
            HistoryChartView chart = new HistoryChartView(act, list, dark);
            LinearLayout.LayoutParams clp = new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, Math.round(148 * dp));
            clp.topMargin = Math.round(12 * dp);
            body.addView(chart, clp);
        }

        // 3. Chronological list of recorded days
        DateFormat date = DateFormat.getDateInstance(DateFormat.MEDIUM);
        int shown = 0;
        for (int i = list.size() - 1; i >= 0 && shown < 30; i--, shown++) {
            long[] e = list.get(i);
            String health = e[2] > 0 ? " · " + Math.min(100, Math.round(e[1] * 100.0 / e[2])) + "%" : "";
            String cyc = e[3] >= 0 ? " · " + w[11] + ": " + e[3] : "";
            TextView row = new TextView(act);
            // Offset by 12h UTC so UTC-X timezones format the recorded epoch day without shifting back 1 day.
            row.setText(date.format(new Date(e[0] * 86_400_000L + 43_200_000L)) + "  —  " + e[1] + " mAh" + health + cyc);
            row.setTextColor(ink);
            row.setTextSize(TypedValue.COMPLEX_UNIT_SP, 13);
            row.setPadding(0, Math.round(6 * dp), 0, Math.round(6 * dp));
            body.addView(row, new LinearLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.WRAP_CONTENT));
        }

        scroll.addView(body);
        try {
            if (act.isFinishing() || act.isDestroyed()) return;
            new AlertDialog.Builder(act)
                    .setTitle(w[7])
                    .setView(scroll)
                    .setPositiveButton(android.R.string.ok, null)
                    .show();
        } catch (Throwable ignored) { }
    }

    /** Circular arc gauge displaying battery health %, actual/design mAh, and cycle count. */
    private static final class HealthGaugeView extends View {
        private final int pct;
        private final String line1;
        private final String line2;
        private final Paint track = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint arc = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textBig = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint textSub = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF oval = new RectF();

        HealthGaugeView(Context ctx, int pct, long actual, long design, long cycles, String cycleWord, int ink, int sub) {
            super(ctx);
            this.pct = pct;
            this.line1 = actual + " / " + design + " mAh";
            this.line2 = cycles >= 0 ? (cycleWord + ": " + cycles) : "";
            float dp = ctx.getResources().getDisplayMetrics().density;
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(12 * dp);
            track.setStrokeCap(Paint.Cap.ROUND);
            track.setColor((sub & 0x00FFFFFF) | 0x2A000000);
            arc.setStyle(Paint.Style.STROKE);
            arc.setStrokeWidth(12 * dp);
            arc.setStrokeCap(Paint.Cap.ROUND);
            arc.setColor(pct >= 85 ? 0xFF2EB872 : (pct >= 70 ? 0xFFF2A11B : 0xFFE5484D));
            textBig.setColor(ink);
            textBig.setTextSize(28 * dp);
            textBig.setTextAlign(Paint.Align.CENTER);
            textBig.setFakeBoldText(true);
            textSub.setColor(sub);
            textSub.setTextSize(12.5f * dp);
            textSub.setTextAlign(Paint.Align.CENTER);
        }

        @Override protected void onDraw(Canvas c) {
            float w = getWidth(), h = getHeight();
            float r = Math.min(w, h) * 0.36f;
            float cx = w * 0.5f, cy = h * 0.46f;
            oval.set(cx - r, cy - r, cx + r, cy + r);
            c.drawArc(oval, 135f, 270f, false, track);
            c.drawArc(oval, 135f, 270f * Math.max(0, Math.min(100, pct)) / 100f, false, arc);
            c.drawText(pct + "%", cx, cy + textBig.getTextSize() * 0.32f, textBig);
            c.drawText(line1, cx, cy + r * 0.85f, textSub);
            if (!line2.isEmpty()) c.drawText(line2, cx, cy + r * 0.85f + textSub.getTextSize() * 1.35f, textSub);
        }
    }

    /** Smooth line chart of daily battery capacity (mAh) over time. */
    private static final class HistoryChartView extends View {
        private final List<long[]> data;
        private final Paint grid = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint line = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint dot = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint label = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Path linePath = new Path();
        private final Path fillPath = new Path();

        HistoryChartView(Context ctx, List<long[]> data, boolean dark) {
            super(ctx);
            this.data = data;
            float dp = ctx.getResources().getDisplayMetrics().density;
            grid.setColor(dark ? 0x22FFFFFF : 0x1A000000);
            grid.setStrokeWidth(1 * dp);
            line.setStyle(Paint.Style.STROKE);
            line.setStrokeWidth(2.4f * dp);
            line.setColor(0xFF2EB872);
            line.setStrokeCap(Paint.Cap.ROUND);
            line.setStrokeJoin(Paint.Join.ROUND);
            fill.setStyle(Paint.Style.FILL);
            fill.setColor(0x282EB872);
            dot.setStyle(Paint.Style.FILL);
            dot.setColor(0xFF2EB872);
            label.setColor(dark ? 0xFFAAB2C0 : 0xFF5A6270);
            label.setTextSize(10.5f * dp);
        }

        @Override protected void onDraw(Canvas c) {
            if (data.size() < 2) return;
            float dp = getResources().getDisplayMetrics().density;
            float padL = 44 * dp, padR = 12 * dp, padT = 14 * dp, padB = 18 * dp;
            float w = getWidth() - padL - padR;
            float h = getHeight() - padT - padB;
            if (w <= 0 || h <= 0) return;

            long minV = Long.MAX_VALUE, maxV = Long.MIN_VALUE;
            for (long[] e : data) {
                if (e[1] < minV) minV = e[1];
                if (e[1] > maxV) maxV = e[1];
            }
            if (maxV - minV < 100) {
                minV = Math.max(0, minV - 50);
                maxV = maxV + 50;
            }
            float range = Math.max(1f, maxV - minV);

            // Grid lines + min/max mAh labels
            c.drawLine(padL, padT, padL + w, padT, grid);
            c.drawLine(padL, padT + h * 0.5f, padL + w, padT + h * 0.5f, grid);
            c.drawLine(padL, padT + h, padL + w, padT + h, grid);
            c.drawText(maxV + "", 2 * dp, padT + 4 * dp, label);
            c.drawText(minV + "", 2 * dp, padT + h + 3 * dp, label);

            linePath.rewind();
            fillPath.rewind();
            int n = data.size();
            for (int i = 0; i < n; i++) {
                float x = padL + (w * i) / (n - 1);
                float y = padT + h - ((data.get(i)[1] - minV) / range) * h;
                if (i == 0) {
                    linePath.moveTo(x, y);
                    fillPath.moveTo(x, padT + h);
                    fillPath.lineTo(x, y);
                } else {
                    linePath.lineTo(x, y);
                    fillPath.lineTo(x, y);
                }
            }
            fillPath.lineTo(padL + w, padT + h);
            fillPath.close();
            c.drawPath(fillPath, fill);
            c.drawPath(linePath, line);
            if (n <= 20) {
                for (int i = 0; i < n; i++) {
                    float x = padL + (w * i) / (n - 1);
                    float y = padT + h - ((data.get(i)[1] - minV) / range) * h;
                    c.drawCircle(x, y, 2.8f * dp, dot);
                }
            }
        }
    }
}

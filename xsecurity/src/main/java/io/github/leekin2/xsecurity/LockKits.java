package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.app.AlarmManager;
import android.app.AlertDialog;
import android.app.KeyguardManager;
import android.app.NotificationManager;
import android.bluetooth.BluetoothAdapter;
import android.bluetooth.BluetoothDevice;
import android.content.BroadcastReceiver;
import android.content.ContentUris;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.database.Cursor;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.Typeface;
import android.hardware.camera2.CameraCharacteristics;
import android.hardware.camera2.CameraManager;
import android.net.Uri;
import android.os.BatteryManager;
import android.os.Build;
import android.os.Handler;
import android.os.Looper;
import android.provider.AlarmClock;
import android.provider.CalendarContract;
import android.provider.Settings;
import android.text.TextPaint;
import android.text.TextUtils;
import android.text.format.DateFormat;
import android.util.Log;
import android.view.Gravity;
import android.view.HapticFeedbackConstants;
import android.view.View;
import android.view.ViewGroup;
import android.widget.LinearLayout;
import android.widget.Toast;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TimeZone;
import java.util.TreeMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.function.Consumer;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Lock screen kits: glass gauges under the lock screen clock (and, if chosen, on the AOD).
 * Round kits take one slot, wide kits (device battery, earbuds) take two; a row has four slots
 * and there are two rows. The order is kept in XAod's settings as "index:id" entries.
 * Written for XApps; the idea and the kit list follow kashi's HyperOS AOD mod.
 */
final class LockKits {
    static final String DATE = "date", TEMP = "temp", ALARM = "alarm", BATTERY = "battery",
            SUN = "sun", UV = "uv", AQI = "aqi", STEPS = "steps", DEVICE = "device", BUDS = "buds",
            // The kits kashi added later: shortcuts and switches, today's weather and the next event.
            TIMER = "timer", STOPWATCH = "stopwatch", TORCH = "torch", DND = "dnd", CALC = "calculator",
            NOTES = "notes", RECORDER = "recorder", CALL = "call", WEATHER = "weather", EVENT = "event";
    /** Every kit, in the order the "Add kit" sheet shows them (round ones, then wide ones). */
    static final String[] ALL = {STEPS, TEMP, ALARM, BATTERY, SUN, UV, AQI, DATE,
            TIMER, STOPWATCH, TORCH, DND, CALC, NOTES, RECORDER, CALL, DEVICE, BUDS, WEATHER, EVENT};
    static final String[] EDITOR_CATALOG = {STEPS, TEMP, ALARM, BATTERY, SUN, UV, AQI, DATE,
            DEVICE, BUDS, TIMER, STOPWATCH, TORCH, DND, CALC, NOTES, RECORDER, CALL, WEATHER, EVENT};
    static final int SLOTS_PER_ROW = 4;

    enum Grid {
        WIDE("4×2", 4, 2), STRIP("4×1", 4, 1), COMPACT("2×2", 2, 2);
        final String label;
        final int columns, maxRows;

        Grid(String label, int columns, int maxRows) {
            this.label = label;
            this.columns = columns;
            this.maxRows = maxRows;
        }

        static Grid read(String value) {
            for (Grid grid : values()) if (grid.name().equals(value)) return grid;
            return WIDE;
        }
    }

    static volatile Grid grid = Grid.WIDE;

    static String gridTitle() {
        return switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr" -> "Kit yerleşimi";
            case "ru" -> "Расположение виджетов";
            case "es" -> "Distribución de kits";
            case "zh" -> "小组件布局";
            default -> "Kit layout";
        };
    }

    static void chooseGrid(Context context, List<String> order, Consumer<Grid> select) {
        chooseGrid(context, order, grid, select);
    }

    static void chooseGrid(Context context, List<String> order, Grid current, Consumer<Grid> select) {
        if (context == null) return;
        if (context instanceof Activity) {
            Activity a = (Activity) context;
            if (a.isFinishing() || a.isDestroyed()) return;
        }
        Grid[] options = Grid.values();
        String[] labels = new String[options.length];
        for (int i = 0; i < options.length; i++) labels[i] = options[i].label;
        Grid active = current != null ? current : grid;
        AlertDialog dialog = new AlertDialog.Builder(context)
                .setTitle(gridTitle())
                .setSingleChoiceItems(labels, active.ordinal(), (d, index) -> {
                    Grid selected = options[index];
                    if (!fitsGrid(order, selected)) {
                        Toast.makeText(context, gridFullText(), Toast.LENGTH_SHORT).show();
                        return;
                    }
                    select.accept(selected);
                    d.dismiss();
                }).setNegativeButton(android.R.string.cancel, null).create();
        dialog.show();
    }

    static String gridFullText() {
        return switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr" -> "Bu yerleşim için önce bir veya daha fazla kit kaldırın";
            case "ru" -> "Удалите один или несколько виджетов для этого размещения";
            case "es" -> "Quita uno o más kits para usar esta distribución";
            case "zh" -> "请先移除一个或多个小组件";
            default -> "Remove one or more kits to use this layout";
        };
    }
    static final List<String> DEFAULT = List.of(DATE, TEMP, ALARM, BATTERY);

    private static volatile IntentFilter batteryFilter;
    private static final Pattern NON_DIGITS = Pattern.compile("[^0-9]");
    private static final Pattern STEP_TOKEN = Pattern.compile("\\d[\\d,\\.]*");
    private static final Pattern FIRST_INT = Pattern.compile("-?\\d+");
    private static final Pattern ONLY_NUM_DASH = Pattern.compile("[0-9-]+");
    private static final java.util.concurrent.CopyOnWriteArrayList<WeakReference<Runnable>> STEP_LISTENERS =
            new java.util.concurrent.CopyOnWriteArrayList<>();
    private static final java.util.concurrent.CopyOnWriteArrayList<WeakReference<Kit>> PENDING_STEP_KITS =
            new java.util.concurrent.CopyOnWriteArrayList<>();

    private static IntentFilter batteryFilter() {
        IntentFilter f = batteryFilter;
        if (f == null) { f = new IntentFilter(Intent.ACTION_BATTERY_CHANGED); batteryFilter = f; }
        return f;
    }

    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "XAod-LockKits");
        t.setDaemon(true);
        return t;
    });

    // Cached reflection handles for hot-path kit updates and taps.
    private static volatile Method btIsConnected;
    private static volatile Method btGetBatteryLevel;
    private static volatile Method btGetMetadata;
    private static volatile boolean btReflectionFailed;
    private static volatile boolean btMetadataFailed;
    private static volatile Method nmSetZenMode;
    private static volatile Field sysUiDependencyField;
    private static volatile Method sysUiGetDepMethod;
    private static volatile Class<?> sysUiStarterType;
    private static volatile Method sysUiStartMethod;
    private static volatile Method sysUiRunMethod;
    private static volatile boolean sysUiStarterFailed;
    private static volatile Method amGetCurrentUser;
    private static volatile boolean amGetCurrentUserFailed;
    private static volatile Method miuiClockGetBean;
    private static volatile Class<?> clockWithoutBean;
    private static volatile Method clockBeanGetTemplateId;
    private static volatile Method clockBeanGetStyle;

    /**
     * The clock style shown by {@code clock} as "templateId_style", or null. The editor and the AOD
     * app keep it in their MiuiClockView; System UI's MiuiClockView always answers null, there the
     * lock screen's KeyguardClockContainer has it.
     */
    static String clockStyleKey(View clock) {
        if (clock == null || clock.getClass() == clockWithoutBean) return null;
        try {
            Method getBean = miuiClockGetBean;
            if (getBean == null || !getBean.getDeclaringClass().isInstance(clock)) {
                getBean = findNoArgMethod(clock.getClass(), "getClockBean");
                if (getBean == null) {
                    clockWithoutBean = clock.getClass();
                    return null;
                }
                miuiClockGetBean = getBean;
            }
            Object bean = getBean.invoke(clock);
            if (bean == null) return null;
            Method getTemplateId = clockBeanGetTemplateId;
            if (getTemplateId == null || !getTemplateId.getDeclaringClass().isInstance(bean)) {
                getTemplateId = findNoArgMethod(bean.getClass(), "getTemplateId");
                if (getTemplateId == null) return null;
                clockBeanGetTemplateId = getTemplateId;
            }
            Method getStyle = clockBeanGetStyle;
            if (getStyle == null || !getStyle.getDeclaringClass().isInstance(bean)) {
                getStyle = findNoArgMethod(bean.getClass(), "getStyle");
                if (getStyle == null) return null;
                clockBeanGetStyle = getStyle;
            }
            Object tid = getTemplateId.invoke(bean);
            Object st = getStyle.invoke(bean);
            if (!(tid instanceof String) || !(st instanceof Number)) return null;
            return KitLayout.sanitizeStyleKey((String) tid, ((Number) st).intValue());
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Method findNoArgMethod(Class<?> type, String name) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    /** Rounded square & rectangle instead of pill & circle (kashi's "Kit shape"). */
    static volatile boolean square;

    /** "%80" in Turkish, "80 %" in Russian and Spanish, "80%" elsewhere. */
    static String percent(int value) {
        switch (java.util.Locale.getDefault().getLanguage()) {
            case "tr": return "%" + value;
            case "ru": case "es": return value + " %";
            default: return value + "%";
        }
    }

    private static volatile Handler mainHandler;
    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) { h = new Handler(Looper.getMainLooper()); mainHandler = h; }
        return h;
    }

    private LockKits() {
    }

    static boolean wide(String id) {
        return DEVICE.equals(id) || BUDS.equals(id) || WEATHER.equals(id) || EVENT.equals(id);
    }

    /** Kits that are a button (open an app, or switch something) rather than a gauge. */
    static boolean action(String id) {
        return TIMER.equals(id) || STOPWATCH.equals(id) || TORCH.equals(id) || DND.equals(id) || CALC.equals(id)
                || NOTES.equals(id) || RECORDER.equals(id) || CALL.equals(id);
    }

    static int slots(String id) {
        return wide(id) ? 2 : 1;
    }

    // --- Stored order -------------------------------------------------------------------------

    /** The chosen kits in order; the default set when nothing was chosen yet. */
    static List<String> order(Set<String> stored) {
        if (stored == null || stored.isEmpty()) return new ArrayList<>(DEFAULT);
        TreeMap<Integer, String> sorted = new TreeMap<>();
        for (String entry : stored) {
            if (entry == null) continue;
            int colon = entry.indexOf(':');
            if (colon <= 0) continue;
            try {
                String id = entry.substring(colon + 1);
                if (known(id)) sorted.put(Integer.parseInt(entry.substring(0, colon)), id);
            } catch (NumberFormatException ignored) { }
        }
        List<String> list = new ArrayList<>(sorted.size());
        for (String id : sorted.values()) {
            if (!list.contains(id)) list.add(id);
        }
        // "none" keeps an emptied list empty instead of falling back to the default.
        return list;
    }

    static Set<String> encode(List<String> order) {
        Set<String> set = new HashSet<>();
        for (int i = 0; i < order.size(); i++) set.add(i + ":" + order.get(i));
        if (set.isEmpty()) set.add("0:none");
        return set;
    }

    static boolean known(String id) {
        for (String k : ALL) if (k.equals(id)) return true;
        return false;
    }

    /** True when the kit is allowed on this device (phones allow all kits; tablets filter missing hardware). */
    static boolean isKitSupported(Context context, String id) {
        if (id == null) return false;
        return isKitSupported(id,
                Features.allowTelephony(context),
                Features.allowStepCounter(context),
                Features.allowCameraFlash(context));
    }

    static boolean isKitSupported(String id, boolean hasTelephony, boolean hasStepCounter, boolean hasCameraFlash) {
        if (id == null) return false;
        if (CALL.equals(id)) return hasTelephony;
        if (STEPS.equals(id)) return hasStepCounter;
        if (TORCH.equals(id)) return hasCameraFlash;
        return known(id);
    }

    static List<String> availableKits(Context context) {
        return filterSupported(context, java.util.Arrays.asList(ALL));
    }

    static List<String> availableEditorKits(Context context) {
        return filterSupported(context, java.util.Arrays.asList(EDITOR_CATALOG));
    }

    static List<String> filterSupported(Context context, List<String> ids) {
        List<String> out = new ArrayList<>();
        if (ids == null || ids.isEmpty()) return out;
        boolean tel = Features.allowTelephony(context);
        boolean step = Features.allowStepCounter(context);
        boolean flash = Features.allowCameraFlash(context);
        for (String id : ids) {
            if (isKitSupported(id, tel, step, flash)) out.add(id);
        }
        return out;
    }

    /** Splits the kits into rows of four slots; kits that do not fit are left out. */
    static List<List<String>> rows(List<String> order) { return rows(order, grid); }

    static List<List<String>> rows(List<String> order, Grid layout) {
        List<List<String>> rows = new ArrayList<>();
        if (order == null || order.isEmpty()) return rows;
        if (layout == null) layout = Grid.WIDE;
        List<String> row = new ArrayList<>();
        int used = 0;
        for (String id : order) {
            int need = slots(id);
            if (used + need > layout.columns) {
                if (!row.isEmpty()) rows.add(row);
                if (rows.size() == layout.maxRows) return rows;
                row = new ArrayList<>();
                used = 0;
            }
            row.add(id);
            used += need;
        }
        if (!row.isEmpty() && rows.size() < layout.maxRows) rows.add(row);
        return rows;
    }

    static int usedSlots(List<String> order) {
        int used = 0;
        for (List<String> row : rows(order)) for (String id : row) used += slots(id);
        return used;
    }

    /** Whether one more kit of this kind fits (in the rows as they would be laid out). */
    static boolean fits(List<String> order, String id) {
        return fits(order, id, grid);
    }

    static boolean fits(List<String> order, String id, Grid layout) {
        List<String> more = new ArrayList<>(order);
        more.add(id);
        return fitsGrid(more, layout);
    }

    static boolean fitsGrid(List<String> order, Grid layout) {
        int count = 0;
        for (List<String> row : rows(order, layout)) count += row.size();
        return count == order.size();
    }

    /** Total width (px) of a grid block at the given context's density. */
    static int blockWidthPx(Context context, Grid layout) {
        float dp = context.getResources().getDisplayMetrics().density;
        int size = Math.round(64 * dp), gap = Math.round(12 * dp);
        Grid g = layout != null ? layout : grid;
        return g.columns * size + Math.max(0, g.columns - 1) * gap;
    }

    // --- Views -------------------------------------------------------------------------------

    /** Builds the kit rows into {@code into} and fills them with live values. */
    static void build(Context context, LinearLayout into, List<String> order, boolean preview) {
        build(context, into, order, KitLayout.flow(grid, 0), preview);
    }

    /** Builds the kit rows using the resolved layout (legacy centered flow when cells is empty). */
    static void build(Context context, LinearLayout into, List<String> order, KitLayout layout, boolean preview) {
        into.removeAllViews();
        into.setOrientation(LinearLayout.VERTICAL);
        into.setGravity(Gravity.CENTER_HORIZONTAL);
        Grid g = (layout != null && layout.grid != null) ? layout.grid : grid;
        List<String> supported = filterSupported(context, order);
        Map<String, Integer> cells = (layout == null || layout.cells.isEmpty())
                ? Collections.emptyMap()
                : KitLayout.reconcile(supported, g, layout.cells);
        float dp = context.getResources().getDisplayMetrics().density;
        int size = Math.round(64 * dp), gap = Math.round(12 * dp);
        List<Kit> kits = new ArrayList<>();
        if (cells.isEmpty()) {
            for (List<String> ids : rows(supported, g)) {
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setGravity(Gravity.CENTER);
                for (int i = 0; i < ids.size(); i++) {
                    String id = ids.get(i);
                    Kit kit = new Kit(context, id);
                    kits.add(kit);
                    // On the lock screen a tap opens or switches what the kit shows.
                    if (!preview) kit.setOnClickListener(v -> tap(v, id));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(wide(id) ? size * 2 + gap : size, size);
                    if (i > 0) lp.leftMargin = gap;
                    row.addView(kit, lp);
                }
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(ViewGroup.LayoutParams.WRAP_CONTENT, ViewGroup.LayoutParams.WRAP_CONTENT);
                if (into.getChildCount() > 0) rp.topMargin = gap;
                into.addView(row, rp);
            }
        } else {
            List<String> ordered = KitLayout.sorted(supported, cells);
            int cols = g.columns;
            int blockWidth = cols * size + Math.max(0, cols - 1) * gap;
            int lastRow = -1;
            for (String id : ordered) {
                Integer c = cells.get(id);
                if (c != null) lastRow = Math.max(lastRow, c / cols);
            }
            for (int r = 0; r <= lastRow; r++) {
                LinearLayout row = new LinearLayout(context);
                row.setOrientation(LinearLayout.HORIZONTAL);
                row.setLayoutDirection(View.LAYOUT_DIRECTION_LTR);
                row.setGravity(Gravity.LEFT | Gravity.CENTER_VERTICAL);
                row.setMinimumHeight(size);
                int cursorCol = 0;
                for (String id : ordered) {
                    Integer c = cells.get(id);
                    if (c == null || c / cols != r) continue;
                    int col = c % cols;
                    Kit kit = new Kit(context, id);
                    kits.add(kit);
                    if (!preview) kit.setOnClickListener(v -> tap(v, id));
                    LinearLayout.LayoutParams lp = new LinearLayout.LayoutParams(wide(id) ? size * 2 + gap : size, size);
                    if (row.getChildCount() == 0) {
                        lp.leftMargin = col * (size + gap);
                    } else {
                        lp.leftMargin = (col - cursorCol) * (size + gap) + gap;
                    }
                    row.addView(kit, lp);
                    cursorCol = col + slots(id);
                }
                LinearLayout.LayoutParams rp = new LinearLayout.LayoutParams(blockWidth, size);
                if (into.getChildCount() > 0) rp.topMargin = gap;
                into.addView(row, rp);
            }
        }
        fill(context.getApplicationContext() != null ? context.getApplicationContext() : context, kits, preview);
    }

    /** Fills already placed kit views with live values (samples in the editor preview). */
    static void fillKits(Context context, List<Kit> kits, boolean preview) {
        fill(context.getApplicationContext() != null ? context.getApplicationContext() : context, kits, preview);
    }

    private static void fill(Context context, List<Kit> kits, boolean preview) {
        if (context == null || kits == null || kits.isEmpty()) return;
        Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        // Snapshot IDs and weak refs on caller thread so detached views/activities never leak into WORKER.
        int n = kits.size();
        List<String> ids = new ArrayList<>(n);
        List<WeakReference<Kit>> refs = new ArrayList<>(n);
        for (int i = 0; i < n; i++) {
            Kit k = kits.get(i);
            ids.add(k.id);
            refs.add(new WeakReference<>(k));
        }
        WORKER.execute(() -> {
            boolean anyAlive = false;
            for (int i = 0; i < refs.size(); i++) {
                if (refs.get(i).get() != null) { anyAlive = true; break; }
            }
            if (!anyAlive) return;
            Weather weather = null;
            boolean weatherRead = false;
            Intent batteryIntent = null;
            boolean batteryRead = false;
            List<Value> values = new ArrayList<>(ids.size());
            for (int i = 0; i < ids.size(); i++) {
                String id = ids.get(i);
                if (!weatherRead && (TEMP.equals(id) || SUN.equals(id) || UV.equals(id) || AQI.equals(id) || WEATHER.equals(id))) {
                    weather = Weather.read(app);
                    weatherRead = true;
                }
                if (!batteryRead && (BATTERY.equals(id) || DEVICE.equals(id))) {
                    try { batteryIntent = app.registerReceiver(null, batteryFilter()); } catch (Throwable ignored) { }
                    batteryRead = true;
                }
                Value v;
                try { v = value(app, id, weather, batteryIntent); } catch (Throwable t) { v = null; }
                if (STEPS.equals(id) && (v == null || (sensorBurstActive && "0".equals(v.value)))) {
                    // Remember this Kit weakly so when the 1-shot hardware sensor responds (~10ms),
                    // it redraws immediately without waiting for the next 60s time tick.
                    Kit pending = refs.get(i).get();
                    if (pending != null) trackPendingStepKit(pending);
                }
                if (v == null && preview) v = sample(id);
                values.add(v);
            }
            mainHandler().post(() -> {
                for (int i = 0; i < refs.size(); i++) {
                    Kit k = refs.get(i).get();
                    if (k == null) continue;
                    Value v = values.get(i);
                    // Avoid overwriting a step count that arrived from the 1-shot sensor burst while fill() was running.
                    if (STEPS.equals(k.id) && (v == null || "0".equals(v.value))) {
                        int cached = STEP_TRACKER.cachedFor(todayDayKey());
                        if (cached > 0 || (v == null && cached >= 0)) {
                            v = new Value(cached / 10000f, String.valueOf(cached), "", null);
                        }
                    }
                    k.set(v);
                }
            });
        });
    }

    /** What a kit shows: ring fill (0..1), the big value, a small line and the label for wide kits. */
    static final class Value {
        final float progress;
        final String value, sub, label;

        Value(float progress, String value, String sub, String label) {
            this.progress = Float.isFinite(progress) ? Math.max(0f, Math.min(1f, progress)) : 0f;
            this.value = value == null ? "" : value;
            this.sub = sub == null ? "" : sub;
            this.label = label;
        }
    }

    private static Value value(Context context, String id, Weather w, Intent batteryIntent) {
        switch (id) {
            case DATE: {
                Calendar c = Calendar.getInstance();
                String day = c.getDisplayName(Calendar.DAY_OF_WEEK, Calendar.SHORT, Locale.getDefault());
                float month = c.get(Calendar.DAY_OF_MONTH) / (float) Math.max(1, c.getActualMaximum(Calendar.DAY_OF_MONTH));
                return new Value(month, String.valueOf(c.get(Calendar.DAY_OF_MONTH)), day == null ? "" : day.toUpperCase(Locale.getDefault()), null);
            }
            case ALARM: {
                AlarmManager am = context.getSystemService(AlarmManager.class);
                AlarmManager.AlarmClockInfo next = am == null ? null : am.getNextAlarmClock();
                if (next == null) return new Value(0f, "--:--", "", null);
                long left = Math.max(0L, next.getTriggerTime() - System.currentTimeMillis());
                float p = 1f - Math.min(1f, left / (float) (24 * 3_600_000L));
                return new Value(p, DateFormat.getTimeFormat(context).format(next.getTriggerTime()), "", null);
            }
            case BATTERY:
            case DEVICE: {
                if (batteryIntent == null) return null;
                int rawLevel = batteryIntent.getIntExtra(BatteryManager.EXTRA_LEVEL, -1);
                if (rawLevel < 0) return null;
                int level = Math.max(0, Math.min(100, rawLevel * 100 / Math.max(1, batteryIntent.getIntExtra(BatteryManager.EXTRA_SCALE, 100))));
                String name = DEVICE.equals(id) ? deviceName(context) : null;
                return new Value(level / 100f, percent(level), "", name);
            }
            case TEMP: {
                if (w == null || w.temp == null) return null;
                float p = w.high > w.low ? (w.tempValue - w.low) / (float) (w.high - w.low) : 0.5f;
                return new Value(p, w.temp, w.low + "  " + w.high, null);
            }
            case UV: {
                if (w == null || w.uv < 0) return null;
                return new Value(w.uv / 11f, String.valueOf(w.uv), "UV", null);
            }
            case AQI: {
                if (w == null || w.aqi < 0) return new Value(0f, "--", "AQI", null);
                return new Value(w.aqi / 300f, String.valueOf(w.aqi), "AQI", null);
            }
            case SUN: {
                if (w == null || w.sunrise < 0 || w.sunset < 0) return null;
                long now = System.currentTimeMillis();
                long rise = todayAt(w.sunrise), set = todayAt(w.sunset);
                boolean day = now >= rise && now < set;
                long next = day ? set : (now < rise ? rise : rise + 86_400_000L);
                float p = day ? (now - rise) / (float) Math.max(1, set - rise) : 0f;
                return new Value(p, DateFormat.getTimeFormat(context).format(next), day ? "sunset" : "sunrise", null);
            }
            case STEPS: {
                StepData data = readStepData(context);
                if (data == null || data.steps < 0) return null;
                int goal = data.goal > 0 ? data.goal : 10000;
                return new Value(data.steps / (float) goal, data.display, "", null);
            }
            case BUDS:
                return buds();
            case WEATHER: {
                if (w == null || w.temp == null) return new Value(0f, "--", "", word(context, 2));
                float p = w.high > w.low ? (w.tempValue - w.low) / (float) (w.high - w.low) : 0.5f;
                String label = TextUtils.isEmpty(w.description) ? w.low + "° / " + w.high + "°" : w.description;
                return new Value(p, w.temp, "", label);
            }
            case EVENT:
                return nextEvent(context);
            case TORCH:
                watchTorch(context);
                return new Value(torchOn ? 1f : 0f, "", word(context, torchOn ? 0 : 1), null);
            case DND: {
                boolean on = isDndOn(context);
                return new Value(on ? 1f : 0f, "", word(context, on ? 0 : 1), null);
            }
            default:
                // Shortcut kits: just the glyph.
                return action(id) ? new Value(0f, "", "", null) : null;
        }
    }

    // --- Taps on the lock screen ---------------------------------------------------------------

    private static volatile boolean torchOn;
    private static volatile String torchCamera;
    private static boolean torchWatched;

    private static synchronized void watchTorch(Context context) {
        if (torchWatched || context == null) return;
        try {
            CameraManager cm = context.getSystemService(CameraManager.class);
            if (cm == null) return;
            for (String id : cm.getCameraIdList()) {
                Boolean flash = cm.getCameraCharacteristics(id).get(CameraCharacteristics.FLASH_INFO_AVAILABLE);
                if (Boolean.TRUE.equals(flash)) { torchCamera = id; break; }
            }
            if (torchCamera == null) {
                torchWatched = true;
                return;
            }
            cm.registerTorchCallback(new CameraManager.TorchCallback() {
                @Override public void onTorchModeChanged(String cameraId, boolean enabled) {
                    if (cameraId != null && cameraId.equals(torchCamera)) torchOn = enabled;
                }
            }, mainHandler());
            torchWatched = true;
        } catch (Throwable ignored) { }
    }

    /** What a tap on a lock screen kit does. Runs inside System UI. */
    static void tap(View kit, String id) {
        Context context = kit.getContext();
        try {
            kit.performHapticFeedback(HapticFeedbackConstants.CONTEXT_CLICK);
            switch (id) {
                case TORCH: {
                    watchTorch(context);
                    String cam = torchCamera;
                    CameraManager cm = context.getSystemService(CameraManager.class);
                    if (cam == null || cm == null) return;
                    boolean next = !torchOn;
                    cm.setTorchMode(cam, next);
                    torchOn = next;
                    refill(kit);
                    return;
                }
                case DND: {
                    if (isDndRestricted(context)) return;
                    WeakReference<View> kitRef = new WeakReference<>(kit);
                    Runnable toggleDnd = () -> {
                        View v = kitRef.get();
                        Context c = v != null ? v.getContext() : context;
                        if (isDndRestricted(c)) return;
                        toggleZenMode(c, v);
                    };
                    KeyguardManager km = context.getSystemService(KeyguardManager.class);
                    if (km != null && km.isKeyguardLocked() && km.isKeyguardSecure()) {
                        runDismissingKeyguard(context, toggleDnd);
                        return;
                    }
                    toggleZenMode(context, kit);
                    return;
                }
                default:
                    break;
            }
            Intent intent = intentFor(context, id);
            if (intent != null) startDismissingKeyguard(context, intent);
        } catch (Throwable t) {
            Log.w("XAod", "Kit tap failed: " + id, t);
        }
    }

    private static void refill(View kit) {
        if (kit instanceof Kit) {
            List<Kit> one = new ArrayList<>();
            one.add((Kit) kit);
            fillKits(kit.getContext(), one, false);
        }
    }

    private static Intent intentFor(Context context, String id) {
        switch (id) {
            case TIMER:
                return new Intent(AlarmClock.ACTION_SHOW_TIMERS).putExtra("from_keyguard_shortcut", true);
            case ALARM:
                return new Intent(AlarmClock.ACTION_SHOW_ALARMS).putExtra("from_keyguard_shortcut", true);
            case STOPWATCH: {
                Intent i = launchFirst(context, "com.android.deskclock", "com.google.android.deskclock");
                if (i != null) i.putExtra("DeskClockTabActivity.tab", 2).putExtra("tab", 2).putExtra("from_keyguard_shortcut", true);
                return i;
            }
            case BATTERY:
            case DEVICE:
                return new Intent(Intent.ACTION_POWER_USAGE_SUMMARY);
            case BUDS:
                return new Intent(Settings.ACTION_BLUETOOTH_SETTINGS);
            case CALC:
                return launchFirst(context, "com.miui.calculator", "com.google.android.calculator");
            case NOTES:
                return launchFirst(context, "com.miui.notes", "com.google.android.keep");
            case RECORDER:
                return launchFirst(context, "com.android.soundrecorder", "com.miui.soundrecorder", "com.google.android.apps.recorder");
            case CALL:
                return new Intent(Intent.ACTION_DIAL);
            case WEATHER: case TEMP: case UV: case AQI: case SUN:
                return launchFirst(context, "com.miui.weather2", "com.xiaomi.weather");
            case EVENT: case DATE: {
                Intent cal = new Intent(Intent.ACTION_VIEW, CalendarContract.CONTENT_URI.buildUpon()
                        .appendPath("time").appendPath(String.valueOf(System.currentTimeMillis())).build());
                if (cal.resolveActivity(context.getPackageManager()) != null) return cal;
                return launchFirst(context, "com.xiaomi.calendar", "com.android.calendar", "com.google.android.calendar");
            }
            case STEPS:
                return launchFirst(context, "com.mi.health", "com.xiaomi.wearable", "com.google.android.apps.fitness");
            default:
                return null;
        }
    }

    private static Intent launchFirst(Context context, String... pkgs) {
        for (String pkg : pkgs) {
            Intent i = launch(context, pkg);
            if (i != null) return i;
        }
        return null;
    }

    private static Intent launch(Context context, String pkg) {
        Intent i = context.getPackageManager().getLaunchIntentForPackage(pkg);
        return i == null ? null : i.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
    }

    private static boolean isDndOn(Context context) {
        if (context == null) return false;
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm != null && nm.getCurrentInterruptionFilter() > NotificationManager.INTERRUPTION_FILTER_ALL) {
                return true;
            }
        } catch (Throwable ignored) { }
        try {
            return Settings.Global.getInt(context.getContentResolver(), "zen_mode", 0) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isDndRestricted(Context context) {
        if (context == null) return true;
        try {
            android.os.UserManager um = context.getSystemService(android.os.UserManager.class);
            if (um != null && um.hasUserRestriction(android.os.UserManager.DISALLOW_ADJUST_VOLUME)) {
                return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private static void toggleZenMode(Context context, View kit) {
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) return;
            boolean on = isDndOn(context);
            boolean toggled = false;
            // System UI may set the zen mode itself (as its own DND tile does).
            try {
                Method setZen = nmSetZenMode;
                if (setZen == null) {
                    setZen = NotificationManager.class.getMethod("setZenMode", int.class, Uri.class, String.class);
                    setZen.setAccessible(true);
                    nmSetZenMode = setZen;
                }
                setZen.invoke(nm, on ? 0 : 1, null, "XApps lock screen kit");
                toggled = true;
            } catch (Throwable ignored) { }
            if (!toggled) {
                nm.setInterruptionFilter(on
                        ? NotificationManager.INTERRUPTION_FILTER_ALL
                        : NotificationManager.INTERRUPTION_FILTER_PRIORITY);
            }
            if (kit != null) {
                WeakReference<View> kitRef = new WeakReference<>(kit);
                mainHandler().postDelayed(() -> {
                    View v = kitRef.get();
                    if (v != null && v.isAttachedToWindow()) refill(v);
                }, 250);
            }
        } catch (Throwable t) {
            Log.w("XAod", "DND toggle failed", t);
        }
    }

    private static Object getSysUiStarter(Context context) {
        if (sysUiStarterFailed || context == null) return null;
        try {
            Field depField = sysUiDependencyField;
            Method getDep = sysUiGetDepMethod;
            Class<?> starterType = sysUiStarterType;
            if (depField == null || getDep == null || starterType == null) {
                ClassLoader loader = context.getClassLoader();
                Class<?> dependency = Class.forName("com.android.systemui.Dependency", false, loader);
                depField = dependency.getDeclaredField("sDependency");
                depField.setAccessible(true);
                starterType = Class.forName("com.android.systemui.plugins.ActivityStarter", false, dependency.getClassLoader());
                getDep = dependency.getDeclaredMethod("getDependencyInner", Object.class);
                getDep.setAccessible(true);
                sysUiDependencyField = depField;
                sysUiStarterType = starterType;
                sysUiGetDepMethod = getDep;
            }
            Object instance = depField.get(null);
            return instance == null ? null : getDep.invoke(instance, starterType);
        } catch (ClassNotFoundException | NoSuchFieldException | NoSuchMethodException e) {
            if ("com.android.systemui".equals(context.getPackageName())) {
                sysUiStarterFailed = true;
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static void runDismissingKeyguard(Context context, Runnable action) {
        try {
            Object starter = getSysUiStarter(context);
            if (starter != null && sysUiStarterType != null) {
                Method runMethod = sysUiRunMethod;
                if (runMethod == null) {
                    runMethod = sysUiStarterType.getMethod("postQSRunnableDismissingKeyguard", Runnable.class);
                    runMethod.setAccessible(true);
                    sysUiRunMethod = runMethod;
                }
                runMethod.invoke(starter, action);
            }
        } catch (Throwable ignored) { }
    }

    /** System UI's own starter: it asks for the unlock first, as the lock screen shortcuts do. */
    private static void startDismissingKeyguard(Context context, Intent intent) {
        intent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        try {
            Object starter = getSysUiStarter(context);
            if (starter != null && sysUiStarterType != null) {
                Method startMethod = sysUiStartMethod;
                if (startMethod == null) {
                    startMethod = sysUiStarterType.getMethod("postStartActivityDismissingKeyguard", Intent.class, int.class);
                    startMethod.setAccessible(true);
                    sysUiStartMethod = startMethod;
                }
                startMethod.invoke(starter, intent, 0);
                return;
            }
        } catch (Throwable ignored) { }
        KeyguardManager km = context.getSystemService(KeyguardManager.class);
        if (km != null && !km.isKeyguardLocked()) {
            context.startActivity(intent);
        }
    }

    private static int currentUser() {
        if (amGetCurrentUserFailed) return 0;
        try {
            Method m = amGetCurrentUser;
            if (m == null) {
                m = android.app.ActivityManager.class.getMethod("getCurrentUser");
                m.setAccessible(true);
                amGetCurrentUser = m;
            }
            Object v = m.invoke(null);
            return v instanceof Integer ? (Integer) v : 0;
        } catch (NoSuchMethodException e) {
            amGetCurrentUserFailed = true;
            return 0;
        } catch (Throwable ignored) {
            return 0;
        }
    }

    /** The next calendar event in the coming day: its time, and its title as the label. */
    private static Value nextEvent(Context context) {
        String name = word(context, 3);
        // Never expose User 0's calendar to another active user profile.
        if (currentUser() != 0) return new Value(0f, "--", "", name);
        boolean hidePrivate = false;
        try {
            hidePrivate = Settings.Secure.getInt(context.getContentResolver(),
                    "lock_screen_allow_private_notifications", 1) == 0;
        } catch (Throwable ignored) { }
        long now = System.currentTimeMillis();
        Uri.Builder uri = CalendarContract.Instances.CONTENT_URI.buildUpon();
        ContentUris.appendId(uri, now);
        ContentUris.appendId(uri, now + 86_400_000L);
        try (Cursor c = context.getContentResolver().query(uri.build(),
                new String[] {CalendarContract.Instances.TITLE, CalendarContract.Instances.BEGIN,
                        CalendarContract.Instances.ALL_DAY},
                CalendarContract.Instances.END + " > ?", new String[] {String.valueOf(now)},
                CalendarContract.Instances.BEGIN + " ASC")) {
            if (c == null || !c.moveToFirst()) return new Value(0f, "--", "", name);
            String title = c.getString(0);
            long begin = c.getLong(1);
            boolean allDay = c.getInt(2) != 0;
            float p = 1f - Math.min(1f, Math.max(0f, (begin - now) / (float) 86_400_000L));
            String when = allDay ? word(context, 4) : DateFormat.getTimeFormat(context).format(begin);
            String label = (hidePrivate || TextUtils.isEmpty(title)) ? name : title;
            return new Value(p, when, "", label);
        } catch (Throwable t) {
            return new Value(0f, "--", "", name);
        }
    }

    /** On, off, today's weather, event, all day. */
    private static String word(Context context, int i) {
        String[] w;
        switch (Locale.getDefault().getLanguage()) {
            case "tr": w = new String[] {"Açık", "Kapalı", "Bugün", "Etkinlik", "Tüm gün"}; break;
            case "ru": w = new String[] {"Вкл", "Выкл", "Сегодня", "Событие", "Весь день"}; break;
            case "es": w = new String[] {"Sí", "No", "Hoy", "Evento", "Todo el día"}; break;
            case "zh": w = new String[] {"开", "关", "今天", "日程", "全天"}; break;
            default: w = new String[] {"On", "Off", "Today", "Event", "All day"}; break;
        }
        return w[i];
    }

    /** Values shown in the editor when there is no live value. */
    private static Value sample(String id) {
        switch (id) {
            case STEPS: return new Value(0.2f, "2000", "", null);
            case TEMP: return new Value(0.5f, "11°", "9  14", null);
            case ALARM: return new Value(0.5f, "12:00", "", null);
            case UV: return new Value(0f, "0", "UV", null);
            case AQI: return new Value(0.05f, "9", "AQI", null);
            case SUN: return new Value(0.4f, "4:33", "sunset", null);
            case BUDS: return new Value(0.8f, "80%", "", "Buds");
            case WEATHER: return new Value(0.5f, "11°", "", "Sunny");
            case EVENT: return new Value(0.6f, "14:00", "", "Meeting");
            case TORCH: case DND: return new Value(0f, "", "Off", null);
            default:
                if (action(id)) return new Value(0f, "", "", null);
                return new Value(0.83f, "83%", "", "Phone");
        }
    }

    static long todayAt(long raw) {
        return todayAt(raw, System.currentTimeMillis());
    }

    static long todayAt(long raw, long nowMs) {
        if (raw >= 1_000_000_000L) {
            long epochMs = raw >= 1_000_000_000_000L ? raw : raw * 1000L;
            Calendar src = Calendar.getInstance();
            src.setTimeInMillis(epochMs);
            Calendar today = Calendar.getInstance();
            today.setTimeInMillis(nowMs);
            today.set(Calendar.HOUR_OF_DAY, src.get(Calendar.HOUR_OF_DAY));
            today.set(Calendar.MINUTE, src.get(Calendar.MINUTE));
            today.set(Calendar.SECOND, src.get(Calendar.SECOND));
            today.set(Calendar.MILLISECOND, 0);
            return today.getTimeInMillis();
        }
        Calendar c = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        c.setTimeInMillis(nowMs);
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis() + raw;
    }

    private static String deviceName(Context context) {
        try {
            String name = Settings.Global.getString(context.getContentResolver(), "device_name");
            if (!TextUtils.isEmpty(name)) return name;
        } catch (Throwable ignored) { }
        return Build.MODEL;
    }

    static final class StepData {
        final int steps;
        final int goal;
        final String display;

        StepData(int steps, int goal, String display) {
            this.steps = steps;
            this.goal = goal;
            this.display = display;
        }
    }

    /**
     * Parses a non-negative step count from raw strings including plain numbers ("4,321",
     * "4321 steps"), fraction text ("4321/8000"), or JSON payloads ({"steps":4321,"goal":8000});
     * returns -1 if invalid.
     */
    static int parseStepCount(String raw) {
        if (raw == null) return -1;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return -1;
        if (trimmed.startsWith("{")) {
            try {
                org.json.JSONObject obj = new org.json.JSONObject(trimmed);
                for (String key : new String[] {"steps", "finished", "step", "count", "total", "todaySteps"}) {
                    if (obj.has(key) && !obj.isNull(key)) {
                        int v = obj.optInt(key, -1);
                        if (v >= 0 && v <= 500_000) return v;
                        int p = parseStepNumberToken(obj.optString(key, null));
                        if (p >= 0) return p;
                    }
                }
            } catch (Throwable ignored) { }
        }
        int slash = trimmed.indexOf('/');
        if (slash > 0) {
            int before = parseStepNumberToken(trimmed.substring(0, slash));
            if (before >= 0) return before;
        }
        return parseStepNumberToken(trimmed);
    }

    private static int parseStepNumberToken(String raw) {
        if (raw == null || raw.isEmpty()) return -1;
        Matcher m = STEP_TOKEN.matcher(raw);
        if (!m.find()) return -1;
        String token = m.group();
        // Distinguish decimal floats like "4321.0" / "1234.5" from thousands grouping like "8.050" / "12,345".
        int dot = token.indexOf('.');
        if (dot > 0 && dot == token.lastIndexOf('.') && token.indexOf(',') < 0) {
            int fracLen = token.length() - dot - 1;
            if (fracLen == 1 || fracLen == 2) {
                try {
                    long rounded = Math.round(Double.parseDouble(token));
                    return (rounded >= 0 && rounded <= 500_000L) ? (int) rounded : -1;
                } catch (NumberFormatException ignored) { }
            }
        }
        String digits = NON_DIGITS.matcher(token).replaceAll("");
        if (digits.isEmpty()) return -1;
        try {
            long val = Long.parseLong(digits);
            if (val < 0 || val > 500_000L) return -1;
            return (int) val;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    /** Minimum valid YYYYDDD day key (2020-01-01) used to reject pre-NTP/RTC-reset dates. */
    static final int MIN_VALID_DAY_KEY = 2020001;

    static boolean isValidDayKey(int dayKey) {
        return dayKey >= MIN_VALID_DAY_KEY;
    }

    /** Tracks hardware TYPE_STEP_COUNTER baseline and daily delta cleanly (pure & unit-testable). */
    static final class StepSensorTracker {
        int baselineDay = -1;
        long baselineRaw = -1L;
        long lastRaw = -1L;
        int carriedToday = 0;
        int lastToday = -1;
        int lastBootCount = -1;
        long lastSampleAtMs = 0L;

        synchronized boolean restore(int day, long baseRaw, int carried, int last) {
            return restore(day, baseRaw, baseRaw, carried, last, -1);
        }

        synchronized boolean restore(int day, long baseRaw, long prevRaw, int carried, int last, int bootCount) {
            if (baselineDay >= 0 || !isValidDayKey(day) || carried < 0 || last < 0) return false;
            if (baseRaw < -1L) return false;
            baselineDay = day;
            baselineRaw = baseRaw;
            lastRaw = baseRaw >= 0L ? (prevRaw >= 0L ? prevRaw : baseRaw) : -1L;
            carriedToday = Math.min(500_000, baseRaw >= 0L ? carried : last);
            lastToday = Math.min(500_000, last);
            lastBootCount = bootCount;
            return true;
        }

        synchronized long[] snapshot() {
            return new long[] {baselineDay, baselineRaw, lastRaw, carriedToday, lastToday, lastBootCount};
        }

        /** Records a verified positive step count from Mi Health / StepProvider as a Direct-Boot (BFU) fallback. */
        synchronized boolean recordExternal(int steps, int todayKey, int bootCount) {
            if (steps <= 0 || !isValidDayKey(todayKey)) return false;
            // Never overwrite today's persisted record when BFU pre-NTP clock lags behind baselineDay.
            if (baselineDay > 0 && todayKey < baselineDay) return false;
            int clamped = Math.min(500_000, steps);
            if (baselineDay == todayKey && lastToday >= clamped) return false;
            baselineDay = todayKey;
            baselineRaw = -1L;
            lastRaw = -1L;
            carriedToday = clamped;
            lastToday = clamped;
            if (bootCount >= 0) lastBootCount = bootCount;
            return true;
        }

        synchronized boolean needsDayRollover(int todayKey) {
            return isValidDayKey(todayKey) && baselineDay > 0 && todayKey > baselineDay;
        }

        /**
         * Anchors a midnight (00:00) day transition without losing steps walked before the first
         * screen wake: reuses lastRaw in the same boot session (or 0 after a reboot), resets today
         * to 0, and keeps isStale() true so the next sample refreshes immediately.
         */
        synchronized boolean rolloverDay(int newDayKey, int bootCount) {
            if (!isValidDayKey(newDayKey)) return false;
            if (baselineDay <= 0 || newDayKey <= baselineDay) return false;
            boolean rebooted = (bootCount >= 0 && lastBootCount >= 0 && bootCount != lastBootCount);
            baselineDay = newDayKey;
            carriedToday = 0;
            if (rebooted) {
                baselineRaw = 0L;
                lastRaw = 0L;
                lastBootCount = bootCount;
            } else if (lastRaw >= 0L) {
                baselineRaw = lastRaw;
                if (bootCount >= 0) lastBootCount = bootCount;
            } else {
                baselineRaw = -1L;
                lastRaw = -1L;
                if (bootCount >= 0) lastBootCount = bootCount;
            }
            lastToday = 0;
            lastSampleAtMs = 0L;
            return true;
        }

        synchronized int record(long rawSteps, int todayKey, long nowMs) {
            return record(rawSteps, todayKey, -1, -1, nowMs);
        }

        synchronized int record(long rawSteps, int todayKey, int bootDayKey, int bootCount, long nowMs) {
            if (rawSteps < 0L || !isValidDayKey(todayKey)) return -1;
            // BFU pre-NTP backward clock jump: never clobber today's persisted record with an older date.
            if (baselineDay > 0 && todayKey < baselineDay) return -1;
            if (baselineDay != todayKey) {
                // New day or cold start with no persisted baseline for today:
                // If the device booted today, TYPE_STEP_COUNTER only holds today's steps since boot (baselineRaw=0).
                baselineDay = todayKey;
                carriedToday = 0;
                baselineRaw = (bootDayKey == todayKey) ? 0L : rawSteps;
                lastRaw = rawSteps;
                lastBootCount = bootCount;
            } else {
                boolean rebooted = (bootCount >= 0 && lastBootCount >= 0 && bootCount != lastBootCount);
                if (baselineRaw < 0L) {
                    // Restored from a BFU/provider snapshot (carriedToday == lastToday).
                    // Only count post-reboot rawSteps from 0 when a real reboot occurred; in the same boot
                    // session rawSteps already includes carriedToday, so anchor baselineRaw at rawSteps.
                    baselineRaw = rebooted ? 0L : rawSteps;
                    lastRaw = rawSteps;
                    if (bootCount >= 0) lastBootCount = bootCount;
                } else if (rebooted) {
                    // Confirmed same-day reboot: preserve pre-reboot steps and count all post-reboot rawSteps from 0.
                    carriedToday = (int) Math.min(500_000L, Math.max(0L, lastToday));
                    baselineRaw = 0L;
                    lastRaw = rawSteps;
                    lastBootCount = bootCount;
                } else if (rawSteps < lastRaw || rawSteps < baselineRaw) {
                    // Same-day sensor hub reset (or reboot without bootCount): preserve today's accumulated steps.
                    carriedToday = (int) Math.min(500_000L, Math.max(0L, lastToday));
                    baselineRaw = rawSteps;
                    lastRaw = rawSteps;
                    if (bootCount >= 0) lastBootCount = bootCount;
                } else {
                    lastRaw = rawSteps;
                    if (bootCount >= 0 && lastBootCount < 0) lastBootCount = bootCount;
                }
            }
            lastToday = (int) Math.min(500_000L, carriedToday + Math.max(0L, rawSteps - baselineRaw));
            lastSampleAtMs = nowMs;
            return lastToday;
        }

        synchronized int cachedFor(int todayKey) {
            return (isValidDayKey(todayKey) && baselineDay == todayKey && lastToday >= 0) ? lastToday : -1;
        }

        synchronized boolean isStale(int todayKey, long nowMs, long minIntervalMs) {
            return !isValidDayKey(todayKey)
                    || baselineDay != todayKey
                    || lastToday < 0
                    || lastSampleAtMs <= 0L
                    || nowMs < lastSampleAtMs
                    || (nowMs - lastSampleAtMs) >= minIntervalMs;
        }
    }

    static int dayKeyForMillis(long epochMs) {
        Calendar cal = Calendar.getInstance();
        cal.setTimeInMillis(epochMs);
        return cal.get(Calendar.YEAR) * 1000 + cal.get(Calendar.DAY_OF_YEAR);
    }

    private static int todayDayKey() {
        return dayKeyForMillis(System.currentTimeMillis());
    }

    private static int bootDayKey() {
        long bootMs = System.currentTimeMillis() - android.os.SystemClock.elapsedRealtime();
        return dayKeyForMillis(bootMs);
    }

    private static int currentBootCount(Context context) {
        if (context == null) return -1;
        try {
            return Settings.Global.getInt(context.getContentResolver(), Settings.Global.BOOT_COUNT, -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static final String STEP_PREFS_NAME = "xaod_step_baseline";
    private static final long SENSOR_REFRESH_INTERVAL_MS = 15_000L;
    private static final long SENSOR_BURST_TIMEOUT_MS = 3_000L;
    static final long SENSOR_FAILURE_COOLDOWN_MS = 5L * 60_000L;
    private static final StepSensorTracker STEP_TRACKER = new StepSensorTracker();
    private static volatile boolean sensorBurstActive;
    private static volatile long lastSensorFailureElapsedMs = Long.MIN_VALUE;
    private static volatile boolean stepBaselineLoaded;
    private static volatile boolean dateReceiverRegistered;
    private static volatile Method atCurrentApp;

    static boolean isStepSensorInCooldown(long nowElapsedMs, long lastFailureElapsedMs, long cooldownMs) {
        if (lastFailureElapsedMs == Long.MIN_VALUE || cooldownMs <= 0L) return false;
        long elapsed = nowElapsedMs - lastFailureElapsedMs;
        return elapsed >= 0L && elapsed < cooldownMs;
    }

    /**
     * Resolves the current host process's own Application context (e.g. com.android.systemui) so
     * SharedPreferences and MediaSessionManager never use a foreign PluginContextWrapper (com.miui.aod).
     */
    static Context hostApplicationContext(Context fallback) {
        try {
            Method m = atCurrentApp;
            if (m == null) {
                m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                m.setAccessible(true);
                atCurrentApp = m;
            }
            Object app = m.invoke(null);
            if (app instanceof Context) return (Context) app;
        } catch (Throwable ignored) { }
        if (fallback == null) return null;
        return fallback.getApplicationContext() != null ? fallback.getApplicationContext() : fallback;
    }

    private static SharedPreferences stepBaselinePrefs(Context context) {
        Context host = hostApplicationContext(context);
        if (host == null) return null;
        try {
            Context storage = host.createDeviceProtectedStorageContext();
            return (storage != null ? storage : host).getSharedPreferences(STEP_PREFS_NAME, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void ensureStepBaselineLoaded(Context context) {
        if (stepBaselineLoaded || context == null) return;
        SharedPreferences sp = stepBaselinePrefs(context);
        if (sp == null) return;
        stepBaselineLoaded = true;
        try {
            int day = sp.getInt("day", -1);
            long raw = sp.getLong("raw", -1L);
            long lastRaw = sp.getLong("last_raw", raw);
            int carried = sp.getInt("carried", 0);
            int last = sp.getInt("last", -1);
            int bootCount = sp.getInt("boot_count", -1);
            STEP_TRACKER.restore(day, raw, lastRaw, carried, last, bootCount);
        } catch (Throwable ignored) { }
    }

    private static void saveStepBaseline(Context context) {
        SharedPreferences sp = stepBaselinePrefs(context);
        if (sp == null) return;
        try {
            long[] snap = STEP_TRACKER.snapshot();
            if (!isValidDayKey((int) snap[0]) || snap[4] < 0) return;
            sp.edit()
                    .putInt("day", (int) snap[0])
                    .putLong("raw", snap[1])
                    .putLong("last_raw", snap[2])
                    .putInt("carried", (int) snap[3])
                    .putInt("last", (int) snap[4])
                    .putInt("boot_count", (int) snap[5])
                    .commit();
        } catch (Throwable ignored) { }
    }

    private static void saveStepBaselineOffMain(Context context) {
        if (context == null) return;
        if (Looper.myLooper() == Looper.getMainLooper()) {
            Context app = hostApplicationContext(context);
            if (app != null) WORKER.execute(() -> saveStepBaseline(app));
        } else {
            saveStepBaseline(context);
        }
    }

    private static void ensureDateChangeReceiver(Context context) {
        if (dateReceiverRegistered || context == null) return;
        Context host = hostApplicationContext(context);
        if (host == null) return;
        synchronized (STEP_TRACKER) {
            if (dateReceiverRegistered) return;
            try {
                IntentFilter f = new IntentFilter(Intent.ACTION_DATE_CHANGED);
                f.addAction(Intent.ACTION_TIMEZONE_CHANGED);
                host.registerReceiver(new BroadcastReceiver() {
                    @Override public void onReceive(Context c, Intent intent) {
                        if (intent != null) onDateChanged(host);
                    }
                }, f, Context.RECEIVER_NOT_EXPORTED);
                dateReceiverRegistered = true;
            } catch (Throwable ignored) { }
        }
    }

    /** Anchors the 00:00 day transition immediately when ACTION_DATE_CHANGED arrives. */
    static void onDateChanged(Context context) {
        if (context == null) return;
        Context app = hostApplicationContext(context);
        if (app == null) return;
        WORKER.execute(() -> {
            ensureStepBaselineLoaded(app);
            int today = todayDayKey();
            if (!isValidDayKey(today)) return;
            if (STEP_TRACKER.needsDayRollover(today)) {
                requestOneShotStepSample(app, true);
            }
        });
    }

    static boolean hasHardwareStepSensor(Context context) {
        if (context == null) return false;
        try {
            android.hardware.SensorManager sm =
                    context.getSystemService(android.hardware.SensorManager.class);
            return sm != null && sm.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_COUNTER) != null;
        } catch (Throwable ignored) {
            return false;
        }
    }

    static boolean hasAnyStepSource(Context context) {
        if (context == null) return false;
        if (hasHardwareStepSensor(context)) return true;
        try (android.content.ContentProviderClient cpc =
                context.getContentResolver().acquireContentProviderClient("com.miui.providers.steps")) {
            if (cpc != null) return true;
        } catch (Throwable ignored) { }
        return false;
    }

    /**
     * Combines HyperOS StepProvider count with hardware TYPE_STEP_COUNTER fallback.
     * Never lets an empty 0-row com.miui.providers.steps table block positive hardware steps.
     */
    static int selectStepCount(int systemSteps, int sensorSteps) {
        return selectStepCount(systemSteps, sensorSteps, false);
    }

    /**
     * Variant aware of an in-flight 1-shot sensor burst: when systemSteps == 0 and no hardware
     * reading has arrived yet (sensorSteps < 0) while sensorPending is true, returns -1 so callers
     * register PENDING_STEP_KITS instead of getting stuck at 0.
     */
    static int selectStepCount(int systemSteps, int sensorSteps, boolean sensorPending) {
        if (systemSteps > 0) return systemSteps;
        if (sensorSteps >= 0) return Math.max(systemSteps, sensorSteps);
        if (sensorPending) return -1;
        return systemSteps >= 0 ? systemSteps : -1;
    }

    static void addStepUpdateListener(Runnable listener) {
        if (listener == null) return;
        for (WeakReference<Runnable> ref : STEP_LISTENERS) {
            Runnable r = ref.get();
            if (r == null) STEP_LISTENERS.remove(ref);
            else if (r == listener) return;
        }
        STEP_LISTENERS.add(new WeakReference<>(listener));
    }

    static void removeStepUpdateListener(Runnable listener) {
        if (listener == null) return;
        for (WeakReference<Runnable> ref : STEP_LISTENERS) {
            Runnable r = ref.get();
            if (r == null || r == listener) STEP_LISTENERS.remove(ref);
        }
    }

    private static void trackPendingStepKit(Kit kit) {
        for (WeakReference<Kit> ref : PENDING_STEP_KITS) {
            Kit k = ref.get();
            if (k == null) PENDING_STEP_KITS.remove(ref);
            else if (k == kit) return;
        }
        PENDING_STEP_KITS.add(new WeakReference<>(kit));
    }

    private static void notifyStepListeners(int steps) {
        mainHandler().post(() -> {
            Value v = new Value(steps / 10000f, String.valueOf(steps), "", null);
            for (WeakReference<Kit> ref : PENDING_STEP_KITS) {
                Kit k = ref.get();
                PENDING_STEP_KITS.remove(ref);
                if (k != null && k.isAttachedToWindow()) k.set(v);
            }
            for (WeakReference<Runnable> ref : STEP_LISTENERS) {
                Runnable r = ref.get();
                if (r == null) STEP_LISTENERS.remove(ref);
                else {
                    try { r.run(); } catch (Throwable ignored) { }
                }
            }
        });
    }

    static String steps(Context context) {
        StepData data = readStepData(context);
        return data == null ? null : data.display;
    }

    /**
     * Reads daily steps from Mi Fitness / Mi Health (both CN com.mi.health.provider.main and
     * Global com.xiaomi.wearable.provider.main), falling back to HyperOS system StepProvider
     * (com.miui.providers.steps/item) and finally a 1-shot hardware TYPE_STEP_COUNTER burst.
     */
    static StepData readStepData(Context context) {
        if (context == null) return null;
        String[] uris = {
                "content://com.mi.health.provider.main/widget/steps/simple",
                "content://com.mi.health.provider.main/activity/steps/brief",
                "content://com.xiaomi.wearable.provider.main/widget/steps/simple",
                "content://com.xiaomi.wearable.provider.main/activity/steps/brief"
        };
        StepData fromHealth = null;
        for (String uri : uris) {
            fromHealth = queryMiHealthSteps(context, uri);
            if (fromHealth != null) break;
        }
        if (fromHealth != null) {
            if (fromHealth.steps > 0) {
                ensureStepBaselineLoaded(context);
                if (STEP_TRACKER.recordExternal(fromHealth.steps, todayDayKey(), currentBootCount(context))) {
                    saveStepBaseline(context);
                }
            }
            int goal = fromHealth.goal > 0 ? fromHealth.goal : queryMiHealthGoal(context);
            return new StepData(fromHealth.steps, goal > 0 ? goal : 10000, fromHealth.display);
        }
        int systemSteps = stepsFromSystemProvider(context);
        if (systemSteps > 0) {
            ensureStepBaselineLoaded(context);
            int today = todayDayKey();
            if (STEP_TRACKER.recordExternal(systemSteps, today, currentBootCount(context))) {
                saveStepBaseline(context);
            }
            int best = Math.max(systemSteps, STEP_TRACKER.cachedFor(today));
            int goal = queryMiHealthGoal(context);
            return new StepData(best, goal > 0 ? goal : 10000, String.valueOf(best));
        }
        // Even if com.miui.providers.steps exists and returns 0 rows (Global ROM / Global Mi Fitness),
        // consult the 1-shot hardware TYPE_STEP_COUNTER burst so hardware steps are never shadowed by 0.
        int sensorSteps = stepsFromHardwareSensor(context);
        if (sensorSteps < 0) {
            sensorSteps = STEP_TRACKER.cachedFor(todayDayKey());
        }
        int best = selectStepCount(systemSteps, sensorSteps, sensorBurstActive);
        if (best >= 0) {
            int goal = queryMiHealthGoal(context);
            return new StepData(best, goal > 0 ? goal : 10000, String.valueOf(best));
        }
        return null;
    }

    private static StepData queryMiHealthSteps(Context context, String uriString) {
        try (Cursor c = context.getContentResolver().query(Uri.parse(uriString), null, null, null, null)) {
            if (c == null || !c.moveToFirst()) return null;
            int goal = readIntColumn(c, "goal", -1);
            // Check explicit numeric step columns first (matches KashiKits.steps() for CN & Global schemas).
            int steps = readIntColumn(c, "steps", -1);
            if (steps < 0) steps = readIntColumn(c, "finished", -1);
            if (steps < 0) steps = readIntColumn(c, "step", -1);
            if (steps >= 0) {
                return new StepData(steps, goal, String.valueOf(steps));
            }
            // Widget schema ("code" + "content"): allow code absent, "0", or "200".
            int codeIdx = c.getColumnIndex("code");
            if (codeIdx >= 0) {
                String code = c.getString(codeIdx);
                if (code != null) {
                    String trimmedCode = code.trim();
                    if (!trimmedCode.isEmpty() && !"0".equals(trimmedCode) && !"200".equals(trimmedCode)) {
                        return null;
                    }
                }
            }
            int contentIdx = c.getColumnIndex("content");
            String raw = contentIdx >= 0 ? c.getString(contentIdx) : null;
            if (raw != null && raw.trim().startsWith("{") && goal <= 0) {
                try {
                    int g = new org.json.JSONObject(raw.trim()).optInt("goal", -1);
                    if (g > 0) goal = g;
                } catch (Throwable ignored) { }
            }
            int parsed = parseStepCount(raw);
            if (parsed >= 0) {
                return new StepData(parsed, goal, String.valueOf(parsed));
            }
            if (codeIdx < 0 && c.getColumnCount() > 0) {
                int firstCol = parseStepCount(c.getString(0));
                if (firstCol >= 0) {
                    return new StepData(firstCol, goal, String.valueOf(firstCol));
                }
            }
            return null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static int queryMiHealthGoal(Context context) {
        String[] goalUris = {
                "content://com.mi.health.provider.main/widget/steps/goal",
                "content://com.xiaomi.wearable.provider.main/widget/steps/goal"
        };
        for (String uri : goalUris) {
            try (Cursor c = context.getContentResolver().query(Uri.parse(uri), null, null, null, null)) {
                if (c == null || !c.moveToFirst()) continue;
                int g = readIntColumn(c, "goal", -1);
                if (g > 0) return g;
                int contentIdx = c.getColumnIndex("content");
                if (contentIdx >= 0) {
                    int parsed = parseStepCount(c.getString(contentIdx));
                    if (parsed > 0) return parsed;
                }
            } catch (Throwable ignored) { }
        }
        return -1;
    }

    private static int readIntColumn(Cursor c, String name, int fallback) {
        int idx = c.getColumnIndex(name);
        if (idx < 0 || c.isNull(idx)) return fallback;
        try {
            return c.getInt(idx);
        } catch (Throwable ignored) {
            return parseStepCount(c.getString(idx));
        }
    }

    private static int stepsFromSystemProvider(Context context) {
        Calendar cal = Calendar.getInstance();
        cal.set(Calendar.HOUR_OF_DAY, 0);
        cal.set(Calendar.MINUTE, 0);
        cal.set(Calendar.SECOND, 0);
        cal.set(Calendar.MILLISECOND, 0);
        long midnightMs = cal.getTimeInMillis();
        long midnightSec = midnightMs / 1000L;
        int msTotal = queryStepProviderSum(context, "_begin_time >= ?", new String[] {String.valueOf(midnightMs)});
        if (msTotal > 0) return msTotal;
        int secTotal = queryStepProviderSum(context, "_begin_time >= ? AND _begin_time < 10000000000",
                new String[] {String.valueOf(midnightSec)});
        if (secTotal > 0) return secTotal;
        return msTotal >= 0 ? msTotal : secTotal;
    }

    private static int queryStepProviderSum(Context context, String selection, String[] selectionArgs) {
        try (Cursor c = context.getContentResolver().query(
                Uri.parse("content://com.miui.providers.steps/item"),
                new String[] {"_steps"},
                selection,
                selectionArgs,
                null)) {
            if (c == null) return -1;
            int idx = c.getColumnIndex("_steps");
            if (idx < 0) idx = 0;
            long total = 0;
            while (c.moveToNext()) {
                int v = c.getInt(idx);
                if (v > 0) total += v;
            }
            return (int) Math.min(Integer.MAX_VALUE, total);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /**
     * One-shot hardware TYPE_STEP_COUNTER burst sampler (zero persistent listener / zero Doze drain).
     * Registers with 0ms latency so Android immediately delivers the cached hardware counter, updates
     * the tracker, unregisters immediately (with a 3s timeout failsafe), and notifies waiting kits.
     */
    private static int stepsFromHardwareSensor(Context context) {
        try {
            ensureStepBaselineLoaded(context);
            ensureDateChangeReceiver(context);
            int todayKey = todayDayKey();
            long nowMs = android.os.SystemClock.elapsedRealtime();
            int cached = STEP_TRACKER.cachedFor(todayKey);
            if (isValidDayKey(todayKey)
                    && !isStepSensorInCooldown(nowMs, lastSensorFailureElapsedMs, SENSOR_FAILURE_COOLDOWN_MS)
                    && STEP_TRACKER.isStale(todayKey, nowMs, SENSOR_REFRESH_INTERVAL_MS)) {
                requestOneShotStepSample(context, false);
            }
            return cached;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static void requestOneShotStepSample(Context context, boolean rolloverOnTimeout) {
        if (sensorBurstActive || context == null) return;
        if (!rolloverOnTimeout && isStepSensorInCooldown(
                android.os.SystemClock.elapsedRealtime(), lastSensorFailureElapsedMs, SENSOR_FAILURE_COOLDOWN_MS)) {
            return;
        }
        final Context app = context.getApplicationContext() != null ? context.getApplicationContext() : context;
        synchronized (STEP_TRACKER) {
            if (sensorBurstActive) return;
            if (!rolloverOnTimeout && isStepSensorInCooldown(
                    android.os.SystemClock.elapsedRealtime(), lastSensorFailureElapsedMs, SENSOR_FAILURE_COOLDOWN_MS)) {
                return;
            }
            android.hardware.SensorManager sm =
                    app.getSystemService(android.hardware.SensorManager.class);
            android.hardware.Sensor stepSensor = sm == null ? null
                    : sm.getDefaultSensor(android.hardware.Sensor.TYPE_STEP_COUNTER);
            if (sm == null || stepSensor == null) {
                lastSensorFailureElapsedMs = android.os.SystemClock.elapsedRealtime();
                if (rolloverOnTimeout) {
                    int day = todayDayKey();
                    if (STEP_TRACKER.rolloverDay(day, currentBootCount(app))) {
                        saveStepBaselineOffMain(app);
                        notifyStepListeners(0);
                    }
                }
                return;
            }
            sensorBurstActive = true;
            final java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean(false);
            final Runnable[] timeoutRef = new Runnable[1];
            final android.hardware.SensorEventListener listener = new android.hardware.SensorEventListener() {
                @Override
                public void onSensorChanged(android.hardware.SensorEvent event) {
                    if (event == null || event.values == null || event.values.length == 0) return;
                    if (!done.compareAndSet(false, true)) return;
                    try { sm.unregisterListener(this); } catch (Throwable ignored) { }
                    if (timeoutRef[0] != null) mainHandler().removeCallbacks(timeoutRef[0]);
                    sensorBurstActive = false;
                    float rawFloat = event.values[0];
                    if (!Float.isFinite(rawFloat) || rawFloat < 0f) return;
                    long raw = Math.round(rawFloat);
                    int day = todayDayKey();
                    if (!isValidDayKey(day)) return;
                    int prev = STEP_TRACKER.cachedFor(day);
                    int updated = STEP_TRACKER.record(raw, day, bootDayKey(), currentBootCount(app),
                            android.os.SystemClock.elapsedRealtime());
                    if (updated >= 0) {
                        lastSensorFailureElapsedMs = Long.MIN_VALUE;
                        saveStepBaselineOffMain(app);
                        if (updated != prev || !PENDING_STEP_KITS.isEmpty()) {
                            notifyStepListeners(updated);
                        }
                    }
                }

                @Override
                public void onAccuracyChanged(android.hardware.Sensor sensor, int accuracy) { }
            };
            Runnable timeout = () -> {
                if (done.compareAndSet(false, true)) {
                    try { sm.unregisterListener(listener); } catch (Throwable ignored) { }
                    sensorBurstActive = false;
                    lastSensorFailureElapsedMs = android.os.SystemClock.elapsedRealtime();
                    int day = todayDayKey();
                    if (rolloverOnTimeout && STEP_TRACKER.rolloverDay(day, currentBootCount(app))) {
                        saveStepBaselineOffMain(app);
                        notifyStepListeners(0);
                    } else if (!PENDING_STEP_KITS.isEmpty() && STEP_TRACKER.cachedFor(day) < 0) {
                        notifyStepListeners(0);
                    }
                }
            };
            timeoutRef[0] = timeout;
            boolean ok = false;
            try {
                ok = sm.registerListener(listener, stepSensor,
                        android.hardware.SensorManager.SENSOR_DELAY_NORMAL, 0, mainHandler());
            } catch (Throwable ignored) { }
            if (ok) {
                mainHandler().postDelayed(timeout, SENSOR_BURST_TIMEOUT_MS);
            } else {
                done.set(true);
                sensorBurstActive = false;
                lastSensorFailureElapsedMs = android.os.SystemClock.elapsedRealtime();
                if (rolloverOnTimeout) {
                    int day = todayDayKey();
                    if (STEP_TRACKER.rolloverDay(day, currentBootCount(app))) {
                        saveStepBaselineOffMain(app);
                        notifyStepListeners(0);
                    }
                }
            }
        }
    }

    /** Battery of connected earbuds (reads Fast Pair / Mi Buds L/R/Case metadata first, then HFP level). */
    private static Value buds() {
        BudsInfo info = readBudsInfo();
        if (info == null) return new Value(0f, "--", "", "Buds");
        return new Value(info.level / 100f, percent(info.level), "", info.name);
    }

    static int readBudsBattery() {
        BudsInfo info = readBudsInfo();
        return info == null ? -1 : info.level;
    }

    private static final class BudsInfo {
        final int level;
        final String name;

        BudsInfo(int level, String name) {
            this.level = level;
            this.name = name;
        }
    }

    private static BudsInfo readBudsInfo() {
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
            Method meta = btGetMetadata;
            if (meta == null && !btMetadataFailed) {
                try {
                    meta = BluetoothDevice.class.getMethod("getMetadata", int.class);
                    meta.setAccessible(true);
                    btGetMetadata = meta;
                } catch (NoSuchMethodException e) {
                    btMetadataFailed = true;
                }
            }
            Set<BluetoothDevice> bonded = adapter.getBondedDevices();
            if (bonded != null) {
                for (BluetoothDevice d : bonded) {
                    if (d == null || !Boolean.TRUE.equals(connected.invoke(d))) continue;
                    int battery = readBudsMetadataBattery(d, meta);
                    if (battery < 0) {
                        Object batObj = level.invoke(d);
                        if (batObj instanceof Integer && (Integer) batObj >= 0 && (Integer) batObj <= 100) {
                            battery = (Integer) batObj;
                        }
                    }
                    if (battery >= 0) {
                        String name = null;
                        try { name = d.getAlias(); } catch (Throwable ignored) { }
                        if (TextUtils.isEmpty(name)) name = d.getName();
                        return new BudsInfo(battery, TextUtils.isEmpty(name) ? "Buds" : name);
                    }
                }
            }
        } catch (NoSuchMethodException e) {
            btReflectionFailed = true;
        } catch (Throwable ignored) { }
        return null;
    }

    private static int readBudsMetadataBattery(BluetoothDevice device, Method getMetadata) {
        if (getMetadata == null) return -1;
        // Android BluetoothDevice metadata keys: 10 = untethered left, 11 = untethered right, 12 = case.
        int left = parseMetadataPercent(device, getMetadata, 10);
        int right = parseMetadataPercent(device, getMetadata, 11);
        if (left >= 0 && right >= 0) return Math.min(left, right);
        if (left >= 0) return left;
        if (right >= 0) return right;
        return parseMetadataPercent(device, getMetadata, 12);
    }

    private static int parseMetadataPercent(BluetoothDevice device, Method getMetadata, int key) {
        try {
            Object raw = getMetadata.invoke(device, key);
            if (!(raw instanceof byte[]) || ((byte[]) raw).length == 0) return -1;
            int val = Integer.parseInt(new String((byte[]) raw, java.nio.charset.StandardCharsets.UTF_8).trim());
            return val >= 0 && val <= 100 ? val : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    /** Xiaomi Weather's provider: merges actualWeatherData/1, hourlyData/1, and weather fallback. */
    static final class Weather {
        String temp, description;
        int tempValue, low = Integer.MIN_VALUE, high = Integer.MIN_VALUE, uv = -1, aqi = -1;
        long sunrise = -1, sunset = -1;

        static Weather read(Context context) {
            if (context == null) return null;
            Weather w = new Weather();
            boolean any = false;
            String[] uris = {
                    "content://weather/actualWeatherData/1",
                    "content://weather/hourlyData/1",
                    "content://weather/weather"
            };
            for (String u : uris) {
                if (mergeFromUri(context, Uri.parse(u), w)) any = true;
                if (w.temp != null && w.low != Integer.MIN_VALUE && w.high != Integer.MIN_VALUE
                        && w.uv >= 0 && w.aqi >= 0 && w.sunrise >= 0 && w.sunset >= 0
                        && !TextUtils.isEmpty(w.description)) {
                    break;
                }
            }
            if (!any) return null;
            if (w.low == Integer.MIN_VALUE) w.low = w.tempValue;
            if (w.high == Integer.MIN_VALUE) w.high = w.tempValue;
            return w;
        }

        private static boolean mergeFromUri(Context context, Uri uri, Weather w) {
            try (Cursor c = context.getContentResolver().query(uri, null, null, null, null)) {
                if (c == null || !c.moveToFirst()) return false;
                if (w.temp == null) {
                    String t = col(c, "temperature");
                    if (!TextUtils.isEmpty(t)) {
                        String unit = col(c, "temperature_unit");
                        boolean fahrenheit = t.contains("℉") || t.contains("F")
                                || (unit != null && (unit.contains("F") || unit.contains("℉")));
                        w.temp = t.replace("℃", "°").replace("℉", "°F").trim();
                        if (!w.temp.contains("°")) w.temp += fahrenheit ? "°F" : "°";
                        w.tempValue = number(t, 0);
                    }
                }
                if (w.low == Integer.MIN_VALUE) {
                    int lo = number(col(c, "tmplows"), Integer.MIN_VALUE);
                    if (lo != Integer.MIN_VALUE) w.low = lo;
                }
                if (w.high == Integer.MIN_VALUE) {
                    int hi = number(col(c, "tmphighs"), Integer.MIN_VALUE);
                    if (hi != Integer.MIN_VALUE) w.high = hi;
                }
                if (w.uv < 0) w.uv = number(col(c, "ultraviolet"), -1);
                if (w.aqi < 0) w.aqi = number(col(c, "aqilevel"), -1);
                if (w.sunrise < 0) w.sunrise = longNumber(col(c, "sunrise"));
                if (w.sunset < 0) w.sunset = longNumber(col(c, "sunset"));
                if (TextUtils.isEmpty(w.description)) {
                    for (String name : new String[] {"description", "weather_desc", "weathername", "weather"}) {
                        String d = col(c, name);
                        if (!TextUtils.isEmpty(d) && !ONLY_NUM_DASH.matcher(d).matches()) {
                            w.description = d.trim();
                            break;
                        }
                    }
                }
                return true;
            } catch (Throwable ignored) {
                return false;
            }
        }

        private static String col(Cursor c, String name) {
            int i = c.getColumnIndex(name);
            return i < 0 ? null : c.getString(i);
        }

        private static int number(String s, int byDefault) {
            if (TextUtils.isEmpty(s)) return byDefault;
            Matcher m = FIRST_INT.matcher(s);
            if (!m.find()) return byDefault;
            try { return Integer.parseInt(m.group()); }
            catch (NumberFormatException e) { return byDefault; }
        }

        private static long longNumber(String s) {
            try { return TextUtils.isEmpty(s) ? -1 : Long.parseLong(s.trim()); } catch (NumberFormatException e) { return -1; }
        }
    }

    /** One kit: a glass circle (or a glass pill) with a gauge ring, a glyph and the value. */
    static final class Kit extends View {
        final String id;
        private Value value;
        private final Paint glass = new Paint(Paint.ANTI_ALIAS_FLAG), edge = new Paint(Paint.ANTI_ALIAS_FLAG),
                track = new Paint(Paint.ANTI_ALIAS_FLAG), ring = new Paint(Paint.ANTI_ALIAS_FLAG),
                text = new Paint(Paint.ANTI_ALIAS_FLAG), small = new Paint(Paint.ANTI_ALIAS_FLAG),
                glyph = new Paint(Paint.ANTI_ALIAS_FLAG), glyphFill = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final TextPaint workTextPaint = new TextPaint(Paint.ANTI_ALIAS_FLAG);
        private final RectF rect = new RectF(), workRect = new RectF();
        private final Path workPath = new Path(), workPath2 = new Path();
        private final float dp;

        Kit(Context context, String id) {
            super(context);
            this.id = id;
            dp = context.getResources().getDisplayMetrics().density;
            glass.setColor(0x33FFFFFF);
            edge.setColor(0x40FFFFFF);
            edge.setStyle(Paint.Style.STROKE);
            edge.setStrokeWidth(Math.max(1f, 0.8f * dp));
            track.setColor(0x33FFFFFF);
            track.setStyle(Paint.Style.STROKE);
            track.setStrokeWidth(3.5f * dp);
            track.setStrokeCap(Paint.Cap.ROUND);
            ring.setColor(0xF2FFFFFF);
            ring.setStyle(Paint.Style.STROKE);
            ring.setStrokeWidth(3.5f * dp);
            ring.setStrokeCap(Paint.Cap.ROUND);
            text.setColor(0xFFFFFFFF);
            text.setTextAlign(Paint.Align.CENTER);
            text.setTypeface(Typeface.create("sans-serif-medium", Typeface.NORMAL));
            small.setColor(0xB3FFFFFF);
            small.setTextAlign(Paint.Align.CENTER);
            glyph.setColor(0xE6FFFFFF);
            glyph.setStyle(Paint.Style.STROKE);
            glyph.setStrokeWidth(1.6f * dp);
            glyph.setStrokeCap(Paint.Cap.ROUND);
            glyph.setStrokeJoin(Paint.Join.ROUND);
            glyphFill.set(glyph);
            glyphFill.setStyle(Paint.Style.FILL);
            setContentDescription(id);
        }

        void set(Value v) {
            value = v;
            setVisibility(View.VISIBLE);
            invalidate();
        }

        @Override
        protected void onDraw(Canvas canvas) {
            float w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            if (wide(id)) drawWide(canvas, w, h); else drawRound(canvas, Math.min(w, h), (w - Math.min(w, h)) / 2f);
        }

        private void drawRound(Canvas canvas, float s, float left) {
            float cx = left + s / 2f, cy = s / 2f, r = s / 2f - edge.getStrokeWidth();
            if (square) {
                rect.set(cx - r, cy - r, cx + r, cy + r);
                canvas.drawRoundRect(rect, r * 0.55f, r * 0.55f, glass);
                canvas.drawRoundRect(rect, r * 0.55f, r * 0.55f, edge);
            } else {
                canvas.drawCircle(cx, cy, r, glass);
                canvas.drawCircle(cx, cy, r, edge);
            }
            float inset = 6.5f * dp;
            rect.set(cx - r + inset, cy - r + inset, cx + r - inset, cy + r - inset);
            float p = value == null ? 0f : value.progress;
            if (action(id)) {
                if (p > 0.5f) canvas.drawArc(rect, 0, 360, false, ring);
            } else {
                canvas.drawArc(rect, 135, 270, false, track);
                if (p > 0.005f) canvas.drawArc(rect, 135, 270 * p, false, ring);
            }
            String big = value == null ? "--" : value.value;
            String sub = value == null ? "" : value.sub;
            if (action(id)) {
                if (TORCH.equals(id) || DND.equals(id)) {
                    drawGlyph(canvas, cx, cy - 4.5f * dp, 7f * dp);
                    small.setTextSize(8.5f * dp);
                    if (!TextUtils.isEmpty(sub)) canvas.drawText(sub, cx, cy + 15 * dp, small);
                } else {
                    drawGlyph(canvas, cx, cy, 8.5f * dp);
                }
                return;
            }
            boolean glyphOnTop = ALARM.equals(id) || BATTERY.equals(id) || SUN.equals(id) || STEPS.equals(id);
            text.setTextSize((big.length() > 4 ? 11.5f : big.length() > 3 ? 13f : 16f) * dp);
            small.setTextSize(8.5f * dp);
            if (DATE.equals(id)) {
                canvas.drawText(sub, cx, cy - 6 * dp, small);
                text.setTextSize(18f * dp);
                canvas.drawText(big, cx, cy + 13 * dp, text);
                return;
            }
            if (glyphOnTop) {
                drawGlyph(canvas, cx, cy - 8.5f * dp, 5.5f * dp);
                canvas.drawText(big, cx, cy + 11 * dp, text);
            } else {
                canvas.drawText(big, cx, cy + 4 * dp, text);
                if (!TextUtils.isEmpty(sub)) canvas.drawText(sub, cx, cy + 16 * dp, small);
            }
        }

        private void drawWide(Canvas canvas, float w, float h) {
            float stroke = edge.getStrokeWidth();
            rect.set(stroke, stroke, w - stroke, h - stroke);
            float corner = square ? h * 0.28f : h / 2f;
            canvas.drawRoundRect(rect, corner, corner, glass);
            canvas.drawRoundRect(rect, corner, corner, edge);
            // The gauge circle on the left, the name and value on the right.
            float s = h - 12 * dp, cx = 6 * dp + s / 2f, cy = h / 2f;
            workRect.set(cx - s / 2f + 3 * dp, cy - s / 2f + 3 * dp, cx + s / 2f - 3 * dp, cy + s / 2f - 3 * dp);
            canvas.drawArc(workRect, 0, 360, false, track);
            float p = value == null ? 0f : value.progress;
            if (p > 0.005f) canvas.drawArc(workRect, -90, 360 * p, false, ring);
            drawGlyph(canvas, cx, cy, 7f * dp);
            float tx = cx + s / 2f + 8 * dp, avail = Math.max(0f, w - tx - 14 * dp);
            if (avail > 0f) {
                String label = value == null || value.label == null ? (BUDS.equals(id) ? "Buds" : "") : value.label;
                if (value != null && WEATHER.equals(id) && !TextUtils.isEmpty(value.label)) label = value.label;
                small.setTextAlign(Paint.Align.LEFT);
                small.setTextSize(10f * dp);
                text.setTextAlign(Paint.Align.LEFT);
                text.setTextSize(15f * dp);
                if (small.measureText(label) > avail) {
                    workTextPaint.set(small);
                    CharSequence ell = TextUtils.ellipsize(label, workTextPaint, avail, TextUtils.TruncateAt.END);
                    canvas.drawText(ell, 0, ell.length(), tx, cy - 3 * dp, small);
                } else {
                    canvas.drawText(label, tx, cy - 3 * dp, small);
                }
                String big = value == null ? "--" : value.value;
                if (text.measureText(big) > avail) {
                    workTextPaint.set(text);
                    CharSequence ell = TextUtils.ellipsize(big, workTextPaint, avail, TextUtils.TruncateAt.END);
                    canvas.drawText(ell, 0, ell.length(), tx, cy + 15 * dp, text);
                } else {
                    canvas.drawText(big, tx, cy + 15 * dp, text);
                }
                small.setTextAlign(Paint.Align.CENTER);
                text.setTextAlign(Paint.Align.CENTER);
            }
        }

        /** Small line icons drawn in white, so they stay sharp on any wallpaper. */
        private void drawGlyph(Canvas canvas, float cx, float cy, float r) {
            switch (id) {
                case ALARM:
                    canvas.drawCircle(cx, cy, r, glyph);
                    canvas.drawLine(cx, cy, cx, cy - r * 0.6f, glyph);
                    canvas.drawLine(cx, cy, cx + r * 0.45f, cy, glyph);
                    canvas.drawLine(cx - r * 0.9f, cy - r * 1.05f, cx - r * 0.35f, cy - r * 1.35f, glyph);
                    canvas.drawLine(cx + r * 0.9f, cy - r * 1.05f, cx + r * 0.35f, cy - r * 1.35f, glyph);
                    break;
                case BATTERY:
                case DEVICE: {
                    workRect.set(cx - r * 0.55f, cy - r, cx + r * 0.55f, cy + r);
                    canvas.drawRoundRect(workRect, r * 0.2f, r * 0.2f, glyph);
                    float p = value == null ? 0f : value.progress;
                    canvas.drawRect(workRect.left + r * 0.22f, workRect.bottom - r * 0.22f - (workRect.height() - r * 0.44f) * p, workRect.right - r * 0.22f, workRect.bottom - r * 0.22f, glyphFill);
                    break;
                }
                case SUN:
                    workRect.set(cx - r * 0.7f, cy - r * 0.3f, cx + r * 0.7f, cy + r * 1.1f);
                    canvas.drawArc(workRect, 180, 180, false, glyph);
                    canvas.drawLine(cx - r * 1.2f, cy + r * 0.4f, cx + r * 1.2f, cy + r * 0.4f, glyph);
                    canvas.drawLine(cx, cy - r * 0.65f, cx, cy - r * 1.1f, glyph);
                    canvas.drawLine(cx - r * 0.85f, cy - r * 0.35f, cx - r * 1.15f, cy - r * 0.65f, glyph);
                    canvas.drawLine(cx + r * 0.85f, cy - r * 0.35f, cx + r * 1.15f, cy - r * 0.65f, glyph);
                    break;
                case STEPS: {
                    workPath.rewind();
                    workPath.moveTo(cx - r, cy + r * 0.6f);
                    workPath.lineTo(cx - r, cy - r * 0.6f);
                    workPath.lineTo(cx - r * 0.2f, cy - r * 0.6f);
                    workPath.quadTo(cx, cy + r * 0.1f, cx + r, cy + r * 0.25f);
                    workPath.lineTo(cx + r, cy + r * 0.6f);
                    workPath.close();
                    canvas.drawPath(workPath, glyph);
                    break;
                }
                case TIMER: {
                    // An hourglass.
                    workPath.rewind();
                    workPath.moveTo(cx - r * 0.7f, cy - r);
                    workPath.lineTo(cx + r * 0.7f, cy - r);
                    workPath.lineTo(cx - r * 0.7f, cy + r);
                    workPath.lineTo(cx + r * 0.7f, cy + r);
                    workPath.close();
                    canvas.drawPath(workPath, glyph);
                    break;
                }
                case STOPWATCH:
                    canvas.drawCircle(cx, cy + r * 0.15f, r * 0.85f, glyph);
                    canvas.drawLine(cx, cy + r * 0.15f, cx + r * 0.35f, cy - r * 0.25f, glyph);
                    canvas.drawLine(cx - r * 0.3f, cy - r * 1.05f, cx + r * 0.3f, cy - r * 1.05f, glyph);
                    canvas.drawLine(cx, cy - r * 1.05f, cx, cy - r * 0.7f, glyph);
                    break;
                case TORCH: {
                    workPath.rewind();
                    workPath.moveTo(cx - r * 0.6f, cy - r);
                    workPath.lineTo(cx + r * 0.6f, cy - r);
                    workPath.lineTo(cx + r * 0.6f, cy - r * 0.55f);
                    workPath.lineTo(cx + r * 0.3f, cy - r * 0.1f);
                    workPath.lineTo(cx + r * 0.3f, cy + r);
                    workPath.lineTo(cx - r * 0.3f, cy + r);
                    workPath.lineTo(cx - r * 0.3f, cy - r * 0.1f);
                    workPath.lineTo(cx - r * 0.6f, cy - r * 0.55f);
                    workPath.close();
                    canvas.drawPath(workPath, glyph);
                    canvas.drawLine(cx, cy + r * 0.15f, cx, cy + r * 0.45f, glyph);
                    break;
                }
                case DND: {
                    // A crescent moon.
                    workPath.rewind();
                    workPath.addCircle(cx, cy, r, Path.Direction.CW);
                    workPath2.rewind();
                    workPath2.addCircle(cx + r * 0.55f, cy - r * 0.45f, r * 0.85f, Path.Direction.CW);
                    workPath.op(workPath2, Path.Op.DIFFERENCE);
                    canvas.drawPath(workPath, glyph);
                    break;
                }
                case CALC: {
                    workRect.set(cx - r * 0.75f, cy - r, cx + r * 0.75f, cy + r);
                    canvas.drawRoundRect(workRect, r * 0.25f, r * 0.25f, glyph);
                    canvas.drawLine(cx - r * 0.4f, cy - r * 0.55f, cx + r * 0.4f, cy - r * 0.55f, glyph);
                    for (int row = 0; row < 2; row++) for (int col = 0; col < 3; col++) {
                        canvas.drawCircle(cx - r * 0.38f + col * r * 0.38f, cy + r * 0.05f + row * r * 0.45f, r * 0.09f, glyphFill);
                    }
                    break;
                }
                case NOTES: {
                    workRect.set(cx - r * 0.75f, cy - r, cx + r * 0.75f, cy + r);
                    canvas.drawRoundRect(workRect, r * 0.2f, r * 0.2f, glyph);
                    for (int k = 0; k < 3; k++) {
                        float y = cy - r * 0.45f + k * r * 0.45f;
                        canvas.drawLine(cx - r * 0.4f, y, cx + (k == 2 ? r * 0.1f : r * 0.4f), y, glyph);
                    }
                    break;
                }
                case RECORDER: {
                    workRect.set(cx - r * 0.35f, cy - r, cx + r * 0.35f, cy + r * 0.25f);
                    canvas.drawRoundRect(workRect, r * 0.35f, r * 0.35f, glyph);
                    workRect.set(cx - r * 0.7f, cy - r * 0.5f, cx + r * 0.7f, cy + r * 0.6f);
                    canvas.drawArc(workRect, 0, 180, false, glyph);
                    canvas.drawLine(cx, cy + r * 0.6f, cx, cy + r, glyph);
                    break;
                }
                case CALL: {
                    // A phone handset.
                    workPath.rewind();
                    workPath.moveTo(cx - r * 0.75f, cy - r * 0.85f);
                    workPath.quadTo(cx - r * 0.95f, cy + r * 0.2f, cx + r * 0.1f, cy + r * 0.85f);
                    workPath.lineTo(cx + r * 0.45f, cy + r * 0.85f);
                    workPath.lineTo(cx + r * 0.75f, cy + r * 0.45f);
                    workPath.lineTo(cx + r * 0.3f, cy + r * 0.1f);
                    workPath.lineTo(cx + r * 0.05f, cy + r * 0.35f);
                    workPath.quadTo(cx - r * 0.4f, cy, cx - r * 0.3f, cy - r * 0.35f);
                    workPath.lineTo(cx - r * 0.05f, cy - r * 0.55f);
                    workPath.lineTo(cx - r * 0.35f, cy - r);
                    workPath.close();
                    canvas.drawPath(workPath, glyph);
                    break;
                }
                case WEATHER:
                    canvas.drawCircle(cx - r * 0.2f, cy - r * 0.2f, r * 0.5f, glyph);
                    workRect.set(cx - r * 0.5f, cy, cx + r, cy + r * 0.9f);
                    canvas.drawArc(workRect, 180, 180, false, glyph);
                    canvas.drawLine(cx - r * 0.5f, cy + r * 0.9f, cx + r, cy + r * 0.9f, glyph);
                    break;
                case EVENT: {
                    workRect.set(cx - r * 0.85f, cy - r * 0.7f, cx + r * 0.85f, cy + r * 0.85f);
                    canvas.drawRoundRect(workRect, r * 0.2f, r * 0.2f, glyph);
                    canvas.drawLine(cx - r * 0.85f, cy - r * 0.25f, cx + r * 0.85f, cy - r * 0.25f, glyph);
                    canvas.drawLine(cx - r * 0.4f, cy - r, cx - r * 0.4f, cy - r * 0.5f, glyph);
                    canvas.drawLine(cx + r * 0.4f, cy - r, cx + r * 0.4f, cy - r * 0.5f, glyph);
                    break;
                }
                case BUDS:
                    canvas.drawCircle(cx - r * 0.5f, cy - r * 0.35f, r * 0.42f, glyph);
                    canvas.drawLine(cx - r * 0.5f, cy + r * 0.05f, cx - r * 0.5f, cy + r * 0.85f, glyph);
                    canvas.drawCircle(cx + r * 0.5f, cy - r * 0.35f, r * 0.42f, glyph);
                    canvas.drawLine(cx + r * 0.5f, cy + r * 0.05f, cx + r * 0.5f, cy + r * 0.85f, glyph);
                    break;
                default:
                    break;
            }
        }
    }

    /** Reads the stored order from XAod's settings (null-safe). */
    static List<String> stored(SharedPreferences prefs) {
        return order(prefs == null ? null : prefs.getStringSet(Features.AOD_KIT_LIST, null));
    }
}

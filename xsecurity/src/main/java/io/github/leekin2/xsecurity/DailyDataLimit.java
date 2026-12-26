package io.github.leekin2.xsecurity;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.content.ContentResolver;
import android.content.ContentValues;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.content.pm.PackageManager;
import android.database.ContentObserver;
import android.net.ConnectivityManager;
import android.net.Uri;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Toast;
import java.io.File;
import java.lang.reflect.Method;
import java.util.Calendar;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.Consumer;

/**
 * Per-app daily mobile data limit and enhanced daily data usage (from kashi's Security Center V8,
 * written anew as clean hooks).
 *
 * <p>Cross-process ownership (each prefs file has a single writer):
 * <ul>
 *   <li>Main process ({@code com.miui.securitycenter}) owns {@link #PREFS} ({@code mb_}/{@code mode_})
 *       for the App Info UI and notifies {@link #CHANGE_URI} after {@code commit()}.</li>
 *   <li>Persistent {@code .remote} process reads {@link #PREFS} with {@code MODE_MULTI_PROCESS},
 *       owns {@link #STATE} ({@code blocked_}/{@code bg_}/{@code told_}/{@code imported}), checks
 *       today's mobile usage, and enforces limits via MIUI's temp mobile firewall provider (falling
 *       back to {@code netpolicy} background restriction when unavailable).</li>
 * </ul>
 */
final class DailyDataLimit {
    private static final String PREFS = "xsecurity_data_limits";
    private static final String STATE = "xsecurity_data_limit_state";
    private static final String CHANNEL = "xsecurity_data_limit";
    private static final String CHANGE_URI = "content://com.miui.networkassistant.provider/xapps_data_limit";
    private static final String FIREWALL_URI_PREFIX = "content://com.miui.networkassistant.provider/temp_mobile_firewall/";
    private static final String SOURCE_PKG = "com.miui.securitycenter";

    static final int MODE_BLOCK = 0, MODE_NOTIFY = 1, MODE_BOTH = 2;
    static final int BLOCK = 1, LIFT = 2, TELL = 4;

    private static final long CHECK_INTERVAL_MS = 5 * 60_000L;
    private static final long CLOSE_INTERVAL_MS = 60_000L;
    private static final long INITIAL_DELAY_MS = 15_000L;
    private static final long CHANGE_DEBOUNCE_MS = 300L;
    private static final int MAX_LIMIT_MB = 1_000_000;

    private static volatile Handler mainHandler;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean WATCHING = new AtomicBoolean();
    private static final Object SCHED_LOCK = new Object();
    private static Runnable pendingCheck;
    private static int queuedRuns;
    private static volatile Method cachedGetUidPolicy;
    private static volatile Method cachedSetUidPolicy;

    private DailyDataLimit() { }

    static void hookEnhancedDailyData(Hooks hooks, ClassLoader loader, boolean runMonitor) {
        try {
            if (!Features.allowTelephony()) return;
            // Disable MiSIM virtual-SIM override so daily data-limit & plan controls stay visible on non-CN SIMs.
            try {
                Class<?> miSim = Class.forName("com.miui.networkassistant.utils.MiSimUtil", false, loader);
                for (Method m : miSim.getDeclaredMethods()) {
                    if ("isMiSimEnable".equals(m.getName()) && m.getReturnType() == boolean.class) {
                        hooks.constant(m, false);
                        hooks.deoptimize(m);
                    }
                }
            } catch (Throwable ignored) { }
            hookHourlyBuckets(hooks, loader);
            if (runMonitor) {
                whenAppReady(hooks, DailyDataLimit::watch);
            }
        } catch (Throwable ignored) { }
    }

    /** The switch is off in XApps: the .remote process undoes at its start what is still restricted. */
    static void releaseWhenOff(Hooks hooks, String dataDir) {
        try {
            if (dataDir == null || dataDir.isEmpty()) return;
            File prefsDir = new File(dataDir, "shared_prefs");
            if (!new File(prefsDir, STATE + ".xml").exists() && !new File(prefsDir, PREFS + ".xml").exists()) {
                return;
            }
            whenAppReady(hooks, app -> WORKER.execute(() -> releaseAll(app)));
        } catch (Throwable ignored) { }
    }

    static void whenAppReady(Hooks hooks, Consumer<Context> action) {
        try {
            Context app = Features.currentApplication();
            if (app != null) {
                action.accept(appContext(app));
                return;
            }
            AtomicBoolean ran = new AtomicBoolean(false);
            hooks.install(android.app.Application.class.getDeclaredMethod("onCreate"), chain -> {
                Object res = chain.proceed();
                if (ran.compareAndSet(false, true) && chain.getThisObject() instanceof Context ctx) {
                    try {
                        action.accept(appContext(ctx));
                    } catch (Throwable ignored) { }
                }
                return res;
            });
        } catch (Throwable ignored) { }
    }

    static String summary(Context context, String pkg, boolean tr) {
        try {
            if (context == null || pkg == null) return tr ? "Kapalı" : "Off";
            SharedPreferences p = config(context);
            int mb = p.getInt("mb_" + pkg, 0);
            if (mb <= 0) return tr ? "Kapalı" : "Off";
            int mode = p.getInt("mode_" + pkg, MODE_BOTH);
            return mb + " MB · " + modeLabel(mode, tr);
        } catch (Throwable ignored) {
            return tr ? "Kapalı" : "Off";
        }
    }

    static void showDialog(Context context, PackageInfo pkg, boolean tr, Runnable onChanged) {
        try {
            if (context == null || pkg == null || pkg.packageName == null) return;
            if (!Features.allowTelephony(context)) return;
            if (context instanceof android.app.Activity act && (act.isFinishing() || act.isDestroyed())) return;
            SharedPreferences p = config(context);
            String name = pkg.packageName;
            int curMb = p.getInt("mb_" + name, 0);
            int curMode = p.getInt("mode_" + name, MODE_BOTH);

            float dp = context.getResources().getDisplayMetrics().density;
            int pad = Math.round(20 * dp);
            LinearLayout box = new LinearLayout(context);
            box.setOrientation(LinearLayout.VERTICAL);
            box.setPadding(pad, Math.round(12 * dp), pad, Math.round(4 * dp));

            EditText input = new EditText(context);
            input.setInputType(InputType.TYPE_CLASS_NUMBER);
            input.setHint(tr ? "Günlük sınır (MB)" : "Limit in MB");
            if (curMb > 0) input.setText(String.valueOf(curMb));
            box.addView(input);

            RadioGroup group = new RadioGroup(context);
            String[] labels = tr
                    ? new String[] {"Mobil veriyi kapat", "Yalnızca bildir", "Kapat ve bildir"}
                    : new String[] {"Turn off mobile data", "Notify only", "Turn off data and notify"};
            for (int i = 0; i < labels.length; i++) {
                RadioButton rb = new RadioButton(context);
                rb.setId(i);
                rb.setText(labels[i]);
                group.addView(rb);
            }
            group.check(clampMode(curMode));
            box.addView(group);

            AlertDialog.Builder b = new AlertDialog.Builder(context)
                    .setTitle(tr ? "Günlük mobil veri sınırı" : "Daily mobile data limit")
                    .setMessage(tr
                            ? "Uygulama bir günde bu kadar mobil veri kullandığında ne olacağını seçin. Wi-Fi etkilenmez."
                            : "Pick what happens when this app uses this much mobile data in a day. Wi-Fi is not affected.")
                    .setView(box)
                    .setNegativeButton(android.R.string.cancel, null)
                    .setPositiveButton(android.R.string.ok, (d, w) -> {
                        int mb = clampLimitMb(input.getText().toString(), curMb);
                        int mode = clampMode(group.getCheckedRadioButtonId());
                        save(context, name, mb, mode);
                        if (onChanged != null) onChanged.run();
                    });
            if (curMb > 0) {
                b.setNeutralButton(tr ? "Sınırı kaldır" : "Remove limit", (d, w) -> {
                    save(context, name, 0, MODE_BOTH);
                    Toast.makeText(context, tr ? "Veri sınırı kaldırıldı" : "Data limit removed", Toast.LENGTH_SHORT).show();
                    if (onChanged != null) onChanged.run();
                });
            }
            b.show();
        } catch (Throwable ignored) { }
    }

    private static void save(Context context, String pkg, int mb, int mode) {
        try {
            Context app = appContext(context);
            SharedPreferences.Editor ed = config(app).edit();
            if (mb > 0) {
                ed.putInt("mb_" + pkg, mb).putInt("mode_" + pkg, clampMode(mode));
            } else {
                ed.remove("mb_" + pkg).remove("mode_" + pkg);
            }
            ed.commit();
            app.getContentResolver().notifyChange(Uri.parse(CHANGE_URI), null);
        } catch (Throwable ignored) { }
    }

    static int clampLimitMb(String raw, int fallback) {
        if (raw == null) return 0;
        String trimmed = raw.trim();
        if (trimmed.isEmpty()) return 0;
        try {
            long parsed = Long.parseLong(trimmed);
            return parsed <= 0 ? 0 : (int) Math.min(parsed, MAX_LIMIT_MB);
        } catch (NumberFormatException ignored) {
            return Math.max(0, Math.min(fallback, MAX_LIMIT_MB));
        }
    }

    static int clampMode(int mode) {
        return Math.max(MODE_BLOCK, Math.min(MODE_BOTH, mode));
    }

    static String modeLabel(int mode, boolean tr) {
        if (mode == MODE_BLOCK) return tr ? "Engelle" : "Block";
        if (mode == MODE_NOTIFY) return tr ? "Bildir" : "Notify";
        return tr ? "Engelle + bildir" : "Block + notify";
    }

    static int decide(int limitMb, int mode, long used, boolean blocked, boolean toldToday) {
        if (limitMb > 0 && used < 0) return 0;
        boolean over = limitMb > 0 && used >= limitMb * 1024L * 1024L;
        int flags = 0;
        if (over && mode != MODE_NOTIFY) {
            flags |= BLOCK;
        } else if (blocked) {
            flags |= LIFT;
        }
        if (over && mode != MODE_BLOCK && !toldToday) {
            flags |= TELL;
        }
        return flags;
    }

    static boolean closeToLimit(int limitMb, long used, boolean blocked) {
        if (blocked || limitMb <= 0 || used < 0) return false;
        return used >= limitMb * 512L * 1024L;
    }

    static long nextDelayMs(boolean closeToLimit) {
        return closeToLimit ? CLOSE_INTERVAL_MS : CHECK_INTERVAL_MS;
    }

    static String firewallUri(String pkg, int slot) {
        return FIREWALL_URI_PREFIX + slot + "/" + pkg;
    }

    static String toldValue(int dayKey, int mb) {
        return dayKey + ":" + mb;
    }

    private static Context appContext(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static SharedPreferences config(Context context) {
        return appContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    @SuppressWarnings("deprecation")
    private static SharedPreferences configMultiProcess(Context context) {
        return appContext(context).getSharedPreferences(PREFS, Context.MODE_MULTI_PROCESS);
    }

    private static SharedPreferences state(Context context) {
        return appContext(context).getSharedPreferences(STATE, Context.MODE_PRIVATE);
    }

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    private static void watch(Context app) {
        try {
            if (!Features.allowTelephony(app)) return;
            if (!WATCHING.compareAndSet(false, true)) return;
            try {
                app.getContentResolver().registerContentObserver(Uri.parse(CHANGE_URI), false,
                        new ContentObserver(mainHandler()) {
                            @Override
                            public void onChange(boolean selfChange) {
                                schedule(app, CHANGE_DEBOUNCE_MS);
                            }
                        });
            } catch (Throwable ignored) { }
            schedule(app, INITIAL_DELAY_MS);
        } catch (Throwable ignored) { }
    }

    private static void schedule(Context app, long delayMs) {
        try {
            synchronized (SCHED_LOCK) {
                scheduleLocked(app, delayMs);
            }
        } catch (Throwable ignored) { }
    }

    private static void scheduleLocked(Context app, long delayMs) {
        Handler h = mainHandler();
        if (pendingCheck != null) h.removeCallbacks(pendingCheck);
        Runnable r = () -> {
            synchronized (SCHED_LOCK) {
                pendingCheck = null;
                queuedRuns++;
            }
            WORKER.execute(() -> runCheck(app));
        };
        pendingCheck = r;
        h.postDelayed(r, delayMs);
    }

    private static void runCheck(Context app) {
        long nextDelay = -1L;
        try {
            nextDelay = checkAll(app);
        } catch (Throwable ignored) {
        } finally {
            synchronized (SCHED_LOCK) {
                if (queuedRuns > 0) queuedRuns--;
                if (queuedRuns == 0 && pendingCheck == null && nextDelay >= 0L) {
                    scheduleLocked(app, nextDelay);
                }
            }
        }
    }

    private static long checkAll(Context context) {
        boolean hasWork = false;
        boolean anyClose = false;
        try {
            SharedPreferences cfg = configMultiProcess(context);
            SharedPreferences st = state(context);
            int dayKey = todayKey();
            migrateLegacyIfNeeded(cfg, st, dayKey);

            Map<String, ?> cfgAll = cfg.getAll();
            Map<String, ?> stAll = st.getAll();
            Set<String> pkgs = new HashSet<>();
            if (cfgAll != null) {
                for (Map.Entry<String, ?> e : cfgAll.entrySet()) {
                    if (e.getKey().startsWith("mb_") && e.getValue() instanceof Integer mb && mb > 0) {
                        pkgs.add(e.getKey().substring(3));
                    }
                }
            }
            if (stAll != null) {
                for (Map.Entry<String, ?> e : stAll.entrySet()) {
                    String k = e.getKey();
                    if (k.startsWith("blocked_") && Boolean.TRUE.equals(e.getValue())) {
                        pkgs.add(k.substring(8));
                    } else if (k.startsWith("bg_") && Boolean.TRUE.equals(e.getValue())) {
                        pkgs.add(k.substring(3));
                    } else if (k.startsWith("told_")) {
                        pkgs.add(k.substring(5));
                    }
                }
            }
            if (pkgs.isEmpty()) return -1L;

            PackageManager pm = context.getPackageManager();
            if (pm == null) return CHECK_INTERVAL_MS;
            long midnight = todayMidnightMs();
            long now = System.currentTimeMillis();
            NetworkStatsManager nsm = context.getSystemService(NetworkStatsManager.class);
            String dayPrefix = dayKey + ":";

            for (String pkg : pkgs) {
                int limitMb = intFrom(cfgAll, "mb_" + pkg, 0);
                boolean blocked = st.getBoolean("blocked_" + pkg, false);
                boolean hasBg = st.getBoolean("bg_" + pkg, false);
                String told = st.getString("told_" + pkg, null);

                if (limitMb <= 0 && !blocked && !hasBg) {
                    if (told != null) st.edit().remove("told_" + pkg).apply();
                    continue;
                }

                int uid;
                try {
                    uid = pm.getApplicationInfo(pkg, 0).uid;
                } catch (PackageManager.NameNotFoundException uninstalled) {
                    if (blocked) setFirewallRule(context, pkg, false);
                    st.edit().remove("blocked_" + pkg).remove("bg_" + pkg).remove("told_" + pkg).apply();
                    continue;
                } catch (Throwable ignored) {
                    hasWork = true;
                    continue;
                }

                int mode = clampMode(intFrom(cfgAll, "mode_" + pkg, MODE_BOTH));
                long used = limitMb > 0 ? mobileBytesToday(nsm, uid, midnight, now) : -1L;
                String todayTold = limitMb > 0 ? toldValue(dayKey, limitMb) : null;
                boolean toldToday = todayTold != null && todayTold.equals(told);
                int flags = decide(limitMb, mode, used, blocked || hasBg, toldToday);

                boolean nowBlocked = blocked;
                if ((flags & BLOCK) != 0) {
                    nowBlocked = applyBlock(context, st, pkg, uid);
                } else if ((flags & LIFT) != 0) {
                    boolean lifted = liftBlock(context, st, pkg, uid);
                    nowBlocked = !lifted;
                    if (!lifted) hasWork = true;
                }

                boolean nowTold = toldToday;
                if ((flags & TELL) != 0) {
                    notifyLimit(context, pkg, limitMb, nowBlocked);
                    st.edit().putString("told_" + pkg, todayTold).apply();
                    nowTold = true;
                } else if (told != null && (limitMb <= 0 || !told.startsWith(dayPrefix))) {
                    st.edit().remove("told_" + pkg).apply();
                }

                if (limitMb > 0) {
                    hasWork = true;
                    if (closeToLimit(limitMb, used, nowBlocked || (mode == MODE_NOTIFY && nowTold))) {
                        anyClose = true;
                    }
                }
            }
        } catch (Throwable failure) {
            return CHECK_INTERVAL_MS;
        }
        return hasWork ? nextDelayMs(anyClose) : -1L;
    }

    private static void releaseAll(Context context) {
        try {
            SharedPreferences cfg = configMultiProcess(context);
            SharedPreferences st = state(context);
            migrateLegacyIfNeeded(cfg, st, todayKey());
            Map<String, ?> all = st.getAll();
            if (all == null || all.isEmpty()) return;

            Set<String> pkgs = new HashSet<>();
            SharedPreferences.Editor clean = st.edit();
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("blocked_")) {
                    if (Boolean.TRUE.equals(e.getValue())) pkgs.add(k.substring(8));
                    else clean.remove(k);
                } else if (k.startsWith("bg_")) {
                    if (Boolean.TRUE.equals(e.getValue())) pkgs.add(k.substring(3));
                    else clean.remove(k);
                } else if (k.startsWith("told_")) {
                    clean.remove(k);
                }
            }
            clean.apply();

            PackageManager pm = context.getPackageManager();
            if (pm == null) return;
            for (String pkg : pkgs) {
                int uid;
                try {
                    uid = pm.getApplicationInfo(pkg, 0).uid;
                } catch (PackageManager.NameNotFoundException uninstalled) {
                    setFirewallRule(context, pkg, false);
                    st.edit().remove("blocked_" + pkg).remove("bg_" + pkg).apply();
                    continue;
                } catch (Throwable ignored) {
                    continue;
                }
                liftBlock(context, st, pkg, uid);
            }
        } catch (Throwable ignored) { }
    }

    private static void migrateLegacyIfNeeded(SharedPreferences cfg, SharedPreferences st, int dayKey) {
        if (st.getBoolean("imported", false)) return;
        SharedPreferences.Editor ed = st.edit();
        Map<String, ?> all = cfg.getAll();
        if (all != null) {
            for (Map.Entry<String, ?> e : all.entrySet()) {
                String k = e.getKey();
                if (k.startsWith("blocked_") && Boolean.TRUE.equals(e.getValue())) {
                    String pkg = k.substring(8);
                    ed.putBoolean("blocked_" + pkg, true);
                    if (!Boolean.TRUE.equals(all.get("had_bg_restrict_" + pkg))) {
                        ed.putBoolean("bg_" + pkg, true);
                    }
                } else if (k.startsWith("hit_") && e.getValue() instanceof Integer day && day == dayKey) {
                    String pkg = k.substring(4);
                    int mb = intFrom(all, "mb_" + pkg, 0);
                    if (mb > 0) {
                        ed.putString("told_" + pkg, toldValue(dayKey, mb));
                    }
                }
            }
        }
        ed.putBoolean("imported", true).apply();
    }

    private static int intFrom(Map<String, ?> map, String key, int fallback) {
        Object v = map != null ? map.get(key) : null;
        return v instanceof Integer i ? i : fallback;
    }

    @SuppressWarnings("deprecation")
    private static long mobileBytesToday(NetworkStatsManager nsm, int uid, long startMs, long endMs) {
        if (nsm == null) return -1L;
        long total = 0L;
        try (NetworkStats stats = nsm.queryDetailsForUid(ConnectivityManager.TYPE_MOBILE, null, startMs, endMs, uid)) {
            if (stats == null) return -1L;
            NetworkStats.Bucket bucket = new NetworkStats.Bucket();
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket);
                long rx = bucket.getRxBytes();
                long tx = bucket.getTxBytes();
                if (rx > 0) total += rx;
                if (tx > 0) total += tx;
            }
            return total;
        } catch (Throwable ignored) {
            return -1L;
        }
    }

    private static boolean setFirewallRule(Context context, String pkg, boolean block) {
        boolean ok = false;
        ContentResolver cr = context.getContentResolver();
        if (cr == null) return false;
        for (int slot = 0; slot <= 1; slot++) {
            try {
                ContentValues cv = new ContentValues(3);
                cv.put("temp_mobile_rule", block);
                cv.put("temp_mobile_rule_slot", slot);
                cv.put("source_package_name", SOURCE_PKG);
                if (cr.update(Uri.parse(firewallUri(pkg, slot)), cv, null, null) > 0) ok = true;
            } catch (Throwable ignored) { }
        }
        return ok;
    }

    private static boolean applyBlock(Context context, SharedPreferences st, String pkg, int uid) {
        if (setFirewallRule(context, pkg, true)) {
            SharedPreferences.Editor ed = st.edit().putBoolean("blocked_" + pkg, true);
            if (st.getBoolean("bg_" + pkg, false) && clearBgPolicy(context, uid)) {
                ed.remove("bg_" + pkg);
            }
            ed.apply();
            return true;
        }
        int bg = applyBgPolicy(context, uid);
        if (bg < 0) return false;
        SharedPreferences.Editor ed = st.edit().putBoolean("blocked_" + pkg, true);
        if (bg == 1) ed.putBoolean("bg_" + pkg, true);
        ed.apply();
        return true;
    }

    private static boolean liftBlock(Context context, SharedPreferences st, String pkg, int uid) {
        setFirewallRule(context, pkg, false);
        if (st.getBoolean("bg_" + pkg, false) && !clearBgPolicy(context, uid)) {
            return false;
        }
        st.edit().remove("blocked_" + pkg).remove("bg_" + pkg).apply();
        return true;
    }

    /** Returns 1 if we enabled POLICY_REJECT_METERED_BACKGROUND, 0 if already enabled, -1 on failure. */
    private static int applyBgPolicy(Context context, int uid) {
        if (uid <= 0) return -1;
        try {
            Object npm = context.getSystemService("netpolicy");
            if (npm == null) return -1;
            Method[] ms = netPolicyMethods(npm);
            int cur = (Integer) ms[0].invoke(npm, uid);
            if ((cur & 1) != 0) return 0;
            ms[1].invoke(npm, uid, cur | 1);
            return 1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static boolean clearBgPolicy(Context context, int uid) {
        if (uid <= 0) return true;
        try {
            Object npm = context.getSystemService("netpolicy");
            if (npm == null) return false;
            Method[] ms = netPolicyMethods(npm);
            int cur = (Integer) ms[0].invoke(npm, uid);
            if ((cur & 1) != 0) {
                ms[1].invoke(npm, uid, cur & ~1);
            }
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Method[] netPolicyMethods(Object npm) throws NoSuchMethodException {
        Method get = cachedGetUidPolicy;
        Method set = cachedSetUidPolicy;
        if (get == null || set == null) {
            get = npm.getClass().getMethod("getUidPolicy", int.class);
            set = npm.getClass().getMethod("setUidPolicy", int.class, int.class);
            cachedGetUidPolicy = get;
            cachedSetUidPolicy = set;
        }
        return new Method[] {get, set};
    }

    private static void notifyLimit(Context context, String pkg, int mb, boolean blocked) {
        try {
            NotificationManager nm = context.getSystemService(NotificationManager.class);
            if (nm == null) return;
            boolean tr = "tr".equals(Locale.getDefault().getLanguage());
            nm.createNotificationChannel(new NotificationChannel(
                    CHANNEL, tr ? "Uygulama veri sınırları" : "App data limits", NotificationManager.IMPORTANCE_DEFAULT));
            CharSequence label = pkg;
            try { label = context.getPackageManager().getApplicationLabel(context.getPackageManager().getApplicationInfo(pkg, 0)); }
            catch (Throwable ignored) { }
            String title = tr ? "Günlük veri sınırına ulaşıldı" : "Daily data limit reached";
            String body = tr
                    ? (blocked ? label + " günlük " + mb + " MB mobil veri sınırına ulaştı. Gece yarısına kadar kısıtlandı."
                            : label + " bugün " + mb + " MB günlük mobil veri sınırına ulaştı.")
                    : (blocked ? label + " used its " + mb + " MB daily mobile data limit. Restricted until midnight."
                            : label + " used its " + mb + " MB daily mobile data limit today.");
            Notification n = new Notification.Builder(context, CHANNEL)
                    .setSmallIcon(android.R.drawable.stat_sys_warning)
                    .setContentTitle(title)
                    .setContentText(body)
                    .setAutoCancel(true)
                    .build();
            nm.notify(0x58440000 ^ pkg.hashCode(), n);
        } catch (Throwable ignored) { }
    }

    /**
     * Enhances StatisticAppTraffic.buildTrafficListForUid with Android NetworkStatsManager 2-hour
     * bucketing when stock MIUI session stats return empty/zero entries (common on Global/port ROMs).
     */
    @SuppressWarnings("deprecation")
    private static void hookHourlyBuckets(Hooks hooks, ClassLoader loader) {
        try {
            Class<?> stat = Class.forName("com.miui.networkassistant.traffic.statistic.StatisticAppTraffic", false, loader);
            Method build = hourlyMethod(stat);
            Class<?> usageCls = Class.forName("com.miui.networkassistant.model.AppDataUsage", false, loader);
            java.lang.reflect.Constructor<?> newUsage = usageCls.getDeclaredConstructor();
            newUsage.setAccessible(true);
            Method addRx = usageCls.getMethod("addRxBytes", long.class);
            Method addTx = usageCls.getMethod("addTxBytes", long.class);
            Method getTotal = usageCls.getMethod("getTotal");
            java.lang.reflect.Field ctxField = null;
            java.lang.reflect.Field imsiField = null;
            for (java.lang.reflect.Field f : stat.getDeclaredFields()) {
                if (ctxField == null && Context.class.isAssignableFrom(f.getType())) {
                    f.setAccessible(true);
                    ctxField = f;
                } else if (imsiField == null && f.getType() == String.class
                        && "mImsi".equals(f.getName())) {
                    f.setAccessible(true);
                    imsiField = f;
                }
            }
            final java.lang.reflect.Field finalCtxField = ctxField;
            final java.lang.reflect.Field finalImsiField = imsiField;
            hooks.install(build, chain -> {
                Object res = chain.proceed();
                if (!(res instanceof android.util.SparseArray<?> arr) || wholeUser(chain.getArgs())) return res;
                try {
                    // Check mobile [0] and Wi-Fi [1] totals independently so non-zero Wi-Fi traffic
                    // never prevents repairing missing/zero mobile stats (or vice versa).
                    long existingMobile = 0L;
                    long existingWifi = 0L;
                    for (int i = 0; i < arr.size(); i++) {
                        Object val = arr.valueAt(i);
                        if (val instanceof Object[] pair) {
                            if (pair.length > 0 && pair[0] != null) existingMobile += (Long) getTotal.invoke(pair[0]);
                            if (pair.length > 1 && pair[1] != null) existingWifi += (Long) getTotal.invoke(pair[1]);
                        }
                    }
                    if (existingMobile > 0L && existingWifi > 0L) return res;
                    Object self = chain.getThisObject();
                    Context ctx = finalCtxField != null && self != null ? (Context) finalCtxField.get(self) : null;
                    if (ctx == null) {
                        ctx = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
                    }
                    if (ctx == null) return res;
                    NetworkStatsManager nsm = ctx.getSystemService(NetworkStatsManager.class);
                    if (nsm == null) return res;
                    String imsi = null;
                    if (finalImsiField != null && self != null) {
                        Object rawImsi = finalImsiField.get(self);
                        if (rawImsi instanceof String s && !s.isEmpty()) imsi = s;
                    }
                    int uid = (Integer) chain.getArg(0);
                    int count = (Integer) chain.getArg(1);
                    long start = (Long) chain.getArg(2);
                    long end = (Long) chain.getArg(3);
                    long step = (Long) chain.getArg(4);
                    if (step <= 0 || count <= 0 || start >= end) return res;

                    @SuppressWarnings("unchecked")
                    android.util.SparseArray<Object[]> typed = (android.util.SparseArray<Object[]>) arr;
                    if (existingMobile == 0L) {
                        fillBuckets(nsm, ConnectivityManager.TYPE_MOBILE, imsi, uid, start, end, step, count, 0, typed, usageCls, newUsage, addRx, addTx);
                    }
                    if (existingWifi == 0L) {
                        fillBuckets(nsm, ConnectivityManager.TYPE_WIFI, null, uid, start, end, step, count, 1, typed, usageCls, newUsage, addRx, addTx);
                    }
                } catch (Throwable ignored) { }
                return res;
            });
            hooks.deoptimize(build);
            for (Method caller : stat.getDeclaredMethods()) {
                if (!java.lang.reflect.Modifier.isAbstract(caller.getModifiers()) && !caller.equals(build)) {
                    hooks.deoptimize(caller);
                }
            }
        } catch (Throwable failure) {
            hooks.error("hourly data usage unavailable", failure);
        }
    }

    /** {@code (uid, count, start, end, step)}; Security 14.2 added a last "whole user" flag. */
    static Method hourlyMethod(Class<?> stat) throws NoSuchMethodException {
        String name = "buildTrafficListForUid";
        try {
            return stat.getDeclaredMethod(name, int.class, int.class, long.class, long.class, long.class, boolean.class);
        } catch (NoSuchMethodException older) {
            return stat.getDeclaredMethod(name, int.class, int.class, long.class, long.class, long.class);
        }
    }

    /** With the flag set the first argument is a user ID, not an app's UID: the app's own answer stays. */
    static boolean wholeUser(List<?> args) {
        return args.size() > 5 && Boolean.TRUE.equals(args.get(5));
    }

    @SuppressWarnings("deprecation")
    private static void fillBuckets(NetworkStatsManager nsm, int netType, String subscriberId, int uid, long start, long end,
                                    long step, int count, int slot, android.util.SparseArray<Object[]> out,
                                    Class<?> usageCls, java.lang.reflect.Constructor<?> newUsage,
                                    Method addRx, Method addTx) {
        try (NetworkStats stats = nsm.queryDetailsForUid(netType, subscriberId, start, end, uid)) {
            NetworkStats.Bucket b = new NetworkStats.Bucket();
            while (stats.hasNextBucket()) {
                stats.getNextBucket(b);
                long rx = b.getRxBytes();
                long tx = b.getTxBytes();
                if (rx <= 0 && tx <= 0) continue;
                int idx = bucketIndex(b.getStartTimeStamp(), b.getEndTimeStamp(), start, step, count);
                Object[] pair = out.get(idx);
                if (pair == null) {
                    pair = (Object[]) java.lang.reflect.Array.newInstance(usageCls, 2);
                    // Match StatisticAppTraffic.buildNetworkHistory: always populate both mobile [0] and wifi [1] slots.
                    pair[0] = newUsage.newInstance();
                    pair[1] = newUsage.newInstance();
                    out.put(idx, pair);
                }
                if (pair[slot] == null) pair[slot] = newUsage.newInstance();
                addRx.invoke(pair[slot], rx);
                addTx.invoke(pair[slot], tx);
            }
        } catch (Throwable ignored) { }
    }

    static int bucketIndex(long bucketStart, long bucketEnd, long windowStart, long step, int count) {
        if (count <= 1 || step <= 0) return 0;
        long mid = bucketStart + (bucketEnd - bucketStart) / 2L;
        long idx = (mid - windowStart) / step;
        if (idx < 0L) return 0;
        if (idx >= count) return count - 1;
        return (int) idx;
    }

    private static long todayMidnightMs() {
        Calendar c = Calendar.getInstance();
        c.set(Calendar.HOUR_OF_DAY, 0);
        c.set(Calendar.MINUTE, 0);
        c.set(Calendar.SECOND, 0);
        c.set(Calendar.MILLISECOND, 0);
        return c.getTimeInMillis();
    }

    private static int todayKey() {
        Calendar c = Calendar.getInstance();
        return c.get(Calendar.YEAR) * 1000 + c.get(Calendar.DAY_OF_YEAR);
    }
}

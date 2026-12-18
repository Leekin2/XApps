package io.github.leekin2.xsecurity;

import android.app.AlertDialog;
import android.app.Notification;
import android.app.NotificationChannel;
import android.app.NotificationManager;
import android.app.usage.NetworkStats;
import android.app.usage.NetworkStatsManager;
import android.content.Context;
import android.content.SharedPreferences;
import android.content.pm.PackageInfo;
import android.net.ConnectivityManager;
import android.os.Handler;
import android.os.Looper;
import android.text.InputType;
import android.widget.EditText;
import android.widget.LinearLayout;
import android.widget.RadioButton;
import android.widget.RadioGroup;
import android.widget.Toast;
import java.lang.reflect.Method;
import java.util.Calendar;
import java.util.Locale;
import java.util.Map;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Per-app daily mobile data limit and enhanced daily data usage (from kashi's Security Center V8,
 * written anew as clean hooks): lets the user pick a daily MB quota per app in App Info (Block,
 * Notify, or Block + Notify), checks today's mobile usage via NetworkStatsManager, notifies and/or
 * blocks mobile data until midnight, and restores automatically the next day.
 */
final class DailyDataLimit {
    private static final String PREFS = "xsecurity_data_limits";
    private static final String CHANNEL = "xsecurity_data_limit";
    private static final int MODE_BLOCK = 0, MODE_NOTIFY = 1, MODE_BOTH = 2;
    private static final long CHECK_INTERVAL_MS = 5 * 60_000L;
    private static volatile Handler mainHandler;
    private static final ExecutorService WORKER = Executors.newSingleThreadExecutor();
    private static final AtomicBoolean CHECKING = new AtomicBoolean();
    private static final Object LIMIT_LOCK = new Object();
    private static final int MAX_LIMIT_MB = 1_000_000;
    private static volatile boolean monitoring;
    private static volatile Method cachedGetUidPolicy;
    private static volatile Method cachedSetUidPolicy;

    private DailyDataLimit() { }

    static void hookEnhancedDailyData(Hooks hooks, ClassLoader loader, boolean runMonitor) {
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
        if (!runMonitor) return;
        try {
            Context app = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            if (app != null) {
                if (hasAnyLimit(app)) startMonitor(app);
                return;
            }
            final java.util.concurrent.atomic.AtomicBoolean started = new java.util.concurrent.atomic.AtomicBoolean(false);
            hooks.install(android.app.Application.class.getDeclaredMethod("onCreate"), chain -> {
                Object res = chain.proceed();
                if (started.compareAndSet(false, true) && chain.getThisObject() instanceof Context ctx) {
                    if (hasAnyLimit(ctx)) startMonitor(ctx);
                }
                return res;
            });
        } catch (Throwable ignored) { }
    }

    static String summary(Context context, String pkg, boolean tr) {
        if (context == null || pkg == null) return tr ? "Kapalı" : "Off";
        SharedPreferences p = prefs(context);
        int mb = p.getInt("mb_" + pkg, 0);
        if (mb <= 0) return tr ? "Kapalı" : "Off";
        int mode = p.getInt("mode_" + pkg, MODE_BOTH);
        String m = modeLabel(mode, tr);
        return mb + " MB · " + m;
    }

    static void showDialog(Context context, PackageInfo pkg, boolean tr, Runnable onChanged) {
        if (context == null || pkg == null || pkg.packageName == null) return;
        if (!Features.allowTelephony(context)) return;
        if (context instanceof android.app.Activity act && (act.isFinishing() || act.isDestroyed())) return;
        SharedPreferences p = prefs(context);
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
                    int uid = pkg.applicationInfo != null ? pkg.applicationInfo.uid : -1;
                    if (mb <= 0) {
                        clearLimit(context, name, uid);
                    } else {
                        Context app = appContext(context);
                        boolean unblock = false;
                        synchronized (LIMIT_LOCK) {
                            boolean wasBlocked = p.getBoolean("blocked_" + name, false);
                            int mode = clampMode(group.getCheckedRadioButtonId());
                            SharedPreferences.Editor ed = p.edit().putInt("mb_" + name, mb).putInt("mode_" + name, mode)
                                    .remove("hit_" + name);
                            if (wasBlocked) {
                                unblock = uid > 0;
                                if (!unblock) {
                                    ed.remove("blocked_" + name).remove("had_bg_restrict_" + name);
                                }
                            }
                            ed.apply();
                        }
                        if (unblock) {
                            WORKER.execute(() -> {
                                if (setMobileRestricted(app, name, uid, false)) {
                                    synchronized (LIMIT_LOCK) {
                                        prefs(app).edit().remove("blocked_" + name)
                                                .remove("had_bg_restrict_" + name).apply();
                                    }
                                }
                            });
                        }
                        startMonitor(app);
                        if (CHECKING.compareAndSet(false, true)) {
                            WORKER.execute(() -> {
                                try { checkAll(app); }
                                finally { CHECKING.set(false); }
                            });
                        }
                    }
                    if (onChanged != null) onChanged.run();
                });
        if (curMb > 0) {
            b.setNeutralButton(tr ? "Sınırı kaldır" : "Remove limit", (d, w) -> {
                clearLimit(context, name, pkg.applicationInfo != null ? pkg.applicationInfo.uid : -1);
                Toast.makeText(context, tr ? "Veri sınırı kaldırıldı" : "Data limit removed", Toast.LENGTH_SHORT).show();
                if (onChanged != null) onChanged.run();
            });
        }
        try {
            b.show();
        } catch (Throwable ignored) { }
    }

    private static void clearLimit(Context context, String pkg, int uid) {
        Context app = appContext(context);
        boolean unblock;
        synchronized (LIMIT_LOCK) {
            SharedPreferences p = prefs(app);
            unblock = p.getBoolean("blocked_" + pkg, false) && uid > 0;
            SharedPreferences.Editor ed = p.edit().remove("mb_" + pkg).remove("mode_" + pkg)
                    .remove("hit_" + pkg);
            if (!unblock) {
                ed.remove("blocked_" + pkg).remove("had_bg_restrict_" + pkg);
            }
            ed.apply();
        }
        if (unblock) {
            WORKER.execute(() -> {
                if (setMobileRestricted(app, pkg, uid, false)) {
                    synchronized (LIMIT_LOCK) {
                        prefs(app).edit().remove("blocked_" + pkg)
                                .remove("had_bg_restrict_" + pkg).apply();
                    }
                }
            });
        }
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

    private static Context appContext(Context context) {
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    private static SharedPreferences prefs(Context context) {
        return appContext(context).getSharedPreferences(PREFS, Context.MODE_PRIVATE);
    }

    private static boolean hasAnyLimit(Context context) {
        try {
            Map<String, ?> all = prefs(context).getAll();
            if (all == null || all.isEmpty()) return false;
            for (Map.Entry<String, ?> e : all.entrySet()) {
                if (e.getKey().startsWith("mb_") && e.getValue() instanceof Integer && (Integer) e.getValue() > 0) return true;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    private static synchronized void startMonitor(Context context) {
        if (monitoring || !Features.allowTelephony(context)) return;
        Context app = appContext(context);
        if (!hasAnyLimit(app)) return;
        monitoring = true;
        Handler main = mainHandler();
        Runnable tick = new Runnable() {
            @Override public void run() {
                if (!hasAnyLimit(app)) {
                    synchronized (DailyDataLimit.class) { monitoring = false; }
                    return;
                }
                if (CHECKING.compareAndSet(false, true)) {
                    WORKER.execute(() -> {
                        try { checkAll(app); }
                        finally { CHECKING.set(false); }
                    });
                }
                main.postDelayed(this, CHECK_INTERVAL_MS);
            }
        };
        main.postDelayed(tick, 15_000L);
    }

    private static void checkAll(Context context) {
        try {
            SharedPreferences p = prefs(context);
            Map<String, ?> all = p.getAll();
            if (all == null || all.isEmpty()) return;
            // Clean up any orphaned blocked_<pkg> whose limit was removed concurrently or earlier.
            for (Map.Entry<String, ?> e : all.entrySet()) {
                if (!e.getKey().startsWith("blocked_") || !Boolean.TRUE.equals(e.getValue())) continue;
                String pkg = e.getKey().substring(8);
                synchronized (LIMIT_LOCK) {
                    if (p.getInt("mb_" + pkg, 0) > 0) continue;
                    boolean unblocked = true;
                    try {
                        int uid = context.getPackageManager().getApplicationInfo(pkg, 0).uid;
                        if (uid > 0) unblocked = setMobileRestricted(context, pkg, uid, false);
                    } catch (android.content.pm.PackageManager.NameNotFoundException uninstalled) {
                        unblocked = true;
                    } catch (Throwable ignored) {
                        unblocked = false;
                    }
                    if (unblocked) {
                        p.edit().remove("blocked_" + pkg).remove("had_bg_restrict_" + pkg)
                                .remove("hit_" + pkg).apply();
                    }
                }
            }
            long midnight = todayMidnightMs();
            long now = System.currentTimeMillis();
            int dayKey = todayKey();
            NetworkStatsManager nsm = context.getSystemService(NetworkStatsManager.class);
            if (nsm == null) return;
            for (Map.Entry<String, ?> e : all.entrySet()) {
                if (!e.getKey().startsWith("mb_") || !(e.getValue() instanceof Integer)) continue;
                int limitMb = (Integer) e.getValue();
                if (limitMb <= 0) continue;
                String pkg = e.getKey().substring(3);
                int uid;
                try {
                    uid = context.getPackageManager().getApplicationInfo(pkg, 0).uid;
                } catch (android.content.pm.PackageManager.NameNotFoundException uninstalled) {
                    synchronized (LIMIT_LOCK) {
                        p.edit().remove("mb_" + pkg).remove("mode_" + pkg)
                                .remove("hit_" + pkg).remove("blocked_" + pkg).apply();
                    }
                    continue;
                } catch (Throwable t) {
                    continue;
                }
                int hitDay = p.getInt("hit_" + pkg, 0);
                // New day: automatically lift yesterday's mobile block.
                if (hitDay != 0 && hitDay != dayKey) {
                    synchronized (LIMIT_LOCK) {
                        int curHit = p.getInt("hit_" + pkg, 0);
                        if (curHit != 0 && curHit != dayKey) {
                            if (p.getBoolean("blocked_" + pkg, false)) {
                                if (setMobileRestricted(context, pkg, uid, false)) {
                                    p.edit().remove("blocked_" + pkg).remove("had_bg_restrict_" + pkg)
                                            .remove("hit_" + pkg).apply();
                                    hitDay = 0;
                                }
                            } else {
                                p.edit().remove("hit_" + pkg).apply();
                                hitDay = 0;
                            }
                        }
                    }
                }
                if (hitDay == dayKey) continue;
                long usedBytes = mobileBytesToday(nsm, uid, midnight, now);
                if (usedBytes < limitMb * 1024L * 1024L) continue;
                boolean shouldNotify = false;
                boolean blockedNow = false;
                int effectiveLimitMb;
                synchronized (LIMIT_LOCK) {
                    effectiveLimitMb = p.getInt("mb_" + pkg, 0);
                    if (effectiveLimitMb <= 0 || usedBytes < effectiveLimitMb * 1024L * 1024L) continue;
                    if (p.getInt("hit_" + pkg, 0) == dayKey) continue;
                    int mode = p.getInt("mode_" + pkg, MODE_BOTH);
                    boolean wantsBlock = (mode == MODE_BLOCK || mode == MODE_BOTH);
                    SharedPreferences.Editor ed = p.edit();
                    if (wantsBlock) {
                        if (setMobileRestricted(context, pkg, uid, true)) {
                            ed.putBoolean("blocked_" + pkg, true);
                            ed.putInt("hit_" + pkg, dayKey);
                            blockedNow = true;
                        }
                    } else {
                        ed.putInt("hit_" + pkg, dayKey);
                    }
                    ed.apply();
                    shouldNotify = (mode == MODE_NOTIFY || (mode == MODE_BOTH && blockedNow));
                }
                if (shouldNotify) {
                    notifyLimit(context, pkg, effectiveLimitMb, blockedNow);
                }
            }
        } catch (Throwable ignored) { }
    }

    @SuppressWarnings("deprecation")
    private static long mobileBytesToday(NetworkStatsManager nsm, int uid, long startMs, long endMs) {
        long total = 0;
        try (NetworkStats stats = nsm.queryDetailsForUid(ConnectivityManager.TYPE_MOBILE, null, startMs, endMs, uid)) {
            NetworkStats.Bucket bucket = new NetworkStats.Bucket();
            while (stats.hasNextBucket()) {
                stats.getNextBucket(bucket);
                long rx = bucket.getRxBytes();
                long tx = bucket.getTxBytes();
                if (rx > 0) total += rx;
                if (tx > 0) total += tx;
            }
        } catch (Throwable ignored) { }
        return total;
    }

    private static boolean setMobileRestricted(Context context, String pkg, int uid, boolean block) {
        try {
            Object npm = context.getSystemService("netpolicy");
            if (npm == null) return false;
            Method get = cachedGetUidPolicy;
            Method set = cachedSetUidPolicy;
            if (get == null || set == null) {
                get = npm.getClass().getMethod("getUidPolicy", int.class);
                set = npm.getClass().getMethod("setUidPolicy", int.class, int.class);
                cachedGetUidPolicy = get;
                cachedSetUidPolicy = set;
            }
            int cur = (Integer) get.invoke(npm, uid);
            SharedPreferences p = prefs(context);
            // POLICY_REJECT_METERED_BACKGROUND = 1. Preserve any pre-existing user restriction so
            // lifting a daily limit never erases the user's own Android background-data toggle.
            if (block) {
                boolean alreadyRestricted = (cur & 1) != 0;
                if (!p.getBoolean("blocked_" + pkg, false)) {
                    p.edit().putBoolean("had_bg_restrict_" + pkg, alreadyRestricted).apply();
                }
                if (!alreadyRestricted) {
                    set.invoke(npm, uid, cur | 1);
                }
                return true;
            } else {
                boolean hadPrev = p.getBoolean("had_bg_restrict_" + pkg, false);
                if (!hadPrev && (cur & 1) != 0) {
                    set.invoke(npm, uid, cur & ~1);
                }
                return true;
            }
        } catch (Throwable ignored) {
            return false;
        }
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
            Method build = stat.getDeclaredMethod("buildTrafficListForUid", int.class, int.class, long.class, long.class, long.class);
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
                if (!(res instanceof android.util.SparseArray<?> arr)) return res;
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
        } catch (Throwable ignored) { }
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

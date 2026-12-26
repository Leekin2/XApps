package io.github.leekin2.xnotify;

import android.app.Activity;
import android.app.AlertDialog;
import android.app.Application;
import android.app.KeyguardManager;
import android.app.Notification;
import android.app.NotificationManager;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import android.content.res.Configuration;
import android.content.res.TypedArray;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.RectF;
import android.graphics.drawable.BitmapDrawable;
import android.graphics.drawable.ColorDrawable;
import android.graphics.drawable.Drawable;
import android.graphics.drawable.GradientDrawable;
import android.graphics.drawable.Icon;
import android.net.Uri;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.UserHandle;
import android.provider.Settings;
import android.service.notification.StatusBarNotification;
import android.text.Editable;
import android.text.TextWatcher;
import android.util.Log;
import android.util.TypedValue;
import android.view.Gravity;
import android.view.View;
import android.view.ViewGroup;
import android.view.ViewTreeObserver;
import android.view.inputmethod.EditorInfo;
import android.widget.EditText;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.LinearLayout;
import android.widget.Toast;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import io.github.libxposed.api.XposedInterface;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.io.File;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import java.text.DateFormat;
import java.util.ArrayList;
import java.util.Date;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HyperOS cross-device notification sync (com.milink.service) only forwards seven hard-coded
 * Chinese apps, and the CN tablet ROM hides the receiving side entirely. Forward every app's
 * notifications to nearby devices, labelled with the app name, without duplicating apps the
 * tablet already has.
 */
public final class XNotifyModule extends XposedModule {
    private static final String TAG = "XNotify";
    private static final String MILINK = "com.milink.service";
    private static final String PKG = "com.xiaomi.dist.notification.";
    private static final String HANDLER = PKG + "listener.handle.NotificationHandler";
    private static final String NEARBY = PKG + "common.utils.NearbyDeviceHelper";
    private static final String BUILDER = PKG + "listener.handle.NotificationBuilder";
    private static final String APP_PKG_ID = PKG + "handler.utils.AppPkgId";
    private static final String PROCESSOR = PKG + "trans.client.receive.NotificationProcessor";
    private static final String LYRA_DISCOVER = PKG + "discover.LyraDiscover";
    private static final String DIST_FILE_SWITCH_UTIL = "com.xiaomi.dist.file.service.permission.DistFilePermissionSwitchUtil";
    private static final String MIUI_PLUS_CLIENT = "com.miui.circulate.api.protocol.miuiplus.MiuiPlusClient";
    private static final String UI = "com.miui.circulate.world.ui.connectivitysettings.";
    private static final String SYSTEMUI = "com.android.systemui";
    /** Channel milink posts forwarded notifications on. */
    private static final String SYNC_CHANNEL = "ancs_channel";
    private static final int TAG_SEARCH_STRIP = 0x7f0f_5ee4;

    /** Never forwarded: system chrome and the sync stack itself. */
    private static final Set<String> EXCLUDED = Set.of("android", "com.android.systemui", MILINK,
            AppCatalog.SELF, AppCatalog.LEGACY_SELF,
            "com.xiaomi.mi_connect_service", "com.xiaomi.mirror", "com.android.providers.downloads",
            "com.xiaomi.xmsf", "com.miui.securitycenter", "com.android.phone", "com.android.server.telecom");
    /** Ongoing or system-style notifications that would only spam the other device. */
    private static final Set<String> EXCLUDED_CATEGORIES = Set.of(Notification.CATEGORY_PROGRESS,
            Notification.CATEGORY_SERVICE, Notification.CATEGORY_TRANSPORT, Notification.CATEGORY_SYSTEM,
            Notification.CATEGORY_STATUS, Notification.CATEGORY_NAVIGATION, Notification.CATEGORY_STOPWATCH,
            Notification.CATEGORY_LOCATION_SHARING, Notification.CATEGORY_WORKOUT);
    private static final int SKIP_FLAGS = Notification.FLAG_ONGOING_EVENT | Notification.FLAG_FOREGROUND_SERVICE
            | Notification.FLAG_LOCAL_ONLY | Notification.FLAG_NO_CLEAR;

    /** Bounded LRU log-deduplication set to prevent unbounded memory growth over long uptime. */
    private static final Map<String, Boolean> REPORTED = new LinkedHashMap<>(64, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Boolean> eldest) { return size() > 256; }
    };

    private static boolean reportOnce(String key) {
        synchronized (REPORTED) {
            return REPORTED.put(key, Boolean.TRUE) == null;
        }
    }

    /** Bounded map of deviceId -> last successfully sent catalog hash. */
    private static final Map<String, String> SENT_CATALOG = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, String> eldest) { return size() > 16; }
    };
    private static final Map<String, Long> DEFERRED_CATALOG_AT = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > 16; }
    };
    private static final Set<String> IN_FLIGHT_CATALOG = ConcurrentHashMap.newKeySet();

    /** Bounded map of deviceId:method -> last catalog request timestamp (ms). */
    private static final Map<String, Long> REQUESTED_AT = new LinkedHashMap<>(16, 0.75f, true) {
        @Override protected boolean removeEldestEntry(Map.Entry<String, Long> eldest) { return size() > 32; }
    };

    private static final AtomicBoolean HOOKED_SETTINGS = new AtomicBoolean();
    private static final AtomicBoolean HOOKED_SYSTEMUI = new AtomicBoolean();
    private static final AtomicBoolean HOOKED_MILINK = new AtomicBoolean();
    private static final AtomicBoolean WATCHING_PACKAGES = new AtomicBoolean();
    private static final AtomicBoolean FETCHING_ICONS = new AtomicBoolean();
    private static final AtomicBoolean WAKE_DEFERRED = new AtomicBoolean();

    private static volatile boolean catalogReceiveHooked;
    private static volatile String catalog;
    private static volatile String catalogHash;
    private static volatile String icons, iconsFor;
    private static volatile ScheduledExecutorService catalogExecutor;
    private static volatile Method currentAppMethod;
    private static volatile Constructor<StatusBarNotification> sbnCtor;
    private static volatile Method nearbySupportedMethod;
    private static volatile Method transToNearbyMethod;
    private volatile String processName;

    /** Lock-free per-Class reflection caches (auto-collected if a ClassLoader unloads). */
    private static final ClassValue<Optional<Field>> CONTEXT_FIELD_CACHE = new ClassValue<>() {
        @Override
        protected Optional<Field> computeValue(Class<?> type) {
            for (Class<?> c = type; c != null; c = c.getSuperclass()) {
                for (Field f : c.getDeclaredFields()) {
                    if (Context.class.isAssignableFrom(f.getType())) {
                        f.setAccessible(true);
                        return Optional.of(f);
                    }
                }
            }
            return Optional.empty();
        }
    };

    private static final ClassValue<ConcurrentHashMap<String, Optional<Field>>> NAMED_FIELD_CACHE = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<String, Optional<Field>> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    private static final ClassValue<ConcurrentHashMap<String, Method>> NOARG_METHOD_CACHE = new ClassValue<>() {
        @Override
        protected ConcurrentHashMap<String, Method> computeValue(Class<?> type) {
            return new ConcurrentHashMap<>();
        }
    };

    /** Single daemon thread serializes outgoing catalog builds and chunked sends. */
    private static ScheduledExecutorService catalogExecutor() {
        ScheduledExecutorService exec = catalogExecutor;
        if (exec != null) return exec;
        synchronized (XNotifyModule.class) {
            exec = catalogExecutor;
            if (exec == null) {
                exec = Executors.newSingleThreadScheduledExecutor(r -> {
                    Thread t = new Thread(r, "xnotify-catalog");
                    t.setDaemon(true);
                    return t;
                });
                catalogExecutor = exec;
            }
            return exec;
        }
    }

    private static Context currentApplication() {
        try {
            Method m = currentAppMethod;
            if (m == null) {
                m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                currentAppMethod = m;
            }
            return (Context) m.invoke(null);
        } catch (Throwable t) {
            return null;
        }
    }

    private static Context appContext(Context context) {
        if (context == null) return null;
        Context app = context.getApplicationContext();
        return app != null ? app : context;
    }

    // No settings screen: the tablet's own app picker decides what is sent.
    /** Also forward apps the tablet has not chosen. */
    private boolean enabled() { return false; }
    private boolean blocked(String pkg) { return false; }
    /** Forward while the phone is in use too, not only when it is locked. */
    private boolean whileInUse() { return true; }
    /** Skip forwarded copies of apps that are installed on the tablet too. */
    private boolean dedupe() { return true; }

    /** Switches from the settings screen; read when a process starts, so they apply after a restart. */
    private boolean setting(String key) {
        return setting(key, true);
    }

    private boolean setting(String key, boolean byDefault) {
        try {
            SharedPreferences prefs = getRemotePreferences(SettingsActivity.GROUP);
            return prefs == null ? byDefault : prefs.getBoolean(key, byDefault);
        } catch (Throwable t) {
            return byDefault;
        }
    }

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        if (param != null) processName = param.getProcessName();
    }

    private String currentProcess() {
        String p = processName;
        if (p != null) return p;
        try { return Application.getProcessName(); } catch (Throwable ignored) { return null; }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (param == null || !param.isFirstPackage()) return;
        String pkgName = param.getPackageName();
        String proc = currentProcess();
        if ("com.android.settings".equals(pkgName)) {
            if (proc != null && !"com.android.settings".equals(proc)) return;
            if (!HOOKED_SETTINGS.compareAndSet(false, true)) return;
            try {
                boolean aodRows = SettingsEntry.install(this, param.getClassLoader());
                info(aodRows ? "HyperOS Settings: notification and AOD rows" : "HyperOS Settings: notification row");
            }
            catch (Throwable t) { error("HyperOS Settings rows unavailable", t); }
            return;
        }
        if (SYSTEMUI.equals(pkgName)) {
            if (proc != null && !SYSTEMUI.equals(proc)) return;
            if (!HOOKED_SYSTEMUI.compareAndSet(false, true)) return;
            if (setting(SettingsActivity.FORWARD)) {
                try { hookHeadsUp(param.getClassLoader()); } catch (Throwable t) { error("Pop-up hook unavailable", t); }
            }
            if (!setting(SettingsActivity.REPLY)) info("Reply box: switched off in settings");
            else if (xreplyInstalled()) info("Reply box: left to the XReply module, which is still installed");
            else new ReplyHooks(this, false).install(param.getClassLoader());
            if (setting(SettingsActivity.ROUND_CLEAR, false)) {
                try { ShadeOptions.roundClear(this, param.getClassLoader()); }
                catch (Throwable t) { error("Round clear button unavailable", t); }
            }
            if (setting(SettingsActivity.CUSTOM_CARRIER, false)) {
                try {
                    SharedPreferences prefs = getRemotePreferences(SettingsActivity.GROUP);
                    String label = prefs == null ? null : prefs.getString(SettingsActivity.CARRIER_TEXT, "");
                    if (label != null && !label.isBlank()) ShadeOptions.carrier(this, param.getClassLoader(), label.strip());
                } catch (Throwable t) { error("Custom carrier label unavailable", t); }
            }
            if (setting(SettingsActivity.MUSIC_SPECTRUM, false)) {
                try { new MusicSpectrum(this).install(param.getClassLoader()); info("Music island: live spectrum"); }
                catch (Throwable t) { error("Music island spectrum unavailable", t); }
            }
            if (setting(SettingsActivity.CHARGE_ISLAND, false)) {
                try { new ChargeIsland(this).install(param.getClassLoader()); info("Charging island: live power"); }
                catch (Throwable t) { error("Charging island hook unavailable", t); }
            }
            if (setting(SettingsActivity.CLEAR_PARTICLES, false)) {
                try { new ClearParticles(this).install(param.getClassLoader()); info("Clear all dissolves notifications into particles"); }
                catch (Throwable t) { error("Clear-all particle hook unavailable", t); }
            }
            return;
        }
        if (!MILINK.equals(pkgName)) return;
        boolean forwardEnabled = setting(SettingsActivity.FORWARD);
        boolean notifTarget = forwardEnabled && isMilinkTargetProcess(proc);
        boolean distFileTarget = isDistFileTargetProcess(proc);
        boolean remoteControlTarget = shouldHookTabletRemoteControl(proc);
        if (!notifTarget && !distFileTarget && !remoteControlTarget) return;
        if (!HOOKED_MILINK.compareAndSet(false, true)) return;
        ClassLoader loader = param.getClassLoader();
        if (distFileTarget) {
            try { hookDistFileWhitelist(loader); } catch (Throwable t) { error("Distributed files whitelist hook unavailable", t); }
        }
        if (remoteControlTarget) {
            try { hookTabletRemoteControlWhitelist(loader); } catch (Throwable t) { error("Tablet remote control whitelist hook unavailable", t); }
        }
        if (!notifTarget) return;
        boolean crossDevice = proc == null || "com.milink.crossdeviceservice".equals(proc);
        boolean uiProcess = proc == null || "com.milink.service:ui".equals(proc) || MILINK.equals(proc);
        if (crossDevice) {
            try { hookSender(loader); } catch (Throwable t) { error("Sender hook unavailable", t); }
            try { hookReceiver(loader); } catch (Throwable t) { error("Receiver hook unavailable", t); }
            try { hookCatalogRequest(loader); } catch (Throwable t) { error("App list request hook unavailable", t); }
        }
        try { hookDiscovery(loader); } catch (Throwable t) { error("Discovery hook unavailable", t); }
        ApplicationInfo appInfo = param.getApplicationInfo();
        String apkPath = appInfo == null ? null : appInfo.sourceDir;
        String dataDir = appInfo == null ? null : appInfo.dataDir;
        if (uiProcess) {
            try { hookReceiveScreen(loader, apkPath, dataDir); } catch (Throwable t) { error("Receive screen hook unavailable", t); }
        }
        try { hookAppPicker(loader); } catch (Throwable t) { error("App picker hook unavailable", t); }
        if ("com.milink.crossdeviceservice".equals(proc)) sendCatalogSoon(loader);
    }

    /**
     * MiLink spawns unrelated subprocesses (com.xiaomi.vtcamera, :provider, .file, .persistent)
     * that never run notification sync or its settings UI; hook only notification sync and UI processes.
     */
    static boolean isMilinkTargetProcess(String process) {
        return process == null
                || "com.milink.crossdeviceservice".equals(process)
                || "com.milink.service:ui".equals(process)
                || MILINK.equals(process);
    }

    /**
     * Every process hosted by com.milink.service runs MiLinkApplication.onCreate(), which invokes
     * DistFilePermissionSwitchUtil.setDistFilePermissionSwitch(this) and resets supportDistFiles
     * back to false if isDeviceInWhitelist() returns false.
     */
    static boolean isDistFileTargetProcess(String process) {
        return process == null
                || MILINK.equals(process)
                || process.startsWith(MILINK + ":")
                || process.startsWith(MILINK + ".")
                || "com.milink.crossdeviceservice".equals(process)
                || process.startsWith("com.milink.crossdeviceservice.")
                || process.startsWith("com.milink.crossdeviceservice:")
                || "com.xiaomi.vtcamera".equals(process);
    }

    /** Processes that host MiLink's MiuiPlusClient PC/Mac remote-control discovery. */
    static boolean isRemoteControlTargetProcess(String process) {
        return process == null
                || "com.milink.service:ui".equals(process)
                || "com.milink.service:core".equals(process)
                || MILINK.equals(process);
    }

    /** Only unlock MiuiPlusClient's tablet remote-control codename whitelist on tablets. */
    static boolean shouldHookTabletRemoteControl(String process) {
        return DeviceCapabilities.isTablet() && isRemoteControlTargetProcess(process);
    }

    /**
     * MiuiPlusClient.isSupportRemoteControl() gates PC/Mac remote control behind a hard-coded
     * newer-tablet codename list (LIST_DEVICE_REMOTE_CONTROL), excluding older Xiaomi tablets
     * such as Pad 6 / Pad 6 Pro / Pad 6 Max. Unlock it on tablets while leaving NFC_SHARE
     * untouched.
     */
    private void hookTabletRemoteControlWhitelist(ClassLoader loader) throws Exception {
        Class<?> client;
        try {
            // Initialize before hooking static method so ART <clinit> does not overwrite the hook.
            client = Class.forName(MIUI_PLUS_CLIENT, true, loader);
        } catch (ClassNotFoundException missing) {
            return;
        }
        Method check = findRemoteControlSupportMethod(client);
        if (check == null) return;
        hook(check).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> Boolean.TRUE);
        // Deoptimize same-class callers (startDiscovery) so Android 16/17 ART cannot inline
        // private static isSupportRemoteControl().
        for (Method m : client.getDeclaredMethods()) {
            if ("startDiscovery".equals(m.getName())) {
                try { deoptimize(m); } catch (Throwable ignored) { }
            }
        }
        info("Tablet remote control: device whitelist unlocked");
    }

    static Method findRemoteControlSupportMethod(Class<?> client) {
        if (client == null) return null;
        try {
            Method m = client.getDeclaredMethod("isSupportRemoteControl");
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != boolean.class) return null;
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    /**
     * HyperOS 4.1 gates Distributed Files & Distributed Search behind a hard-coded single-device
     * whitelist (SUPPORT_DEVICE_WHITELIST). Lift only the device whitelist while keeping
     * isDistFileDependenceSupported intact so devices lacking SecurityCenter/TrustService support
     * never get a broken toggle.
     */
    private void hookDistFileWhitelist(ClassLoader loader) throws Exception {
        Class<?> util;
        try {
            // Initialize before hooking static method so ART <clinit> does not overwrite the hook.
            util = Class.forName(DIST_FILE_SWITCH_UTIL, true, loader);
        } catch (ClassNotFoundException missing) {
            return;
        }
        Method check = findDistFileWhitelistMethod(util);
        if (check == null) return;
        hook(check).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> Boolean.TRUE);
        // Deoptimize same-class callers so Android 16/17 ART cannot inline isDeviceInWhitelist.
        for (Method m : util.getDeclaredMethods()) {
            String name = m.getName();
            if ("isDistFileEnabled".equals(name)
                    || (m.isSynthetic() && Modifier.isStatic(m.getModifiers())
                    && m.getParameterCount() == 1 && m.getParameterTypes()[0] == Context.class)) {
                try { deoptimize(m); } catch (Throwable ignored) { }
            }
        }
        info("Distributed files: device whitelist unlocked");
    }

    static Method findDistFileWhitelistMethod(Class<?> util) {
        if (util == null) return null;
        try {
            Method m = util.getDeclaredMethod("isDeviceInWhitelist", Context.class);
            if (!Modifier.isStatic(m.getModifiers()) || m.getReturnType() != boolean.class) return null;
            m.setAccessible(true);
            return m;
        } catch (NoSuchMethodException ignored) {
            return null;
        }
    }

    /** Both modules hooking the reply box would apply every change twice. */
    private static boolean xreplyInstalled() {
        // System UI's Application may not exist yet; ask the package manager service directly.
        try {
            Object pm = Class.forName("android.app.ActivityThread").getMethod("getPackageManager").invoke(null);
            if (pm == null) return false;
            Method get = pm.getClass().getMethod("getApplicationInfo", String.class, long.class, int.class);
            return get.invoke(pm, ReplyHooks.XREPLY, 0L, Process.myUid() / 100_000) != null;
        } catch (Throwable t) {
            return false;
        }
    }

    // --- Tablet pop-ups ------------------------------------------------------------------------

    /**
     * HyperOS only pops up (heads-up) notifications of apps on its own whitelist unless the user
     * turns on "Floating notifications" for the channel, which Interconnectivity is not on, so
     * forwarded notifications silently land in the shade. Let them pop up like the original
     * app's would, unless the user switched floating off for Interconnectivity or its channel.
     */
    private void hookHeadsUp(ClassLoader loader) throws Exception {
        Method canFloat = Class.forName("com.miui.systemui.notification.NotificationSettingsManager", false, loader)
                .getDeclaredMethod("canFloat", Context.class, String.class, String.class);
        hook(canFloat).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object allowed = chain.proceed();
            if (Boolean.TRUE.equals(allowed) || !MILINK.equals(chain.getArg(1)) || !SYNC_CHANNEL.equals(chain.getArg(2))) return allowed;
            if (!(chain.getArg(0) instanceof Context context)) return allowed;
            try {
                SharedPreferences prefs = context.getSharedPreferences("app_notification", Context.MODE_PRIVATE);
                // 1 = switched off by the user, 2 = on; absent = HyperOS default (whitelist).
                if (prefs.getInt(MILINK, 0) == 1 || prefs.getInt(MILINK + "_" + SYNC_CHANNEL + "_channel_flag", 0) == 1) return allowed;
                return true;
            } catch (Throwable ignored) {
                return allowed;
            }
        });
        info("Forwarded notifications pop up on screen");
    }

    // --- Tablet settings screen ----------------------------------------------------------------

    /**
     * Open the Receive/Sync notification screen from Settings (the CN tablet only shows Sync),
     * and keep its device list connected: Xiaomi only ever registers the first screen's listener,
     * so on a second visit found phones go to the closed screen and the list stays empty.
     */
    private void hookReceiveScreen(ClassLoader loader, String apkPath, String dataDir) throws Exception {
        Context app = currentApplication();
        String resolvedApkPath = apkPath;
        String resolvedDataDir = dataDir;
        if (app != null && app.getApplicationInfo() != null) {
            if (resolvedApkPath == null || resolvedApkPath.isEmpty()) {
                resolvedApkPath = app.getApplicationInfo().sourceDir;
            }
            if (resolvedDataDir == null || resolvedDataDir.isEmpty()) {
                resolvedDataDir = app.getApplicationInfo().dataDir;
            }
        }
        ReceiveScreenBinding.Resolved binding =
                ReceiveScreenBinding.resolve(loader, resolvedApkPath, resolvedDataDir, app);

        boolean routeHooked = false;
        if (binding != null && binding.routeMethod != null) {
            hook(binding.routeMethod).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                if (reportOnce("route")) {
                    info("Notifications settings opened: routed to the Receive/Sync screen (was " + chain.proceed() + ")");
                }
                return false;
            });
            routeHooked = true;
        } else {
            info("Receive screen route gate not uniquely resolved; keeping GeneralActivity redirect");
        }

        // Whatever path opens Xiaomi's send-only page (Settings, search, an older entry), show
        // the Receive/Sync screen instead.
        boolean redirectHooked = false;
        try {
            Method create = Class.forName(UI + "GeneralActivity", false, loader).getDeclaredMethod("onCreate", Bundle.class);
            hook(create).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Activity activity = chain.getThisObject() instanceof Activity a ? a : null;
                Object result = chain.proceed();
                Intent intent = activity == null ? null : activity.getIntent();
                if (intent != null && "text_pref_key_share_notification".equals(intent.getStringExtra("extra_pref_key"))) {
                    try {
                        info("Send-only notification page opened: switching to the Receive/Sync screen");
                        activity.startActivity(new Intent().setClassName(activity.getPackageName(),
                                UI + "Notification.FeatureNotificationActivity"));
                        activity.finish();
                    } catch (Throwable t) {
                        error("Send-only page redirect failed", t);
                    }
                }
                return result;
            });
            redirectHooked = true;
        } catch (Throwable t) {
            error("Send-only page redirect unavailable", t);
        }

        boolean listHooked = false;
        if (binding != null && binding.hasDeviceListBinding()) {
            Field listenerField = binding.listenerField;
            Method found = binding.foundMethod;
            Method cached = binding.cachedMethod;
            Method onFound = binding.onFoundMethod;
            Method onCached = binding.onCachedMethod;
            hook(binding.registerMethod).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object listener = chain.getArg(0);
                Object owner = chain.getThisObject();
                if (owner == null) return null;
                listenerField.set(owner, listener);
                if (listener != null) {
                    Object rawFound = found.invoke(owner);
                    if (rawFound instanceof List<?> foundList) {
                        for (Object d : snapshotList(foundList)) {
                            if (d != null) {
                                try { onFound.invoke(listener, d); } catch (Throwable ignored) { }
                            }
                        }
                    }
                    Object rawCached = cached.invoke(owner);
                    if (rawCached instanceof List<?> cachedList) {
                        for (Object d : snapshotList(cachedList)) {
                            if (d != null) {
                                try { onCached.invoke(listener, d); } catch (Throwable ignored) { }
                            }
                        }
                    }
                }
                return null;
            });
            listHooked = true;
        } else {
            info("Receive screen device-list binding not uniquely resolved; stock listener kept");
        }

        if (routeHooked || redirectHooked || listHooked) {
            info("Tablet notification screen shows the Receive tab and keeps its device list"
                    + " (route=" + routeHooked + ", redirect=" + redirectHooked + ", list=" + listHooked + ")");
        }
    }

    // --- Discovery -----------------------------------------------------------------------------

    /**
     * Notification sync between Xiaomi devices is only offered when both sides advertise phone
     * screen casting (com.xiaomi.mirror "cast" bit). The CN tablet ROM leaves that bit off, so
     * the tablet never even looks for the phone. The bit has no other role in this check.
     */
    private void hookDiscovery(ClassLoader loader) throws Exception {
        // Initialize before hooking static isCastServiceSupport so ART <clinit>/FixupStaticTrampolines
        // completes first and does not overwrite our static method hook.
        Class<?> lyra = Class.forName(LYRA_DISCOVER, true, loader);
        Method cast = lyra.getDeclaredMethod("isCastServiceSupport", String.class);
        cast.setAccessible(true);
        AtomicBoolean castInited = new AtomicBoolean(!Modifier.isStatic(cast.getModifiers()));
        hook(cast).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            if (castInited.compareAndSet(false, true)) {
                try { chain.proceed(); } catch (Throwable ignored) { }
            }
            return true;
        });
        for (Method m : lyra.getDeclaredMethods()) {
            if (!"isCastServiceSupport".equals(m.getName())
                    && !Modifier.isAbstract(m.getModifiers()) && !Modifier.isNative(m.getModifiers())) {
                try { deoptimize(m); } catch (Throwable ignored) { }
            }
        }
        try { hookDiscoveryChecks(loader); } catch (Throwable t) { error("Discovery checks hook unavailable", t); }
        try { hookDiscoveryStart(loader); } catch (Throwable t) { error("Discovery start hook unavailable", t); }
        info("Notification device discovery no longer requires screen casting");
    }

    private static final ThreadLocal<Boolean> judging = new ThreadLocal<>();

    /**
     * Besides casting, Xiaomi drops a found phone unless its advertised data has the MiLink bit
     * and its build region reads exactly "cn". Some HyperOS 4 CN builds (POCO, ported ROMs) fail
     * one of these although notification sync works. Accept every trusted phone or tablet of
     * the same account, and log what each one advertised so a failing setup can be diagnosed.
     */
    private void hookDiscoveryChecks(ClassLoader loader) throws Exception {
        Method add = null;
        for (Method m : Class.forName(LYRA_DISCOVER, false, loader).getDeclaredMethods())
            if (m.getName().equals("addOrUpdateDevice") && m.getParameterCount() == 2) add = m;
        if (add == null) throw new NoSuchMethodException("addOrUpdateDevice");
        add.setAccessible(true);
        Class<?> networking = Class.forName("com.xiaomi.continuity.networking.NetworkingManager", false, loader);
        Method stringProperty = networking.getMethod("getStringProperty", String.class, int.class);
        @SuppressWarnings({"unchecked", "rawtypes"})
        Object regionType = Enum.valueOf((Class) Class.forName("com.xiaomi.continuity.networking.PropertyType", false, loader), "PropBuildRegion");
        int regionKey = (int) regionType.getClass().getMethod("toInteger").invoke(regionType);

        hook(stringProperty).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object value = chain.proceed();
            if (!Boolean.TRUE.equals(judging.get()) || !Integer.valueOf(regionKey).equals(chain.getArg(1))) return value;
            if (!"cn".equalsIgnoreCase(String.valueOf(value)) && reportOnce("region:" + chain.getArg(0) + ":" + value))
                info("Device " + logId(chain.getArg(0)) + " reports " + regionForLog(value) + ", accepted as cn");
            return "cn";
        });
        hook(add).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object device = chain.getArg(0);
            Object service = chain.getArg(1);
            if (device == null) return chain.proceed();
            int type = callInt(device, "getDeviceType", -1);
            String name = String.valueOf(callString(device, "getDeviceName"));
            Object rawData = service == null ? null : call(service, "getServiceData");
            byte[] data = rawData instanceof byte[] b ? b : null;
            if ((data == null || data.length == 0) && reportOnce("nodata:" + name))
                info("Seen device " + logId(name) + " (type " + type + ") without notification data yet");
            if (data != null && data.length > 0 && reportOnce("data:" + name + ":" + data[0]))
                info("Found device " + logId(name) + " (type " + type + "), notification data flags 0x" + Integer.toHexString(data[0] & 0xff));
            // Phones (1) and tablets (2): the MiLink bit only gates the old screen-cast path.
            if ((type == 1 || type == 2) && data != null && data.length > 0 && (data[0] & 0x10) == 0) data[0] |= 0x10;
            Boolean prev = judging.get();
            judging.set(Boolean.TRUE);
            try { return chain.proceed(); }
            finally { if (prev == null) judging.remove(); else judging.set(prev); }
        });
    }

    private static final ThreadLocal<Boolean> starting = new ThreadLocal<>();

    /**
     * Xiaomi only starts looking for phones when the Xiaomi account region is exactly "cn" and
     * this device's own NotificationTrans data has the sync and casting bits. Accounts from other
     * regions on CN ROMs fail the first check, so the Receive screen never finds anything. Accept
     * them for the discovery start only (cloud server selection keeps the real region), and log
     * each step so a setup that still finds nothing can be diagnosed.
     */
    private void hookDiscoveryStart(ClassLoader loader) throws Exception {
        Class<?> manager = Class.forName(PKG + "discover.NotificationTransDeviceManager", false, loader);
        Class<?> account = Class.forName(PKG + "common.cloud.AccountManager", false, loader);
        Class<?> lyra = Class.forName(LYRA_DISCOVER, false, loader);
        Method start = null;
        for (Method m : manager.getDeclaredMethods())
            if (m.getName().equals("startDiscovery") && m.getParameterCount() == 1) start = m;
        if (start == null) throw new NoSuchMethodException("startDiscovery");
        Method region = account.getDeclaredMethod("getRegion");
        Method local = null;
        for (Method m : lyra.getDeclaredMethods())
            if (m.getName().equals("isLocalServiceDataSupport") && m.getParameterCount() == 1) local = m;
        Method lyraStart = lyra.getDeclaredMethod("startDiscovery");

        hook(start).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Context context = (Context) field(chain.getThisObject(), "mContext");
            int state = context == null ? -2 : Settings.Secure.getInt(
                    context.getContentResolver(), "pref_key_connectivity_service_state", -1);
            if (reportOnce("start:" + state)) info("Looking for devices, connectivity service state " + state);
            Boolean prev = starting.get();
            starting.set(Boolean.TRUE);
            try { return chain.proceed(); }
            finally { if (prev == null) starting.remove(); else starting.set(prev); }
        });
        region.setAccessible(true);
        hook(region).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object value = chain.proceed();
            if (!Boolean.TRUE.equals(starting.get()) || "cn".equalsIgnoreCase(String.valueOf(value))) return value;
            if (reportOnce("account:" + value)) info("Xiaomi account has " + regionForLog(value) + ", accepted as cn for discovery");
            return "cn";
        });
        if (local != null) {
            local.setAccessible(true);
            hook(local).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object supported = chain.proceed();
                if (Boolean.TRUE.equals(supported)) return supported;
                if (reportOnce("local")) info("This device's notification data " + localData(chain.getThisObject(), chain.getArg(0))
                        + " lacks sync support, discovery started anyway");
                return true;
            });
        }
        lyraStart.setAccessible(true);
        hook(lyraStart).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object started = field(chain.getThisObject(), "mHasStarDiscovered");
            if (reportOnce("lyra:" + started)) info("Device scan " + ("true".equals(String.valueOf(started)) ? "running" : "not started"));
            return result;
        });
    }

    static boolean canWakeModuleNow(Context context) {
        return context != null && DeviceCapabilities.isUserUnlocked(context);
    }

    /**
     * Starts XNotify's own process so LSPosed can connect it and offer the System UI scope.
     * Defers during Direct Boot until ACTION_USER_UNLOCKED so the non-directBootAware
     * XposedService provider never triggers "Unknown authority" log noise.
     */
    private void wakeModule(Context context) {
        if (context == null) return;
        if (!canWakeModuleNow(context)) {
            deferWakeUntilUnlocked(context);
            return;
        }
        callWakeProvider(context);
    }

    private void deferWakeUntilUnlocked(Context context) {
        Context app = appContext(context);
        if (app == null || !WAKE_DEFERRED.compareAndSet(false, true)) return;
        AtomicBoolean fired = new AtomicBoolean();
        BroadcastReceiver receiver = new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                if (!Intent.ACTION_USER_UNLOCKED.equals(intent.getAction())) return;
                if (!fired.compareAndSet(false, true)) return;
                try { app.unregisterReceiver(this); } catch (Throwable ignored) { }
                catalogExecutor().schedule(() -> {
                    if (canWakeModuleNow(app)) callWakeProvider(app);
                }, 3, TimeUnit.SECONDS);
            }
        };
        boolean registered = false;
        try {
            app.registerReceiver(receiver, new IntentFilter(Intent.ACTION_USER_UNLOCKED), Context.RECEIVER_NOT_EXPORTED);
            registered = true;
        } catch (Throwable ignored) {
            WAKE_DEFERRED.set(false);
        }
        if (registered && canWakeModuleNow(app) && fired.compareAndSet(false, true)) {
            try { app.unregisterReceiver(receiver); } catch (Throwable ignored) { }
            callWakeProvider(app);
        }
    }

    private void callWakeProvider(Context context) {
        if (!canWakeModuleNow(context)) return;
        try {
            context.getContentResolver().call(Uri.parse("content://io.github.leekin2.xapps.XposedService"), "wake", null, null);
        } catch (Throwable t) {
            if (DeviceCapabilities.isUserUnlocked(context)) {
                info("XApps app not reachable for the scope check: " + t.getMessage());
            }
        }
    }

    private void logLocalData(ClassLoader loader, Context context) {
        if (context == null) return;
        try {
            Object lyra = Class.forName(LYRA_DISCOVER, false, loader).getMethod("getInstance", Context.class).invoke(null, context);
            Object builder = Class.forName("com.xiaomi.continuity.ServiceName$Builder", false, loader).getConstructor().newInstance();
            builder.getClass().getMethod("setName", String.class).invoke(builder, "NotificationTrans");
            info("This device advertises notification data " + localData(lyra, call(builder, "build")));
        } catch (Throwable t) {
            error("Notification data not readable", t);
        }
    }

    /** Hex of the NotificationTrans data this device advertises, for diagnostics. */
    private static String localData(Object lyra, Object serviceName) {
        try {
            Object networking = field(lyra, "mNetworkingManager");
            if (networking == null) return "(no networking)";
            Object me = call(networking, "getLocalDeviceInfo");
            if (me == null) return "(no local device)";
            Object id = call(me, "getDeviceId");
            Object service = null;
            for (Method m : networking.getClass().getMethods()) {
                Class<?>[] params = m.getParameterTypes();
                if (m.getName().equals("getServiceInfo") && params.length == 2
                        && params[0] == String.class
                        && (serviceName == null || params[1].isInstance(serviceName))) {
                    service = m.invoke(networking, id, serviceName);
                    break;
                }
            }
            byte[] data = service == null ? null : (byte[]) call(service, "getServiceData");
            if (data == null || data.length == 0) return "(none)";
            StringBuilder hex = new StringBuilder();
            for (int i = 0; i < Math.min(data.length, 16); i++) hex.append(String.format("%02x", data[i] & 0xff));
            return hex.toString();
        } catch (Throwable t) {
            return "(unreadable: " + t + ")";
        }
    }

    // --- Sending phone -------------------------------------------------------------------------

    private void hookSender(ClassLoader loader) throws Exception {
        Class<?> handler = Class.forName(HANDLER, false, loader);
        Method nearby = Class.forName(NEARBY, false, loader).getDeclaredMethod("isNearbySupported", int.class);
        nearby.setAccessible(true);
        nearbySupportedMethod = nearby;
        Class<?> appPkgId = Class.forName(APP_PKG_ID, false, loader);
        Method miPackages = appPkgId.getDeclaredMethod("getMiPackageList", Context.class);
        Method target = null;
        for (Method m : handler.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("isDeviceSupported") && p.length == 2 && p[0] == StatusBarNotification.class) target = m;
        }
        if (target == null) throw new NoSuchMethodException("isDeviceSupported");
        target.setAccessible(true);
        hook(target).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            if (!(chain.getArg(0) instanceof StatusBarNotification sbn)) return result;
            Object device = chain.getArg(1);
            Object handlerObject = chain.getThisObject();
            Context context = context(handlerObject);
            if (context == null || device == null) return result;
            // Never block notification forwarding with icon rendering or 700 ms part sleeps.
            scheduleCatalogIfNeeded(handlerObject, device, context);
            String pkg = sbn.getPackageName();
            if (pkg == null) return result;
            Object rawListed = miPackages.invoke(null, context);
            boolean isListed = rawListed instanceof List<?> listed && listed.contains(pkg);
            int deviceType = callInt(device, "getDeviceType", -1);
            boolean isNearby = Boolean.TRUE.equals(nearby.invoke(null, deviceType));
            if (Boolean.TRUE.equals(result)) {
                // Only over the direct nearby link: the cloud relay may reject apps outside its
                // list and then drop all of that device's subscriptions.
                return !isListed && (!isNearby || blocked(pkg)) ? Boolean.FALSE : result;
            }
            if (blocked(pkg) || !forwardable(sbn) || callInt(device, "getDeviceSwitch", 0) != 1) return result;
            boolean isSubscribed = subscribed(device, pkg);
            // Listed apps follow the tablet's choice; they only need help when Xiaomi held them
            // back because the phone is in use.
            if (isListed) return whileInUse() && isSubscribed ? Boolean.TRUE : result;
            if (!isSubscribed && !enabled()) return result;
            if (!isNearby) return result;
            if (!whileInUse() && !lockedOrScreenOff(context)) return result;
            return true;
        });
        info("Forwarding the apps chosen on the tablet to nearby devices");
        hookTitleLabel(loader, miPackages);
    }

    /** Non-blocking fast path called from isDeviceSupported: triggers background catalog sync only when needed. */
    private void scheduleCatalogIfNeeded(Object handlerObject, Object device, Context context) {
        try {
            Object rawId = call(device, "getDeviceId");
            if (!(rawId instanceof String deviceId) || deviceId.isEmpty()) return;
            String currentHash = catalogHash;
            if (currentHash != null && currentHash.equals(sentCatalogFor(deviceId))) return;
            Long deferredAt;
            synchronized (DEFERRED_CATALOG_AT) {
                deferredAt = DEFERRED_CATALOG_AT.get(deviceId);
            }
            if (deferredAt != null && System.currentTimeMillis() - deferredAt < 60_000L) return;
            if (!IN_FLIGHT_CATALOG.add(deviceId)) return;
            Context safeContext = appContext(context);
            catalogExecutor().execute(() -> {
                try {
                    maybeSendCatalog(handlerObject, device, safeContext, false, false);
                } catch (Throwable t) {
                    error("App list not sent", t);
                } finally {
                    IN_FLIGHT_CATALOG.remove(deviceId);
                }
            });
        } catch (Throwable ignored) { }
    }

    private static String sentCatalogFor(String deviceId) {
        synchronized (SENT_CATALOG) {
            return SENT_CATALOG.get(deviceId);
        }
    }

    private static String sentCatalogHash(Context context, String deviceId) {
        String mem = sentCatalogFor(deviceId);
        if (mem != null) return mem;
        String disk = AppCatalog.load(context, "sentfor_" + deviceId);
        if (disk != null && !disk.isEmpty()) {
            markCatalogSent(deviceId, disk);
            return disk;
        }
        return null;
    }

    private static void markCatalogSent(String deviceId, String value) {
        synchronized (SENT_CATALOG) {
            SENT_CATALOG.put(deviceId, value);
        }
    }

    private static void clearSentCatalog() {
        synchronized (SENT_CATALOG) {
            SENT_CATALOG.clear();
        }
    }

    /**
     * The receiving tablet may not have the app, so lead the forwarded title with the app name
     * ("WhatsApp: Ahmet"). Only for apps outside Xiaomi's list, which the tablet renders itself.
     */
    private void hookTitleLabel(ClassLoader loader, Method miPackages) throws Exception {
        Method build = null;
        for (Method m : Class.forName(BUILDER, false, loader).getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getName().equals("buildNotificationMessage") && p.length == 4 && p[0] == StatusBarNotification.class) build = m;
        }
        if (build == null) throw new NoSuchMethodException("buildNotificationMessage");
        build.setAccessible(true);
        hook(build).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            StatusBarNotification sbn = chain.getArg(0) instanceof StatusBarNotification s ? s : null;
            Context context = context(chain.getThisObject());
            Notification n = sbn == null ? null : sbn.getNotification();
            if (sbn != null && context != null && n != null && n.extras != null) {
                String pkg = sbn.getPackageName();
                if (pkg != null) {
                    try {
                        Object rawListed = miPackages.invoke(null, context);
                        boolean isListed = rawListed instanceof List<?> listed && listed.contains(pkg);
                        String label = AppCatalog.isSelfPackage(pkg) || isListed ? null : label(context, pkg);
                        CharSequence title = n.extras.getCharSequence(Notification.EXTRA_TITLE);
                        if (label != null && title != null && !title.toString().startsWith(label + ": "))
                            n.extras.putCharSequence(Notification.EXTRA_TITLE, label + ": " + title);
                    } catch (RuntimeException ignored) {
                        // Ignore third-party custom Parcelable unparceling errors in n.extras.
                    }
                }
            }
            return chain.proceed();
        });
    }

    /**
     * Send this phone's app list to a nearby subscribed device when the device has not seen it
     * yet, or when it asks ({@code force}). It travels as a regular notification message from
     * XNotify itself, which the tablet keeps for its app picker instead of showing.
     */
    private void maybeSendCatalog(Object handlerObject, Object device, Context context, boolean force,
            boolean offerIcons) throws Exception {
        if (handlerObject == null || device == null || context == null) return;
        String deviceId = callString(device, "getDeviceId");
        if (deviceId == null || deviceId.isEmpty()) return;
        int deviceSwitch = callInt(device, "getDeviceSwitch", 0);
        if (deviceSwitch != 1) {
            synchronized (DEFERRED_CATALOG_AT) { DEFERRED_CATALOG_AT.put(deviceId, System.currentTimeMillis()); }
            if (reportOnce("switch:" + deviceId + ":" + deviceSwitch))
                info("App list not sent: device " + logId(deviceId) + " has notifications switched off (" + deviceSwitch + ")");
            return;
        }
        Method nearby = nearbySupportedMethod;
        if (nearby == null) {
            nearby = Class.forName(NEARBY, false, handlerObject.getClass().getClassLoader())
                    .getDeclaredMethod("isNearbySupported", int.class);
            nearby.setAccessible(true);
            nearbySupportedMethod = nearby;
        }
        int type = callInt(device, "getDeviceType", -1);
        if (!Boolean.TRUE.equals(nearby.invoke(null, type))) {
            synchronized (DEFERRED_CATALOG_AT) { DEFERRED_CATALOG_AT.put(deviceId, System.currentTimeMillis()); }
            if (reportOnce("nearby:" + deviceId))
                info("App list not sent: device " + logId(deviceId) + " (type " + type + ") is not a nearby device");
            return;
        }
        long now = System.currentTimeMillis();
        // Scanned only at start and after an app is installed, updated or removed.
        String currentCatalog = catalog;
        String currentHash = catalogHash;
        if (currentCatalog == null || currentHash == null) {
            currentCatalog = AppCatalog.build(context);
            currentHash = sha256Prefix(currentCatalog);
            catalog = currentCatalog;
            catalogHash = currentHash;
        }
        // Without an explicit query, only a list the device has not seen yet goes out.
        if (!force && currentHash.equals(sentCatalogHash(context, deviceId))) return;

        Constructor<StatusBarNotification> ctor = sbnCtor;
        if (ctor == null) {
            ctor = StatusBarNotification.class.getDeclaredConstructor(
                    String.class, String.class, int.class, String.class, int.class, int.class, Notification.class,
                    UserHandle.class, String.class, long.class);
            ctor.setAccessible(true);
            sbnCtor = ctor;
        }
        Method send = transToNearbyMethod;
        if (send == null || !send.getDeclaringClass().isInstance(handlerObject)) {
            for (Method m : handlerObject.getClass().getDeclaredMethods()) {
                if (m.getName().equals("transNotificationToNearby") && m.getParameterCount() == 2) {
                    send = m;
                    break;
                }
            }
            if (send == null) throw new NoSuchMethodException("transNotificationToNearby");
            send.setAccessible(true);
            transToNearbyMethod = send;
        }
        // Icons are too big for this link; serve them on Wi-Fi and announce where in the list.
        // Only when the tablet asks, or for a list whose icons were never offered to it.
        String address = null;
        Map<String, String> parsed = AppCatalog.parse(currentCatalog);
        if (offerIcons || !currentHash.equals(AppCatalog.load(context, "iconsfor_" + deviceId))) {
            String currentIcons = icons;
            if (currentIcons == null || !currentCatalog.equals(iconsFor)) {
                currentIcons = AppCatalog.buildIcons(context, parsed.keySet());
                icons = currentIcons;
                iconsFor = currentCatalog;
            }
            address = IconServer.serve(currentIcons);
            if (address != null) AppCatalog.save(context, "iconsfor_" + deviceId, currentHash);
        }
        String payload = (address != null ? AppCatalog.ICON_LINE + "\t" + address + "\n" : "") + currentCatalog;
        // Derive the batch id from the full payload (including any #icons header) so chunk
        // boundaries can never collide across rounds with different headers.
        String batchId = sha256Prefix(payload);
        if (!sendParts(handlerObject, device, send, ctor, context, AppCatalog.MARKER, payload, batchId, now)) {
            return;
        }
        markCatalogSent(deviceId, currentHash);
        AppCatalog.save(context, "sentfor_" + deviceId, currentHash);
        synchronized (DEFERRED_CATALOG_AT) { DEFERRED_CATALOG_AT.remove(deviceId); }
        info("Sent the app list (" + parsed.size() + " apps" + (address != null ? ", icons offered" : "") + ") to device " + logId(deviceId));
    }

    /** Logs get shared in bug reports: tells devices apart without naming them. */
    static String logId(Object nameOrId) {
        return nameOrId == null ? "?" : "#" + sha256Prefix(String.valueOf(nameOrId)).substring(0, 6);
    }

    static String regionForLog(Object region) {
        String text = region == null ? "" : region.toString().trim();
        return text.isEmpty() ? "no region" : "a region other than cn";
    }

    private static String sha256Prefix(String text) {
        try {
            byte[] digest = MessageDigest.getInstance("SHA-256").digest(text.getBytes(StandardCharsets.UTF_8));
            StringBuilder hex = new StringBuilder(16);
            for (int i = 0; i < 8; i++) {
                int b = digest[i] & 0xff;
                hex.append(Character.forDigit(b >>> 4, 16));
                hex.append(Character.forDigit(b & 0x0f, 16));
            }
            return hex.toString();
        } catch (Exception e) {
            return String.format(java.util.Locale.ROOT, "%08x", text.hashCode());
        }
    }

    /**
     * Sends a payload in parts as hidden XNotify messages. The text goes straight into the
     * extras: Notification.Builder cuts content text to about 1 KB.
     */
    private static boolean sendParts(Object handlerObject, Object device, Method send,
            Constructor<StatusBarNotification> ctor, Context context, String kind,
            String payload, String id, long when) throws Exception {
        List<String> parts = AppCatalog.chunks(payload);
        if (parts.isEmpty()) return false;
        for (int i = 0; i < parts.size(); i++) {
            Notification n = new Notification.Builder(context, "xnotify").setContentTitle(AppCatalog.partTitle(kind, i, parts.size(), id))
                    .setSmallIcon(android.R.drawable.stat_notify_more).build();
            n.extras.putCharSequence(Notification.EXTRA_TEXT, parts.get(i));
            // Use the legacy wire package name so 1.0.8 and earlier tablets recognize and hide catalog chunks too.
            StatusBarNotification sbn = ctor.newInstance(AppCatalog.LEGACY_SELF, AppCatalog.LEGACY_SELF, 0x584E + i, "xnotify_" + kind,
                    Process.myUid(), 0, n, Process.myUserHandle(), null, when + i);
            send.invoke(handlerObject, sbn, device);
            try {
                Thread.sleep(700);
            } catch (InterruptedException e) {
                Thread.currentThread().interrupt();
                return false;
            }
        }
        return true;
    }

    /** Right after the sync service starts, offer the app list to every subscribed device. */
    private void sendCatalogSoon(ClassLoader loader) {
        catalogExecutor().schedule(() -> {
            try {
                Context context = currentApplication();
                if (context == null) return;
                Class<?> handler = Class.forName(HANDLER, false, loader);
                Object instance = handler.getMethod("getInstance", Context.class).invoke(null, context);
                if (instance == null) return;
                try { sendCatalogToAll(instance, context); }
                catch (Throwable t) { error("App list not sent at start", t); }
                try { watchPackages(instance, context); }
                catch (Throwable t) { error("Package watcher unavailable", t); }
                try { logLocalData(loader, context); } catch (Throwable ignored) { }
                try { wakeModule(context); } catch (Throwable ignored) { }
            } catch (Throwable t) {
                error("App list not sent at start", t);
            }
        }, 20, TimeUnit.SECONDS);
    }

    /**
     * The tablet asks the phone for its subscriptions whenever the app picker opens or its
     * refresh button is pressed; answer with a fresh app list and icons too.
     */
    private void hookCatalogRequest(ClassLoader loader) throws Exception {
        Class<?> message = Class.forName(PKG + "trans.NotifTransSvcMessage", false, loader);
        Method server = null;
        for (Method m : message.getDeclaredMethods())
            if (m.getName().equals("handleOnServerSubscribe") && m.getParameterCount() == 3) server = m;
        if (server == null) throw new NoSuchMethodException("handleOnServerSubscribe");
        server.setAccessible(true);
        hook(server).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            String deviceId = (String) chain.getArg(0);
            Object entity = chain.getArg(2);
            Object method = entity == null ? null : call(entity, "getMethodName");
            if (deviceId != null && reportOnce("req:" + deviceId + ":" + method)) info("Request '" + method + "' from device " + logId(deviceId));
            if (deviceId != null && ("query".equals(method) || "sub".equals(method))) {
                boolean explicitQuery = "query".equals(method);
                long cooldown = explicitQuery ? 10_000L : 5_000L;
                String reqKey = deviceId + ":" + method;
                long now = System.currentTimeMillis();
                Long last;
                synchronized (REQUESTED_AT) {
                    last = REQUESTED_AT.get(reqKey);
                    if (last == null || now - last > cooldown) {
                        REQUESTED_AT.put(reqKey, now);
                    }
                }
                if (last == null || now - last > cooldown) {
                    catalogExecutor().schedule(() -> {
                        try {
                            Context context = currentApplication();
                            if (context == null) return;
                            Object handlerInstance = Class.forName(HANDLER, false, loader).getMethod("getInstance", Context.class).invoke(null, context);
                            if (handlerInstance == null) return;
                            Object subscriptions = field(handlerInstance, "mSubscriptionManager");
                            if (subscriptions == null) return;
                            List<?> devices = (List<?>) call(subscriptions, "getSubDeviceAppList");
                            boolean known = false;
                            if (devices != null) {
                                for (Object device : new ArrayList<>(devices)) {
                                    if (device != null && deviceId.equals(call(device, "getDeviceId"))) {
                                        known = true;
                                        maybeSendCatalog(handlerInstance, device, context, explicitQuery, explicitQuery);
                                    }
                                }
                            }
                            if (!known) info("App list not sent: device " + logId(deviceId) + " has no subscription on this phone yet");
                        } catch (Throwable t) {
                            error("App list request not answered", t);
                        }
                    }, 1_500, TimeUnit.MILLISECONDS);
                }
            }
            return result;
        });
    }

    private void sendCatalogToAll(Object handlerInstance, Context context) throws Exception {
        Object subscriptions = field(handlerInstance, "mSubscriptionManager");
        if (subscriptions == null) return;
        List<?> devices = (List<?>) call(subscriptions, "getSubDeviceAppList");
        if (devices == null) return;
        for (Object device : new ArrayList<>(devices)) {
            if (device != null) maybeSendCatalog(handlerInstance, device, context, false, false);
        }
    }

    /** Installing, updating or removing an app refreshes the tablet's list within about ten seconds. */
    private void watchPackages(Object handlerInstance, Context context) {
        if (!WATCHING_PACKAGES.compareAndSet(false, true)) return;
        Context appCtx = appContext(context);
        if (appCtx == null) {
            WATCHING_PACKAGES.set(false);
            return;
        }
        Handler main = new Handler(Looper.getMainLooper());
        Runnable refresh = () -> catalogExecutor().execute(() -> {
            try {
                String rebuilt = AppCatalog.build(appCtx);
                if (rebuilt.equals(catalog)) return;
                catalog = rebuilt;
                catalogHash = sha256Prefix(rebuilt);
                icons = null;
                iconsFor = null;
                clearSentCatalog();
                sendCatalogToAll(handlerInstance, appCtx);
            } catch (Throwable t) {
                error("App list refresh failed", t);
            }
        });
        IntentFilter filter = new IntentFilter();
        filter.addAction(Intent.ACTION_PACKAGE_ADDED);
        filter.addAction(Intent.ACTION_PACKAGE_REMOVED);
        filter.addAction(Intent.ACTION_PACKAGE_REPLACED);
        filter.addDataScheme("package");
        appCtx.registerReceiver(new BroadcastReceiver() {
            @Override public void onReceive(Context c, Intent intent) {
                main.removeCallbacks(refresh);
                main.postDelayed(refresh, 10_000);
            }
        }, filter, Context.RECEIVER_NOT_EXPORTED);
    }

    private static boolean subscribed(Object device, String pkg) throws Exception {
        if (device == null || pkg == null) return false;
        Object rawApps = call(device, "getSubscriptionAppInfoList");
        if (!(rawApps instanceof List<?> apps)) return false;
        for (Object app : snapshotList(apps)) {
            if (app != null && pkg.equals(callString(app, "getPackageName"))) return true;
        }
        return false;
    }

    private static boolean forwardable(StatusBarNotification sbn) {
        String pkg = sbn == null ? null : sbn.getPackageName();
        if (pkg == null || EXCLUDED.contains(pkg)) return false;
        Notification n = sbn.getNotification();
        if (n == null || (n.flags & SKIP_FLAGS) != 0 || !sbn.isClearable()) return false;
        if (n.category != null && EXCLUDED_CATEGORIES.contains(n.category)) return false;
        // Media playback controls.
        try {
            return n.extras == null || !n.extras.containsKey(Notification.EXTRA_MEDIA_SESSION);
        } catch (RuntimeException ignored) {
            return true;
        }
    }

    private static boolean lockedOrScreenOff(Context context) {
        KeyguardManager keyguard = context.getSystemService(KeyguardManager.class);
        PowerManager power = context.getSystemService(PowerManager.class);
        return keyguard != null && power != null && (keyguard.isKeyguardLocked() || !power.isInteractive());
    }

    // --- Receiving tablet ----------------------------------------------------------------------

    private void hookReceiver(ClassLoader loader) throws Exception {
        hookCatalogReceive(loader);
        hookReceiveFilter(loader);
        try { hookPresentation(loader); } catch (Throwable t) { error("Notification look hook unavailable", t); }
        info("Accepting forwarded notifications from every app");
    }

    /**
     * The receiving side drops apps it has not subscribed to. Accept every app from a device
     * this one does subscribe to; the listed apps still follow the user's choice, and the
     * same-account check before this one stays in place.
     */
    private void hookReceiveFilter(ClassLoader loader) throws Exception {
        Class<?> processor = Class.forName(PROCESSOR, false, loader);
        // Apps outside Xiaomi's list have no display type and are dropped; show them as plain
        // notifications (type 1, the same as Xiaomi uses for its own apps without mirroring).
        for (Method m : processor.getDeclaredMethods()) {
            if (!m.getName().equals("getNotificationShowType") || m.getReturnType() != int.class) continue;
            m.setAccessible(true);
            hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object type = chain.proceed();
                return Integer.valueOf(-1).equals(type) ? 1 : type;
            });
        }
        Method miPackages = Class.forName(APP_PKG_ID, false, loader).getDeclaredMethod("getMiPackageList", Context.class);
        Method target = processor.getDeclaredMethod("isAppSubscribe", String.class, String.class);
        target.setAccessible(true);
        hook(target).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            String deviceId = (String) chain.getArg(0);
            String pkg = (String) chain.getArg(1);
            if (AppCatalog.isSelfPackage(pkg)) return catalogReceiveHooked;
            if (Boolean.TRUE.equals(result) || !enabled()) return result;
            Object owner = chain.getThisObject();
            Context context = context(owner);
            Object subscriptions = field(owner, "mSubscriptionManager");
            if (context == null || subscriptions == null || deviceId == null || pkg == null) return result;
            if (subscriptions.getClass().getMethod("getSubDeviceApp", String.class).invoke(subscriptions, deviceId) == null)
                return result;
            @SuppressWarnings("unchecked")
            List<String> listed = (List<String>) miPackages.invoke(null, context);
            if (listed != null && listed.contains(pkg)) return result;
            // Installed here too: the app notifies on its own, a forwarded copy would duplicate it.
            if (dedupe() && label(context, pkg) != null) return result;
            return true;
        });
    }

    /** What the tablet is currently showing, so the posted notification can be reshaped. */
    private record Shown(String pkg, String title, String device) { }
    private static final ThreadLocal<Shown> showing = new ThreadLocal<>();

    /**
     * Forwarded apps outside Xiaomi's list look like their own notifications: the app's icon,
     * its own title and text, and the phone's name (any phone or tablet) on the top line.
     * Xiaomi's listed apps (SMS, calls...) keep Xiaomi's layout.
     */
    private void hookPresentation(ClassLoader loader) throws Exception {
        Class<?> controller = Class.forName(PKG + "handler.NotificationController", false, loader);
        Method fromPackage = Class.forName(APP_PKG_ID, false, loader).getDeclaredMethod("fromPackageName", Context.class, String.class);
        Method show = null;
        for (Method m : controller.getDeclaredMethods())
            if (m.getName().equals("showNotification") && m.getParameterCount() == 1) show = m;
        if (show == null) throw new NoSuchMethodException("showNotification");
        hook(show).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object data = chain.getArg(0);
            Context context = context(chain.getThisObject());
            String pkg = data == null ? null : callString(data, "appIdentifier");
            String rawTitle = data == null ? null : callString(data, "title");
            if (AppCatalog.isSelfPackage(pkg) || AppCatalog.isCatalogPartTitle(rawTitle)) return null;
            Object pkgId = (context != null && pkg != null)
                    ? fromPackage.invoke(null, context, pkg) : null;
            boolean unlisted = pkgId instanceof Enum<?> e && "UNKNOWN".equals(e.name());
            if (!unlisted) return chain.proceed();
            Object source = call(data, "sourceDeviceInfo");
            Shown prev = showing.get();
            showing.set(new Shown(pkg, rawTitle, source == null ? null : callString(source, "deviceName")));
            try { return chain.proceed(); }
            finally { if (prev == null) showing.remove(); else showing.set(prev); }
        });
        Method notify = NotificationManager.class.getMethod("notify", String.class, int.class, Notification.class);
        hook(notify).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object[] args = chain.getArgs().toArray();
            if (args[2] instanceof Notification original) {
                String tag = args[0] instanceof String s ? s : null;
                String nTitle = null;
                if (original.extras != null) {
                    try {
                        CharSequence nRawTitle = original.extras.getCharSequence(Notification.EXTRA_TITLE);
                        nTitle = nRawTitle == null ? null : nRawTitle.toString();
                    } catch (RuntimeException ignored) { }
                }
                if (("xnotify_" + AppCatalog.MARKER).equals(tag) || AppCatalog.isCatalogPartTitle(nTitle)) return null;
            }
            Shown shown = showing.get();
            if (shown == null || !(args[2] instanceof Notification original)) return chain.proceed();
            Context context = currentApplication();
            if (context == null) return chain.proceed();
            try {
                Notification.Builder builder = Notification.Builder.recoverBuilder(context, original);
                // The phone leads the title with the app name for older receivers; the icon says it now.
                String title = shown.title();
                String label = appLabel(context, shown.pkg());
                if (title != null && label != null && title.startsWith(label + ": ")) title = title.substring(label.length() + 2);
                // HyperOS hides the sub text on the lock screen, so the source device leads the title.
                CharSequence existingTitle = null;
                if (original.extras != null) {
                    try { existingTitle = original.extras.getCharSequence(Notification.EXTRA_TITLE); }
                    catch (RuntimeException ignored) { }
                }
                if (title != null && existingTitle != null)
                    builder.setContentTitle(shown.device() != null ? shown.device() + " · " + title : title);
                // HyperOS message notifications draw "hyperOs.msgProfile" as the big round icon and the
                // posting app (Interconnectivity) as the small badge, as Xiaomi does for SMS and calls.
                Drawable icon = AppCatalog.icon(context, shown.pkg(), 192);
                if (icon instanceof BitmapDrawable b && b.getBitmap() != null && !b.getBitmap().isRecycled()) {
                    builder.setLargeIcon(Icon.createWithBitmap(b.getBitmap()));
                    Bundle extra = new Bundle();
                    extra.putParcelable("hyperOs.msgProfile", b.getBitmap());
                    builder.addExtras(extra);
                }
                args[2] = builder.build();
                return chain.proceed(args);
            } catch (Throwable t) {
                error("Reshaping forwarded notification failed; showing original", t);
                return chain.proceed();
            }
        });
        info("Forwarded notifications show the app icon and the source device");
    }

    /** App name from this device, else from the cached phone catalogues. */
    private static String appLabel(Context context, String pkg) {
        String own = label(context, pkg);
        if (own != null) return own;
        return AppCatalog.findStoredLabel(context, pkg);
    }

    /** Keep the phone's app list for the picker instead of showing it as a notification. */
    private void hookCatalogReceive(ClassLoader loader) throws Exception {
        Class<?> presenter = Class.forName(PKG + "handler.NotificationPresenter", false, loader);
        Method handle = null;
        for (Method m : presenter.getDeclaredMethods())
            if (m.getName().equals("handleNotification") && m.getParameterCount() == 1) handle = m;
        if (handle == null) throw new NoSuchMethodException("handleNotification");
        hook(handle).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object data = chain.getArg(0);
            if (data == null) return chain.proceed();
            Object rawPkg = call(data, "appIdentifier");
            String pkg = rawPkg instanceof String s ? s : null;
            Object title = call(data, "title");
            String titleStr = title instanceof String s ? s : null;
            boolean selfPkg = AppCatalog.isSelfPackage(pkg);
            boolean catalogTitle = AppCatalog.isCatalogPartTitle(titleStr);
            if (!selfPkg && !catalogTitle) return chain.proceed();
            AppCatalog.PartHeader header = selfPkg && titleStr != null ? AppCatalog.parsePartHeader(titleStr) : null;
            if (header != null && AppCatalog.MARKER.equals(header.kind)) {
                Context context = appContext(context(chain.getThisObject()));
                Object source = call(data, "sourceDeviceInfo");
                String deviceId = source == null ? null : callString(source, "deviceId");
                String payload = callString(data, "message");
                if (context != null && deviceId != null && payload != null) {
                    // Offload part writes (fsync) and PackageManager icon checks off MiLink's handler thread.
                    catalogExecutor().execute(() -> {
                        try {
                            String full = AppCatalog.receivePart(context, deviceId, titleStr, payload);
                            if (full == null) return;
                            String address = AppCatalog.iconAddress(full);
                            Map<String, String> parsed = AppCatalog.parse(full);
                            if (address != null && AppCatalog.missingIcons(context, parsed.keySet())
                                    && FETCHING_ICONS.compareAndSet(false, true)) {
                                Thread fetcher = new Thread(() -> {
                                    try {
                                        String fetched = IconServer.fetch(address);
                                        if (fetched == null) { info("Icons not fetched from the phone"); return; }
                                        int saved = AppCatalog.saveIcons(context, fetched, parsed.keySet());
                                        info("Fetched " + saved + " icons over Wi-Fi");
                                    } catch (Throwable err) {
                                        error("Icon fetch failed", err);
                                    } finally {
                                        FETCHING_ICONS.set(false);
                                    }
                                }, "xnotify-icon-fetch");
                                fetcher.setDaemon(true);
                                fetcher.start();
                            }
                            info("Received the app list of device " + logId(deviceId) + " (" + parsed.size() + " apps)");
                        } catch (Throwable t) {
                            error("Receiving app list failed", t);
                        }
                    });
                }
            }
            return null;
        });
        catalogReceiveHooked = true;
    }

    // --- Tablet app picker ---------------------------------------------------------------------

    /**
     * Xiaomi's per-phone app picker only offers seven Chinese apps. Add every app of that phone
     * (from the list it sent); ticking one subscribes to it through Xiaomi's own mechanism.
     */
    private void hookAppPicker(ClassLoader loader) throws Exception {
        Class<?> fragment = Class.forName(PKG + "setting.SubscriptionAppFragment", false, loader);
        Class<?> boxType = Class.forName(PKG + "setting.preference.SubscriptionCheckBoxPreference", false, loader);
        Method init = fragment.getDeclaredMethod("initPreference");
        Method setup = fragment.getDeclaredMethod("setupCheckBoxPreference", boxType, String.class);
        setup.setAccessible(true);
        init.setAccessible(true);
        hook(init).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object owner = chain.getThisObject();
            if (owner == null) return result;
            Context context = (Context) invoke(owner, "getContext");
            Object device = field(owner, "mDeviceInfo");
            Object sms = invoke(owner, "findPreference", "check_box_pref_key_app_sms");
            if (context == null || device == null || sms == null) {
                info("App picker skipped: context=" + (context != null) + " device=" + (device != null) + " sms=" + (sms != null));
                return result;
            }
            Object group = invoke(sms, "getParent");
            if (group == null) return result;
            @SuppressWarnings("unchecked")
            Map<String, String> wired = (Map<String, String>) field(owner, "mSubscriptionCheckBoxMap");
            String deviceId = callString(device, "getDeviceId");
            Map<String, String> apps = AppCatalog.parse(AppCatalog.load(context, deviceId));
            // Xiaomi fills this comment row only for tablet-to-tablet sync; for a phone it is an empty gap.
            Object comment = invoke(owner, "findPreference", "pref_key_list_comment");
            if (comment != null && callInt(device, "getDeviceType", -1) != 2) invoke(comment, "setVisible", false);
            Object rawActivity = invoke(owner, "getActivity");
            Activity activity = rawActivity instanceof Activity a ? a : null;
            Texts texts = Texts.of(context);
            String info = listInfo(context, texts, deviceId, apps.size());
            if (activity != null && activity.getWindow() != null) {
                activity.getWindow().getDecorView().post(() -> addRefreshIcon(activity, owner, info));
            }
            if (apps.isEmpty()) {
                if (invoke(owner, "findPreference", "xnotify_hint") == null) {
                    Object hint = Class.forName("androidx.preference.Preference", false, loader).getConstructor(Context.class).newInstance(context);
                    invoke(hint, "setKey", "xnotify_hint");
                    invoke(hint, "setTitle", texts.hintTitle);
                    invoke(hint, "setSummary", texts.hintSummary);
                    invoke(hint, "setSelectable", false);
                    addToGroup(group, hint);
                }
                return result;
            }
            // Same icon size as Xiaomi's own rows (Phone, Messaging).
            int iconPx = Math.max(1, Math.round(40 * context.getResources().getDisplayMetrics().density));
            Object ownIcon = invoke(sms, "getIcon");
            if (ownIcon instanceof Drawable d && d.getIntrinsicWidth() > 0) iconPx = d.getIntrinsicWidth();
            final int targetIconPx = iconPx;
            List<Object[]> pendingDecorations = new ArrayList<>();
            for (Map.Entry<String, String> app : apps.entrySet()) {
                String pkg = app.getKey();
                if (wired != null && wired.containsValue(pkg)) continue;
                Object box = boxType.getConstructor(Context.class).newInstance(context);
                invoke(box, "setKey", "xnotify_app_" + pkg);
                invoke(box, "setTitle", app.getValue());
                // Fast memory-only lookup on the UI thread; uncached disk/PM decodes run off-thread.
                Drawable cachedIcon = AppCatalog.cachedIcon(context, pkg, targetIconPx);
                if (cachedIcon != null) invoke(box, "setIcon", cachedIcon);
                invoke(box, "setPersistent", false);
                addToGroup(group, box);
                setup.invoke(owner, box, pkg);
                pendingDecorations.add(new Object[]{new WeakReference<>(box), pkg, Boolean.valueOf(cachedIcon != null)});
            }
            if (!pendingDecorations.isEmpty()) {
                Context safeCtx = appContext(context);
                WeakReference<Activity> actRef = activity == null ? null : new WeakReference<>(activity);
                Handler main = new Handler(Looper.getMainLooper());
                catalogExecutor().execute(() -> {
                    Set<String> installedPkgs = new HashSet<>();
                    try {
                        PackageManager pm = safeCtx == null ? null : safeCtx.getPackageManager();
                        if (pm != null) {
                            List<ApplicationInfo> installed = pm.getInstalledApplications(0);
                            if (installed != null) {
                                for (ApplicationInfo ai : installed) {
                                    if (ai != null && ai.packageName != null) installedPkgs.add(ai.packageName);
                                }
                            }
                        }
                    } catch (Throwable ignored) { }
                    List<Object[]> batch = new ArrayList<>(16);
                    for (Object[] item : pendingDecorations) {
                        Activity act = actRef == null ? null : actRef.get();
                        if (act != null && (act.isFinishing() || act.isDestroyed())) return;
                        @SuppressWarnings("unchecked")
                        WeakReference<Object> boxRef = (WeakReference<Object>) item[0];
                        if (boxRef.get() == null) continue;
                        String pkg = (String) item[1];
                        boolean alreadyHadIcon = Boolean.TRUE.equals(item[2]);
                        Drawable icon = alreadyHadIcon || safeCtx == null ? null : AppCatalog.icon(safeCtx, pkg, targetIconPx);
                        boolean alsoHere = installedPkgs.contains(pkg);
                        if (icon != null || alsoHere) {
                            batch.add(new Object[]{boxRef, icon, Boolean.valueOf(alsoHere)});
                        }
                        if (batch.size() >= 16) {
                            List<Object[]> flush = new ArrayList<>(batch);
                            batch.clear();
                            postPickerDecorationBatch(main, actRef, flush, texts.alsoHere);
                        }
                    }
                    if (!batch.isEmpty()) {
                        postPickerDecorationBatch(main, actRef, batch, texts.alsoHere);
                    }
                });
            }
            info("Added " + apps.size() + " phone apps to the picker");
            return result;
        });
    }

    private static void postPickerDecorationBatch(Handler main, WeakReference<Activity> actRef,
            List<Object[]> batch, String alsoHereText) {
        main.post(() -> {
            Activity act = actRef == null ? null : actRef.get();
            if (act != null && (act.isFinishing() || act.isDestroyed())) return;
            for (Object[] entry : batch) {
                @SuppressWarnings("unchecked")
                WeakReference<Object> boxRef = (WeakReference<Object>) entry[0];
                Object box = boxRef.get();
                if (box == null) continue;
                try {
                    if (entry[1] instanceof Drawable icon) invoke(box, "setIcon", icon);
                    if (Boolean.TRUE.equals(entry[2])) invoke(box, "setSummary", alsoHereText);
                } catch (Throwable ignored) { }
            }
        });
    }

    /** "174 apps · last updated …", shown under the screen title. */
    private static String listInfo(Context context, Texts texts, String deviceId, int count) {
        String safeId = deviceId == null ? "" : deviceId.replaceAll("[^A-Za-z0-9]", "_");
        File list = new File(context.getFilesDir(), "xnotify_apps_" + safeId);
        Locale locale = Texts.primaryLocale(context);
        String when = list.isFile()
                ? DateFormat.getDateTimeInstance(DateFormat.MEDIUM, DateFormat.SHORT, locale).format(new Date(list.lastModified()))
                : texts.never;
        return texts.summary(count, when);
    }

    /**
     * Top right of the app picker: "turn all off" and refresh (asks the phone through Xiaomi's own
     * subscription query, which XNotify on the phone answers with its app list and icons, then
     * reopens the screen). The list size and age go under the title, and a search box above the
     * list filters the apps by name.
     */
    private void addRefreshIcon(Activity activity, Object fragment, String info) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed() || activity.getWindow() == null) return;
        try {
            View bar = find(activity.getWindow().getDecorView(), "miuix.appcompat.internal.app.widget.ActionBarView");
            if (bar == null) { info("Refresh icon skipped: no action bar"); return; }
            Texts texts = Texts.of(activity);
            float dp = activity.getResources().getDisplayMetrics().density;
            int pad = Math.round(8 * dp);
            int color = textColor(activity);

            ImageView off = new ImageView(activity);
            off.setImageDrawable(allOffGlyph(activity, color));
            off.setContentDescription(texts.allOff);
            off.setPadding(pad, pad, pad, pad);
            off.setOnClickListener(v -> confirmAllOff(activity, fragment, texts));

            ImageView icon = new ImageView(activity);
            icon.setImageDrawable(refreshGlyph(activity, color));
            icon.setContentDescription(texts.refresh);
            icon.setPadding(pad, pad, pad, pad);
            WeakReference<Activity> activityRef = new WeakReference<>(activity);
            Runnable reopen = () -> {
                Activity a = activityRef.get();
                if (a != null && !a.isFinishing() && !a.isDestroyed()) a.recreate();
            };
            icon.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                @Override public void onViewAttachedToWindow(View v) { }
                @Override public void onViewDetachedFromWindow(View v) { v.removeCallbacks(reopen); }
            });
            icon.setOnClickListener(v -> {
                try {
                    invoke(fragment, "querySubscribeInfo");
                    bar.getClass().getMethod("setSubtitle", CharSequence.class).invoke(bar, texts.requesting);
                    v.removeCallbacks(reopen);
                    v.postDelayed(reopen, 8_000);
                } catch (Throwable t) {
                    error("Refresh failed", t);
                }
            });

            LinearLayout actions = new LinearLayout(activity);
            actions.setOrientation(LinearLayout.HORIZONTAL);
            actions.setGravity(Gravity.CENTER_VERTICAL);
            actions.addView(off);
            actions.addView(icon);
            bar.getClass().getMethod("setEndView", View.class).invoke(bar, actions);
            bar.getClass().getMethod("setSubtitle", CharSequence.class).invoke(bar, info);
            addSearch(activity, fragment, texts, color);
        } catch (Throwable t) {
            error("Refresh icon unavailable", t);
        }
    }

    /** The picker's app rows (Xiaomi's and XNotify's) with their package names. */
    private static Map<Object, String> appRows(Object fragment) throws Exception {
        Map<Object, String> rows = new LinkedHashMap<>();
        @SuppressWarnings("unchecked")
        Map<String, String> wired = (Map<String, String>) field(fragment, "mSubscriptionCheckBoxMap");
        if (wired == null) return rows;
        for (Map.Entry<String, String> e : wired.entrySet()) {
            Object row = invoke(fragment, "findPreference", e.getKey());
            if (row != null) rows.put(row, e.getValue());
        }
        return rows;
    }

    /** A search box above the list; typing hides the apps whose name does not match. */
    private void addSearch(Activity activity, Object fragment, Texts texts, int color) throws Exception {
        View list = activity.findViewById(android.R.id.list_container);
        if (list == null || !(list.getParent() instanceof FrameLayout holder)) { info("Search skipped: no list"); return; }
        if (holder.getTag(TAG_SEARCH_STRIP) != null) return;
        View recycler = find(list, "androidx.recyclerview.widget.RecyclerView");
        if (recycler == null) { info("Search skipped: no recycler"); return; }
        float dp = activity.getResources().getDisplayMetrics().density;
        // Line the box up with the list's rounded card.
        int side = Math.round(16 * dp);
        if (recycler instanceof ViewGroup g)
            for (int i = 0; i < g.getChildCount(); i++)
                if (g.getChildAt(i).getClass().getName().contains("HyperCellLayout")) { side = g.getChildAt(i).getLeft(); break; }

        EditText box = new EditText(activity);
        box.setHint(texts.search);
        box.setSingleLine(true);
        box.setTextColor(color);
        box.setHintTextColor((color & 0x00FFFFFF) | 0x80000000);
        box.setTextSize(TypedValue.COMPLEX_UNIT_SP, 16);
        box.setImeOptions(EditorInfo.IME_ACTION_SEARCH);
        box.setPadding(Math.round(16 * dp), 0, Math.round(16 * dp), 0);
        GradientDrawable shape = new GradientDrawable();
        shape.setColor((color & 0x00FFFFFF) | 0x14000000);
        shape.setCornerRadius(24 * dp);
        box.setBackground(shape);
        Drawable glass = searchGlyph(activity, (color & 0x00FFFFFF) | 0x99000000);
        box.setCompoundDrawablesRelativeWithIntrinsicBounds(glass, null, null, null);
        box.setCompoundDrawablePadding(Math.round(10 * dp));

        FrameLayout strip = new FrameLayout(activity);
        strip.setBackgroundColor(windowColor(activity));
        int height = Math.round(48 * dp), gap = Math.round(8 * dp);
        FrameLayout.LayoutParams boxParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height);
        boxParams.setMargins(side, gap, side, gap);
        strip.addView(box, boxParams);
        FrameLayout.LayoutParams stripParams = new FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, height + 2 * gap);
        holder.addView(strip, stripParams);
        holder.setTag(TAG_SEARCH_STRIP, strip);

        // Xiaomi pads and shifts the list below the title bar without a layout event, so check
        // before each frame (zero per-frame allocations, cleaned up on detach): keep the strip
        // where the first row starts and the rows below the strip.
        int extra = height + 2 * gap;
        int[] applied = {-1}, base = {0};
        int[] at = new int[2], from = new int[2];
        ViewTreeObserver.OnPreDrawListener preDraw = () -> {
            int current = recycler.getPaddingTop();
            if (current != applied[0]) {
                boolean atTop = !recycler.canScrollVertically(-1);
                base[0] = current;
                applied[0] = current + extra;
                recycler.setPadding(recycler.getPaddingLeft(), applied[0], recycler.getPaddingRight(), recycler.getPaddingBottom());
                // The list keeps its scroll position when padded; show the first row again.
                if (atTop) recycler.post(() -> recycler.scrollBy(0, -100_000));
            }
            holder.getLocationOnScreen(from);
            recycler.getLocationOnScreen(at);
            int bounce = Math.round(list.getTranslationY() + recycler.getTranslationY()) - list.getScrollY();
            int top = at[1] - bounce + base[0] - from[1];
            if (stripParams.topMargin != top) { stripParams.topMargin = top; strip.setLayoutParams(stripParams); }
            return true;
        };
        @SuppressWarnings("unchecked")
        WeakReference<ViewTreeObserver>[] registeredVto = new WeakReference[1];
        Runnable attachListener = () -> {
            if (registeredVto[0] != null && registeredVto[0].get() != null) return;
            ViewTreeObserver vto = recycler.getViewTreeObserver();
            if (vto != null && vto.isAlive()) {
                vto.addOnPreDrawListener(preDraw);
                registeredVto[0] = new WeakReference<>(vto);
            }
        };
        Runnable detachListener = () -> {
            ViewTreeObserver prevVto = registeredVto[0] == null ? null : registeredVto[0].get();
            registeredVto[0] = null;
            if (prevVto != null && prevVto.isAlive()) prevVto.removeOnPreDrawListener(preDraw);
            ViewTreeObserver currentVto = recycler.getViewTreeObserver();
            if (currentVto != null && currentVto != prevVto && currentVto.isAlive()) {
                currentVto.removeOnPreDrawListener(preDraw);
            }
        };
        attachListener.run();
        recycler.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) { attachListener.run(); }
            @Override public void onViewDetachedFromWindow(View v) { detachListener.run(); }
        });

        final List<Object> cachedRows = new ArrayList<>();
        final List<String> cachedTitles = new ArrayList<>();
        final Method[] cachedSetVisible = new Method[1];
        final int[] cachedWiredSize = {-1};
        box.addTextChangedListener(new TextWatcher() {
            @Override public void beforeTextChanged(CharSequence q, int st, int c, int af) { }
            @Override public void onTextChanged(CharSequence q, int st, int b, int c) { }
            @Override public void afterTextChanged(Editable q) {
                if (activity.isFinishing() || activity.isDestroyed()) return;
                String query = normalizeSearchText(q);
                try {
                    @SuppressWarnings("unchecked")
                    Map<String, String> wired = (Map<String, String>) field(fragment, "mSubscriptionCheckBoxMap");
                    int wiredSize = wired == null ? 0 : wired.size();
                    if (cachedWiredSize[0] != wiredSize || cachedRows.isEmpty()) {
                        cachedRows.clear();
                        cachedTitles.clear();
                        cachedSetVisible[0] = null;
                        for (Object row : appRows(fragment).keySet()) {
                            Object title = call(row, "getTitle");
                            cachedRows.add(row);
                            cachedTitles.add(normalizeSearchText(title == null ? null : title.toString()));
                            if (cachedSetVisible[0] == null) {
                                cachedSetVisible[0] = findMethodByArgTypes(row.getClass(), "setVisible", boolean.class);
                            }
                        }
                        cachedWiredSize[0] = wiredSize;
                    }
                    Method setVis = cachedSetVisible[0];
                    for (int i = 0; i < cachedRows.size(); i++) {
                        Object row = cachedRows.get(i);
                        boolean match = query.isEmpty() || cachedTitles.get(i).contains(query);
                        if (setVis != null && setVis.getDeclaringClass().isInstance(row)) {
                            setVis.invoke(row, match);
                        } else {
                            invoke(row, "setVisible", match);
                        }
                    }
                } catch (Throwable t) {
                    error("Search failed", t);
                }
            }
        });
    }

    /**
     * Case-folds search query / app title safely across Turkish dotted 'İ' (which Locale.ROOT
     * turns into "i\u0307", failing to match "işcep"/"istanbul") without locale-specific quirks.
     */
    static String normalizeSearchText(CharSequence raw) {
        if (raw == null) return "";
        String lower = raw.toString().trim().toLowerCase(Locale.ROOT);
        return lower.indexOf('\u0307') >= 0 ? lower.replace("\u0307", "") : lower;
    }

    private static Method findMethodByArgTypes(Class<?> type, String name, Class<?>... argTypes) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, argTypes);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) { }
        }
        return null;
    }

    /** Asks first, then unsubscribes every app that is on, through Xiaomi's own switch handling. */
    private void confirmAllOff(Activity activity, Object fragment, Texts texts) {
        if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
        try {
            List<Object[]> on = new ArrayList<>();
            for (Map.Entry<Object, String> row : appRows(fragment).entrySet())
                if (Boolean.TRUE.equals(call(row.getKey(), "isChecked"))) on.add(new Object[]{row.getKey(), row.getValue()});
            if (on.isEmpty()) {
                Toast.makeText(activity, texts.noneOn, Toast.LENGTH_SHORT).show();
                return;
            }
            Method unsubscribe = null;
            for (Method m : fragment.getClass().getDeclaredMethods())
                if (m.getName().equals("handleUnSubscribe") && m.getParameterCount() == 2) unsubscribe = m;
            if (unsubscribe == null) throw new NoSuchMethodException("handleUnSubscribe");
            unsubscribe.setAccessible(true);
            Method run = unsubscribe;
            boolean night = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                    == Configuration.UI_MODE_NIGHT_YES;
            new AlertDialog.Builder(activity, night
                    ? android.R.style.Theme_DeviceDefault_Dialog_Alert : android.R.style.Theme_DeviceDefault_Light_Dialog_Alert)
                    .setTitle(texts.allOffTitle)
                    .setMessage(texts.allOffMessage(on.size()))
                    .setNegativeButton(texts.cancel, null)
                    .setPositiveButton(texts.allOff, (d, w) -> {
                        for (Object[] row : on) {
                            try { run.invoke(fragment, row[0], row[1]); } catch (Throwable t) { error("Turn off failed for " + row[1], t); }
                        }
                        info("Turned off " + on.size() + " apps");
                    })
                    .show();
        } catch (Throwable t) {
            error("Turn all off unavailable", t);
        }
    }

    /** The screen's own background, so the search strip blends in (dark or light theme). */
    private static int windowColor(Activity activity) {
        Drawable bg = activity.getWindow().getDecorView().getBackground();
        if (bg instanceof ColorDrawable cd) return cd.getColor() | 0xFF000000;
        boolean night = (activity.getResources().getConfiguration().uiMode & Configuration.UI_MODE_NIGHT_MASK)
                == Configuration.UI_MODE_NIGHT_YES;
        return night ? 0xFF000000 : 0xFFFFFFFF;
    }

    private static int textColor(Context context) {
        TypedArray a = context.obtainStyledAttributes(new int[]{android.R.attr.textColorPrimary});
        try {
            return a.getColor(0, 0xFF000000);
        } finally {
            a.recycle();
        }
    }

    /** A switch in the off position: "turn all off". */
    private static Drawable allOffGlyph(Context context, int color) {
        int px = Math.max(1, Math.round(26 * context.getResources().getDisplayMetrics().density));
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(px * 0.08f);
        float top = px * 0.3f, bottom = px * 0.7f, r = (bottom - top) / 2;
        c.drawRoundRect(px * 0.08f, top, px * 0.92f, bottom, r, r, stroke);
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        c.drawCircle(px * 0.08f + r, px * 0.5f, r * 0.55f, fill);
        b.setDensity(context.getResources().getDisplayMetrics().densityDpi);
        return new BitmapDrawable(context.getResources(), b);
    }

    private static Drawable searchGlyph(Context context, int color) {
        int px = Math.max(1, Math.round(20 * context.getResources().getDisplayMetrics().density));
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(px * 0.1f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        c.drawCircle(px * 0.42f, px * 0.42f, px * 0.28f, stroke);
        c.drawLine(px * 0.63f, px * 0.63f, px * 0.88f, px * 0.88f, stroke);
        b.setDensity(context.getResources().getDisplayMetrics().densityDpi);
        return new BitmapDrawable(context.getResources(), b);
    }

    private static View find(View view, String className) {
        if (view == null) return null;
        for (Class<?> c = view.getClass(); c != null; c = c.getSuperclass())
            if (c.getName().equals(className)) return view;
        if (view instanceof ViewGroup g)
            for (int i = 0; i < g.getChildCount(); i++) {
                View found = find(g.getChildAt(i), className);
                if (found != null) return found;
            }
        return null;
    }

    /** A plain circular-arrow refresh glyph in the screen's text color, like Xiaomi's action icons. */
    private static Drawable refreshGlyph(Context context, int color) {
        int px = Math.max(1, Math.round(26 * context.getResources().getDisplayMetrics().density));
        Bitmap b = Bitmap.createBitmap(px, px, Bitmap.Config.ARGB_8888);
        Canvas c = new Canvas(b);
        Paint stroke = new Paint(Paint.ANTI_ALIAS_FLAG);
        stroke.setColor(color);
        stroke.setStyle(Paint.Style.STROKE);
        stroke.setStrokeWidth(px * 0.09f);
        stroke.setStrokeCap(Paint.Cap.ROUND);
        float inset = px * 0.16f;
        RectF arc = new RectF(inset, inset, px - inset, px - inset);
        c.drawArc(arc, -60, 300, false, stroke);
        double end = Math.toRadians(-60);
        float cx = arc.centerX() + (float) (Math.cos(end) * arc.width() / 2), cy = arc.centerY() + (float) (Math.sin(end) * arc.height() / 2);
        Path head = new Path();
        float h = px * 0.17f;
        head.moveTo(cx - h * 0.2f, cy - h);
        head.lineTo(cx + h * 0.9f, cy + h * 0.15f);
        head.lineTo(cx - h * 0.6f, cy + h * 0.55f);
        head.close();
        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setColor(color);
        c.drawPath(head, fill);
        b.setDensity(context.getResources().getDisplayMetrics().densityDpi);
        return new BitmapDrawable(context.getResources(), b);
    }

    /**
     * PreferenceGroup.addPreference is obfuscated in MiLink; try explicit addPreference first,
     * then structurally invoke single-Preference methods and verify getParent() == group so an
     * unrelated R8-renamed method can never be mistaken for addPreference.
     */
    static void addToGroup(Object group, Object preference) throws Exception {
        try {
            invoke(group, "addPreference", preference);
            if (isChildOfGroup(preference, group)) return;
        } catch (NoSuchMethodException ignored) { }

        for (Class<?> c = group.getClass(); c != null; c = c.getSuperclass()) {
            if (!c.getName().equals("androidx.preference.PreferenceGroup")
                    && !c.getSimpleName().contains("PreferenceGroup")) continue;
            // Pass 1: void(Preference) wrappers (standard R8 MiLink shape); Pass 2: boolean(Preference).
            for (int pass = 0; pass < 2; pass++) {
                Class<?> expectedRet = pass == 0 ? void.class : boolean.class;
                for (Method m : c.getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (m.getReturnType() != expectedRet || p.length != 1
                            || p[0] == Object.class
                            || preference == null || !p[0].isInstance(preference)
                            || Modifier.isStatic(m.getModifiers())
                            || m.isSynthetic() || m.isBridge()) {
                        continue;
                    }
                    String name = m.getName();
                    if (name.startsWith("remove") || name.startsWith("onPrepare")) continue;
                    try {
                        m.setAccessible(true);
                        m.invoke(group, preference);
                        if (isChildOfGroup(preference, group)) return;
                    } catch (Throwable ignored) { }
                }
            }
        }
        invoke(group, "addPreference", preference);
    }

    private static boolean isChildOfGroup(Object preference, Object group) {
        if (preference == null || group == null) return false;
        try {
            return call(preference, "getParent") == group;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** Calls a public or declared method by name with matching argument count. */
    private static Object invoke(Object target, String name, Object... args) throws Exception {
        for (Class<?> c = target.getClass(); c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!m.getName().equals(name) || m.getParameterCount() != args.length) continue;
                Class<?>[] types = m.getParameterTypes();
                boolean ok = true;
                for (int i = 0; i < args.length && ok; i++) {
                    Class<?> t = types[i].isPrimitive() ? box(types[i]) : types[i];
                    ok = args[i] == null ? !types[i].isPrimitive() : t.isInstance(args[i]);
                }
                if (!ok) continue;
                m.setAccessible(true);
                return m.invoke(target, args);
            }
        }
        throw new NoSuchMethodException(name);
    }

    private static Class<?> box(Class<?> t) {
        if (t == boolean.class) return Boolean.class;
        if (t == int.class) return Integer.class;
        if (t == long.class) return Long.class;
        if (t == float.class) return Float.class;
        if (t == double.class) return Double.class;
        if (t == byte.class) return Byte.class;
        if (t == short.class) return Short.class;
        if (t == char.class) return Character.class;
        return t;
    }

    /** App name, when the same app is installed on this device. */
    private static String label(Context context, String pkg) {
        if (context == null || pkg == null) return null;
        try {
            PackageManager pm = context.getPackageManager();
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            CharSequence l = pm.getApplicationLabel(info);
            return l == null ? null : l.toString();
        } catch (PackageManager.NameNotFoundException e) {
            return null;
        }
    }

    // --- Helpers -------------------------------------------------------------------------------

    private static Context context(Object owner) {
        if (owner == null) return null;
        Optional<Field> cached = CONTEXT_FIELD_CACHE.get(owner.getClass());
        if (cached.isPresent()) {
            try {
                Object value = cached.get().get(owner);
                if (value instanceof Context ctx) return ctx;
            } catch (IllegalAccessException ignored) { }
        }
        // Fall back to scanning all Context fields in case the first field was null.
        for (Class<?> c = owner.getClass(); c != null; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Context.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object value = f.get(owner);
                        if (value instanceof Context ctx) return ctx;
                    } catch (IllegalAccessException ignored) { }
                }
            }
        }
        return null;
    }

    private static Object field(Object owner, String name) {
        if (owner == null || name == null) return null;
        ConcurrentHashMap<String, Optional<Field>> map = NAMED_FIELD_CACHE.get(owner.getClass());
        Optional<Field> f = map.get(name);
        if (f == null) {
            Optional<Field> found = Optional.empty();
            for (Class<?> c = owner.getClass(); c != null; c = c.getSuperclass()) {
                try {
                    Field declared = c.getDeclaredField(name);
                    declared.setAccessible(true);
                    found = Optional.of(declared);
                    break;
                } catch (NoSuchFieldException ignored) { }
            }
            map.put(name, found);
            f = found;
        }
        if (f.isEmpty()) return null;
        try {
            return f.get().get(owner);
        } catch (IllegalAccessException ignored) {
            return null;
        }
    }

    private static Object call(Object target, String name) throws Exception {
        if (target == null) throw new NullPointerException("call(" + name + ") on null");
        ConcurrentHashMap<String, Method> map = NOARG_METHOD_CACHE.get(target.getClass());
        Method m = map.get(name);
        if (m == null) {
            try {
                m = target.getClass().getMethod(name);
            } catch (NoSuchMethodException missing) {
                for (Class<?> c = target.getClass(); c != null && m == null; c = c.getSuperclass()) {
                    try { m = c.getDeclaredMethod(name); } catch (NoSuchMethodException ignored) { }
                }
                if (m == null) throw missing;
            }
            m.setAccessible(true);
            map.put(name, m);
        }
        return m.invoke(target);
    }

    private static int callInt(Object target, String name, int fallback) {
        if (target == null) return fallback;
        try {
            Object val = call(target, name);
            return val instanceof Number n ? n.intValue() : fallback;
        } catch (Throwable ignored) {
            return fallback;
        }
    }

    private static String callString(Object target, String name) {
        if (target == null) return null;
        try {
            Object val = call(target, name);
            return val instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static List<Object> snapshotList(List<?> source) {
        if (source == null || source.isEmpty()) return java.util.Collections.emptyList();
        try {
            return new ArrayList<>(source);
        } catch (Throwable concurrent) {
            List<Object> copy = new ArrayList<>();
            try {
                for (int i = 0; i < source.size(); i++) copy.add(source.get(i));
            } catch (Throwable ignored) { }
            return copy;
        }
    }

    private void info(String message) {
        Log.i(TAG, message);
        log(Log.INFO, TAG, message);
    }

    private void error(String message, Throwable t) {
        Log.e(TAG, message, t);
        log(Log.ERROR, TAG, message, t);
    }
}

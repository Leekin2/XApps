package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.SharedPreferences;
import android.util.Log;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import io.github.leekin2.xapps.common.RootShell;
import io.github.libxposed.service.XposedService;
import java.util.concurrent.Executor;
import java.util.concurrent.Executors;

/**
 * Synchronizes the root module's explicit Qualcomm GPP opt-in marker ({@code /data/adb/xapps_gpp_on})
 * and overlay state with XApps' remote preferences ({@code xapps.security} and
 * {@code xsecurity.kashi_game_all} / {@code xsecurity.gt_super_res}) without modifying UI classes.
 */
public final class GppOptInSync {
    private static final String TAG = "XApps";
    public static final String OPT_IN_FLAG = "/data/adb/xapps_gpp_on";
    public static final String SYNC_SCRIPT = "/data/adb/modules/xapps/sync-gpp-games.sh";
    public static final String XAPPS_PARTS_GROUP = "xapps";
    public static final String PART_SECURITY_KEY = "security";
    public static final String STATE_PREFS = "xapps_gpp_opt_in_state";
    public static final String KEY_EFFECTIVE_OPT_IN = "effective_opt_in";
    public static final String KEY_LAST_APPLIED = "last_applied_opt_in";
    private static final int ROOT_TIMEOUT_SECONDS = 12;

    /** Abstraction for root command execution so JVM tests can verify exact commands deterministically. */
    public interface CommandRunner {
        boolean run(String command, int timeoutSeconds);
    }

    private static final CommandRunner DEFAULT_RUNNER = (command, timeoutSeconds) -> {
        try {
            RootShell.Result result = RootShell.runCapture(command, timeoutSeconds);
            if (result.exitCode == 0) {
                return true;
            }
            String detail = result.output == null ? "" : result.output.trim();
            Log.w(TAG, "GPP opt-in sync exited " + result.exitCode + (detail.isEmpty() ? "" : ": " + detail));
            return false;
        } catch (RootShell.Failure failure) {
            Log.w(TAG, "GPP opt-in root sync failed (" + failure.reason + "): " + failure.getMessage());
            return false;
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "GPP opt-in sync interrupted", interrupted);
            return false;
        } catch (Throwable failure) {
            Log.w(TAG, "GPP opt-in sync failed", failure);
            return false;
        }
    };

    private static final Executor DEFAULT_EXECUTOR = Executors.newSingleThreadExecutor(r -> {
        Thread t = new Thread(r, "XApps-gpp-optin");
        t.setDaemon(true);
        return t;
    });

    private static final Object LOCK = new Object();
    private static XposedService activeService;
    private static SharedPreferences attachedXappsPrefs;
    private static SharedPreferences attachedXsecurityPrefs;
    private static SharedPreferences.OnSharedPreferenceChangeListener xappsListener;
    private static SharedPreferences.OnSharedPreferenceChangeListener xsecurityListener;
    private static Boolean lastObservedTarget;
    private static Boolean inFlightTarget;
    private static long syncGeneration;

    private GppOptInSync() { }

    /** Attaches to a bound {@link XposedService} on a background thread and watches GPP-relevant prefs. */
    static void attachService(Context context, XposedService service) {
        if (service == null) return;
        final Context appCtx = resolveAppContext(context);
        final long gen;
        synchronized (LOCK) {
            activeService = service;
            gen = ++syncGeneration;
        }
        DEFAULT_EXECUTOR.execute(() -> {
            synchronized (LOCK) {
                if (activeService != service || syncGeneration != gen) return;
            }
            SharedPreferences xappsPrefs = safeGetRemotePrefs(service, XAPPS_PARTS_GROUP);
            SharedPreferences xsecurityPrefs = safeGetRemotePrefs(service, Features.GROUP);
            if (xsecurityPrefs == null) return;
            synchronized (LOCK) {
                if (activeService != service || syncGeneration != gen) return;
            }
            attachPreferences(appCtx, xappsPrefs, xsecurityPrefs, DEFAULT_RUNNER, DEFAULT_EXECUTOR);
        });
    }

    /** Detaches listeners when {@link XposedService} dies so stale instances are never leaked. */
    static void detachService(XposedService service) {
        synchronized (LOCK) {
            if (service != null && activeService != service) return;
            activeService = null;
            syncGeneration++;
            detachPreferencesLocked();
        }
    }

    /**
     * Attaches change listeners to the {@code xapps} and {@code xsecurity} preference stores and
     * reconciles the current state once. Exposed for deterministic JVM testing.
     */
    public static void attachPreferences(
            Context context,
            SharedPreferences xappsPrefs,
            SharedPreferences xsecurityPrefs,
            CommandRunner runner,
            Executor executor
    ) {
        if (xsecurityPrefs == null) return;
        final Context appCtx = resolveAppContext(context);
        final CommandRunner effectiveRunner = runner != null ? runner : DEFAULT_RUNNER;
        final Executor effectiveExecutor = executor != null ? executor : DEFAULT_EXECUTOR;

        final SharedPreferences.OnSharedPreferenceChangeListener partsWatcher = (prefs, key) -> {
            if (key != null && !PART_SECURITY_KEY.equals(key)) return;
            evaluateAndSchedule(appCtx, xappsPrefs, xsecurityPrefs, effectiveRunner, effectiveExecutor, true);
        };
        final SharedPreferences.OnSharedPreferenceChangeListener securityWatcher = (prefs, key) -> {
            boolean directKey = key == null
                    || Features.KASHI_GAME_ALL.equals(key)
                    || Features.GT_SUPER_RES.equals(key);
            evaluateAndSchedule(appCtx, xappsPrefs, xsecurityPrefs, effectiveRunner, effectiveExecutor, directKey);
        };

        synchronized (LOCK) {
            detachPreferencesLocked();
            attachedXappsPrefs = xappsPrefs;
            attachedXsecurityPrefs = xsecurityPrefs;
            xappsListener = partsWatcher;
            xsecurityListener = securityWatcher;
            lastObservedTarget = null;
            if (xappsPrefs != null) {
                try {
                    xappsPrefs.registerOnSharedPreferenceChangeListener(partsWatcher);
                } catch (Throwable ignored) { }
            }
            try {
                xsecurityPrefs.registerOnSharedPreferenceChangeListener(securityWatcher);
            } catch (Throwable ignored) { }
        }
        evaluateAndSchedule(appCtx, xappsPrefs, xsecurityPrefs, effectiveRunner, effectiveExecutor, false);
    }

    /** Resets static watcher state for unit tests. */
    public static void resetForTest() {
        synchronized (LOCK) {
            activeService = null;
            syncGeneration++;
            detachPreferencesLocked();
        }
    }

    private static void detachPreferencesLocked() {
        if (attachedXappsPrefs != null && xappsListener != null) {
            try {
                attachedXappsPrefs.unregisterOnSharedPreferenceChangeListener(xappsListener);
            } catch (Throwable ignored) { }
        }
        if (attachedXsecurityPrefs != null && xsecurityListener != null) {
            try {
                attachedXsecurityPrefs.unregisterOnSharedPreferenceChangeListener(xsecurityListener);
            } catch (Throwable ignored) { }
        }
        attachedXappsPrefs = null;
        attachedXsecurityPrefs = null;
        xappsListener = null;
        xsecurityListener = null;
        lastObservedTarget = null;
        inFlightTarget = null;
    }

    private static void evaluateAndSchedule(
            Context appCtx,
            SharedPreferences xappsPrefs,
            SharedPreferences xsecurityPrefs,
            CommandRunner runner,
            Executor executor,
            boolean explicitToggle
    ) {
        boolean desired = shouldEnableOptIn(appCtx, xappsPrefs, xsecurityPrefs);
        boolean hasGpp = DeviceCapabilities.hasGpp();
        boolean effectiveTarget = desired && hasGpp;
        persistEffectiveOptIn(appCtx, effectiveTarget);

        SharedPreferences statePrefs = safeStatePrefs(appCtx);
        boolean hasRecorded = statePrefs != null && safeContains(statePrefs, KEY_LAST_APPLIED);
        boolean lastApplied = hasRecorded && safeGetBoolean(statePrefs, KEY_LAST_APPLIED, false);

        final long gen;
        synchronized (LOCK) {
            Boolean prevObserved = lastObservedTarget;
            lastObservedTarget = effectiveTarget;
            if (!shouldDispatchRootSync(desired, hasGpp, hasRecorded, lastApplied, prevObserved, explicitToggle)) {
                return;
            }
            if (Boolean.valueOf(effectiveTarget).equals(inFlightTarget)) {
                return;
            }
            inFlightTarget = effectiveTarget;
            gen = ++syncGeneration;
        }

        try {
            executor.execute(() -> {
                try {
                    synchronized (LOCK) {
                        if (syncGeneration != gen) return;
                    }
                    // Re-read the latest desired state right before running su so rapid toggles coalesce cleanly.
                    boolean latestDesired = shouldEnableOptIn(appCtx, xappsPrefs, xsecurityPrefs);
                    boolean latestTarget = latestDesired && DeviceCapabilities.hasGpp();
                    persistEffectiveOptIn(appCtx, latestTarget);
                    String cmd = buildApplyCommand(latestTarget);
                    boolean ok = runner.run(cmd, ROOT_TIMEOUT_SECONDS);
                    if (ok) {
                        persistLastApplied(appCtx, latestTarget);
                    }
                } finally {
                    synchronized (LOCK) {
                        if (syncGeneration == gen) {
                            inFlightTarget = null;
                        }
                    }
                }
            });
        } catch (Throwable rejected) {
            synchronized (LOCK) {
                if (syncGeneration == gen) {
                    inFlightTarget = null;
                }
            }
            Log.w(TAG, "GPP opt-in sync task rejected", rejected);
        }
    }

    /**
     * Pure opt-in decision: returns true only when the XSecurity module part is enabled (default true)
     * AND {@link Features#GT_SUPER_RES} (or its {@link Features#KASHI_GAME_ALL} master) is enabled.
     * Defaults to false when preferences are absent or unreadable.
     */
    public static boolean shouldEnableOptIn(
            Context context,
            SharedPreferences xappsPrefs,
            SharedPreferences xsecurityPrefs
    ) {
        boolean securityPartOn = xappsPrefs == null || safeGetBoolean(xappsPrefs, PART_SECURITY_KEY, true);
        if (!securityPartOn) {
            return false;
        }
        if (xsecurityPrefs == null) {
            return false;
        }
        return Features.read(context, xsecurityPrefs, Features.GT_SUPER_RES);
    }

    /**
     * Fast, root-free opt-in check for BroadcastReceivers (e.g. {@code GameInstallReceiver}).
     * Checks {@link #STATE_PREFS} first, falling back to XApps' local cached switches.
     * Fail-closed (returns false) when no stored opt-in exists.
     */
    public static boolean isOptInEnabledLocally(Context context) {
        if (context == null) return false;
        try {
            SharedPreferences state = context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
            if (state != null && state.contains(KEY_EFFECTIVE_OPT_IN)) {
                return state.getBoolean(KEY_EFFECTIVE_OPT_IN, false);
            }
            SharedPreferences hub = context.getSharedPreferences("xapps_hub_switches", Context.MODE_PRIVATE);
            SharedPreferences sec = context.getSharedPreferences("xsecurity_switches", Context.MODE_PRIVATE);
            return shouldEnableOptIn(context, hub, sec);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Decides whether a root command must be dispatched while avoiding unprompted {@code su} calls
     * on fresh default-off installs and no-op {@code materializeDefaults} writes.
     */
    public static boolean shouldDispatchRootSync(
            boolean desiredEnabled,
            boolean hasGppHardware,
            boolean hasRecordedApplied,
            boolean lastAppliedEnabled,
            Boolean previousObservedTarget,
            boolean explicitToggle
    ) {
        boolean effectiveTarget = desiredEnabled && hasGppHardware;
        if (hasRecordedApplied && effectiveTarget != lastAppliedEnabled) {
            return true;
        }
        if (previousObservedTarget != null && effectiveTarget != previousObservedTarget) {
            return hasGppHardware || !effectiveTarget;
        }
        if (!hasRecordedApplied && effectiveTarget) {
            return true;
        }
        return explicitToggle && effectiveTarget && !lastAppliedEnabled;
    }

    /**
     * Builds the root shell command that atomically creates or removes {@link #OPT_IN_FLAG} and
     * runs {@link #SYNC_SCRIPT} with {@code --no-kill} (or {@code --cleanup --no-kill} when off).
     */
    public static String buildApplyCommand(boolean enable) {
        if (enable) {
            return "if [ ! -L " + OPT_IN_FLAG + " ]; then "
                    + "tmp=" + OPT_IN_FLAG + ".$$.tmp; "
                    + "if printf '1\\n' 2>/dev/null > \"$tmp\" && chmod 0600 \"$tmp\" 2>/dev/null && mv -f \"$tmp\" " + OPT_IN_FLAG + " 2>/dev/null; then "
                    + "if [ -r " + SYNC_SCRIPT + " ]; then /system/bin/sh " + SYNC_SCRIPT + " --no-kill; fi; "
                    + "else rm -f \"$tmp\" 2>/dev/null || true; exit 1; fi; "
                    + "else exit 1; fi";
        }
        return "rm -f " + OPT_IN_FLAG + " " + OPT_IN_FLAG + ".*.tmp 2>/dev/null || true; "
                + "if [ -r " + SYNC_SCRIPT + " ]; then /system/bin/sh " + SYNC_SCRIPT + " --cleanup --no-kill; fi";
    }

    private static Context resolveAppContext(Context context) {
        if (context == null) return null;
        try {
            Context app = context.getApplicationContext();
            return app != null ? app : context;
        } catch (Throwable ignored) {
            return context;
        }
    }

    private static SharedPreferences safeGetRemotePrefs(XposedService service, String group) {
        try {
            return service.getRemotePreferences(group);
        } catch (Throwable failure) {
            Log.w(TAG, "Remote preferences unavailable for " + group, failure);
            return null;
        }
    }

    private static SharedPreferences safeStatePrefs(Context context) {
        if (context == null) return null;
        try {
            return context.getSharedPreferences(STATE_PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void persistEffectiveOptIn(Context context, boolean enabled) {
        SharedPreferences state = safeStatePrefs(context);
        if (state == null) return;
        try {
            state.edit().putBoolean(KEY_EFFECTIVE_OPT_IN, enabled).apply();
        } catch (Throwable ignored) { }
    }

    private static void persistLastApplied(Context context, boolean enabled) {
        SharedPreferences state = safeStatePrefs(context);
        if (state == null) return;
        try {
            state.edit().putBoolean(KEY_LAST_APPLIED, enabled).apply();
        } catch (Throwable ignored) { }
    }

    private static boolean safeContains(SharedPreferences prefs, String key) {
        try {
            return prefs != null && prefs.contains(key);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean safeGetBoolean(SharedPreferences prefs, String key, boolean fallback) {
        try {
            return prefs == null ? fallback : prefs.getBoolean(key, fallback);
        } catch (Throwable ignored) {
            return fallback;
        }
    }
}

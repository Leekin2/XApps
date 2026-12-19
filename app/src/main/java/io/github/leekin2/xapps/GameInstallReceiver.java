package io.github.leekin2.xapps;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import io.github.leekin2.xapps.common.RootShell;
import io.github.leekin2.xsecurity.GppOptInSync;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.Iterator;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Map;
import java.util.concurrent.Executors;
import java.util.concurrent.ScheduledExecutorService;
import java.util.concurrent.TimeUnit;
import java.util.regex.Pattern;

/**
 * Runs the root GPP whitelist sync script when Joyose notifies XApps that a game was installed
 * or opened and is not yet listed in Qualcomm's gpp_app_list.
 *
 * Kept exported without a signature permission because com.xiaomi.joyose runs under Xiaomi's
 * system signature; sender UID/package (API 34+), inputs, and execution rate are strictly validated
 * and bounded instead.
 */
public final class GameInstallReceiver extends BroadcastReceiver {
    private static final String TAG = "XApps";
    public static final String ACTION_SYNC_GPP = "io.github.leekin2.xapps.SYNC_GPP_GAMES";
    public static final String EXTRA_PACKAGE = "pkg";
    public static final String OPT_IN_FLAG = GppOptInSync.OPT_IN_FLAG;
    private static final String SCRIPT_PATH = GppOptInSync.SYNC_SCRIPT;
    private static final String JOYOSE_PACKAGE = "com.xiaomi.joyose";
    private static final int PER_USER_RANGE = 100_000;
    private static final Pattern VALID_PKG = Pattern.compile("^[A-Za-z][A-Za-z0-9_]*(\\.[A-Za-z0-9_]+)+$");
    private static final int MAX_PKG_LENGTH = 255;
    private static final long GLOBAL_COOLDOWN_MS = 10_000L;
    private static final long GENERIC_COOLDOWN_MS = 30_000L;
    private static final long PKG_COOLDOWN_MS = 60_000L;
    private static final long PRIMARY_TIMEOUT_SECONDS = 7L;
    private static final long FOLLOWUP_BUDGET_CUTOFF_MS = 3_000L;
    private static final long FOLLOWUP_TIMEOUT_SECONDS = 4L;
    private static final long MAX_GO_ASYNC_DEFER_MS = 3_000L;
    private static final long FLUSH_WAKELOCK_MS = 14_000L;
    private static final int MAX_PENDING_PKGS = 16;
    private static final int MAX_RECENT_PKGS = 128;

    private static final Object STATE_LOCK = new Object();
    private static volatile Context appContext;
    private static boolean inFlight;
    private static boolean scheduledFlush;
    private static long lastSyncElapsedMs = -1L;
    private static final LinkedHashSet<String> pendingPkgs = new LinkedHashSet<>();
    private static final HashMap<String, Long> recentPkgs = new HashMap<>();

    private static final ScheduledExecutorService EXECUTOR = Executors.newSingleThreadScheduledExecutor(r -> {
        Thread t = new Thread(r, "XApps-gpp-sync");
        t.setDaemon(true);
        return t;
    });

    @Override
    public void onReceive(Context context, Intent intent) {
        if (context == null || intent == null || !ACTION_SYNC_GPP.equals(intent.getAction())) return;
        if (!DeviceCapabilities.hasGpp()) return;
        Context app = context.getApplicationContext();
        appContext = app != null ? app : context;
        // Require explicit sender identity and allow only self or Joyose (system UID).
        int sentUid = getSentFromUid();
        if (sentUid < 0) return;
        int myUid = android.os.Process.myUid();
        int appId = sentUid % PER_USER_RANGE;
        boolean sameUser = (sentUid / PER_USER_RANGE) == (myUid / PER_USER_RANGE);
        boolean allowedSelf = sentUid == myUid;
        boolean allowedJoyose = sameUser && appId == android.os.Process.SYSTEM_UID
                && JOYOSE_PACKAGE.equals(getSentFromPackage());
        if (!allowedSelf && !allowedJoyose) {
            return;
        }
        String pkg;
        try {
            pkg = intent.getStringExtra(EXTRA_PACKAGE);
        } catch (Throwable malformed) {
            Log.w(TAG, "Ignoring GPP sync request with unreadable extras", malformed);
            return;
        }
        if (pkg != null && !isValidPackageName(pkg)) {
            Log.w(TAG, "Ignoring GPP sync request for invalid package name: " + pkg);
            return;
        }
        if (!isOptInEnabled(appContext)) {
            return;
        }

        long now = SystemClock.elapsedRealtime();
        List<String> firstBatch;
        long deferDelayMs = -1L;
        synchronized (STATE_LOCK) {
            pruneRecentLocked(now);
            if (pkg != null) {
                Long lastForPkg = recentPkgs.get(pkg);
                if (lastForPkg != null && now - lastForPkg < PKG_COOLDOWN_MS) return;
            }
            if (inFlight) {
                if (pkg != null && pendingPkgs.size() < MAX_PENDING_PKGS) {
                    pendingPkgs.add(pkg);
                }
                return;
            }
            long requiredCooldown = pkg == null ? GENERIC_COOLDOWN_MS : GLOBAL_COOLDOWN_MS;
            if (lastSyncElapsedMs >= 0L && now - lastSyncElapsedMs < requiredCooldown) {
                if (pkg != null && pendingPkgs.size() < MAX_PENDING_PKGS) {
                    pendingPkgs.add(pkg);
                }
                if (!pendingPkgs.isEmpty() && !scheduledFlush) {
                    deferDelayMs = requiredCooldown - (now - lastSyncElapsedMs);
                }
                firstBatch = null;
            } else {
                firstBatch = drainEligiblePendingLocked(now);
                if (pkg != null && !firstBatch.contains(pkg)) {
                    firstBatch.add(pkg);
                    recentPkgs.put(pkg, now);
                }
                inFlight = true;
                lastSyncElapsedMs = now;
            }
        }

        if (firstBatch == null) {
            if (deferDelayMs >= 0L) {
                PendingResult deferredPending = deferDelayMs <= MAX_GO_ASYNC_DEFER_MS ? goAsync() : null;
                boolean scheduled;
                synchronized (STATE_LOCK) {
                    scheduled = scheduleFlushLocked(deferDelayMs, deferredPending);
                }
                if (!scheduled) {
                    finishQuietly(deferredPending);
                }
            }
            return;
        }

        PendingResult pending = goAsync();
        try {
            EXECUTOR.execute(() -> {
                try {
                    runSyncWithCoalescing(firstBatch, now);
                } finally {
                    finishQuietly(pending);
                }
            });
        } catch (Throwable failure) {
            synchronized (STATE_LOCK) {
                inFlight = false;
                for (String p : firstBatch) {
                    if (pendingPkgs.size() < MAX_PENDING_PKGS) pendingPkgs.add(p);
                }
            }
            finishQuietly(pending);
            Log.e(TAG, "Failed to enqueue GPP sync task", failure);
        }
    }

    static boolean isValidPackageName(String pkg) {
        return pkg != null && pkg.length() <= MAX_PKG_LENGTH && VALID_PKG.matcher(pkg).matches();
    }

    static boolean isOptInEnabled(Context context) {
        return GppOptInSync.isOptInEnabledLocally(context);
    }

    private static void pruneRecentLocked(long now) {
        if (recentPkgs.size() <= MAX_RECENT_PKGS) return;
        Iterator<Map.Entry<String, Long>> it = recentPkgs.entrySet().iterator();
        while (it.hasNext()) {
            Map.Entry<String, Long> entry = it.next();
            if (now - entry.getValue() >= PKG_COOLDOWN_MS) {
                it.remove();
            }
        }
        if (recentPkgs.size() > MAX_RECENT_PKGS) {
            recentPkgs.clear();
        }
    }

    private static List<String> drainEligiblePendingLocked(long now) {
        List<String> eligible = new ArrayList<>(pendingPkgs.size());
        for (String p : pendingPkgs) {
            Long prev = recentPkgs.get(p);
            if (prev == null || now - prev >= PKG_COOLDOWN_MS) {
                eligible.add(p);
                recentPkgs.put(p, now);
            }
        }
        pendingPkgs.clear();
        return eligible;
    }

    private static boolean scheduleFlushLocked(long delayMs, PendingResult pending) {
        if (scheduledFlush || pendingPkgs.isEmpty()) return false;
        scheduledFlush = true;
        long safeDelayMs = Math.max(250L, delayMs);
        try {
            EXECUTOR.schedule(() -> runScheduledFlush(pending), safeDelayMs, TimeUnit.MILLISECONDS);
            return true;
        } catch (Throwable failure) {
            scheduledFlush = false;
            Log.w(TAG, "Failed to schedule deferred GPP sync", failure);
            return false;
        }
    }

    private static void runScheduledFlush(PendingResult pending) {
        PowerManager.WakeLock wakeLock = acquireWakeLock(appContext, FLUSH_WAKELOCK_MS);
        try {
            long now = SystemClock.elapsedRealtime();
            List<String> batch;
            synchronized (STATE_LOCK) {
                scheduledFlush = false;
                pruneRecentLocked(now);
                if (inFlight || pendingPkgs.isEmpty()) return;
                long elapsed = lastSyncElapsedMs >= 0L ? now - lastSyncElapsedMs : GLOBAL_COOLDOWN_MS;
                if (elapsed < GLOBAL_COOLDOWN_MS) {
                    scheduleFlushLocked(GLOBAL_COOLDOWN_MS - elapsed, null);
                    return;
                }
                batch = drainEligiblePendingLocked(now);
                if (batch.isEmpty()) return;
                inFlight = true;
                lastSyncElapsedMs = now;
            }
            runSyncWithCoalescing(batch, now);
        } finally {
            finishQuietly(pending);
            releaseWakeLockQuietly(wakeLock);
        }
    }

    private static void runSyncWithCoalescing(List<String> firstBatch, long startElapsedMs) {
        try {
            sync(firstBatch, PRIMARY_TIMEOUT_SECONDS);
            List<String> followUp;
            synchronized (STATE_LOCK) {
                if (pendingPkgs.isEmpty() || SystemClock.elapsedRealtime() - startElapsedMs >= FOLLOWUP_BUDGET_CUTOFF_MS) {
                    return;
                }
                long now = SystemClock.elapsedRealtime();
                followUp = drainEligiblePendingLocked(now);
                if (followUp.isEmpty()) {
                    return;
                }
                lastSyncElapsedMs = now;
            }
            sync(followUp, FOLLOWUP_TIMEOUT_SECONDS);
        } finally {
            synchronized (STATE_LOCK) {
                inFlight = false;
                if (!pendingPkgs.isEmpty()) {
                    long elapsed = lastSyncElapsedMs >= 0L
                            ? SystemClock.elapsedRealtime() - lastSyncElapsedMs
                            : GLOBAL_COOLDOWN_MS;
                    scheduleFlushLocked(Math.max(250L, GLOBAL_COOLDOWN_MS - elapsed), null);
                }
            }
        }
    }

    private static void clearRecentPkgs(List<String> pkgs) {
        synchronized (STATE_LOCK) {
            for (String pkg : pkgs) {
                recentPkgs.remove(pkg);
            }
        }
    }

    /**
     * Builds the root command for {@code sync-gpp-games.sh} with {@code --no-kill} (never kills
     * gppservice during live gameplay), an explicit opt-in flag guard ({@code /data/adb/xapps_gpp_on}),
     * and a POSIX watchdog so timeouts terminate the child script cleanly via SIGTERM/SIGKILL instead
     * of leaving an orphaned process holding the lock.
     */
    static String buildSyncCommand(List<String> pkgs, long shellTimeoutSeconds) {
        long watchdogSec = Math.max(2L, shellTimeoutSeconds);
        StringBuilder scriptCall = new StringBuilder("/system/bin/sh " + SCRIPT_PATH + " --no-kill");
        if (pkgs != null) {
            for (String pkg : pkgs) {
                if (isValidPackageName(pkg)) {
                    scriptCall.append(' ').append(pkg);
                }
            }
        }
        return "if [ -f " + OPT_IN_FLAG + " ] && [ ! -L " + OPT_IN_FLAG + " ] && [ -r " + SCRIPT_PATH + " ]; then "
                + scriptCall + " & cpid=$!; "
                + "( sleep " + watchdogSec + "; kill -TERM \"$cpid\" 2>/dev/null; sleep 1; kill -KILL \"$cpid\" 2>/dev/null ) >/dev/null 2>&1 </dev/null & wpid=$!; "
                + "wait \"$cpid\"; rc=$?; kill \"$wpid\" 2>/dev/null || true; exit \"$rc\"; fi";
    }

    private static void sync(List<String> pkgs, long timeoutSeconds) {
        if (!DeviceCapabilities.hasGpp() || !isOptInEnabled(appContext)) return;
        int rootTimeoutSec = (int) Math.max(3L, timeoutSeconds);
        long shellTimeoutSec = Math.max(2L, rootTimeoutSec - 1L);
        String cmd = buildSyncCommand(pkgs, shellTimeoutSec);
        try {
            RootShell.Result result = RootShell.runCapture(cmd, rootTimeoutSec);
            int exitCode = result.exitCode;
            if (exitCode == 75) {
                // Lock was busy: clear per-package cooldown so the next notification retries promptly.
                clearRecentPkgs(pkgs);
            } else if (exitCode == 143 || exitCode == 137) {
                Log.w(TAG, "GPP sync watchdog terminated script after " + shellTimeoutSec + "s for " + pkgs);
            } else if (exitCode != 0) {
                String detail = result.output == null ? "" : result.output.trim();
                Log.w(TAG, "GPP sync failed (exit=" + exitCode + ")" + (detail.isEmpty() ? "" : ": " + detail));
            }
        } catch (RootShell.Failure failure) {
            if (failure.reason == RootShell.Reason.TIMEOUT) {
                Log.w(TAG, "GPP sync timed out after " + rootTimeoutSec + "s for " + pkgs);
            } else {
                Log.w(TAG, "GPP sync root failure (" + failure.reason + "): " + failure.getMessage());
            }
        } catch (InterruptedException interrupted) {
            Thread.currentThread().interrupt();
            Log.w(TAG, "GPP sync interrupted", interrupted);
        } catch (Throwable failure) {
            Log.w(TAG, "GPP sync execution failed", failure);
        }
    }

    private static void finishQuietly(PendingResult pending) {
        if (pending == null) return;
        try {
            pending.finish();
        } catch (Throwable ignored) {
        }
    }

    private static PowerManager.WakeLock acquireWakeLock(Context ctx, long timeoutMs) {
        if (ctx == null) return null;
        try {
            PowerManager pm = (PowerManager) ctx.getSystemService(Context.POWER_SERVICE);
            if (pm == null) return null;
            PowerManager.WakeLock wl = pm.newWakeLock(PowerManager.PARTIAL_WAKE_LOCK, "XApps:GppSyncFlush");
            wl.setReferenceCounted(false);
            wl.acquire(timeoutMs);
            return wl;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static void releaseWakeLockQuietly(PowerManager.WakeLock wakeLock) {
        if (wakeLock == null) return;
        try {
            if (wakeLock.isHeld()) wakeLock.release();
        } catch (Throwable ignored) {
        }
    }
}

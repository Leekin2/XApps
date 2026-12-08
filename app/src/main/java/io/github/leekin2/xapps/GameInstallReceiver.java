package io.github.leekin2.xapps;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.os.SystemClock;
import android.util.Log;
import java.io.ByteArrayOutputStream;
import java.io.Closeable;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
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
    private static final String SCRIPT_PATH = "/data/adb/modules/xapps/sync-gpp-games.sh";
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
    private static final int MAX_PENDING_PKGS = 16;
    private static final int MAX_RECENT_PKGS = 128;
    private static final int MAX_LOG_BYTES = 1024;

    private static final Object STATE_LOCK = new Object();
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
        String pkg = intent.getStringExtra(EXTRA_PACKAGE);
        if (pkg != null && !isValidPackageName(pkg)) {
            Log.w(TAG, "Ignoring GPP sync request for invalid package name: " + pkg);
            return;
        }

        long now = SystemClock.elapsedRealtime();
        List<String> firstBatch;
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
                if (!pendingPkgs.isEmpty()) {
                    scheduleFlushLocked(requiredCooldown - (now - lastSyncElapsedMs));
                }
                return;
            }
            firstBatch = drainEligiblePendingLocked(now);
            if (pkg != null && !firstBatch.contains(pkg)) {
                firstBatch.add(pkg);
                recentPkgs.put(pkg, now);
            }
            inFlight = true;
            lastSyncElapsedMs = now;
        }

        PendingResult pending = goAsync();
        try {
            EXECUTOR.execute(() -> {
                try {
                    runSyncWithCoalescing(firstBatch, now);
                } finally {
                    pending.finish();
                }
            });
        } catch (Throwable failure) {
            synchronized (STATE_LOCK) {
                inFlight = false;
                for (String p : firstBatch) {
                    if (pendingPkgs.size() < MAX_PENDING_PKGS) pendingPkgs.add(p);
                }
            }
            pending.finish();
            Log.e(TAG, "Failed to enqueue GPP sync task", failure);
        }
    }

    private static boolean isValidPackageName(String pkg) {
        return pkg.length() <= MAX_PKG_LENGTH && VALID_PKG.matcher(pkg).matches();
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

    private static void scheduleFlushLocked(long delayMs) {
        if (scheduledFlush || pendingPkgs.isEmpty()) return;
        scheduledFlush = true;
        long safeDelayMs = Math.max(250L, delayMs);
        try {
            EXECUTOR.schedule(GameInstallReceiver::runScheduledFlush, safeDelayMs, TimeUnit.MILLISECONDS);
        } catch (Throwable failure) {
            scheduledFlush = false;
            Log.w(TAG, "Failed to schedule deferred GPP sync", failure);
        }
    }

    private static void runScheduledFlush() {
        long now = SystemClock.elapsedRealtime();
        List<String> batch;
        synchronized (STATE_LOCK) {
            scheduledFlush = false;
            pruneRecentLocked(now);
            if (inFlight || pendingPkgs.isEmpty()) return;
            long elapsed = lastSyncElapsedMs >= 0L ? now - lastSyncElapsedMs : GLOBAL_COOLDOWN_MS;
            if (elapsed < GLOBAL_COOLDOWN_MS) {
                scheduleFlushLocked(GLOBAL_COOLDOWN_MS - elapsed);
                return;
            }
            batch = drainEligiblePendingLocked(now);
            if (batch.isEmpty()) return;
            inFlight = true;
            lastSyncElapsedMs = now;
        }
        runSyncWithCoalescing(batch, now);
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
                    scheduleFlushLocked(Math.max(250L, GLOBAL_COOLDOWN_MS - elapsed));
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

    private static void sync(List<String> pkgs, long timeoutSeconds) {
        Process process = null;
        InputStream stream = null;
        Thread drainer = null;
        try {
            StringBuilder cmd = new StringBuilder("[ -r " + SCRIPT_PATH + " ] && /system/bin/sh " + SCRIPT_PATH);
            for (String pkg : pkgs) {
                if (pkg != null && pkg.length() <= MAX_PKG_LENGTH && VALID_PKG.matcher(pkg).matches()) {
                    cmd.append(' ').append(pkg);
                }
            }
            process = new ProcessBuilder("su", "-c", cmd.toString())
                    .redirectErrorStream(true)
                    .start();
            closeQuietly(process.getOutputStream());

            stream = process.getInputStream();
            final InputStream drainStream = stream;
            final ByteArrayOutputStream captured = new ByteArrayOutputStream(256);
            drainer = new Thread(() -> drainBounded(drainStream, captured), "XApps-gpp-drain");
            drainer.setDaemon(true);
            drainer.start();

            boolean finished = process.waitFor(timeoutSeconds, TimeUnit.SECONDS);
            if (!finished) {
                process.destroyForcibly();
                closeQuietly(stream);
                process.waitFor(1L, TimeUnit.SECONDS);
                clearRecentPkgs(pkgs);
                Log.w(TAG, "GPP sync timed out after " + timeoutSeconds + "s for " + pkgs);
                return;
            }
            drainer.join(500L);
            int exitCode = process.exitValue();
            if (exitCode == 75) {
                // Lock was busy: clear per-package cooldown so the next notification retries promptly.
                clearRecentPkgs(pkgs);
            } else if (exitCode != 0) {
                String detail;
                synchronized (captured) {
                    detail = captured.toString(StandardCharsets.UTF_8).trim();
                }
                Log.w(TAG, "GPP sync failed (exit=" + exitCode + ")" + (detail.isEmpty() ? "" : ": " + detail));
            }
        } catch (InterruptedException interrupted) {
            if (process != null) process.destroyForcibly();
            Thread.currentThread().interrupt();
            Log.w(TAG, "GPP sync interrupted", interrupted);
        } catch (Throwable failure) {
            if (process != null) process.destroyForcibly();
            Log.w(TAG, "GPP sync execution failed", failure);
        } finally {
            if (process != null) {
                if (process.isAlive()) {
                    process.destroyForcibly();
                }
                closeQuietly(process.getOutputStream());
                closeQuietly(process.getInputStream());
                closeQuietly(process.getErrorStream());
            } else {
                closeQuietly(stream);
            }
            if (drainer != null && drainer.isAlive()) {
                drainer.interrupt();
                try {
                    drainer.join(500L);
                } catch (InterruptedException ignored) {
                    Thread.currentThread().interrupt();
                }
            }
        }
    }

    private static void closeQuietly(Closeable closeable) {
        if (closeable == null) return;
        try {
            closeable.close();
        } catch (Throwable ignored) {
        }
    }

    private static void drainBounded(InputStream input, ByteArrayOutputStream captured) {
        byte[] buffer = new byte[512];
        int keptBytes = 0;
        try (InputStream stream = input) {
            int read;
            while (!Thread.currentThread().isInterrupted() && (read = stream.read(buffer)) != -1) {
                if (keptBytes < MAX_LOG_BYTES) {
                    int keep = Math.min(read, MAX_LOG_BYTES - keptBytes);
                    synchronized (captured) {
                        captured.write(buffer, 0, keep);
                    }
                    keptBytes += keep;
                }
            }
        } catch (Throwable ignored) {
        }
    }
}

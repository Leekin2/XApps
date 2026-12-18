package io.github.leekin2.xgoogle;

import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.List;

final class LensHooks {
    private static final String DEEPLINK = "com.google.android.apps.search.lens.deeplink.LensDeeplink";
    /** google://lens, which Xiaomi's camera uses; it closes the same way. */
    private static final String EXPORTED = "com.google.android.apps.search.lens.LensExportedActivity";
    private static final String LENS = "com.google.android.apps.search.lens.LensActivity";
    /** Lens's Talk screen, a separate screen that Lens starts. */
    private static final String LIVE = "com.google.android.apps.search.lens.live.activity.LiveActivity";
    /** Set by XGoogle's lock screen shortcut: Lens may show over the lock screen. */
    static final String KEYGUARD_EXTRA = "io.github.leekin2.xgoogle.KEYGUARD";
    private static final int PER_USER_RANGE = 100_000;
    private static final java.util.Set<String> TRUSTED_CALLER_PACKAGES = java.util.Set.of(
            "com.android.camera"
    );
    private static boolean deeplinkDone, galleryBlockDone;
    private static volatile java.lang.reflect.Field activityReferrerField;
    private static volatile boolean referrerFieldLookedUp;

    /**
     * googleapp://lens is how the lock screen shortcut, the control center tile and other apps
     * open Lens, but on the China ROM Google's deep link screen closes without opening it. Open
     * Lens's own screen from inside the Google app instead.
     */
    static void installDeeplink(HookInstaller hooks) {
        synchronized (LensHooks.class) {
            if (deeplinkDone) return;
            deeplinkDone = true;
        }
        try {
            // The deep link screen lives in a split loaded later; catch it as Android creates it.
            Method create = android.app.Instrumentation.class.getDeclaredMethod("callActivityOnCreate",
                    android.app.Activity.class, android.os.Bundle.class);
            hooks.untracked(create, chain -> {
                android.app.Activity activity = (android.app.Activity) chain.getArg(0);
                if (activity == null) return chain.proceed();
                boolean lensEnabled = FeatureConfig.enabled(FeaturePolicy.LENS);
                boolean cameraLensEnabled = FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS);
                boolean quickEntriesEnabled = FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES);
                if (!lensEnabled && !cameraLensEnabled && !quickEntriesEnabled) return chain.proceed();
                android.content.ComponentName name = activity.getComponentName();
                String component = name == null ? null : name.getClassName();
                if (!LENS.equals(component) && !LIVE.equals(component)
                        && !DEEPLINK.equals(component) && !EXPORTED.equals(component)) {
                    return chain.proceed();
                }
                android.content.Intent opened = activity.getIntent();
                boolean wantsLockScreen = false;
                if (opened != null) {
                    try { wantsLockScreen = opened.getBooleanExtra(KEYGUARD_EXTRA, false); }
                    catch (RuntimeException malformed) { wantsLockScreen = false; }
                }
                boolean allowLockScreen = quickEntriesEnabled || cameraLensEnabled;
                boolean fromLockScreen = wantsLockScreen && allowLockScreen && isTrustedKeyguardCaller(activity);
                if (fromLockScreen && LENS.equals(component)) {
                    // Before Lens starts loading, so its recent photo is never read.
                    trackLockedActivity(activity);
                    try { activity.setShowWhenLocked(true); } catch (Throwable ignored) { }
                    closeOnScreenOff(activity);
                    Object created = chain.proceed();
                    try { guardGallery(activity); }
                    catch (Throwable error) { hooks.error("LENS gallery guard failed", error); }
                    return created;
                }
                // Talk opens its own screen; from Lens over the lock screen it must show there too,
                // or it runs (with the microphone) hidden behind the lock screen. Because LensActivity
                // is launched with FLAG_ACTIVITY_NO_HISTORY, it transitions to isFinishing() the moment
                // it starts LiveActivity, so allow a brief handoff grace window while the device stays locked.
                if (LIVE.equals(component) && isInLockedLensFlow()) {
                    android.app.KeyguardManager keyguard = activity.getSystemService(android.app.KeyguardManager.class);
                    if (keyguard != null && keyguard.isDeviceLocked()) {
                        // Photos stay locked while Talk is open, without overwriting LensActivity.
                        trackLockedActivity(activity);
                        try { activity.setShowWhenLocked(true); } catch (Throwable ignored) { }
                        closeOnScreenOff(activity);
                    }
                    return chain.proceed();
                }
                Object result = chain.proceed();
                // LensDeeplink is an activity-alias: match the component, not the class.
                if (!DEEPLINK.equals(component) && !EXPORTED.equals(component)) return result;
                android.net.Uri data = activity.getIntent() == null ? null : activity.getIntent().getData();
                if (data == null || !"lens".equals(data.getHost())) return result;
                String scheme = data.getScheme();
                boolean allowDeeplink = ("google".equals(scheme) && (lensEnabled || cameraLensEnabled))
                        || ("googleapp".equals(scheme) && (lensEnabled || cameraLensEnabled || quickEntriesEnabled));
                if (!allowDeeplink) return result;
                try {
                    android.content.Intent lens = new android.content.Intent().setClassName(activity.getPackageName(), LENS)
                            .putExtra(KEYGUARD_EXTRA, fromLockScreen)
                            .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
                    // Over the lock screen Lens must close once it is left or the screen goes off.
                    if (fromLockScreen) lens.addFlags(android.content.Intent.FLAG_ACTIVITY_NO_HISTORY
                            | android.content.Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS);
                    activity.startActivity(lens);
                    activity.finish();
                } catch (Throwable t) {
                    hooks.error("Lens screen not opened", t);
                }
                return result;
            });
            hooks.info("LENS deep link opens the Lens screen");
        } catch (Throwable error) {
            synchronized (LensHooks.class) { deeplinkDone = false; }
            hooks.error("LENS deep link hook unavailable", error);
        }
    }

    /** Only XApps, Google itself, SYSTEM_UID (1000), or explicit trusted callers may request Lens over the lock screen. */
    private static boolean isTrustedKeyguardCaller(android.app.Activity activity) {
        if (android.os.Build.VERSION.SDK_INT >= 34) {
            int callerUid = activity.getLaunchedFromUid();
            String callerPkg = activity.getLaunchedFromPackage();
            if (callerUid == android.os.Process.myUid()) return true;
            if (callerUid >= 0) {
                if ((callerUid % PER_USER_RANGE) == android.os.Process.SYSTEM_UID) return true;
                return isTrustedKeyguardPackage(activity, callerPkg);
            }
        }
        // Fallback to ATMS-populated Activity.mReferrer (never Intent.EXTRA_REFERRER) if a
        // system caller did not opt into shareIdentityEnabled.
        String referrerPkg = readSystemReferrer(activity);
        return isTrustedKeyguardPackage(activity, referrerPkg);
    }

    private static boolean isTrustedKeyguardPackage(android.app.Activity activity, String pkg) {
        if (pkg == null || pkg.isEmpty()) return false;
        if (BuildConfig.APPLICATION_ID.equals(pkg)) return FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES);
        if (activity.getPackageName().equals(pkg)) {
            return FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES)
                    || FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS);
        }
        if (!TRUSTED_CALLER_PACKAGES.contains(pkg)) return false;
        if ("com.android.camera".equals(pkg) && !FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS)) return false;
        try {
            android.content.pm.ApplicationInfo info = activity.getPackageManager().getApplicationInfo(pkg, 0);
            return (info.flags & android.content.pm.ApplicationInfo.FLAG_SYSTEM) != 0;
        } catch (Throwable missing) {
            return false;
        }
    }

    private static String readSystemReferrer(android.app.Activity activity) {
        try {
            java.lang.reflect.Field field = activityReferrerField;
            if (!referrerFieldLookedUp) {
                try {
                    field = android.app.Activity.class.getDeclaredField("mReferrer");
                    field.setAccessible(true);
                    activityReferrerField = field;
                } finally {
                    referrerFieldLookedUp = true;
                }
            }
            return field == null ? null : (String) field.get(activity);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static final java.util.WeakHashMap<android.app.Activity, Boolean> LOCKED_ACTIVITIES = new java.util.WeakHashMap<>();
    private static final long LOCKED_LENS_HANDOFF_GRACE_MS = 5_000L;
    private static volatile boolean hasLockedActivities;
    private static volatile long lastLockedLensTransitionAtMs;

    private static void trackLockedActivity(android.app.Activity activity) {
        synchronized (LOCKED_ACTIVITIES) {
            LOCKED_ACTIVITIES.put(activity, Boolean.TRUE);
            hasLockedActivities = true;
            lastLockedLensTransitionAtMs = android.os.SystemClock.elapsedRealtime();
        }
    }

    private static void untrackLockedActivity(android.app.Activity activity) {
        synchronized (LOCKED_ACTIVITIES) {
            if (LOCKED_ACTIVITIES.remove(activity) != null) {
                lastLockedLensTransitionAtMs = android.os.SystemClock.elapsedRealtime();
            }
            hasLockedActivities = !LOCKED_ACTIVITIES.isEmpty();
        }
    }

    private static boolean hasActiveLockedActivity() {
        synchronized (LOCKED_ACTIVITIES) {
            boolean active = false;
            java.util.Iterator<android.app.Activity> it = LOCKED_ACTIVITIES.keySet().iterator();
            while (it.hasNext()) {
                android.app.Activity a = it.next();
                if (a == null || a.isDestroyed()) {
                    it.remove();
                    lastLockedLensTransitionAtMs = android.os.SystemClock.elapsedRealtime();
                } else if (a.isFinishing()) {
                    // Preserve a finishing NO_HISTORY LensActivity long enough for LiveActivity handoff.
                    lastLockedLensTransitionAtMs = android.os.SystemClock.elapsedRealtime();
                    active = true;
                } else {
                    active = true;
                }
            }
            hasLockedActivities = !LOCKED_ACTIVITIES.isEmpty();
            return active;
        }
    }

    private static boolean isInLockedLensFlow() {
        if (hasActiveLockedActivity()) return true;
        long last = lastLockedLensTransitionAtMs;
        if (last <= 0L) return false;
        long elapsed = android.os.SystemClock.elapsedRealtime() - last;
        return elapsed >= 0L && elapsed <= LOCKED_LENS_HANDOFF_GRACE_MS;
    }

    /** True while any tracked Lens/Live screen is open over the lock screen and the phone is still locked. */
    private static boolean galleryBlocked() {
        java.util.List<android.app.Activity> active;
        synchronized (LOCKED_ACTIVITIES) {
            if (LOCKED_ACTIVITIES.isEmpty()) {
                hasLockedActivities = false;
                return false;
            }
            active = new java.util.ArrayList<>(LOCKED_ACTIVITIES.size());
            java.util.Iterator<android.app.Activity> it = LOCKED_ACTIVITIES.keySet().iterator();
            while (it.hasNext()) {
                android.app.Activity a = it.next();
                if (a == null || a.isFinishing() || a.isDestroyed()) {
                    it.remove();
                } else {
                    active.add(a);
                }
            }
            hasLockedActivities = !LOCKED_ACTIVITIES.isEmpty();
        }
        for (android.app.Activity a : active) {
            if (a.isFinishing() || a.isDestroyed()) continue;
            android.app.KeyguardManager keyguard = a.getSystemService(android.app.KeyguardManager.class);
            if (keyguard != null && keyguard.isDeviceLocked()) return true;
        }
        return false;
    }

    private static boolean isBlockedMediaAuthority(android.net.Uri uri) {
        if (uri == null) return false;
        String auth = uri.getAuthority();
        if (auth == null || auth.isEmpty()) return false;
        int at = auth.lastIndexOf('@');
        if (at >= 0) auth = auth.substring(at + 1);
        String lower = auth.toLowerCase(java.util.Locale.ROOT);
        return "media".equals(lower) || "photopicker".equals(lower) || lower.endsWith(".photopicker");
    }

    /**
     * Lens opened over the lock screen must not show the phone's photos: while it is and the phone
     * is locked, the Google app gets no media (no gallery, no recent photo thumbnail).
     */
    static void installGalleryBlock(HookInstaller hooks) {
        synchronized (LensHooks.class) {
            if (galleryBlockDone) return;
            galleryBlockDone = true;
        }
        try {
            java.util.List<Method> reads = new java.util.ArrayList<>();
            java.util.Collections.addAll(reads, android.content.ContentResolver.class.getDeclaredMethods());
            java.util.Collections.addAll(reads, android.content.ContentProviderClient.class.getDeclaredMethods());
            for (Method query : reads) {
                String name = query.getName();
                boolean read = name.equals("query") || name.equals("loadThumbnail") || name.equals("openFileDescriptor")
                        || name.equals("openAssetFileDescriptor") || name.equals("openTypedAssetFileDescriptor") || name.equals("openInputStream");
                if (!read || Modifier.isAbstract(query.getModifiers()) || query.getParameterCount() == 0
                        || query.getParameterTypes()[0] != android.net.Uri.class) continue;
                boolean isQuery = name.equals("query");
                hooks.untracked(query, chain -> {
                    // Fast path: skip Uri parsing and Keyguard IPC when Lens is not shown over the lock screen.
                    if (!hasLockedActivities) return chain.proceed();
                    android.net.Uri uri = (android.net.Uri) chain.getArg(0);
                    if (!isBlockedMediaAuthority(uri) || !galleryBlocked()) return chain.proceed();
                    if (isQuery) return null;
                    throw new java.io.FileNotFoundException("Locked: photos stay private");
                });
            }
            hooks.info("LENS keeps photos private over the lock screen");
        } catch (Throwable error) {
            synchronized (LensHooks.class) { galleryBlockDone = false; }
            hooks.error("LENS photo privacy hook unavailable", error);
        }
    }

    /**
     * Lens's gallery is Android's embedded photo picker, drawn by the media provider, so it cannot
     * be emptied from the Google app. While the phone is locked keep it hidden and ask for the lock
     * instead; once unlocked it shows as usual.
     */
    static void guardGallery(android.app.Activity activity) {
        // Only the picker's surface: on some Google app versions the container also holds the
        // camera buttons.
        int id = activity.getResources().getIdentifier("lens_gallery_surface", "id", activity.getPackageName());
        if (id == 0) return;
        android.view.Window window = activity.getWindow();
        if (window == null) return;
        android.view.View decor = window.getDecorView();
        boolean[] asked = {false};
        long[] lastInvisibleCheckAt = {0L};
        android.view.View[] cached = {null};
        android.view.ViewTreeObserver.OnPreDrawListener[] holder = new android.view.ViewTreeObserver.OnPreDrawListener[1];
        holder[0] = () -> {
            try {
                android.view.View gallery = cached[0];
                if (gallery == null || !gallery.isAttachedToWindow()) {
                    gallery = decor.findViewById(id);
                    cached[0] = gallery;
                }
                if (gallery == null) return true;
                int visibility = gallery.getVisibility();
                if (visibility != android.view.View.VISIBLE) {
                    long now = android.os.SystemClock.uptimeMillis();
                    if (now - lastInvisibleCheckAt[0] < 200L) return true;
                    lastInvisibleCheckAt[0] = now;
                }
                if (galleryBlocked()) {
                    if (visibility == android.view.View.VISIBLE) {
                        gallery.setVisibility(android.view.View.INVISIBLE);
                        lastInvisibleCheckAt[0] = android.os.SystemClock.uptimeMillis();
                        if (!asked[0]) {
                            asked[0] = true;
                            android.app.KeyguardManager keyguard = activity.getSystemService(android.app.KeyguardManager.class);
                            if (keyguard != null) keyguard.requestDismissKeyguard(activity, new android.app.KeyguardManager.KeyguardDismissCallback() {
                                @Override public void onDismissCancelled() { asked[0] = false; }
                                @Override public void onDismissError() { asked[0] = false; }
                            });
                        }
                    }
                } else {
                    if (visibility == android.view.View.INVISIBLE) gallery.setVisibility(android.view.View.VISIBLE);
                    android.view.ViewTreeObserver observer = decor.getViewTreeObserver();
                    if (observer.isAlive()) observer.removeOnPreDrawListener(holder[0]);
                }
            } catch (Throwable ignored) {
                // Never break ViewRootImpl.performTraversals.
            }
            return true;
        };
        decor.getViewTreeObserver().addOnPreDrawListener(holder[0]);
        decor.addOnAttachStateChangeListener(new android.view.View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(android.view.View v) { }
            @Override public void onViewDetachedFromWindow(android.view.View v) {
                android.view.ViewTreeObserver observer = v.getViewTreeObserver();
                if (observer.isAlive()) observer.removeOnPreDrawListener(holder[0]);
                v.removeOnAttachStateChangeListener(this);
            }
        });
    }

    /** A screen shown over the lock screen must not still be there the next time the phone wakes. */
    static void closeOnScreenOff(android.app.Activity activity) {
        if (activity == null || activity.isDestroyed()) return;
        java.util.concurrent.atomic.AtomicBoolean done = new java.util.concurrent.atomic.AtomicBoolean();
        android.content.BroadcastReceiver off = new android.content.BroadcastReceiver() {
            @Override public void onReceive(android.content.Context context, android.content.Intent intent) {
                if (done.compareAndSet(false, true)) {
                    try { activity.unregisterReceiver(this); } catch (Throwable ignored) { }
                }
                untrackLockedActivity(activity);
                if (!activity.isFinishing() && !activity.isDestroyed()) {
                    try { activity.finish(); } catch (Throwable ignored) { }
                }
            }
        };
        try {
            activity.registerReceiver(off, new android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF),
                    android.content.Context.RECEIVER_EXPORTED);
        } catch (Throwable ignored) {
            return;
        }
        try {
            activity.registerActivityLifecycleCallbacks(new android.app.Application.ActivityLifecycleCallbacks() {
                @Override public void onActivityCreated(android.app.Activity a, android.os.Bundle s) { }
                @Override public void onActivityStarted(android.app.Activity a) { }
                @Override public void onActivityResumed(android.app.Activity a) { }
                @Override public void onActivityPaused(android.app.Activity a) { }
                @Override public void onActivityStopped(android.app.Activity a) { }
                @Override public void onActivitySaveInstanceState(android.app.Activity a, android.os.Bundle s) { }
                @Override public void onActivityDestroyed(android.app.Activity a) {
                    if (a != activity) return;
                    if (done.compareAndSet(false, true)) {
                        try { activity.unregisterReceiver(off); } catch (Throwable ignored) { }
                    }
                    untrackLockedActivity(activity);
                    try { activity.unregisterActivityLifecycleCallbacks(this); } catch (Throwable ignored) { }
                }
            });
        } catch (Throwable ignored) {
            if (done.compareAndSet(false, true)) {
                try { activity.unregisterReceiver(off); } catch (Throwable ignored2) { }
            }
        }
    }

    static void install(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) {
        installDeeplink(hooks);
        installGalleryBlock(hooks);
        if (!FeatureConfig.enabled(FeaturePolicy.LENS)) return;
        // Google renames its code with every update: find the Talk and Create eligibility checks
        // by their shape (DexKit), and cache them per Google app version.
        try (AppDexTargets targets = new AppDexTargets(loader, apkPath, dataDir)) {
            installEligibility(hooks, targets.resolve(FeaturePolicy.LENS));
        } catch (Throwable failure) {
            hooks.error("LENS lookup failed; original behavior retained", failure);
        }
    }

    static void installEligibility(HookInstaller hooks, List<Method> targets) {
        int predicateCount = LensBinding.predicateCount(targets);
        if (predicateCount < 2) { hooks.info("LENS skip: eligibility targets not uniquely found"); return; }
        int mark = hooks.mark();
        try {
            for (int i = 0; i < predicateCount; i++) {
                hooks.install(targets.get(i), chain -> FeatureConfig.enabled(FeaturePolicy.LENS) ? true : chain.proceed());
            }
            for (int i = predicateCount; i < targets.size(); i++) hooks.deoptimize(targets.get(i));
            hooks.info("LENS Talk + Create dynamic eligibility hooks installed; targets=" + predicateCount
                    + " callers=" + (targets.size() - predicateCount));
        } catch (Throwable failure) {
            hooks.unhookSince(mark);
            hooks.error("LENS incompatible targets; eligibility hooks removed", failure);
        }
    }
}

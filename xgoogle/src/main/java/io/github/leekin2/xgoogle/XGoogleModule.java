package io.github.leekin2.xgoogle;

import io.github.leekin2.xgoogle.migration.MigrationEntry;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public final class XGoogleModule extends XposedModule {
    private final HookInstaller hooks = new HookInstaller(this);
    private volatile String processName;

    @Override public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        processName = param.getProcessName();
        MigrationEntry.attach(this);
        try {
            android.content.SharedPreferences settings = getRemotePreferences(FeatureConfig.GROUP);
            // Until the app has moved them, saved settings are still under the old group name.
            // Keep GROUP on fresh installs where both groups are empty so live switches still apply.
            if (settings.getAll().isEmpty()) {
                android.content.SharedPreferences old = getRemotePreferences(FeatureConfig.OLD_GROUP);
                if (!old.getAll().isEmpty()) settings = old;
            }
            FeatureConfig.attach(settings);
        }
        catch (Throwable failure) { hooks.error("Configuration unavailable; verified defaults retained", failure); }
        hooks.info("XGoogle " + BuildConfig.VERSION_NAME + " loaded in " + param.getProcessName() + "; framework=" + getFrameworkName()
                + " API=" + getApiVersion());
    }

    @Override public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        if (!SystemCompatibility.isSupported()) return;
        ClassLoader loader = param.getClassLoader();
        runIsolated("MigrationEntry.hookSystem", () -> {
            MigrationEntry.attach(this);
            MigrationEntry.hookSystem(loader);
        });
        runIsolated("SignalModelHooks", () -> SignalModelHooks.install(hooks, loader));
        if (FeatureConfig.enabled(FeaturePolicy.PASSKEY))
            runIsolated("PasskeyHooks.hookSystem", () -> PasskeyHooks.hookSystem(hooks, loader));
        if (FeatureConfig.enabled(FeaturePolicy.LOCATION))
            runIsolated("LocationHooks.hookSystem", () -> LocationHooks.hookSystem(hooks, loader));
        if (FeatureConfig.enabled(FeaturePolicy.GOOGLE_TTS))
            runIsolated("GoogleTtsHooks.installSystemServer", () -> GoogleTtsHooks.installSystemServer(hooks, loader));
        hooks.info("SYSTEM native assistant and hotword initialization complete");
    }

    @Override public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        String packageName = param.getPackageName();
        if (!SystemCompatibility.isSupported()) return;
        // Play Integrity (DroidGuard / SafetyNet) runs here; any hook in it can cost integrity verdicts.
        if (isIntegrityProcess(processName)) return;
        ClassLoader loader = param.getClassLoader();
        android.content.pm.ApplicationInfo appInfo = param.getApplicationInfo();
        String sourceDir = appInfo == null ? null : appInfo.sourceDir;
        String dataDir = appInfo == null ? null : appInfo.dataDir;
        // Wallet renames its code with every update; the preview unlock is found by its shape.
        if ("com.google.android.apps.walletnfcrel".equals(packageName))
            runIsolated("WalletPreviewHooks", () -> WalletPreviewHooks.install(hooks, loader, sourceDir, dataDir));
        if (TimelineHooks.handles(packageName) && FeatureConfig.enabled(FeaturePolicy.TIMELINE))
            runIsolated("TimelineHooks", () -> TimelineHooks.install(hooks, loader, packageName));
        if (PasskeyHooks.handles(packageName) && FeatureConfig.enabled(FeaturePolicy.PASSKEY))
            runIsolated("PasskeyHooks", () -> PasskeyHooks.install(hooks, loader, packageName, sourceDir, dataDir));
        if (PhotosUnlimitedHooks.PHOTOS.equals(packageName) && FeatureConfig.enabled(FeaturePolicy.PHOTOS_UNLIMITED))
            runIsolated("PhotosEngine", () -> {
                try {
                    io.github.leekin2.xgoogle.photos.PhotosEngine.entry(this, param, processName);
                } catch (Throwable e) {
                    if (e instanceof RuntimeException) throw (RuntimeException) e;
                    throw new RuntimeException(e);
                }
            });
        if (PhotosUnlimitedHooks.PHOTOS.equals(packageName) && FeatureConfig.enabled(FeaturePolicy.PHOTOS_DCIM))
            runIsolated("PhotosFolderHooks", () -> PhotosFolderHooks.install(hooks, loader, processName, sourceDir, dataDir));
        if ("com.android.camera".equals(packageName) && FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS))
            runIsolated("CameraLensHooks", () -> CameraLensHooks.install(hooks, loader, sourceDir, dataDir));
        if ("com.android.settings".equals(packageName) && FeatureConfig.enabled(FeaturePolicy.GOOGLE_TTS))
            runIsolated("GoogleTtsHooks.installSettings", () -> GoogleTtsHooks.installSettings(hooks, loader));
        if ("com.android.systemui".equals(packageName) || "com.android.settings".equals(packageName)
                || "com.google.android.apps.walletnfcrel".equals(packageName)
                || "com.miui.voiceassist".equals(packageName)
                || "com.miui.home".equals(packageName)
                || "com.mi.android.globallauncher".equals(packageName)
                || "com.miui.aod".equals(packageName)
                || "com.miui.securitycore".equals(packageName)
                || "com.google.android.googlequicksearchbox".equals(packageName)) {
            runIsolated("MigrationEntry.hookPackage:" + packageName, () -> {
                MigrationEntry.attach(this);
                MigrationEntry.hookPackage(packageName, loader);
            });
            if ("com.google.android.googlequicksearchbox".equals(packageName)) {
                runIsolated("GoogleAppFeatureHooks", () -> GoogleAppFeatureHooks.install(hooks, loader));
                if (FeatureConfig.enabled(FeaturePolicy.LENS)
                        || FeatureConfig.enabled(FeaturePolicy.CAMERA_LENS)
                        || FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES))
                    runIsolated("LensHooks", () -> LensHooks.install(hooks, loader, sourceDir, dataDir));
                if (FeatureConfig.enabled(FeaturePolicy.LIVE_TRANSLATE))
                    runIsolated("LiveTranslateHooks", () -> LiveTranslateHooks.install(hooks, loader, sourceDir, dataDir));
            }
        }
    }

    private static boolean isIntegrityProcess(String process) {
        if (process == null) return false;
        return TimelineHooks.INTEGRITY_PROCESS.equals(process)
                || process.endsWith(".unstable")
                || process.endsWith(":unstable")
                || process.endsWith(":snet");
    }

    private void runIsolated(String name, Runnable action) {
        try {
            action.run();
        } catch (Throwable failure) {
            hooks.error(name + " failed", failure);
        }
    }

}

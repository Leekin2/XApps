package io.github.leekin2.xsecurity;

import android.content.pm.ApplicationInfo;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;

public final class XSecurityModule extends XposedModule {
    private static final String SECURITY = "com.miui.securitycenter";
    private static final String POWERKEEPER = "com.miui.powerkeeper";
    private static final String UPDATER = "com.android.updater";
    private static final String JOYOSE = "com.xiaomi.joyose";
    private static final String THEMES = "com.android.thememanager";
    private static final String GUARD = "com.miui.guardprovider";
    private static final String SETTINGS = "com.android.settings";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String PHONE = "com.android.phone";
    private final Hooks hooks = new Hooks(this);
    private String process;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        process = param.getProcessName();
        try { Features.attach(getRemotePreferences(Features.GROUP)); }
        catch (Throwable failure) { hooks.error("Settings unavailable; defaults used", failure); }
        hooks.info("module loaded in " + process + "; version=" + BuildConfig.VERSION_NAME + "; settings=" + Features.ready());
    }

    private interface HookAction { void run() throws Throwable; }

    private void runIsolated(String name, HookAction action) {
        try {
            action.run();
        } catch (Throwable failure) {
            hooks.error(name + " failed", failure);
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        String name = param.getPackageName();
        if (!param.isFirstPackage()) return;
        ApplicationInfo info = param.getApplicationInfo();
        String sourceDir = info == null ? null : info.sourceDir;
        String dataDir = info == null ? null : info.dataDir;
        ClassLoader loader = param.getClassLoader();
        if (FlagshipAppHooks.handles(name, process)) {
            runIsolated("FlagshipAppHooks(" + name + ")", () -> new FlagshipAppHooks(hooks, loader).install(name, sourceDir, dataDir));
        }
        if (SECURITY.equals(name)) {
            runIsolated("SecurityHooks", () -> new SecurityHooks(hooks, this, loader).install(sourceDir, dataDir, process));
        } else if (POWERKEEPER.equals(name) && (process == null || process.equals(POWERKEEPER))) {
            // Only the main process sets the refresh rate.
            runIsolated("PowerKeeperHooks", () -> new PowerKeeperHooks(hooks, loader).install());
        } else if (UPDATER.equals(name) && (process == null || process.equals(UPDATER))) {
            runIsolated("UpdaterHooks", () -> new UpdaterHooks(hooks, loader).install(sourceDir, dataDir));
        } else if (JOYOSE.equals(name) && (process == null || process.equals(JOYOSE))) {
            runIsolated("JoyoseHooks", () -> new JoyoseHooks(hooks, loader).install(sourceDir, dataDir));
        } else if (THEMES.equals(name) && (process == null || process.equals(THEMES))) {
            runIsolated("ThemeHooks", () -> new ThemeHooks(hooks, loader, sourceDir, dataDir).install());
        } else if (GUARD.equals(name) && (process == null || process.equals(GUARD))) {
            runIsolated("GuardHooks", () -> new GuardHooks(hooks, loader).install(sourceDir, dataDir));
        } else if (SETTINGS.equals(name) && (process == null || process.equals(SETTINGS))) {
            runIsolated("DarkModeSearchHooks", () -> new DarkModeSearchHooks(hooks, loader).install());
            runIsolated("NetworkAccelerationHooks", () -> new NetworkAccelerationHooks(hooks, loader).install());
            runIsolated("FlagshipAppHooks.installSettings", () -> new FlagshipAppHooks(hooks, loader).installSettings());
            runIsolated("NightEyeProtectionHooks.installSettings", () -> NightEyeProtectionHooks.installSettings(hooks, loader));
        } else if (SYSTEM_UI.equals(name) && (process == null || process.equals(SYSTEM_UI))) {
            runIsolated("LockscreenPinHooks", () -> new LockscreenPinHooks(hooks, loader).install());
            runIsolated("ExtendUnlockHooks", () -> new ExtendUnlockHooks(hooks, loader).install());
            runIsolated("ClockSecondsHooks", () -> new ClockSecondsHooks(hooks, loader).install());
            runIsolated("ImsIconHooks", () -> new ImsIconHooks(hooks, loader).install());
            runIsolated("FlagshipAppHooks.installSystemUi", () -> new FlagshipAppHooks(hooks, loader).installSystemUi());
            runIsolated("RecorderScreenHider", () -> new RecorderScreenHider(hooks, loader).install());
            if (Features.enabled(Features.BUBBLES_ALL_APPS))
                runIsolated("BubblesHooks.installSystemUi", () -> BubblesHooks.installSystemUi(hooks, loader));
        } else if (PHONE.equals(name) && (process == null || process.equals(PHONE))) {
            runIsolated("PhoneHooks", () -> new PhoneHooks(hooks, loader).install());
        } else if ("com.miui.securityadd".equals(name) && (process == null || process.equals(name))
                && Features.enabled(Features.GAME_CENTER_ADS_OFF)) {
            runIsolated("GameCenterHooks", () -> GameCenterHooks.install(hooks, loader, sourceDir, dataDir));
        } else if (PrivacyHooks.handles(name)) {
            runIsolated("PrivacyHooks(" + name + ")", () -> new PrivacyHooks(hooks, loader).install(name, sourceDir, dataDir));
        } else if ("com.xiaomi.finddevice".equals(name) && (process == null || process.equals(name))) {
            runIsolated("FindDeviceHooks", () -> new FindDeviceHooks(hooks, loader).install(sourceDir, dataDir));
        } else if ("com.android.mms".equals(name) && (process == null || process.equals(name))) {
            runIsolated("MessageHooks", () -> new MessageHooks(hooks, loader).install(sourceDir, dataDir));
        } else if ("com.miui.home".equals(name) && (process == null || process.equals(name))) {
            runIsolated("HomeHooks", () -> new HomeHooks(hooks, loader).install());
        } else if ("com.miui.screenshot".equals(name)) {
            runIsolated("ScreenshotHooks", () -> new ScreenshotHooks(hooks, loader).install());
        } else if ("com.miui.backup".equals(name) && (process == null || process.equals(name))) {
            runIsolated("BackupSearchHooks", () -> new BackupSearchHooks(hooks, loader).install());
        } else if ("com.miui.screenrecorder".equals(name) && (process == null || process.equals(name))) {
            runIsolated("RecorderHooks", () -> new RecorderHooks(hooks, loader).install(sourceDir, dataDir));
        } else if (Features.enabled(Features.ENHANCED_KEYBOARD)
                && EnhancedKeyboardHooks.isCandidateIme(name)
                && (process == null || process.equals(name))) {
            runIsolated("EnhancedKeyboardHooks(" + name + ")", () -> new EnhancedKeyboardHooks(hooks).installIme(name, loader));
        }
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        // Scope alone is not consent to enable a feature. Unavailable preferences keep
        // optional framework hooks off; the log distinguishes this from a missing target.
        if (!Features.ready()) {
            hooks.info("system_server: settings unavailable; optional hooks kept off");
            return;
        }
        hooks.info("system_server: settings ready");
        ClassLoader loader = param.getClassLoader();
        runIsolated("CorePatchHooks", () -> new CorePatchHooks(hooks, loader).install());
        runIsolated("DisplayPolicyHooks", () -> new DisplayPolicyHooks(hooks, loader).install());
        runIsolated("DarkModeHooks", () -> new DarkModeHooks(hooks, loader).install());
        runIsolated("NightEyeProtectionHooks.installSystemServer", () -> NightEyeProtectionHooks.installSystemServer(hooks, loader));
        runIsolated("AppStoreHooks", () -> new AppStoreHooks(hooks, loader).install());
        runIsolated("ClipboardHooks", () -> new ClipboardHooks(hooks, loader).install());
        runIsolated("StepPermissionHooks", () -> new StepPermissionHooks(hooks, loader).install());
        if (Features.enabled(Features.HOME_SEARCH_GOOGLE)) {
            runIsolated("HomeHooks.installSystemServer", () -> HomeHooks.installSystemServer(hooks, loader));
        }
        if (Features.enabled(Features.THEME_FIX_RESET)) {
            runIsolated("FixThemeResetHooks", () -> new FixThemeResetHooks(hooks, loader).install());
        }
        if (Features.enabled(Features.FLAG_SECURE)) {
            runIsolated("FlagSecureHooks", () -> new FlagSecureHooks(hooks, loader).install());
        }
        if (Features.enabled(Features.FREEFORM_MOTION_CUES)) {
            runIsolated("FreeformMotionCuesHooks", () -> new FreeformMotionCuesHooks(hooks, loader).install());
        }
        if (Features.enabled(Features.VOLUME_SAFETY_OFF)) {
            runIsolated("VolumeSafetyHooks", () -> new VolumeSafetyHooks(hooks, loader).install());
        }
        if (Features.enabled(Features.NOTIFY_SHORT_VIBRATION)) {
            runIsolated("NotificationVibrationHooks", () -> new NotificationVibrationHooks(hooks, loader).install());
        }
        // The enhanced keyboard's system_server rule (AppsFilterUtils.canQueryViaComponents) is
        // not installed: it ran reflection on one of system_server's hottest paths.
    }
}

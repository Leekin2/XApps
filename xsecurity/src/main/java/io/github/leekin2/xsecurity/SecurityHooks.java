package io.github.leekin2.xsecurity;

import android.content.Context;
import android.os.Build;
import android.os.IBinder;
import android.os.SystemClock;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import io.github.libxposed.api.XposedModule;
import java.io.BufferedReader;
import java.io.FileReader;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.HashSet;
import java.util.List;
import java.util.Locale;

/**
 * Hooks in the Security app (com.miui.securitycenter). Each feature mirrors one patch of the
 * modded Security app (SecurityMod 13.6.3), found by comparing it with the stock 13.6.6.
 */
final class SecurityHooks {
    private static final String POWER = "com.miui.powercenter.";
    private final Hooks hooks;
    private final XposedModule module;
    private final ClassLoader loader;

    SecurityHooks(Hooks hooks, XposedModule module, ClassLoader loader) {
        this.hooks = hooks;
        this.module = module;
        this.loader = loader;
    }

    // Processes of the Security app. Each hook runs only where the code it changes runs; the other
    // processes (.cache, :cache, .uniauth) get nothing, so they stay out of the log too.
    private static final int MAIN = 1, REMOTE = 2, UI = 4, POWER_PROC = 8, BOOT = 16;

    static int processFlag(String process) {
        if (process == null || process.equals("com.miui.securitycenter")) return MAIN;
        if (process.equals("com.miui.securitycenter.remote")) return REMOTE;
        if (process.equals("com.miui.securitycenter:ui")) return UI;
        if (process.equals("com.miui.securitycenter.power")) return POWER_PROC;
        if (process.equals("com.miui.securitycenter.bootaware")) return BOOT;
        return 0;
    }

    void install(String apkPath, String dataDir, String process) {
        int here = processFlag(process);
        if (here == 0) return;
        // Fixed class names first: they need no scan.
        if (in(here, MAIN) && Features.enabled(Features.CHAIN_START_ONCE))
            run("app-to-app one-time approval", () -> ChainStartHooks.install(hooks, loader));
        if (in(here, MAIN | REMOTE | POWER_PROC) && Features.enabled(Features.BATTERY_SCREEN_TIME)) run("screen time", this::screenTime);
        if (in(here, MAIN) && Features.enabled(Features.BATTERY_HEALTH)) run("battery health", this::batteryHealth);
        if (in(here, MAIN) && Features.enabled(Features.BATTERY_HEALTH)) run("battery health percent", this::batteryHealthPercent);
        if (in(here, MAIN) && Features.enabled(Features.PERM_NO_WAIT)) run("permission wait", this::permissionWait);
        Context appCtx = Features.currentApplication();
        boolean hasTelephony = Features.allowTelephony(appCtx);
        if (in(here, MAIN | REMOTE) && Features.enabled(Features.WARNINGS) && hasTelephony) run("car accident warning", this::carAccident);
        if (in(here, MAIN) && Features.enabled(Features.WARNINGS)) run("earthquake alert", this::earthquakeAlert);
        if (in(here, MAIN) && Features.enabled(Features.DOCK)) run("sidebar 50 apps", this::dockLimit);
        if (in(here, MAIN) && (Features.enabled(Features.APP_INFO) || Features.enabled(Features.APP_ICON_LAUNCH)))
            run("app info actions", this::appInfoActions);
        if (in(here, MAIN) && (Features.enabled(Features.APP_INFO) || Features.enabled(Features.APP_INFO_MORE))) run("more app details", () -> new SecurityExtraHooks(hooks, loader).moreAppDetails());
        if (in(here, MAIN) && Features.enabled(Features.DAILY_DATA_LIMIT)
                && !Features.enabled(Features.APP_INFO) && !Features.enabled(Features.APP_INFO_MORE))
            run("daily data limit row", this::dailyDataLimitRow);
        if (in(here, MAIN) && Features.enabled(Features.APP_BATCH)) run("batch app actions", () -> new BatchActions(hooks, loader).install());
        if (in(here, MAIN) && Features.enabled(Features.BATTERY_LIVE)) run("live battery info", () -> new BatteryLive(hooks, loader).install());
        if (in(here, REMOTE) && Features.enabled(Features.BATTERY_LIVE)) run("daily battery record", () -> BatteryLive.recordDaily(hooks));
        if (in(here, REMOTE) && Features.enabled(Features.VIDEO_SLEEP_LOCK)) run("video sleep timer", () -> VideoTools.keepTimer(hooks));
        if (in(here, MAIN) && Features.enabled(Features.CRASH_LOGS)) run("crash logs", () -> new CrashLogs(hooks, loader).install());
        if (in(here, MAIN) && Features.enabled(Features.NET_LIVE_SPEED)) run("live network speed", () -> NetSpeedHooks.install(hooks, loader));
        // The app list page and the bubble service both run in :ui. Android 14 moved the bubbles to System UI.
        if (Build.VERSION.SDK_INT < 34 && in(here, MAIN | REMOTE | UI) && Features.enabled(Features.BUBBLES_ALL_APPS)) run("bubbles all apps", () -> BubblesHooks.install(hooks, loader));
        if (in(here, MAIN) && Features.enabled(Features.SEC_HOME_CUBE)) run("home 3D cube", () -> HomeCubeHooks.install(hooks, loader));
        if (in(here, MAIN) && Features.enabled(Features.APPLOCK_SCRAMBLE)) run("app lock scramble", () -> new SecurityExtraHooks(hooks, loader).appLockScramble());
        if (in(here, MAIN | REMOTE | POWER_PROC) && Features.enabled(Features.LOW_BATTERY_QUIET)) run("quiet low battery", () -> new SecurityExtraHooks(hooks, loader).quietLowBattery());
        if (in(here, REMOTE) && Features.enabled(Features.NET_QUOTA_KEEP) && hasTelephony) run("keep mobile data", () -> new SecurityExtraHooks(hooks, loader).keepMobileData());
        if (in(here, REMOTE) && Features.enabled(Features.NET_HOTSPOT_KEEP) && hasTelephony) run("keep hotspot", () -> new SecurityExtraHooks(hooks, loader).keepHotspot());
        // Usage is checked in .remote, the process that stays alive and holds Xiaomi's firewall.
        if (in(here, MAIN | REMOTE) && Features.enabled(Features.DAILY_DATA_LIMIT)) run("daily mobile data limit", () -> DailyDataLimit.hookEnhancedDailyData(hooks, loader, in(here, REMOTE)));
        else if (in(here, REMOTE)) run("daily mobile data limit off", () -> DailyDataLimit.releaseWhenOff(hooks, dataDir));
        if (in(here, MAIN) && Features.enabled(Features.NET_APP_CONTROLS)) run("per-app network controls", () -> new NetworkControlHooks(hooks, loader).install());
        if (in(here, BOOT) && Features.enabled(Features.SIM_SUCCESS_DIALOG_OFF) && hasTelephony) run("SIM verification dialog", this::simSuccessDialog);
        boolean needsRankScan = in(here, MAIN | REMOTE | POWER_PROC) && Features.enabled(Features.BATTERY_RANKING);
        boolean needsPowerScan = in(here, MAIN | REMOTE | POWER_PROC)
                && (Features.enabled(Features.POWER_SAVE_REFRESH) || Features.enabled(Features.POWER_SAVE_BRIGHTNESS));
        boolean needsBootScan = in(here, MAIN | REMOTE | BOOT | POWER_PROC) && Features.enabled(Features.POWER_SAVE_BOOT);
        boolean needsMainScan = in(here, MAIN | REMOTE | UI);
        if (!needsRankScan && !needsPowerScan && !needsBootScan && !needsMainScan) return;
        // Share one DexTargets instance across all SecurityCenter scans so a cold start opens the 60 MB APK at most once.
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            if (needsRankScan) run("battery ranking", () -> batteryRanking(targets));
            if (needsBootScan) {
                run("Battery Saver boot preference", () -> new BatterySaverBootHooks(hooks).install(targets));
            }
            if (needsPowerScan) {
                SecurityBehaviorHooks behavior = new SecurityBehaviorHooks(hooks);
                if (Features.enabled(Features.POWER_SAVE_REFRESH)) run("power saver keeps refresh", () -> behavior.keepRefresh(targets));
                if (Features.enabled(Features.POWER_SAVE_BRIGHTNESS)) run("power saver keeps brightness", () -> behavior.keepBrightness(targets));
            }
            if (!needsMainScan) return;
            if (Features.enabled(Features.GAME_KEEP_ENABLED)) run("Game Turbo stays enabled", () -> new SecurityBehaviorHooks(hooks).keepGameEnabled(targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.CHARGE_PROTECT)) run("charge protection", () -> chargeProtect(targets));
            KashiSecurityHooks kashi = new KashiSecurityHooks(hooks, loader);
            if (in(here, MAIN | REMOTE | UI) && (Features.enabled(Features.SIDEBAR_CLIPBOARD) || Features.enabled(Features.SIDEBAR_GRID)))
                run("sidebar tools", () -> new SidebarHooks(hooks, loader).install(targets));
            if (Features.enabled(Features.VIDEO_SLEEP_LOCK) || Features.enabled(Features.VIDEO_NO_HEADSUP))
                run("video toolbox quick tools", () -> new VideoTools(hooks, loader,
                        Features.enabled(Features.VIDEO_SLEEP_LOCK), Features.enabled(Features.VIDEO_NO_HEADSUP)).install(targets));
            if (Features.enabled(Features.KASHI_GAME_ALL)) run("game features", () -> kashi.flags("GAME", targets));
            if (Features.enabled(Features.KASHI_VIDEO_ALL)) run("video features", () -> kashi.flags("VIDEO", targets));
            if (Features.enabled(Features.KASHI_CALL_ALL)) run("call features", () -> kashi.flags("CALL", targets));
            if (Features.enabled(Features.KASHI_POWER_ALL)) run("power features", () -> kashi.flags("POWER", targets));
            if (Features.enabled(Features.KASHI_SYSTEM_ALL)) run("system features", () -> kashi.flags("SYSTEM", targets));
            if (Features.enabled(Features.KASHI_ADS_OFF)) run("suggestions and ads off", () -> kashi.flags("ADS", targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.ANTI_PEEP))
                run("front-camera anti-peep", () -> AntiPeepHooks.install(hooks, loader, targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.LOCK_SCORE)) run("security score kept at 100", () -> kashi.lockScore(targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.CHARGE_LIMIT)) run("charge limit " + Features.chargeLimit() + "%", () -> kashi.chargeLimit(targets));
            if (in(here, MAIN) && Features.enabled(Features.FORCE_CN_PERM)) run("China permission editor row", () -> kashi.forceCnPermissions(targets));
            if (Features.enabled(Features.PANEL_GLASS_BLUR)) run("toolbox glass blur", () -> kashi.panelGlassBlur(targets));
            if (Features.enabled(Features.GAME_MEDIA)) run("game toolbox media controls", () -> kashi.gameMedia(targets));
            if (Features.enabled(Features.GAME_SESSION_SUMMARY)) run("game session summary", () -> kashi.gameSession(targets));
            if (Features.enabled(Features.GAME_SHADE_BUTTON)) run("game toolbox shade button", () -> kashi.gameShade(targets));
            if (in(here, MAIN | REMOTE | UI)) KashiSecurityHooks.restoreHeadsUp(hooks);
            if (Features.enabled(Features.VIDEO_NO_HEADSUP)) run("no heads-up during videos", () -> kashi.videoHeadsUp(targets));
            if (in(here, MAIN | UI) && Features.enabled(Features.DOCK)) run("sidebar 50 apps (new)", () -> dockLimitNew(targets));
            if (Features.enabled(Features.GT_HDR)) run("game HDR", () -> alwaysTrue(targets, "gt_hdr", "support_displayfeature_gamemode_HDR"));
            if (Features.enabled(Features.GT_SUPER_RES)) run("super resolution", () -> superResolution(targets));
            if (Features.enabled(Features.GT_DYNAMIC_PERF)) run("dynamic performance", () -> alwaysTrue(targets, "gt_dynperf", "persist.sys.smartop.support_dynamic_performance"));
            if (Features.enabled(Features.GT_TOUCH)) run("game touch", () -> alwaysTrue(targets, "gt_touch", "support_touchfeature_gamemode"));
            if (Features.enabled(Features.GT_MI_TIME)) run("game Mi time", () -> alwaysTrue(targets, "gt_mitime", "support_game_mi_time"));
            if (in(here, MAIN) && Features.enabled(Features.APP_INFO)) run("hide duplicate default row", () -> hideDuplicateDefaultRow(targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.ROOT_CHECK_OFF)) {
                run("root check off", () -> alwaysFalse(targets, "root_check", "key_check_item_root"));
                rootBinaryCheckOff(targets);
            }
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.USB_INSTALL_CHECK_OFF)) run("USB install check off", () -> alwaysFalse(targets, "usb_install_check", "permcenter_install_intercept_enabled"));
            if (in(here, MAIN) && Features.enabled(Features.SECOND_SPACE)) run("second space", () -> secondSpace(targets));
            if (in(here, REMOTE) && Features.enabled(Features.DATA_USAGE)) run("data usage in control center", () -> dataUsage(targets));
            if (in(here, MAIN) && (Features.enabled(Features.TOOLBOX) || Features.enabled(Features.CAR_SICKNESS)))
                run("toolbox layout", () -> new ToolboxHooks(hooks, loader).install(targets));
            for (Check check : CHECKS) {
                if (checkRequiresTelephony(check.name()) && !hasTelephony) continue;
                if (in(here, check.processes()) && Features.enabled(check.feature())) run(check.name(), () -> answer(targets, check));
            }
            SecurityExtraHooks extra = new SecurityExtraHooks(hooks, loader);
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.SMART_CHARGE)) run("smart charge", () -> extra.smartCharge(targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.SUPER_WIRELESS) && Features.allowWirelessCharging()) run("super wireless charge", () -> extra.superWireless(targets));
            if (Features.enabled(Features.GAME_MODES)) {
                run("Wild Boost support", () -> extra.wildBoost(targets));
                run("Game Turbo Efficiency Boost", () -> extra.efficiencyBoost(targets));
            }
            if (Features.enabled(Features.GAME_TOAST_OFF)) run("game toasts off", () -> extra.gameToasts(targets));
            if (Features.enabled(Features.GAME_MACRO)) run("macro for all games", () -> extra.macroAllGames(targets));
            if (Features.enabled(Features.GT_EXTRAS)) run("crosshair service", () -> extra.crosshairService(targets));
            if (Features.enabled(Features.VIDEO_TEMP_LIMIT)) run("video toolbox temperature", () -> extra.videoTemperature(targets));
            if (Features.enabled(Features.VIDEO_DOLBY)) run("video Dolby", () -> extra.videoDolby(targets));
            if (Features.enabled(Features.VIDEO_THEATRE)) run("new video box", () -> extra.newVideoBox(targets));
            if (Features.enabled(Features.VIDEO_MUSIC_RADAR)) run("video background music recognition", () -> extra.videoMusicRadar(targets));
            if (Features.enabled(Features.VIDEO_SCREEN_OFF_SOUND)) run("video screen-off sound", () -> extra.screenOffSound(targets));
            if (Features.enabled(Features.CALL_TOOLBOX)) run("call beauty", () -> extra.callBeauty(targets));
            if (Features.enabled(Features.CALL_NOISE_REDUCTION)) run("call noise reduction", () -> extra.callNoiseReduction(targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.BATTERY_LIFE)) run("low temperature endurance", () -> extra.lowTempEndurance(targets));
            if (in(here, MAIN | REMOTE) && Features.enabled(Features.CAR_SICKNESS)) run("car sickness relief", () -> extra.carSickness(targets));
        } catch (Throwable failure) {
            hooks.error("Method scan unavailable; scanned features stay off", failure);
        }
    }

    private static boolean in(int here, int processes) { return (here & processes) != 0; }

    private interface Step { void run() throws Throwable; }

    /** A device check found by the text it uses, and the answer the modded Security app gave. */
    private record Check(String feature, String name, boolean value, String... strings) {
        /** Game Turbo and video tools are asked in the services (.remote) and the sidebar (:ui); the rest in the app and its services. */
        int processes() {
            return switch (feature) {
                case Features.VIDEO_TOOLBOX, Features.VIDEO_THEATRE, Features.VIDEO_MEMC,
                     Features.VIDEO_SUPER_RES, Features.VIDEO_CONTOURS, Features.CALL_TOOLBOX, Features.GAME_MODES, Features.GT_EXTRAS, Features.GAME_NETWORK -> MAIN | REMOTE | UI;
                default -> MAIN | REMOTE;
            };
        }
    }

    private static final Check[] CHECKS = {
            // Video toolbox, theatre mode (Dolby, 3D LUT) and video effects.
            new Check(Features.VIDEO_TOOLBOX, "video toolbox", true, "is_support_video_tool_box"),
            new Check(Features.VIDEO_THEATRE, "theatre 3D", true, "isSupportCinemaVisionWith3d: "),
            new Check(Features.VIDEO_THEATRE, "theatre", true, "Immersive="),
            new Check(Features.VIDEO_MEMC, "frame insertion", true, "debug.config.media.video.frc.support"),
            new Check(Features.VIDEO_MEMC, "frame insertion hw", true, "ro.vendor.media.video.frc.support"),
            new Check(Features.VIDEO_MEMC, "MEMC", true, "debug.config.media.video.mimemc.support"),
            new Check(Features.VIDEO_SUPER_RES, "AI picture", true, "debug.config.media.video.ais.support"),
            new Check(Features.VIDEO_CONTOURS, "AI enhance", true, "debug.config.media.video.aie.support"),
            new Check(Features.VIDEO_CONTOURS, "video processing", true, "ro.vendor.media.video.vpp.support"),
            new Check(Features.VIDEO_TOOLBOX, "call AI picture", true, "isSupportConversationAIS return false cause of pkgName is null"),
            // Call toolbox: hand gestures and effects in video calls.
            new Check(Features.CALL_TOOLBOX, "call gestures", true, "persist.vendor.camera.gesture.emoji.support"),
            // Wild Boost and the Balanced / Performance switch.
            new Check(Features.GAME_MODES, "Wild Boost", true, "isSupport wild model "),
            new Check(Features.GAME_MODES, "game mode switch", true, "isSupportGameModeChange = "),
            new Check(Features.GAME_MODES, "performance mode", true, "isSupportPerformanceMode = "),
            // Game Turbo tools.
            new Check(Features.GT_EXTRAS, "crosshair", true, "support_game_gunsight"),
            new Check(Features.GT_EXTRAS, "paper eye care", true, "support_paper_eyecare"),
            new Check(Features.GT_EXTRAS, "video DFPS", true, "support_video_dfps"),
            new Check(Features.GT_EXTRAS, "game HDR (MTK)", true, "ro.vendor.pq.disp_game_HDR_support"),
            new Check(Features.GT_EXTRAS, "Mirihi", true, "hasMirihiSupport"),
            new Check(Features.GT_EXTRAS, "dual SIM DSDA", true, "miui_dsda"),
            new Check(Features.GT_EXTRAS, "enhanced DSDA", true, "isEnhancedDsdaSupported"),
            new Check(Features.GT_EXTRAS, "second SIM call reject", true, "isViceImsAutoRejectSupport"),
            new Check(Features.GT_EXTRAS, "GWSD", true, "isGwsdSupport"),
            new Check(Features.GT_EXTRAS, "game wallpaper", false, "remove_vgpaper"),
            // Game Turbo network tools: Wi-Fi low latency, RPS network mode, network optimisation.
            new Check(Features.GAME_NETWORK, "Wi-Fi low latency", true, "support_wifi_low_latency_mode"),
            new Check(Features.GAME_NETWORK, "network RPS mode", true, "support_network_rps_mode"),
            new Check(Features.GAME_NETWORK, "network optimisation", true, "isSupportNetworkOpt : "),
            // Battery life and power tools.
            new Check(Features.BATTERY_LIFE, "battery life", true, "isBatteryLifeFunctionSupported"),
            new Check(Features.POWER_EXTRAS, "hang up with screen off", true, "support hangup while screen off: "),
            new Check(Features.POWER_EXTRAS, "port moisture", true, "isSupport portDamp = "),
            new Check(Features.POWER_EXTRAS, "smart FPS", true, "support_smart_fps"),
            // Storage defragmentation (FBO).
            new Check(Features.FBO, "FBO rules", true, "Fbo cloud rules = "),
            new Check(Features.FBO, "FBO state", true, "FBO_STATE_OPEN"),
    };

    static boolean checkRequiresTelephony(String checkName) {
        if (checkName == null) return false;
        return switch (checkName) {
            case "dual SIM DSDA", "enhanced DSDA", "second SIM call reject", "GWSD",
                    "hang up with screen off", "call gestures" -> true;
            default -> false;
        };
    }

    private void answer(DexTargets targets, Check check) throws Throwable {
        List<Method> methods = targets.usingStrings("check_" + check.name(), "boolean", check.strings());
        if (methods.isEmpty()) throw new NoSuchMethodException("No check uses " + String.join(", ", check.strings()));
        for (Method method : methods) hooks.constant(method, check.value());
    }

    /**
     * Control Center / notification shade show "used this month" only when the data plan answer says
     * type 2 (used, no plan). Without a carrier brand set up the app answers -1 and they stay empty;
     * the modded app answered 2 there.
     */
    private void dataUsage(DexTargets targets) throws Throwable {
        List<Method> methods = targets.usingStrings("data_usage", "java.lang.String[]", "query data usage ");
        if (methods.isEmpty()) throw new NoSuchMethodException("Traffic details method not found");
        for (Method method : methods) {
            hooks.install(method, chain -> {
                Object result = chain.proceed();
                if (result instanceof String[] details && details.length == 3
                        && "-1".equals(details[2]) && details[0] != null && !details[0].isEmpty()) {
                    details[2] = "2";
                }
                return result;
            });
        }
    }

    /**
     * App info page as in the modded app: the package name under the version, a row of Open / Path /
     * Open by default buttons inside the app card, and the stock Disable item (hidden for most apps)
     * in the bottom bar.
     */
    private void appInfoActions() throws Throwable {
        Class<?> fragment = Class.forName("com.miui.appmanager.fragment.ApplicationsDetailsFragment", false, loader);
        Class<?> title = Class.forName("com.miui.appmanager.widget.AppDetailTitlePreference", false, loader);
        Method bind = null;
        for (Method method : title.getDeclaredMethods()) {
            if (method.getName().equals("onBindViewHolder") && method.getParameterCount() == 1) bind = method;
        }
        if (bind == null) throw new NoSuchMethodException("AppDetailTitlePreference.onBindViewHolder");
        java.util.List<Field> textFields = new java.util.ArrayList<>();
        for (Field field : title.getDeclaredFields()) {
            if (field.getType() == android.widget.TextView.class) {
                field.setAccessible(true);
                textFields.add(field);
            }
        }
        hooks.install(bind, chain -> {
            Object result = chain.proceed();
            try {
                for (Field field : textFields) {
                    android.widget.TextView text = (android.widget.TextView) field.get(chain.getThisObject());
                    if (text == null) continue;
                    String name = idName(text);
                    if ("app_manager_details_appversion".equals(name)) {
                        decorateHeader(text);
                        break;
                    }
                }
            } catch (Throwable failure) {
                hooks.error("app info header", failure);
            }
            return result;
        });
        if (!Features.enabled(Features.APP_INFO)) return;
        // Bottom bar: the stock Disable item (id 6) and the top Share item are hidden for many apps
        // (Disable for most user apps, Share for system apps and split APKs). Both stay visible here
        // and both are handled by XSecurity, so they work for every app.
        Field[] menuFields = menuItemFields(fragment);
        Method activityOf = fragment.getMethod("getActivity");
        hooks.install(fragment.getMethod("onCreateOptionsMenu", android.view.Menu.class, android.view.MenuInflater.class), chain -> {
            Object result = chain.proceed();
            try {
                Object self = chain.getThisObject();
                android.view.Menu menu = (android.view.Menu) chain.getArg(0);
                android.app.Activity host = (android.app.Activity) activityOf.invoke(self);
                if (host == null) return result;
                pinVisible(self, menuFields, menu.findItem(DISABLE_ID));
                int share = shareId(host);
                if (share != 0) pinVisible(self, menuFields, menu.findItem(share));
                String pkg = packageOf(host);
                android.view.MenuItem disable = menu.findItem(DISABLE_ID);
                if (disable != null && pkg != null) disable.setTitle(disableTitle(host, isDisabled(host, pkg)));
            } catch (Throwable failure) {
                hooks.error("app info menu", failure);
            }
            return result;
        });
        Method selected = null;
        for (Method method : fragment.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 1 && types[0] == android.view.MenuItem.class && method.getReturnType() == void.class) {
                if (selected == null || method.getName().equals("optionsItemSelected")) selected = method;
            }
        }
        if (selected == null) throw new NoSuchMethodException("ApplicationsDetailsFragment.optionsItemSelected");
        hooks.install(selected, chain -> {
            try {
                android.view.MenuItem item = (android.view.MenuItem) chain.getArg(0);
                android.app.Activity host = (android.app.Activity) activityOf.invoke(chain.getThisObject());
                String pkg = packageOf(host);
                if (item != null && host != null && pkg != null) {
                    boolean tr = "tr".equals(Locale.getDefault().getLanguage());
                    if (item.getItemId() == DISABLE_ID) {
                        toggleEnabled(host, pkg, item, tr);
                        return null;
                    }
                    int share = shareId(host);
                    if (share != 0 && item.getItemId() == share) {
                        shareApk(host, pkg, tr);
                        return null;
                    }
                }
            } catch (Throwable failure) {
                hooks.error("app info menu action", failure);
            }
            return chain.proceed();
        });
        attachAppBlurToggle(fragment, activityOf);
    }

    /** Adds a per-app "Blur app previews" switch inside ApplicationsDetailsFragment toggling miui_recents_privacy_thumbnail_blur. */
    private void attachAppBlurToggle(Class<?> fragment, Method activityOf) {
        try {
            Method initView = fragment.getDeclaredMethod("initView");
            Method findPref = fragment.getMethod("findPreference", CharSequence.class);
            Method getScreen = fragment.getMethod("getPreferenceScreen");
            Class<?> prefCls = Class.forName("androidx.preference.Preference", false, loader);
            Class<?> groupCls = Class.forName("androidx.preference.PreferenceGroup", false, loader);
            Class<?> checkCls = Class.forName("androidx.preference.CheckBoxPreference", false, loader);
            Constructor<?> newCheck = checkCls.getConstructor(Context.class);
            Method setKey = prefCls.getMethod("setKey", String.class);
            Method setTitle = prefCls.getMethod("setTitle", CharSequence.class);
            Method setPersistent = prefCls.getMethod("setPersistent", boolean.class);
            Method setChecked = checkCls.getMethod("setChecked", boolean.class);
            Method addPref = groupCls.getMethod("addPreference", prefCls);
            Method setOnChange = null;
            for (Method m : prefCls.getMethods()) {
                if (m.getName().equals("setOnPreferenceChangeListener") && m.getParameterCount() == 1) {
                    setOnChange = m;
                    break;
                }
            }
            final Method onChange = setOnChange;
            hooks.install(initView, chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    android.app.Activity host = (android.app.Activity) activityOf.invoke(self);
                    String pkg = packageOf(host);
                    if (host == null || pkg == null || findPref.invoke(self, "xsecurity_app_blur") != null) return res;
                    Object parent = findPref.invoke(self, "app_detail_perm_category");
                    if (parent == null) parent = getScreen.invoke(self);
                    if (parent == null) return res;

                    Object toggle = newCheck.newInstance(host);
                    setKey.invoke(toggle, "xsecurity_app_blur");
                    setPersistent.invoke(toggle, false);
                    setTitle.invoke(toggle, blurPreviewLabel());
                    setChecked.invoke(toggle, isAppPreviewBlurred(host, pkg));
                    if (onChange != null && onChange.getParameterTypes()[0].isInterface()) {
                        java.lang.ref.WeakReference<Context> ctxRef = new java.lang.ref.WeakReference<>(host.getApplicationContext());
                        Object listener = java.lang.reflect.Proxy.newProxyInstance(loader,
                                new Class<?>[] {onChange.getParameterTypes()[0]}, (proxy, m, args) -> {
                                    switch (m.getName()) {
                                        case "hashCode": return System.identityHashCode(proxy);
                                        case "equals": return args != null && args.length == 1 && proxy == args[0];
                                        case "toString": return "xsecurity_app_blur";
                                        default:
                                            Context c = ctxRef.get();
                                            if (c != null && args != null && args.length >= 2 && args[1] instanceof Boolean b) {
                                                setAppPreviewBlurred(c, pkg, b);
                                            }
                                            return true;
                                    }
                                });
                        onChange.invoke(toggle, listener);
                    }
                    addPref.invoke(parent, toggle);
                } catch (Throwable ignored) { }
                return res;
            });
        } catch (Throwable ignored) { }
    }

    private static String blurPreviewLabel() {
        return switch (Locale.getDefault().getLanguage()) {
            case "tr" -> "Uygulama önizlemesini bulanıklaştır";
            case "ru" -> "Размывать миниатюру в недавних";
            case "es" -> "Desenfocar vista previa";
            case "zh" -> "模糊应用预览";
            default -> "Blur app previews";
        };
    }

    private static final String RECENTS_BLUR_KEY = "miui_recents_privacy_thumbnail_blur";

    /**
     * Security keeps the list in Settings.System and writes it at every start; it empties the
     * Settings.Secure copy, which only older versions read. So Secure counts only while System has none.
     */
    private static boolean isAppPreviewBlurred(Context ctx, String pkg) {
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            String list = android.provider.Settings.System.getString(resolver, RECENTS_BLUR_KEY);
            if (list == null) list = android.provider.Settings.Secure.getString(resolver, RECENTS_BLUR_KEY);
            return blurList(list).contains(pkg);
        } catch (Throwable ignored) { }
        return false;
    }

    private static void setAppPreviewBlurred(Context ctx, String pkg, boolean blur) {
        try {
            android.content.ContentResolver resolver = ctx.getContentResolver();
            String list = android.provider.Settings.System.getString(resolver, RECENTS_BLUR_KEY);
            if (list != null) {
                android.provider.Settings.System.putString(resolver, RECENTS_BLUR_KEY, withBlur(list, pkg, blur));
            } else {
                list = android.provider.Settings.Secure.getString(resolver, RECENTS_BLUR_KEY);
                android.provider.Settings.Secure.putString(resolver, RECENTS_BLUR_KEY, withBlur(list, pkg, blur));
            }
        } catch (Throwable ignored) { }
    }

    static java.util.Set<String> blurList(String raw) {
        java.util.Set<String> set = new java.util.LinkedHashSet<>();
        if (raw == null) return set;
        for (String item : raw.split(",")) {
            String t = item.trim();
            if (!t.isEmpty()) set.add(t);
        }
        return set;
    }

    static String withBlur(String raw, String pkg, boolean blur) {
        java.util.Set<String> set = blurList(raw);
        if (blur) set.add(pkg); else set.remove(pkg);
        return String.join(",", set);
    }

    private static final int DISABLE_ID = 6;
    /** Apps whose loss leaves the phone unusable or unable to undo it: never disabled from here. */
    private static final java.util.Set<String> CORE_APPS = java.util.Set.of(
            "android", "com.android.systemui", "com.android.settings", "com.android.phone",
            "com.miui.securitycenter", "com.miui.home", "com.android.providers.settings",
            "com.lbe.security.miui", "com.miui.packageinstaller", "com.android.packageinstaller",
            "com.google.android.packageinstaller", "com.android.permissioncontroller",
            "com.google.android.permissioncontroller", "io.github.leekin2.xsecurity",
            "io.github.leekin2.xapps");

    private static Field[] menuItemFields(Class<?> fragment) {
        java.util.List<Field> fields = new java.util.ArrayList<>();
        for (Field field : fragment.getDeclaredFields()) {
            if (field.getType() == android.view.MenuItem.class && !Modifier.isStatic(field.getModifiers())) {
                field.setAccessible(true);
                fields.add(field);
            }
        }
        return fields.toArray(new Field[0]);
    }

    /**
     * Shows the item and swaps the fragment's own reference to it for a view that ignores "hide" and
     * "disable", so the stock code (which checks again later) cannot take it away.
     */
    private static void pinVisible(Object fragment, Field[] fields, android.view.MenuItem item) throws IllegalAccessException {
        if (item == null) return;
        item.setVisible(true);
        item.setEnabled(true);
        for (Field field : fields) {
            if (field.get(fragment) != item) continue;
            Object pinned = java.lang.reflect.Proxy.newProxyInstance(android.view.MenuItem.class.getClassLoader(),
                    new Class<?>[]{android.view.MenuItem.class}, (proxy, method, args) -> {
                        String name = method.getName();
                        if ((name.equals("setVisible") || name.equals("setEnabled")) && args != null && args.length == 1) {
                            method.invoke(item, true);
                            return proxy;
                        }
                        if (name.equals("equals") && args != null && args.length == 1) return args[0] == proxy || args[0] == item;
                        if (name.equals("hashCode") && args == null) return item.hashCode();
                        Object answer = method.invoke(item, args);
                        return answer == item ? proxy : answer;
                    });
            field.set(fragment, pinned);
        }
    }

    private static int shareId(Context context) {
        if (context == null) return 0;
        return context.getResources().getIdentifier("app_share", "id", context.getPackageName());
    }

    private static boolean isDisabled(Context context, String pkg) {
        try {
            int state = context.getPackageManager().getApplicationEnabledSetting(pkg);
            return state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED
                    || state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER
                    || state == android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_UNTIL_USED;
        } catch (Throwable unknown) {
            return false;
        }
    }

    /** The Security app's own "Disable" / "Enable" words. */
    private static CharSequence disableTitle(Context context, boolean disabled) {
        boolean tr = "tr".equals(Locale.getDefault().getLanguage());
        return disabled ? stockString(context, "app_manager_enable_text", tr ? "Etkinleştir" : "Enable")
                : stockString(context, "app_manager_disable_text", tr ? "Devre dışı" : "Disable");
    }

    private static String stockString(Context context, String name, String fallback) {
        int id = context.getResources().getIdentifier(name, "string", context.getPackageName());
        return id != 0 ? context.getString(id) : fallback;
    }

    /** Disable / enable as the stock page does (the Security app may change any app's state). */
    private static void toggleEnabled(android.app.Activity host, String pkg, android.view.MenuItem item, boolean tr) {
        if (CORE_APPS.contains(pkg)) {
            android.widget.Toast.makeText(host, tr ? "Bu sistem uygulaması devre dışı bırakılamaz" : "This system app cannot be disabled",
                    android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        boolean disabled = isDisabled(host, pkg);
        Runnable apply = () -> {
            try {
                host.getPackageManager().setApplicationEnabledSetting(pkg, disabled
                        ? android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DEFAULT
                        : android.content.pm.PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER, 0);
                boolean now = isDisabled(host, pkg);
                if (now == disabled) throw new IllegalStateException(tr ? "durum değişmedi" : "state unchanged");
                item.setTitle(disableTitle(host, now));
                android.widget.Toast.makeText(host, now
                        ? stockString(host, "app_manager_disabled", tr ? "Devre dışı bırakıldı" : "Disabled")
                        : stockString(host, "app_manager_enabled", tr ? "Etkinleştirildi" : "Enabled"), android.widget.Toast.LENGTH_SHORT).show();
            } catch (Throwable denied) {
                android.widget.Toast.makeText(host, (tr ? "Yapılamadı: " : "Failed: ") + denied.getMessage(), android.widget.Toast.LENGTH_LONG).show();
            }
        };
        if (disabled) {
            apply.run();
            return;
        }
        String title = stockString(host, "app_manager_disable_dlg_title", tr ? "Uygulama devre dışı bırakılsın mı?" : "Disable this app?");
        String text = stockString(host, "app_disable_dlg_text",
                tr ? "Devre dışı bırakılan uygulama, yeniden etkinleştirilene kadar çalışmaz." : "A disabled app stops working until you enable it again.");
        String positive = stockString(host, "app_disable_dlg_positive", tr ? "Devre dışı bırak" : "Disable");
        dialog(host, title, text, positive, apply);
    }

    /**
     * Shares the APK of any app. The Security app's file provider only reaches /data/app, so the APK
     * is copied under a readable name to its shared cache folder ("security_share") first.
     */
    private static volatile android.os.Handler mainHandler;

    private static android.os.Handler mainHandler() {
        android.os.Handler h = mainHandler;
        if (h == null) {
            h = new android.os.Handler(android.os.Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    private static void shareApk(android.app.Activity host, String pkg, boolean tr) {
        Context app = host.getApplicationContext();
        java.lang.ref.WeakReference<android.app.Activity> hostRef = new java.lang.ref.WeakReference<>(host);
        android.widget.Toast.makeText(app, tr ? "APK hazırlanıyor…" : "Preparing APK…", android.widget.Toast.LENGTH_SHORT).show();
        new Thread(() -> {
            try {
                android.content.pm.PackageManager pm = app.getPackageManager();
                android.content.pm.PackageInfo info = pm.getPackageInfo(pkg, 0);
                if (info == null || info.applicationInfo == null || info.applicationInfo.sourceDir == null) {
                    throw new java.io.IOException("APK path unavailable");
                }
                String label = String.valueOf(info.applicationInfo.loadLabel(pm)).replaceAll("[^\\p{L}\\p{N}._ -]", "_").trim();
                if (label.isEmpty()) label = pkg;
                String ver = info.versionName == null ? "" : info.versionName.replaceAll("[^\\p{L}\\p{N}._ -]", "_").trim();
                if (ver.isEmpty()) ver = String.valueOf(info.getLongVersionCode());
                java.io.File extCache = app.getExternalCacheDir();
                if (extCache == null) throw new java.io.IOException("external cache unavailable");
                java.io.File folder = new java.io.File(extCache, "security_share");
                if (!folder.isDirectory() && !folder.mkdirs()) throw new java.io.IOException("no share folder");
                java.io.File[] old = folder.listFiles();
                if (old != null) for (java.io.File file : old) if (file.getName().endsWith(".apk")) file.delete();
                java.io.File copy = new java.io.File(folder, label + "_" + ver + ".apk");
                java.nio.file.Files.copy(new java.io.File(info.applicationInfo.sourceDir).toPath(), copy.toPath(),
                        java.nio.file.StandardCopyOption.REPLACE_EXISTING);
                android.net.Uri uri = new android.net.Uri.Builder().scheme("content")
                        .authority("com.miui.securitycenter.zman.fileProvider")
                        .encodedPath("/cache/" + android.net.Uri.encode(copy.getName())).build();
                mainHandler().post(() -> {
                    android.app.Activity activity = hostRef.get();
                    if (activity == null || activity.isFinishing() || activity.isDestroyed()) return;
                    try {
                        android.content.Intent send = new android.content.Intent(android.content.Intent.ACTION_SEND);
                        send.setType("application/vnd.android.package-archive");
                        send.putExtra(android.content.Intent.EXTRA_STREAM, uri);
                        send.setClipData(android.content.ClipData.newRawUri(copy.getName(), uri));
                        send.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        android.content.Intent chooser = android.content.Intent.createChooser(send, null);
                        chooser.addFlags(android.content.Intent.FLAG_GRANT_READ_URI_PERMISSION);
                        activity.startActivity(chooser);
                    } catch (Throwable failure) {
                        android.widget.Toast.makeText(app, String.valueOf(failure.getMessage()), android.widget.Toast.LENGTH_LONG).show();
                    }
                });
            } catch (Throwable failure) {
                mainHandler().post(() -> android.widget.Toast.makeText(app, (tr ? "Paylaşılamadı: " : "Cannot share: ") + failure.getMessage(),
                        android.widget.Toast.LENGTH_LONG).show());
            }
        }, "XSecurity-share").start();
    }

    /** A dialog in the Security app's own HyperOS style (dark in dark mode); plain Android dialog as fallback. */
    private static void dialog(android.app.Activity host, CharSequence title, CharSequence message,
                               CharSequence positive, Runnable onPositive) {
        android.content.DialogInterface.OnClickListener ok = (d, w) -> onPositive.run();
        CharSequence cancel = host.getText(android.R.string.cancel);
        try {
            Class<?> builder = Class.forName("miuix.appcompat.app.AlertDialog$Builder", true, host.getClassLoader());
            Object b = builder.getConstructor(Context.class).newInstance(host);
            builder.getMethod("setTitle", CharSequence.class).invoke(b, title);
            builder.getMethod("setMessage", CharSequence.class).invoke(b, message);
            builder.getMethod("setPositiveButton", CharSequence.class, android.content.DialogInterface.OnClickListener.class).invoke(b, positive, ok);
            builder.getMethod("setNegativeButton", CharSequence.class, android.content.DialogInterface.OnClickListener.class).invoke(b, cancel, null);
            builder.getMethod("show").invoke(b);
            return;
        } catch (Throwable unavailable) {
            // Not a HyperOS build of the app: plain dialog below.
        }
        new android.app.AlertDialog.Builder(host, android.R.style.Theme_DeviceDefault_DayNight)
                .setTitle(title).setMessage(message)
                .setPositiveButton(positive, ok)
                .setNegativeButton(cancel, null)
                .show();
    }

    private static String idName(android.view.View view) {
        try {
            return view.getId() == android.view.View.NO_ID ? null : view.getResources().getResourceEntryName(view.getId());
        } catch (Throwable unknown) {
            return null;
        }
    }

    private static android.app.Activity activityOf(Context context) {
        while (context instanceof android.content.ContextWrapper) {
            if (context instanceof android.app.Activity) return (android.app.Activity) context;
            context = ((android.content.ContextWrapper) context).getBaseContext();
        }
        return null;
    }

    /** Header layout: [icon | label, version] → [icon | label, version, package] over a button row. */
    private void decorateHeader(android.widget.TextView version) {
        android.view.ViewGroup column = (android.view.ViewGroup) version.getParent();
        if (column == null || !(column.getParent() instanceof android.widget.LinearLayout)) return;
        android.widget.LinearLayout root = (android.widget.LinearLayout) column.getParent();
        // Already split into [icon | texts] over the buttons: the card root is one level up.
        if ("xsecurity_top".equals(root.getTag()) && root.getParent() instanceof android.widget.LinearLayout) {
            root = (android.widget.LinearLayout) root.getParent();
        }
        android.app.Activity host = activityOf(root.getContext());
        String pkg = packageOf(host);
        if (host == null || pkg == null) return;
        bindAppIcon(root, host, pkg);
        boolean details = Features.enabled(Features.APP_INFO);
        boolean buttons = details && Features.enabled(Features.APP_INFO_BUTTONS);
        HeaderStamp stamp = new HeaderStamp(pkg, details, buttons);
        // Preference rebinds must not rebuild the views or toggle the stock row visible/hidden.
        // Doing so schedules another bind, cancels in-flight touches and repeats indefinitely.
        if (stamp.equals(root.getTag(0x58534545))) return;
        android.view.View oldPackage = column.findViewWithTag("xsecurity_pkg");
        if (oldPackage != null) column.removeView(oldPackage);
        android.view.View oldRow = root.findViewWithTag("xsecurity_actions");
        if (oldRow != null) root.removeView(oldRow);

        if (!details) {
            root.setTag(0x58534545, stamp);
            headerActions.remove(host);
            refreshDefaultRow.accept(host);
            return;
        }

        android.widget.TextView packageLine = new android.widget.TextView(host);
        packageLine.setTag("xsecurity_pkg");
        packageLine.setText(pkg);
        packageLine.setTextSize(android.util.TypedValue.COMPLEX_UNIT_PX, version.getTextSize());
        packageLine.setTextColor(version.getCurrentTextColor());
        packageLine.setSingleLine(true);
        packageLine.setEllipsize(android.text.TextUtils.TruncateAt.MIDDLE);
        packageLine.setTextIsSelectable(true);
        column.addView(packageLine, column.indexOfChild(version) + 1, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));

        if (!buttons) {
            root.setTag(0x58534545, stamp);
            headerActions.remove(host);
            refreshDefaultRow.accept(host);
            return;
        }
        if (root.getOrientation() == android.widget.LinearLayout.HORIZONTAL) {
            // Move icon and texts into their own line so the buttons can sit under them.
            android.widget.LinearLayout top = new android.widget.LinearLayout(host);
            top.setOrientation(android.widget.LinearLayout.HORIZONTAL);
            top.setTag("xsecurity_top");
            while (root.getChildCount() > 0) {
                android.view.View child = root.getChildAt(0);
                android.view.ViewGroup.LayoutParams params = child.getLayoutParams();
                root.removeViewAt(0);
                top.addView(child, params);
            }
            root.setOrientation(android.widget.LinearLayout.VERTICAL);
            root.addView(top, new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        }
        android.widget.LinearLayout row = actionRow(host, pkg);
        row.setTag("xsecurity_actions");
        root.addView(row, new android.widget.LinearLayout.LayoutParams(
                android.view.ViewGroup.LayoutParams.MATCH_PARENT, android.view.ViewGroup.LayoutParams.WRAP_CONTENT));
        root.setTag(0x58534545, stamp);
        headerActions.put(host, pkg);
        refreshDefaultRow.accept(host);
    }

    private record HeaderStamp(String packageName, boolean details, boolean buttons) { }

    private final java.util.Map<android.app.Activity, String> headerActions = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private final java.util.Map<android.app.Activity, java.lang.ref.WeakReference<Object>> detailFragments = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
    private volatile java.util.function.Consumer<android.app.Activity> refreshDefaultRow = host -> {};

    private static void bindAppIcon(android.view.ViewGroup root, android.app.Activity host, String pkg) {
        if (!Features.enabled(Features.APP_ICON_LAUNCH)) return;
        for (String name : new String[]{"app_manager_details_appicon", "app_manager_details_app_icon", "app_icon"}) {
            int id = host.getResources().getIdentifier(name, "id", host.getPackageName());
            android.view.View icon = id == 0 ? null : root.findViewById(id);
            if (!(icon instanceof android.widget.ImageView)) continue;
            icon.setOnClickListener(v -> {
                if (Features.enabled(Features.APP_ICON_LAUNCH)) launchApp(host, pkg, "tr".equals(Locale.getDefault().getLanguage()));
            });
            return;
        }
    }

    private static String packageOf(android.app.Activity host) {
        return host == null || host.getIntent() == null ? null : host.getIntent().getStringExtra("package_name");
    }

    private static android.widget.LinearLayout actionRow(android.app.Activity host, String pkg) {
        boolean tr = "tr".equals(Locale.getDefault().getLanguage());
        float density = host.getResources().getDisplayMetrics().density;
        boolean night = (host.getResources().getConfiguration().uiMode
                & android.content.res.Configuration.UI_MODE_NIGHT_MASK) == android.content.res.Configuration.UI_MODE_NIGHT_YES;
        int ink = night ? 0xFFE6E6E6 : 0xFF1A1A1A;
        int tile = night ? 0xFF333333 : 0xFFF0F0F0;
        android.widget.LinearLayout row = new android.widget.LinearLayout(host);
        row.setOrientation(android.widget.LinearLayout.HORIZONTAL);
        row.setPadding(0, Math.round(4 * density), 0, Math.round(16 * density));
        String[][] items = {
                {"open", tr ? "Aç" : "Open"},
                {"path", tr ? "Yol" : "Path"},
                {"default", tr ? "Varsayılan aç" : "Open by default"},
        };
        for (int i = 0; i < items.length; i++) {
            android.widget.LinearLayout button = new android.widget.LinearLayout(host);
            button.setOrientation(android.widget.LinearLayout.VERTICAL);
            button.setGravity(android.view.Gravity.CENTER);
            int pad = Math.round(12 * density);
            button.setPadding(Math.round(4 * density), pad, Math.round(4 * density), pad);
            android.graphics.drawable.GradientDrawable background = new android.graphics.drawable.GradientDrawable();
            background.setCornerRadius(16 * density);
            background.setColor(tile);
            android.content.res.ColorStateList ripple = android.content.res.ColorStateList.valueOf(night ? 0x33FFFFFF : 0x22000000);
            button.setBackground(new android.graphics.drawable.RippleDrawable(ripple, background, null));
            android.widget.ImageView icon = new android.widget.ImageView(host);
            icon.setImageDrawable(ActionIcons.load(host, items[i][0], ink));
            int size = Math.round(24 * density);
            button.addView(icon, new android.widget.LinearLayout.LayoutParams(size, size));
            android.widget.TextView label = new android.widget.TextView(host);
            label.setText(items[i][1]);
            label.setTextColor(ink);
            label.setGravity(android.view.Gravity.CENTER);
            label.setMaxLines(1);
            label.setAutoSizeTextTypeUniformWithConfiguration(9, 13, 1, android.util.TypedValue.COMPLEX_UNIT_SP);
            android.widget.LinearLayout.LayoutParams labelParams = new android.widget.LinearLayout.LayoutParams(
                    android.view.ViewGroup.LayoutParams.MATCH_PARENT, Math.round(20 * density));
            labelParams.topMargin = Math.round(6 * density);
            button.addView(label, labelParams);
            final String action = items[i][0];
            button.setOnClickListener(view -> appAction(host, pkg, action, tr));
            android.widget.LinearLayout.LayoutParams params =
                    new android.widget.LinearLayout.LayoutParams(0, android.view.ViewGroup.LayoutParams.WRAP_CONTENT, 1f);
            params.setMargins(i == 0 ? 0 : Math.round(6 * density), 0, i == items.length - 1 ? 0 : Math.round(6 * density), 0);
            row.addView(button, params);
        }
        return row;
    }

    private static void appAction(android.app.Activity host, String pkg, String action, boolean tr) {
        try {
            android.content.pm.PackageManager pm = host.getPackageManager();
            switch (action) {
                case "open": {
                    launchApp(host, pkg, tr);
                    break;
                }
                case "path": {
                    String path = pm.getApplicationInfo(pkg, 0).sourceDir;
                    dialog(host, tr ? "Uygulama yolu" : "App path", path, tr ? "Kopyala" : "Copy", () -> {
                        android.content.ClipboardManager clip = (android.content.ClipboardManager) host.getSystemService(Context.CLIPBOARD_SERVICE);
                        if (clip != null) {
                            clip.setPrimaryClip(android.content.ClipData.newPlainText("path", path));
                            android.widget.Toast.makeText(host, tr ? "Kopyalandı" : "Copied", android.widget.Toast.LENGTH_SHORT).show();
                        }
                    });
                    break;
                }
                case "default": {
                    host.startActivity(new android.content.Intent("android.settings.APP_OPEN_BY_DEFAULT_SETTINGS",
                            android.net.Uri.parse("package:" + pkg)));
                    break;
                }
                default:
                    break;
            }
        } catch (Throwable failure) {
            android.widget.Toast.makeText(host, String.valueOf(failure.getMessage()), android.widget.Toast.LENGTH_LONG).show();
        }
    }

    static void launchApp(android.app.Activity host, String pkg, boolean tr) {
        android.content.Intent launch = host.getPackageManager().getLaunchIntentForPackage(pkg);
        if (launch == null) {
            android.widget.Toast.makeText(host, tr ? "Açılabilir ekranı yok" : "Nothing to open", android.widget.Toast.LENGTH_SHORT).show();
            return;
        }
        launch.addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK | android.content.Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        host.startActivity(launch);
    }

    private static final int DOCK_LIMIT = 50;
    private static volatile java.lang.ref.WeakReference<java.util.List<?>> dockSelected = new java.lang.ref.WeakReference<>(null);

    /**
     * Sidebar (dock) editor: the modded app raised the 10-app limit to 50. The limit is a constant
     * inside the editor's methods, so the hooks make each check see room while fewer than 50 apps
     * are chosen, and the "chosen" grid grows past its 10 fixed slots.
     */
    private void dockLimit() throws Throwable {
        Class<?> activity = Class.forName("com.miui.dock.edit.DockAppEditActivity", false, loader);
        Class<?>[] adapters = resolveDockEditAdapters(activity);
        Class<?> all = adapters[0];
        Class<?> chosen = adapters[1];
        // The chosen list is the one the "chosen" adapter is built on.
        hooks.install(chosen.getConstructor(java.util.List.class), chain -> {
            Object result = chain.proceed();
            dockSelected = new java.lang.ref.WeakReference<>((java.util.List<?>) chain.getArg(0));
            return result;
        });
        Method listOf = null;
        for (Method method : chosen.getDeclaredMethods()) {
            if (method.getParameterCount() == 0 && method.getReturnType() == java.util.List.class) listOf = method;
        }
        final Method chosenList = listOf;
        // 10 fixed slots in the chosen grid: grow with the list.
        hooks.install(chosen.getMethod("getItemCount"), chain -> {
            Object result = chain.proceed();
            if (chosenList != null && result instanceof Integer) {
                java.util.List<?> list = (java.util.List<?>) chosenList.invoke(chain.getThisObject());
                if (list != null) {
                    int wanted = Math.min(DOCK_LIMIT, list.size() + 1);
                    return Math.max((Integer) result, wanted);
                }
            }
            return result;
        });
        // "Can add more" switch of the all-apps grid.
        int switches = 0;
        for (Method method : all.getDeclaredMethods()) {
            if (method.getReturnType() == void.class && method.getParameterCount() == 1
                    && method.getParameterTypes()[0] == boolean.class && Modifier.isPublic(method.getModifiers())) {
                hooks.install(method, chain -> {
                    java.util.List<?> list = dockSelected.get();
                    if (list == null) return chain.proceed();
                    return chain.proceed(new Object[]{list.size() < DOCK_LIMIT});
                });
                switches++;
            }
        }
        // Adding an app returns early at 10: hide the apps past the 9th while it runs.
        Field chosenAdapter = null;
        for (Field field : activity.getDeclaredFields()) {
            if (field.getType() == chosen) { field.setAccessible(true); chosenAdapter = field; }
        }
        final Field adapterField = chosenAdapter;
        Method notifyAll = chosen.getMethod("notifyDataSetChanged");
        int adders = 0;
        for (Method method : activity.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (types.length == 3 && types[0] == all && types[1] == int.class && method.getReturnType() == void.class) {
                hooks.install(method, chain -> {
                    java.util.List<Object> list = (java.util.List<Object>) dockSelected.get();
                    if (list == null || list.size() < 10 || list.size() >= DOCK_LIMIT) return chain.proceed();
                    java.util.List<Object> rest = new java.util.ArrayList<>(list.subList(9, list.size()));
                    list.subList(9, list.size()).clear();
                    Object result;
                    try {
                        result = chain.proceed();
                    } finally {
                        list.addAll(Math.min(9, list.size()), rest);
                    }
                    if (adapterField != null) {
                        Object adapter = adapterField.get(chain.getThisObject());
                        if (adapter != null) notifyAll.invoke(adapter);
                    }
                    return result;
                });
                adders++;
            }
        }
        // "Choose up to 10 apps" text.
        hooks.install(activity.getDeclaredMethod("onCreate", android.os.Bundle.class), chain -> {
            Object result = chain.proceed();
            try {
                android.app.Activity self = (android.app.Activity) chain.getThisObject();
                android.content.res.Resources res = self.getResources();
                int text = res.getIdentifier("tv_desc", "id", self.getPackageName());
                int plural = res.getIdentifier("gd_app_edit_desc_new", "plurals", self.getPackageName());
                android.view.View view = text == 0 ? null : self.findViewById(text);
                if (view instanceof android.widget.TextView && plural != 0) {
                    ((android.widget.TextView) view).setText(res.getQuantityString(plural, DOCK_LIMIT, DOCK_LIMIT));
                }
            } catch (Throwable failure) {
                hooks.error("dock text", failure);
            }
            return result;
        });
        if (switches == 0 || adders == 0) throw new NoSuchMethodException("Dock editor checks not found");
    }

    static Class<?>[] resolveDockEditAdapters(Class<?> activity) throws ClassNotFoundException {
        if (activity == null) throw new ClassNotFoundException("DockAppEditActivity missing");
        Package pkgObj = activity.getPackage();
        String pkgPrefix = pkgObj == null ? "" : pkgObj.getName() + ".";
        java.util.LinkedHashSet<Class<?>> candidates = new java.util.LinkedHashSet<>();
        for (Field field : activity.getDeclaredFields()) {
            Class<?> type = field.getType();
            String name = type.getName();
            if (type == activity || name.startsWith(activity.getName() + "$")
                    || (!pkgPrefix.isEmpty() && !name.startsWith(pkgPrefix))) continue;
            if (!isDockEditAdapterClass(type)) continue;
            candidates.add(type);
        }
        Class<?> all = null;
        Class<?> chosen = null;
        for (Class<?> cand : candidates) {
            boolean hasBoolSwitch = hasPublicBooleanSetter(cand);
            boolean hasListGetter = hasZeroArgListGetter(cand);
            boolean usedAsAdderFirstArg = hasThreeArgAdderFor(activity, cand);
            if (hasBoolSwitch && !hasListGetter) {
                if (all == null || usedAsAdderFirstArg) all = cand;
            } else if (hasListGetter && !hasBoolSwitch) {
                if (chosen != null && chosen != cand) {
                    throw new ClassNotFoundException("Ambiguous dock chosen adapter: " + chosen.getName() + ", " + cand.getName());
                }
                chosen = cand;
            }
        }
        if (all == null || chosen == null || all == chosen) {
            throw new ClassNotFoundException("Dock editor adapters not found (all=" + all + ", chosen=" + chosen + ")");
        }
        return new Class<?>[]{all, chosen};
    }

    private static boolean isDockEditAdapterClass(Class<?> type) {
        try {
            type.getConstructor(java.util.List.class);
            return type.getMethod("getItemCount").getReturnType() == int.class;
        } catch (NoSuchMethodException ignored) {
            return false;
        }
    }

    private static boolean hasPublicBooleanSetter(Class<?> type) {
        for (Method m : type.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isStatic(mod) && Modifier.isPublic(mod) && !m.isSynthetic() && !m.isBridge()
                    && m.getReturnType() == void.class && m.getParameterCount() == 1
                    && m.getParameterTypes()[0] == boolean.class) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasZeroArgListGetter(Class<?> type) {
        for (Method m : type.getDeclaredMethods()) {
            int mod = m.getModifiers();
            if (!Modifier.isStatic(mod) && !m.isSynthetic() && !m.isBridge()
                    && m.getParameterCount() == 0 && m.getReturnType() == java.util.List.class) {
                return true;
            }
        }
        return false;
    }

    private static boolean hasThreeArgAdderFor(Class<?> activity, Class<?> allAdapter) {
        for (Method m : activity.getDeclaredMethods()) {
            Class<?>[] types = m.getParameterTypes();
            if (types.length == 3 && types[0] == allAdapter && types[1] == int.class && m.getReturnType() == void.class) {
                return true;
            }
        }
        return false;
    }

    static Class<?> selectUniqueDeclaringClass(List<Method> methods) {
        if (methods == null || methods.isEmpty()) return null;
        Class<?> unique = null;
        for (Method m : methods) {
            if (m == null) continue;
            Class<?> owner = m.getDeclaringClass();
            if (unique == null) {
                unique = owner;
            } else if (unique != owner) {
                return null;
            }
        }
        return unique;
    }

    /**
     * New sidebar (edited in place, HyperOS 2+): pinning stops at 16 apps; the modded app made it 50.
     * Every limit check compares the pinned list's size with 16, so that size is mapped to one that
     * gives the same answers as comparing the real count with 50.
     */
    private void dockLimitNew(DexTargets targets) throws Throwable {
        Class<?> model = targets.outerClassUsing("dock_allapps_vm_v1", "EditDiff(added=");
        if (model == null) {
            model = targets.outerClassUsing("dock_allapps_vm_alt_v1", "PinyinIndex(original=");
        }
        if (model == null) throw new ClassNotFoundException("Dock AllApps ViewModel not found");
        // The pinnable/unpinnable markers are set by the ViewModel's (List) -> List helpers, which each ask a
        // private no-argument method for the pinned apps; the helpers are reached through static bridges.
        java.util.Set<Method> counts = new java.util.HashSet<>();
        int bridges = 0;
        for (Method method : model.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!Modifier.isStatic(method.getModifiers()) || types.length != 2 || types[0] != model
                    || types[1] != java.util.List.class || method.getReturnType() != java.util.List.class) continue;
            bridges++;
            for (Method helper : targets.invokedBy("dock_helper_" + model.getSimpleName() + "_" + method.getName(), method)) {
                if (helper.getDeclaringClass() != model || helper.getParameterCount() != 1) continue;
                for (Method called : targets.invokedBy("dock_count_" + model.getSimpleName() + "_" + helper.getName(), helper)) {
                    if (called.getDeclaringClass() == model && called.getParameterCount() == 0
                            && called.getReturnType() == java.util.List.class) counts.add(called);
                }
            }
        }
        if (counts.isEmpty()) {
            // Fallback when R8 inlines the static bridges: locate 1-arg List helpers comparing against 16 directly.
            final String modelName = model.getName();
            for (Method helper : targets.matching("dock_limit_16_helpers_v1", () ->
                    org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                            .declaredClass(modelName)
                            .returnType("java.util.List")
                            .paramCount(1)
                            .usingNumbers(16))) {
                for (Method called : targets.invokedBy("dock_count_direct_" + model.getSimpleName() + "_" + helper.getName(), helper)) {
                    if (called.getDeclaringClass() == model && called.getParameterCount() == 0
                            && called.getReturnType() == java.util.List.class) counts.add(called);
                }
            }
        }
        if (counts.size() != 1) throw new NoSuchMethodException("Pinned-apps count: " + counts + " (bridges " + bridges + ")");
        Method pinnedCount = counts.iterator().next();
        // The sidebar strip trims the pinned list to 16 (newbox helper takes (List, ..., int) with 16 as last arg).
        List<Method> stripTrims = targets.matching("dock_strip_trim_v1", () ->
                org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                        .declaredClass(org.luckypray.dexkit.query.matchers.ClassMatcher.create()
                                .className("com.miui.gamebooster.windowmanager.newbox.",
                                        org.luckypray.dexkit.query.enums.StringMatchType.StartsWith))
                        .modifiers(Modifier.STATIC)
                        .returnType("java.util.List")
                        .paramTypes("java.util.List", "int"));
        Class<?> strip = selectUniqueDeclaringClass(stripTrims);
        if (strip == null) throw new ClassNotFoundException("Sidebar strip trim helper not found");
        int trims = 0;
        for (Method method : strip.getDeclaredMethods()) {
            Class<?>[] types = method.getParameterTypes();
            if (!Modifier.isStatic(method.getModifiers()) || types.length < 2 || types[0] != java.util.List.class
                    || types[types.length - 1] != int.class) continue;
            hooks.install(method, chain -> {
                Object[] args = chain.getArgs().toArray();
                if (Integer.valueOf(16).equals(args[args.length - 1])) {
                    args[args.length - 1] = DOCK_LIMIT;
                    return chain.proceed(args);
                }
                return chain.proceed();
            });
            hooks.deoptimize(method);
            trims++;
        }
        if (trims == 0) throw new NoSuchMethodException("Sidebar strip trim not found");
        hooks.install(pinnedCount, chain -> {
            Object result = chain.proceed();
            if (!(result instanceof java.util.List)) return result;
            java.util.List<?> pinned = (java.util.List<?>) result;
            int real = pinned.size();
            // Every check compares this size with 16; answer as if comparing the real count with 50.
            int shown = real >= DOCK_LIMIT ? real - (DOCK_LIMIT - 16) : real == DOCK_LIMIT - 1 ? 15 : Math.min(real, 14);
            return new java.util.ArrayList<>(pinned.subList(0, Math.max(0, Math.min(shown, real))));
        });
        hooks.deoptimize(pinnedCount);
    }

    /** Earthquake alert: the modded app closes it once it leaves the screen (as the other alerts do). */
    private void earthquakeAlert() throws Throwable {
        Class<?> helper = Class.forName("com.miui.warningcenter.AlertWindowHelper", false, loader);
        Field host = null;
        for (Field field : helper.getDeclaredFields()) {
            if (android.app.Activity.class.isAssignableFrom(field.getType())) { field.setAccessible(true); host = field; }
        }
        if (host == null) throw new NoSuchFieldException("AlertWindowHelper host");
        final Field hostField = host;
        hooks.install(helper.getMethod("delegate", boolean.class), chain -> {
            Object activity = hostField.get(chain.getThisObject());
            if (activity != null && activity.getClass().getName().endsWith("EarthquakeWarningAlertActivity")) {
                return chain.proceed(new Object[]{true});
            }
            return chain.proceed();
        });
    }

    /** Car accident detection and emergency contacts, also on phones the ROM leaves out. */
    private void carAccident() throws Throwable {
        Class<?> utils = Class.forName("com.miui.warningcenter.caraccident.CarAccidentUtils", false, loader);
        hooks.constant(utils.getDeclaredMethod("isSupportCarAccidentDetect", Context.class), true);
        hooks.constant(utils.getDeclaredMethod("isSupportEmergencyContact", Context.class), true);
    }

    /** One feature failing (a renamed class in a new build) never stops the others. */
    private void run(String name, Step step) {
        try {
            step.run();
            hooks.info(name + " ready");
        } catch (Throwable failure) {
            hooks.error(name + " unavailable; stock behaviour kept", failure);
        }
    }

    // --- Battery ------------------------------------------------------------------------------

    /**
     * Since Android 13 the Security app hides the screen from the battery ranking and merges
     * system items; one flag (SDK >= 33) drives this. The mod set it to false; so does this.
     */
    private void batteryRanking(DexTargets targets) throws Throwable {
        Class<?> helper = null;
        if (targets != null) {
            helper = targets.outerClassUsing("power_rank_holder_v1", "PowerRankHelperHolder", "refreshStats begin");
            if (helper != null) Class.forName(helper.getName(), true, loader);
        }
        if (helper == null) throw new ClassNotFoundException("PowerRankHelperHolder class not found");
        Field flag = null;
        for (Field field : helper.getDeclaredFields()) {
            int m = field.getModifiers();
            if (!Modifier.isStatic(m) || !Modifier.isFinal(m)) continue;
            field.setAccessible(true);
            if (field.getType() == boolean.class) {
                if (flag != null) throw new IllegalStateException("Two ranking flags");
                flag = field;
            } else if (field.getType() == HashSet.class) {
                // The drain types hidden on Android 13+ (2 = phone calls).
                Object setObj = field.get(null);
                if (setObj instanceof HashSet<?> set) set.remove(2);
            }
        }
        if (flag == null) throw new NoSuchFieldException("Ranking flag missing in " + helper.getName());
        if (!setStaticFinalBoolean(flag, false)) {
            hooks.info("battery ranking: final flag write blocked; relying on getter hooks");
        }
        // Hook 0-arg static boolean getters that read the ranking flag (e.g. n() / p()) so
        // Android 16/17 ART final-field restrictions or inlined reads cannot keep it true.
        if (targets != null) {
            final String helperName = helper.getName();
            final String flagName = flag.getName();
            try {
                for (Method getter : targets.matching("power_rank_flag_getters_v1", () ->
                        org.luckypray.dexkit.query.matchers.MethodMatcher.create()
                                .declaredClass(helperName).returnType("boolean").paramCount(0)
                                .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                                        .declaredClass(helperName).name(flagName).type("boolean")))) {
                    if (Modifier.isStatic(getter.getModifiers()) && !Modifier.isAbstract(getter.getModifiers())) {
                        hooks.constant(getter, false);
                    }
                }
            } catch (Throwable ignored) { }
        }
        // Compiled code may have kept the old value; run the helper interpreted.
        for (Method method : helper.getDeclaredMethods()) {
            if (!Modifier.isAbstract(method.getModifiers())) module.deoptimize(method);
        }
        // On some ROMs the legacy rank reports each app's power in a far-too-large unit, so the list
        // shows nonsense ("100015947 mAh") while the percentages (a ratio) stay correct. No phone
        // battery delivers tens of thousands of mAh to one app, so an impossible value is scaled down
        // by thousands until it is plausible; every sipper scales by the same factor, so the ratios
        // and percentages are unchanged. Devices that already report sane values never trigger this.
        try {
            Class<?> sipper = Class.forName("miui.securitycenter.powercenter.BatterySipper", false, loader);
            Method getValue = sipper.getDeclaredMethod("getValue");
            module.deoptimize(getValue);
            hooks.install(getValue, chain -> {
                Object raw = chain.proceed();
                return raw instanceof Double d ? scalePowerValue(d) : raw;
            });
            try {
                Method getObjectValue = sipper.getDeclaredMethod("getObjectValue", String.class);
                module.deoptimize(getObjectValue);
                hooks.install(getObjectValue, chain -> {
                    Object raw = chain.proceed();
                    if ("value".equals(chain.getArg(0)) && raw instanceof Double d) {
                        return scalePowerValue(d);
                    }
                    return raw;
                });
            } catch (NoSuchMethodException ignored) { }
        } catch (Throwable unavailable) {
            hooks.info("battery ranking: power value guard unavailable; stock values kept");
        }
    }

    /**
     * Writes a static final boolean field, using sun.misc.Unsafe when Android 16/17 ART (or JDK)
     * refuses reflective Field.setBoolean on final fields.
     */
    static boolean setStaticFinalBoolean(Field field, boolean value) {
        if (field == null || field.getType() != boolean.class || !Modifier.isStatic(field.getModifiers())) {
            return false;
        }
        try {
            field.setAccessible(true);
            field.setBoolean(null, value);
            return true;
        } catch (Throwable ignored) {
            // Fall through to sun.misc.Unsafe static final write.
        }
        try {
            field.get(null); // Ensure declaring class is initialized and field offset is resolved.
            Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
            Field theUnsafe = unsafeCls.getDeclaredField("theUnsafe");
            theUnsafe.setAccessible(true);
            Object u = theUnsafe.get(null);
            if (u == null) return false;
            Method putBoolean = unsafeCls.getMethod("putBoolean", Object.class, long.class, boolean.class);
            // Standard JVM path (also used by unit tests): staticFieldBase + staticFieldOffset.
            try {
                Method staticBase = unsafeCls.getMethod("staticFieldBase", Field.class);
                Method staticOff = unsafeCls.getMethod("staticFieldOffset", Field.class);
                Object base = staticBase.invoke(u, field);
                long offset = ((Number) staticOff.invoke(u, field)).longValue();
                putBoolean.invoke(u, base, offset, value);
                return true;
            } catch (NoSuchMethodException artHasNoStaticFieldOffset) {
                // Android ART path: read java.lang.reflect.Field.offset and write into declaring Class.
            }
            Method getInt = unsafeCls.getMethod("getInt", Object.class, long.class);
            Method putInt = unsafeCls.getMethod("putInt", Object.class, long.class, int.class);
            Method objectFieldOffset = unsafeCls.getMethod("objectFieldOffset", Field.class);
            long offsetOfOffset = resolveArtFieldOffsetOffset(u, getInt, putInt, objectFieldOffset);
            if (offsetOfOffset < 0L) return false;
            long fieldOffset = Integer.toUnsignedLong(((Number) getInt.invoke(u, field, offsetOfOffset)).intValue());
            putBoolean.invoke(u, field.getDeclaringClass(), fieldOffset, value);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static volatile long cachedArtFieldOffsetOffset = -1L;

    private static synchronized long resolveArtFieldOffsetOffset(
            Object u, Method getInt, Method putInt, Method objectFieldOffset) {
        if (cachedArtFieldOffsetOffset >= 0L) return cachedArtFieldOffsetOffset;
        try {
            long off = ((Number) objectFieldOffset.invoke(u, Field.class.getDeclaredField("offset"))).longValue();
            cachedArtFieldOffsetOffset = off;
            return off;
        } catch (Throwable hidden) {
            // Probe Field object layout using android.graphics.Point.x/y when Field.offset is hidden.
        }
        try {
            Field probeX = android.graphics.Point.class.getDeclaredField("x");
            Field probeY = android.graphics.Point.class.getDeclaredField("y");
            int realX = ((Number) objectFieldOffset.invoke(u, probeX)).intValue();
            int realY = ((Number) objectFieldOffset.invoke(u, probeY)).intValue();
            long limit = 48L;
            try {
                Field objSize = Class.class.getDeclaredField("objectSize");
                objSize.setAccessible(true);
                int sz = objSize.getInt(Field.class);
                if (sz >= 16 && sz <= 128) limit = sz;
            } catch (Throwable ignored) { }
            for (long at = 8L; at + 4L <= limit; at += 4L) {
                if (((Number) getInt.invoke(u, probeX, at)).intValue() != realX
                        || ((Number) getInt.invoke(u, probeY, at)).intValue() != realY) continue;
                int seen;
                putInt.invoke(u, probeX, at, ~realX);
                try {
                    seen = ((Number) objectFieldOffset.invoke(u, probeX)).intValue();
                } finally {
                    putInt.invoke(u, probeX, at, realX);
                }
                if (seen == ~realX) {
                    cachedArtFieldOffsetOffset = at;
                    return at;
                }
            }
        } catch (Throwable ignored) { }
        return -1L;
    }

    static double scalePowerValue(double value) {
        if (!Double.isFinite(value)) return value;
        while (Math.abs(value) > 50000d) value /= 1000d;
        return value;
    }

    static long normalizeCapacityMah(long raw) {
        if (raw <= 0) return -1;
        return raw > 100_000L ? raw / 1000L : raw;
    }

    /** The screen entry shows 0 min of use; fill in the real screen-on time since the last charge. */
    private void screenTime() throws Throwable {
        Class<?> data = Class.forName(POWER + "legacypowerrank.BatteryData", false, loader);
        Class<?> sipper = Class.forName("miui.securitycenter.powercenter.BatterySipper", false, loader);
        Field drainType = data.getField("drainType");
        Field usageTime = data.getField("usageTime");
        hooks.install(data.getDeclaredMethod("add", sipper), chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            if (drainType.getInt(self) == 5 && usageTime.getLong(self) == 0) {
                long millis = screenOnMillis();
                if (millis > 0) usageTime.setLong(self, millis);
            }
            return result;
        });
    }

    private static volatile Method cachedGetService;
    private static volatile Method cachedAsInterface;
    private static volatile Method cachedGetScreenOnTime;

    private static long screenOnMillis() {
        try {
            Method getService = cachedGetService;
            if (getService == null) {
                getService = Class.forName("android.os.ServiceManager").getMethod("getService", String.class);
                cachedGetService = getService;
            }
            IBinder binder = (IBinder) getService.invoke(null, "batterystats");
            if (binder == null) return 0;
            Method asInterface = cachedAsInterface;
            if (asInterface == null) {
                asInterface = Class.forName("com.android.internal.app.IBatteryStats$Stub").getMethod("asInterface", IBinder.class);
                cachedAsInterface = asInterface;
            }
            Object stats = asInterface.invoke(null, binder);
            if (stats == null) return 0;
            Method getScreenOnTime = cachedGetScreenOnTime;
            if (getScreenOnTime == null) {
                getScreenOnTime = stats.getClass().getMethod("getScreenOnTime", long.class, int.class);
                cachedGetScreenOnTime = getScreenOnTime;
            }
            // Xiaomi's battery stats service; 0 = since the last full charge. Microseconds.
            long micros = (long) getScreenOnTime.invoke(stats, SystemClock.elapsedRealtime() * 1000, 0);
            return micros / 1000;
        } catch (Throwable unavailable) {
            return 0;
        }
    }

    private static final ThreadLocal<Boolean> IN_CHARGE_PROTECT_CREATE = new ThreadLocal<>();

    static boolean shouldPreserveChargeProtectRow(String key) {
        return "reference_current_temp".equals(key) || "reference_toady_charge_time".equals(key);
    }

    /** Battery health rows under "Battery protection": capacity now, design capacity, cycles. */
    private void batteryHealth() throws Throwable {
        Class<?> fragment = Class.forName(POWER + "nightcharge.ChargeProtectFragment", false, loader);
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> group = Class.forName("androidx.preference.PreferenceGroup", false, loader);
        Class<?> category = Class.forName("miuix.preference.PreferenceCategory", false, loader);
        Class<?> text = Class.forName("miuix.preference.TextPreference", false, loader);
        Constructor<?> newCategory = category.getConstructor(Context.class, android.util.AttributeSet.class);
        Constructor<?> newText = text.getConstructor(Context.class);
        Method setTitle = preference.getMethod("setTitle", CharSequence.class);
        Method setKey = preference.getMethod("setKey", String.class);
        Method setSelectable = preference.getMethod("setSelectable", boolean.class);
        Method setPersistent = preference.getMethod("setPersistent", boolean.class);
        Method setText = text.getMethod("setText", String.class);
        Method add = group.getMethod("addPreference", preference);
        Method remove = group.getMethod("removePreference", preference);
        Method screen = fragment.getMethod("getPreferenceScreen");
        Method context = fragment.getMethod("getContext");
        Method findPreference = fragment.getMethod("findPreference", CharSequence.class);
        // Temperature row: "35°C Normal" as in the modded app (stock shows only "Normal").
        Method getKey = preference.getMethod("getKey");
        // When EU ErP mode (kf_nhg_n) is enabled, ChargeProtectFragment removes temperature and
        // charges-today rows to show cycle/production/first-use rows; keep all rows together.
        hooks.install(remove, chain -> {
            if (Boolean.TRUE.equals(IN_CHARGE_PROTECT_CREATE.get())) {
                Object arg = chain.getArg(0);
                if (arg != null) {
                    try {
                        Object k = getKey.invoke(arg);
                        if (k instanceof String key && shouldPreserveChargeProtectRow(key)) {
                            return Boolean.FALSE;
                        }
                    } catch (Throwable ignored) { }
                }
            }
            return chain.proceed();
        });
        hooks.install(setText, chain -> {
            Object value = chain.getArg(0);
            if (value instanceof String && !((String) value).contains("°")
                    && "reference_current_temp".equals(getKey.invoke(chain.getThisObject()))) {
                long tenths = readLong("temp");
                if (tenths <= 0 || tenths >= 1000) {
                    tenths = readBatteryStickyExtra(null, android.os.BatteryManager.EXTRA_TEMPERATURE, -1);
                }
                if (tenths > 0 && tenths < 1000) {
                    return chain.proceed(new Object[]{Math.round(tenths / 10f) + "°C " + value});
                }
            }
            return chain.proceed();
        });
        hooks.install(fragment.getMethod("onCreatePreferences", android.os.Bundle.class, String.class), chain -> {
            Object result;
            IN_CHARGE_PROTECT_CREATE.set(Boolean.TRUE);
            try {
                result = chain.proceed();
            } finally {
                IN_CHARGE_PROTECT_CREATE.remove();
            }
            Object self = chain.getThisObject();
            Context ctx = (Context) context.invoke(self);
            Object root = screen.invoke(self);
            if (ctx == null || root == null) return result;
            boolean batteryLiveHandlesCapacity = Features.enabled(Features.BATTERY_LIVE);
            long full = batteryLiveHandlesCapacity ? -1 : normalizeCapacityMah(readLong("charge_full"));
            long design = batteryLiveHandlesCapacity ? -1 : normalizeCapacityMah(readLong("charge_full_design"));
            long cycles = readLong("cycle_count");
            if (cycles < 0) {
                cycles = readBatteryStickyExtra(ctx, "android.os.extra.CYCLE_COUNT", -1);
            }
            String[] words = BatteryLive.words();
            String actualTitle = words[9], designTitle = words[8];
            boolean needCycles = cycles >= 0 && findPreference.invoke(self, "reference_cycle_count") == null;
            boolean needFull = !batteryLiveHandlesCapacity && full > 0
                    && findPreference.invoke(self, "xsecurity_battery_actual") == null
                    && findPreference.invoke(self, "xsecurity_" + actualTitle.hashCode()) == null;
            boolean needDesign = !batteryLiveHandlesCapacity && design > 0
                    && findPreference.invoke(self, "xsecurity_battery_design") == null
                    && findPreference.invoke(self, "xsecurity_" + designTitle.hashCode()) == null;
            if (!needCycles && !needFull && !needDesign) return result;
            // Same place and wording as the modded app: inside Xiaomi's own "Battery info" card, after
            // its rows (health %, temperature, charges today): Cycles, Actual / design capacity.
            Object section = findPreference.invoke(self, "preference_key_category_battery_info");
            if (section == null) {
                section = findPreference.invoke(self, "xsecurity_battery_health");
                if (section == null) {
                    section = newCategory.newInstance(ctx, null);
                    setKey.invoke(section, "xsecurity_battery_health");
                    add.invoke(root, section);
                }
            }
            if (needCycles) {
                int cyclesTitle = ctx.getResources().getIdentifier("pc_cycle_count_protect_title", "string", ctx.getPackageName());
                String titleStr = cyclesTitle != 0 ? ctx.getString(cyclesTitle) : "Cycles";
                if (findPreference.invoke(self, "xsecurity_" + titleStr.hashCode()) == null) {
                    row(ctx, newText, setTitle, setKey, setSelectable, setPersistent, setText, add, section,
                            titleStr, String.valueOf(cycles));
                }
            }
            if (needFull)
                row(ctx, newText, setTitle, setKey, setSelectable, setPersistent, setText, add, section,
                        actualTitle, full + " mAh");
            if (needDesign)
                row(ctx, newText, setTitle, setKey, setSelectable, setPersistent, setText, add, section,
                        designTitle, design + " mAh");
            return result;
        });
    }

    /**
     * "Battery health %91": the stock page writes it from a late message and sometimes never does.
     * Once the page is up, fill it from Xiaomi's own health value if it is still empty. The value is
     * asked from the app's own power provider (every build since 13.5 answers "getBatteryHealthValue"),
     * so no renamed method has to be found; this is the value HyperCeiler reads too.
     */
    private void batteryHealthPercent() throws Throwable {
        Class<?> fragment = Class.forName(POWER + "nightcharge.ChargeProtectFragment", false, loader);
        Class<?> text = Class.forName("miuix.preference.TextPreference", false, loader);
        Method setText = text.getMethod("setText", String.class);
        Method getText = text.getMethod("getText");
        Method findPreference = fragment.getMethod("findPreference", CharSequence.class);
        Method context = fragment.getMethod("getContext");
        Method added = fragment.getMethod("isAdded");
        hooks.install(fragment.getMethod("onResume"), chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            // onResume can be inherited. A hook on the base method also sees other
            // preference fragments; never call ChargeProtectFragment methods on those.
            if (!fragment.isInstance(self) || !Features.enabled(Features.BATTERY_HEALTH)) return result;
            Context ctx = (Context) context.invoke(self);
            if (ctx == null) return result;
            Context app = ctx.getApplicationContext();
            java.lang.ref.WeakReference<Object> selfRef = new java.lang.ref.WeakReference<>(self);
            new Thread(() -> {
                int value = batteryHealthValue(app);
                if (value <= 0 || value > 100) return;
                Runnable fill = () -> {
                    Object target = selfRef.get();
                    if (target == null) return;
                    try {
                        if (!(Boolean) added.invoke(target)) return;
                        Object row = findPreference.invoke(target, "reference_battery_health");
                        if (row == null) return;
                        Object shown = getText.invoke(row);
                        if (shown != null && shown.toString().contains("%")) return;
                        setText.invoke(row, java.text.NumberFormat.getPercentInstance().format(value / 100f));
                    } catch (Throwable failure) {
                        hooks.error("battery health percent", failure);
                    }
                };
                mainHandler().post(fill);
                mainHandler().postDelayed(fill, 1500);
            }, "XSecurity-health").start();
            return result;
        });
    }

    /** Xiaomi's battery health % (provider on HyperOS 2/3 -> pc_sec_user0_ui_soh on OS4 -> IMiCharge SOH -> sysfs). */
    private static int batteryHealthValue(Context context) {
        int providerVal = -1;
        if (context != null) {
            try {
                android.os.Bundle answer = context.getContentResolver().call(
                        android.net.Uri.parse("content://com.miui.powercenter.provider"), "getBatteryHealthValue", null, null);
                if (answer != null) providerVal = answer.getInt("key_get_battery_health_value", -1);
            } catch (Throwable ignored) { }
        }
        if (isValidHealthPercent(providerVal)) return providerVal;

        int secureUiSoh = readSecureUiSoh(context);
        if (isValidHealthPercent(secureUiSoh)) return secureUiSoh;

        String miChargeSoh = readMiChargeSoh();
        long fullMah = normalizeCapacityMah(readLong("charge_full"));
        long designMah = normalizeCapacityMah(readLong("charge_full_design"));
        return resolveBatteryHealthPercent(providerVal, secureUiSoh, miChargeSoh, fullMah, designMah);
    }

    private static int readSecureUiSoh(Context context) {
        if (context == null) return -1;
        try {
            android.content.ContentResolver cr = context.getContentResolver();
            if (cr == null) return -1;
            try {
                Method getIntForUser = android.provider.Settings.Secure.class.getMethod(
                        "getIntForUser", android.content.ContentResolver.class, String.class, int.class, int.class);
                Object val = getIntForUser.invoke(null, cr, "pc_sec_user0_ui_soh", -1, 0);
                if (val instanceof Integer i && isValidHealthPercent(i)) return i;
            } catch (Throwable ignored) { }
            return android.provider.Settings.Secure.getInt(cr, "pc_sec_user0_ui_soh", -1);
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private static String readMiChargeSoh() {
        try {
            Class<?> miCharge = Class.forName("miui.util.IMiCharge");
            Object instance = miCharge.getMethod("getInstance").invoke(null);
            if (instance == null) return null;
            Object raw = miCharge.getMethod("getBatterySoh").invoke(instance);
            return raw instanceof String s ? s : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static boolean isValidHealthPercent(int value) {
        return value > 0 && value <= 100;
    }

    static int parseHealthPercent(String raw) {
        if (raw == null) return -1;
        String s = raw.trim();
        if (s.endsWith("%")) s = s.substring(0, s.length() - 1).trim();
        if (s.isEmpty()) return -1;
        try {
            int parsed = Integer.parseInt(s);
            return isValidHealthPercent(parsed) ? parsed : -1;
        } catch (NumberFormatException ignored) {
            return -1;
        }
    }

    static int computeSysfsHealthPercent(long fullMah, long designMah) {
        if (fullMah <= 0L || designMah < 500L) return -1;
        if (fullMah > designMah * 2L) return -1;
        long pct = Math.round(fullMah * 100.0 / designMah);
        return pct <= 0L ? -1 : (int) Math.min(100L, pct);
    }

    static int resolveBatteryHealthPercent(
            int providerVal, int secureUiSoh, String miChargeSoh, long fullMah, long designMah) {
        if (isValidHealthPercent(providerVal)) return providerVal;
        if (isValidHealthPercent(secureUiSoh)) return secureUiSoh;
        int soh = parseHealthPercent(miChargeSoh);
        if (isValidHealthPercent(soh)) return soh;
        return computeSysfsHealthPercent(fullMah, designMah);
    }

    private static void row(Context ctx, Constructor<?> newText, Method setTitle, Method setKey, Method setSelectable,
                            Method setPersistent, Method setText, Method add, Object section, String title, String value)
            throws ReflectiveOperationException {
        Object row = newText.newInstance(ctx);
        setKey.invoke(row, "xsecurity_" + title.hashCode());
        setTitle.invoke(row, title);
        setText.invoke(row, value);
        setSelectable.invoke(row, false);
        setPersistent.invoke(row, false);
        add.invoke(section, row);
    }

    /** Reads a battery value (µAh, mAh or count) from sysfs (battery then bms); -1 when unavailable. */
    private static long readLong(String name) {
        for (String dir : new String[]{"/sys/class/power_supply/battery/", "/sys/class/power_supply/bms/"}) {
            try (BufferedReader reader = new BufferedReader(new FileReader(dir + name))) {
                String line = reader.readLine();
                if (line != null) return Long.parseLong(line.trim());
            } catch (Throwable unavailable) { }
        }
        return -1;
    }

    private static long readBatteryStickyExtra(Context context, String extra, int fallback) {
        try {
            Context ctx = context;
            if (ctx == null) {
                Object app = Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
                if (app instanceof Context c) ctx = c;
            }
            if (ctx == null) return fallback;
            android.content.Intent sticky = ctx.registerReceiver(null,
                    new android.content.IntentFilter(android.content.Intent.ACTION_BATTERY_CHANGED));
            return sticky == null ? fallback : sticky.getIntExtra(extra, fallback);
        } catch (Throwable unavailable) {
            return fallback;
        }
    }

    /** Night charge and smart charge protection, also where the ROM does not list them. */
    private void chargeProtect(DexTargets targets) throws Throwable {
        List<Method> anchor = targets.usingStrings("charge_anchor", "boolean", "isSupportNightChargeProtection isSupport:");
        List<Method> property = targets.usingStrings("charge_prop", "boolean", "persist.vendor.night.charge");
        List<Method> ui = targets.usingStrings("charge_ui", "boolean", "supportNightProtectForUi: ");
        if (anchor.isEmpty()) throw new NoSuchMethodException("Night charge check not found");
        Class<?> owner = anchor.get(0).getDeclaringClass();
        for (Method method : anchor) hooks.constant(method, true);
        // Only the property check next to it; the charging manager reads the same property for other work.
        for (Method method : property) if (method.getDeclaringClass() == owner) hooks.constant(method, true);
        for (Method method : ui) hooks.constant(method, true);
    }

    // --- Game Turbo ---------------------------------------------------------------------------

    /** The header owns this action; hide the duplicate stock preference after its data is loaded. */
    private void hideDuplicateDefaultRow(DexTargets targets) throws Throwable {
        Class<?> fragment = Class.forName("com.miui.appmanager.fragment.ApplicationsDetailsFragment", false, loader);
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> category = Class.forName("androidx.preference.PreferenceCategory", false, loader);
        Class<?> group = Class.forName("androidx.preference.PreferenceGroup", false, loader);
        Method findPreference = fragment.getMethod("findPreference", CharSequence.class);
        Method setVisible = preference.getMethod("setVisible", boolean.class);
        Method isVisible = preference.getMethod("isVisible");
        Method getParent = preference.getMethod("getParent");
        Method getCount = group.getMethod("getPreferenceCount");
        Method getChild = group.getMethod("getPreference", int.class);
        Method activity = fragment.getMethod("getActivity");
        java.util.Map<Object, Boolean> hidden = java.util.Collections.synchronizedMap(new java.util.WeakHashMap<>());
        refreshDefaultRow = host -> {
            try {
                java.lang.ref.WeakReference<Object> reference = detailFragments.get(host);
                Object self = reference == null ? null : reference.get();
                if (self == null) return;
                Object row = findPreference.invoke(self, "app_default_pref");
                if (row == null) return;
                Object parent = getParent.invoke(row);
                boolean replace = Features.enabled(Features.APP_INFO) && Features.enabled(Features.APP_INFO_BUTTONS)
                        && packageOf(host) != null && packageOf(host).equals(headerActions.get(host));
                if (replace) {
                    hidden.putIfAbsent(row, Boolean.TRUE.equals(isVisible.invoke(row)));
                    setVisible.invoke(row, false);
                    if (category.isInstance(parent)) {
                        boolean any = false;
                        for (int i = 0; i < (Integer) getCount.invoke(parent); i++) {
                            if (Boolean.TRUE.equals(isVisible.invoke(getChild.invoke(parent, i)))) { any = true; break; }
                        }
                        if (!any) {
                            hidden.putIfAbsent(parent, Boolean.TRUE.equals(isVisible.invoke(parent)));
                            setVisible.invoke(parent, false);
                        } else {
                            Boolean prior = hidden.remove(parent);
                            if (prior != null) setVisible.invoke(parent, prior);
                        }
                    }
                } else {
                    Boolean prior = hidden.remove(row);
                    if (prior != null) setVisible.invoke(row, prior);
                    if (parent != null) {
                        prior = hidden.remove(parent);
                        if (prior != null) setVisible.invoke(parent, prior);
                    }
                }
            } catch (Throwable failure) { hooks.error("app default row visibility", failure); }
        };
        int loaded = 0;
        for (Method method : targets.usingStrings("app_default_loaded", "void", "enter_way")) {
            if (method.getDeclaringClass() != fragment) continue;
            loaded++;
            hooks.install(method, chain -> {
                Object result = chain.proceed();
                android.app.Activity host = (android.app.Activity) activity.invoke(chain.getThisObject());
                if (host != null) {
                    detailFragments.put(host, new java.lang.ref.WeakReference<>(chain.getThisObject()));
                    refreshDefaultRow.accept(host);
                }
                return result;
            });
        }
        if (loaded == 0) throw new NoSuchMethodException("ApplicationsDetailsFragment load finished");
    }

    private void alwaysTrue(DexTargets targets, String name, String feature) throws Throwable {
        List<Method> methods = targets.usingStrings(name, "boolean", feature);
        if (methods.isEmpty()) throw new NoSuchMethodException("No check uses " + feature);
        for (Method method : methods) hooks.constant(method, true);
    }

    /** Getters of the app's own on/off settings (no arguments): read as off. */
    private void alwaysFalse(DexTargets targets, String name, String key) throws Throwable {
        int hooked = 0;
        for (Method method : targets.usingStrings(name, "boolean", key)) {
            if (method.getParameterCount() != 0) continue;
            hooks.constant(method, false);
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("No getter reads " + key);
    }

    static final String ROOT_BIN_ANCHOR = "/system/bin/";

    /**
     * Security Center's own root checks that look for the su binary. The shared risk-app scan other
     * apps ask for (MiSafetyDetectService) is left alone: answering it early would skip its caller check.
     */
    private void rootBinaryCheckOff(DexTargets targets) {
        try {
            List<Method> binChecks = targets.usingStrings("root_check_bin_v1", "boolean", ROOT_BIN_ANCHOR);
            if (binChecks.isEmpty()) {
                hooks.info("root binary check (/system/bin/) absent on this build; stock behaviour kept");
            } else {
                int hooked = 0;
                for (Method method : binChecks) {
                    if (method == null) continue;
                    try {
                        hooks.constant(method, false);
                        hooked++;
                    } catch (Throwable ignored) { }
                }
                if (hooked == 0) {
                    hooks.info("root binary check (/system/bin/) could not be hooked; stock behaviour kept");
                } else {
                    hooks.info("root binary check (/system/bin/) ready (hooks=" + hooked + ")");
                }
            }
        } catch (Throwable failure) {
            hooks.info("root binary check (/system/bin/) skipped: " + failure.getMessage());
        }
    }

    /** The "SIM security verification completed" dialog shown after boot closes at once. */
    private void simSuccessDialog() throws Throwable {
        for (String name : new String[]{"com.miui.simlock.activity.SuccessDialogActivity",
                "com.miui.simlock.activity.SuccessDialogNormalActivity"}) {
            Class<?> activity;
            try {
                activity = Class.forName(name, false, loader);
            } catch (ClassNotFoundException missing) {
                continue;
            }
            Method create;
            try {
                create = activity.getDeclaredMethod("onCreate", android.os.Bundle.class);
            } catch (NoSuchMethodException inherited) {
                continue;
            }
            hooks.install(create, chain -> {
                Object result = chain.proceed();
                ((android.app.Activity) chain.getThisObject()).finish();
                return result;
            });
        }
    }

    /** Adds the Daily Mobile Data Limit row inside AMAppInformationFragment even when APP_INFO is off. */
    private void dailyDataLimitRow() throws Throwable {
        Class<?> fragment = Class.forName("com.miui.appmanager.fragment.AMAppInformationFragment", false, loader);
        Class<?> category = Class.forName("androidx.preference.PreferenceCategory", false, loader);
        Method addRow = null;
        Field infoField = null;
        Field categoryField = null;
        for (Method method : fragment.getDeclaredMethods()) {
            Class<?>[] t = method.getParameterTypes();
            if (method.getReturnType() == void.class && t.length == 3
                    && t[0] == String.class && t[1] == String.class && t[2] == String.class) {
                addRow = method;
            }
        }
        for (Field field : fragment.getDeclaredFields()) {
            if (field.getType() == android.content.pm.PackageInfo.class) { field.setAccessible(true); infoField = field; }
            if (category.isAssignableFrom(field.getType())) { field.setAccessible(true); categoryField = field; }
        }
        if (addRow == null || infoField == null || categoryField == null) {
            throw new NoSuchMethodException("App information rows for daily data limit");
        }
        Class<?> text = Class.forName("miuix.preference.TextPreference", false, loader);
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> groupType = Class.forName("androidx.preference.PreferenceGroup", false, loader);
        Method setOnClickFound = null;
        for (Method method : preference.getMethods()) {
            if (method.getName().equals("setOnPreferenceClickListener") && method.getParameterCount() == 1) {
                setOnClickFound = method;
            }
        }
        final Method setOnClick = setOnClickFound;
        final Class<?> clickListener = setOnClick == null ? null : setOnClick.getParameterTypes()[0];
        Constructor<?> newText = text.getConstructor(Context.class);
        Method setKey = preference.getMethod("setKey", String.class);
        Method setTitle = preference.getMethod("setTitle", CharSequence.class);
        Method setText = text.getMethod("setText", String.class);
        Method add = groupType.getMethod("addPreference", preference);
        Method find = groupType.getMethod("findPreference", CharSequence.class);
        Method context = fragment.getMethod("getContext");
        final Field info = infoField;
        final Field group = categoryField;
        hooks.install(addRow, chain -> {
            Object result = chain.proceed();
            java.lang.ref.WeakReference<Object> selfRef = new java.lang.ref.WeakReference<>(chain.getThisObject());
            mainHandler().post(() -> {
                Object self = selfRef.get();
                if (self == null || !Features.enabled(Features.DAILY_DATA_LIMIT)) return;
                try {
                    Object section = group.get(self);
                    android.content.pm.PackageInfo pkg = (android.content.pm.PackageInfo) info.get(self);
                    Context ctx = (Context) context.invoke(self);
                    if (section == null || pkg == null || pkg.packageName == null || ctx == null) return;
                    if (!Features.allowTelephony(ctx) || find.invoke(section, "xsecurity_data_limit") != null) return;
                    boolean tr = "tr".equals(Locale.getDefault().getLanguage());
                    Object item = newText.newInstance(ctx);
                    setKey.invoke(item, "xsecurity_data_limit");
                    setTitle.invoke(item, tr ? "Günlük mobil veri sınırı" : "Daily mobile data limit");
                    setText.invoke(item, DailyDataLimit.summary(ctx, pkg.packageName, tr));
                    if (clickListener != null && clickListener.isInterface()) {
                        java.lang.ref.WeakReference<Context> ctxRef = new java.lang.ref.WeakReference<>(ctx);
                        java.lang.ref.WeakReference<Object> itemRef = new java.lang.ref.WeakReference<>(item);
                        Object listener = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{clickListener}, (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "equals":
                                    return args != null && args.length == 1 && proxy == args[0];
                                case "toString":
                                    return "xsecurity_data_limit";
                                default:
                                    Context c = ctxRef.get();
                                    if (c != null) {
                                        DailyDataLimit.showDialog(c, pkg, tr, () -> {
                                            Object rowObj = itemRef.get();
                                            if (rowObj != null) {
                                                try {
                                                    setText.invoke(rowObj, DailyDataLimit.summary(c, pkg.packageName, tr));
                                                } catch (Throwable ignored) { }
                                            }
                                        });
                                    }
                                    return true;
                            }
                        });
                        setOnClick.invoke(item, listener);
                    }
                    add.invoke(section, item);
                } catch (Throwable failure) {
                    hooks.error("daily data limit row", failure);
                }
            });
            return result;
        });
    }

    /** Super resolution / frame insertion (YSRE, FRC, VRS) and Enhanced visuals checks across all Security builds. */
    static boolean isSuperResHardwareSupported() {
        boolean hasDiscreteDisplayChip = !getSysProp("ro.vendor.display.iris").isEmpty()
                || !getSysProp("ro.vendor.display.d1").isEmpty()
                || !getSysProp("ro.vendor.display.ic").isEmpty()
                || !getSysProp("ro.vendor.display.pixelworks").isEmpty()
                || !getSysProp("persist.vendor.display.memc").isEmpty();
        return isSuperResHardwareSupported(
                DeviceCapabilities.isXringSoc() || DeviceCapabilities.isMediaTekSoc(),
                new java.io.File("/system_ext/bin/gppservice").exists(),
                new java.io.File("/product/etc/displayconfig/gpp_app_list").exists(),
                new java.io.File("/system_ext/etc/gpp_app_list").exists(),
                "true".equals(getSysProp("ro.vendor.display.gppservice.support")),
                "true".equals(getSysProp("persist.sys.smartop.support_ysre")),
                "true".equals(getSysProp("vendor.display.sr.support")),
                hasDiscreteDisplayChip
        );
    }

    /**
     * Pure Super Resolution / Frame Insertion hardware gate.
     * Standalone {@code ro.vendor.gpp.frc.support=true} is excluded because XRING O3 devices
     * reuse it for XRING FISR without Qualcomm GPP/gppservice.
     */
    static boolean isSuperResHardwareSupported(
            boolean xringSoc,
            boolean hasGppBin,
            boolean hasProdList,
            boolean hasSysExtList,
            boolean gppServiceProp,
            boolean ysreProp,
            boolean vendorSrProp,
            boolean hasDiscreteDisplayChip
    ) {
        boolean qcomGpp = !xringSoc && (hasGppBin || hasProdList || hasSysExtList || gppServiceProp);
        return qcomGpp || ysreProp || vendorSrProp || hasDiscreteDisplayChip;
    }

    private static String getSysProp(String key) {
        try {
            Object v = Class.forName("android.os.SystemProperties")
                    .getMethod("get", String.class, String.class)
                    .invoke(null, key, "");
            return v instanceof String ? (String) v : "";
        } catch (Throwable ignored) {
            return "";
        }
    }

    private void superResolution(DexTargets targets) throws Throwable {
        if (!isSuperResHardwareSupported()) {
            hooks.info("super resolution skipped: no GPP/SR display hardware detected");
            return;
        }
        int hooked = 0;
        for (String[] pair : new String[][]{
                {"gt_ysre", "persist.sys.smartop.support_ysre"},
                {"gt_frc_feat", "supportFRCFeature"},
                {"gt_frc_apps", "support_frc_apps"},
                {"gt_vrs_type", "support_vrs_type"},
                {"gt_disp_enh", "support_display_enhance"}
        }) {
            try { alwaysTrue(targets, pair[0], pair[1]); hooked++; } catch (Throwable ignored) { }
        }
        // Only hook SecurityCenter's own feature-check helpers, NEVER Joyose's IGPUTunerInterface
        // binder methods (isSupportGameEnhancePkg / getPictureEnhanceSupportType /
        // isSupportSuperResolutionWithFrameInsert / enableSuperResolutionWithFrameInsert /
        // checkIfSupportFrameInsert): forging those sends unsupported SR/FRC states directly into
        // the GPU driver, causing games to crash or Joyose to immediately toggle SR back off.
        for (String name : new String[]{
                "SupportFrameInsert",
                "SupportFRC",
                "SupportFrcApps",
                "Support_VRS",
                "SupportVRSAppStatus",
                "SupportVisionEnhance"
        }) {
            try {
                for (Method method : targets.named("gt_" + name, name)) {
                    if (method.getReturnType() == boolean.class) {
                        hooks.constant(method, true);
                        hooked++;
                    }
                }
            } catch (Throwable ignored) { }
        }
        if (hooked == 0) throw new NoSuchMethodException("No super resolution / frame insertion checks found");
        hooks.info("super resolution / frame insertion hooks: " + hooked);
    }

    // --- Privacy and system -------------------------------------------------------------------

    /** The "allow permission?" warning makes you wait 10 s (5 s for others) before you can allow. */
    private void permissionWait() throws Throwable {
        int count = 0;
        for (String name : new String[]{"InterceptBaseFragment", "InterceptPermissionFragment"}) {
            Class<?> type = Class.forName("com.miui.permcenter.privacymanager." + name, false, loader);
            for (Method method : type.getDeclaredMethods()) {
                int m = method.getModifiers();
                if (Modifier.isProtected(m) && !Modifier.isStatic(m) && !Modifier.isAbstract(m)
                        && method.getReturnType() == int.class && method.getParameterCount() == 0) {
                    hooks.install(method, chain -> {
                        Object original = chain.proceed();
                        // Only zero out countdown timers (1..30 s); never alter layout IDs (0x7f......) or 0/negative values.
                        if (original instanceof Integer seconds && seconds >= 1 && seconds <= 30) {
                            return 0;
                        }
                        return original;
                    });
                    count++;
                }
            }
        }
        if (count == 0) throw new NoSuchMethodException("Countdown not found");
    }

    /** Second space and dual apps (XSpace), also on devices the ROM leaves them out. */
    private void secondSpace(DexTargets targets) throws Throwable {
        int count = 0;
        for (Method method : targets.usingStrings("space_security", "boolean", "isSupportSecuritySpace", "reflect error isSupportSecuritySpace")) {
            hooks.constant(method, true);
            count++;
        }
        for (Method method : targets.usingStrings("space_x", "boolean", "isSupportXSpace")) {
            hooks.constant(method, true);
            count++;
        }
        if (count == 0) throw new NoSuchMethodException("Space checks not found");
    }
}

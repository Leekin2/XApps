package io.github.leekin2.xapps.common;

import android.content.Context;
import android.content.pm.PackageManager;
import android.content.res.Resources;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import android.os.Build;
import android.os.SystemClock;
import android.os.UserManager;
import android.os.Vibrator;
import android.os.VibratorManager;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Locale;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.regex.Pattern;

/**
 * Central hardware and system-capability detector shared by app, xsecurity, xgoogle, and xnotify.
 * Uses Android APIs plus verified system properties, avoiding misleading stub packages and leftover
 * vendor properties on Wi-Fi/LCD tablets while preserving zero regression on phones.
 */
public final class DeviceCapabilities {

    // Unsupported reason codes
    public static final String REASON_NO_TELEPHONY = "no_telephony";
    public static final String REASON_NO_MMS = "no_mms";
    public static final String REASON_NO_NFC = "no_nfc";
    public static final String REASON_NO_VIBRATOR = "no_vibrator";
    public static final String REASON_NO_AOD = "no_aod";
    public static final String REASON_NO_WIRELESS_CHARGING = "no_wireless_charging";
    public static final String REASON_NO_STEP_COUNTER = "no_step_counter";
    public static final String REASON_NO_FLASH = "no_flash";
    public static final String REASON_NO_ADSP = "no_adsp";
    public static final String REASON_TABLET_UNSUPPORTED = "tablet_unsupported";
    public static final String REASON_FULLSCREEN_AOD_UNSAFE = "fullscreen_aod_unsafe";

    // Module identifiers
    public static final String MODULE_XSECURITY = "xsecurity";
    public static final String MODULE_XGOOGLE = "xgoogle";
    public static final String MODULE_XNOTIFY = "xnotify";
    public static final String MODULE_XAOD = "xaod";

    private static final String PKG_MMS = "com.android.mms";
    private static final String PKG_AOD = "com.miui.aod";
    private static final String XGOOGLE_UI_PREFIX = "feature_";
    private static final long PACKAGE_CACHE_TTL_MS = 10_000L;

    /** Known Xiaomi / Redmi / POCO tablet device codenames. */
    private static final Set<String> KNOWN_TABLET_CODENAMES = Set.of(
            "nabu", "elish", "enuma", "dagu", "pipa", "liuqin", "yudi", "sheng",
            "yunluo", "xun", "dizi", "ruan", "uke", "muyu", "yingtian", "flute",
            "piano", "turner", "flare", "spark"
    );

    /** Known Xiaomi XRING O1 / O3 device codenames (phones and tablets). */
    private static final Set<String> KNOWN_XRING_CODENAMES = Set.of(
            "dijun", "jinghu", "violin", "yingtian", "lhasa"
    );

    /**
     * Matches standalone "pad" (e.g. "Xiaomi Pad 8 Pro", "Redmi Pad SE", "POCO Pad", "Mi Pad",
     * "K Pad") while rejecting compound non-tablet words like "gamepad" or "keypad".
     * Kept in strict parity with module/lib/device.sh.
     */
    private static final Pattern TABLET_NAME_PATTERN = Pattern.compile("(^|[^a-z0-9])pad([^a-z0-9]|$)");
    private static final Pattern XRING_ASIC_PATTERN = Pattern.compile("^o[0-9]+_asic$");
    private static final Pattern XRING_MODEL_PATTERN = Pattern.compile("^o[0-9]+([a-z0-9_ -]*)?$");

    /** Exact XSecurity feature keys from Features.java requiring telephony / cellular modem. */
    private static final Set<String> XSECURITY_TELEPHONY_KEYS = Set.of(
            "ims_global_icons",
            "sim_volte_wfc_menus",
            "sim_backup_calling",
            "sim_success_dialog_off",
            "kashi_daily_data_limit",
            "net_quota_keep_data",
            "net_hotspot_keep",
            "privacy_operator",
            "privacy_telecom",
            "kashi_call_all",
            "call_toolbox",
            "call_noise_reduction"
    );

    /** Exact XSecurity SMS/MMS feature keys from Features.java requiring com.android.mms. */
    private static final Set<String> XSECURITY_MMS_KEYS = Set.of(
            "mms_disable_ad",
            "mms_disable_fraud_risk_tip",
            "mms_disable_overseas_risk_tip",
            "mms_im_old_device",
            "mms_verification_code_auto_copy"
    );

    /**
     * Exact Doze/AOD feature keys from Features.java requiring true OLED/Doze AOD hardware.
     * Lock screen editor and lock kits (aod_editor_unlock, aod_lunar_everywhere, aod_kits,
     * aod_kit_list, aod_kits_hide_notif, aod_kits_y, aod_kits_grid, aod_kits_square) are
     * intentionally excluded because they work on LCD devices with :keyguardeditor.
     */
    private static final Set<String> XSECURITY_AOD_HARDWARE_KEYS = Set.of(
            "aod_all_features",
            "aod_fullscreen",
            "aod_flagship_effects",
            "aod_burnin",
            "aod_timeout",
            "aod_battery_cutoff",
            "aod_dark_off",
            "aod_grayscale",
            "aod_edge_glow",
            "aod_charging_info",
            "aod_now_playing",
            "aod_screen_state",
            "aod_perf_level",
            "aod_smart_sensor",
            "aod_standard_sensors",
            "aod_kits_on_aod"
    );

    private static final String KEY_AOD_FULLSCREEN = "aod_fullscreen";
    /** Phones on which full screen AOD was tried on HyperOS 3 and works, although Xiaomi ships it switched off. */
    private static final Set<String> FULLSCREEN_AOD_TRIED_CODENAMES = Set.of("gold", "houji", "peridot");

    private static final String KEY_NOTIFY_SHORT_VIBRATION = "notify_short_vibration";
    private static final String KEY_SUPER_WIRELESS = "super_wireless_charge";

    private static final String KEY_XGOOGLE_WALLET = "wallet";
    private static final String KEY_XGOOGLE_CIRCLE_VIBRATE = "circle_vibrate";
    private static final String KEY_XGOOGLE_HEY_GOOGLE_DSP = "hey_google_dsp";

    private static volatile Snapshot testOverride;

    private static volatile Boolean cachedIsTablet;
    private static volatile Boolean cachedHasTelephonyProp;
    private static volatile Boolean cachedHasTelephonyCtx;
    private static volatile Boolean cachedHasNfcHce;
    private static volatile Boolean cachedHasNfc;
    private static volatile Boolean cachedHasVibratorProp;
    private static volatile Boolean cachedHasVibratorCtx;
    private static volatile Boolean cachedHasAodHardware;
    private static volatile Boolean cachedHasNativeFullscreenAod;
    private static volatile Boolean cachedHasStepCounter;
    private static volatile Boolean cachedHasCameraFlash;
    private static volatile Boolean cachedHasHardwareAon;
    private static volatile Boolean cachedHasGps;
    private static volatile Boolean cachedHasWirelessCharging;
    private static volatile Boolean cachedIsXringSoc;
    private static volatile Boolean cachedIsMediaTekSoc;
    private static volatile Boolean cachedHasGpp;
    private static volatile Boolean cachedHasAdspHotword;
    private static final ConcurrentHashMap<String, PackageCacheEntry> cachedPackages = new ConcurrentHashMap<>();

    private static final Object SYS_PROP_LOCK = new Object();
    private static volatile Method sysPropGetMethod;
    private static volatile boolean sysPropLookedUp;

    private static final class PackageCacheEntry {
        final boolean installed;
        final long checkedAtMs;

        PackageCacheEntry(boolean installed, long checkedAtMs) {
            this.installed = installed;
            this.checkedAtMs = checkedAtMs;
        }
    }

    /** Immutable capability snapshot used for deterministic unit tests. */
    public static final class Snapshot {
        public final boolean isTablet;
        public final boolean hasTelephony;
        public final boolean hasMmsApp;
        public final boolean hasNfcHce;
        public final boolean hasNfc;
        public final boolean hasVibrator;
        public final boolean hasAodHardware;
        public final boolean hasAodEditorApp;
        public final boolean hasStepCounter;
        public final boolean hasCameraFlash;
        public final boolean hasHardwareAon;
        public final boolean hasGps;
        public final boolean hasWirelessCharging;
        public final boolean hasGpp;
        public final boolean hasAdspHotword;
        public final boolean userUnlocked;
        public final boolean isXringSoc;
        public final boolean fullscreenAodSafe;

        public Snapshot(
                boolean isTablet,
                boolean hasTelephony,
                boolean hasMmsApp,
                boolean hasNfcHce,
                boolean hasNfc,
                boolean hasVibrator,
                boolean hasAodHardware,
                boolean hasAodEditorApp,
                boolean hasStepCounter,
                boolean hasCameraFlash,
                boolean hasHardwareAon,
                boolean hasGps,
                boolean hasWirelessCharging,
                boolean hasGpp,
                boolean hasAdspHotword
        ) {
            this(isTablet, hasTelephony, hasMmsApp, hasNfcHce, hasNfc, hasVibrator,
                    hasAodHardware, hasAodEditorApp, hasStepCounter, hasCameraFlash,
                    hasHardwareAon, hasGps, hasWirelessCharging, hasGpp, hasAdspHotword, true, false);
        }

        public Snapshot(
                boolean isTablet,
                boolean hasTelephony,
                boolean hasMmsApp,
                boolean hasNfcHce,
                boolean hasNfc,
                boolean hasVibrator,
                boolean hasAodHardware,
                boolean hasAodEditorApp,
                boolean hasStepCounter,
                boolean hasCameraFlash,
                boolean hasHardwareAon,
                boolean hasGps,
                boolean hasWirelessCharging,
                boolean hasGpp,
                boolean hasAdspHotword,
                boolean userUnlocked
        ) {
            this(isTablet, hasTelephony, hasMmsApp, hasNfcHce, hasNfc, hasVibrator,
                    hasAodHardware, hasAodEditorApp, hasStepCounter, hasCameraFlash,
                    hasHardwareAon, hasGps, hasWirelessCharging, hasGpp, hasAdspHotword,
                    userUnlocked, false);
        }

        public Snapshot(
                boolean isTablet,
                boolean hasTelephony,
                boolean hasMmsApp,
                boolean hasNfcHce,
                boolean hasNfc,
                boolean hasVibrator,
                boolean hasAodHardware,
                boolean hasAodEditorApp,
                boolean hasStepCounter,
                boolean hasCameraFlash,
                boolean hasHardwareAon,
                boolean hasGps,
                boolean hasWirelessCharging,
                boolean hasGpp,
                boolean hasAdspHotword,
                boolean userUnlocked,
                boolean isXringSoc
        ) {
            this(isTablet, hasTelephony, hasMmsApp, hasNfcHce, hasNfc, hasVibrator,
                    hasAodHardware, hasAodEditorApp, hasStepCounter, hasCameraFlash,
                    hasHardwareAon, hasGps, hasWirelessCharging, hasGpp, hasAdspHotword,
                    userUnlocked, isXringSoc, true);
        }

        private Snapshot(
                boolean isTablet,
                boolean hasTelephony,
                boolean hasMmsApp,
                boolean hasNfcHce,
                boolean hasNfc,
                boolean hasVibrator,
                boolean hasAodHardware,
                boolean hasAodEditorApp,
                boolean hasStepCounter,
                boolean hasCameraFlash,
                boolean hasHardwareAon,
                boolean hasGps,
                boolean hasWirelessCharging,
                boolean hasGpp,
                boolean hasAdspHotword,
                boolean userUnlocked,
                boolean isXringSoc,
                boolean fullscreenAodSafe
        ) {
            this.isTablet = isTablet;
            this.hasTelephony = hasTelephony;
            this.hasMmsApp = hasMmsApp;
            this.hasNfcHce = hasNfcHce;
            this.hasNfc = hasNfc;
            this.hasVibrator = hasVibrator;
            this.hasAodHardware = hasAodHardware;
            this.hasAodEditorApp = hasAodEditorApp;
            this.hasStepCounter = hasStepCounter;
            this.hasCameraFlash = hasCameraFlash;
            this.hasHardwareAon = hasHardwareAon;
            this.hasGps = hasGps;
            this.hasWirelessCharging = hasWirelessCharging;
            this.hasGpp = hasGpp;
            this.hasAdspHotword = hasAdspHotword;
            this.userUnlocked = userUnlocked;
            this.isXringSoc = isXringSoc;
            this.fullscreenAodSafe = fullscreenAodSafe;
        }

        /** Standard flagship AMOLED phone preset (all typical phone capabilities present). */
        public static Snapshot phoneDefault() {
            return new Snapshot(
                    false, // isTablet
                    true,  // hasTelephony
                    true,  // hasMmsApp
                    true,  // hasNfcHce
                    true,  // hasNfc
                    true,  // hasVibrator
                    true,  // hasAodHardware
                    true,  // hasAodEditorApp
                    true,  // hasStepCounter
                    true,  // hasCameraFlash
                    false, // hasHardwareAon
                    true,  // hasGps
                    true,  // hasWirelessCharging
                    true,  // hasGpp
                    true,  // hasAdspHotword
                    true   // userUnlocked
            );
        }

        /** Verified Xiaomi Pad 8 Pro (piano) Wi-Fi/LCD tablet preset. */
        public static Snapshot pad8ProPreset() {
            return new Snapshot(
                    true,  // isTablet
                    false, // hasTelephony
                    false, // hasMmsApp
                    false, // hasNfcHce
                    false, // hasNfc
                    false, // hasVibrator
                    false, // hasAodHardware (LCD)
                    true,  // hasAodEditorApp (com.miui.aod :keyguardeditor installed)
                    true,  // hasStepCounter (XiaoMi V2.14 present)
                    true,  // hasCameraFlash (present)
                    true,  // hasHardwareAon (aon.facev2=1)
                    false, // hasGps
                    false, // hasWirelessCharging
                    true,  // hasGpp (SM8750P gpp_app_list + frc.support)
                    true,  // hasAdspHotword (ADSP SoundTrigger active)
                    true,  // userUnlocked
                    false  // isXringSoc
            );
        }

        /** Verified Xiaomi Pad 9 Pro Max (yingtian) XRING O3 Wi-Fi/LCD tablet preset. */
        public static Snapshot pad9ProMaxPreset() {
            return new Snapshot(
                    true,  // isTablet
                    false, // hasTelephony
                    false, // hasMmsApp
                    false, // hasNfcHce
                    false, // hasNfc
                    false, // hasVibrator
                    false, // hasAodHardware (144Hz LCD)
                    true,  // hasAodEditorApp (com.miui.aod :keyguardeditor installed)
                    true,  // hasStepCounter
                    true,  // hasCameraFlash
                    true,  // hasHardwareAon
                    false, // hasGps
                    false, // hasWirelessCharging
                    false, // hasGpp (XRING O3 FISR only; no Qualcomm gppservice/gpp_app_list)
                    true,  // hasAdspHotword
                    true,  // userUnlocked
                    true   // isXringSoc
            );
        }

        public static Builder builder() {
            return new Builder(phoneDefault());
        }

        public Builder toBuilder() {
            return new Builder(this);
        }

        public static final class Builder {
            private boolean isTablet;
            private boolean hasTelephony;
            private boolean hasMmsApp;
            private boolean hasNfcHce;
            private boolean hasNfc;
            private boolean hasVibrator;
            private boolean hasAodHardware;
            private boolean hasAodEditorApp;
            private boolean hasStepCounter;
            private boolean hasCameraFlash;
            private boolean hasHardwareAon;
            private boolean hasGps;
            private boolean hasWirelessCharging;
            private boolean hasGpp;
            private boolean hasAdspHotword;
            private boolean userUnlocked;
            private boolean isXringSoc;
            private boolean fullscreenAodSafe;

            private Builder(Snapshot base) {
                this.isTablet = base.isTablet;
                this.hasTelephony = base.hasTelephony;
                this.hasMmsApp = base.hasMmsApp;
                this.hasNfcHce = base.hasNfcHce;
                this.hasNfc = base.hasNfc;
                this.hasVibrator = base.hasVibrator;
                this.hasAodHardware = base.hasAodHardware;
                this.hasAodEditorApp = base.hasAodEditorApp;
                this.hasStepCounter = base.hasStepCounter;
                this.hasCameraFlash = base.hasCameraFlash;
                this.hasHardwareAon = base.hasHardwareAon;
                this.hasGps = base.hasGps;
                this.hasWirelessCharging = base.hasWirelessCharging;
                this.hasGpp = base.hasGpp;
                this.hasAdspHotword = base.hasAdspHotword;
                this.userUnlocked = base.userUnlocked;
                this.isXringSoc = base.isXringSoc;
                this.fullscreenAodSafe = base.fullscreenAodSafe;
            }

            public Builder isTablet(boolean v) { this.isTablet = v; return this; }
            public Builder hasTelephony(boolean v) { this.hasTelephony = v; return this; }
            public Builder hasMmsApp(boolean v) { this.hasMmsApp = v; return this; }
            public Builder hasNfcHce(boolean v) { this.hasNfcHce = v; return this; }
            public Builder hasNfc(boolean v) { this.hasNfc = v; return this; }
            public Builder hasVibrator(boolean v) { this.hasVibrator = v; return this; }
            public Builder hasAodHardware(boolean v) { this.hasAodHardware = v; return this; }
            public Builder hasAodEditorApp(boolean v) { this.hasAodEditorApp = v; return this; }
            public Builder hasStepCounter(boolean v) { this.hasStepCounter = v; return this; }
            public Builder hasCameraFlash(boolean v) { this.hasCameraFlash = v; return this; }
            public Builder hasHardwareAon(boolean v) { this.hasHardwareAon = v; return this; }
            public Builder hasGps(boolean v) { this.hasGps = v; return this; }
            public Builder hasWirelessCharging(boolean v) { this.hasWirelessCharging = v; return this; }
            public Builder hasGpp(boolean v) { this.hasGpp = v; return this; }
            public Builder hasAdspHotword(boolean v) { this.hasAdspHotword = v; return this; }
            public Builder userUnlocked(boolean v) { this.userUnlocked = v; return this; }
            public Builder isXringSoc(boolean v) { this.isXringSoc = v; return this; }
            public Builder fullscreenAodSafe(boolean v) { this.fullscreenAodSafe = v; return this; }

            public Snapshot build() {
                return new Snapshot(
                        isTablet, hasTelephony, hasMmsApp, hasNfcHce, hasNfc, hasVibrator,
                        hasAodHardware, hasAodEditorApp, hasStepCounter, hasCameraFlash,
                        hasHardwareAon, hasGps, hasWirelessCharging, hasGpp, hasAdspHotword,
                        userUnlocked, isXringSoc, fullscreenAodSafe
                );
            }
        }
    }

    /** Sets a test capability snapshot override, or clears it when null. */
    public static void setTestOverride(Snapshot override) {
        testOverride = override;
        clearCache();
    }

    /** Clears all cached hardware and package detection results. */
    public static void clearCache() {
        cachedIsTablet = null;
        cachedHasTelephonyProp = null;
        cachedHasTelephonyCtx = null;
        cachedHasNfcHce = null;
        cachedHasNfc = null;
        cachedHasVibratorProp = null;
        cachedHasVibratorCtx = null;
        cachedHasAodHardware = null;
        cachedHasNativeFullscreenAod = null;
        cachedHasStepCounter = null;
        cachedHasCameraFlash = null;
        cachedHasHardwareAon = null;
        cachedHasGps = null;
        cachedHasWirelessCharging = null;
        cachedIsXringSoc = null;
        cachedIsMediaTekSoc = null;
        cachedHasGpp = null;
        cachedHasAdspHotword = null;
        cachedPackages.clear();
    }

    /** True on tablet form-factor devices via ro.build.characteristics or miui.os.Build.IS_TABLET. */
    public static boolean isTablet() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.isTablet;
        Boolean cached = cachedIsTablet;
        if (cached != null) return cached;
        boolean result = detectTablet();
        cachedIsTablet = result;
        return result;
    }

    /**
     * True when the device has cellular telephony hardware.
     * Deliberately ignores misleading properties (ro.telephony.sim_slots.count) and stub APKs
     * (com.android.phone) that remain present on Wi-Fi-only tablets.
     */
    public static boolean hasTelephony(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasTelephony;
        if (context == null) return hasTelephony();
        Boolean cached = cachedHasTelephonyCtx;
        if (cached != null) return cached;
        if (isNoRil() || isPadNoModem()) {
            cachedHasTelephonyCtx = false;
            return false;
        }
        Boolean detected = tryHasSystemFeature(safePackageManager(context), PackageManager.FEATURE_TELEPHONY);
        if (detected == null) {
            return hasTelephony();
        }
        cachedHasTelephonyCtx = detected;
        return detected;
    }

    /** Context-free telephony check using radio/modem system properties (safe on phones). */
    public static boolean hasTelephony() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasTelephony;
        Boolean cached = cachedHasTelephonyProp;
        if (cached != null) return cached;
        boolean result = !isNoRil() && !isPadNoModem();
        cachedHasTelephonyProp = result;
        return result;
    }

    /** True when Xiaomi's Messages app (com.android.mms) is installed. */
    public static boolean hasMmsApp(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasMmsApp;
        if (context == null) return hasTelephony();
        return isPackageInstalled(context, PKG_MMS);
    }

    /** True when NFC Host Card Emulation (required for contactless Wallet) is supported. */
    public static boolean hasNfcHce(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasNfcHce;
        if (context == null) return !isTablet();
        Boolean cached = cachedHasNfcHce;
        if (cached != null) return cached;
        Boolean detected = tryHasSystemFeature(
                safePackageManager(context), PackageManager.FEATURE_NFC_HOST_CARD_EMULATION);
        if (detected == null) {
            return !isTablet();
        }
        cachedHasNfcHce = detected;
        return detected;
    }

    /** True when NFC hardware is supported. */
    public static boolean hasNfc(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasNfc;
        if (context == null) return !isTablet();
        Boolean cached = cachedHasNfc;
        if (cached != null) return cached;
        Boolean detected = tryHasSystemFeature(safePackageManager(context), PackageManager.FEATURE_NFC);
        if (detected == null) {
            return !isTablet();
        }
        cachedHasNfc = detected;
        return detected;
    }

    /** True when at least one physical vibrator exists. */
    public static boolean hasVibrator(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasVibrator;
        if (context == null) return hasVibrator();
        Boolean cached = cachedHasVibratorCtx;
        if (cached != null) return cached;
        Boolean detected = detectVibratorFromContext(context);
        if (detected == null) {
            return hasVibrator();
        }
        cachedHasVibratorCtx = detected;
        return detected;
    }

    /** Context-free vibrator check with zero false-negatives on phones. */
    public static boolean hasVibrator() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasVibrator;
        Boolean cached = cachedHasVibratorProp;
        if (cached != null) return cached;
        boolean result = detectVibratorWithoutContext();
        cachedHasVibratorProp = result;
        return result;
    }

    /**
     * True when the panel supports real Always-On Display (non-LCD panel and
     * config_dozeAlwaysOnDisplayAvailable == true, falling back to non-LCD if the resource
     * cannot be read).
     */
    public static boolean hasAodHardware() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasAodHardware;
        Boolean cached = cachedHasAodHardware;
        if (cached != null) return cached;
        boolean result = detectAodHardware();
        cachedHasAodHardware = result;
        return result;
    }

    /** True when Xiaomi itself offers full screen AOD here. Read once, before any hook answers for FeatureParser. */
    public static boolean hasNativeFullscreenAod() {
        if (testOverride != null) return false;
        Boolean cached = cachedHasNativeFullscreenAod;
        if (cached != null) return cached;
        boolean result = getFeatureParserBoolean("support_aod_fullscreen", false)
                || getFeatureParserBoolean("inner_screen_support_aod_fullscreen", false);
        cachedHasNativeFullscreenAod = result;
        return result;
    }

    /**
     * Whether full screen AOD may be switched on here. Up to HyperOS 3 the system server passes the saved
     * setting to SurfaceFlinger without asking whether the phone can do it. Where it cannot, the call throws
     * and takes the system down, again on every boot and with or without this module (#9). HyperOS 4 asks.
     */
    public static boolean isFullscreenAodSafe() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.fullscreenAodSafe;
        return isFullscreenAodSafe(hasNativeFullscreenAod(),
                getSystemProperty("ro.mi.os.version.name", ""), getSystemProperty("ro.product.device", ""));
    }

    static boolean isFullscreenAodSafe(boolean nativeSupport, String osName, String device) {
        int major = hyperOsMajor(osName);
        return nativeSupport || major == 0 || major >= 4
                || (device != null && FULLSCREEN_AOD_TRIED_CODENAMES.contains(device));
    }

    /** 3 for "OS3.0", or 0 when the name is not a HyperOS version. */
    static int hyperOsMajor(String osName) {
        if (osName == null || !osName.startsWith("OS")) return 0;
        int end = 2;
        while (end < osName.length() && end < 5 && Character.isDigit(osName.charAt(end))) end++;
        return end == 2 ? 0 : Integer.parseInt(osName.substring(2, end));
    }

    /** True when com.miui.aod (which also hosts :keyguardeditor on LCD tablets) is installed. */
    public static boolean hasAodEditorApp(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasAodEditorApp;
        return isPackageInstalled(context, PKG_AOD);
    }

    /** True when a hardware step counter sensor (Sensor.TYPE_STEP_COUNTER) is available. */
    public static boolean hasStepCounter(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasStepCounter;
        if (context == null) return true;
        Boolean cached = cachedHasStepCounter;
        if (cached != null) return cached;
        try {
            Object raw = context.getSystemService(Context.SENSOR_SERVICE);
            if (raw instanceof SensorManager sm) {
                boolean result = sm.getDefaultSensor(Sensor.TYPE_STEP_COUNTER) != null;
                cachedHasStepCounter = result;
                return result;
            }
        } catch (Throwable ignored) {
            // Do not poison the static cache during early boot before SensorManager is ready.
        }
        return true;
    }

    /** True when a camera flash LED is present. */
    public static boolean hasCameraFlash(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasCameraFlash;
        if (context == null) return true;
        Boolean cached = cachedHasCameraFlash;
        if (cached != null) return cached;
        Boolean detected = tryHasSystemFeature(safePackageManager(context), PackageManager.FEATURE_CAMERA_FLASH);
        if (detected == null) {
            return true;
        }
        cachedHasCameraFlash = detected;
        return detected;
    }

    /** True when Xiaomi hardware AON (always-on vision sensor) is supported. */
    public static boolean hasHardwareAon() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasHardwareAon;
        Boolean cached = cachedHasHardwareAon;
        if (cached != null) return cached;
        boolean result = isPropTrue("ro.miui.support.aon.facev2")
                || isPropTrue("ro.miui.support.aon");
        cachedHasHardwareAon = result;
        return result;
    }

    /** True when a GPS/GNSS hardware receiver is present. */
    public static boolean hasGps(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasGps;
        if (context == null) {
            if ("disabled".equalsIgnoreCase(getSystemProperty("ro.boot.vendor.qspa.nav", ""))) {
                return false;
            }
            return !isTablet();
        }
        Boolean cached = cachedHasGps;
        if (cached != null) return cached;
        Boolean detected = tryHasSystemFeature(safePackageManager(context), PackageManager.FEATURE_LOCATION_GPS);
        if (detected == null) {
            return !"disabled".equalsIgnoreCase(getSystemProperty("ro.boot.vendor.qspa.nav", "")) && !isTablet();
        }
        cachedHasGps = detected;
        return detected;
    }

    /**
     * True when wireless charging is available. Always returns true on phones to prevent
     * false-negatives under restricted SELinux contexts; on tablets requires explicit sysfs,
     * vendor property, or FeatureParser evidence.
     */
    public static boolean hasWirelessCharging() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasWirelessCharging;
        Boolean cached = cachedHasWirelessCharging;
        if (cached != null) return cached;
        boolean result = !isTablet() || detectTabletWirelessCharging();
        cachedHasWirelessCharging = result;
        return result;
    }

    /** True when the device runs on Xiaomi's in-house XRING SoC (uses FISR, not Qualcomm GPP). */
    public static boolean isXringSoc() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.isXringSoc;
        Boolean cached = cachedIsXringSoc;
        if (cached != null) return cached;
        String chipname = getSystemProperty("ro.hardware.chipname", "");
        boolean result = isXringSocProperties(
                getSystemProperty("ro.mi.os.soc.vendor", ""),
                getSystemProperty("ro.soc.manufacturer", ""),
                getSystemProperty("ro.board.platform", ""),
                getSystemProperty("ro.hardware", ""),
                getSystemProperty("ro.soc.model", "")
        )
                || containsXring(chipname)
                || isXringAsicToken(chipname)
                || isKnownXringCodename(getSystemProperty("ro.product.device", ""))
                || isKnownXringCodename(getSystemProperty("ro.product.vendor.device", ""))
                || isKnownXringCodename(getSystemProperty("ro.product.odm.device", ""));
        cachedIsXringSoc = result;
        return result;
    }

    /** Pure property-based XRING SoC classifier for deterministic unit testing. */
    public static boolean isXringSocProperties(
            String socVendor,
            String socManufacturer,
            String boardPlatform,
            String hardware,
            String socModel
    ) {
        if (containsXring(socVendor)
                || containsXring(socManufacturer)
                || containsXring(boardPlatform)
                || containsXring(hardware)
                || containsXring(socModel)) {
            return true;
        }
        if (isXringAsicToken(boardPlatform) || isXringAsicToken(hardware) || isXringAsicToken(socModel)) {
            return true;
        }
        return isXiaomiManufacturer(socManufacturer) && isXringModelName(socModel);
    }

    /** True if {@code device} matches a known Xiaomi XRING O1 / O3 device codename. */
    public static boolean isKnownXringCodename(String device) {
        if (device == null || device.isEmpty()) return false;
        return KNOWN_XRING_CODENAMES.contains(device.trim().toLowerCase(Locale.ROOT));
    }

    private static boolean containsXring(String value) {
        return value != null && value.trim().toLowerCase(Locale.ROOT).contains("xring");
    }

    private static boolean isXringAsicToken(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        return XRING_ASIC_PATTERN.matcher(v).matches();
    }

    private static boolean isXiaomiManufacturer(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        return "xiaomi".equals(v) || v.contains("xiaomi");
    }

    private static boolean isXringModelName(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        return XRING_MODEL_PATTERN.matcher(v).matches();
    }

    /** True when the device runs on a MediaTek SoC (never uses Qualcomm GPP). */
    public static boolean isMediaTekSoc() {
        Boolean cached = cachedIsMediaTekSoc;
        if (cached != null) return cached;
        boolean result = isMediaTekSocProperties(
                getSystemProperty("ro.mi.os.soc.vendor", ""),
                getSystemProperty("ro.soc.manufacturer", ""),
                getSystemProperty("ro.board.platform", ""),
                getSystemProperty("ro.hardware", ""),
                getSystemProperty("ro.hardware.chipname", ""),
                getSystemProperty("ro.soc.model", "")
        );
        cachedIsMediaTekSoc = result;
        return result;
    }

    /** Pure property-based MediaTek SoC classifier for deterministic unit testing. */
    public static boolean isMediaTekSocProperties(
            String socVendor,
            String socManufacturer,
            String boardPlatform,
            String hardware,
            String chipname,
            String socModel
    ) {
        return isMediaTekToken(socVendor)
                || isMediaTekToken(socManufacturer)
                || isMediaTekToken(boardPlatform)
                || isMediaTekToken(hardware)
                || isMediaTekToken(chipname)
                || isMediaTekToken(socModel);
    }

    private static boolean isMediaTekToken(String value) {
        if (value == null) return false;
        String v = value.trim().toLowerCase(Locale.ROOT);
        if (v.isEmpty()) return false;
        if (v.contains("mediatek") || v.contains("dimensity")
                || "mtk".equals(v) || v.startsWith("mtk_") || v.startsWith("mtk-")) {
            return true;
        }
        return v.length() >= 3 && v.startsWith("mt") && Character.isDigit(v.charAt(2));
    }

    /**
     * Pure Qualcomm GPP hardware classifier.
     * Standalone {@code ro.vendor.gpp.frc.support=true} is deliberately excluded because XRING O3
     * devices (e.g. Pad 9 Pro Max / yingtian) reuse that property for XRING FISR without Qualcomm's
     * {@code gppservice} or {@code gpp_app_list}.
     */
    public static boolean detectGppSupport(
            boolean xringSoc,
            boolean hasGppServiceBin,
            boolean hasSysExtList,
            boolean hasProdList,
            boolean gppServiceProp
    ) {
        return detectGppSupport(xringSoc, false, hasGppServiceBin, hasSysExtList, hasProdList, gppServiceProp);
    }

    /** Pure Qualcomm GPP hardware classifier excluding both XRING and MediaTek SoCs. */
    public static boolean detectGppSupport(
            boolean xringSoc,
            boolean mediaTekSoc,
            boolean hasGppServiceBin,
            boolean hasSysExtList,
            boolean hasProdList,
            boolean gppServiceProp
    ) {
        if (xringSoc || mediaTekSoc) return false;
        return hasGppServiceBin || hasSysExtList || hasProdList || gppServiceProp;
    }

    /** True when Qualcomm Game Post Processing (GPP/FRC) is present on the device. */
    public static boolean hasGpp() {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasGpp;
        Boolean cached = cachedHasGpp;
        if (cached != null) return cached;
        boolean result = detectGppSupport(
                isXringSoc(),
                isMediaTekSoc(),
                fileExists("/system_ext/bin/gppservice"),
                fileExists("/system_ext/etc/gpp_app_list"),
                fileExists("/product/etc/displayconfig/gpp_app_list"),
                isPropTrue("ro.vendor.display.gppservice.support")
        );
        cachedHasGpp = result;
        return result;
    }

    /**
     * True unless microphone hardware is missing or SoundTrigger/ADSP hotword is explicitly
     * marked disabled by system properties.
     */
    public static boolean hasAdspHotword(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.hasAdspHotword;
        Boolean cached = cachedHasAdspHotword;
        if (cached != null) return cached;
        boolean propSupported = isSoundTriggerPropEnabled();
        if (context == null) {
            return propSupported;
        }
        Boolean hasMic = tryHasSystemFeature(safePackageManager(context), PackageManager.FEATURE_MICROPHONE);
        if (hasMic == null) {
            return propSupported;
        }
        boolean result = hasMic && propSupported;
        cachedHasAdspHotword = result;
        return result;
    }

    /** Checks whether a package is installed (short-TTL cached to keep UI scrolls fast). */
    public static boolean isPackageInstalled(Context context, String packageName) {
        if (packageName == null || packageName.isEmpty()) return false;
        Snapshot ov = testOverride;
        if (ov != null) {
            if (PKG_MMS.equals(packageName)) return ov.hasMmsApp;
            if (PKG_AOD.equals(packageName)) return ov.hasAodEditorApp;
        }
        if (context == null) return false;
        long now = safeElapsedRealtime();
        PackageCacheEntry entry = cachedPackages.get(packageName);
        if (entry != null && now >= entry.checkedAtMs && (now - entry.checkedAtMs) < PACKAGE_CACHE_TTL_MS) {
            return entry.installed;
        }
        PackageManager pm = safePackageManager(context);
        if (pm == null) return false;
        boolean installed;
        try {
            installed = pm.getPackageInfo(packageName, 0) != null;
        } catch (PackageManager.NameNotFoundException notFound) {
            installed = false;
        } catch (Throwable ignored) {
            installed = false;
        }
        cachedPackages.put(packageName, new PackageCacheEntry(installed, now));
        return installed;
    }

    /** Safe wrapper around UserManager.isUserUnlocked(); returns true when context is null. */
    public static boolean isUserUnlocked(Context context) {
        Snapshot ov = testOverride;
        if (ov != null) return ov.userUnlocked;
        if (context == null) return true;
        try {
            Object raw = context.getSystemService(Context.USER_SERVICE);
            if (raw instanceof UserManager um) {
                return um.isUserUnlocked();
            }
        } catch (Throwable ignored) {
            // Fall through to true.
        }
        return true;
    }

    /** True when the given module feature key is supported on this device. */
    public static boolean isFeatureSupported(Context context, String moduleName, String key) {
        return unsupportedReasonCode(context, moduleName, key) == null;
    }

    /**
     * Returns one of the {@code REASON_*} constants if the feature key is unsupported on this
     * tablet, or {@code null} when supported. On phones ({@code !isTablet()}) every XApps feature
     * remains available, except full screen AOD where it would put the phone into a boot loop.
     */
    public static String unsupportedReasonCode(Context context, String moduleName, String key) {
        if (!isTablet()) return fullscreenAodReason(key);
        if (key == null || key.isEmpty()) return null;
        String mod = moduleName == null ? "" : moduleName.toLowerCase(Locale.ROOT);
        if (MODULE_XSECURITY.equals(mod) || MODULE_XAOD.equals(mod)) {
            if (XSECURITY_TELEPHONY_KEYS.contains(key)) {
                return hasTelephony(context) ? null : REASON_NO_TELEPHONY;
            }
            if (XSECURITY_MMS_KEYS.contains(key)) {
                return hasMmsApp(context) ? null : REASON_NO_MMS;
            }
            if (KEY_NOTIFY_SHORT_VIBRATION.equals(key)) {
                return hasVibrator(context) ? null : REASON_NO_VIBRATOR;
            }
            if (KEY_SUPER_WIRELESS.equals(key)) {
                return hasWirelessCharging() ? null : REASON_NO_WIRELESS_CHARGING;
            }
            if (XSECURITY_AOD_HARDWARE_KEYS.contains(key)) {
                return hasAodHardware() ? fullscreenAodReason(key) : REASON_NO_AOD;
            }
            return null;
        }
        if (MODULE_XGOOGLE.equals(mod)) {
            String normalized = key.startsWith(XGOOGLE_UI_PREFIX)
                    ? key.substring(XGOOGLE_UI_PREFIX.length())
                    : key;
            if (KEY_XGOOGLE_WALLET.equals(normalized)) {
                return hasNfcHce(context) ? null : REASON_NO_NFC;
            }
            if (KEY_XGOOGLE_CIRCLE_VIBRATE.equals(normalized)) {
                return hasVibrator(context) ? null : REASON_NO_VIBRATOR;
            }
            if (KEY_XGOOGLE_HEY_GOOGLE_DSP.equals(normalized)) {
                return hasAdspHotword(context) ? null : REASON_NO_ADSP;
            }
            return null;
        }
        if (MODULE_XNOTIFY.equals(mod)) {
            return null;
        }
        return null;
    }

    private static String fullscreenAodReason(String key) {
        return KEY_AOD_FULLSCREEN.equals(key) && !isFullscreenAodSafe() ? REASON_FULLSCREEN_AOD_UNSAFE : null;
    }

    /** True if {@code device} matches a known Xiaomi / Redmi / POCO tablet codename. */
    public static boolean isKnownTabletCodename(String device) {
        if (device == null || device.isEmpty()) return false;
        return KNOWN_TABLET_CODENAMES.contains(device.trim().toLowerCase(Locale.ROOT));
    }

    /** True if a market name or model string identifies a Xiaomi / Redmi / POCO tablet. */
    public static boolean isTabletMarketOrModelName(String name) {
        if (name == null || name.isEmpty()) return false;
        String lower = name.trim().toLowerCase(Locale.ROOT);
        if (lower.contains("xiaomi pad") || lower.contains("redmi pad")
                || lower.contains("poco pad") || lower.contains("mi pad")
                || lower.contains("k pad")) {
            return true;
        }
        return TABLET_NAME_PATTERN.matcher(lower).find();
    }

    private static boolean detectTablet() {
        String chars = getSystemProperty("ro.build.characteristics", "");
        if (!chars.isEmpty()) {
            for (String token : chars.split(",")) {
                if ("tablet".equalsIgnoreCase(token.trim())) {
                    return true;
                }
            }
        }
        try {
            Class<?> miuiBuild = Class.forName("miui.os.Build");
            Field f = miuiBuild.getField("IS_TABLET");
            if (f.getBoolean(null)) {
                return true;
            }
        } catch (Throwable ignored) {
            // Fall through to Xiaomi/Redmi/POCO tablet series scan.
        }
        if (isKnownTabletCodename(getSystemProperty("ro.product.device", ""))
                || isKnownTabletCodename(getSystemProperty("ro.product.vendor.device", ""))
                || isKnownTabletCodename(getSystemProperty("ro.product.odm.device", ""))) {
            return true;
        }
        return isTabletMarketOrModelName(getSystemProperty("ro.product.marketname", ""))
                || isTabletMarketOrModelName(getSystemProperty("ro.product.vendor.marketname", ""))
                || isTabletMarketOrModelName(getSystemProperty("ro.product.odm.marketname", ""))
                || isTabletMarketOrModelName(getSystemProperty("ro.product.model", ""));
    }

    private static boolean isNoRil() {
        return isPropTrue("ro.radio.noril");
    }

    private static boolean isPadNoModem() {
        return isPropTrue("ro.vendor.audio.pad.no.modem")
                || "disabled".equalsIgnoreCase(getSystemProperty("ro.boot.vendor.qspa.modem", ""));
    }

    @SuppressWarnings("deprecation")
    private static Boolean detectVibratorFromContext(Context context) {
        try {
            if (Build.VERSION.SDK_INT >= Build.VERSION_CODES.S) {
                Object rawVm = context.getSystemService(Context.VIBRATOR_MANAGER_SERVICE);
                if (rawVm instanceof VibratorManager vm) {
                    int[] ids = vm.getVibratorIds();
                    return ids != null && ids.length > 0;
                }
            }
            Object rawVib = context.getSystemService(Context.VIBRATOR_SERVICE);
            if (rawVib instanceof Vibrator v) {
                return v.hasVibrator();
            }
        } catch (Throwable ignored) {
            // Fall back to context-free probe.
        }
        return null;
    }

    private static boolean detectVibratorWithoutContext() {
        String dfs = getSystemProperty("sys.haptic.dfs.support", "");
        if ("true".equalsIgnoreCase(dfs) || "1".equals(dfs)) {
            return true;
        }
        if (fileExists("/sys/class/leds/vibrator")) {
            return true;
        }
        if (!isTablet()) {
            // Never produce false-negatives on phones when SELinux blocks sysfs reads.
            return true;
        }
        if ("false".equalsIgnoreCase(dfs) || "0".equals(dfs)) {
            return false;
        }
        String motor = getSystemProperty("sys.haptic.motor", "");
        return !motor.isEmpty() && !"none".equalsIgnoreCase(motor) && !"0".equals(motor);
    }

    private static boolean detectAodHardware() {
        String displayType = getSystemProperty("ro.vendor.display.type", "");
        if ("lcd".equalsIgnoreCase(displayType)) {
            return false;
        }
        try {
            Resources sysRes = Resources.getSystem();
            if (sysRes != null) {
                int id = sysRes.getIdentifier("config_dozeAlwaysOnDisplayAvailable", "bool", "android");
                if (id != 0) {
                    return sysRes.getBoolean(id);
                }
            }
        } catch (Throwable ignored) {
            // Safe fallback below when framework resources cannot be queried.
        }
        return !"lcd".equalsIgnoreCase(displayType);
    }

    private static boolean detectTabletWirelessCharging() {
        try {
            File psDir = new File("/sys/class/power_supply");
            File[] entries = psDir.listFiles();
            if (entries != null) {
                for (File entry : entries) {
                    String name = entry.getName().toLowerCase(Locale.ROOT);
                    if (name.contains("wireless") || name.equals("wls")) {
                        return true;
                    }
                }
            }
        } catch (Throwable ignored) {
            // Ignore unreadable sysfs.
        }
        if (isPropTrue("ro.vendor.wireless")
                || isPropTrue("ro.vendor.wireless.charge")
                || isPropTrue("ro.vendor.wireless.charging")) {
            return true;
        }
        return getFeatureParserBoolean("support_wireless_charge", false)
                || getFeatureParserBoolean("support_wireless_charging", false);
    }

    private static boolean isSoundTriggerPropEnabled() {
        if (isPropTrue("ro.vendor.audio.soundtrigger.disabled")) {
            return false;
        }
        String support = getSystemProperty("ro.vendor.audio.soundtrigger.support", "");
        if ("false".equalsIgnoreCase(support) || "0".equals(support)) {
            return false;
        }
        return true;
    }

    private static boolean getFeatureParserBoolean(String name, boolean defaultValue) {
        try {
            Class<?> fp = Class.forName("miui.util.FeatureParser");
            Method m = fp.getMethod("getBoolean", String.class, boolean.class);
            Object val = m.invoke(null, name, defaultValue);
            return val instanceof Boolean ? (Boolean) val : defaultValue;
        } catch (Throwable ignored) {
            return defaultValue;
        }
    }

    private static PackageManager safePackageManager(Context context) {
        if (context == null) return null;
        try {
            return context.getPackageManager();
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Boolean tryHasSystemFeature(PackageManager pm, String feature) {
        if (pm == null) return null;
        try {
            return pm.hasSystemFeature(feature);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static boolean fileExists(String path) {
        try {
            return new File(path).exists();
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static long safeElapsedRealtime() {
        try {
            return SystemClock.elapsedRealtime();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private static boolean isPropTrue(String key) {
        String val = getSystemProperty(key, "");
        return "true".equalsIgnoreCase(val) || "1".equals(val);
    }

    private static Method resolveSystemPropertiesGet() {
        synchronized (SYS_PROP_LOCK) {
            if (!sysPropLookedUp) {
                try {
                    Class<?> sp = Class.forName("android.os.SystemProperties");
                    sysPropGetMethod = sp.getMethod("get", String.class, String.class);
                } catch (Throwable ignored) {
                    // Unavailable in host JVM unit tests.
                } finally {
                    sysPropLookedUp = true;
                }
            }
            return sysPropGetMethod;
        }
    }

    private static String getSystemProperty(String key, String fallback) {
        try {
            // Read sysPropLookedUp before sysPropGetMethod so the volatile write order
            // (sysPropGetMethod -> sysPropLookedUp = true) establishes happens-before.
            Method get = sysPropLookedUp ? sysPropGetMethod : resolveSystemPropertiesGet();
            if (get != null) {
                Object val = get.invoke(null, key, fallback);
                if (val instanceof String s) {
                    return s.trim();
                }
            }
        } catch (Throwable ignored) {
            // Unavailable in host JVM unit tests.
        }
        return fallback;
    }

    private DeviceCapabilities() { }
}

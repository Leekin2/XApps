package io.github.leekin2.xapps.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.pm.PackageManager;
import java.lang.reflect.Field;
import java.util.Locale;
import org.junit.After;
import org.junit.Test;

/** Unit tests for DeviceCapabilities presets, reason codes, and cache/override lifecycle. */
public class DeviceCapabilitiesTest {

    private static final String[] TELEPHONY_KEYS = {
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
    };

    private static final String[] MMS_KEYS = {
            "mms_disable_ad",
            "mms_disable_fraud_risk_tip",
            "mms_disable_overseas_risk_tip",
            "mms_im_old_device",
            "mms_verification_code_auto_copy"
    };

    private static final String[] AOD_HARDWARE_KEYS = {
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
    };

    private static final String[] LCD_EDITOR_AND_KIT_KEYS = {
            "aod_editor_unlock",
            "aod_lunar_everywhere",
            "aod_kits",
            "aod_kit_list",
            "aod_kits_hide_notif",
            "aod_kits_y",
            "aod_kits_grid",
            "aod_kits_square"
    };

    @After
    public void tearDown() {
        DeviceCapabilities.setTestOverride(null);
    }

    /** #9: up to HyperOS 3 the system server goes down on every boot where SurfaceFlinger lacks the mode. */
    @Test
    public void fullscreenAodIsRefusedWhereItWouldBootLoop() {
        assertFalse(DeviceCapabilities.isFullscreenAodSafe(false, "OS3.0", "tanzanite"));
        assertFalse(DeviceCapabilities.isFullscreenAodSafe(false, "OS3.0", "malachite"));
        assertFalse(DeviceCapabilities.isFullscreenAodSafe(false, "OS2.0", "tanzanite"));
        assertFalse(DeviceCapabilities.isFullscreenAodSafe(false, "OS3.0", null));
        assertFalse(DeviceCapabilities.isFullscreenAodSafe(false, "OS3.0", ""));

        assertTrue("Xiaomi offers it itself", DeviceCapabilities.isFullscreenAodSafe(true, "OS3.0", "tanzanite"));
        assertTrue("Tried on HyperOS 3", DeviceCapabilities.isFullscreenAodSafe(false, "OS3.0", "houji"));
        assertTrue("Fixed in HyperOS 4", DeviceCapabilities.isFullscreenAodSafe(false, "OS4.0", "tanzanite"));
        assertTrue(DeviceCapabilities.isFullscreenAodSafe(false, "OS10.0", "tanzanite"));
        assertTrue("Unknown version stays as before", DeviceCapabilities.isFullscreenAodSafe(false, "", "tanzanite"));

        assertEquals(3, DeviceCapabilities.hyperOsMajor("OS3.0"));
        assertEquals(4, DeviceCapabilities.hyperOsMajor("OS4"));
        assertEquals(10, DeviceCapabilities.hyperOsMajor("OS10.1"));
        assertEquals(0, DeviceCapabilities.hyperOsMajor("V816"));
        assertEquals(0, DeviceCapabilities.hyperOsMajor("OS"));
        assertEquals(0, DeviceCapabilities.hyperOsMajor(null));
        assertEquals(999, DeviceCapabilities.hyperOsMajor("OS99999999999"));
    }

    @Test
    public void unsafeFullscreenAodHidesOnlyThatSwitch() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.builder().fullscreenAodSafe(false).build());
        assertEquals(DeviceCapabilities.REASON_FULLSCREEN_AOD_UNSAFE,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XAOD, "aod_fullscreen"));
        for (String key : AOD_HARDWARE_KEYS) {
            if ("aod_fullscreen".equals(key)) continue;
            assertNull(key, DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XAOD, key));
        }
        // A tablet without AOD hardware keeps its own, more fitting reason.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder()
                .fullscreenAodSafe(false).build());
        assertEquals(DeviceCapabilities.REASON_NO_AOD,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XAOD, "aod_fullscreen"));
    }

    @Test
    public void phoneDefaultSupportsEveryFeatureWithZeroRegressions() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault());

        assertFalse(DeviceCapabilities.isTablet());
        assertTrue(DeviceCapabilities.hasTelephony());
        assertTrue(DeviceCapabilities.hasTelephony(null));
        assertTrue(DeviceCapabilities.hasMmsApp(null));
        assertTrue(DeviceCapabilities.hasNfcHce(null));
        assertTrue(DeviceCapabilities.hasNfc(null));
        assertTrue(DeviceCapabilities.hasVibrator());
        assertTrue(DeviceCapabilities.hasVibrator(null));
        assertTrue(DeviceCapabilities.hasAodHardware());
        assertTrue(DeviceCapabilities.hasAodEditorApp(null));
        assertTrue(DeviceCapabilities.hasStepCounter(null));
        assertTrue(DeviceCapabilities.hasCameraFlash(null));
        assertFalse(DeviceCapabilities.hasHardwareAon());
        assertTrue(DeviceCapabilities.hasGps(null));
        assertTrue(DeviceCapabilities.hasWirelessCharging());
        assertTrue(DeviceCapabilities.hasGpp());
        assertTrue(DeviceCapabilities.hasAdspHotword(null));
        assertTrue(DeviceCapabilities.isUserUnlocked(null));

        for (String key : TELEPHONY_KEYS) {
            assertTrue("Phone must support " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
            assertNull(DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }
        for (String key : MMS_KEYS) {
            assertTrue("Phone must support " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }
        for (String key : AOD_HARDWARE_KEYS) {
            assertTrue("Phone must support " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XAOD, key));
        }
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, "notify_short_vibration"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, "super_wireless_charge"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "wallet"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_wallet"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "circle_vibrate"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_circle_vibrate"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "hey_google_dsp"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_hey_google_dsp"));
    }

    @Test
    public void pad8ProPresetFlagsAllHardwareUnsupportedFeaturesAndKeepsLcdEditorKits() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset());

        assertTrue(DeviceCapabilities.isTablet());
        assertFalse(DeviceCapabilities.hasTelephony());
        assertFalse(DeviceCapabilities.hasTelephony(null));
        assertFalse(DeviceCapabilities.hasMmsApp(null));
        assertFalse(DeviceCapabilities.hasNfcHce(null));
        assertFalse(DeviceCapabilities.hasNfc(null));
        assertFalse(DeviceCapabilities.hasVibrator());
        assertFalse(DeviceCapabilities.hasVibrator(null));
        assertFalse(DeviceCapabilities.hasAodHardware());
        assertTrue(DeviceCapabilities.hasAodEditorApp(null));
        assertTrue(DeviceCapabilities.hasStepCounter(null));
        assertTrue(DeviceCapabilities.hasCameraFlash(null));
        assertTrue(DeviceCapabilities.hasHardwareAon());
        assertFalse(DeviceCapabilities.hasGps(null));
        assertFalse(DeviceCapabilities.hasWirelessCharging());
        assertTrue(DeviceCapabilities.hasGpp());
        assertTrue(DeviceCapabilities.hasAdspHotword(null));
        assertTrue(DeviceCapabilities.isPackageInstalled(null, "com.miui.aod"));
        assertFalse(DeviceCapabilities.isPackageInstalled(null, "com.android.mms"));

        for (String key : TELEPHONY_KEYS) {
            assertFalse("Pad 8 Pro must not support " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
            assertEquals(DeviceCapabilities.REASON_NO_TELEPHONY,
                    DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }

        for (String key : MMS_KEYS) {
            assertFalse("Pad 8 Pro must not support " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
            assertEquals(DeviceCapabilities.REASON_NO_MMS,
                    DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }

        assertEquals(DeviceCapabilities.REASON_NO_VIBRATOR,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, "notify_short_vibration"));
        assertEquals(DeviceCapabilities.REASON_NO_WIRELESS_CHARGING,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, "super_wireless_charge"));

        for (String key : AOD_HARDWARE_KEYS) {
            assertEquals(DeviceCapabilities.REASON_NO_AOD,
                    DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key));
            assertEquals(DeviceCapabilities.REASON_NO_AOD,
                    DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XAOD, key));
        }

        // Lock screen editor & kits remain supported on LCD tablets.
        for (String key : LCD_EDITOR_AND_KIT_KEYS) {
            assertTrue("LCD tablet must keep " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
            assertTrue("LCD tablet must keep " + key + " under xaod",
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XAOD, key));
        }

        // XGoogle keys: both raw FeaturePolicy keys and UI feature_-prefixed keys are matched.
        assertEquals(DeviceCapabilities.REASON_NO_NFC,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, "wallet"));
        assertEquals(DeviceCapabilities.REASON_NO_NFC,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_wallet"));
        assertEquals(DeviceCapabilities.REASON_NO_VIBRATOR,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, "circle_vibrate"));
        assertEquals(DeviceCapabilities.REASON_NO_VIBRATOR,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_circle_vibrate"));
        // Pad 8 Pro has working ADSP SoundTrigger -> hey_google_dsp stays supported!
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "hey_google_dsp"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_hey_google_dsp"));

        // XNotify features remain supported on Pad 8 Pro.
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XNOTIFY, "forward"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XNOTIFY, "music_spectrum"));
    }

    @Test
    public void oledTabletAndNoAdspCustomSnapshotsWorkViaBuilder() {
        DeviceCapabilities.Snapshot oledNoAdsp = DeviceCapabilities.Snapshot.pad8ProPreset()
                .toBuilder()
                .hasAodHardware(true)
                .hasAdspHotword(false)
                .userUnlocked(false)
                .build();
        DeviceCapabilities.setTestOverride(oledNoAdsp);

        assertTrue(DeviceCapabilities.hasAodHardware());
        for (String key : AOD_HARDWARE_KEYS) {
            assertTrue("OLED tablet must support " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XAOD, key));
        }
        assertEquals(DeviceCapabilities.REASON_NO_ADSP,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, "hey_google_dsp"));
        assertEquals(DeviceCapabilities.REASON_NO_ADSP,
                DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_hey_google_dsp"));
        assertFalse(DeviceCapabilities.isUserUnlocked(null));
    }

    @Test
    public void nullAndUnknownInputsAreSafeWithoutOverride() {
        DeviceCapabilities.setTestOverride(null);
        DeviceCapabilities.clearCache();

        assertTrue(DeviceCapabilities.isUserUnlocked(null));
        assertFalse(DeviceCapabilities.isPackageInstalled(null, null));
        assertFalse(DeviceCapabilities.isPackageInstalled(null, ""));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, null, null));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, ""));
        assertNull(DeviceCapabilities.unsupportedReasonCode(null, "unknown_mod", "unknown_key"));
        // Host JVM without Android properties behaves safely like a phone (no false-negatives).
        assertFalse(DeviceCapabilities.isTablet());
        assertTrue(DeviceCapabilities.hasTelephony());
        assertTrue(DeviceCapabilities.hasVibrator());
        assertTrue(DeviceCapabilities.hasAodHardware());
        assertTrue(DeviceCapabilities.hasWirelessCharging());
    }

    @Test
    public void lcdNfcLessMmsLessPhoneNeverHidesOrDisablesAnyFeature() {
        DeviceCapabilities.Snapshot strippedPhone = DeviceCapabilities.Snapshot.builder()
                .isTablet(false)
                .hasTelephony(false)
                .hasMmsApp(false)
                .hasNfcHce(false)
                .hasNfc(false)
                .hasVibrator(false)
                .hasAodHardware(false)
                .hasAodEditorApp(false)
                .hasStepCounter(false)
                .hasCameraFlash(false)
                .hasGps(false)
                .hasWirelessCharging(false)
                .hasAdspHotword(false)
                .build();
        DeviceCapabilities.setTestOverride(strippedPhone);

        assertFalse(DeviceCapabilities.isTablet());
        for (String key : TELEPHONY_KEYS) {
            assertTrue("Phone must keep " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
            assertNull(DeviceCapabilities.unsupportedReasonCode(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }
        for (String key : MMS_KEYS) {
            assertTrue("Phone must keep " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }
        for (String key : AOD_HARDWARE_KEYS) {
            assertTrue("Phone must keep " + key,
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XAOD, key));
            assertTrue("Phone must keep " + key + " in xsecurity",
                    DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, key));
        }
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, "notify_short_vibration"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XSECURITY, "super_wireless_charge"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "wallet"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_wallet"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "circle_vibrate"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_circle_vibrate"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "hey_google_dsp"));
        assertTrue(DeviceCapabilities.isFeatureSupported(null, DeviceCapabilities.MODULE_XGOOGLE, "feature_hey_google_dsp"));
    }

    @Test
    public void xiaomiRedmiPocoTabletSeriesScanRecognizesTabletsAndRejectsPhones() {
        String[] knownTablets = {
                "nabu", "elish", "enuma", "dagu", "pipa", "liuqin", "yudi", "sheng",
                "yunluo", "xun", "dizi", "ruan", "uke", "muyu", "yingtian", "flute",
                "piano", "turner", "flare", "spark"
        };
        for (String codename : knownTablets) {
            assertTrue("Expected known tablet codename: " + codename,
                    DeviceCapabilities.isKnownTabletCodename(codename));
            assertTrue("Expected case-insensitive match: " + codename,
                    DeviceCapabilities.isKnownTabletCodename(codename.toUpperCase(Locale.ROOT)));
        }

        // "breeze" is Redmi 13 5G / Redmi Note 13R / POCO M6 Plus 5G smartphone, never a tablet.
        String[] phoneCodenames = {
                "breeze", "madrid", "xuanyuan", "haotian", "houji", "shennong", "vermeer", "marble", "", null
        };
        for (String phone : phoneCodenames) {
            assertFalse("Phone codename must not match tablet: " + phone,
                    DeviceCapabilities.isKnownTabletCodename(phone));
        }

        String[] tabletNames = {
                "Xiaomi Pad 8 Pro",
                "Redmi Pad SE 8.7",
                "POCO Pad",
                "POCO Pad M1",
                "Mi Pad 5 Pro",
                "REDMI K Pad",
                "Xiaomi Pad7 Pro",
                "Pad 6S Pro 12.4"
        };
        for (String name : tabletNames) {
            assertTrue("Expected tablet model/market name: " + name,
                    DeviceCapabilities.isTabletMarketOrModelName(name));
        }

        String[] nonTabletNames = {
                "Black Shark GamePad",
                "Redmi KeyPad Edition",
                "Xiaomi 15 Ultra",
                "Redmi Note 14 Pro",
                "POCO F7 Pro",
                "Padded Case",
                "Pad7",
                "",
                null
        };
        for (String name : nonTabletNames) {
            assertFalse("Non-tablet name must not match tablet: " + name,
                    DeviceCapabilities.isTabletMarketOrModelName(name));
        }
    }

    @Test
    public void xringAndMediaTekSocDetectionAndGppQuarantine() {
        // Xiaomi XRING O1 / O3 properties (explicit xring, O1_asic/o3_asic, Xiaomi + O1/O3)
        assertTrue(DeviceCapabilities.isXringSocProperties("xring", "XRing", "xring_o3_asic", "xring", "O3"));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "XRing", "", "", ""));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "", "xring_o1_asic", "", ""));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "", "O1_asic", "", ""));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "", "o1_asic", "", ""));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "", "o3_asic", "", ""));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "", "", "O3_asic", ""));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "Xiaomi", "", "", "O1"));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "Xiaomi", "", "", "O3"));
        assertTrue(DeviceCapabilities.isXringSocProperties("", "", "", "", "XRING O3"));

        for (String xringCode : new String[]{"dijun", "jinghu", "violin", "yingtian", "lhasa"}) {
            assertTrue("Expected XRING codename: " + xringCode,
                    DeviceCapabilities.isKnownXringCodename(xringCode));
            assertTrue("Expected case-insensitive XRING codename: " + xringCode,
                    DeviceCapabilities.isKnownXringCodename(xringCode.toUpperCase(Locale.ROOT)));
        }
        for (String nonXring : new String[]{"madrid", "piano", "breeze", "xuanyuan", "", null}) {
            assertFalse("Non-XRING codename must not match: " + nonXring,
                    DeviceCapabilities.isKnownXringCodename(nonXring));
        }

        // Qualcomm & MediaTek devices must never be classified as XRING
        assertFalse(DeviceCapabilities.isXringSocProperties("qcom", "Qualcomm", "sun", "qcom", "SM8750P"));
        assertFalse(DeviceCapabilities.isXringSocProperties("mtk", "Mediatek", "mt6991", "mt6991", "MT6991"));
        assertFalse(DeviceCapabilities.isXringSocProperties("", "Xiaomi", "", "", "SM8750"));
        assertFalse(DeviceCapabilities.isXringSocProperties(null, null, null, null, null));
        assertFalse(DeviceCapabilities.isXringSocProperties("", "", "", "", ""));

        // MediaTek detection must match MTK / mt[0-9]* / Mediatek while never matching Qualcomm MTP
        assertTrue(DeviceCapabilities.isMediaTekSocProperties("mtk", "", "", "", "", ""));
        assertTrue(DeviceCapabilities.isMediaTekSocProperties("", "Mediatek", "", "", "", ""));
        assertTrue(DeviceCapabilities.isMediaTekSocProperties("", "", "mt6991", "", "", ""));
        assertTrue(DeviceCapabilities.isMediaTekSocProperties("", "", "", "mt6899", "", ""));
        assertTrue(DeviceCapabilities.isMediaTekSocProperties("", "", "", "", "MT6897", ""));
        assertTrue(DeviceCapabilities.isMediaTekSocProperties("", "", "", "", "", "Dimensity 9400"));
        assertFalse(DeviceCapabilities.isMediaTekSocProperties("qcom", "Qualcomm", "sun", "qcom", "mtp", "SM8750P"));
        assertFalse(DeviceCapabilities.isMediaTekSocProperties("xring", "Xiaomi", "o3_asic", "xring", "", "O3"));
        assertFalse(DeviceCapabilities.isMediaTekSocProperties(null, null, null, null, null, null));

        // Qualcomm GPP detection: XRING and MediaTek are always quarantined; standalone frc prop is ignored
        assertFalse("XRING O3 must quarantine Qualcomm GPP",
                DeviceCapabilities.detectGppSupport(true, false, false, false, false));
        assertFalse("XRING O3 must quarantine GPP even if stub artifacts appear",
                DeviceCapabilities.detectGppSupport(true, true, true, true, true));
        assertFalse("MediaTek must quarantine GPP even if shared partition artifacts appear",
                DeviceCapabilities.detectGppSupport(false, true, true, true, true, true));
        assertFalse("Non-XRING without GPP bin/list/service prop must be false",
                DeviceCapabilities.detectGppSupport(false, false, false, false, false));
        assertTrue("Pad 8 Pro (piano) with /system_ext/etc/gpp_app_list must keep GPP",
                DeviceCapabilities.detectGppSupport(false, false, false, true, false, false));
        assertTrue("Snapdragon phone with /system_ext/bin/gppservice must keep GPP",
                DeviceCapabilities.detectGppSupport(false, false, true, false, false, false));
        assertTrue("Snapdragon phone with /product/etc/displayconfig/gpp_app_list must keep GPP",
                DeviceCapabilities.detectGppSupport(false, false, false, false, true, false));
        assertTrue("Snapdragon phone with ro.vendor.display.gppservice.support must keep GPP",
                DeviceCapabilities.detectGppSupport(false, false, false, false, false, true));

        // Verified Pad 9 Pro Max preset
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad9ProMaxPreset());
        assertTrue(DeviceCapabilities.isTablet());
        assertTrue(DeviceCapabilities.isXringSoc());
        assertFalse(DeviceCapabilities.hasGpp());
        assertFalse(DeviceCapabilities.hasAodHardware());
        assertTrue(DeviceCapabilities.hasAodEditorApp(null));
        assertFalse(DeviceCapabilities.hasTelephony());
    }

    @Test
    public void earlyBootNullServicesNeverPoisonStaticCapabilityCaches() throws Exception {
        DeviceCapabilities.setTestOverride(null);
        DeviceCapabilities.clearCache();

        Context earlyBootCtx = new ContextWrapper(null) {
            @Override
            public PackageManager getPackageManager() {
                return null;
            }

            @Override
            public Object getSystemService(String name) {
                return null;
            }
        };

        assertTrue(DeviceCapabilities.hasTelephony(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasNfcHce(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasNfc(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasStepCounter(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasCameraFlash(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasGps(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasAdspHotword(earlyBootCtx));
        assertTrue(DeviceCapabilities.hasVibrator(earlyBootCtx));

        String[] unpoisonedCacheFields = {
                "cachedHasTelephonyCtx",
                "cachedHasNfcHce",
                "cachedHasNfc",
                "cachedHasStepCounter",
                "cachedHasCameraFlash",
                "cachedHasGps",
                "cachedHasAdspHotword",
                "cachedHasVibratorCtx"
        };
        for (String fieldName : unpoisonedCacheFields) {
            Field field = DeviceCapabilities.class.getDeclaredField(fieldName);
            field.setAccessible(true);
            assertNull("Early-boot null service must not poison " + fieldName, field.get(null));
        }
    }
}

package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.content.SharedPreferences;
import android.view.Surface;
import android.view.View;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Collections;
import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.stream.Stream;
import org.junit.After;
import org.junit.Test;

/**
 * Comprehensive unit tests for tablet compatibility (Xiaomi Pad 8 Pro "piano" preset and custom
 * hardware profiles) and zero-regression verification on phone profiles.
 */
public final class TabletCompatibilityTest {

    private static final String[] TELEPHONY_KEYS = {
            Features.IMS_ICONS,
            Features.SIM_MENUS,
            Features.BACKUP_CALLING,
            Features.NET_QUOTA_KEEP,
            Features.NET_HOTSPOT_KEEP,
            Features.DAILY_DATA_LIMIT,
            Features.SIM_SUCCESS_DIALOG_OFF,
            Features.KASHI_CALL_ALL,
            Features.CALL_TOOLBOX,
            Features.CALL_NOISE_REDUCTION,
            Features.PRIVACY_OPERATOR,
            Features.PRIVACY_TELECOM,
    };

    private static final String[] MMS_KEYS = {
            Features.MMS_ADS,
            Features.MMS_FRAUD,
            Features.MMS_OVERSEAS,
            Features.MMS_OLD_DEVICE,
            Features.MMS_COPY_CODE,
    };

    private static final String[] HARDWARE_AOD_KEYS = {
            Features.AOD_ALL,
            Features.AOD_FULLSCREEN,
            Features.AOD_FLAGSHIP,
            Features.AOD_GRAYSCALE,
            Features.AOD_TIMEOUT,
            Features.AOD_BATTERY_CUTOFF,
            Features.AOD_DARK_OFF,
            Features.AOD_SMART_SENSOR,
            Features.AOD_STANDARD_SENSORS,
            Features.AOD_BURNIN,
            Features.AOD_SCREEN_STATE,
            Features.AOD_NOW_PLAYING,
            Features.AOD_CHARGING,
            Features.AOD_GLOW,
            Features.AOD_KITS_ON_AOD,
            Features.AOD_PERF_LEVEL,
    };

    private static final String[] LCD_EDITOR_AND_KITS_KEYS = {
            Features.AOD_EDITOR_UNLOCK,
            Features.AOD_LUNAR,
            Features.AOD_KITS,
            Features.AOD_KIT_LIST,
            Features.AOD_KITS_HIDE_NOTIF,
            Features.AOD_KITS_Y,
            Features.AOD_KITS_GRID,
            Features.AOD_KITS_CELLS,
            Features.AOD_KITS_STYLES,
            Features.AOD_KITS_SQUARE,
    };

    @After
    public void tearDown() {
        DeviceCapabilities.setTestOverride(null);
    }

    private static SharedPreferences allTruePrefs() {
        Map<String, Object> all = new HashMap<>();
        for (String key : Features.ALL) {
            all.put(key, Boolean.TRUE);
        }
        return new FakePrefs(all);
    }

    @Test
    public void featuresPad8ProBlocksAllUnsupportedHardwareAndLegacyDefaults() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset());
        SharedPreferences prefs = allTruePrefs();

        // Telephony / SIM / Call keys must never be supported or enabled on Wi-Fi-only Pad 8 Pro.
        for (String key : TELEPHONY_KEYS) {
            assertFalse("Pad 8 Pro must not support " + key, Features.isSupported(null, key));
            assertEquals("Expected REASON_NO_TELEPHONY for " + key,
                    DeviceCapabilities.REASON_NO_TELEPHONY, Features.unsupportedReasonCode(null, key));
            assertFalse("defaultValue must be false for " + key, Features.defaultValue(key));
            assertFalse("legacyDefault must be false for " + key, Features.legacyDefault(key));
            assertFalse("read(allTrue) must be false for " + key, Features.read(null, prefs, key));
            assertFalse("flag must be false for " + key, Features.flag(key, true));
            assertFalse("enabled must be false for " + key, Features.enabled(key));
        }

        // MMS keys blocked when com.android.mms is absent.
        for (String key : MMS_KEYS) {
            assertFalse("Pad 8 Pro must not support " + key, Features.isSupported(null, key));
            assertEquals(DeviceCapabilities.REASON_NO_MMS, Features.unsupportedReasonCode(null, key));
            assertFalse(Features.defaultValue(key));
            assertFalse(Features.legacyDefault(key));
            assertFalse(Features.read(null, prefs, key));
            assertFalse(Features.enabled(key));
        }

        // Vibrator & wireless charging blocked on Pad 8 Pro.
        assertFalse(Features.isSupported(null, Features.NOTIFY_SHORT_VIBRATION));
        assertEquals(DeviceCapabilities.REASON_NO_VIBRATOR,
                Features.unsupportedReasonCode(null, Features.NOTIFY_SHORT_VIBRATION));
        assertFalse(Features.legacyDefault(Features.NOTIFY_SHORT_VIBRATION));
        assertFalse(Features.read(null, prefs, Features.NOTIFY_SHORT_VIBRATION));

        assertFalse(Features.isSupported(null, Features.SUPER_WIRELESS));
        assertEquals(DeviceCapabilities.REASON_NO_WIRELESS_CHARGING,
                Features.unsupportedReasonCode(null, Features.SUPER_WIRELESS));
        assertFalse(Features.legacyDefault(Features.SUPER_WIRELESS));
        assertFalse(Features.read(null, prefs, Features.SUPER_WIRELESS));

        // All 16 real Doze / hardware AOD keys blocked on LCD panel.
        for (String key : HARDWARE_AOD_KEYS) {
            assertFalse("LCD tablet must not support " + key, Features.isSupported(null, key));
            assertEquals("Expected REASON_NO_AOD for " + key,
                    DeviceCapabilities.REASON_NO_AOD, Features.unsupportedReasonCode(null, key));
            assertFalse(Features.defaultValue(key));
            assertFalse(Features.legacyDefault(key));
            assertFalse(Features.read(null, prefs, key));
            assertFalse(Features.enabled(key));
        }

        // Keyguard editor & lock-screen kit keys remain supported on LCD tablets!
        for (String key : LCD_EDITOR_AND_KITS_KEYS) {
            assertTrue("LCD tablet must keep " + key + " supported", Features.isSupported(null, key));
            assertNull(Features.unsupportedReasonCode(null, key));
        }
        assertTrue(Features.read(null, prefs, Features.AOD_EDITOR_UNLOCK));
        assertTrue(Features.read(null, prefs, Features.AOD_LUNAR));
        assertTrue(Features.read(null, prefs, Features.AOD_KITS));

        // Core tablet-compatible XSecurity features remain supported.
        for (String key : new String[]{
                Features.GAME_FPS, Features.CHARGE_PROTECT, Features.BATTERY_LIVE,
                Features.ANTI_PEEP, Features.GALLERY_EDITOR_UNLOCK, Features.BACKUP_SEARCH,
                Features.POWERKEEPER_MENU, Features.FIND_DEVICE, Features.NET_ACCEL_ALL_APPS,
                Features.NET_APP_CONTROLS, Features.NET_LIVE_SPEED, Features.LOCKSCREEN_PIN_SCRAMBLE
        }) {
            assertTrue("Tablet should support " + key, Features.isSupported(null, key));
            assertNull(Features.unsupportedReasonCode(null, key));
            assertTrue(Features.read(null, prefs, key));
        }
    }

    @Test
    public void featuresPhoneProfileZeroRegression() {
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault());
        SharedPreferences prefs = allTruePrefs();

        for (String key : Features.ALL) {
            assertTrue("Phone must support " + key, Features.isSupported(null, key));
            assertNull("Phone must have null reason for " + key, Features.unsupportedReasonCode(null, key));
            assertTrue("Phone must read true for " + key, Features.read(null, prefs, key));
        }
        // Verify legacy defaults remain intact on phones (zero regression).
        assertTrue(Features.legacyDefault(Features.CALL_TOOLBOX));
        assertTrue(Features.legacyDefault(Features.DATA_USAGE));
        assertTrue(Features.legacyDefault(Features.WARNINGS));
        assertTrue(Features.legacyDefault(Features.GAME_FPS));
        assertTrue(Features.legacyDefault(Features.CHARGE_PROTECT));
        assertTrue(Features.legacyDefault(Features.TOOLBOX));
        assertTrue(Features.legacyDefault(Features.BATTERY_RANKING));
        assertTrue(Features.legacyDefault(Features.VIDEO_TOOLBOX));
        assertFalse(Features.legacyDefault(Features.NET_QUOTA_KEEP));
        assertFalse(Features.legacyDefault(Features.SUPER_WIRELESS));
        assertFalse(Features.legacyDefault(Features.NOTIFY_SHORT_VIBRATION));
    }

    @Test
    public void lcdNoMmsNoNfcPhoneKeepsAllFeaturesHooksKitsAndScopes() {
        // Budget LCD/no-NFC/no-MMS/no-vibrator/no-wireless phone (isTablet=false):
        // XApps must expose 100% of features, hooks, kits, and AOD capabilities on phones.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault().toBuilder()
                .isTablet(false)
                .hasTelephony(false)
                .hasMmsApp(false)
                .hasNfcHce(false)
                .hasNfc(false)
                .hasVibrator(false)
                .hasAodHardware(false)
                .hasWirelessCharging(false)
                .hasStepCounter(false)
                .hasCameraFlash(false)
                .build());
        SharedPreferences prefs = allTruePrefs();

        for (String key : Features.ALL) {
            assertTrue("Phone must never hide " + key, Features.isSupported(null, key));
            assertNull("Phone must return null reason for " + key, Features.unsupportedReasonCode(null, key));
            assertTrue("Phone must allow reading " + key, Features.read(null, prefs, key));
        }

        assertTrue(Features.allowTelephony(null));
        assertTrue(Features.allowMms(null));
        assertTrue(Features.allowVibrator(null));
        assertTrue(Features.allowAodHardware());
        assertTrue(Features.allowWirelessCharging());
        assertTrue(Features.allowStepCounter(null));
        assertTrue(Features.allowCameraFlash(null));

        assertTrue(AodHooks.shouldInstallDozeHooks());
        assertTrue(AodHooks.shouldInstallEditorFeature(Features.AOD_FULLSCREEN));
        assertTrue(AodHooks.shouldInstallEditorFeature(Features.AOD_ALL));

        assertTrue(LockKits.isKitSupported(null, LockKits.CALL));
        assertTrue(LockKits.isKitSupported(null, LockKits.STEPS));
        assertTrue(LockKits.isKitSupported(null, LockKits.TORCH));
        assertEquals(Arrays.asList(LockKits.ALL), LockKits.availableKits(null));

        assertTrue(FlagshipAppHooks.shouldHookMobileSignalStyle(Features.allowTelephony()));
        assertTrue(KashiFlags.isStringFlagAllowed("gm_o0_dsda",
                Features.allowTelephony(null), Features.allowVibrator(null), Features.allowWirelessCharging()));
        assertTrue(KashiFlags.isStringFlagAllowed("gm_i9_vib",
                Features.allowTelephony(null), Features.allowVibrator(null), Features.allowWirelessCharging()));
        assertTrue(KashiFlags.isStringFlagAllowed("pwr_wireless_reverse",
                Features.allowTelephony(null), Features.allowVibrator(null), Features.allowWirelessCharging()));
    }

    @Test
    public void kashiFlagsSecurityAndToolboxFilterByHardwareCapability() {
        // Tablet without telephony, vibrator, or wireless charging.
        assertFalse(KashiFlags.isExactAllowed(
                "com.miui.securitycenter.osbot.handler.FraudProtectHandler", "isSupport", false, false, false));
        assertFalse(KashiFlags.isExactAllowed(
                "com.miui.electricrisk.AiGuardUtils", "isPhoneScamSupported", false, false, false));
        assertFalse(KashiFlags.isExactAllowed(
                "com.miui.warningcenter.caraccident.CarAccidentUtils", "isSupport", false, false, false));
        assertTrue(KashiFlags.isExactAllowed(
                "com.miui.powercenter.utils.PowerUtils", "isSupport", false, false, false));

        for (String telFlag : new String[]{
                "gm_o0_dsda", "gm_o0_dualdata", "gm_o0_viceims", "gm_o0_gwsd",
                "gm_o0_cell", "gm_o0_ndds", "pwr_xhc0_hang", "call_w8g_region", "call_s8b_prop"
        }) {
            assertFalse("Wi-Fi tablet must skip " + telFlag,
                    KashiFlags.isStringFlagAllowed(telFlag, false, true, true));
            assertTrue("Phone must keep " + telFlag,
                    KashiFlags.isStringFlagAllowed(telFlag, true, true, true));
        }

        for (String vibFlag : new String[]{"gm_i9_vib", "gm_i9_eff", "gm_i9_pubg", "gm_ua_vib"}) {
            assertFalse("No-vibrator tablet must skip " + vibFlag,
                    KashiFlags.isStringFlagAllowed(vibFlag, true, false, true));
            assertTrue("Phone with vibrator must keep " + vibFlag,
                    KashiFlags.isStringFlagAllowed(vibFlag, true, true, true));
        }

        assertFalse(KashiFlags.isStringFlagAllowed("pwr_wireless_reverse", true, true, false));
        assertTrue(KashiFlags.isStringFlagAllowed("pwr_wireless_reverse", true, true, true));
        assertTrue(KashiFlags.isStringFlagAllowed("vid_lbg_disp", false, false, false));
        assertTrue(KashiFlags.isStringFlagAllowed("gm_o0_smartchg", false, false, false));

        assertFalse(KashiFlags.isStructuralAllowed("kf_o0_u0", false, false, false));
        assertFalse(KashiFlags.isStructuralAllowed("kf_elm_o", false, false, false));
        assertFalse(KashiFlags.isStructuralAllowed("CALL", false, false, false));
        assertTrue(KashiFlags.isStructuralAllowed("kf_o0_u0", true, true, true));
        assertTrue(KashiFlags.isStructuralAllowed("kf_elm_o", true, true, true));

        // SecurityHooks telephony checks.
        assertTrue(SecurityHooks.checkRequiresTelephony("dual SIM DSDA"));
        assertTrue(SecurityHooks.checkRequiresTelephony("enhanced DSDA"));
        assertTrue(SecurityHooks.checkRequiresTelephony("second SIM call reject"));
        assertTrue(SecurityHooks.checkRequiresTelephony("GWSD"));
        assertTrue(SecurityHooks.checkRequiresTelephony("hang up with screen off"));
        assertTrue(SecurityHooks.checkRequiresTelephony("call gestures"));
        assertFalse(SecurityHooks.checkRequiresTelephony("battery ranking"));
        assertFalse(SecurityHooks.checkRequiresTelephony("game modes"));

        // ToolboxHooks telephony items & optional CleanMaster tools.
        assertTrue(ToolboxHooks.requiresTelephony("sim_lock_setting_title"));
        assertTrue(ToolboxHooks.requiresTelephony("activity_title_networkassistants"));
        assertFalse(ToolboxHooks.requiresTelephony("videobox_settings_title"));
        assertFalse(ToolboxHooks.requiresTelephony("car_sickness_title"));
        assertTrue(ToolboxHooks.isOptionalCleanTool("card_main_facebookclean_title"));
        assertTrue(ToolboxHooks.isOptionalCleanTool("card_main_whatsappclean_title"));
        assertFalse(ToolboxHooks.isOptionalCleanTool("trash_clean"));
    }

    @Test
    public void flagshipAppHooksTabletFormFactorAndMobileSignalGuard() {
        String tabletLog = FlagshipAppHooks.formatReadyLog("com.miui.mediaeditor", "piano", "madrid", true, 4);
        assertTrue("Tablet log must preserve real device name: " + tabletLog,
                tabletLog.contains("device=piano (form-factor preserved)"));
        assertFalse("Tablet log must not claim device=madrid: " + tabletLog,
                tabletLog.contains("device=madrid"));

        String phoneLog = FlagshipAppHooks.formatReadyLog("com.miui.mediaeditor", "fuxi", "madrid", false, 6);
        assertTrue("Phone log must report flagship device: " + phoneLog,
                phoneLog.contains("device=madrid"));

        assertFalse("Wi-Fi tablet must skip mobile_signal_style hooks",
                FlagshipAppHooks.shouldHookMobileSignalStyle(false));
        assertTrue("Phone must keep mobile_signal_style hooks",
                FlagshipAppHooks.shouldHookMobileSignalStyle(true));
    }

    @Test
    public void aodHooksLockKitsOverlayAndKitsActivityTabletSupport() {
        // Pad 8 Pro: LCD (no AOD hardware), no telephony, HAS step counter and HAS camera flash.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset());

        assertFalse("LCD tablet must skip Doze/AOD hooks", AodHooks.shouldInstallDozeHooks());
        assertTrue(AodHooks.shouldInstallEditorFeature(Features.AOD_EDITOR_UNLOCK));
        assertTrue(AodHooks.shouldInstallEditorFeature(Features.AOD_LUNAR));
        assertTrue(AodHooks.shouldInstallEditorFeature(Features.AOD_KITS));
        assertFalse(AodHooks.shouldInstallEditorFeature(Features.AOD_FULLSCREEN));
        assertFalse(AodHooks.shouldInstallEditorFeature(Features.AOD_ALL));

        assertFalse("Wi-Fi tablet must filter CALL kit", LockKits.isKitSupported(null, LockKits.CALL));
        assertTrue("Pad 8 Pro has step counter -> STEPS must stay visible",
                LockKits.isKitSupported(null, LockKits.STEPS));
        assertTrue("Pad 8 Pro has camera flash -> TORCH must stay visible",
                LockKits.isKitSupported(null, LockKits.TORCH));

        List<String> padKits = LockKits.availableKits(null);
        assertFalse(padKits.contains(LockKits.CALL));
        assertTrue(padKits.contains(LockKits.STEPS));
        assertTrue(padKits.contains(LockKits.TORCH));
        assertEquals(
                Arrays.asList(LockKits.STEPS, LockKits.TORCH, LockKits.WEATHER),
                LockKits.filterSupported(null, Arrays.asList(
                        LockKits.CALL, LockKits.STEPS, LockKits.TORCH, LockKits.WEATHER)));

        // Custom tablet without step counter or camera flash filters STEPS and TORCH too.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad8ProPreset().toBuilder()
                .hasStepCounter(false)
                .hasCameraFlash(false)
                .build());
        assertFalse(LockKits.isKitSupported(null, LockKits.STEPS));
        assertFalse(LockKits.isKitSupported(null, LockKits.TORCH));
        assertEquals(
                Collections.singletonList(LockKits.WEATHER),
                LockKits.filterSupported(null, Arrays.asList(
                        LockKits.CALL, LockKits.STEPS, LockKits.TORCH, LockKits.WEATHER)));

        // Tablet landscape lock-screen alignment places kits under the left clock column.
        assertTrue(AodOverlay.isTabletLandscape(true, 3200, 2136));
        assertFalse(AodOverlay.isTabletLandscape(true, 2136, 3200));
        assertFalse(AodOverlay.isTabletLandscape(false, 3200, 1440));

        int leftMargin = AodOverlay.computeTabletLandscapeLeftMargin(true, true, 3200, 2136, 600, 800, 48);
        assertEquals(500, leftMargin);
        // When clockCenterX is unavailable (-1), centers cleanly inside left half (quarter = 800 -> left = 500).
        assertEquals(500, AodOverlay.computeTabletLandscapeLeftMargin(true, true, 3200, 2136, 600, -1, 48));
        // Portrait tablet, phone, and AOD return -1 to keep stock centered layout untouched.
        assertEquals(-1, AodOverlay.computeTabletLandscapeLeftMargin(true, true, 2136, 3200, 600, 800, 48));
        assertEquals(-1, AodOverlay.computeTabletLandscapeLeftMargin(true, false, 3200, 1440, 600, 800, 48));
        assertEquals(-1, AodOverlay.computeTabletLandscapeLeftMargin(false, true, 3200, 2136, 600, 800, 48));

        // KitsActivity wide-screen max width cap.
        assertEquals(720, KitsActivity.maxContentWidthDp(1067));
        assertEquals(720, KitsActivity.maxContentWidthDp(600));
        assertEquals(-1, KitsActivity.maxContentWidthDp(412));

        // Phone profile: zero regression.
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault());
        assertTrue(AodHooks.shouldInstallDozeHooks());
        assertTrue(LockKits.isKitSupported(null, LockKits.CALL));
        assertTrue(LockKits.isKitSupported(null, LockKits.STEPS));
        assertTrue(LockKits.isKitSupported(null, LockKits.TORCH));
        assertEquals(Arrays.asList(LockKits.ALL), LockKits.availableKits(null));
    }

    @Test
    public void antiPeepRotationMathCoversPhonePortraitAndTabletLandscape() {
        // Portrait phone (sensorOrientation=270, ROTATION_0) keeps exact 270 deg behaviour.
        assertEquals(270, AntiPeepHooks.computeFrontCameraRotation(270, Surface.ROTATION_0));
        assertEquals(0, AntiPeepHooks.computeFrontCameraRotation(270, Surface.ROTATION_90));
        assertEquals(90, AntiPeepHooks.computeFrontCameraRotation(270, Surface.ROTATION_180));
        assertEquals(180, AntiPeepHooks.computeFrontCameraRotation(270, Surface.ROTATION_270));

        // Landscape-natural tablet sensor (sensorOrientation=0).
        assertEquals(0, AntiPeepHooks.computeFrontCameraRotation(0, Surface.ROTATION_0));
        assertEquals(90, AntiPeepHooks.computeFrontCameraRotation(0, Surface.ROTATION_90));
        assertEquals(180, AntiPeepHooks.computeFrontCameraRotation(0, Surface.ROTATION_180));
        assertEquals(270, AntiPeepHooks.computeFrontCameraRotation(0, Surface.ROTATION_270));

        // TextureView preview transform rotation angles.
        assertEquals(0, AntiPeepHooks.previewTransformRotationDegrees(Surface.ROTATION_0));
        assertEquals(-90, AntiPeepHooks.previewTransformRotationDegrees(Surface.ROTATION_90));
        assertEquals(180, AntiPeepHooks.previewTransformRotationDegrees(Surface.ROTATION_180));
        assertEquals(90, AntiPeepHooks.previewTransformRotationDegrees(Surface.ROTATION_270));
    }

    private static View allocateStubView() throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field f = unsafeCls.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        return (View) unsafeCls.getMethod("allocateInstance", Class.class).invoke(unsafe, View.class);
    }

    @Test
    public void lockscreenPinRemapMatrixUpdatesDigitReferencesSafely() throws Exception {
        View[] digits = new View[10];
        for (int i = 0; i < 10; i++) {
            digits[i] = allocateStubView();
        }
        View okButton = allocateStubView();
        View delButton = allocateStubView();

        // Simulate a tablet 5-row PIN matrix containing non-digit buttons and nulls.
        View[][] matrix = new View[][]{
                new View[]{null, null, null},
                new View[]{digits[0], digits[1], digits[2]},
                new View[]{digits[3], digits[4], digits[5]},
                new View[]{digits[6], digits[7], digits[8]},
                new View[]{delButton, digits[9], okButton},
        };
        List<View> original = Arrays.asList(digits);
        List<View> reversed = Arrays.asList(
                digits[9], digits[8], digits[7], digits[6], digits[5],
                digits[4], digits[3], digits[2], digits[1], digits[0]);

        LockscreenPinHooks.remapMatrix(matrix, original, reversed);

        assertSame(digits[9], matrix[1][0]);
        assertSame(digits[0], matrix[4][1]);
        assertSame(delButton, matrix[4][0]);
        assertSame(okButton, matrix[4][2]);
        assertNull(matrix[0][0]);

        // Null matrix must be a safe no-op.
        LockscreenPinHooks.remapMatrix(null, original, reversed);
    }

    @Test
    public void allXSecuritySourcesContainZeroForbiddenEmojisOrDingbats() throws Exception {
        Path mainRoot = Paths.get("src/main");
        if (!Files.isDirectory(mainRoot)) {
            mainRoot = Paths.get("xsecurity/src/main");
        }
        assertTrue("Missing xsecurity/src/main", Files.isDirectory(mainRoot));
        StringBuilder violations = new StringBuilder();
        try (Stream<Path> walk = Files.walk(mainRoot)) {
            List<Path> sources = walk
                    .filter(Files::isRegularFile)
                    .filter(p -> {
                        String n = p.getFileName().toString();
                        return n.endsWith(".java") || n.endsWith(".kt") || n.endsWith(".xml");
                    })
                    .toList();
            assertFalse("Expected source files under " + mainRoot, sources.isEmpty());
            for (Path p : sources) {
                String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
                for (int i = 0; i < src.length(); ) {
                    int cp = src.codePointAt(i);
                    if (isForbiddenEmojiOrDingbat(cp)) {
                        violations.append(p.getFileName())
                                .append(" U+")
                                .append(Integer.toHexString(cp))
                                .append("; ");
                    }
                    i += Character.charCount(cp);
                }
            }
        }
        assertEquals("Forbidden emoji/dingbat characters found", "", violations.toString());
    }

    private static boolean isForbiddenEmojiOrDingbat(int cp) {
        return (cp >= 0x1F000 && cp <= 0x1FAFF)
                || (cp >= 0x2600 && cp <= 0x27BF)
                || (cp >= 0x2300 && cp <= 0x23FF)
                || cp == 0xFE0F;
    }

    /** Minimal in-memory SharedPreferences stub for pure JVM unit testing. */
    private static final class FakePrefs implements SharedPreferences {
        private final Map<String, Object> data;

        FakePrefs(Map<String, Object> data) {
            this.data = data;
        }

        @Override public Map<String, ?> getAll() { return data; }
        @Override public String getString(String key, String defValue) {
            Object v = data.get(key);
            return v instanceof String ? (String) v : defValue;
        }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> defValues) {
            Object v = data.get(key);
            return v instanceof Set<?> ? (Set<String>) v : defValues;
        }
        @Override public int getInt(String key, int defValue) {
            Object v = data.get(key);
            return v instanceof Integer ? (Integer) v : defValue;
        }
        @Override public long getLong(String key, long defValue) {
            Object v = data.get(key);
            return v instanceof Long ? (Long) v : defValue;
        }
        @Override public float getFloat(String key, float defValue) {
            Object v = data.get(key);
            return v instanceof Float ? (Float) v : defValue;
        }
        @Override public boolean getBoolean(String key, boolean defValue) {
            Object v = data.get(key);
            return v instanceof Boolean ? (Boolean) v : defValue;
        }
        @Override public boolean contains(String key) { return data.containsKey(key); }
        @Override public Editor edit() { throw new UnsupportedOperationException(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { }
    }
}

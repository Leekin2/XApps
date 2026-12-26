package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.Locale;
import org.junit.Test;

public final class BatteryMediaAuditTest {

    // --- BatteryLive ---

    @Test
    public void batteryLiveNormalizesMicroAmpsWithoutLowCurrentGlitch() {
        // Low trickle current (15,000 uA = 15 mA) must NOT be treated as 15,000 mA.
        assertEquals(15.0, BatteryLive.normalizeMicroAmpsToMilliAmps(15_000L), 0.001);
        assertEquals(-12.5, BatteryLive.normalizeMicroAmpsToMilliAmps(-12_500L), 0.001);
        assertEquals(10_000.0, BatteryLive.normalizeMicroAmpsToMilliAmps(10_000_000L), 0.001);
        assertEquals(0.0, BatteryLive.normalizeMicroAmpsToMilliAmps(0L), 0.001);
        assertTrue(Double.isNaN(BatteryLive.normalizeMicroAmpsToMilliAmps(Long.MIN_VALUE)));
        assertTrue(Double.isNaN(BatteryLive.normalizeMicroAmpsToMilliAmps(Integer.MIN_VALUE)));
    }

    @Test
    public void batteryLiveNormalizesVoltageAndCapacityAndRemainingTime() {
        assertEquals(-1.0, BatteryLive.normalizeMilliVolts(0), 0.001);
        assertEquals(-1.0, BatteryLive.normalizeMilliVolts(-500), 0.001);
        assertEquals(4280.0, BatteryLive.normalizeMilliVolts(4280), 0.001);
        assertEquals(4280.0, BatteryLive.normalizeMilliVolts(4_280_000), 0.001);

        assertEquals(-1L, BatteryLive.normalizeMah(0L));
        assertEquals(-1L, BatteryLive.normalizeMah(-100L));
        assertEquals(5500L, BatteryLive.normalizeMah(5500L));
        assertEquals(5500L, BatteryLive.normalizeMah(5_500_000L));

        assertEquals("-", BatteryLive.formatRemainingMs(0L));
        assertEquals("-", BatteryLive.formatRemainingMs(-1000L));
        assertEquals("1'", BatteryLive.formatRemainingMs(1_000L));
        assertEquals("1'", BatteryLive.formatRemainingMs(60_000L));
        assertEquals("1:05", BatteryLive.formatRemainingMs(65 * 60_000L));

        java.util.List<long[]> parsed = BatteryLive.parseHistoryEntries(
                "20000|5100|5500|42\n"
                + "20001|0|5500|43\n"
                + "-5|5100|5500|44\n"
                + "bad|line\n"
                + "20002|5080|5500|45\n");
        assertEquals(2, parsed.size());
        assertArrayEquals(new long[]{20000L, 5100L, 5500L, 42L}, parsed.get(0));
        assertArrayEquals(new long[]{20002L, 5080L, 5500L, 45L}, parsed.get(1));
        assertTrue(BatteryLive.parseHistoryEntries(null).isEmpty());
    }

    // --- PowerKeeperHooks ---

    @Test
    public void powerKeeperResolveGameFpsRespectsResetsAndCookies() {
        int gameCookie = 100;
        // Game capped to 60 on 120 Hz -> raised to 120.
        assertEquals(120, PowerKeeperHooks.resolveGameFps(60, gameCookie, gameCookie, 120));
        // Game already at or above chosen -> untouched.
        assertEquals(144, PowerKeeperHooks.resolveGameFps(144, gameCookie, gameCookie, 120));
        // Reset request (fps <= 0) must stay untouched.
        assertEquals(0, PowerKeeperHooks.resolveGameFps(0, gameCookie, gameCookie, 120));
        assertEquals(-1, PowerKeeperHooks.resolveGameFps(-1, gameCookie, gameCookie, 120));
        // Unknown/dynamic chosenFps (<= 0) must stay untouched.
        assertEquals(60, PowerKeeperHooks.resolveGameFps(60, gameCookie, gameCookie, 0));
        // Non-game cookie must stay untouched.
        assertEquals(60, PowerKeeperHooks.resolveGameFps(60, 42, gameCookie, 120));
    }

    // --- JoyoseHooks ---

    @Test
    public void joyoseSafeSrBoundsAndPlatformsAndPkgValidation() {
        assertArrayEquals(new int[]{1920, 864}, JoyoseHooks.computeSafeSrBoundsForSize(3200, 1440));
        assertArrayEquals(new int[]{1920, 864}, JoyoseHooks.computeSafeSrBoundsForSize(1440, 3200));
        assertArrayEquals(new int[]{1808, 800}, JoyoseHooks.computeSafeSrBoundsForSize(2712, 1220));
        assertArrayEquals(new int[]{1600, 720}, JoyoseHooks.computeSafeSrBoundsForSize(2400, 1080));
        assertArrayEquals(new int[]{1600, 720}, JoyoseHooks.computeSafeSrBoundsForSize(0, 0));

        assertTrue(JoyoseHooks.usesNewerGfrcProps("canoe", ""));
        assertTrue(JoyoseHooks.usesNewerGfrcProps("art", ""));
        assertTrue(JoyoseHooks.usesNewerGfrcProps("kera", ""));
        assertTrue(JoyoseHooks.usesNewerGfrcProps("sun", "true"));
        assertFalse(JoyoseHooks.usesNewerGfrcProps("sun", ""));
        assertFalse(JoyoseHooks.usesNewerGfrcProps("pineapple", "false"));

        assertTrue(JoyoseHooks.isValidPkgName("com.miHoYo.GenshinImpact"));
        assertTrue(JoyoseHooks.isValidGamePkg("com.miHoYo.GenshinImpact"));
        assertFalse(JoyoseHooks.isValidGamePkg("com.miui.securitycenter"));
        assertFalse(JoyoseHooks.isValidGamePkg("android"));
        assertFalse(JoyoseHooks.isValidPkgName("bad pkg; rm -rf /"));
        assertFalse(JoyoseHooks.isValidPkgName(null));

        assertEquals(0, JoyoseHooks.normalizeGppStatus(0));
        assertEquals(1, JoyoseHooks.normalizeGppStatus(1));
        assertEquals(2, JoyoseHooks.normalizeGppStatus(2));
        assertEquals(4, JoyoseHooks.normalizeGppStatus(3));
        assertEquals(4, JoyoseHooks.normalizeGppStatus(4));
        assertEquals(0, JoyoseHooks.normalizeGppStatus(-1));
        assertEquals(0, JoyoseHooks.normalizeGppStatus(99));
    }

    // --- FlagshipAppHooks ---

    @Test
    public void flagshipAppHooksIdentityAndFeatureFlags() {
        assertTrue(FlagshipAppHooks.handles("com.miui.gallery", "com.miui.gallery"));
        assertTrue(FlagshipAppHooks.handles("com.miui.gallery", "com.miui.gallery:editor"));
        assertFalse(FlagshipAppHooks.handles("com.miui.gallery", "com.miui.gallery:sandboxed_process0"));
        assertFalse(FlagshipAppHooks.handles("com.miui.gallery", "com.miui.gallery:push"));
        assertFalse(FlagshipAppHooks.handles("com.android.camera", "com.android.camera"));

        assertEquals("madrid", FlagshipAppHooks.targetDeviceForSdk(37));
        assertEquals("madrid", FlagshipAppHooks.targetDeviceForSdk(36));
        assertEquals("xuanyuan", FlagshipAppHooks.targetDeviceForSdk(35));
        assertEquals("aurora", FlagshipAppHooks.targetDeviceForSdk(34));

        assertEquals("madrid_global", FlagshipAppHooks.preserveModDeviceSuffix("fuxi_global", "madrid"));
        assertEquals("madrid", FlagshipAppHooks.preserveModDeviceSuffix("fuxi", "madrid"));
        assertEquals("madrid", FlagshipAppHooks.preserveModDeviceSuffix(null, "madrid"));

        // Gallery/MediaEditor keep real marketname for watermarks.
        assertNull(FlagshipAppHooks.propOverride("ro.product.marketname", "madrid", "Xiaomi 18 Pro Max", true));
        assertEquals("Xiaomi 18 Pro Max",
                FlagshipAppHooks.propOverride("ro.product.marketname", "madrid", "Xiaomi 18 Pro Max", false));
        assertEquals("madrid", FlagshipAppHooks.propOverride("ro.product.device", "madrid", "Xiaomi 18 Pro Max", true));
        assertEquals("3", FlagshipAppHooks.propOverride("ro.product.camera.livephoto.support", "madrid", "Xiaomi 18 Pro Max", true));

        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_ai_erase"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("support_live_photo"));
        assertTrue(FlagshipAppHooks.isSafeSupportFlag("is_leica_supported"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("not_leica_device"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("disable_ai_editor"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("support_ai_fold"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag("is_low_ram"));
        assertFalse(FlagshipAppHooks.isSafeSupportFlag(null));
    }

    // --- VideoTools & ToolboxHooks ---

    @Test
    public void videoToolsStringsContainZeroEmojisOrDingbats() {
        for (String lang : new String[]{"en", "tr", "ru", "es", "zh"}) {
            String[] words = VideoTools.wordsForLang(lang);
            assertEquals("Expected 11 strings for " + lang, 11, words.length);
            for (String s : words) {
                assertFalse("Empty label in " + lang, s.isEmpty());
                for (int i = 0; i < s.length(); i++) {
                    int cp = s.codePointAt(i);
                    assertFalse("Unexpected emoji/symbol U+" + Integer.toHexString(cp) + " in " + s,
                            (cp >= 0x1F000 && cp <= 0x1FAFF)
                                    || (cp >= 0x2600 && cp <= 0x27BF)
                                    || (cp >= 0x25A0 && cp <= 0x25FF)
                                    || cp == 0xFE0F || cp == 0x200D);
                }
            }
        }
    }

    @Test
    public void videoToolsRemainingPlaybackHandlesUnsetTimestampsAndSpeeds() {
        // Normal playback: 100s video at 20s, updated 10s ago at 1.0x -> pos=30s, rem=70s-1.5s=68.5s.
        assertEquals(68_500L, VideoTools.computeRemainingVideoMs(100_000L, 20_000L, 50_000L, 1.0f, 60_000L));
        // Unset lastPositionUpdateTime (0) must NOT subtract device uptime (e.g. 5 hours).
        assertEquals(78_500L, VideoTools.computeRemainingVideoMs(100_000L, 20_000L, 0L, 1.0f, 18_000_000L));
        // Invalid speed (NaN / negative) must not corrupt position.
        assertEquals(78_500L, VideoTools.computeRemainingVideoMs(100_000L, 20_000L, 50_000L, Float.NaN, 60_000L));
        assertEquals(78_500L, VideoTools.computeRemainingVideoMs(100_000L, 20_000L, 50_000L, -1.0f, 60_000L));
        // Past end or unknown duration returns -1.
        assertEquals(-1L, VideoTools.computeRemainingVideoMs(0L, 0L, 0L, 1.0f, 1000L));
        assertEquals(-1L, VideoTools.computeRemainingVideoMs(30_000L, 35_000L, 50_000L, 1.0f, 50_000L));
    }

    @Test
    public void videoSleepTimerIsShownAgainOnlyWhileItStillRuns() {
        // The toolbox process restarted while the timer runs.
        assertTrue(VideoTools.isPending(900_000L, 7, 300_000L, 7));
        // Its time has passed, or it was switched off (saved as 0).
        assertFalse(VideoTools.isPending(900_000L, 7, 900_000L, 7));
        assertFalse(VideoTools.isPending(0L, 7, 300_000L, 7));
        // The phone restarted since: uptime began again, so the saved time is meaningless.
        assertFalse(VideoTools.isPending(900_000L, 7, 60_000L, 8));
        // Nothing was ever saved.
        assertFalse(VideoTools.isPending(0L, -1, 60_000L, 8));
    }

    @Test
    public void toolboxCategoryMappingAndFallbackTitles() {
        assertEquals(0, ToolboxHooks.cachedCategoryLabel("Tools"));
        assertEquals(0, ToolboxHooks.cachedCategoryLabel("Araçlar"));
        assertEquals(0, ToolboxHooks.cachedCategoryLabel("工具"));
        assertEquals(1, ToolboxHooks.cachedCategoryLabel("Cleaner"));
        assertEquals(2, ToolboxHooks.cachedCategoryLabel("Basic features"));
        assertEquals(3, ToolboxHooks.cachedCategoryLabel("Pil"));
        assertEquals(-1, ToolboxHooks.cachedCategoryLabel("Family Guard"));
        assertEquals(-1, ToolboxHooks.cachedCategoryLabel(null));

        assertFalse(ToolboxHooks.fallbackTitle("videobox_settings_title").isEmpty());
        assertFalse(ToolboxHooks.fallbackTitle("car_sickness_title").isEmpty());
    }

    // --- PhoneHooks & ImsIconHooks ---

    @Test
    public void imsIconDrawableMappingCoversAllHyperOsCarrierTypes() {
        assertEquals("stat_sys_signal_volte", ImsIconHooks.volteName(0));
        assertEquals("stat_sys_signal_volte_4g", ImsIconHooks.volteName(1));
        assertEquals("stat_sys_signal_volte_no_frame", ImsIconHooks.volteName(2));
        assertEquals("stat_sys_signal_volte_hd_voice", ImsIconHooks.volteName(3));
        assertEquals("stat_sys_signal_volte", ImsIconHooks.volteName(4));
        assertEquals("stat_sys_signal_volte_vo4g", ImsIconHooks.volteName(5));
        assertEquals("stat_sys_signal_volte", ImsIconHooks.volteName(6));
        assertEquals("stat_sys_signal_volte", ImsIconHooks.volteName(7));

        assertEquals("stat_sys_signal_vonr", ImsIconHooks.vonrName(0));
        assertEquals("stat_sys_signal_vonr_no_frame", ImsIconHooks.vonrName(1));
        assertEquals("stat_sys_signal_vonr_no_frame", ImsIconHooks.vonrName(2));
        assertEquals("stat_sys_signal_vonr", ImsIconHooks.vonrName(3));
        assertEquals("stat_sys_signal_vonr", ImsIconHooks.vonrName(4));
        assertEquals("stat_sys_signal_vonr", ImsIconHooks.vonrName(5));
        assertEquals("stat_sys_signal_vonr", ImsIconHooks.vonrName(6));
        assertEquals("stat_sys_signal_vonr", ImsIconHooks.vonrName(7));

        for (int kind = -1; kind <= 10; kind++) {
            assertFalse("volteName must never emit hd_big for kind=" + kind,
                    ImsIconHooks.volteName(kind).contains("hd_big"));
            assertFalse("vonrName must never emit hd_plus for kind=" + kind,
                    ImsIconHooks.vonrName(kind).contains("hd_plus"));
            assertFalse("vonrName must never emit vo5g for kind=" + kind,
                    ImsIconHooks.vonrName(kind).contains("vo5g"));
        }

        assertEquals("cross_sim_call_3", PhoneHooks.crossSimSettingKey(3));
        assertFalse(PhoneHooks.hasAllBackupCallingKeys(null));

        // Dual-SIM slot bounds for Vice 5G SA and VoNR toggles.
        assertFalse(PhoneHooks.shouldUnlockViceSa(-1, 0, true, true));
        assertFalse(PhoneHooks.shouldUnlockViceSa(0, 0, true, true));
        assertTrue(PhoneHooks.shouldUnlockViceSa(1, 0, true, true));
        assertFalse(PhoneHooks.shouldUnlockViceSa(1, 0, false, true));
        assertFalse(PhoneHooks.shouldUnlockViceSa(1, 0, true, false));

        assertFalse(PhoneHooks.shouldUnlockVonr(-1, -1, true, true, false));
        assertFalse(PhoneHooks.shouldUnlockVonr(-1, 0, true, true, true));
        assertTrue(PhoneHooks.shouldUnlockVonr(0, 0, true, true, false));
        assertFalse(PhoneHooks.shouldUnlockVonr(1, 0, true, true, false));
        assertTrue(PhoneHooks.shouldUnlockVonr(1, 0, true, true, true));
        assertFalse(PhoneHooks.shouldUnlockVonr(0, 0, true, false, true));

        int[] order = ImsIconHooks.binderProbeOrder(10, 40);
        assertEquals(40, order.length);
        assertEquals(10, order[0]);
        assertEquals(1, order[1]);
        assertEquals(40, order[39]);
    }

    // --- DailyDataLimit, NetSpeedHooks, NetworkControlHooks, ActionIcons ---

    @Test
    public void dailyDataLimitClampingAndBucketing() {
        assertEquals(0, DailyDataLimit.clampLimitMb("", 500));
        assertEquals(0, DailyDataLimit.clampLimitMb("0", 500));
        assertEquals(0, DailyDataLimit.clampLimitMb("-50", 500));
        assertEquals(250, DailyDataLimit.clampLimitMb("250", 0));
        assertEquals(1_000_000, DailyDataLimit.clampLimitMb("999999999", 0));
        assertEquals(500, DailyDataLimit.clampLimitMb("not-a-number", 500));

        assertEquals(0, DailyDataLimit.clampMode(-5));
        assertEquals(1, DailyDataLimit.clampMode(1));
        assertEquals(2, DailyDataLimit.clampMode(99));

        assertEquals("Engelle", DailyDataLimit.modeLabel(0, true));
        assertEquals("Notify", DailyDataLimit.modeLabel(1, false));
        assertEquals("Block + notify", DailyDataLimit.modeLabel(2, false));

        long step = 2 * 3600_000L;
        long start = 1_700_000_000_000L;
        assertEquals(0, DailyDataLimit.bucketIndex(start - step, start, start, step, 12));
        assertEquals(0, DailyDataLimit.bucketIndex(start, start + step, start, step, 12));
        assertEquals(5, DailyDataLimit.bucketIndex(start + 5 * step, start + 6 * step, start, step, 12));
        assertEquals(11, DailyDataLimit.bucketIndex(start + 20 * step, start + 21 * step, start, step, 12));
        // Huge timestamp gap must clamp cleanly without 32-bit int overflow.
        assertEquals(11, DailyDataLimit.bucketIndex(start + 5_000_000_000L, start + 5_000_000_002L, start, 1L, 12));
        assertEquals(0, DailyDataLimit.bucketIndex(start - 5_000_000_000L, start - 4_999_999_998L, start, 1L, 12));
    }

    @Test
    public void netSpeedRateAndFormattingAndUidEligibility() {
        assertEquals(0L, NetSpeedHooks.computeRate(-1L, 100L, 1000L));
        assertEquals(0L, NetSpeedHooks.computeRate(50L, 100L, 1000L));
        assertEquals(1024L, NetSpeedHooks.computeRate(2048L, 1024L, 1000L));
        assertEquals(2048L, NetSpeedHooks.computeRate(2048L, 1024L, 500L));
        // Huge counter jump must not overflow signed long multiplication.
        assertTrue(NetSpeedHooks.computeRate(Long.MAX_VALUE / 2L, 0L, 1000L) > 0L);

        Locale prev = Locale.getDefault();
        try {
            Locale.setDefault(Locale.US);
            assertEquals("0 B/s", NetSpeedHooks.formatRate(-10L));
            assertEquals("512 B/s", NetSpeedHooks.formatRate(512L));
            assertEquals("2.5 KB/s", NetSpeedHooks.formatRate(2560L));
            assertEquals("1.50 MB/s", NetSpeedHooks.formatRate(1572864L));
            assertEquals("2.00 GB/s", NetSpeedHooks.formatRate(2L * 1024L * 1024L * 1024L));
        } finally {
            Locale.setDefault(prev);
        }

        assertFalse(NetworkControlHooks.isEligibleUid(1000));
        assertFalse(NetworkControlHooks.isEligibleUid(9999));
        assertTrue(NetworkControlHooks.isEligibleUid(10000));
        assertTrue(NetworkControlHooks.isEligibleUid(10256));
        assertFalse(NetworkControlHooks.isEligibleUid(100000));
        assertFalse(NetworkControlHooks.isEligibleUid(1010256));
    }

    @Test
    public void actionIconsResolvesKnownAndRejectsUnknown() {
        int openId = ActionIcons.drawableIdForAction("open");
        int pathId = ActionIcons.drawableIdForAction("path");
        int defaultId = ActionIcons.drawableIdForAction("default");
        assertNotEquals(openId, pathId);
        assertNotEquals(pathId, defaultId);
        boolean threw = false;
        try {
            ActionIcons.drawableIdForAction("unknown");
        } catch (IllegalArgumentException expected) {
            threw = true;
        }
        assertTrue(threw);
    }

    @Test
    public void volumeSafetyDeoptimizesAllSoundDoseCallers() {
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("checkSafeMediaVolume"));
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("checkSafeMediaVolume_l"));
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("enforceSafeMediaVolume"));
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("onCheckMusicActive"));
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("getSafeMediaVolumeIndex"));
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("configureSafeMedia"));
        assertTrue(VolumeSafetyHooks.shouldDeoptimizeCaller("initSafeMediaVolumeIndex"));
        assertFalse(VolumeSafetyHooks.shouldDeoptimizeCaller("dump"));
        assertFalse(VolumeSafetyHooks.shouldDeoptimizeCaller(null));
    }

    // --- KashiFlags, SecurityHooks & KashiSecurityHooks battery audit fixes ---

    private static final class DummyBatteryHealthUtils {
        public static boolean publicFourLevelHelper() { return false; }
        @SuppressWarnings("unused")
        private static boolean privateV2SohBlacklist() { return false; }
    }

    private static final class DummyRankingHolder {
        private static final boolean SDK_GE_33_FLAG = Boolean.parseBoolean("true");
        private static boolean readFlag() { return SDK_GE_33_FLAG; }
    }

    @Test
    public void kashiFlagsObsidianFilterRejectsPrivateV2SohBlacklist() throws Exception {
        java.lang.reflect.Method pub = DummyBatteryHealthUtils.class.getDeclaredMethod("publicFourLevelHelper");
        java.lang.reflect.Method priv = DummyBatteryHealthUtils.class.getDeclaredMethod("privateV2SohBlacklist");

        assertTrue("pwr_xhc_obs must accept public y() helper",
                KashiFlags.acceptStringFlagMethod("pwr_xhc_obs", pub));
        assertFalse("pwr_xhc_obs must reject private C() V2-SOH blacklist",
                KashiFlags.acceptStringFlagMethod("pwr_xhc_obs", priv));
        assertFalse(KashiFlags.acceptStringFlagMethod("pwr_xhc_obs", null));
        // Unrelated flags remain unaffected by the pwr_xhc_obs public-only guard.
        assertTrue(KashiFlags.acceptStringFlagMethod("pwr_xhc_roth", priv));
        assertTrue(KashiFlags.acceptStringFlagMethod("pwr_xhc_roth", pub));
    }

    @Test
    public void batteryHealthPercentFallbackChainCoversOs4AndSysfsValidation() {
        assertTrue(SecurityHooks.isValidHealthPercent(1));
        assertTrue(SecurityHooks.isValidHealthPercent(94));
        assertTrue(SecurityHooks.isValidHealthPercent(100));
        assertFalse(SecurityHooks.isValidHealthPercent(0));
        assertFalse(SecurityHooks.isValidHealthPercent(-1));
        assertFalse(SecurityHooks.isValidHealthPercent(101));

        assertEquals(96, SecurityHooks.parseHealthPercent("96"));
        assertEquals(92, SecurityHooks.parseHealthPercent(" 92% "));
        assertEquals(-1, SecurityHooks.parseHealthPercent("error"));
        assertEquals(-1, SecurityHooks.parseHealthPercent("0"));
        assertEquals(-1, SecurityHooks.parseHealthPercent("150"));
        assertEquals(-1, SecurityHooks.parseHealthPercent(null));

        // Priority: provider -> pc_sec_user0_ui_soh -> IMiCharge SOH -> sysfs ratio.
        assertEquals(97, SecurityHooks.resolveBatteryHealthPercent(97, 95, "93", 4800L, 5000L));
        assertEquals(95, SecurityHooks.resolveBatteryHealthPercent(-1, 95, "93", 4800L, 5000L));
        assertEquals(93, SecurityHooks.resolveBatteryHealthPercent(-1, -1, "93", 4800L, 5000L));
        assertEquals(96, SecurityHooks.resolveBatteryHealthPercent(-1, 0, "error", 4800L, 5000L));

        // Sysfs ratio validation & clamping (caps at 100%, rejects implausible/tiny values).
        assertEquals(100, SecurityHooks.computeSysfsHealthPercent(5150L, 5000L));
        assertEquals(-1, SecurityHooks.computeSysfsHealthPercent(0L, 5000L));
        assertEquals(-1, SecurityHooks.computeSysfsHealthPercent(4500L, 200L));
        assertEquals(-1, SecurityHooks.computeSysfsHealthPercent(15000L, 5000L));
        assertEquals(-1, SecurityHooks.resolveBatteryHealthPercent(-1, -1, null, -1L, -1L));
    }

    @Test
    public void chargeLimitRewritesCommonAndProtectChargeModesOnlyWhenMatching80() {
        assertEquals(85, KashiSecurityHooks.rewriteChargeLimit(80, 85));
        assertEquals(90, KashiSecurityHooks.rewriteChargeLimit(80, 90));
        assertEquals(60, KashiSecurityHooks.rewriteChargeLimit(80, 40));
        assertEquals(100, KashiSecurityHooks.rewriteChargeLimit(80, 120));
        assertEquals(80, KashiSecurityHooks.rewriteChargeLimit(80, 80));
        assertEquals(60, KashiSecurityHooks.rewriteChargeLimit(60, 90));

        assertTrue(KashiSecurityHooks.isCustomLimitProtectType("always"));
        assertTrue(KashiSecurityHooks.isCustomLimitProtectType("high_temp"));
        assertTrue(KashiSecurityHooks.isCustomLimitProtectType("handle"));
        assertFalse(KashiSecurityHooks.isCustomLimitProtectType("navigation"));
        assertFalse(KashiSecurityHooks.isCustomLimitProtectType(null));

        assertEquals(85, KashiSecurityHooks.rewriteProtectChargeLimit("always", 80, 85));
        assertEquals(85, KashiSecurityHooks.rewriteProtectChargeLimit("high_temp", 80, 85));
        assertEquals(85, KashiSecurityHooks.rewriteProtectChargeLimit("handle", 80, 85));
        // Navigation protect keeps its own threshold untouched.
        assertEquals(80, KashiSecurityHooks.rewriteProtectChargeLimit("navigation", 80, 85));
        assertEquals(70, KashiSecurityHooks.rewriteProtectChargeLimit("always", 70, 85));
    }

    @Test
    public void securityHooksClearsStaticFinalBooleanViaUnsafeHelper() throws Exception {
        java.lang.reflect.Field flag = DummyRankingHolder.class.getDeclaredField("SDK_GE_33_FLAG");
        assertTrue("Initial static final boolean should be true", DummyRankingHolder.readFlag());
        assertTrue("setStaticFinalBoolean should clear static final boolean",
                SecurityHooks.setStaticFinalBoolean(flag, false));
        assertFalse("Static final boolean should now read false", DummyRankingHolder.readFlag());
        assertTrue("setStaticFinalBoolean should restore static final boolean",
                SecurityHooks.setStaticFinalBoolean(flag, true));
        assertTrue(DummyRankingHolder.readFlag());
        assertFalse(SecurityHooks.setStaticFinalBoolean(null, false));
    }

    // --- HOS 4.1 version-resilient structural resolvers (SecurityHooks, JoyoseHooks, DexTargets) ---

    public static final class FakeDockAllAdapter {
        public FakeDockAllAdapter(java.util.List<?> items) { }
        public int getItemCount() { return 0; }
        public void setCanAdd(boolean canAdd) { }
    }

    public static final class FakeDockChosenAdapter {
        public FakeDockChosenAdapter(java.util.List<?> items) { }
        public int getItemCount() { return 0; }
        public java.util.List<?> items() { return java.util.List.of(); }
    }

    @SuppressWarnings("unused")
    private static final class FakeDockEditActivity {
        private FakeDockChosenAdapter chosen;
        private FakeDockAllAdapter all;
        private java.util.List<?> raw;
        void addApp(FakeDockAllAdapter adapter, int pos, Object item) { }
    }

    private interface FakeEnhanceBackend {
        void notifyPackageChange(String fore, String prev);
    }

    private static final class FakeBackendImplA implements FakeEnhanceBackend {
        @Override public void notifyPackageChange(String fore, String prev) { }
    }

    private static final class FakeBackendImplB implements FakeEnhanceBackend {
        @Override public void notifyPackageChange(String fore, String prev) { }
    }

    private static final class FakeTopDispatcher {
        public void Y(String fore, String prev) { }
    }

    @SuppressWarnings("unused")
    private static final class FakeMiDFUtils {
        public static void h(android.content.Context ctx, String pkg, float fps, int reason) { }
        public static void i(android.content.Context ctx, String pkg, int fps, int reason) { }
        public void instanceWrite(android.content.Context ctx, String pkg, int fps, int reason) { }
    }

    @Test
    public void securityHooksResolvesDockAdaptersAndUniqueStripOwnerStructurally() throws Exception {
        Class<?>[] adapters = SecurityHooks.resolveDockEditAdapters(FakeDockEditActivity.class);
        assertEquals(FakeDockAllAdapter.class, adapters[0]);
        assertEquals(FakeDockChosenAdapter.class, adapters[1]);

        java.lang.reflect.Method m1 = FakeDockAllAdapter.class.getDeclaredMethod("getItemCount");
        java.lang.reflect.Method m2 = FakeDockAllAdapter.class.getDeclaredMethod("setCanAdd", boolean.class);
        java.lang.reflect.Method m3 = FakeDockChosenAdapter.class.getDeclaredMethod("getItemCount");
        assertEquals(FakeDockAllAdapter.class,
                SecurityHooks.selectUniqueDeclaringClass(java.util.List.of(m1, m2)));
        assertNull(SecurityHooks.selectUniqueDeclaringClass(java.util.List.of(m1, m3)));
        assertNull(SecurityHooks.selectUniqueDeclaringClass(java.util.List.of()));
        assertNull(SecurityHooks.selectUniqueDeclaringClass(null));
    }

    @Test
    public void joyoseHooksResolvesDispatcherAndDfWriterWithoutHardcodedR8Names() throws Exception {
        java.lang.reflect.Method backendA = FakeBackendImplA.class.getDeclaredMethod("notifyPackageChange", String.class, String.class);
        java.lang.reflect.Method backendB = FakeBackendImplB.class.getDeclaredMethod("notifyPackageChange", String.class, String.class);
        java.lang.reflect.Method dispatcher = FakeTopDispatcher.class.getDeclaredMethod("Y", String.class, String.class);

        assertEquals(dispatcher,
                JoyoseHooks.selectPackageChangeDispatcher(java.util.List.of(backendA, dispatcher, backendB)));
        assertNull(JoyoseHooks.selectPackageChangeDispatcher(java.util.List.of(backendA, backendB)));
        assertNull(JoyoseHooks.selectPackageChangeDispatcher(java.util.List.of()));
        assertNull(JoyoseHooks.selectPackageChangeDispatcher(null));

        java.lang.reflect.Method dfWrite = JoyoseHooks.findStaticDfWriteMethod(FakeMiDFUtils.class);
        assertEquals("i", dfWrite.getName());
        assertNull(JoyoseHooks.findStaticDfWriteMethod(FakeTopDispatcher.class));
        assertNull(JoyoseHooks.findStaticDfWriteMethod(null));
    }

    @Test
    public void dexTargetsCacheKeyInvalidatesOnSchemaModuleOrApkChange() {
        String base = DexTargets.buildCacheKey(7, "1.0.10", "100-1000:5000", "/data/app/sc/base.apk", 1700L, 60_000_000L);
        assertNotEquals(base, DexTargets.buildCacheKey(6, "1.0.10", "100-1000:5000", "/data/app/sc/base.apk", 1700L, 60_000_000L));
        assertNotEquals(base, DexTargets.buildCacheKey(7, "1.0.11", "100-1000:5000", "/data/app/sc/base.apk", 1700L, 60_000_000L));
        assertNotEquals(base, DexTargets.buildCacheKey(7, "1.0.10", "101-1000:5000", "/data/app/sc/base.apk", 1700L, 60_000_000L));
        assertNotEquals(base, DexTargets.buildCacheKey(7, "1.0.10", "100-1000:5000", "/data/app/sc2/base.apk", 1700L, 60_000_000L));
        assertNotEquals(base, DexTargets.buildCacheKey(7, "1.0.10", "100-1000:5000", "/data/app/sc/base.apk", 1701L, 60_000_000L));
        assertNotEquals(base, DexTargets.buildCacheKey(7, "1.0.10", "100-1000:5000", "/data/app/sc/base.apk", 1700L, 61_000_000L));

        assertEquals(BatteryMediaAuditTest.class,
                DexTargets.resolveOuterClass(FakeDockAllAdapter.class, BatteryMediaAuditTest.class.getClassLoader()));
        assertEquals(BatteryMediaAuditTest.class,
                DexTargets.resolveOuterClass(BatteryMediaAuditTest.class, BatteryMediaAuditTest.class.getClassLoader()));
        assertNull(DexTargets.resolveOuterClass(null, BatteryMediaAuditTest.class.getClassLoader()));
    }

    @SuppressWarnings("unused")
    private static final class FakeBlurUtils {
        public static boolean isBlurSupported(android.content.Context ctx) { return false; }
        public static void applyBlur(android.view.ViewGroup vg, int resId, android.content.Context ctx) { }
    }

    @SuppressWarnings("unused")
    private static final class FakeMiuixBlurHelper {
        public static boolean isBlurSupported(android.content.Context ctx) { return false; }
    }

    @Test
    public void kashiFlagsHyperOs41NarrowedAnchorsAndUnlocks() {
        // o0.Z() (SmartThermalCharge, Bit 11) excluded by exact SlowCharging anchor.
        assertArrayEquals(new String[]{"isSupportSlowCharging: persist.vendor.smartchg = "},
                KashiFlags.stringFlagAnchors("gm_o0_smartchg"));
        // s9.h.i() (AudioGameEffectSupported:Version >= 4) excluded by exact immersion anchor.
        assertArrayEquals(new String[]{"isGameImmersionSoundSupported: "},
                KashiFlags.stringFlagAnchors("gm_s9_imm"));
        // pwr_cp_e_smart moved to structural Bit-2 matcher; sys_am_del removed to keep Global uninstalled apps.
        assertNull(KashiFlags.stringFlagAnchors("pwr_cp_e_smart"));
        assertNull(KashiFlags.stringFlagAnchors("sys_am_del"));
        // New HyperOS 4.1 Call & Video unlocks present.
        assertArrayEquals(new String[]{"ro.miui.region", "CN"},
                KashiFlags.stringFlagAnchors("call_w8g_region"));
        assertArrayEquals(new String[]{"ruyi", "rothko", "degas"},
                KashiFlags.stringFlagAnchors("call_w8h_dev"));
        assertArrayEquals(new String[]{"ro.vendor.audio.denoiseutils"},
                KashiFlags.stringFlagAnchors("call_s8b_prop"));
        assertArrayEquals(new String[]{"support_videobox_display_effect"},
                KashiFlags.stringFlagAnchors("vid_lbg_disp"));
        assertArrayEquals(new String[]{"ro.vendor.media.video.style.support"},
                KashiFlags.stringFlagAnchors("vid_lbg_style"));
    }

    @Test
    public void kashiSecurityHooksCoolingFanBlurFilterAndCnPermScope() {
        assertTrue(KashiSecurityHooks.shouldKeepGameToolboxOpen("PERFORMANCE_CONFIG"));
        assertTrue(KashiSecurityHooks.shouldKeepGameToolboxOpen("GAME_DISPLAY_ENHANCE"));
        assertTrue(KashiSecurityHooks.shouldKeepGameToolboxOpen("SMOTION"));
        assertTrue(KashiSecurityHooks.shouldKeepGameToolboxOpen("AI_NET_ACCELERATE"));
        assertTrue(KashiSecurityHooks.shouldKeepGameToolboxOpen("COOLING_FAN"));
        assertFalse(KashiSecurityHooks.shouldKeepGameToolboxOpen("CLEAR_MEMORY"));
        assertFalse(KashiSecurityHooks.shouldKeepGameToolboxOpen(null));

        // Scope kashi_am_lists strictly to com.miui.appmanager.* so HyperAI se.o is never hooked.
        assertTrue(KashiSecurityHooks.isCnPermissionConfigClass("com.miui.appmanager.AppManageConfig"));
        assertFalse(KashiSecurityHooks.isCnPermissionConfigClass("se.o"));
        assertFalse(KashiSecurityHooks.isCnPermissionConfigClass("com.miui.securitycenter.foo"));
        assertFalse(KashiSecurityHooks.isCnPermissionConfigClass(null));

        // panelGlassBlur accepts only BlurUtils with (ViewGroup, int, Context) -> void; excludes MIUIX oq.m.
        assertTrue(KashiSecurityHooks.isBlurUtilsClass(FakeBlurUtils.class));
        assertFalse(KashiSecurityHooks.isBlurUtilsClass(FakeMiuixBlurHelper.class));
        assertFalse(KashiSecurityHooks.isBlurUtilsClass(null));
    }

    @Test
    public void chargeProtectRowPreservationAndJoyose240HzSupport() {
        assertTrue(SecurityHooks.shouldPreserveChargeProtectRow("reference_current_temp"));
        assertTrue(SecurityHooks.shouldPreserveChargeProtectRow("reference_toady_charge_time"));
        assertFalse(SecurityHooks.shouldPreserveChargeProtectRow("reference_cycle_count"));
        assertFalse(SecurityHooks.shouldPreserveChargeProtectRow("cb_charge_normal"));
        assertFalse(SecurityHooks.shouldPreserveChargeProtectRow(null));

        assertEquals(60, JoyoseHooks.clampPanelRefreshRate(60));
        assertEquals(144, JoyoseHooks.clampPanelRefreshRate(144));
        assertEquals(185, JoyoseHooks.clampPanelRefreshRate(185));
        assertEquals(240, JoyoseHooks.clampPanelRefreshRate(240));
        assertEquals(0, JoyoseHooks.clampPanelRefreshRate(241));
        assertEquals(0, JoyoseHooks.clampPanelRefreshRate(59));
        assertEquals(0, JoyoseHooks.clampPanelRefreshRate(0));
    }

    private interface FakeFn2 { }
    private interface FakeFn4 { }
    private static class FakeSuspendLambda { }
    private static final class FakePair { }

    @SuppressWarnings("unused")
    private static final class FakeBuilders5Arg {
        public static Object launch$default(Object scope, Object ctx, Object start, FakeFn2 block, int mask) {
            return null;
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeBuilders6Arg {
        public static Object launch$default(Object scope, Object ctx, Object start, FakeFn2 block, int mask, Object obj) {
            return null;
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeVolteCombineFn extends FakeSuspendLambda implements FakeFn4 {
        public FakePair L$0;
        public boolean Z$0;
        public boolean Z$1;
    }

    @SuppressWarnings("unused")
    private static final class Fake5gIconCombineFn extends FakeSuspendLambda implements FakeFn4 {
        public int I$0;
        public boolean Z$0;
        public boolean Z$1;
    }

    @SuppressWarnings("unused")
    private static final class OneStringHolder {
        private static String ignoredStatic;
        private String curPkg;
    }

    @SuppressWarnings("unused")
    private static final class ThreeStringHolder {
        private String first;
        private String second;
        private String third;
    }

    @Test
    public void imsIconStackedLaunchDefaultAndCombineFnAndUniqueStringField() {
        java.lang.reflect.Method launch5 = ImsIconHooks.findBuildersLaunchDefault(FakeBuilders5Arg.class, FakeFn2.class);
        assertEquals(5, launch5.getParameterCount());
        Object[] args5 = ImsIconHooks.buildLaunchDefaultArgs(launch5, "scope", "collector");
        assertArrayEquals(new Object[]{"scope", null, null, "collector", 3}, args5);

        java.lang.reflect.Method launch6 = ImsIconHooks.findBuildersLaunchDefault(FakeBuilders6Arg.class, FakeFn2.class);
        assertEquals(6, launch6.getParameterCount());
        Object[] args6 = ImsIconHooks.buildLaunchDefaultArgs(launch6, "scope", "collector");
        assertArrayEquals(new Object[]{"scope", null, null, "collector", 3, null}, args6);

        assertTrue(ImsIconHooks.isStackedVolteCombineFn(
                FakeVolteCombineFn.class, FakeSuspendLambda.class, FakeFn4.class, FakePair.class));
        assertFalse(ImsIconHooks.isStackedVolteCombineFn(
                Fake5gIconCombineFn.class, FakeSuspendLambda.class, FakeFn4.class, FakePair.class));

        assertEquals("curPkg", SecurityExtraHooks.findUniqueStringField(OneStringHolder.class).getName());
        assertNull("3 String fields must be rejected (no odd-parity bug)",
                SecurityExtraHooks.findUniqueStringField(ThreeStringHolder.class));
        assertNull(SecurityExtraHooks.findUniqueStringField(null));
    }
}

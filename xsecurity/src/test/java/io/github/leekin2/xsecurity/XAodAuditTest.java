package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertSame;
import static org.junit.Assert.assertTrue;

import android.view.View;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.Paths;
import java.util.Arrays;
import java.util.Calendar;
import java.util.Collections;
import java.util.HashSet;
import java.util.List;
import java.util.Set;
import java.util.TimeZone;
import org.junit.Test;

/** Unit tests verifying XAod Kashi-parity fixes, math/parsers, layout logic, and zero-emoji compliance. */
public class XAodAuditTest {

    @Test
    public void templateHideUnmaskClearsOnlyRegionLiteModelBits() {
        // 307 = 1 | 2 | 16 | 32 | 256 (CN/Global/O8/lite/Q18 bits)
        assertEquals(0, AodHooks.unmaskTemplateFlags(307));
        assertEquals(0, AodHooks.unmaskTemplateFlags(1));
        assertEquals(0, AodHooks.unmaskTemplateFlags(2));
        assertEquals(0, AodHooks.unmaskTemplateFlags(16));
        assertEquals(0, AodHooks.unmaskTemplateFlags(32));
        assertEquals(0, AodHooks.unmaskTemplateFlags(256));
        // Tablet/pad bit (4) and version bits (8, 64, 128, 512) must remain preserved.
        assertEquals(4, AodHooks.unmaskTemplateFlags(4 | 1 | 2 | 32));
        assertEquals(128, AodHooks.unmaskTemplateFlags(128 | 256 | 16));
        // Sentinel Integer.MAX_VALUE and <= 0 stay untouched.
        assertEquals(Integer.MAX_VALUE, AodHooks.unmaskTemplateFlags(Integer.MAX_VALUE));
        assertEquals(0, AodHooks.unmaskTemplateFlags(0));
        assertEquals(-1, AodHooks.unmaskTemplateFlags(-1));
    }

    @Test
    public void fullscreenAodFeatureKeysMatchExactHyperOsFlags() {
        assertTrue(AodHooks.isFullscreenAodFeatureKey("support_aod_fullscreen"));
        assertTrue(AodHooks.isFullscreenAodFeatureKey("inner_screen_support_aod_fullscreen"));
        assertFalse(AodHooks.isFullscreenAodFeatureKey("support_aod_aon"));
        assertFalse(AodHooks.isFullscreenAodFeatureKey("is_ltpo_screen"));
        assertFalse(AodHooks.isFullscreenAodFeatureKey(""));
        assertFalse(AodHooks.isFullscreenAodFeatureKey(null));
    }

    /** Full screen AOD outlives the switch, so the saved setting goes back, but only when it came from here (#9). */
    @Test
    public void fullscreenSettingGoesBackOnlyWhenItIsOurs() {
        assertFalse("On and allowed", AodHooks.shouldResetFullscreenSetting(true, true, true));
        assertFalse(AodHooks.shouldResetFullscreenSetting(true, false, true));
        assertTrue("Switched off after use", AodHooks.shouldResetFullscreenSetting(false, true, false));
        assertTrue("Left on by an older version, no longer allowed", AodHooks.shouldResetFullscreenSetting(false, false, true));
        assertFalse("Another module's setting", AodHooks.shouldResetFullscreenSetting(false, false, false));
    }

    @Test
    public void computeWattsHandlesMicroAmpsTrickleNoiseAndInvalidValues() {
        // Standard µA kernel: 3,000,000 µA (3 A) at 4200 mV -> 12.6 W
        assertEquals(12.6, AodOverlay.computeWatts(3_000_000L, 4200), 0.01);
        // Negative sign convention (charging reported negative): -5,000,000 µA at 4400 mV -> 22.0 W
        assertEquals(22.0, AodOverlay.computeWatts(-5_000_000L, 4400), 0.01);
        // Trickle/noise < 20,000 µA (e.g. 15,000 µA = 15 mA near 99-100%) must be rejected as 0.0 W (no fake ~66 W spike)
        assertEquals(0.0, AodOverlay.computeWatts(15_000L, 4400), 0.0001);
        assertEquals(0.0, AodOverlay.computeWatts(-4500L, 4200), 0.0001);
        assertEquals(0.0, AodOverlay.computeWatts(19_999L, 4200), 0.0001);
        // µV voltage kernel: 3,000,000 µA at 4,200,000 µV -> 12.6 W
        assertEquals(12.6, AodOverlay.computeWatts(3_000_000L, 4_200_000), 0.01);
        // Invalid sentinels return 0
        assertEquals(0.0, AodOverlay.computeWatts(Long.MIN_VALUE, 4200), 0.0001);
        assertEquals(0.0, AodOverlay.computeWatts(Integer.MIN_VALUE, 4200), 0.0001);
        assertEquals(0.0, AodOverlay.computeWatts(0L, 4200), 0.0001);
        assertEquals(0.0, AodOverlay.computeWatts(3_000_000L, 0), 0.0001);
    }

    @Test
    public void standardSensorsMapLuxBucketSupportsMultiStepAndTwoLevelHysteresis() {
        // Multi-step table (Utils.sLightValues.length == 6): {3, 15, 60, 250, 1000} -> 4..9
        assertEquals(3, AodStandardSensors.mapLuxBucket(0.4f, -1, 6, false));
        assertEquals(3, AodStandardSensors.mapLuxBucket(0.9f, -1, 6, true));
        assertEquals(4, AodStandardSensors.mapLuxBucket(2.0f, -1, 6, false));
        assertEquals(5, AodStandardSensors.mapLuxBucket(10.0f, 4, 6, false));
        assertEquals(6, AodStandardSensors.mapLuxBucket(30.0f, 5, 6, false));
        assertEquals(7, AodStandardSensors.mapLuxBucket(120.0f, 6, 6, false));
        assertEquals(8, AodStandardSensors.mapLuxBucket(500.0f, 7, 6, false));
        assertEquals(9, AodStandardSensors.mapLuxBucket(1500.0f, 8, 6, false));

        // 2-level table (length < 6): 3 dark, 5 dim, 4 bright with hysteresis
        assertEquals(3, AodStandardSensors.mapLuxBucket(0.2f, -1, 0, false));
        assertEquals(3, AodStandardSensors.mapLuxBucket(1.2f, 3, 0, false)); // stays dark until > 1.5
        assertEquals(5, AodStandardSensors.mapLuxBucket(10.0f, 3, 0, false));
        assertEquals(5, AodStandardSensors.mapLuxBucket(32.0f, 5, 0, false)); // stays dim until >= 35
        assertEquals(4, AodStandardSensors.mapLuxBucket(40.0f, 5, 0, false));
        assertEquals(4, AodStandardSensors.mapLuxBucket(28.0f, 4, 0, false)); // stays bright until < 25
        assertEquals(5, AodStandardSensors.mapLuxBucket(20.0f, 4, 0, false));

        // Non-finite / negative lux keeps previous bucket
        assertEquals(5, AodStandardSensors.mapLuxBucket(Float.NaN, 5, 6, false));
        assertEquals(4, AodStandardSensors.mapLuxBucket(-5f, 4, 6, false));
    }

    @Test
    public void parseStepCountHandlesFormattedDecimalFractionAndInvalidStrings() {
        assertEquals(4321, LockKits.parseStepCount("4321"));
        assertEquals(4321, LockKits.parseStepCount("4321.0"));
        assertEquals(1235, LockKits.parseStepCount("1234.5"));
        assertEquals(12345, LockKits.parseStepCount("12,345"));
        assertEquals(8050, LockKits.parseStepCount("8.050 steps"));
        assertEquals(4321, LockKits.parseStepCount("4321/8000"));
        assertEquals(4321, LockKits.parseStepCount("4,321 / 10,000"));
        assertEquals(0, LockKits.parseStepCount("0"));
        assertEquals(-1, LockKits.parseStepCount(null));
        assertEquals(-1, LockKits.parseStepCount(""));
        assertEquals(-1, LockKits.parseStepCount("--"));
        assertEquals(-1, LockKits.parseStepCount("999999999")); // out of realistic daily bounds
    }

    @Test
    public void stepSensorTrackerHandlesBaselineDeltasRolloverAndReboot() {
        LockKits.StepSensorTracker tracker = new LockKits.StepSensorTracker();
        int day1 = 2026100;
        int day2 = 2026101;
        assertEquals(-1, tracker.cachedFor(day1));
        assertTrue(tracker.isStale(day1, 1000L, 15_000L));

        // First event establishes baseline -> 0 today steps, not stale immediately
        assertEquals(0, tracker.record(10_000L, day1, 1000L));
        assertEquals(0, tracker.cachedFor(day1));
        assertFalse(tracker.isStale(day1, 5000L, 15_000L));
        assertTrue(tracker.isStale(day1, 20_000L, 15_000L));

        // Walking 350 steps increments daily delta
        assertEquals(350, tracker.record(10_350L, day1, 20_000L));
        assertEquals(350, tracker.cachedFor(day1));

        // New day resets baseline
        assertEquals(-1, tracker.cachedFor(day2));
        assertEquals(0, tracker.record(10_350L, day2, 86_400_000L));
        assertEquals(120, tracker.record(10_470L, day2, 86_420_000L));

        // Same-day sensor hub reset #1 drops counter below baseline -> preserves today's accumulated steps
        assertEquals(120, tracker.record(42L, day2, 86_500_000L));
        assertEquals(138, tracker.record(60L, day2, 86_520_000L));

        // Same-day sensor hub reset #2 must NOT double-count carriedToday (138, not 120 + 138 = 258)
        assertEquals(138, tracker.record(10L, day2, 86_540_000L));
        assertEquals(158, tracker.record(30L, day2, 86_560_000L));

        // Next midnight rollover clears carried steps cleanly
        int day3 = 2026102;
        assertEquals(0, tracker.record(60L, day3, 172_800_000L));
        assertEquals(25, tracker.record(85L, day3, 172_820_000L));

        // Negative raw reading rejected
        assertEquals(-1, tracker.record(-5L, day3, 172_900_000L));
    }

    @Test
    public void stepSensorTrackerPersistsAndRestoresAcrossRestartsAndMidDayReboots() {
        int day = 2026200;
        LockKits.StepSensorTracker beforeRestart = new LockKits.StepSensorTracker();
        assertEquals(0, beforeRestart.record(5_000L, day, 1000L));
        assertEquals(2_400, beforeRestart.record(7_400L, day, 20_000L));
        long[] snap = beforeRestart.snapshot();

        // Simulate SystemUI / MiuiAod process restart same day (counter continues from 7400 -> 7550)
        LockKits.StepSensorTracker afterRestart = new LockKits.StepSensorTracker();
        assertTrue(afterRestart.restore((int) snap[0], snap[1], snap[2], (int) snap[3], (int) snap[4], (int) snap[5]));
        assertEquals(2_400, afterRestart.cachedFor(day));
        assertEquals(2_550, afterRestart.record(7_550L, day, 30_000L));

        // Second restore attempt on an already-initialized tracker is ignored
        assertFalse(afterRestart.restore(day, 100L, 100L, 0, 10, -1));
        assertEquals(2_550, afterRestart.cachedFor(day));

        // Simulate full phone reboot same day (hardware counter resets to 15 < lastRaw 7550)
        long[] snap2 = afterRestart.snapshot();
        LockKits.StepSensorTracker afterReboot = new LockKits.StepSensorTracker();
        assertTrue(afterReboot.restore((int) snap2[0], snap2[1], snap2[2], (int) snap2[3], (int) snap2[4], (int) snap2[5]));
        assertEquals(2_550, afterReboot.record(15L, day, 5_000L));
        assertEquals(2_590, afterReboot.record(55L, day, 25_000L));

        // Second same-day reset after reboot must NOT double-count carriedToday
        assertEquals(2_590, afterReboot.record(5L, day, 40_000L));
        assertEquals(2_600, afterReboot.record(15L, day, 60_000L));

        // Invalid restore parameters rejected
        LockKits.StepSensorTracker invalid = new LockKits.StepSensorTracker();
        assertFalse(invalid.restore(0, 100L, 100L, 0, 10, -1));
        assertFalse(invalid.restore(day, -2L, 0L, 0, 10, -1));
        assertFalse(invalid.restore(day, 100L, 100L, -1, 10, -1));
        assertFalse(invalid.restore(day, 100L, 100L, 0, -1, -1));
    }

    @Test
    public void stepSensorTrackerPreservesStepsWhenBaselineRawIsZeroAcrossRebootsAndBfu() {
        int day = 2026210;
        // Cold start on same day the phone booted (bootDayKey == day) with 3,500 steps already walked since boot:
        // baselineRaw must be 0 so all 3,500 steps show immediately!
        LockKits.StepSensorTracker morning = new LockKits.StepSensorTracker();
        assertEquals(3_500, morning.record(3_500L, day, day, 10, 1_000L));
        assertEquals(4_200, morning.record(4_200L, day, day, 10, 20_000L));
        long[] snap = morning.snapshot();
        assertEquals(0L, snap[1]);     // baselineRaw == 0
        assertEquals(4_200L, snap[2]); // lastRaw == 4200
        assertEquals(10L, snap[5]);    // bootCount == 10

        // Afternoon reboot (bootCount 10 -> 11): hardware counter resets to 0 then 10.
        // Previously baselineRaw(0) <= raw(10) wiped all 4,200 steps to 10!
        LockKits.StepSensorTracker afternoon = new LockKits.StepSensorTracker();
        assertTrue(afternoon.restore((int) snap[0], snap[1], snap[2], (int) snap[3], (int) snap[4], (int) snap[5]));
        assertEquals(4_200, afternoon.cachedFor(day)); // available even before sensor fires!
        assertEquals(4_200, afternoon.record(0L, day, day, 11, 5_000L));
        assertEquals(4_210, afternoon.record(10L, day, day, 11, 20_000L));

        // Even if bootCount is unavailable (-1), raw < lastRaw still detects the reset when baselineRaw == 0
        LockKits.StepSensorTracker noBootCount = new LockKits.StepSensorTracker();
        assertTrue(noBootCount.restore((int) snap[0], snap[1], snap[2], (int) snap[3], (int) snap[4], -1));
        assertEquals(4_200, noBootCount.record(10L, day, day, -1, 5_000L));
        assertEquals(4_225, noBootCount.record(35L, day, day, -1, 20_000L));

        // Direct Boot (BFU) provider snapshot: pre-reboot Mi Health/StepProvider reported 5,100 steps
        LockKits.StepSensorTracker bfu = new LockKits.StepSensorTracker();
        assertTrue(bfu.recordExternal(5_100, day, 10));
        long[] bfuSnap = bfu.snapshot();
        LockKits.StepSensorTracker afterBfuReboot = new LockKits.StepSensorTracker();
        assertTrue(afterBfuReboot.restore((int) bfuSnap[0], bfuSnap[1], bfuSnap[2], (int) bfuSnap[3], (int) bfuSnap[4], (int) bfuSnap[5]));
        assertEquals(5_100, afterBfuReboot.cachedFor(day));
        assertEquals(5_140, afterBfuReboot.record(40L, day, day, 11, 10_000L));

        // Same-day, same-boot fallback after recordExternal must NOT double-count (2000 + 2050 != 4050)
        LockKits.StepSensorTracker sameBootExt = new LockKits.StepSensorTracker();
        assertTrue(sameBootExt.recordExternal(2_000, day, 10));
        assertEquals(2_000, sameBootExt.record(2_050L, day, day, 10, 5_000L));
        assertEquals(2_050, sameBootExt.record(2_100L, day, day, 10, 20_000L));
    }

    @Test
    public void selectStepCountNeverLetsEmptySystemProviderHideHardwareSteps() {
        // Positive system provider wins directly
        assertEquals(3200, LockKits.selectStepCount(3200, 100));
        assertEquals(3200, LockKits.selectStepCount(3200, -1));
        // Empty 0-row com.miui.providers.steps must NOT hide positive hardware steps (Global Mi Fitness case)
        assertEquals(1450, LockKits.selectStepCount(0, 1450));
        // Both 0 or waiting for first burst -> 0 (not -1)
        assertEquals(0, LockKits.selectStepCount(0, 0));
        assertEquals(0, LockKits.selectStepCount(0, -1));
        // System provider failed (-1): hardware sensor value is used
        assertEquals(800, LockKits.selectStepCount(-1, 800));
        assertEquals(0, LockKits.selectStepCount(-1, 0));
        assertEquals(-1, LockKits.selectStepCount(-1, -1));
    }

    @Test
    public void stepUtilsBridgeDeoptAndFallbackCountCoverAllStepUtilsMethods() {
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("isHealthProviderExist"));
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("isStepPathValid"));
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("queryStep"));
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("queryStepGoal"));
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("registerContentObserver"));
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("stepActive"));
        assertTrue(AodHooks.shouldDeoptimizeStepUtilsMethod("hasAchieveTarget"));
        assertFalse(AodHooks.shouldDeoptimizeStepUtilsMethod("startToInstall"));
        assertFalse(AodHooks.shouldDeoptimizeStepUtilsMethod(null));

        assertEquals(4200, AodHooks.resolveBridgeStepCount(4200, true));
        assertEquals(4200, AodHooks.resolveBridgeStepCount(4200, false));
        assertEquals(0, AodHooks.resolveBridgeStepCount(0, true));
        // Hardware sensor present but initial burst pending (-1) -> 0 so StepWidget stays visible
        assertEquals(0, AodHooks.resolveBridgeStepCount(-1, true));
        // No step source at all -> -1
        assertEquals(-1, AodHooks.resolveBridgeStepCount(-1, false));

        // BaseStyleSelectView caller deopt matches named methods + boolean-param synthetic R8 lambdas without hardcoded hashes
        assertTrue(AodHooks.shouldDeoptimizeBaseStyleMethod("initStyleInfoSelected", new Class<?>[] {}));
        assertTrue(AodHooks.shouldDeoptimizeBaseStyleMethod("initStyleInfoSelectedInner", new Class<?>[] {}));
        assertTrue(AodHooks.shouldDeoptimizeBaseStyleMethod("configSelectView", new Class<?>[] {}));
        assertTrue(AodHooks.shouldDeoptimizeBaseStyleMethod("onCheckedChanged", new Class<?>[] {int.class, boolean.class}));
        assertTrue(AodHooks.shouldDeoptimizeBaseStyleMethod("$r8$lambda$anyHash123", new Class<?>[] {Object.class, int.class, boolean.class}));
        assertFalse(AodHooks.shouldDeoptimizeBaseStyleMethod("$r8$lambda$nonToggle", new Class<?>[] {Object.class}));
        assertFalse(AodHooks.shouldDeoptimizeBaseStyleMethod("updateTime", new Class<?>[] {boolean.class}));
        assertFalse(AodHooks.shouldDeoptimizeBaseStyleMethod(null, null));

        // Clock injector failure caching: ClassNotFoundException / NoSuchMethodException disable repeated 2s retries
        assertTrue(AodOverlay.Layer.isPermanentClockInjectorFailure(new ClassNotFoundException("com.miui.interfaces.InterfacesImplManager")));
        assertTrue(AodOverlay.Layer.isPermanentClockInjectorFailure(new NoSuchMethodException("getImpl")));
        assertFalse(AodOverlay.Layer.isPermanentClockInjectorFailure(new RuntimeException("transient")));

        // Dual-package InterfacesImplManager resolution order: HyperOS 4+ package first, legacy fallback second
        assertEquals(2, AodOverlay.Layer.INTERFACES_IMPL_MANAGERS.length);
        assertEquals("com.miui.systemui.interfacesmanager.InterfacesImplManager", AodOverlay.Layer.INTERFACES_IMPL_MANAGERS[0]);
        assertEquals("com.miui.interfaces.InterfacesImplManager", AodOverlay.Layer.INTERFACES_IMPL_MANAGERS[1]);
        boolean missingThrown = false;
        try {
            AodOverlay.Layer.resolveInterfacesImplManager(getClass().getClassLoader());
        } catch (ClassNotFoundException expected) {
            missingThrown = true;
        }
        assertTrue(missingThrown);
    }

    @Test
    public void os40100FullscreenAndComputilityHelpersMatchOnlySafeTargets() {
        // SystemUI MiuiConfigs hook MUST target ONLY supportFullAod(Context) -> boolean, never isFlagshipDevice()
        assertTrue(AodHooks.isSystemUiFullscreenSupportMethod(
                "supportFullAod", boolean.class, new Class<?>[] {android.content.Context.class}));
        assertFalse(AodHooks.isSystemUiFullscreenSupportMethod(
                "isFlagshipDevice", boolean.class, new Class<?>[] {}));
        assertFalse(AodHooks.isSystemUiFullscreenSupportMethod(
                "supportFullAod", void.class, new Class<?>[] {android.content.Context.class}));
        assertFalse(AodHooks.isSystemUiFullscreenSupportMethod(
                "supportFullAod", boolean.class, new Class<?>[] {}));
        assertFalse(AodHooks.isSystemUiFullscreenSupportMethod(
                null, boolean.class, new Class<?>[] {android.content.Context.class}));

        // HyperOS 4 computilityV2 mapping for com.miui.aod's own DeviceUtils
        assertEquals(4, AodHooks.computilityLevelV2ForPerfLevel(3));
        assertEquals(3, AodHooks.computilityLevelV2ForPerfLevel(2));
        assertEquals(2, AodHooks.computilityLevelV2ForPerfLevel(1));
    }

    @Test
    public void stepPermissionHooksUidCacheAndPredicatesMatchSystemUiAndAod() {
        StepPermissionHooks sph = new StepPermissionHooks(null, getClass().getClassLoader());
        assertFalse(sph.matchesCachedUid(10123));
        sph.learnUidFromPackage("com.android.systemui", 10123);
        sph.learnUidFromPackage("com.miui.aod:keyguardeditor", 1010456);
        assertTrue(sph.matchesCachedUid(10123));
        assertTrue(sph.matchesCachedUid(110123)); // secondary user same appId
        assertTrue(sph.matchesCachedUid(10456));
        assertFalse(sph.matchesCachedUid(10999));
        assertTrue(StepPermissionHooks.isSystemUiName("com.android.systemui"));
        assertTrue(StepPermissionHooks.isSystemUiName("com.miui.aod"));
        assertTrue(StepPermissionHooks.isSystemUiName("com.miui.aod:keyguardeditor"));
        assertFalse(StepPermissionHooks.isSystemUiName("com.xiaomi.wearable"));
        assertTrue(StepPermissionHooks.isActivityRecognitionOp(StepPermissionHooks.OP_ACTIVITY_RECOGNITION));
        assertFalse(StepPermissionHooks.isActivityRecognitionOp(1));
        assertTrue(StepPermissionHooks.isTargetPermissionPair("com.android.systemui", "android.permission.ACTIVITY_RECOGNITION"));
        assertTrue(StepPermissionHooks.isTargetPermissionPair("android.permission.ACTIVITY_RECOGNITION", "com.miui.aod"));
    }

    @Test
    public void computeKitsTopHonorsExplicitUpwardAndDownwardAodPlacement() {
        int screenH = 2400;
        int autoTop = 960; // 40%
        int kitsH = 200;

        // Auto (0) uses autoTop directly
        assertEquals(960, AodOverlay.computeKitsTop(screenH, autoTop, kitsH, 0));

        // Explicit upward choice (200 = 20% -> 480px) is honored ABOVE autoTop (not trapped at 960px!)
        assertEquals(480, AodOverlay.computeKitsTop(screenH, autoTop, kitsH, 200));

        // Explicit downward choice (600 = 60% -> 1440px) is honored
        assertEquals(1440, AodOverlay.computeKitsTop(screenH, autoTop, kitsH, 600));

        // Clamped above top edge (min 6% = 144px) and above bottom tenth (90% - kitsH = 1960px)
        assertEquals(144, AodOverlay.computeKitsTop(screenH, autoTop, kitsH, 20));
        assertEquals(1960, AodOverlay.computeKitsTop(screenH, autoTop, kitsH, 890));
        assertEquals(0, AodOverlay.computeKitsTop(0, autoTop, kitsH, 500));
    }

    @Test
    public void dodgeFodTopPreventsOverlapWithUnderDisplayFingerprintSensor() {
        // Real Xiaomi 17 Pro Max / 15 Ultra geometry: 3200px tall, FOD at y=2410, h=184, pad=84 (24dp @ 3.5x)
        int screenH = 3200, fodY = 2410, fodH = 184, pad = 84, kitsH = 224;
        // Kits placed at y=695 (top=2224..2448) overlap fodTop=2326 -> shifted cleanly above to 2326-224 = 2102
        assertEquals(2102, AodOverlay.dodgeFodTop(2224, kitsH, screenH, fodY, fodH, pad));
        // Kits cleanly above FOD (top=960..1184) stay untouched
        assertEquals(960, AodOverlay.dodgeFodTop(960, kitsH, screenH, fodY, fodH, pad));
        // Kits overlapping bottom of FOD (top=2500..2724) move above FOD to 2102
        assertEquals(2102, AodOverlay.dodgeFodTop(2500, kitsH, screenH, fodY, fodH, pad));
        // Invalid/absent FOD coordinates leave top untouched
        assertEquals(2224, AodOverlay.dodgeFodTop(2224, kitsH, screenH, 0, 0, pad));
    }

    @Test
    public void avoidNotificationOverlapProtectsBothAutoAndExplicitPositions() {
        int screenH = 3200, autoTop = 960, kitsH = 224, gap = 49;
        int cardTop = 2080, cardBottom = 2270;

        // Explicit y=695 (top=2224) intersects notification pill [2080..2270] -> shifts cleanly above pill
        assertEquals(cardTop - gap - kitsH,
                AodOverlay.avoidNotificationOverlap(2224, kitsH, autoTop, screenH, gap, cardTop, cardBottom, false));

        // Explicit position well above notification pill (top=1120) stays untouched
        assertEquals(1120,
                AodOverlay.avoidNotificationOverlap(1120, kitsH, autoTop, screenH, gap, cardTop, cardBottom, false));

        // Auto mode keeps kits above cardTop without crossing above autoTop
        assertEquals(autoTop,
                AodOverlay.avoidNotificationOverlap(autoTop, kitsH, autoTop, screenH, gap, 1050, 1300, true));
        assertEquals(1200 - gap - kitsH,
                AodOverlay.avoidNotificationOverlap(1100, kitsH, 800, screenH, gap, 1200, 1450, true));

        // No visible notification card -> untouched
        assertEquals(2224,
                AodOverlay.avoidNotificationOverlap(2224, kitsH, autoTop, screenH, gap, -1, -1, false));

        // Explicit position below clock (top=1100 >= autoTop=960) colliding with high notification [1000..1300]:
        // must NOT shove kits up onto the clock (727 < autoTop=960); moves below card to 1300+49=1349 instead!
        assertEquals(1300 + gap,
                AodOverlay.avoidNotificationOverlap(1100, kitsH, autoTop, screenH, gap, 1000, 1300, false));
    }

    @Test
    public void batteryJitterAndAodLayerDeferralGuardsPreventDozeDrainAndDoubleDraw() {
        // Unplugged (plugged=0) with unchanged level: skip idle temperature/voltage jitter completely!
        assertFalse(AodOverlay.shouldHandleBatteryChange(80, 0, 3, 80, 0, 3));
        assertFalse(AodOverlay.shouldHandleBatteryChange(80, 0, 4, 80, 0, 3));
        // Unplugged level drop -> handle!
        assertTrue(AodOverlay.shouldHandleBatteryChange(79, 0, 3, 80, 0, 3));
        // Plugged state transition -> handle!
        assertTrue(AodOverlay.shouldHandleBatteryChange(80, 1, 2, 80, 0, 3));
        assertTrue(AodOverlay.shouldHandleBatteryChange(80, 0, 3, 80, 1, 2));
        // While charging (plugged != 0) -> handle (throttled at 4s in receiver for live wattage updates)
        assertTrue(AodOverlay.shouldHandleBatteryChange(80, 1, 2, 80, 1, 2));

        // Keyguard layer defers doze overlay only when AODView layer is actively shown with non-zero bounds
        assertTrue(AodOverlay.shouldDeferToAodLayer(true, true, true, 1440, 3200, 1f));
        assertFalse(AodOverlay.shouldDeferToAodLayer(true, true, true, 0, 0, 1f));
        assertFalse(AodOverlay.shouldDeferToAodLayer(true, true, false, 1440, 3200, 1f));
        assertFalse(AodOverlay.shouldDeferToAodLayer(true, true, true, 1440, 3200, 0f));
        assertFalse(AodOverlay.shouldDeferToAodLayer(false, true, true, 1440, 3200, 1f));
    }

    @Test
    public void drawWakelockThrottleSuppressesBurstChurnWhileAllowingGlowExtension() {
        // Initial 600ms draw wakelock at t=1000 -> activeUntil=1600
        assertTrue(AodOverlay.shouldRequestWakelock(1000L, 600L, 0L));
        // Burst calls within 124ms for 600ms are suppressed (1009+600=1609 <= 1600+250)
        assertFalse(AodOverlay.shouldRequestWakelock(1009L, 600L, 1600L));
        assertFalse(AodOverlay.shouldRequestWakelock(1124L, 600L, 1600L));
        // Longer glow wakelock (3400ms for 3200ms glow animation) extends immediately
        assertTrue(AodOverlay.shouldRequestWakelock(1124L, 2700L, 1600L));
        assertTrue(AodOverlay.shouldRequestWakelock(1124L, 3400L, 1600L));
        // Fresh request once remaining window shrinks below 350ms (t=1300, +600=1900 > 1850) is allowed
        assertTrue(AodOverlay.shouldRequestWakelock(1300L, 600L, 1600L));
        // Non-positive duration rejected
        assertFalse(AodOverlay.shouldRequestWakelock(1000L, 0L, 0L));
    }

    @Test
    public void lockKitsOrderEncodeAndGridFitWorkAcrossAllLayouts() {
        // Default order when null/empty
        assertEquals(LockKits.DEFAULT, LockKits.order(null));
        assertEquals(LockKits.DEFAULT, LockKits.order(Collections.emptySet()));

        // Explicit empty sentinel stays empty
        assertTrue(LockKits.order(Collections.singleton("0:none")).isEmpty());
        assertEquals(Collections.singleton("0:none"), LockKits.encode(Collections.emptyList()));

        // Round-trip encode/order deduplicates and filters unknown IDs
        List<String> chosen = Arrays.asList(LockKits.STEPS, LockKits.DEVICE, LockKits.BUDS, LockKits.WEATHER);
        Set<String> encoded = new HashSet<>(LockKits.encode(chosen));
        encoded.add("9:unknown_kit");
        assertEquals(chosen, LockKits.order(encoded));

        // Grid fitting: STEPS(1) + DEVICE(2) + BUDS(2) + WEATHER(2) -> row1 [STEPS, DEVICE] (3), row2 [BUDS, WEATHER] (4)
        assertTrue(LockKits.fitsGrid(chosen, LockKits.Grid.WIDE));    // 4x2 fits
        assertFalse(LockKits.fitsGrid(chosen, LockKits.Grid.STRIP));  // 4x1 does not fit
        assertFalse(LockKits.fitsGrid(chosen, LockKits.Grid.COMPACT));// 2x2 cannot hold 7 slots
    }

    @Test
    public void todayAtNormalizesCachedEpochAndUtcOffsets() {
        Calendar now = Calendar.getInstance();
        now.set(2026, Calendar.JUNE, 15, 12, 0, 0);
        now.set(Calendar.MILLISECOND, 0);

        // Epoch timestamp from two days ago at 06:30 local -> projected onto today 06:30 local
        Calendar cachedRise = (Calendar) now.clone();
        cachedRise.add(Calendar.DAY_OF_MONTH, -2);
        cachedRise.set(Calendar.HOUR_OF_DAY, 6);
        cachedRise.set(Calendar.MINUTE, 30);
        cachedRise.set(Calendar.SECOND, 0);

        long normalized = LockKits.todayAt(cachedRise.getTimeInMillis(), now.getTimeInMillis());
        Calendar out = Calendar.getInstance();
        out.setTimeInMillis(normalized);
        assertEquals(2026, out.get(Calendar.YEAR));
        assertEquals(Calendar.JUNE, out.get(Calendar.MONTH));
        assertEquals(15, out.get(Calendar.DAY_OF_MONTH));
        assertEquals(6, out.get(Calendar.HOUR_OF_DAY));
        assertEquals(30, out.get(Calendar.MINUTE));

        // Milliseconds since UTC midnight (6h 15m)
        long utcOffset = (6L * 3600L + 15L * 60L) * 1000L;
        long fromOffset = LockKits.todayAt(utcOffset, now.getTimeInMillis());
        Calendar utcOut = Calendar.getInstance(TimeZone.getTimeZone("UTC"));
        utcOut.setTimeInMillis(fromOffset);
        assertEquals(6, utcOut.get(Calendar.HOUR_OF_DAY));
        assertEquals(15, utcOut.get(Calendar.MINUTE));
    }

    private static View allocateStubView() throws Exception {
        Class<?> unsafeCls = Class.forName("sun.misc.Unsafe");
        java.lang.reflect.Field f = unsafeCls.getDeclaredField("theUnsafe");
        f.setAccessible(true);
        Object unsafe = f.get(null);
        return (View) unsafeCls.getMethod("allocateInstance", Class.class).invoke(unsafe, View.class);
    }

    @Test
    public void stepSensorTrackerIsStaleHandlesBootFirst15SecondsAndClockRegression() {
        int day = 2026210;
        LockKits.StepSensorTracker tracker = new LockKits.StepSensorTracker();
        assertTrue(tracker.restore(day, 0L, 4_200L, 0, 4_200, 10));
        // Right after boot restore, lastSampleAtMs == 0L: must be stale even during boot's first 15 seconds.
        assertTrue(tracker.isStale(day, 1_000L, 15_000L));
        assertTrue(tracker.isStale(day, 14_999L, 15_000L));

        // Fresh sensor sample clears staleness within minIntervalMs.
        assertEquals(4_210, tracker.record(4_210L, day, day, 10, 20_000L));
        assertFalse(tracker.isStale(day, 25_000L, 15_000L));
        // Backward clock jump (nowMs < lastSampleAtMs) must be treated as stale immediately.
        assertTrue(tracker.isStale(day, 5_000L, 15_000L));
        // Invalid pre-2020 RTC day key is always stale.
        assertTrue(tracker.isStale(1970001, 25_000L, 15_000L));
    }

    @Test
    public void stepSensorTrackerProtectsBfuPreNtpAndHandlesMidnightRollover() {
        int day1 = 2026210;
        int day2 = 2026211;
        int day3 = 2026212;
        LockKits.StepSensorTracker tracker = new LockKits.StepSensorTracker();
        assertTrue(tracker.restore(day1, 10_000L, 14_200L, 0, 4_200, 10));

        // BFU pre-NTP invalid pre-2020 RTC date must NEVER clobber today's persisted steps.
        assertEquals(-1, tracker.record(100L, 1970001, 1970001, 11, 2_000L));
        assertEquals(-1, tracker.record(100L, 2019365, 2019365, 11, 3_000L));
        assertFalse(tracker.recordExternal(50, 1970001, 11));
        assertEquals(4_200, tracker.cachedFor(day1));

        // BFU pre-NTP backward clock jump (todayKey < baselineDay) must NEVER clobber today's record.
        assertEquals(-1, tracker.record(100L, day1 - 1, day1 - 1, 11, 4_000L));
        assertFalse(tracker.recordExternal(50, day1 - 1, 11));
        assertFalse(tracker.rolloverDay(day1 - 1, 11));
        assertEquals(4_200, tracker.cachedFor(day1));

        // Once NTP restores real date after reboot (bootCount 10 -> 11), steps resume cleanly.
        assertEquals(4_280, tracker.record(80L, day1, day1, 11, 10_000L));

        // Midnight 00:00 rollover in the same boot session anchors baselineRaw = lastRaw (80)
        // so early-morning steps walked before first screen wake are preserved.
        assertTrue(tracker.needsDayRollover(day2));
        assertTrue(tracker.rolloverDay(day2, 11));
        assertEquals(0, tracker.cachedFor(day2));
        assertTrue(tracker.isStale(day2, 12_000L, 15_000L));
        assertEquals(300, tracker.record(380L, day2, day1, 11, 30_000L));

        // Midnight 00:00 rollover after a reboot (bootCount 11 -> 12) anchors baselineRaw = 0.
        assertTrue(tracker.rolloverDay(day3, 12));
        assertEquals(150, tracker.record(150L, day3, day3, 12, 40_000L));
    }

    @Test
    public void selectStepCountPendingBurstAllowsTrackingPendingStepKits() {
        assertEquals(-1, LockKits.selectStepCount(0, -1, true));
        assertEquals(0, LockKits.selectStepCount(0, -1, false));
        assertEquals(1450, LockKits.selectStepCount(0, 1450, true));
        assertEquals(3200, LockKits.selectStepCount(3200, -1, true));
        assertEquals(-1, LockKits.selectStepCount(-1, -1, true));
    }

    @Test
    public void stepPermissionHooksRequiresVerifiedUidAndBoundsAodRetries() {
        StepPermissionHooks sph = new StepPermissionHooks(null, getClass().getClassLoader());
        // Unverified third-party UID spoofing SystemUI/MiuiAod package name MUST be rejected.
        assertFalse(sph.matchesVerifiedUidAndPkg("com.android.systemui", 10999));
        assertFalse(sph.matchesVerifiedUidAndPkg("com.miui.aod", 10999));
        assertFalse(sph.matchesVerifiedUidAndPkg(null, 10999));

        // Only PM-verified cached UIDs match, and mismatched package names are still rejected.
        sph.learnUidFromPackage("com.android.systemui", 10123);
        assertTrue(sph.matchesVerifiedUidAndPkg("com.android.systemui", 10123));
        assertTrue(sph.matchesVerifiedUidAndPkg("com.android.systemui:keyguard", 110123));
        assertTrue(sph.matchesVerifiedUidAndPkg(null, 10123));
        assertFalse(sph.matchesVerifiedUidAndPkg("com.android.systemui", 10999));
        assertFalse(sph.matchesVerifiedUidAndPkg("com.example.evil", 10123));

        // Stop spawning XSecurity-StepUid threads when com.miui.aod is absent after SystemUI resolves.
        assertFalse(StepPermissionHooks.shouldGiveUpAodResolve(-1, -1, 3));
        assertFalse(StepPermissionHooks.shouldGiveUpAodResolve(10123, -1, 2));
        assertTrue(StepPermissionHooks.shouldGiveUpAodResolve(10123, -1, StepPermissionHooks.MAX_AOD_RESOLVE_ATTEMPTS));
        assertFalse(StepPermissionHooks.shouldGiveUpAodResolve(10123, 10456, StepPermissionHooks.MAX_AOD_RESOLVE_ATTEMPTS));
    }

    @Test
    public void lockscreenPinRemapMatricesPermutesSharedRowsExactlyOnce() throws Exception {
        View[] digits = new View[10];
        for (int i = 0; i < 10; i++) {
            digits[i] = allocateStubView();
        }
        View delButton = allocateStubView();
        View okButton = allocateStubView();

        // HyperOS KeyguardPINView shares mViews[1..3] and mNumViews[0..2] array references.
        View[] sharedRow1 = new View[]{digits[0], digits[1], digits[2]};
        View[] sharedRow2 = new View[]{digits[3], digits[4], digits[5]};
        View[] sharedRow3 = new View[]{digits[6], digits[7], digits[8]};
        View[] viewsBottom = new View[]{delButton, digits[9], okButton};
        View[] numBottom = new View[]{null, digits[9], null};

        View[][] views = new View[][]{
                new View[]{null, null, null},
                sharedRow1,
                sharedRow2,
                sharedRow3,
                viewsBottom,
                new View[]{null, null, null}
        };
        View[][] numbers = new View[][]{
                sharedRow1,
                sharedRow2,
                sharedRow3,
                numBottom
        };

        // Cyclic shift P(i) = (i + 1) % 10 where P(P(x)) != P(x) and P(P(x)) != x.
        List<View> original = Arrays.asList(digits);
        List<View> rotated = Arrays.asList(
                digits[1], digits[2], digits[3], digits[4], digits[5],
                digits[6], digits[7], digits[8], digits[9], digits[0]);

        LockscreenPinHooks.remapMatrices(original, rotated, views, numbers);

        // Every shared row must be permuted exactly ONCE (P(x), never P(P(x))).
        assertSame(digits[1], views[1][0]);
        assertSame(digits[2], views[1][1]);
        assertSame(digits[3], views[1][2]);
        assertSame(digits[4], views[2][0]);
        assertSame(digits[5], views[2][1]);
        assertSame(digits[6], views[2][2]);
        assertSame(digits[7], views[3][0]);
        assertSame(digits[8], views[3][1]);
        assertSame(digits[9], views[3][2]);
        assertSame(digits[1], numbers[0][0]);
        assertSame(digits[9], numbers[2][2]);

        // Separate bottom rows in both matrices must each be permuted once cleanly.
        assertSame(delButton, views[4][0]);
        assertSame(digits[0], views[4][1]);
        assertSame(okButton, views[4][2]);
        assertNull(numbers[3][0]);
        assertSame(digits[0], numbers[3][1]);
        assertNull(numbers[3][2]);
    }

    @Test
    public void aodEditorVisualEffectsAndKitsActivityLayoutBoundsAreConsistent() {
        // GPU blur via AOD_EDITOR_UNLOCK only on LCD tablet-lite; never forced on phones or double-hooked with AOD_FLAGSHIP.
        assertFalse(AodHooks.shouldInstallEditorVisualEffects(true, false, false));
        assertFalse(AodHooks.shouldInstallEditorVisualEffects(true, false, true));
        assertFalse(AodHooks.shouldInstallEditorVisualEffects(true, true, false));
        assertFalse(AodHooks.shouldInstallEditorVisualEffects(true, true, true));
        assertTrue(AodHooks.shouldInstallEditorVisualEffects(false, true, false));

        // KitsActivity resolved width caps 600-719 dp to screenWidthDp so foldables/8" tablets never clip.
        assertEquals(-1, KitsActivity.resolvedContentWidthDp(412));
        assertEquals(600, KitsActivity.resolvedContentWidthDp(600));
        assertEquals(680, KitsActivity.resolvedContentWidthDp(680));
        assertEquals(719, KitsActivity.resolvedContentWidthDp(719));
        assertEquals(720, KitsActivity.resolvedContentWidthDp(720));
        assertEquals(720, KitsActivity.resolvedContentWidthDp(1067));

        // AOD_KITS_Y upper bound is unified at 900 (90%, slider max 85) across KitsActivity and ModelKt.
        assertEquals(900, KitsActivity.clampY(900));
        assertEquals(900, KitsActivity.clampY(950));
        assertEquals(85, KitsActivity.yToProgress(900));
        assertEquals(900, KitsActivity.progressToY(85));
        assertEquals(900, io.github.leekin2.xsecurity.ui.ModelKt.AOD_KITS_Y_MAX);
        assertEquals(85, io.github.leekin2.xsecurity.ui.ModelKt.AOD_KITS_Y_SLIDER_MAX);
        assertEquals(900, io.github.leekin2.xsecurity.ui.ModelKt.clampAodKitsY(900));
        assertEquals(85f, io.github.leekin2.xsecurity.ui.ModelKt.aodKitsYToSlider(900), 0.001f);
        assertEquals(900, io.github.leekin2.xsecurity.ui.ModelKt.sliderToAodKitsY(85f));
    }

    @Test
    public void ownedXAodJavaFilesContainZeroEmojisOrDingbats() throws Exception {
        Path base = Paths.get("src/main/java/io/github/leekin2/xsecurity");
        if (!Files.isDirectory(base)) {
            base = Paths.get("xsecurity/src/main/java/io/github/leekin2/xsecurity");
        }
        String[] files = {
                "XAodModule.java", "AodHooks.java", "AodOverlay.java",
                "AodKits.java", "LockKits.java", "KitLayout.java", "EditorKits.java",
                "KitsActivity.java", "KitsProvider.java", "AodStandardSensors.java",
                "StepPermissionHooks.java"
        };
        StringBuilder violations = new StringBuilder();
        for (String name : files) {
            Path p = base.resolve(name);
            assertTrue("Missing file " + p, Files.isRegularFile(p));
            String src = new String(Files.readAllBytes(p), StandardCharsets.UTF_8);
            for (int i = 0; i < src.length(); ) {
                int cp = src.codePointAt(i);
                if (isForbiddenEmojiOrDingbat(cp)) {
                    violations.append(name).append(" U+").append(Integer.toHexString(cp)).append("; ");
                }
                i += Character.charCount(cp);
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
}

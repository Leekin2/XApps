package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import android.media.AudioManager;
import org.junit.Test;

/** Unit tests for battery and lifecycle fixes across AOD, kits, anti-peep, video lock, and Backup Calling. */
public class PowerFixesTest {

    @Test
    public void nullAnswerNeverReachesAPrimitiveMethod() throws Throwable {
        java.lang.reflect.Method isEmpty = String.class.getDeclaredMethod("isEmpty");
        java.lang.reflect.Method trim = String.class.getDeclaredMethod("trim");
        java.lang.reflect.Method run = Runnable.class.getDeclaredMethod("run");
        // Throwing makes LSPosed keep the stock result; null would crash the hooked app.
        assertThrows(IllegalStateException.class, () -> Hooks.guarded(isEmpty, chain -> null).intercept(null));
        assertEquals(true, Hooks.guarded(isEmpty, chain -> true).intercept(null));
        assertNull(Hooks.guarded(trim, chain -> null).intercept(null));
        assertNull(Hooks.guarded(run, chain -> null).intercept(null));
    }

    @Test
    public void aodBatteryCutoffKnowsTheChargerAtOnce() {
        int discharging = android.os.BatteryManager.BATTERY_STATUS_DISCHARGING;
        int charging = android.os.BatteryManager.BATTERY_STATUS_CHARGING;
        int notCharging = android.os.BatteryManager.BATTERY_STATUS_NOT_CHARGING;
        assertTrue(AodHooks.belowCutoff(15, 0, discharging, 14, 100));
        assertFalse(AodHooks.belowCutoff(15, 0, discharging, 15, 100));
        // Plugged in: charging, or held by a charge limit. Neither hides the AOD.
        assertFalse(AodHooks.belowCutoff(15, 1, charging, 5, 100));
        assertFalse(AodHooks.belowCutoff(15, 1, notCharging, 5, 100));
        assertFalse(AodHooks.belowCutoff(15, 0, charging, 5, 100));
        // Unknown level and odd scales.
        assertFalse(AodHooks.belowCutoff(15, 0, discharging, -1, 100));
        assertTrue(AodHooks.belowCutoff(15, 0, discharging, 28, 200));
        assertFalse(AodHooks.belowCutoff(15, 0, discharging, 14, 0));
    }

    @Test
    public void aodTransitionDecisionHandlesStatesVisibilityAndGuards() {
        // FINISH cleans up active timers and darkness sensors.
        AodHooks.TransitionDecision finish = AodHooks.decideTransition("FINISH", false, false, false, true, true, true);
        assertTrue(finish.cleanup);
        assertFalse(finish.hideLowBattery);
        assertFalse(finish.watchDark);
        assertFalse(finish.hideDark);
        assertFalse(finish.armTimer);

        // DOZE_AOD when AOD is not visible (e.g. FOD icon only) must do nothing.
        AodHooks.TransitionDecision fodOnly = AodHooks.decideTransition("DOZE_AOD", false, true, false, true, true, true);
        assertFalse(fodOnly.cleanup);
        assertFalse(fodOnly.hideLowBattery);
        assertFalse(fodOnly.watchDark);
        assertFalse(fodOnly.hideDark);
        assertFalse(fodOnly.armTimer);

        // DOZE_AOD visible with low battery cutoff cleans up and hides without arming sensors/timer.
        AodHooks.TransitionDecision lowBat = AodHooks.decideTransition("DOZE_AOD", true, true, false, true, true, true);
        assertTrue(lowBat.cleanup);
        assertTrue(lowBat.hideLowBattery);
        assertFalse(lowBat.watchDark);
        assertFalse(lowBat.hideDark);
        assertFalse(lowBat.armTimer);

        // DOZE_AOD visible, normal battery, dark mode on and already dark, timer on.
        AodHooks.TransitionDecision alreadyDark = AodHooks.decideTransition("DOZE_AOD", true, false, false, true, true, true);
        assertFalse(alreadyDark.cleanup);
        assertFalse(alreadyDark.hideLowBattery);
        assertTrue(alreadyDark.watchDark);
        assertTrue(alreadyDark.hideDark);
        assertTrue(alreadyDark.armTimer);

        // DOZE_AOD visible, normal battery, dark mode on and bright, timer off.
        AodHooks.TransitionDecision bright = AodHooks.decideTransition("DOZE_AOD", true, false, false, true, false, false);
        assertFalse(bright.cleanup);
        assertFalse(bright.hideLowBattery);
        assertTrue(bright.watchDark);
        assertFalse(bright.hideDark);
        assertFalse(bright.armTimer);

        // Unrelated or null states are no-ops.
        AodHooks.TransitionDecision other = AodHooks.decideTransition("DOZE", true, true, false, true, true, true);
        assertFalse(other.cleanup);
        assertFalse(other.hideLowBattery);
        assertFalse(other.watchDark);
        assertFalse(other.hideDark);
        assertFalse(other.armTimer);

        AodHooks.TransitionDecision nullState = AodHooks.decideTransition(null, true, true, false, true, true, true);
        assertFalse(nullState.cleanup);
        assertFalse(nullState.hideLowBattery);
    }

    @Test
    public void aodShownByATouchIgnoresDarknessAndTimerButNotLowBattery() {
        AodHooks.TransitionDecision touched = AodHooks.decideTransition("DOZE_AOD", true, false, true, true, true, true);
        assertFalse(touched.cleanup);
        assertFalse(touched.watchDark);
        assertFalse(touched.hideDark);
        assertFalse(touched.armTimer);

        AodHooks.TransitionDecision lowBattery = AodHooks.decideTransition("DOZE_AOD", true, true, true, true, true, true);
        assertTrue(lowBattery.cleanup);
        assertTrue(lowBattery.hideLowBattery);
        assertFalse(lowBattery.watchDark);
    }

    @Test
    public void panelLeavesItsAlwaysOnModeOnlyAfterAnXAppsHide() {
        // A notification effect or the fingerprint icon keeps the panel until it is over.
        assertEquals(AodHooks.SettleStep.WAIT, AodHooks.settleStep(true, "DOZE_AOD", false, true));
        assertEquals(AodHooks.SettleStep.REQUEST_DOZE, AodHooks.settleStep(true, "DOZE_AOD", false, false));
        // Stock hid it, it is visible again, or the panel already left the mode: nothing to do.
        assertEquals(AodHooks.SettleStep.DONE, AodHooks.settleStep(false, "DOZE_AOD", false, false));
        assertEquals(AodHooks.SettleStep.DONE, AodHooks.settleStep(true, "DOZE_AOD", true, false));
        assertEquals(AodHooks.SettleStep.DONE, AodHooks.settleStep(true, "DOZE", false, false));
        assertEquals(AodHooks.SettleStep.DONE, AodHooks.settleStep(true, "DOZE_PULSING", false, true));
        assertEquals(AodHooks.SettleStep.DONE, AodHooks.settleStep(true, null, false, false));
    }

    /** Stock may refuse DOZE for as long as the fingerprint icon shows, so the checks go on, but further apart. */
    @Test public void settleChecksSlowDownInsteadOfGivingUp() {
        long total = 0;
        long previous = 0;
        for (int tries = 0; tries < 100; tries++) {
            long delay = AodHooks.settleDelay(tries);
            assertTrue("never faster than before", delay >= previous);
            assertTrue("between 5 s and 10 min", delay >= 5_000L && delay <= 600_000L);
            previous = delay;
            total += delay;
        }
        assertEquals("a notification effect is over by the second check", 10_000L, AodHooks.settleDelay(0) + AodHooks.settleDelay(1));
        assertEquals(600_000L, previous);
        assertTrue("covers a whole night", total > 12L * 3_600_000L);
    }

    /** Field and method names as in com.miui.aod's MiuiShowStyleController, DozeMachine and DozeHost. */
    @SuppressWarnings("unused")
    private static final class FakeController {
        enum State { DOZE, DOZE_AOD }

        static final class Machine {
            State state = State.DOZE_AOD;
            public State getState() { return state; }
        }

        static class ServiceDelegate {
            Machine machine;
            public void requestState(State state) { machine.state = state; }
        }

        static final class FullAodAdapter extends ServiceDelegate { }

        static final class Host {
            boolean mShowAodAnimate;
            boolean mFodTurnedOnScreen;
            String mAodStateOnReason = "reason_fod"; // stock leaves an old reason behind
        }

        final Machine mMachine = new Machine();
        final Host mHost = new Host();
        final FullAodAdapter mService = new FullAodAdapter();
        int mShowStyle = 2;

        FakeController() { mService.machine = mMachine; }
    }

    @Test
    public void panelStateIsReadAndDozeIsRequestedThroughTheStockService() {
        FakeController controller = new FakeController();
        Enum<?> state = AodHooks.machineState(controller);
        assertEquals("DOZE_AOD", state.name());
        assertTrue(AodHooks.requestDoze(controller, state));
        assertEquals(FakeController.State.DOZE, controller.mMachine.state);

        assertFalse(AodHooks.isHostBusy(controller));
        controller.mHost.mShowAodAnimate = true;
        assertTrue(AodHooks.isHostBusy(controller));
        controller.mHost.mShowAodAnimate = false;
        controller.mHost.mFodTurnedOnScreen = true;
        assertTrue(AodHooks.isHostBusy(controller));

        assertFalse(AodHooks.temporaryStyle(controller));
        controller.mShowStyle = 0;
        assertTrue(AodHooks.temporaryStyle(controller));

        // Another build without these members: nothing is known, nothing is asked.
        assertEquals(null, AodHooks.machineState(new Object()));
        assertFalse(AodHooks.requestDoze(new Object(), state));
        assertFalse(AodHooks.isHostBusy(new Object()));
        assertFalse(AodHooks.temporaryStyle(new Object()));
    }

    @Test
    public void smartSessionOneShotTriggerArmsOnlyWhenStartedFarAndDisarmed() {
        assertTrue(AodHooks.shouldArmOneShotTrigger(true, false, true, false));
        assertFalse(AodHooks.shouldArmOneShotTrigger(true, true, true, false));   // pocket / near
        assertFalse(AodHooks.shouldArmOneShotTrigger(true, false, true, true));   // already armed
        assertFalse(AodHooks.shouldArmOneShotTrigger(false, false, true, false)); // stopped
        assertFalse(AodHooks.shouldArmOneShotTrigger(true, false, false, false)); // continuous sensor
    }

    @Test
    public void aodMinuteTickSkipsTheSecondSignalOfTheSameMinuteOnlyOnAodLayer() {
        // Keyguard layer is never deduplicated.
        assertTrue(AodOverlay.shouldRunMinuteTick(true, 100_000L, 99_500L, 7L, 7L));
        assertTrue(AodOverlay.shouldRunMinuteTick(true, 100_000L, 100_000L, 7L, 7L));

        // AOD layer: first tick runs.
        assertTrue(AodOverlay.shouldRunMinuteTick(false, 50_000L, Long.MIN_VALUE, 7L, 0L));
        // The second signal of the same minute is skipped.
        assertFalse(AodOverlay.shouldRunMinuteTick(false, 50_000L, 50_000L, 7L, 7L));
        assertFalse(AodOverlay.shouldRunMinuteTick(false, 69_999L, 50_000L, 7L, 7L));
        // The AOD appeared at :50; the minute that starts ten seconds later must not be lost.
        assertTrue(AodOverlay.shouldRunMinuteTick(false, 60_000L, 50_000L, 8L, 7L));
        // A later refresh inside the same minute still runs.
        assertTrue(AodOverlay.shouldRunMinuteTick(false, 70_000L, 50_000L, 7L, 7L));
        // Backwards clock anomaly does not permanently block.
        assertTrue(AodOverlay.shouldRunMinuteTick(false, 40_000L, 50_000L, 7L, 7L));
    }

    @Test
    public void stepSensorCooldownBlocksRetriesForFiveMinutesAfterFailure() {
        long cooldown = LockKits.SENSOR_FAILURE_COOLDOWN_MS;
        assertEquals(300_000L, cooldown);
        assertFalse(LockKits.isStepSensorInCooldown(10_000L, Long.MIN_VALUE, cooldown));
        assertTrue(LockKits.isStepSensorInCooldown(10_000L, 10_000L, cooldown));
        assertTrue(LockKits.isStepSensorInCooldown(309_999L, 10_000L, cooldown));
        assertFalse(LockKits.isStepSensorInCooldown(310_000L, 10_000L, cooldown));
        assertFalse(LockKits.isStepSensorInCooldown(5_000L, 10_000L, cooldown));
        assertFalse(LockKits.isStepSensorInCooldown(10_000L, 10_000L, 0L));
    }

    @Test
    public void antiPeepCameraRetryBackoffEscalatesAndStopsAtFifthFailure() {
        assertEquals(0L, AntiPeepHooks.cameraRetryDelayMs(0));
        assertEquals(2_000L, AntiPeepHooks.cameraRetryDelayMs(1));
        assertEquals(5_000L, AntiPeepHooks.cameraRetryDelayMs(2));
        assertEquals(15_000L, AntiPeepHooks.cameraRetryDelayMs(3));
        assertEquals(60_000L, AntiPeepHooks.cameraRetryDelayMs(4));
        assertEquals(-1L, AntiPeepHooks.cameraRetryDelayMs(5));
        assertEquals(-1L, AntiPeepHooks.cameraRetryDelayMs(10));
    }

    @Test
    public void antiPeepCameraMustRunForAWhileBeforeFailuresAreForgotten() {
        // A camera that breaks right after its first frame would otherwise be reopened forever.
        assertFalse(AntiPeepHooks.cameraProvedStable(1_000L, 1_000L));
        assertFalse(AntiPeepHooks.cameraProvedStable(10_999L, 1_000L));
        assertTrue(AntiPeepHooks.cameraProvedStable(11_000L, 1_000L));
    }

    @Test
    public void videoTouchLockAutoUnlocksOnRingtoneAndCalls() {
        assertTrue(VideoTools.shouldUnlockForAudioMode(AudioManager.MODE_RINGTONE));
        assertTrue(VideoTools.shouldUnlockForAudioMode(AudioManager.MODE_IN_CALL));
        assertTrue(VideoTools.shouldUnlockForAudioMode(AudioManager.MODE_IN_COMMUNICATION));
        assertFalse(VideoTools.shouldUnlockForAudioMode(AudioManager.MODE_NORMAL));
        assertFalse(VideoTools.shouldUnlockForAudioMode(AudioManager.MODE_CURRENT));
    }

    @Test
    public void recentsBlurListTogglesOneAppAndKeepsTheOthers() {
        assertTrue(SecurityHooks.blurList(null).isEmpty());
        assertTrue(SecurityHooks.blurList("").isEmpty());
        assertEquals(java.util.List.of("com.miui.password", "a.b"),
                new java.util.ArrayList<>(SecurityHooks.blurList("com.miui.password, a.b,,")));

        assertEquals("a.b", SecurityHooks.withBlur(null, "a.b", true));
        assertEquals("com.miui.password,a.b", SecurityHooks.withBlur("com.miui.password", "a.b", true));
        assertEquals("com.miui.password,a.b", SecurityHooks.withBlur("com.miui.password,a.b", "a.b", true));
        assertEquals("com.miui.password", SecurityHooks.withBlur("com.miui.password,a.b", "a.b", false));
        assertEquals("", SecurityHooks.withBlur("a.b", "a.b", false));
        // A longer package name is another app.
        assertFalse(SecurityHooks.blurList("a.b.c").contains("a.b"));
        assertEquals("a.b.c", SecurityHooks.withBlur("a.b.c", "a.b", false));
    }

    @Test
    public void backupCallingRestoreRespectsSavedStateAndUserOverrides() {
        // No saved snapshot -> touch nothing.
        PhoneHooks.WfcRestorePlan none = PhoneHooks.decideWfcRestore(false, 0, 1, 1, 2, 2);
        assertFalse(none.disableRoaming);
        assertEquals(-1, none.restoreHomeMode);
        assertEquals(-1, none.restoreRoamMode);

        // Saved roaming=off, home=1, roam=1; current still 2/2 -> restore all.
        PhoneHooks.WfcRestorePlan full = PhoneHooks.decideWfcRestore(true, 0, 1, 1, 2, 2);
        assertTrue(full.disableRoaming);
        assertEquals(1, full.restoreHomeMode);
        assertEquals(1, full.restoreRoamMode);

        // Saved roaming=on -> do not disable roaming.
        PhoneHooks.WfcRestorePlan keepRoam = PhoneHooks.decideWfcRestore(true, 1, 1, 1, 2, 2);
        assertFalse(keepRoam.disableRoaming);
        assertEquals(1, keepRoam.restoreHomeMode);
        assertEquals(1, keepRoam.restoreRoamMode);

        // Unreadable roaming (-1) -> do not disable roaming.
        PhoneHooks.WfcRestorePlan unknownRoam = PhoneHooks.decideWfcRestore(true, -1, 1, 1, 2, 2);
        assertFalse(unknownRoam.disableRoaming);

        // User changed home mode to 0 manually; only roam mode is still our 2 -> restore roam only.
        PhoneHooks.WfcRestorePlan partial = PhoneHooks.decideWfcRestore(true, 0, 1, 1, 0, 2);
        assertTrue(partial.disableRoaming);
        assertEquals(-1, partial.restoreHomeMode);
        assertEquals(1, partial.restoreRoamMode);

        // Saved modes were already 2 -> no redundant mode writes.
        PhoneHooks.WfcRestorePlan alreadyWifi = PhoneHooks.decideWfcRestore(true, 1, 2, 2, 2, 2);
        assertFalse(alreadyWifi.disableRoaming);
        assertEquals(-1, alreadyWifi.restoreHomeMode);
        assertEquals(-1, alreadyWifi.restoreRoamMode);
    }
}

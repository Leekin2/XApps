package io.github.leekin2.xnotify;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.media.AudioAttributes;
import android.media.audiofx.Visualizer;
import io.github.leekin2.xnotify.MusicSpectrum.EngineState;
import io.github.leekin2.xnotify.MusicSpectrum.MediaSnapshot;
import io.github.leekin2.xnotify.MusicSpectrum.OpenResult;
import io.github.leekin2.xnotify.MusicSpectrum.PlaybackInfo;
import io.github.leekin2.xnotify.MusicSpectrum.RenderMode;
import io.github.leekin2.xnotify.MusicSpectrum.SpectrumEngine;
import io.github.leekin2.xnotify.MusicSpectrum.VisualizerHandle;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicLong;
import org.junit.Test;

/** Comprehensive JVM unit tests for MusicSpectrum v2 stability architecture. */
public class MusicSpectrumV2Test {

    @Test
    public void stateMachineHoldsLiveSilentWithoutFallingBackToFakeLottie() {
        // Playing starts in PROBING -> live signal promotes to LIVE_BARS
        assertEquals(RenderMode.PROBING,
                MusicSpectrum.nextRenderMode(RenderMode.PROBING, true, false, false, true, false, true, false));
        assertEquals(RenderMode.LIVE_BARS,
                MusicSpectrum.nextRenderMode(RenderMode.PROBING, true, false, false, true, true, true, false));

        // Quiet intro/buffering while callbacks stay alive -> LIVE_SILENT_HOLD (NEVER FALLBACK_NATIVE)
        assertEquals(RenderMode.LIVE_SILENT_HOLD,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_BARS, true, false, false, true, false, true, false));
        assertEquals(RenderMode.LIVE_SILENT_HOLD,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_SILENT_HOLD, true, false, false, true, false, true, false));

        // Signal returns -> immediate LIVE_BARS with zero reprobe delay
        assertEquals(RenderMode.LIVE_BARS,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_SILENT_HOLD, true, false, false, true, true, true, false));

        // Only when callbacks die completely (preempted / audioserver died) -> FALLBACK_NATIVE
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_SILENT_HOLD, true, false, false, true, false, false, false));
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_BARS, true, false, false, true, false, false, false));

        // Probe timeout while still PROBING (e.g. BT offload with all-zero FFT) -> FALLBACK_NATIVE
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(RenderMode.PROBING, true, false, false, true, false, true, true));

        // Remote cast (Chromecast / external speaker) -> FALLBACK_NATIVE without opening Visualizer
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_BARS, true, false, true, true, true, true, false));
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.nextRenderMode(RenderMode.PROBING, true, false, true, true, false, true, false));

        // Pause transitions live/silent-hold cleanly to IDLE_PAUSED; resume starts PROBING
        assertEquals(RenderMode.IDLE_PAUSED,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_BARS, false, false, false, false, false, false, false));
        assertEquals(RenderMode.IDLE_PAUSED,
                MusicSpectrum.nextRenderMode(RenderMode.LIVE_SILENT_HOLD, false, false, false, false, false, false, false));
        assertEquals(RenderMode.IDLE_PAUSED,
                MusicSpectrum.nextRenderMode(RenderMode.IDLE_PAUSED, false, false, false, false, false, false, false));
        assertEquals(RenderMode.PROBING,
                MusicSpectrum.nextRenderMode(RenderMode.IDLE_PAUSED, true, false, false, true, false, false, false));
    }

    @Test
    public void computeRenderModeHoldsSmoothlyAcrossReprobeWithoutFlashingNativeLottie() {
        // Already live -> screen-on / track-switch / BT rebind emits EngineState.PROBING:
        // must hold gently in LIVE_SILENT_HOLD and NEVER flash FALLBACK_NATIVE.
        assertEquals(RenderMode.LIVE_SILENT_HOLD,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_BARS, true, EngineState.PROBING, false, false));
        assertEquals(RenderMode.LIVE_SILENT_HOLD,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_SILENT_HOLD, true, EngineState.PROBING, false, false));

        // Once live FFT resumes, promote immediately back to LIVE_BARS.
        assertEquals(RenderMode.LIVE_BARS,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_SILENT_HOLD, true, EngineState.LIVE_ACTIVE, false, false));

        // Only true probe failure (EngineState.FALLBACK_NATIVE) or remote cast yields to native wave.
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_SILENT_HOLD, true, EngineState.FALLBACK_NATIVE, false, false));
        assertEquals(RenderMode.FALLBACK_NATIVE,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_BARS, true, EngineState.LIVE_ACTIVE, false, true));

        // Cold PROBING before live confirmation stays in PROBING until signal or failure.
        assertEquals(RenderMode.PROBING,
                MusicSpectrum.computeRenderMode(RenderMode.PROBING, true, EngineState.PROBING, false, false));
        assertEquals(RenderMode.MUTED_IDLE,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_BARS, true, EngineState.STOPPED, true, false));
    }

    @Test
    public void mutedDetectionCoversSystemVolumeMasterMuteAndSoundAssistantPerAppMute() {
        PlaybackInfo unmutedSpotify = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);
        PlaybackInfo soundAssistantMuted = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, true, 16, false);
        PlaybackInfo portMuted = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 64, false);

        // Normal unmuted speaker playback
        assertFalse(MusicSpectrum.isEffectivelyMuted(160, false, false, unmutedSpotify));
        // STREAM_MUSIC == 0
        assertTrue(MusicSpectrum.isEffectivelyMuted(0, false, false, unmutedSpotify));
        // Stream mute flag
        assertTrue(MusicSpectrum.isEffectivelyMuted(80, true, false, unmutedSpotify));
        // Master mute flag
        assertTrue(MusicSpectrum.isEffectivelyMuted(80, false, true, unmutedSpotify));
        // HyperOS SoundAssistant per-app volume = 0 while STREAM_MUSIC == 160!
        assertTrue(MusicSpectrum.isEffectivelyMuted(160, false, false, soundAssistantMuted));
        // Port/device muted while STREAM_MUSIC > 0
        assertTrue(MusicSpectrum.isEffectivelyMuted(160, false, false, portMuted));

        // Muted enters MUTED_IDLE from every active state and never drops to FALLBACK_NATIVE
        for (RenderMode start : new RenderMode[]{
                RenderMode.PROBING, RenderMode.LIVE_BARS, RenderMode.LIVE_SILENT_HOLD,
                RenderMode.IDLE_PAUSED, RenderMode.FALLBACK_NATIVE}) {
            assertEquals(RenderMode.MUTED_IDLE,
                    MusicSpectrum.nextRenderMode(start, true, true, false, false, false, false, true));
        }
    }

    @Test
    public void targetSessionSelectionPrefersIslandMediaAppUidAndFiltersSoundPoolAndPaused() {
        PlaybackInfo sysuiSoundPool = new PlaybackInfo(
                0, 10206, MusicSpectrum.PLAYER_STATE_STARTED, MusicSpectrum.PLAYER_TYPE_SOUNDPOOL,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, false, 0, false);
        PlaybackInfo pausedYoutube = new PlaybackInfo(
                88, 10240, 3, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);
        PlaybackInfo activeMutedBackgroundVideo = new PlaybackInfo(
                99, 10240, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, true, 16, false);
        PlaybackInfo activeSpotify = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);

        List<PlaybackInfo> list = List.of(sysuiSoundPool, pausedYoutube, activeMutedBackgroundVideo, activeSpotify);

        // When MediaBridge reports Spotify UID 10250, pick Spotify (145) and NOT muted YouTube (99)
        PlaybackInfo matchedSpotify = MusicSpectrum.selectTargetPlayback(list, 10250);
        assertNotNull(matchedSpotify);
        assertEquals(145, matchedSpotify.sessionId);
        assertFalse(matchedSpotify.isEffectivelyMuted());
        assertEquals(145, MusicSpectrum.selectTargetSessionId(list, 10250));

        // When MediaBridge reports YouTube UID 10240 (muted in SoundAssistant), pick 99 so mute is detected!
        PlaybackInfo matchedYoutube = MusicSpectrum.selectTargetPlayback(list, 10240);
        assertNotNull(matchedYoutube);
        assertEquals(99, matchedYoutube.sessionId);
        assertTrue(matchedYoutube.isEffectivelyMuted());

        // When no preferred UID is known (-1), prefer unmuted active USAGE_MEDIA (145)
        assertEquals(145, MusicSpectrum.selectTargetSessionId(list, -1));

        // Only SoundPool / paused tracks -> fallback to global session 0
        assertNull(MusicSpectrum.selectTargetPlayback(List.of(sysuiSoundPool, pausedYoutube), -1));
        assertEquals(0, MusicSpectrum.selectTargetSessionId(List.of(sysuiSoundPool, pausedYoutube), -1));
    }

    @Test
    public void remotePlaybackDetectionHandlesCastLocationsAndMiPlayDeviceTypes() {
        assertFalse(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, "local"));
        assertFalse(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, "headset"));
        assertFalse(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, ""));
        assertFalse(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, null));
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_REMOTE, "local"));
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, "tv"));
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL_CAST, "mi_speaker"));
    }

    @Test
    public void configureVisualizerDisablesPreEnabledAlreadyExistsHandleBeforeSetCaptureSize() {
        // Simulates Android 17 Visualizer(session) returning ALREADY_EXISTS (-2) in STATE_ENABLED (mState == 2),
        // where calling setCaptureSize() without disabling first throws IllegalStateException!
        FakeVisualizerHandle preEnabled = new FakeVisualizerHandle(0, true, false);
        AtomicBoolean serverDiedWired = new AtomicBoolean();
        Visualizer.OnDataCaptureListener noop = new Visualizer.OnDataCaptureListener() {
            @Override public void onWaveFormDataCapture(Visualizer v, byte[] w, int sr) { }
            @Override public void onFftDataCapture(Visualizer v, byte[] f, int sr) { }
        };

        boolean ok = MusicSpectrum.configureVisualizer(preEnabled, noop, () -> serverDiedWired.set(true));
        assertTrue("Expected configureVisualizer to disable pre-enabled handle before setCaptureSize", ok);
        assertEquals(1, preEnabled.disableCalls);
        assertEquals(1, preEnabled.enableCalls);
        assertEquals(1024, preEnabled.captureSize);
        assertEquals(Visualizer.SCALING_MODE_NORMALIZED, preEnabled.scalingMode);
        assertEquals(Visualizer.MEASUREMENT_MODE_PEAK_RMS, preEnabled.measurementMode);
        assertNotNull(preEnabled.serverDiedListener);
        preEnabled.serverDiedListener.run();
        assertTrue(serverDiedWired.get());
    }

    @Test
    public void openVisualizerFallsBackFromDedicatedSessionToGlobalAndNeverLeaksOrPingPongs() {
        List<Integer> triedSessions = new ArrayList<>();
        List<FakeVisualizerHandle> created = new ArrayList<>();
        Visualizer.OnDataCaptureListener noop = new Visualizer.OnDataCaptureListener() {
            @Override public void onWaveFormDataCapture(Visualizer v, byte[] w, int sr) { }
            @Override public void onFftDataCapture(Visualizer v, byte[] f, int sr) { }
        };

        // Dedicated session 145 fails on setEnabled(true); global session 0 succeeds.
        MusicSpectrum.VisualizerFactory factory = sessionId -> {
            triedSessions.add(sessionId);
            FakeVisualizerHandle h = new FakeVisualizerHandle(sessionId, false, sessionId == 145);
            created.add(h);
            return h;
        };

        OpenResult res = MusicSpectrum.openVisualizerWithFallback(factory, 145, -1, noop, null);
        assertNotNull(res);
        assertEquals(0, res.boundSessionId);
        assertTrue(res.fellBackToGlobal);
        assertEquals(List.of(145, 0), triedSessions);
        assertTrue("Failed session 145 handle must be released to prevent AudioEffect leaks", created.get(0).released);
        assertFalse(created.get(1).released);

        // Subsequent open with failedSessionId=145 skips 145 directly -> no ping-pong!
        triedSessions.clear();
        OpenResult res2 = MusicSpectrum.openVisualizerWithFallback(factory, 145, 145, noop, null);
        assertNotNull(res2);
        assertEquals(0, res2.boundSessionId);
        assertEquals(List.of(0), triedSessions);

        // Both dedicated and global fail -> returns null and releases all handles
        AtomicInteger totalReleased = new AtomicInteger();
        MusicSpectrum.VisualizerFactory alwaysFail = sessionId -> {
            FakeVisualizerHandle h = new FakeVisualizerHandle(sessionId, false, true) {
                @Override public void release() {
                    super.release();
                    totalReleased.incrementAndGet();
                }
            };
            return h;
        };
        assertNull(MusicSpectrum.openVisualizerWithFallback(alwaysFail, 200, -1, noop, null));
        assertEquals(2, totalReleased.get());

        // Server-died exponential backoff progression
        assertEquals(1_000L, MusicSpectrum.serverDiedBackoffMs(0));
        assertEquals(3_000L, MusicSpectrum.serverDiedBackoffMs(1));
        assertEquals(10_000L, MusicSpectrum.serverDiedBackoffMs(2));
        assertEquals(10_000L, MusicSpectrum.serverDiedBackoffMs(9));
    }

    @Test
    public void analyseFftRmsGatesQuietAgcNoiseAndSuppressesSingleBinTrebleSpikes() {
        byte[] fft = new byte[1024]; // 512 bins @ 48 kHz (46.875 Hz/bin)
        // Put realistic bass energy across bins 1..4
        for (int k = 1; k < 5; k++) {
            fft[2 * k] = 60;
            fft[2 * k + 1] = 20;
        }
        // Put a single-bin noise spike in the 213-bin treble band (bin 120)
        fft[2 * 120] = 35;

        float[] out = new float[4];
        float[] adaptive = new float[4];

        // 1. PEAK_RMS below silence gate (-6500 mB < -5800 mB): must zero all 4 bands despite AGC FFT!
        MusicSpectrum.analyseFftRms(fft, 48_000_000, -6_500, true, adaptive, out);
        for (int i = 0; i < 4; i++) {
            assertEquals("Expected zero level below RMS silence gate for band " + i, 0f, out[i], 0.0001f);
        }

        // 2. Normal playback (-1500 mB): bass is strong while single-bin treble spike stays subdued
        MusicSpectrum.analyseFftRms(fft, 48_000_000, -1_500, true, adaptive, out);
        assertTrue("Expected strong bass > 0.6, got " + out[0], out[0] > 0.6f);
        assertTrue("Expected single-bin treble spike damped < 0.45, got " + out[3], out[3] < 0.45f);
        for (float v : out) {
            assertTrue(v >= 0f && v <= 1f);
        }

        // 3. Soft knee (-5000 mB) scales down smoothly compared to -1500 mB
        float[] softOut = new float[4];
        MusicSpectrum.analyseFftRms(fft, 48_000_000, -5_000, true, null, softOut);
        float[] fullOut = new float[4];
        MusicSpectrum.analyseFftRms(fft, 48_000_000, -1_500, true, null, fullOut);
        assertTrue("Expected soft-knee bass between 0 and full", softOut[0] > 0f && softOut[0] < fullOut[0]);
    }

    @Test
    public void exponentialSmoothingIsFrameRateIndependentAcross30_60_120Hz() {
        float at30Hz = MusicSpectrum.stepSmoothedLevel(0.12f, 0.90f, 32L);
        float at60Hz = 0.12f;
        for (int i = 0; i < 2; i++) at60Hz = MusicSpectrum.stepSmoothedLevel(at60Hz, 0.90f, 16L);
        float at120Hz = 0.12f;
        for (int i = 0; i < 4; i++) at120Hz = MusicSpectrum.stepSmoothedLevel(at120Hz, 0.90f, 8L);

        assertEquals(at30Hz, at60Hz, 0.002f);
        assertEquals(at30Hz, at120Hz, 0.002f);

        // Decay is slower than attack for smooth musical falloff
        float attackDelta = MusicSpectrum.stepSmoothedLevel(0.12f, 1.0f, 32L) - 0.12f;
        float decayDelta = 1.0f - MusicSpectrum.stepSmoothedLevel(1.0f, 0.12f, 32L);
        assertTrue("Expected faster attack than decay", attackDelta > decayDelta);
    }

    @Test
    public void stoppedEngineKeepsOwnedBarsParkedAndResumeUnmuteSuppressesLottieFlash() {
        // Screen-off / host-hidden STOPPED while playing & unmuted must NEVER flash FALLBACK_NATIVE.
        assertEquals(RenderMode.LIVE_BARS,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_BARS, true, EngineState.STOPPED, false, false));
        assertEquals(RenderMode.LIVE_SILENT_HOLD,
                MusicSpectrum.computeRenderMode(RenderMode.LIVE_SILENT_HOLD, true, EngineState.STOPPED, false, false));
        assertEquals(RenderMode.IDLE_PAUSED,
                MusicSpectrum.computeRenderMode(RenderMode.IDLE_PAUSED, true, EngineState.STOPPED, false, false));
        assertEquals(RenderMode.MUTED_IDLE,
                MusicSpectrum.computeRenderMode(RenderMode.MUTED_IDLE, true, EngineState.STOPPED, false, false));

        // PROBING suppresses native 5-bar Lottie only when resuming/unmuting from owned bars.
        assertTrue(MusicSpectrum.shouldSuppressWave(RenderMode.PROBING, true));
        assertFalse(MusicSpectrum.shouldSuppressWave(RenderMode.PROBING, false));
        assertFalse(MusicSpectrum.shouldSuppressWave(RenderMode.FALLBACK_NATIVE, true));
        assertTrue(MusicSpectrum.shouldSuppressWave(RenderMode.IDLE_PAUSED, false));
        assertTrue(MusicSpectrum.shouldSuppressWave(RenderMode.MUTED_IDLE, false));
    }

    @Test
    public void remotePlaybackDoesNotMisclassifyBluetoothOrUsbDacAsRemoteCast() {
        for (String localRoute : new String[]{
                "bluetooth", "bt", "bt_a2dp", "a2dp", "ble", "le_audio",
                "usb", "usb_dac", "usb_headset", "usb_device",
                "wired", "wired_headset", "headphones", "earphones",
                "speaker", "phone", "tablet", "car", "hearing_aid", "unknown"}) {
            assertFalse("Local route must not be treated as remote cast: " + localRoute,
                    MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, localRoute));
        }
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, "tv"));
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, "mi_speaker"));
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_LOCAL, "chromecast"));
        assertTrue(MusicSpectrum.isRemotePlayback(MusicSpectrum.PLAYBACK_LOCATION_REMOTE, "bluetooth"));
    }

    @Test
    public void captureRateSanitizeColorCrossAppMuteAndSessionZeroRmsGate() {
        // Low HAL maxRate < 10_000 must never be exceeded (prevents ERROR_BAD_VALUE).
        assertEquals(8_000, MusicSpectrum.computeCaptureRate(8_000));
        assertEquals(20_000, MusicSpectrum.computeCaptureRate(20_000));
        assertEquals(20_000, MusicSpectrum.computeCaptureRate(40_000));
        assertEquals(10_000, MusicSpectrum.computeCaptureRate(0));

        // Album-art color sanitization: restore missing alpha, lift near-black on black island pill.
        assertEquals(0xFFFFFFFF, MusicSpectrum.sanitizeBarColor(0));
        assertEquals(0xFFFFFFFF, MusicSpectrum.sanitizeBarColor(0xFF000000));
        assertEquals(0xFFFFFFFF, MusicSpectrum.sanitizeBarColor(0xFF080808));
        assertEquals(0xFFFF8040, MusicSpectrum.sanitizeBarColor(0x00FF8040));
        assertEquals(0xFFFF8040, MusicSpectrum.sanitizeBarColor(0xFFFF8040));

        // Cross-app mute guard: another app's muted playback must not mute active Spotify UID.
        PlaybackInfo mutedOtherApp = new PlaybackInfo(
                99, 10240, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, true, 16, false);
        assertFalse(MusicSpectrum.isEffectivelyMuted(80, false, false, mutedOtherApp, 10250));
        assertTrue(MusicSpectrum.isEffectivelyMuted(80, false, false, mutedOtherApp, 10240));

        // Post-volume session 0 uses lower silence gate (-6800 / -7200 mB) so quiet volume stays alive.
        assertEquals(MusicSpectrum.RMS_SILENCE_GATE_MB, MusicSpectrum.rmsSilenceGateMb(145, 2, 15));
        assertTrue(MusicSpectrum.rmsSilenceGateMb(0, 10, 15) <= MusicSpectrum.SESSION_ZERO_RMS_SILENCE_GATE_MB);
        assertTrue(MusicSpectrum.rmsSilenceGateMb(0, 2, 15) < MusicSpectrum.SESSION_ZERO_RMS_SILENCE_GATE_MB);
        byte[] fft = liveBassFft();
        float[] out = new float[4];
        MusicSpectrum.analyseFftRms(fft, 48_000_000, -6_200, true,
                MusicSpectrum.SESSION_ZERO_RMS_SILENCE_GATE_MB,
                MusicSpectrum.SESSION_ZERO_RMS_SOFT_KNEE_END_MB, null, out);
        assertTrue("Expected session-0 signal at -6200 mB to remain alive", out[0] > 0f);
    }

    @Test
    public void engineSilentIntroReprobesFromFallbackAndBoundsSystemSoundChurn() {
        AtomicLong now = new AtomicLong(10_000L);
        List<Integer> openedSessions = new ArrayList<>();
        SpectrumEngine engine = new SpectrumEngine(sessionId -> {
            openedSessions.add(sessionId);
            return new FakeVisualizerHandle(sessionId, false, false);
        }, now::get);

        PlaybackInfo spotify = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);
        PlaybackInfo sysuiClick = new PlaybackInfo(
                0, 10206, MusicSpectrum.PLAYER_STATE_STARTED, MusicSpectrum.PLAYER_TYPE_SOUNDPOOL,
                AudioAttributes.USAGE_ASSISTANCE_SONIFICATION, false, 0, false);
        engine.setClientStateForTest(true, true, true);
        engine.setMediaForTest(new MediaSnapshot(10250, "com.spotify.music", true, false, "k1", "fp1"));
        engine.setActivePlaybacksForTest(List.of(spotify));

        // 1. Initial probe opens session 145
        engine.evaluateForTest("bind", true);
        assertEquals(EngineState.PROBING, engine.state());
        assertEquals(145, engine.boundSessionIdForTest());

        // 2. Silent intro: callbacks arrive with all-zero FFT -> at 1200ms watchdog extends to 1800ms
        now.addAndGet(600L);
        engine.onFftFrameForTest(new byte[1024], 48_000_000);
        now.addAndGet(600L); // 1200ms since start
        engine.onWatchdogTickForTest();
        assertEquals("Dedicated session with live silent callbacks should wait until SILENT_FALLBACK_MS",
                145, engine.boundSessionIdForTest());

        // 3. Still silent at 1800ms -> falls back to global session 0, then at +1200ms -> FALLBACK_NATIVE
        now.addAndGet(700L);
        engine.onWatchdogTickForTest();
        assertEquals(0, engine.boundSessionIdForTest());
        now.addAndGet(MusicSpectrum.GLOBAL_PROBE_MS);
        engine.onWatchdogTickForTest();
        assertEquals(EngineState.FALLBACK_NATIVE, engine.state());
        assertEquals(MusicSpectrum.SILENT_REPROBE_MS, engine.testLastFallbackReprobeDelayMs);

        // 4. System-sound onPlaybackConfigChanged 1.5s later must NOT churn Visualizer(0)!
        int opensBeforeSpam = openedSessions.size();
        for (int i = 0; i < 5; i++) {
            now.addAndGet(1_500L);
            engine.onPlaybackConfigChangedForTest(List.of(spotify, sysuiClick));
        }
        assertEquals("System sounds in FALLBACK_NATIVE must not reopen Visualizer every second",
                opensBeforeSpam, openedSessions.size());

        // 5. After SILENT_REPROBE_MS, scheduled fallback reprobe clears failedSessionId and recovers LIVE_ACTIVE!
        now.addAndGet(MusicSpectrum.SILENT_REPROBE_MS);
        engine.onFallbackReprobeTickForTest();
        assertEquals(EngineState.PROBING, engine.state());
        assertEquals(145, engine.boundSessionIdForTest());
        assertEquals(1, engine.fallbackReprobesForTest());

        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());
        assertEquals(0, engine.fallbackReprobesForTest());
    }

    @Test
    public void engineRebindsOnRouteSettleSameSessionAndTrackSwitchToSessionZero() {
        AtomicLong now = new AtomicLong(50_000L);
        List<FakeVisualizerHandle> created = new ArrayList<>();
        SpectrumEngine engine = new SpectrumEngine(sessionId -> {
            FakeVisualizerHandle h = new FakeVisualizerHandle(sessionId, false, false);
            created.add(h);
            return h;
        }, now::get);

        PlaybackInfo spotify = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);
        engine.setClientStateForTest(true, true, true);
        engine.setMediaForTest(new MediaSnapshot(10250, "com.spotify.music", true, false, "k1", "fp1"));
        engine.setActivePlaybacksForTest(List.of(spotify));
        engine.evaluateForTest("bind", true);
        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());
        assertEquals(1, created.size());
        FakeVisualizerHandle first = created.get(0);

        // BT/USB-DAC route-settle keeps SAME audioSessionId=145 -> MUST release old & rebind!
        now.addAndGet(400L);
        engine.evaluateForTest("route-settle", true);
        assertTrue("Old Visualizer must be released on route-settle", first.released);
        assertEquals(2, created.size());
        assertEquals(145, engine.boundSessionIdForTest());
        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());

        // Player switch where new player has desiredSession == 0 -> MUST rebind to session 0!
        engine.setActivePlaybacksForTest(List.of());
        engine.evaluateForTest("media-track-changed", true);
        assertTrue(created.get(1).released);
        assertEquals(3, created.size());
        assertEquals(0, engine.boundSessionIdForTest());
    }

    @Test
    public void engineBreaksOutOfStuckLiveSilentHoldAndRunsFullServerDiedBackoff() {
        AtomicLong now = new AtomicLong(100_000L);
        AtomicBoolean failOpen = new AtomicBoolean(false);
        List<FakeVisualizerHandle> created = new ArrayList<>();
        SpectrumEngine engine = new SpectrumEngine(sessionId -> {
            FakeVisualizerHandle h = new FakeVisualizerHandle(sessionId, false, failOpen.get());
            created.add(h);
            return h;
        }, now::get);

        PlaybackInfo spotify = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);
        engine.setClientStateForTest(true, true, true);
        engine.setActivePlaybacksForTest(List.of(spotify));
        engine.evaluateForTest("bind", true);
        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());

        // Enter LIVE_SILENT_HOLD after SILENT_HOLD_MS of all-zero FFT
        now.addAndGet(MusicSpectrum.SILENT_HOLD_MS + 50L);
        engine.onFftFrameForTest(new byte[1024], 48_000_000);
        assertEquals(EngineState.LIVE_SILENT_HOLD, engine.state());
        long genBeforeStuck = engine.generationForTest();

        // Continuous zero FFT past MID_SONG_SILENT_FALLBACK_MS must trigger silent-hold-rebind
        now.addAndGet(MusicSpectrum.MID_SONG_SILENT_FALLBACK_MS);
        engine.onFftFrameForTest(new byte[1024], 48_000_000);
        assertTrue("Stuck LIVE_SILENT_HOLD must rebind instead of resetting watchdog forever",
                engine.generationForTest() > genBeforeStuck);
        assertEquals(EngineState.PROBING, engine.state());

        // Live FFT recovers, then audioserver dies -> verify 1s -> 3s -> 10s backoff chain!
        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());

        failOpen.set(true);
        engine.onServerDiedForTest();
        assertEquals(EngineState.FALLBACK_NATIVE, engine.state());
        assertEquals(1_000L, engine.testLastServerDiedDelayMs);
        assertEquals(1, engine.serverDiedAttemptsForTest());

        // 1s retry fails -> schedules 3s
        now.addAndGet(1_000L);
        engine.onServerDiedRetryTickForTest();
        assertEquals(3_000L, engine.testLastServerDiedDelayMs);
        assertEquals(2, engine.serverDiedAttemptsForTest());

        // 3s retry fails -> schedules 10s
        now.addAndGet(3_000L);
        engine.onServerDiedRetryTickForTest();
        assertEquals(10_000L, engine.testLastServerDiedDelayMs);
        assertEquals(3, engine.serverDiedAttemptsForTest());

        // 10s retry succeeds in PROBING -> serverDiedAttempts must NOT reset until live FFT!
        failOpen.set(false);
        now.addAndGet(10_000L);
        engine.onServerDiedRetryTickForTest();
        assertEquals(EngineState.PROBING, engine.state());
        assertEquals(3, engine.serverDiedAttemptsForTest());

        // First live FFT resets serverDiedAttempts to 0
        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());
        assertEquals(0, engine.serverDiedAttemptsForTest());
    }

    private interface FakeServerDiedIface {
        void onServerDied();
    }

    @Test
    public void serverDiedProxyHandlesObjectMethodsAndCallbackLostReopensLiveSessionOnce() {
        AtomicBoolean diedCalled = new AtomicBoolean();
        Object proxy = MusicSpectrum.createServerDiedProxy(FakeServerDiedIface.class, () -> diedCalled.set(true));
        assertTrue(proxy.equals(proxy));
        assertFalse(proxy.equals(new Object()));
        assertEquals(System.identityHashCode(proxy), proxy.hashCode());
        assertNotNull(proxy.toString());
        ((FakeServerDiedIface) proxy).onServerDied();
        assertTrue(diedCalled.get());

        // Mid-song callback-lost retries live dedicated session 145 ONCE before blacklisting to session 0.
        AtomicLong now = new AtomicLong(200_000L);
        SpectrumEngine engine = new SpectrumEngine(
                sessionId -> new FakeVisualizerHandle(sessionId, false, false), now::get);
        PlaybackInfo spotify = new PlaybackInfo(
                145, 10250, MusicSpectrum.PLAYER_STATE_STARTED, 1, AudioAttributes.USAGE_MEDIA, false, 0, false);
        engine.setClientStateForTest(true, true, true);
        engine.setActivePlaybacksForTest(List.of(spotify));
        engine.evaluateForTest("bind", true);
        now.addAndGet(100L);
        engine.onFftFrameForTest(liveBassFft(), 48_000_000);
        assertEquals(EngineState.LIVE_ACTIVE, engine.state());
        assertEquals(145, engine.boundSessionIdForTest());

        // Callbacks disappear for NO_CALLBACK_FALLBACK_MS -> reopens session 145 itself first!
        now.addAndGet(MusicSpectrum.NO_CALLBACK_FALLBACK_MS + 50L);
        engine.onWatchdogTickForTest();
        assertEquals(EngineState.PROBING, engine.state());
        assertEquals(145, engine.boundSessionIdForTest());
        assertEquals(-1, engine.failedSessionIdForTest());
    }

    private static byte[] liveBassFft() {
        byte[] fft = new byte[1024];
        for (int k = 1; k < 5; k++) {
            fft[2 * k] = 60;
            fft[2 * k + 1] = 20;
        }
        return fft;
    }

    private static class FakeVisualizerHandle implements VisualizerHandle {
        final int sessionId;
        final boolean failEnable;
        boolean enabled;
        boolean released;
        int disableCalls;
        int enableCalls;
        int captureSize = -1;
        int scalingMode = -1;
        int measurementMode = -1;
        Runnable serverDiedListener;

        FakeVisualizerHandle(int sessionId, boolean initiallyEnabled, boolean failEnable) {
            this.sessionId = sessionId;
            this.enabled = initiallyEnabled;
            this.failEnable = failEnable;
        }

        @Override public boolean getEnabled() { return enabled; }

        @Override public int setEnabled(boolean next) {
            if (next) {
                enableCalls++;
                if (failEnable) return Visualizer.ERROR_INVALID_OPERATION;
                enabled = true;
            } else {
                disableCalls++;
                enabled = false;
            }
            return Visualizer.SUCCESS;
        }

        @Override public int[] getCaptureSizeRange() { return new int[]{128, 1024}; }

        @Override public int setCaptureSize(int size) {
            if (enabled) {
                throw new IllegalStateException("setCaptureSize() called in wrong state: 2");
            }
            this.captureSize = size;
            return Visualizer.SUCCESS;
        }

        @Override public int setScalingMode(int mode) {
            this.scalingMode = mode;
            return Visualizer.SUCCESS;
        }

        @Override public int setMeasurementMode(int mode) {
            this.measurementMode = mode;
            return Visualizer.SUCCESS;
        }

        @Override public int getMeasurementPeakRms(Visualizer.MeasurementPeakRms out) {
            return Visualizer.SUCCESS;
        }

        @Override public int getMaxCaptureRate() { return 20_000; }

        @Override public int setDataCaptureListener(Visualizer.OnDataCaptureListener l, int r, boolean w, boolean f) {
            return Visualizer.SUCCESS;
        }

        @Override public void setServerDiedListener(Runnable onServerDied) {
            this.serverDiedListener = onServerDied;
        }

        @Override public void release() {
            released = true;
            enabled = false;
        }
    }
}

package io.github.leekin2.xgoogle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

public final class GoogleTtsAuditTest {

    @Test
    public void featurePolicyAndScopesMatchGoogleTtsContract() {
        assertEquals("google_tts", FeaturePolicy.GOOGLE_TTS);
        assertFalse("google_tts must be opt-in by default", FeaturePolicy.defaultValue(FeaturePolicy.GOOGLE_TTS));

        List<String> scopes = FeatureScopes.required(FeaturePolicy.GOOGLE_TTS);
        assertTrue(scopes.contains("system"));
        assertTrue(scopes.contains(GoogleTtsHooks.SETTINGS_PACKAGE));
        assertFalse("google_tts must not request GMS", scopes.contains(TimelineHooks.GMS));
        assertFalse("google_tts must not request GSF", scopes.contains(TimelineHooks.GSF));
    }

    @Test
    public void settingsCallerIsSkippedEvenInSharedSystemUid() {
        assertFalse(GoogleTtsHooks.isSettingsCaller(null));
        assertFalse(GoogleTtsHooks.isSettingsCaller(new String[0]));
        assertFalse(GoogleTtsHooks.isSettingsCaller(new String[]{"com.miui.accessibility"}));
        assertFalse(GoogleTtsHooks.isSettingsCaller(new String[]{"com.amazon.kindle"}));

        assertTrue(GoogleTtsHooks.isSettingsCaller(new String[]{GoogleTtsHooks.SETTINGS_PACKAGE}));
        assertTrue(GoogleTtsHooks.isSettingsCaller(new String[]{
                "android", "com.miui.securitycenter", GoogleTtsHooks.SETTINGS_PACKAGE
        }));

        // Settings picker/preview must bind to whichever engine the user taps.
        assertEquals(
                GoogleTtsHooks.XIAOMI_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(
                        GoogleTtsHooks.XIAOMI_TTS_PACKAGE,
                        true,
                        new String[]{"android", GoogleTtsHooks.SETTINGS_PACKAGE},
                        true));
    }

    @Test
    public void sessionEngineRewriteRespectsToggleAvailabilityAndNullSafety() {
        String[] readerApp = new String[]{"com.dragon.read"};
        String[] miDitto = new String[]{"com.miui.accessibility"};

        // Feature OFF -> never rewrites.
        assertEquals(
                GoogleTtsHooks.XIAOMI_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(GoogleTtsHooks.XIAOMI_TTS_PACKAGE, false, readerApp, true));

        // Feature ON + Google TTS installed -> rewrites third-party and Mi Ditto requests to Google TTS.
        assertEquals(
                GoogleTtsHooks.GOOGLE_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(GoogleTtsHooks.XIAOMI_TTS_PACKAGE, true, readerApp, true));
        assertEquals(
                GoogleTtsHooks.GOOGLE_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(GoogleTtsHooks.BAIDU_TTS_PACKAGE, true, miDitto, true));
        assertEquals(
                GoogleTtsHooks.GOOGLE_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(GoogleTtsHooks.GOOGLE_TTS_PACKAGE, true, readerApp, true));

        // Explicit third-party TTS engines (eSpeak, Sherpa-ONNX, Samsung) must NOT be overridden.
        assertEquals(
                "com.reecedunn.espeak",
                GoogleTtsHooks.resolveSessionEngine("com.reecedunn.espeak", true, readerApp, true));
        assertEquals(
                "com.k2fsa.sherpa.onnx.tts.engine",
                GoogleTtsHooks.resolveSessionEngine("com.k2fsa.sherpa.onnx.tts.engine", true, readerApp, true));
        assertEquals(
                "com.samsung.SMT",
                GoogleTtsHooks.resolveSessionEngine("com.samsung.SMT", true, readerApp, true));

        // Google TTS missing/disabled -> keep original engine so TTS never breaks.
        assertEquals(
                GoogleTtsHooks.XIAOMI_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(GoogleTtsHooks.XIAOMI_TTS_PACKAGE, true, readerApp, false));

        // Null/empty engine -> preserve stock error path.
        assertNull(GoogleTtsHooks.resolveSessionEngine(null, true, readerApp, true));
        assertEquals("", GoogleTtsHooks.resolveSessionEngine("", true, readerApp, true));

        // Null caller packages (fallback when PM returns null) -> still safely rewrites if Google TTS is available.
        assertEquals(
                GoogleTtsHooks.GOOGLE_TTS_PACKAGE,
                GoogleTtsHooks.resolveSessionEngine(GoogleTtsHooks.XIAOMI_TTS_PACKAGE, true, null, true));
    }

    @Test
    public void defaultSynthOtaRestorePreservesIntentionalThirdPartyEngines() {
        // Blank or ROM-reset values should be restored to Google TTS.
        assertTrue(GoogleTtsHooks.shouldRestoreDefaultSynth(null));
        assertTrue(GoogleTtsHooks.shouldRestoreDefaultSynth(""));
        assertTrue(GoogleTtsHooks.shouldRestoreDefaultSynth("   "));
        assertTrue(GoogleTtsHooks.shouldRestoreDefaultSynth(GoogleTtsHooks.XIAOMI_TTS_PACKAGE));
        assertTrue(GoogleTtsHooks.shouldRestoreDefaultSynth(GoogleTtsHooks.BAIDU_TTS_PACKAGE));

        // Already Google TTS -> no unnecessary Settings write.
        assertFalse(GoogleTtsHooks.shouldRestoreDefaultSynth(GoogleTtsHooks.GOOGLE_TTS_PACKAGE));

        // Explicit user-chosen third-party TTS engines must be preserved.
        assertFalse(GoogleTtsHooks.shouldRestoreDefaultSynth("com.reecedunn.espeak"));
        assertFalse(GoogleTtsHooks.shouldRestoreDefaultSynth("com.k2fsa.sherpa.onnx.tts.engine"));
        assertFalse(GoogleTtsHooks.shouldRestoreDefaultSynth("com.samsung.SMT"));
    }

    @Test
    public void ttsEnginesInjectorRecommendationPrefersGoogleAndClearsRomHardcode() {
        // Feature OFF -> stock recommendation passes through.
        assertEquals(
                GoogleTtsHooks.XIAOMI_TTS_PACKAGE,
                GoogleTtsHooks.resolveRecommendedEngine(false, true, GoogleTtsHooks.XIAOMI_TTS_PACKAGE));
        assertEquals(
                GoogleTtsHooks.BAIDU_TTS_PACKAGE,
                GoogleTtsHooks.resolveRecommendedEngine(false, false, GoogleTtsHooks.BAIDU_TTS_PACKAGE));

        // Feature ON + Google TTS installed -> always recommends Google TTS.
        assertEquals(
                GoogleTtsHooks.GOOGLE_TTS_PACKAGE,
                GoogleTtsHooks.resolveRecommendedEngine(true, true, GoogleTtsHooks.XIAOMI_TTS_PACKAGE));
        assertEquals(
                GoogleTtsHooks.GOOGLE_TTS_PACKAGE,
                GoogleTtsHooks.resolveRecommendedEngine(true, true, null));

        // Feature ON + Google TTS NOT installed -> clear hardcoded Xiaomi/Baidu so AOSP ranking runs.
        assertNull(GoogleTtsHooks.resolveRecommendedEngine(true, false, GoogleTtsHooks.XIAOMI_TTS_PACKAGE));
        assertNull(GoogleTtsHooks.resolveRecommendedEngine(true, false, GoogleTtsHooks.BAIDU_TTS_PACKAGE));
        assertNull(GoogleTtsHooks.resolveRecommendedEngine(true, false, null));
        assertEquals(
                "com.example.tts",
                GoogleTtsHooks.resolveRecommendedEngine(true, false, "com.example.tts"));
    }

    @Test
    public void uidToUserIdAndCacheThrottlingHandleEdgeCases() {
        assertEquals(0, GoogleTtsHooks.userIdForUid(1000));
        assertEquals(0, GoogleTtsHooks.userIdForUid(10138));
        assertEquals(10, GoogleTtsHooks.userIdForUid(1_010_138));
        assertEquals(999, GoogleTtsHooks.userIdForUid(99_910_138));
        assertEquals(0, GoogleTtsHooks.userIdForUid(-1));

        assertTrue(GoogleTtsHooks.isAvailabilityCacheFresh(1_000L, 1_000L));
        assertTrue(GoogleTtsHooks.isAvailabilityCacheFresh(1_000L, 1_000L + GoogleTtsHooks.AVAILABILITY_CACHE_TTL_MS - 1L));
        assertFalse(GoogleTtsHooks.isAvailabilityCacheFresh(1_000L, 1_000L + GoogleTtsHooks.AVAILABILITY_CACHE_TTL_MS));
        assertFalse(GoogleTtsHooks.isAvailabilityCacheFresh(5_000L, 4_999L));

        assertTrue(GoogleTtsHooks.shouldRunRestoreCheck(null, 1_000L));
        assertFalse(GoogleTtsHooks.shouldRunRestoreCheck(1_000L, 1_000L + GoogleTtsHooks.RESTORE_CHECK_INTERVAL_MS - 1L));
        assertTrue(GoogleTtsHooks.shouldRunRestoreCheck(1_000L, 1_000L + GoogleTtsHooks.RESTORE_CHECK_INTERVAL_MS));
        assertTrue(GoogleTtsHooks.shouldRunRestoreCheck(5_000L, 4_999L));
    }
}

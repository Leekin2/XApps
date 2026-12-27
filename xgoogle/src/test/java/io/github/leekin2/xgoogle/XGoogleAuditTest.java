package io.github.leekin2.xgoogle;

import static org.junit.Assert.assertArrayEquals;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;
import static org.junit.Assert.fail;

import android.content.SharedPreferences;
import java.io.IOException;
import java.nio.ByteBuffer;
import java.nio.ByteOrder;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.zip.CRC32;
import org.junit.After;
import org.junit.Test;

public final class XGoogleAuditTest {

    @After
    public void tearDown() {
        FeatureConfig.attach(null);
    }

    @Test
    public void featurePolicyAndConfigHandleTypesAndCompanionGate() {
        assertTrue(FeaturePolicy.defaultValue(FeaturePolicy.NAVIGATION));
        assertTrue(FeaturePolicy.defaultValue(FeaturePolicy.POWER_KEY));
        assertTrue(FeaturePolicy.defaultValue(FeaturePolicy.LENS));
        assertFalse(FeaturePolicy.defaultValue(FeaturePolicy.HEY_GOOGLE));
        assertFalse(FeaturePolicy.defaultValue(FeaturePolicy.WALLET));
        assertFalse(FeaturePolicy.defaultValue(FeaturePolicy.TIMELINE));
        assertFalse(FeaturePolicy.defaultValue(FeaturePolicy.GOOGLE_TTS));
        assertFalse(FeaturePolicy.defaultValue(FeaturePolicy.LIVE_CAPTION));

        // Hey Google requires companionReady even when requested.
        assertFalse(FeaturePolicy.effective(FeaturePolicy.HEY_GOOGLE, true, false));
        assertTrue(FeaturePolicy.effective(FeaturePolicy.HEY_GOOGLE, true, true));
        assertFalse(FeaturePolicy.effective(FeaturePolicy.HEY_GOOGLE, false, true));

        // Corrupted preference types must fall back to defaults instead of throwing ClassCastException.
        FeatureConfig.attach(new ThrowingPrefs());
        assertTrue(FeatureConfig.enabled(FeaturePolicy.NAVIGATION));
        assertFalse(FeatureConfig.enabled(FeaturePolicy.HEY_GOOGLE));
        assertFalse(FeatureConfig.enabled(FeaturePolicy.WALLET));
    }

    @Test
    public void featureScopesIsolateIntegrityAndPaymentPackages() {
        List<String> timeline = FeatureScopes.required(FeaturePolicy.TIMELINE);
        assertTrue(timeline.contains(TimelineHooks.GMS));
        assertTrue(timeline.contains(TimelineHooks.GSF));
        assertTrue(timeline.contains(TimelineHooks.MAPS));

        for (String other : List.of(
                FeaturePolicy.NAVIGATION, FeaturePolicy.HEY_GOOGLE, FeaturePolicy.WALLET,
                FeaturePolicy.PASSKEY, FeaturePolicy.LENS, FeaturePolicy.LIVE_TRANSLATE,
                FeaturePolicy.LOCATION, FeaturePolicy.GOOGLE_TTS, FeaturePolicy.LIVE_CAPTION, FeaturePolicy.PHOTOS_UNLIMITED)) {
            List<String> scopes = FeatureScopes.required(other);
            assertFalse(other + " must not request GMS", scopes.contains(TimelineHooks.GMS));
            assertFalse(other + " must not request GSF", scopes.contains(TimelineHooks.GSF));
        }
        assertTrue(FeatureScopes.required(FeaturePolicy.WALLET).contains(WalletPowerPolicy.WALLET_PACKAGE));
        assertTrue(FeatureScopes.required(FeaturePolicy.CAMERA_LENS).contains("com.android.camera"));
        assertTrue(FeatureScopes.required(FeaturePolicy.QUICK_ENTRIES).contains("com.google.android.googlequicksearchbox"));
        assertTrue(FeatureScopes.required(FeaturePolicy.POWER_KEY).contains("com.google.android.googlequicksearchbox"));
        assertTrue(FeatureScopes.required(FeaturePolicy.NAVIGATION).contains("com.android.settings"));
        assertEquals(List.of(FeatureScopes.SYSTEM, "com.android.settings"),
                FeatureScopes.required(FeaturePolicy.GOOGLE_TTS));
        assertEquals(List.of(FeatureScopes.SYSTEM),
                FeatureScopes.required(FeaturePolicy.LIVE_CAPTION));
    }

    @Test
    public void doubleTapScopesRequestHookableLauncherOnlyWithoutXiaoAi() {
        assertTrue(FeatureScopes.doubleTapScopes(true, pkg -> true).isEmpty());
        assertEquals(List.of("com.miui.home"),
                FeatureScopes.doubleTapScopes(false, pkg -> true));
        assertTrue(FeatureScopes.doubleTapScopes(false, pkg -> false).isEmpty());
        assertEquals(List.of("com.mi.android.globallauncher"),
                FeatureScopes.doubleTapScopes(false, "com.mi.android.globallauncher"::equals));
    }

    @Test
    public void rootShellExtractAfterReadyHandlesLfCrlfAndNoise() {
        assertEquals("READY 150 mounted\n", RootShell.extractAfterReady("__XGOOGLE_ROOT_READY__\nREADY 150 mounted\n"));
        assertEquals("ok\r\n", RootShell.extractAfterReady("warning: something\r\n__XGOOGLE_ROOT_READY__\r\nok\r\n"));
        assertEquals("", RootShell.extractAfterReady("__XGOOGLE_ROOT_READY__\n"));
        assertNull(RootShell.extractAfterReady(null));
        assertNull(RootShell.extractAfterReady("Permission denied\n"));
        assertNull(RootShell.extractAfterReady("__XGOOGLE_ROOT_READY__"));
        assertNull(RootShell.extractAfterReady("__XGOOGLE_ROOT_READY__extra\n"));
    }

    @Test
    public void scopeRestartBuildsSafeCommandAndRejectsInvalidPackages() throws Exception {
        String cmd = ScopeRestart.command(
                Arrays.asList(null, "system", "android", BuildConfig.APPLICATION_ID,
                        "com.android.systemui", "com.google.android.googlequicksearchbox", "com.android.settings"),
                0);
        assertTrue(cmd.contains("pidof 'com.android.systemui'"));
        assertTrue(cmd.contains("'com.google.android.googlequicksearchbox:interactor'"));
        assertTrue(cmd.contains("am force-stop --user 0 'com.android.settings'"));
        assertFalse(cmd.contains(BuildConfig.APPLICATION_ID));
        assertFalse(cmd.contains("'system'"));

        try {
            ScopeRestart.command(null, 0);
            fail("Expected IOException for null package list");
        } catch (IOException expected) { }

        try {
            ScopeRestart.command(List.of("system", "android"), 0);
            fail("Expected IOException when no app scopes exist");
        } catch (IOException expected) { }

        try {
            ScopeRestart.command(List.of("com.example; rm -rf /"), 0);
            fail("Expected IOException for shell metacharacters");
        } catch (IOException expected) { }
    }

    @Test
    public void gcj02ShiftsMainlandOnlyAndSkipsSarAndNonFinite() {
        // Beijing (mainland China) -> shifted
        assertTrue(Gcj02.applies(39.9042, 116.4074));
        double[] beijing = Gcj02.shift(39.9042, 116.4074);
        assertTrue(Math.abs(beijing[0] - 39.9042) > 0.0005);
        assertTrue(Math.abs(beijing[1] - 116.4074) > 0.0005);

        // Hong Kong, Macao, Taiwan -> unshifted WGS-84
        assertFalse(Gcj02.applies(22.3193, 114.1694));
        assertFalse(Gcj02.applies(22.1987, 113.5439));
        assertFalse(Gcj02.applies(25.0330, 121.5654));

        // Outside China (Istanbul, NYC) -> unshifted
        assertFalse(Gcj02.applies(41.0082, 28.9784));
        assertArrayEquals(new double[]{40.7128, -74.0060}, Gcj02.shift(40.7128, -74.0060), 0.0);

        // Non-finite coordinates must pass through safely
        double[] nan = Gcj02.shift(Double.NaN, 116.4074);
        assertTrue(Double.isNaN(nan[0]));
        assertEquals(116.4074, nan[1], 0.0);
    }

    @Test
    public void timelineCarrierPropertiesMatchValidSlotsOnly() {
        assertEquals("310030", TimelineHooks.carrierProperty("gsm.operator.numeric"));
        assertEquals("310030", TimelineHooks.carrierProperty("gsm.sim.operator.numeric.0"));
        assertEquals("310030", TimelineHooks.carrierProperty("gsm.operator.numeric,1"));
        assertEquals("us", TimelineHooks.carrierProperty("gsm.operator.iso-country"));
        assertEquals("us", TimelineHooks.carrierProperty("gsm.sim.operator.iso-country.1"));

        assertNull(TimelineHooks.carrierProperty(null));
        assertNull(TimelineHooks.carrierProperty("ro.product.model"));
        assertNull(TimelineHooks.carrierProperty("gsm.operator.numeric."));
        assertNull(TimelineHooks.carrierProperty("gsm.operator.numeric.a"));
        assertNull(TimelineHooks.carrierProperty("gsm.operator.numeric_0"));
    }

    @Test
    public void updateCheckerValidatesSemVerAndReleaseUrls() {
        assertTrue(UpdateChecker.isNewer("1.0.11", "1.0.10"));
        assertTrue(UpdateChecker.isNewer("v1.2.10", "1.2.9"));
        assertTrue(UpdateChecker.isNewer("1.0.10", "1.0.10-beta2"));
        assertTrue(UpdateChecker.isNewer("1.0.10-beta10", "1.0.10-beta2"));
        assertFalse(UpdateChecker.isNewer("1.0.10", "1.0.10"));
        assertFalse(UpdateChecker.isNewer("1.0.10+build5", "1.0.10"));
        assertFalse(UpdateChecker.isNewer("1.0.9", "1.0.10"));
        assertFalse(UpdateChecker.isNewer(null, "1.0.10"));

        assertTrue(UpdateChecker.isValidReleaseUrl("https://github.com/Leekin2/XApps/releases/tag/v1.0.10"));
        assertFalse(UpdateChecker.isValidReleaseUrl("http://github.com/Leekin2/XApps/releases/tag/v1.0.10"));
        assertFalse(UpdateChecker.isValidReleaseUrl("https://evil.com/Leekin2/XApps/releases/tag/v1.0.10"));
        assertFalse(UpdateChecker.isValidReleaseUrl("https://github.com/Leekin2/XApps/releases/../../other"));
        assertFalse(UpdateChecker.isValidReleaseUrl("https://user@github.com/Leekin2/XApps/releases/latest"));
        assertFalse(UpdateChecker.isValidReleaseUrl("https://github.com:443/Leekin2/XApps/releases/latest"));
    }

    @Test
    public void updateCheckerParsesManifestAndComparesBuildNumbers() throws Exception {
        UpdateChecker.Release good = UpdateChecker.parseManifest(
                "{\"version\":\"1.0.11\",\"versionCode\":153,\"zipUrl\":\"https://evil.example/a.zip\",\"changelog\":\"notes\"}");
        assertEquals("1.0.11", good.version());
        assertEquals(153L, good.versionCode());
        assertEquals(UpdateChecker.RELEASES, good.url());
        assertEquals("1.0.11 (153)", UpdateChecker.displayVersion(good.version(), good.versionCode()));
        assertEquals("1.0.11", UpdateChecker.displayVersion("1.0.11", 0L));

        for (String bad : List.of(
                "{\"version\":\"1.0.11\"}",
                "{\"version\":\"1.0.11\",\"versionCode\":0}",
                "{\"version\":\"1.0.11\",\"versionCode\":-5}",
                "{\"version\":\"1.0.11\",\"versionCode\":\"153\"}",
                "{\"version\":\"1.0.11\",\"versionCode\":153.5}",
                "{\"version\":\"\",\"versionCode\":153}",
                "{\"version\":\"   \",\"versionCode\":153}",
                "{\"versionCode\":153}",
                "not json at all",
                "")) {
            try {
                UpdateChecker.parseManifest(bad);
                fail("Expected IOException for manifest: " + bad);
            } catch (IOException expected) { }
        }
        try {
            UpdateChecker.parseManifest(null);
            fail("Expected IOException for null manifest");
        } catch (IOException expected) { }

        // Build number comparison wins when versionCode > 0.
        assertTrue(UpdateChecker.isNewer(new UpdateChecker.Release("1.0.10", 153L, UpdateChecker.RELEASES), "1.0.10", 152L));
        assertFalse(UpdateChecker.isNewer(new UpdateChecker.Release("1.0.10", 152L, UpdateChecker.RELEASES), "1.0.10", 152L));
        assertFalse(UpdateChecker.isNewer(new UpdateChecker.Release("1.0.11", 152L, UpdateChecker.RELEASES), "1.0.10", 152L));
        assertFalse(UpdateChecker.isNewer(new UpdateChecker.Release("2.0.0", 151L, UpdateChecker.RELEASES), "1.0.10", 152L));
        // Unknown build number (0) falls back to SemVer name comparison.
        assertTrue(UpdateChecker.isNewer(new UpdateChecker.Release("1.0.11", 0L, UpdateChecker.RELEASES), "1.0.10", 152L));
        assertFalse(UpdateChecker.isNewer(new UpdateChecker.Release("1.0.10", 0L, UpdateChecker.RELEASES), "1.0.10", 152L));
        assertFalse(UpdateChecker.isNewer(new UpdateChecker.Release("1.0.9", 0L, UpdateChecker.RELEASES), "1.0.10", 152L));
        assertFalse(UpdateChecker.isNewer((UpdateChecker.Release) null, "1.0.10", 152L));
    }

    @Test
    public void appDexTargetsMissFreshnessAndNeverStoresEmptyMainKey() throws Exception {
        long now = 1_750_000_000_000L;
        long dayMs = 24L * 60L * 60L * 1000L;
        assertTrue(AppDexTargets.missIsFresh(Long.toString(now), now));
        assertTrue(AppDexTargets.missIsFresh(Long.toString(now - dayMs + 1L), now));
        assertFalse(AppDexTargets.missIsFresh(Long.toString(now - dayMs), now));
        assertFalse(AppDexTargets.missIsFresh(Long.toString(now - dayMs - 1000L), now));
        assertFalse(AppDexTargets.missIsFresh(Long.toString(now + 1L), now));
        assertFalse(AppDexTargets.missIsFresh("0", now));
        assertFalse(AppDexTargets.missIsFresh("-100", now));
        assertFalse(AppDexTargets.missIsFresh("garbage", now));
        assertFalse(AppDexTargets.missIsFresh("", now));
        assertFalse(AppDexTargets.missIsFresh(null, now));

        Path tmp = Files.createTempDirectory("xapps-dex-miss-");
        try {
            Path fakeApk = tmp.resolve("base.apk");
            Files.write(fakeApk, new byte[]{1, 2, 3, 4});
            String mainKey = FeaturePolicy.LENS + ".controllers-v8";
            String missKey = mainKey + ".miss";
            long freshTime = System.currentTimeMillis();

            // Incomplete scan (e.g. unloaded split) writes neither main key nor .miss.
            Path incompleteDir = Files.createDirectory(tmp.resolve("incomplete"));
            try (AppDexTargets targets = new AppDexTargets(getClass().getClassLoader(), fakeApk.toString(), incompleteDir.toString())) {
                assertTrue(targets.recordScanResult(FeaturePolicy.LENS, mainKey, List.of(), false, freshTime).isEmpty());
            }
            assertFalse(Files.exists(incompleteDir.resolve("xgoogle_app_targets_v1.cache")));

            // Complete miss writes .miss and never stores an empty value under mainKey.
            Path completeDir = Files.createDirectory(tmp.resolve("complete"));
            try (AppDexTargets targets = new AppDexTargets(getClass().getClassLoader(), fakeApk.toString(), completeDir.toString())) {
                assertTrue(targets.recordScanResult(FeaturePolicy.LENS, mainKey, List.of(), true, freshTime).isEmpty());
            }
            Path cacheFile = completeDir.resolve("xgoogle_app_targets_v1.cache");
            assertTrue(Files.isRegularFile(cacheFile));
            java.util.Properties props = new java.util.Properties();
            try (var in = Files.newInputStream(cacheFile)) { props.load(in); }
            assertNull("Main key must never hold an empty negative cache", props.getProperty(mainKey));
            assertEquals(Long.toString(freshTime), props.getProperty(missKey));

            // Subsequent resolve() honors the fresh .miss and returns empty without opening DexKit.
            try (AppDexTargets targets = new AppDexTargets(getClass().getClassLoader(), fakeApk.toString(), completeDir.toString())) {
                assertTrue(targets.resolve(FeaturePolicy.LENS).isEmpty());
            }

            // A poisoned empty mainKey on disk is stripped while a fresh .miss still resolves cleanly.
            props.setProperty(mainKey, "");
            try (var out = Files.newOutputStream(cacheFile)) { props.store(out, "poisoned"); }
            try (AppDexTargets targets = new AppDexTargets(getClass().getClassLoader(), fakeApk.toString(), completeDir.toString())) {
                assertTrue(targets.resolve(FeaturePolicy.LENS).isEmpty());
            }
            java.util.Properties cleaned = new java.util.Properties();
            try (var in = Files.newInputStream(cacheFile)) { cleaned.load(in); }
            assertNull("Poisoned empty mainKey must be removed", cleaned.getProperty(mainKey));
            assertEquals(Long.toString(freshTime), cleaned.getProperty(missKey));
        } finally {
            try (var walk = Files.walk(tmp)) {
                walk.sorted((a, b) -> b.compareTo(a)).forEach(p -> {
                    try { Files.deleteIfExists(p); } catch (IOException ignored) { }
                });
            }
        }
    }

    @Test
    public void walletPaymentBuildsSafeRestoreCommandsAndRefusesHostileStrings() {
        assertEquals(
                "cmd role add-role-holder --user 0 android.app.role.WALLET 'com.xiaomi.wallet' 0; "
                        + "settings --user 0 put secure nfc_payment_default_component 'com.xiaomi.wallet/.Pay$Service'",
                WalletPayment.restoreCommand(
                        new WalletPayment.Previous("com.xiaomi.wallet", "com.xiaomi.wallet/.Pay$Service", true, true), 0));

        assertEquals(
                "cmd role remove-role-holder --user 10 android.app.role.WALLET 'com.google.android.gms' 0; "
                        + "settings --user 10 delete secure nfc_payment_default_component",
                WalletPayment.restoreCommand(
                        new WalletPayment.Previous(null, null, true, true), 10));

        assertEquals(
                "settings --user 0 put secure nfc_payment_default_component 'com.bank.app/com.bank.app.HceService'",
                WalletPayment.restoreCommand(
                        new WalletPayment.Previous("com.xiaomi.wallet", "com.bank.app/com.bank.app.HceService", false, true), 0));

        assertNull(WalletPayment.restoreCommand(new WalletPayment.Previous("com.xiaomi.wallet", "com.xiaomi.wallet/.Svc", false, false), 0));
        assertNull(WalletPayment.restoreCommand(null, 0));
        assertNull(WalletPayment.restoreCommand(new WalletPayment.Previous("com.xiaomi.wallet", "com.xiaomi.wallet/.Svc", true, true), -1));

        // Hostile package and component values must be refused and never interpolated.
        assertNull(WalletPayment.restoreCommand(
                new WalletPayment.Previous("com.evil; rm -rf /", "com.evil/.Svc; id", true, true), 0));
        assertNull(WalletPayment.restoreCommand(
                new WalletPayment.Previous("com.evil'$(id)", "com.evil/$(reboot)", true, true), 0));
        assertNull(WalletPayment.restoreCommand(
                new WalletPayment.Previous("com.evil/slash", "no_slash_component", true, true), 0));
        assertNull(WalletPayment.restoreCommand(
                new WalletPayment.Previous("com.evil$pkg", "com.evil/a/b", true, true), 0));
        assertNull(WalletPayment.restoreCommand(
                new WalletPayment.Previous("com.evil\nid", "/only.Class", true, true), 0));
        assertNull(WalletPayment.restoreCommand(
                new WalletPayment.Previous("com.evil space", "pkg/", true, true), 0));

        // Valid component still restores when only the role holder is hostile.
        assertEquals(
                "settings --user 0 put secure nfc_payment_default_component 'com.xiaomi.wallet/.Svc'",
                WalletPayment.restoreCommand(
                        new WalletPayment.Previous("com.evil;id", "com.xiaomi.wallet/.Svc", true, true), 0));
    }

    @Test
    public void walletPowerPolicyAndGoogleRestoreAccessEnforceBoundaries() throws Exception {
        assertTrue(WalletPowerPolicy.isQuickDrawPreview(
                WalletPowerPolicy.QUICKDRAW_ACTIVITY, WalletPowerPolicy.QUICKDRAW_ACTION));
        assertFalse(WalletPowerPolicy.isQuickDrawPreview("other.Activity", WalletPowerPolicy.QUICKDRAW_ACTION));
        assertTrue(WalletPowerPolicy.isGooglePayment("com.google.android.gms/.tapandpay.hce.service.TpHceService"));
        assertFalse(WalletPowerPolicy.isGooglePayment("com.xiaomi.wallet/.Service"));
        assertFalse(WalletPowerPolicy.isGooglePayment(null));

        AtomicInteger grants = new AtomicInteger();
        AtomicBoolean granted = new AtomicBoolean(true);
        GoogleRestoreAccess.prepare(granted::get, grants::incrementAndGet);
        assertEquals(0, grants.get());

        granted.set(false);
        GoogleRestoreAccess.prepare(granted::get, () -> {
            grants.incrementAndGet();
            granted.set(true);
        });
        assertEquals(1, grants.get());

        granted.set(false);
        try {
            GoogleRestoreAccess.prepare(granted::get, grants::incrementAndGet);
            fail("Expected MissingPermission when permission stays ungranted");
        } catch (GoogleRestoreAccess.MissingPermission expected) { }
    }

    @Test
    public void signalModelAdapterRewritesLegacyOpsAndUpdatesCrc32() throws Exception {
        try {
            SignalModelAdapter.adapt(null);
            fail("Expected IllegalArgumentException for null");
        } catch (IllegalArgumentException expected) { }

        byte[] badMagic = new byte[32];
        try {
            SignalModelAdapter.adapt(badMagic);
            fail("Expected IllegalArgumentException for non-TFL3");
        } catch (IllegalArgumentException expected) { }

        byte[] legacy = buildMinimalTfl3Model(new String[]{"Framer", "Pcan", "CustomKeep"});
        byte[] adapted = SignalModelAdapter.adapt(legacy);
        assertNotNull(adapted);
        assertTrue(adapted.length > legacy.length);

        String ascii = new String(adapted, StandardCharsets.US_ASCII);
        assertTrue(ascii.contains("SignalFramer"));
        assertTrue(ascii.contains("SignalPCAN"));
        assertTrue(ascii.contains("CustomKeep"));

        // Verify trailing little-endian CRC32 on adapted buffer.
        CRC32 crc = new CRC32();
        crc.update(adapted, 0, adapted.length - 4);
        int expectedCrc = (int) crc.getValue();
        int actualCrc = ByteBuffer.wrap(adapted).order(ByteOrder.LITTLE_ENDIAN).getInt(adapted.length - 4);
        assertEquals(expectedCrc, actualCrc);

        // Already-adapted model passes through unchanged.
        byte[] alreadySignal = buildMinimalTfl3Model(new String[]{"SignalFramer", "SignalPCAN"});
        byte[] passthrough = SignalModelAdapter.adapt(alreadySignal);
        assertArrayEquals(alreadySignal, passthrough);
    }

    @Test
    public void moduleStatusRegexMatchesSystemFlagWithoutInvalidBracketEscapes() throws Exception {
        Path statusSh = Path.of("..", "module", "status.sh");
        if (!Files.isRegularFile(statusSh)) statusSh = Path.of("module", "status.sh");
        assertTrue("module/status.sh must exist", Files.isRegularFile(statusSh));
        byte[] raw = Files.readAllBytes(statusSh);
        for (byte b : raw) assertFalse("module/status.sh must use strict LF", b == '\r');
        String script = new String(raw, StandardCharsets.UTF_8);
        assertFalse("Must not escape ] inside POSIX bracket expression", script.contains("[[:space:]\\]]"));
        assertFalse("Must not escape [ inside POSIX bracket expression", script.contains("[[:space:]\\[]"));
        Matcher m = Pattern.compile("grep -Eq '([^']+)'").matcher(script);
        assertTrue("Expected SYSTEM grep -Eq in status.sh", m.find());
        String ere = m.group(1).replace("[[:space:]]", "\\s");
        Pattern pattern = Pattern.compile(ere);
        assertTrue(pattern.matcher("    flags=[ SYSTEM HAS_CODE UPDATED_SYSTEM_APP ]").find());
        assertTrue(pattern.matcher("    pkgFlags=[SYSTEM]").find());
        assertFalse(pattern.matcher("    flags=[ UPDATED_SYSTEM_APP HAS_CODE ]").find());

        // Regression guard: module/common.sh must pipe pm/cmd package list output before redirecting under /data/adb
        // so system_server receives a pipefs FD rather than an adb_data_file FD (Binder/SELinux denial).
        Path commonSh = statusSh.resolveSibling("common.sh");
        assertTrue("module/common.sh must exist", Files.isRegularFile(commonSh));
        byte[] commonRaw = Files.readAllBytes(commonSh);
        for (byte b : commonRaw) assertFalse("module/common.sh must use strict LF", b == '\r');
        String commonScript = new String(commonRaw, StandardCharsets.UTF_8);
        assertTrue(commonScript.contains("pm list packages 2>/dev/null | cat > \"$tmp/packages.txt\""));
        assertTrue(commonScript.contains("cmd package list packages 2>/dev/null | cat > \"$tmp/packages.txt\""));
        assertFalse(commonScript.contains("pm list packages > \"$tmp/packages.txt\""));
    }

    /** Android's grep rejects a pattern with an unknown escape such as \x27, so DSP looked missing on every phone. */
    @Test
    public void hotwordDspCheckUsesAPatternAndroidGrepAccepts() throws Exception {
        Path source = Path.of("src", "main", "java", "io", "github", "leekin2", "xgoogle", "CompanionInstaller.java");
        if (!Files.isRegularFile(source)) source = Path.of("xgoogle").resolve(source);
        assertTrue("CompanionInstaller.java must exist", Files.isRegularFile(source));
        String line = Files.readAllLines(source, StandardCharsets.UTF_8).stream()
                .filter(l -> l.contains("real_sthal=1")).findFirst().orElseThrow();
        Matcher m = Pattern.compile("grep -E '([^']+)' \\| grep -Eviq '([^']+)'").matcher(line);
        assertTrue("Expected the two-step grep", m.find());
        for (int i = 1; i <= 2; i++) assertFalse("No backslash escapes in the ERE", m.group(i).contains("\\x"));
        Pattern model = Pattern.compile(m.group(1).replace("[:space:]", "\\s"));
        Pattern stub = Pattern.compile(m.group(2).replace("\\\"", "\"").replace("[:space:]", "\\s"), Pattern.CASE_INSENSITIVE);
        String real = "uuid: 68ab2d40, supportedModelArch: 750457514, 892cd3c8-f513-35c4-8397-b5d21fccb491, maxSoundModels: 8}";
        assertTrue(model.matcher(real).find());
        assertFalse(stub.matcher(real).find());
        for (String fake : List.of("supportedModelArch: injection, maxSoundModels: 8", "supportedModelArch: null, maxUsers: 1",
                "supportedModelArch: \"\", maxUsers: 1", "supportedModelArch: 12345678-1234-1234-1234-123456789012, maxUsers: 1")) {
            assertTrue(fake, !model.matcher(fake).find() || stub.matcher(fake).find());
        }
    }

    @Test
    public void grantGoogleScriptGatesDeepDozeToActiveVoiceAssistantAndExcludesBardAndDocumentsUi() throws Exception {
        Path grantSh = Path.of("..", "module", "grant-google.sh");
        if (!Files.isRegularFile(grantSh)) grantSh = Path.of("module", "grant-google.sh");
        assertTrue("module/grant-google.sh must exist", Files.isRegularFile(grantSh));
        byte[] raw = Files.readAllBytes(grantSh);
        for (byte b : raw) assertFalse("module/grant-google.sh must use strict LF", b == '\r');
        String script = new String(raw, StandardCharsets.UTF_8);

        // MIUIOP 10008/10020/10021/10022 must remain allowed for Google, Bard, and DocumentsUI.
        assertTrue(script.contains("com.google.android.googlequicksearchbox|com.google.android.apps.bard|com.google.android.documentsui|com.android.documentsui)"));
        assertTrue(script.contains("for op in 10008 10020 10021 10022; do"));

        // Deep Doze whitelist + active standby bucket must be gated on Google being the active voice_interaction_service.
        assertTrue(script.contains("settings get secure voice_interaction_service"));
        int gateIdx = script.indexOf("if [ \"$voice_active\" = \"1\" ]; then");
        assertTrue("Deep Doze exemption must be gated on voice_active=1", gateIdx > 0);
        String dozeBlock = script.substring(gateIdx);
        assertTrue(dozeBlock.contains("am set-standby-bucket \"$pkg\" active"));
        assertTrue(dozeBlock.contains("dumpsys deviceidle whitelist \"+$pkg\""));
        assertTrue(dozeBlock.contains("com.google.android.googlequicksearchbox"));
        assertTrue(dozeBlock.contains("com.android.hotwordenrollment.xgoogle"));
        assertTrue(dozeBlock.contains("com.android.hotwordenrollment.okgoogle"));
        // Bard and DocumentsUI must never appear inside the Deep Doze exemption block.
        assertFalse(dozeBlock.contains("com.google.android.apps.bard"));
        assertFalse(dozeBlock.contains("com.google.android.documentsui"));
        assertFalse(dozeBlock.contains("com.android.documentsui"));
        // Earlier unconditional active-bucket call must not exist before the voice_active gate.
        String beforeGate = script.substring(0, gateIdx);
        assertFalse(beforeGate.contains("am set-standby-bucket"));
        assertFalse(beforeGate.contains("dumpsys deviceidle whitelist \"+"));
    }

    @Test
    public void cameraLensTopEditorOverflowRetriesAndAppendsLensToTopMenu() throws Throwable {
        // Normal path (non-foldable or cover screen): returns original list untouched.
        ArrayList<Integer> normal = new ArrayList<>(List.of(193, 149, 242, 216, 210, 206, 223));
        Object normalOut = CameraLensHooks.invokeTopEditorInit(() -> normal, () -> true, () -> true, null);
        assertEquals(normal, normalOut);
        assertFalse(CameraLensHooks.isGateSuppressed());

        // Foldable unfolded PAD_MODE path: first attempt throws Illegal Capacity: -1 when Lens (242) is included;
        // retry runs with gate suppressed, succeeds with 6 top-bar slots + top menu, and appends 242 at index >= 6.
        AtomicInteger calls = new AtomicInteger();
        AtomicBoolean suppressedDuringRetry = new AtomicBoolean();
        Object recovered = CameraLensHooks.invokeTopEditorInit(() -> {
            if (calls.incrementAndGet() == 1) {
                assertFalse(CameraLensHooks.isGateSuppressed());
                throw new IllegalArgumentException("Illegal Capacity: -1");
            }
            suppressedDuringRetry.set(CameraLensHooks.isGateSuppressed());
            return new ArrayList<>(List.of(193, 149, 216, 216, 210, 206, 223, 228));
        }, () -> true, () -> true, null);
        assertEquals(2, calls.get());
        assertTrue(suppressedDuringRetry.get());
        assertFalse(CameraLensHooks.isGateSuppressed());
        @SuppressWarnings("unchecked")
        List<Integer> list = (List<Integer>) recovered;
        assertEquals(List.of(193, 149, 216, 216, 210, 206, 223, 228, 242), list);
        assertEquals(8, list.indexOf(CameraLensHooks.CONFIG_AI_DETECT));

        // When Google app is not installed, recovery omits 242.
        AtomicInteger noGoogleCalls = new AtomicInteger();
        Object noGoogle = CameraLensHooks.invokeTopEditorInit(() -> {
            if (noGoogleCalls.incrementAndGet() == 1) throw new IllegalArgumentException("Illegal Capacity: -1");
            return new ArrayList<>(List.of(193, 149, 216, 216, 210, 206));
        }, () -> true, () -> false, null);
        assertEquals(List.of(193, 149, 216, 216, 210, 206), noGoogle);

        // When CAMERA_LENS is off, IllegalArgumentException is propagated without retrying.
        AtomicInteger disabledCalls = new AtomicInteger();
        try {
            CameraLensHooks.invokeTopEditorInit(() -> {
                disabledCalls.incrementAndGet();
                throw new IllegalArgumentException("Illegal Capacity: -1");
            }, () -> false, () -> true, null);
            fail("Expected IllegalArgumentException when CAMERA_LENS is disabled");
        } catch (IllegalArgumentException expected) { }
        assertEquals(1, disabledCalls.get());

        // Unrelated IllegalArgumentException on retry must propagate cleanly and clear suppression.
        try {
            CameraLensHooks.invokeTopEditorInit(() -> {
                throw new IllegalArgumentException("unrelated");
            }, () -> true, () -> true, null);
            fail("Expected unrelated IllegalArgumentException to propagate");
        } catch (IllegalArgumentException expected) { }
        assertFalse(CameraLensHooks.isGateSuppressed());

        // appendLensToTopMenu never corrupts lists shorter than 6 top-bar slots, non-Integer lists, and never duplicates 242.
        assertEquals(List.of(193, 149), CameraLensHooks.appendLensToTopMenu(new ArrayList<>(List.of(193, 149)), true));
        assertEquals(List.of(193, 149, 216, 216, 210, 206, 242),
                CameraLensHooks.appendLensToTopMenu(new ArrayList<>(List.of(193, 149, 216, 216, 210, 206, 242)), true));
        List<String> nonInt = new ArrayList<>(List.of("a", "b", "c", "d", "e", "f"));
        assertEquals(List.of("a", "b", "c", "d", "e", "f"), CameraLensHooks.appendLensToTopMenu(nonInt, true));
    }

    @Test
    public void cameraLensFoldableFallbackAndV2CacheWorkAsExpected() throws Exception {
        // Foldable hardware detection matches MiuiCamera Pe.c.d().
        assertTrue(CameraLensHooks.isFoldableHardware(3, 0));
        assertTrue(CameraLensHooks.isFoldableHardware(5, 0));
        assertTrue(CameraLensHooks.isFoldableHardware(0x103, 0));
        assertTrue(CameraLensHooks.isFoldableHardware(1, 2));
        assertFalse(CameraLensHooks.isFoldableHardware(1, 0));
        assertFalse(CameraLensHooks.isFoldableHardware(2, 0));
        assertFalse(CameraLensHooks.isFoldableHardware(4, 0));

        // Unfolded inner screen (e.g. 1672x2364@440dpi => 608dp) triggers Layer 2 fallback; cover screen & tablets do not.
        assertTrue(CameraLensHooks.isFoldableInnerScreen(3, 0, 608));
        assertFalse(CameraLensHooks.isFoldableInnerScreen(3, 0, 412));
        assertFalse(CameraLensHooks.isFoldableInnerScreen(1, 0, 650));

        // v2 cache format supports both targets, empty topEditor sentinel (HyperOS 2), and rejects legacy v1 2-line cache.
        String key = CameraLensHooks.cacheKey("/data/app/cam/base.apk", 12345L, 999L);
        assertTrue(key.startsWith(CameraLensHooks.CACHE_PREFIX));
        String full = CameraLensHooks.formatCache(key, "LLr/o;->b()Z", "LY9/L;->f(ILjava/util/Optional;)Ljava/util/ArrayList;");
        assertArrayEquals(new String[]{"LLr/o;->b()Z", "LY9/L;->f(ILjava/util/Optional;)Ljava/util/ArrayList;"},
                CameraLensHooks.parseCache(full, key));
        String hyperOs2 = CameraLensHooks.formatCache(key, "LLr/o;->b()Z", "");
        assertArrayEquals(new String[]{"LLr/o;->b()Z", ""}, CameraLensHooks.parseCache(hyperOs2, key));
        assertNull(CameraLensHooks.parseCache(key + "\nLLr/o;->b()Z", key)); // legacy 2-line format
        assertNull(CameraLensHooks.parseCache(full, "v2:/other:0:0"));
        assertNull(CameraLensHooks.parseCache(key + "\n\nLY9/L;->f(ILjava/util/Optional;)Ljava/util/ArrayList;", key));

        // fitsTopEditorInit accepts static (int, Optional) -> ArrayList/List only.
        assertTrue(CameraLensHooks.fitsTopEditorInit(
                SampleTopEditorHelper.class.getDeclaredMethod("validInit", int.class, Optional.class)));
        assertFalse(CameraLensHooks.fitsTopEditorInit(
                SampleTopEditorHelper.class.getDeclaredMethod("instanceInit", int.class, Optional.class)));
        assertFalse(CameraLensHooks.fitsTopEditorInit(
                SampleTopEditorHelper.class.getDeclaredMethod("wrongReturn", int.class, Optional.class)));
    }

    @SuppressWarnings("unused")
    private static final class SampleTopEditorHelper {
        static ArrayList<Integer> validInit(int mode, Optional<?> ui) { return new ArrayList<>(); }
        ArrayList<Integer> instanceInit(int mode, Optional<?> ui) { return new ArrayList<>(); }
        static String wrongReturn(int mode, Optional<?> ui) { return ""; }
    }

    @Test
    public void lensBindingResolves3ArgAnd4ArgCreateTalkAndGateSyncWithoutHardcodedNames() throws Exception {
        // 17.84+ layout: 3-arg Create(AccountId, Gate, boolean) + 15-arg Talk + gateSync on Gate -> 3 predicates.
        java.lang.reflect.Method create1784 = FakeCreate1784.class.getDeclaredMethod("eligible");
        java.lang.reflect.Method talk1784 = FakeTalk1784.class.getDeclaredMethod("checkTalk");
        java.lang.reflect.Method gateSync = FakeGateWithSync.class.getDeclaredMethod("syncCheck");
        List<java.lang.reflect.Method> all3 = LensBinding.selectTargets(
                List.of(create1784, talk1784, gateSync), FakeGateWithSync.class);
        assertEquals(List.of(create1784, talk1784, gateSync), all3);
        assertEquals(3, LensBinding.predicateCount(all3));

        // Extra deopt callers appended after predicates must keep predicateCount == 3.
        List<java.lang.reflect.Method> withCallers = new ArrayList<>(all3);
        withCallers.add(Object.class.getMethod("toString"));
        assertEquals(3, LensBinding.predicateCount(withCallers));

        // 17.75 layout: 4-arg Create(AccountId, Gate, boolean, long) + gateSync only (no separate Talk) -> 2 predicates.
        java.lang.reflect.Method create1775 = FakeCreate1775.class.getDeclaredMethod("allowed");
        List<java.lang.reflect.Method> pair1775 = LensBinding.selectTargets(
                List.of(create1775, gateSync), FakeGateWithSync.class);
        assertEquals(List.of(create1775, gateSync), pair1775);
        assertEquals(2, LensBinding.predicateCount(pair1775));

        // 17.67-17.73 layout: 4-arg Create + Talk on a Gate without sync predicate -> 2 predicates.
        java.lang.reflect.Method create1770 = FakeCreate1770.class.getDeclaredMethod("allowed");
        List<java.lang.reflect.Method> pair1770 = LensBinding.selectTargets(
                List.of(create1770, talk1784), FakeGateNoSync.class);
        assertEquals(List.of(create1770, talk1784), pair1770);
        assertEquals(2, LensBinding.predicateCount(pair1770));

        // Talk layouts Google may move to: three to six references, two or more flags, one trailing reference.
        assertTrue(LensBinding.isTalkConstructor(talkLayout(3, 2, Object.class)));
        assertTrue(LensBinding.isTalkConstructor(talkLayout(4, 7, Object.class)));
        assertTrue(LensBinding.isTalkConstructor(talkLayout(5, 11, Object.class)));
        assertTrue(LensBinding.isTalkConstructor(talkLayout(6, 25, Object.class)));
        assertFalse(LensBinding.isTalkConstructor(talkLayout(2, 6, Object.class)));
        assertFalse(LensBinding.isTalkConstructor(talkLayout(7, 6, Object.class)));
        assertFalse(LensBinding.isTalkConstructor(talkLayout(5, 1, Object.class)));
        assertFalse(LensBinding.isTalkConstructor(talkLayout(4, 7, Boolean.class)));
        assertFalse(LensBinding.isTalkConstructor(talkLayout(4, 7, long.class)));
        Class<?>[] mixed = talkLayout(4, 7, Object.class);
        mixed[6] = int.class;
        assertFalse(LensBinding.isTalkConstructor(mixed));

        // Reject invalid/single-target lists.
        assertEquals(0, LensBinding.predicateCount(List.of(create1784)));
        assertEquals(0, LensBinding.predicateCount(List.of(talk1784, create1784)));
        assertTrue(LensBinding.selectTargets(List.of(talk1784), FakeGateNoSync.class).isEmpty());
    }

    private static Class<?>[] talkLayout(int references, int flags, Class<?> last) {
        Class<?>[] layout = new Class<?>[references + flags + 1];
        java.util.Arrays.fill(layout, 0, references, Object.class);
        java.util.Arrays.fill(layout, references, references + flags, boolean.class);
        layout[references + flags] = last;
        return layout;
    }

    @Test
    public void liveTranslateAndPasskeyHelpersResolveStructurallyAndFormatVersionedCaches() throws Exception {
        // LiveTranslate: resolves arbitrarily named methods structurally (no hardcoded "i"/"a").
        assertTrue(LiveTranslateHooks.matchesActionLayout(FakeLiveTranslateAction.class));
        assertNotNull(LiveTranslateHooks.findActionConstructor(FakeLiveTranslateAction.class));
        assertEquals("isVisibleRenamed", LiveTranslateHooks.findSoleBooleanPredicate(FakeLiveTranslateAction.class).getName());
        assertEquals("isCapableRenamed", LiveTranslateHooks.findSoleBooleanPredicate(FakeCapabilityHolder.class).getName());
        assertFalse(LiveTranslateHooks.matchesActionLayout(FakeAmbiguousAction.class));
        assertTrue(LiveTranslateHooks.cacheKey("/app/base.apk", 1L, 2L).startsWith(LiveTranslateHooks.CACHE_PREFIX));
        assertTrue(LiveTranslateHooks.cacheKey("/app/base.apk", 1L, 2L).contains(BuildConfig.VERSION_NAME));
        assertTrue(AppDexTargets.cacheKey("/app/base.apk", 1L, 2L).contains(BuildConfig.VERSION_NAME));

        // Passkey tagged cache round-trip and invalidation.
        String pKey = PasskeyHooks.cacheKey("/system_ext/priv-app/Settings/Settings.apk", 10L, 20L);
        assertTrue(pKey.startsWith(PasskeyHooks.CACHE_PREFIX));
        assertTrue(pKey.contains(BuildConfig.VERSION_NAME));
        List<String> entries = List.of("H:Lcom/miui/securitycenter/service/CacheService;->x0(Ljava/lang/String;I)V",
                "T:Lcom/miui/securitycenter/service/CacheService;->B()V");
        String serialized = PasskeyHooks.formatTaggedCache(pKey, entries);
        assertEquals(entries, PasskeyHooks.parseTaggedCache(serialized, pKey));
        assertEquals(List.of(), PasskeyHooks.parseTaggedCache(PasskeyHooks.formatTaggedCache(pKey, List.of()), pKey));
        assertNull(PasskeyHooks.parseTaggedCache(serialized, "v1:/other:0:0"));
    }

    @Test
    public void passkeyScannerReturnsNullQuietlyWhenMiFiDoBeanIsAbsent() throws Exception {
        ClassLoader emptyLoader = new ClassLoader(null) { };
        assertNull(PasskeyHooks.resolveScannerFidoOwner(emptyLoader));
        assertNull(PasskeyHooks.resolveScannerFidoOwner(null));
    }

    @Test
    public void moduleEeaSysconfigPermissionsPropsAndHotwordV37GuardsAreValid() throws Exception {
        Path moduleDir = Path.of("..", "module");
        if (!Files.isDirectory(moduleDir)) moduleDir = Path.of("module");
        assertTrue("module directory must exist", Files.isDirectory(moduleDir));

        // 1. Validate all module XML files parse cleanly, use strict LF, and contain zero Unicode emojis.
        javax.xml.parsers.DocumentBuilderFactory dbf = javax.xml.parsers.DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        List<Path> xmlFiles = new ArrayList<>();
        try (java.util.stream.Stream<Path> walk = Files.walk(moduleDir.resolve("system"))) {
            walk.filter(p -> Files.isRegularFile(p) && p.getFileName().toString().endsWith(".xml"))
                    .forEach(xmlFiles::add);
        }
        assertTrue("Expected module XML files", xmlFiles.size() >= 10);
        for (Path xml : xmlFiles) {
            byte[] raw = Files.readAllBytes(xml);
            assertNoCrOrEmoji(xml.toString(), raw);
            org.w3c.dom.Document doc = dbf.newDocumentBuilder().parse(new java.io.ByteArrayInputStream(raw));
            assertNotNull("Parsed XML root missing: " + xml, doc.getDocumentElement());
        }

        // 2. Verify xgoogle-gemini-lens.xml declares all 4 official EEA Gemini & Lens features.
        Path geminiLensXml = moduleDir.resolve("system/product/etc/sysconfig/xgoogle-gemini-lens.xml");
        assertTrue(Files.isRegularFile(geminiLensXml));
        String geminiLensText = Files.readString(geminiLensXml, StandardCharsets.UTF_8);
        for (String feat : List.of(
                "com.google.android.feature.GEMINI_EXPERIENCE",
                "com.google.android.feature.GEMINI_POWER_MENU",
                "com.google.lens.feature.CAMERA_INTEGRATION",
                "com.google.lens.feature.IMAGE_INTEGRATION")) {
            assertTrue("Missing feature " + feat, geminiLensText.contains(feat));
        }

        // 3. Verify xgoogle-initial-stopped-states.xml keeps all 14 core Google packages unstopped.
        Path stoppedXml = moduleDir.resolve("system/product/etc/sysconfig/xgoogle-initial-stopped-states.xml");
        assertTrue(Files.isRegularFile(stoppedXml));
        org.w3c.dom.Document stoppedDoc = dbf.newDocumentBuilder().parse(stoppedXml.toFile());
        org.w3c.dom.NodeList stoppedNodes = stoppedDoc.getElementsByTagName("initial-package-state");
        assertEquals(14, stoppedNodes.getLength());
        for (int i = 0; i < stoppedNodes.getLength(); i++) {
            org.w3c.dom.Element el = (org.w3c.dom.Element) stoppedNodes.item(i);
            assertEquals("false", el.getAttribute("stopped"));
            assertFalse(el.getAttribute("package").isEmpty());
        }

        // 4. Verify official EEA privapp-permissions for aicore, gsf, documentsui, as, as.oss, streaming.
        Path eeaExtrasXml = moduleDir.resolve("system/product/etc/permissions/privapp-permissions-xgoogle-eea-extras.xml");
        Path sysExtrasXml = moduleDir.resolve("system/etc/permissions/privapp-permissions-xgoogle-system-extras.xml");
        Path gmsIntlXml = moduleDir.resolve("system/product/etc/permissions/privapp-permissions-xgoogle-gms-international.xml");
        assertTrue(Files.isRegularFile(eeaExtrasXml));
        assertTrue(Files.isRegularFile(sysExtrasXml));
        String combinedPrivapp = Files.readString(eeaExtrasXml, StandardCharsets.UTF_8)
                + Files.readString(sysExtrasXml, StandardCharsets.UTF_8)
                + Files.readString(gmsIntlXml, StandardCharsets.UTF_8);
        for (String pkg : List.of(
                "com.google.android.aicore",
                "com.google.android.gsf",
                "com.google.android.documentsui",
                "com.google.android.as",
                "com.google.android.as.oss",
                "com.google.ambient.streaming")) {
            assertTrue("Missing privapp package " + pkg, combinedPrivapp.contains("package=\"" + pkg + "\""));
        }
        assertTrue(combinedPrivapp.contains("android.permission.MANAGE_AISEAL_VIRTUAL_MACHINE"));
        assertTrue(combinedPrivapp.contains("android.permission.ACCESS_NPU_MODEL_MANAGER_API"));
        assertTrue(combinedPrivapp.contains("android.permission.WRITE_GSERVICES"));
        assertFalse("New EEA extras must not introduce deny-permission entries",
                Files.readString(eeaExtrasXml, StandardCharsets.UTF_8).contains("deny-permission")
                        || Files.readString(sysExtrasXml, StandardCharsets.UTF_8).contains("deny-permission"));

        // 5. Verify module/system.prop has official Lens/FMDN/OPA props and never touches region/gmsversion props.
        Path sysProp = moduleDir.resolve("system.prop");
        byte[] propRaw = Files.readAllBytes(sysProp);
        assertNoCrOrEmoji("module/system.prop", propRaw);
        String propText = new String(propRaw, StandardCharsets.UTF_8);
        assertTrue(propText.contains("ro.opa.eligible_device=true"));
        assertTrue(propText.contains("ro.com.google.lens.oem_camera_package=com.android.camera"));
        assertTrue(propText.contains("ro.com.google.lens.oem_image_package=com.miui.gallery"));
        // Declared by post-fs-data.sh, and only where the vendor ships the Bluetooth finder HAL.
        assertFalse(propText.contains("persist.bluetooth.finder.supported"));
        String postFsText = Files.readString(moduleDir.resolve("post-fs-data.sh"), StandardCharsets.UTF_8);
        assertTrue(postFsText.contains("grep_bin_q android.hardware.bluetooth.finder"));
        assertTrue(postFsText.contains("set_prop -n persist.bluetooth.finder.supported true"));
        assertFalse(propText.contains("ro.com.google.gmsversion"));
        assertFalse(propText.contains("ro.miui."));

        // 6. Verify customize.sh & boot-completed.sh stock v37/HEXAGON & duplicate library XML guards.
        Path customizeSh = moduleDir.resolve("customize.sh");
        byte[] custRaw = Files.readAllBytes(customizeSh);
        assertNoCrOrEmoji("module/customize.sh", custRaw);
        String custText = new String(custRaw, StandardCharsets.UTF_8);
        String probes = Files.readString(moduleDir.resolve("lib/device.sh"), StandardCharsets.UTF_8);
        assertTrue(probes.contains("/product/priv-app/HotwordEnrollment*HEXAGON*/*.apk"));
        assertTrue(probes.contains("-ge 37"));
        assertTrue(custText.contains("has_stock_hotword_v37"));
        assertTrue(custText.contains("Stock HotwordEnrollment (v37/HEXAGON) detected"));
        assertTrue(custText.contains("com.android.hotwordenrollment.common.util.xml"));
        assertTrue(custText.contains("rm -f \"$MODPATH/system/product/etc/sysconfig/xgoogle-hotword-library.xml\""));

        Path bootSh = moduleDir.resolve("boot-completed.sh");
        byte[] bootRaw = Files.readAllBytes(bootSh);
        assertNoCrOrEmoji("module/boot-completed.sh", bootRaw);
        String bootText = new String(bootRaw, StandardCharsets.UTF_8);
        assertTrue(probes.contains("has_stock_hotword_v37()"));
        assertTrue(bootText.contains("&& has_stock_hotword_v37 \"$package\""));
        String apps = Files.readString(moduleDir.resolve("lib/privapps.sh"), StandardCharsets.UTF_8);
        assertTrue(apps.contains("! has_stock_hotword_v37 \"$1\""));
        assertTrue(bootText.contains("install_enrollment_update \"$package\""));
        assertTrue(bootText.contains("install_enrollment_update \"$p\""));
    }

    private static void assertNoCrOrEmoji(String label, byte[] raw) {
        for (byte b : raw) {
            assertFalse(label + " must use strict LF (found CR)", b == '\r');
        }
        String text = new String(raw, StandardCharsets.UTF_8);
        for (int i = 0; i < text.length(); ) {
            int cp = text.codePointAt(i);
            i += Character.charCount(cp);
            boolean emoji = (cp >= 0x1F300 && cp <= 0x1FAFF)
                    || (cp >= 0x2600 && cp <= 0x27BF)
                    || cp == 0xFE0F || cp == 0x200D;
            assertFalse(label + " must not contain Unicode emoji (U+" + Integer.toHexString(cp) + ")", emoji);
        }
    }

    @SuppressWarnings("unused")
    private static final class FakeGateWithSync {
        boolean b(boolean flag) { return flag; }
        boolean syncCheck() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeGateNoSync {
        boolean b(boolean flag) { return flag; }
    }

    @SuppressWarnings("unused")
    private static final class FakeCreate1784 {
        FakeCreate1784(com.google.apps.tiktok.account.AccountId id, FakeGateWithSync gate, boolean flag) {}
        boolean eligible() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeCreate1775 {
        FakeCreate1775(com.google.apps.tiktok.account.AccountId id, FakeGateWithSync gate, boolean flag, long mode) {}
        boolean allowed() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeCreate1770 {
        FakeCreate1770(com.google.apps.tiktok.account.AccountId id, FakeGateNoSync gate, boolean flag, long mode) {}
        boolean allowed() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeTalk1784 {
        FakeTalk1784(Object a, Object b, Object c, Object d,
                     boolean f1, boolean f2, boolean f3, boolean f4, boolean f5,
                     boolean f6, boolean f7, boolean f8, boolean f9, boolean f10,
                     Object tail) {}
        long modeId() { return 0L; }
        boolean checkTalk() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeCapabilityHolder {
        boolean isCapableRenamed() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeLiveTranslateAction {
        FakeLiveTranslateAction(Object cfg, FakeCapabilityHolder cap, Object click) {}
        int actionId() { return 271520; }
        boolean isVisibleRenamed() { return true; }
    }

    @SuppressWarnings("unused")
    private static final class FakeAmbiguousAction {
        FakeAmbiguousAction(Object cfg, FakeCapabilityHolder cap, Object click) {}
        boolean first() { return true; }
        boolean second() { return false; }
    }

    /** Builds a minimal valid TFL3 FlatBuffer with operator_codes[].custom_code strings + trailing CRC32. */
    private static byte[] buildMinimalTfl3Model(String[] opNames) {
        ByteBuffer buf = ByteBuffer.allocate(4096).order(ByteOrder.LITTLE_ENDIAN);
        // Header: root table offset at 0, "TFL3" at 4..7
        buf.put(4, (byte) 'T');
        buf.put(5, (byte) 'F');
        buf.put(6, (byte) 'L');
        buf.put(7, (byte) '3');

        int cursor = 8;
        // Root vtable: size=8, tableSize=8, field0=0, field1=4 (operator_codes)
        int rootVtable = cursor;
        buf.putShort(cursor, (short) 8);
        buf.putShort(cursor + 2, (short) 8);
        buf.putShort(cursor + 4, (short) 0);
        buf.putShort(cursor + 6, (short) 4);
        cursor += 8;

        int rootTable = cursor;
        buf.putInt(0, rootTable);
        buf.putInt(rootTable, rootTable - rootVtable); // soffset to vtable
        int opCodesFieldPos = rootTable + 4;
        cursor += 8;

        // Shared OperatorCode vtable: size=8, tableSize=8, field0=0, field1=4 (custom_code)
        int opVtable = cursor;
        buf.putShort(cursor, (short) 8);
        buf.putShort(cursor + 2, (short) 8);
        buf.putShort(cursor + 4, (short) 0);
        buf.putShort(cursor + 6, (short) 4);
        cursor += 8;

        // operator_codes vector
        int vectorPos = cursor;
        buf.putInt(opCodesFieldPos, vectorPos - opCodesFieldPos);
        buf.putInt(vectorPos, opNames.length);
        cursor += 4 + opNames.length * 4;

        for (int i = 0; i < opNames.length; i++) {
            int entryPos = vectorPos + 4 + i * 4;
            int opTable = cursor;
            buf.putInt(entryPos, opTable - entryPos);
            buf.putInt(opTable, opTable - opVtable);
            int strFieldPos = opTable + 4;
            cursor += 8;

            int strPos = cursor;
            buf.putInt(strFieldPos, strPos - strFieldPos);
            byte[] bytes = opNames[i].getBytes(StandardCharsets.US_ASCII);
            buf.putInt(strPos, bytes.length);
            for (int j = 0; j < bytes.length; j++) buf.put(strPos + 4 + j, bytes[j]);
            buf.put(strPos + 4 + bytes.length, (byte) 0);
            cursor = (strPos + 4 + bytes.length + 1 + 3) & ~3;
        }

        CRC32 crc = new CRC32();
        crc.update(buf.array(), 0, cursor);
        buf.putInt(cursor, (int) crc.getValue());
        return Arrays.copyOf(buf.array(), cursor + 4);
    }

    private static final class ThrowingPrefs implements SharedPreferences {
        @Override public Map<String, ?> getAll() { return Collections.emptyMap(); }
        @Override public String getString(String key, String defValue) { throw new ClassCastException("bad type"); }
        @Override public Set<String> getStringSet(String key, Set<String> defValues) { throw new ClassCastException("bad type"); }
        @Override public int getInt(String key, int defValue) { throw new ClassCastException("bad type"); }
        @Override public long getLong(String key, long defValue) { throw new ClassCastException("bad type"); }
        @Override public float getFloat(String key, float defValue) { throw new ClassCastException("bad type"); }
        @Override public boolean getBoolean(String key, boolean defValue) { throw new ClassCastException("bad type"); }
        @Override public boolean contains(String key) { return false; }
        @Override public Editor edit() { throw new UnsupportedOperationException(); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener listener) { }
    }
}

package io.github.leekin2.xgoogle;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import org.junit.Test;

public final class LiveCaptionTest {

    @Test
    public void policyAndScopesDefaultOffAndRequestSystemOnly() {
        assertEquals("live_caption", FeaturePolicy.LIVE_CAPTION);
        assertFalse("live_caption must be opt-in by default", FeaturePolicy.defaultValue(FeaturePolicy.LIVE_CAPTION));

        List<String> scopes = FeatureScopes.required(FeaturePolicy.LIVE_CAPTION);
        assertEquals(List.of(FeatureScopes.SYSTEM), scopes);
        assertFalse(scopes.contains(TimelineHooks.GMS));
        assertFalse(scopes.contains(TimelineHooks.GSF));
    }

    @Test
    public void certificatesDecodeTo32ByteSha256Digests() {
        byte[] asi = CaptionPackages.certificateFor(CaptionPackages.ASI);
        byte[] pcs = CaptionPackages.certificateFor(CaptionPackages.PCS);
        assertNotNull(asi);
        assertNotNull(pcs);
        assertEquals(32, asi.length);
        assertEquals(32, pcs.length);
        assertEquals((byte) 0x3a, asi[0]);
        assertEquals((byte) 0x5b, asi[31]);
        assertEquals((byte) 0x07, pcs[0]);
        assertEquals((byte) 0x33, pcs[31]);
        assertNull(CaptionPackages.certificateFor("com.example.other"));
        assertNull(CaptionPackages.certificateFor(null));
    }

    @Test
    public void appSideValidationRejectsStubsUntrustedAndOrdersMissingPackages() {
        assertTrue(CaptionPackages.isInstalledPackageValid("U.42.playstore.oemfull.651234", true, true));
        assertFalse(CaptionPackages.isInstalledPackageValid("1.0-stub", true, true));
        assertFalse(CaptionPackages.isInstalledPackageValid(null, true, true));
        assertFalse(CaptionPackages.isInstalledPackageValid("1.0", false, true));
        assertFalse(CaptionPackages.isInstalledPackageValid("1.0", true, false));

        assertEquals(List.of(CaptionPackages.ASI, CaptionPackages.PCS), CaptionPackages.missingFrom(pkg -> false));
        assertEquals(List.of(CaptionPackages.ASI), CaptionPackages.missingFrom(CaptionPackages.PCS::equals));
        assertEquals(List.of(CaptionPackages.PCS), CaptionPackages.missingFrom(CaptionPackages.ASI::equals));
        assertTrue(CaptionPackages.missingFrom(pkg -> true).isEmpty());
        assertEquals(List.of(CaptionPackages.ASI, CaptionPackages.PCS), CaptionPackages.missing(null));
    }

    @Test
    public void privilegedReadinessAndServiceStateHelpersEnforceAllConditions() {
        // Reflected isPrivilegedApp() is authoritative when present.
        assertTrue(CaptionPackages.isPrivileged(Boolean.TRUE, "/data/app/x/base.apk", 0));
        assertFalse(CaptionPackages.isPrivileged(
                Boolean.FALSE,
                "/system/priv-app/AndroidSystemIntelligence/base.apk",
                ApplicationInfo.FLAG_UPDATED_SYSTEM_APP));

        // Fallback applies only when isPrivilegedApp() is unavailable (null).
        assertTrue(CaptionPackages.isPrivileged(null, "/system/priv-app/AndroidSystemIntelligence/base.apk", 0));
        assertTrue(CaptionPackages.isPrivileged(null, "/data/app/x/base.apk", ApplicationInfo.FLAG_UPDATED_SYSTEM_APP));
        assertFalse(CaptionPackages.isPrivileged(null, "/system/app/AndroidSystemIntelligence/base.apk", ApplicationInfo.FLAG_SYSTEM));
        assertFalse(CaptionPackages.isPrivileged(null, null, 0));

        int sys = ApplicationInfo.FLAG_SYSTEM;
        assertTrue(CaptionPackages.isPackageReady(true, sys, true, true));
        assertFalse(CaptionPackages.isPackageReady(false, sys, true, true));
        assertFalse(CaptionPackages.isPackageReady(true, 0, true, true));
        assertFalse(CaptionPackages.isPackageReady(true, sys, false, true));
        assertFalse(CaptionPackages.isPackageReady(true, sys, true, false));

        assertTrue(CaptionPackages.isServiceEnabled(true, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT));
        assertFalse(CaptionPackages.isServiceEnabled(false, PackageManager.COMPONENT_ENABLED_STATE_DEFAULT));
        assertTrue(CaptionPackages.isServiceEnabled(false, PackageManager.COMPONENT_ENABLED_STATE_ENABLED));
        assertFalse(CaptionPackages.isServiceEnabled(true, PackageManager.COMPONENT_ENABLED_STATE_DISABLED));
        assertFalse(CaptionPackages.isServiceEnabled(true, PackageManager.COMPONENT_ENABLED_STATE_DISABLED_USER));

        assertNull(CaptionPackages.ready(null));
        assertFalse(CaptionPackages.trusted(null, CaptionPackages.ASI));
    }

    @Test
    public void captionsServiceIsLookedUpBeforeTheUserUnlocks() {
        assertEquals(PackageManager.MATCH_DIRECT_BOOT_AWARE | PackageManager.MATCH_DIRECT_BOOT_UNAWARE,
                CaptionPackages.SERVICE_FLAGS);
        assertEquals(786432, CaptionPackages.SERVICE_FLAGS);
    }

    @Test
    public void manifestLetsTheAppSeeBothPackages() throws Exception {
        Path manifest = Path.of("src", "main", "AndroidManifest.xml");
        if (!Files.isRegularFile(manifest)) manifest = Path.of("xgoogle").resolve(manifest);
        String text = Files.readString(manifest, StandardCharsets.UTF_8);
        String queries = text.substring(text.indexOf("<queries>"), text.indexOf("</queries>"));
        assertTrue(queries.contains("<package android:name=\"" + CaptionPackages.ASI + "\" />"));
        assertTrue(queries.contains("<package android:name=\"" + CaptionPackages.PCS + "\" />"));
    }

    @Test
    public void onlyStagedOrStockCopiesCountAsPrepared() {
        assertTrue(CompanionInstaller.isLiveCaptionPrepared("ok\n"));
        assertTrue(CompanionInstaller.isLiveCaptionPrepared("noise\nstock\r\n"));
        for (String output : new String[]{null, "", "off", "missing", "failed", "ok\nfailed\n"}) {
            assertFalse("" + output, CompanionInstaller.isLiveCaptionPrepared(output));
        }
    }
}

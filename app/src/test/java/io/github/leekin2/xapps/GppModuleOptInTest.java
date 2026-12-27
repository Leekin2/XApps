package io.github.leekin2.xapps;

import android.content.Context;
import android.content.ContextWrapper;
import android.content.SharedPreferences;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import io.github.leekin2.xsecurity.Features;
import io.github.leekin2.xsecurity.GppOptInSync;
import java.io.ByteArrayOutputStream;
import java.io.File;
import java.io.IOException;
import java.io.InputStream;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.LinkedHashSet;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.TimeUnit;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import org.junit.After;
import org.junit.Before;
import org.junit.Test;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Comprehensive regression suite for GitHub Issue #6 (SM8635 / Redmi Turbo 3 Chrome & Edge launch
 * crash and GitHub WebView stutter): verifies explicit /data/adb/xapps_gpp_on opt-in gating,
 * stock FRC prop gating, zero non-game leakage without sqlite3, shell syntax / LF cleanliness,
 * and XSecurity/GameInstallReceiver synchronization.
 */
public class GppModuleOptInTest {

    @Before
    public void setUp() {
        DeviceCapabilities.setTestOverride(null);
        GppOptInSync.resetForTest();
    }

    @After
    public void tearDown() {
        DeviceCapabilities.setTestOverride(null);
        GppOptInSync.resetForTest();
    }

    @Test
    public void allGppModuleScriptsAreStrictLfZeroEmojiAndPassShN() throws Exception {
        String[] scripts = {
                "post-fs-data.sh",
                "late-load.sh",
                "boot-completed.sh",
                "customize.sh",
                "sync-gpp-games.sh",
                "systemize-caption.sh",
                "status.sh",
                "common.sh",
                "prepare-audio.sh",
                "uninstall.sh"
        };
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available to validate module scripts", shBin);

        Pattern badInputRedir = Pattern.compile("\\s<\\s[^\\n|;&]*2>/dev/null");
        for (String name : scripts) {
            Path file = resolveModuleFile(name);
            assertTrue("module/" + name + " must exist", Files.isRegularFile(file));
            byte[] raw = Files.readAllBytes(file);
            for (byte b : raw) {
                assertFalse("module/" + name + " must use strict LF (0 CRLF)", b == '\r');
            }
            String text = new String(raw, StandardCharsets.UTF_8);
            for (int i = 0; i < text.length(); ) {
                int cp = text.codePointAt(i);
                assertFalse(
                        "module/" + name + " must contain zero emojis/dingbats (found U+"
                                + Integer.toHexString(cp) + ")",
                        cp >= 0x2600
                );
                i += Character.charCount(cp);
            }
            if (!"common.sh".equals(name)) {
                assertFalse(
                        "module/" + name + " must place 2>/dev/null before '< file'",
                        badInputRedir.matcher(text).find()
                );
            }

            ShellResult res = runShell(shBin, List.of("-n", toPosixPath(shBin, file)), Map.of());
            assertEquals("sh -n failed for module/" + name + ": " + res.output, 0, res.exitCode);
        }
    }

    @Test
    public void moduleScriptsWireOptInFlagAndCleanupConsistently() throws Exception {
        String postFs = Files.readString(resolveModuleFile("post-fs-data.sh"), StandardCharsets.UTF_8);
        assertTrue(postFs.contains("/data/adb/xapps_gpp_on"));
        assertTrue(postFs.contains("ro.vendor.gpp.frc.support"));
        assertTrue(postFs.contains("ro.vendor.gpp.gfrc.support"));
        assertTrue(postFs.contains("cleanup_gpp_overlays"));

        String boot = Files.readString(resolveModuleFile("boot-completed.sh"), StandardCharsets.UTF_8);
        assertTrue(boot.contains("/data/adb/xapps_gpp_on"));
        assertTrue(boot.contains("sync-gpp-games.sh\" --boot"));
        assertTrue(boot.contains("sync-gpp-games.sh\" --cleanup --no-kill"));

        String customize = Files.readString(resolveModuleFile("customize.sh"), StandardCharsets.UTF_8);
        assertTrue(customize.contains("/data/adb/xapps_gpp_on"));
        assertTrue(customize.contains("is_gpp_opt_in_enabled_in_prefs"));
        assertTrue(customize.contains("sync-gpp-games.sh\" --no-kill"));
        assertTrue(customize.contains("sync-gpp-games.sh\" --cleanup --no-kill"));

        String sync = Files.readString(resolveModuleFile("sync-gpp-games.sh"), StandardCharsets.UTF_8);
        assertTrue(sync.contains("xapps_gpp_on"));
        assertTrue(sync.contains("--cleanup)"));
        assertTrue(sync.contains("ro.vendor.gpp.frc.support"));
        assertTrue(sync.contains("ro.vendor.gpp.gfrc.support"));
        assertTrue(sync.contains("com.github.*"));
        assertTrue(sync.contains("org.mozilla.*"));
        assertTrue(sync.contains("com.brave.*"));
        assertTrue(sync.contains("com.opera.*"));
        assertTrue(sync.contains("com.vivaldi.*"));
        assertTrue(sync.contains("com.kiwibrowser.*"));
        assertTrue(sync.contains("com.ucmobile"));
        assertTrue(sync.contains("mark.via"));
        assertTrue(sync.contains("com.quark.*"));
        assertTrue(sync.contains("com.baidu.*"));

        String uninstall = Files.readString(resolveModuleFile("uninstall.sh"), StandardCharsets.UTF_8);
        assertTrue(uninstall.contains("/data/adb/xapps_gpp_on"));
    }

    @Test
    public void postFsDataSkipsPropsAndCleansLegacyOverlaysWhenOptInAbsent() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        Path sandbox = Files.createTempDirectory("xapps-postfs-off-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Path propLog = sandbox.resolve("resetprop.log");
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);
            setupPostFsSandbox(modDir, binDir, propLog, Map.of(
                    "ro.board.platform", "sun",
                    "ro.soc.manufacturer", "Qualcomm",
                    "ro.product.device", "xuanyuan",
                    "ro.vendor.display.gppservice.support", "true",
                    "ro.vendor.gpp.frc.support", "true",
                    "ro.build.fingerprint", "Xiaomi/xuanyuan/xuanyuan:16/TEST/1"
            ));
            // Seed legacy 1.0.8-1.0.10 GPP overlays plus unrelated module XMLs that must survive.
            Path prodOverlay = modDir.resolve("system/product/etc/displayconfig/gpp_app_list");
            Path sysextOverlay = modDir.resolve("system/system_ext/etc/gpp_app_list");
            Path permXml = modDir.resolve("system/product/etc/permissions/xgoogle-hyperos.xml");
            Path sysconfigXml = modDir.resolve("system/product/etc/sysconfig/xgoogle-google.xml");
            writeFile(prodOverlay, "# Auto-synced by XApps\ncom.android.chrome\n");
            writeFile(sysextOverlay, "# Auto-synced by XApps\ncom.github.android\n");
            writeFile(permXml, "<permissions/>\n");
            writeFile(sysconfigXml, "<config/>\n");

            Path fakeGppBin = createExecutable(sandbox.resolve("fake_gppservice"), "#!/bin/sh\nexit 0\n");

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_GPP_OPT_IN", toPosixPath(shBin, adbDir.resolve("xapps_gpp_on")));
            env.put("XAPPS_GPP_BIN_SYSEXT", toPosixPath(shBin, fakeGppBin));
            env.put("XAPPS_GPP_BIN_VENDOR", toPosixPath(shBin, sandbox.resolve("missing_gpp")));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));

            ShellResult res = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("post-fs-data.sh"))), env);
            assertEquals("post-fs-data.sh failed: " + res.output, 0, res.exitCode);

            String loggedProps = Files.exists(propLog) ? Files.readString(propLog, StandardCharsets.UTF_8) : "";
            assertFalse("Must never touch vendor.gpp.* without opt-in: " + loggedProps,
                    loggedProps.contains("vendor.gpp."));
            assertFalse("Legacy product gpp_app_list overlay must be removed", Files.exists(prodOverlay));
            assertFalse("Legacy system_ext gpp_app_list overlay must be removed", Files.exists(sysextOverlay));
            assertFalse("Empty displayconfig dir must be removed",
                    Files.exists(modDir.resolve("system/product/etc/displayconfig")));
            assertFalse("Empty system_ext dir must be removed",
                    Files.exists(modDir.resolve("system/system_ext")));
            assertTrue("Unrelated permissions XML must stay untouched", Files.isRegularFile(permXml));
            assertTrue("Unrelated sysconfig XML must stay untouched", Files.isRegularFile(sysconfigXml));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void postFsDataEnforcesStockFrcPropAcrossDeviceProfilesWhenOptInPresent() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);

        // 1. Redmi Turbo 3 (peridot / SM8635): ships gppservice, NO stock ro.vendor.gpp.frc.support -> NEVER set props!
        assertPostFsDeviceProfile(shBin, "peridot_sm8635", Map.of(
                "ro.board.platform", "pineapple",
                "ro.soc.manufacturer", "Qualcomm",
                "ro.product.device", "peridot",
                "ro.vendor.display.gppservice.support", "true"
        ), true, false, true);

        // 2. Xiaomi 15 Ultra (xuanyuan / SM8750): stock ro.vendor.gpp.frc.support=true -> MUST set both props!
        assertPostFsDeviceProfile(shBin, "xuanyuan_sm8750", Map.of(
                "ro.board.platform", "sun",
                "ro.soc.manufacturer", "Qualcomm",
                "ro.product.device", "xuanyuan",
                "ro.vendor.display.gppservice.support", "true",
                "ro.vendor.gpp.frc.support", "true"
        ), true, true, true);

        // 3. Xiaomi Pad 8 Pro (piano / SM8750P): stock ro.vendor.gpp.frc.support=true -> MUST set both props!
        assertPostFsDeviceProfile(shBin, "piano_pad8pro", Map.of(
                "ro.board.platform", "sun",
                "ro.soc.manufacturer", "Qualcomm",
                "ro.product.device", "piano",
                "ro.vendor.display.gppservice.support", "true",
                "ro.vendor.gpp.frc.support", "true"
        ), true, true, true);

        // 4. Xiaomi 17 Pro Max (canoe / SM8850): stock ro.vendor.gpp.gfrc.support=true -> MUST set both props!
        assertPostFsDeviceProfile(shBin, "canoe_sm8850", Map.of(
                "ro.board.platform", "canoe",
                "ro.soc.manufacturer", "Qualcomm",
                "ro.vendor.display.gppservice.support", "true",
                "ro.vendor.gpp.gfrc.support", "true"
        ), true, true, true);

        // 5. Xiaomi Pad 9 Pro Max (yingtian / XRING O3): even with frc.support=true & fake binary -> NEVER set props, clean overlay!
        assertPostFsDeviceProfile(shBin, "yingtian_xring", Map.of(
                "ro.mi.os.soc.vendor", "xring",
                "ro.soc.manufacturer", "Xiaomi",
                "ro.soc.model", "O3",
                "ro.product.device", "yingtian",
                "ro.vendor.display.gppservice.support", "true",
                "ro.vendor.gpp.frc.support", "true"
        ), true, false, false);

        // 6. MediaTek Dimensity: even with frc.support=true & fake binary -> NEVER set props, clean overlay!
        assertPostFsDeviceProfile(shBin, "mtk_dimensity", Map.of(
                "ro.board.platform", "mt6991",
                "ro.soc.manufacturer", "Mediatek",
                "ro.vendor.display.gppservice.support", "true",
                "ro.vendor.gpp.frc.support", "true"
        ), true, false, false);
    }

    @Test
    public void syncGppGamesRefusesSyncWithoutOptInAndCleansLegacyOverlays() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        Path sandbox = Files.createTempDirectory("xapps-sync-off-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Path propLog = sandbox.resolve("resetprop.log");
            Files.createDirectories(modDir);
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);

            Path prodStock = sandbox.resolve("stock/product/gpp_app_list");
            writeFile(prodStock, "com.tencent.tmgp.pubgmhd\n");

            Path prodOverlay = modDir.resolve("system/product/etc/displayconfig/gpp_app_list");
            Path sysextOverlay = modDir.resolve("system/system_ext/etc/gpp_app_list");
            Path permXml = modDir.resolve("system/product/etc/permissions/xgoogle-hyperos.xml");
            Path extraPkgs = adbDir.resolve("xapps_gpp_extra_pkgs");
            writeFile(prodOverlay, "# Auto-synced by XApps\ncom.android.chrome\n");
            writeFile(sysextOverlay, "# Auto-synced by XApps\ncom.github.android\n");
            writeFile(permXml, "<permissions/>\n");
            writeFile(extraPkgs, "com.github.android\n");

            setupMockCommands(binDir, propLog, Map.of(
                    "ro.board.platform", "sun",
                    "ro.soc.manufacturer", "Qualcomm",
                    "ro.vendor.display.gppservice.support", "true",
                    "ro.vendor.gpp.frc.support", "true"
            ), List.of("com.miHoYo.GenshinImpact"), List.of("com.miHoYo.GenshinImpact"), Map.of());

            Path fakeGppBin = createExecutable(sandbox.resolve("fake_gppservice"), "#!/bin/sh\nexit 0\n");

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_GPP_OPT_IN", toPosixPath(shBin, adbDir.resolve("xapps_gpp_on")));
            env.put("XAPPS_GPP_PROD_LIST", toPosixPath(shBin, prodStock));
            env.put("XAPPS_GPP_SYSEXT_LIST", toPosixPath(shBin, sandbox.resolve("missing_sysext")));
            env.put("XAPPS_GPP_BIN_SYSEXT", toPosixPath(shBin, fakeGppBin));
            env.put("XAPPS_GPP_BIN_VENDOR", toPosixPath(shBin, sandbox.resolve("missing_gpp")));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));
            env.put("XAPPS_NO_SQLITE3", "1");

            ShellResult res = runShell(shBin, List.of(
                    toPosixPath(shBin, resolveModuleFile("sync-gpp-games.sh")),
                    "--no-kill",
                    "com.miHoYo.GenshinImpact"
            ), env);
            assertEquals("sync-gpp-games.sh failed: " + res.output, 0, res.exitCode);

            String loggedProps = Files.exists(propLog) ? Files.readString(propLog, StandardCharsets.UTF_8) : "";
            assertEquals("Must never set props when opt-in is absent", "", loggedProps.trim());
            assertFalse("Product overlay must be cleaned", Files.exists(prodOverlay));
            assertFalse("System_ext overlay must be cleaned", Files.exists(sysextOverlay));
            assertFalse("Empty displayconfig dir must be removed",
                    Files.exists(modDir.resolve("system/product/etc/displayconfig")));
            assertFalse("Empty system_ext dir must be removed",
                    Files.exists(modDir.resolve("system/system_ext")));
            assertFalse("Legacy extra pkgs must be removed on cleanup", Files.exists(extraPkgs));
            assertTrue("Unrelated XML must stay untouched", Files.isRegularFile(permXml));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void syncGppGamesBlocksAllNonGameLeakageWithoutSqlite3AndRespectsStockFrc() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);

        // Run both on SM8635 (no stock FRC -> no props) and SM8750 (stock FRC -> props set)
        verifySyncLeakageAndProps(shBin, false);
        verifySyncLeakageAndProps(shBin, true);
    }

    @Test
    public void commonShPrefUpgradeDetectionHandlesMasterLegacyAndPartDisableSafely() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        Path sandbox = Files.createTempDirectory("xapps-common-prefs-");
        try {
            Path commonSh = resolveModuleFile("common.sh");
            String commonPosix = toPosixPath(shBin, commonSh);

            // 1. Missing files -> fail-closed (exit 1)
            assertEquals(1, runCommonPrefCheck(shBin, commonPosix,
                    sandbox.resolve("missing_hub.xml"), sandbox.resolve("missing_sec.xml"), sandbox.resolve("missing_st.xml")));

            // 2. kashi_game_all=false overrides stale gt_super_res=true -> false (exit 1)
            Path hubOn = writeFile(sandbox.resolve("hub_on.xml"),
                    "<map><boolean name=\"security\" value=\"true\" /></map>\n");
            Path secMasterOffChildOn = writeFile(sandbox.resolve("sec_master_off.xml"),
                    "<map><boolean name=\"kashi_game_all\" value=\"false\" /><boolean name=\"gt_super_res\" value=\"true\" /></map>\n");
            assertEquals(1, runCommonPrefCheck(shBin, commonPosix, hubOn, secMasterOffChildOn, sandbox.resolve("no_st.xml")));

            // 3. kashi_game_all=true but XSecurity part disabled (security=false) -> false (exit 1)
            Path hubOff = writeFile(sandbox.resolve("hub_off.xml"),
                    "<map><boolean name=\"security\" value=\"false\" /></map>\n");
            Path secMasterOn = writeFile(sandbox.resolve("sec_master_on.xml"),
                    "<map><boolean name=\"kashi_game_all\" value=\"true\" /></map>\n");
            assertEquals(1, runCommonPrefCheck(shBin, commonPosix, hubOff, secMasterOn, sandbox.resolve("no_st.xml")));

            // 4. kashi_game_all=true + security=true -> true (exit 0)
            assertEquals(0, runCommonPrefCheck(shBin, commonPosix, hubOn, secMasterOn, sandbox.resolve("no_st.xml")));

            // 5. Legacy XML (no kashi_game_all) with gt_super_res=true (reversed attr order) -> true (exit 0)
            Path secLegacyOn = writeFile(sandbox.resolve("sec_legacy_on.xml"),
                    "<map><boolean value=\"true\" name=\"gt_super_res\" /></map>\n");
            assertEquals(0, runCommonPrefCheck(shBin, commonPosix, hubOn, secLegacyOn, sandbox.resolve("no_st.xml")));

            // 6. Explicit state XML effective_opt_in=false overrides stale XML -> false (exit 1)
            Path stateOff = writeFile(sandbox.resolve("state_off.xml"),
                    "<map><boolean name=\"effective_opt_in\" value=\"false\" /></map>\n");
            assertEquals(1, runCommonPrefCheck(shBin, commonPosix, hubOn, secMasterOn, stateOff));

            // 7. Explicit state XML effective_opt_in=true -> true (exit 0)
            Path stateOn = writeFile(sandbox.resolve("state_on.xml"),
                    "<map><boolean name=\"effective_opt_in\" value=\"true\" /></map>\n");
            assertEquals(0, runCommonPrefCheck(shBin, commonPosix, hubOff, secMasterOffChildOn, stateOn));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void gppOptInSyncDecisionLifecycleAndRootCommandGeneration() {
        // Command builder checks
        String enableCmd = GppOptInSync.buildApplyCommand(true);
        assertTrue(enableCmd.contains("/data/adb/xapps_gpp_on"));
        assertTrue(enableCmd.contains("[ ! -L /data/adb/xapps_gpp_on ]"));
        assertTrue(enableCmd.contains("/data/adb/modules/xapps/sync-gpp-games.sh --no-kill"));
        assertTrue(enableCmd.contains("2>/dev/null > \"$tmp\""));
        assertFalse(enableCmd.contains("--cleanup"));

        String disableCmd = GppOptInSync.buildApplyCommand(false);
        assertTrue(disableCmd.contains("rm -f /data/adb/xapps_gpp_on"));
        assertTrue(disableCmd.contains("/data/adb/modules/xapps/sync-gpp-games.sh --cleanup --no-kill"));

        // Pure decision checks
        assertFalse(GppOptInSync.shouldEnableOptIn(null, null, null));
        assertFalse(GppOptInSync.shouldEnableOptIn(null, new InMemoryPrefs(), new InMemoryPrefs()));
        assertTrue(GppOptInSync.shouldEnableOptIn(
                null,
                new InMemoryPrefs(Map.of(Parts.SECURITY, true)),
                new InMemoryPrefs(Map.of(Features.KASHI_GAME_ALL, true))
        ));
        assertFalse(GppOptInSync.shouldEnableOptIn(
                null,
                new InMemoryPrefs(Map.of(Parts.SECURITY, false)),
                new InMemoryPrefs(Map.of(Features.KASHI_GAME_ALL, true))
        ));
        assertFalse(GppOptInSync.shouldEnableOptIn(
                null,
                new InMemoryPrefs(Map.of(Parts.SECURITY, true)),
                new InMemoryPrefs(Map.of(Features.KASHI_GAME_ALL, false, Features.GT_SUPER_RES, true))
        ));
        assertTrue(GppOptInSync.shouldEnableOptIn(
                null,
                new InMemoryPrefs(Map.of(Parts.SECURITY, true)),
                new InMemoryPrefs(Map.of(Features.GT_SUPER_RES, true))
        ));

        // Full listener lifecycle on Snapdragon device (hasGpp = true)
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.phoneDefault());
        Map<String, InMemoryPrefs> localStores = new HashMap<>();
        Context fakeContext = createPrefsContext(localStores);
        InMemoryPrefs remoteXapps = new InMemoryPrefs(Map.of(Parts.SECURITY, true));
        InMemoryPrefs remoteXsec = new InMemoryPrefs();
        List<String> executed = new ArrayList<>();
        GppOptInSync.CommandRunner recorder = (cmd, timeout) -> {
            executed.add(cmd);
            return true;
        };

        // 1. Fresh default-off install: initial bind triggers ZERO root calls
        GppOptInSync.attachPreferences(fakeContext, remoteXapps, remoteXsec, recorder, Runnable::run);
        assertTrue("Fresh default-off install must not invoke root", executed.isEmpty());
        assertFalse(GppOptInSync.isOptInEnabledLocally(fakeContext));

        // 2. First-run materializeDefaults writes false -> still ZERO root calls
        remoteXsec.edit()
                .putBoolean(Features.KASHI_GAME_ALL, false)
                .putBoolean(Features.GT_SUPER_RES, false)
                .putBoolean("defaults_materialized", true)
                .commit();
        assertTrue("materializeDefaults(false) must not invoke root", executed.isEmpty());
        assertFalse(GppOptInSync.isOptInEnabledLocally(fakeContext));

        // 3. User enables KASHI_GAME_ALL -> creates flag + runs --no-kill
        remoteXsec.edit().putBoolean(Features.KASHI_GAME_ALL, true).commit();
        assertEquals(1, executed.size());
        assertEquals(enableCmd, executed.get(0));
        assertTrue(GppOptInSync.isOptInEnabledLocally(fakeContext));

        // 4. Toggling an unrelated switch -> ZERO extra root calls
        remoteXsec.edit().putBoolean(Features.BATTERY_HEALTH, true).commit();
        assertEquals(1, executed.size());

        // 5. User turns XSecurity part OFF in Hub -> deletes flag + runs --cleanup --no-kill
        remoteXapps.edit().putBoolean(Parts.SECURITY, false).commit();
        assertEquals(2, executed.size());
        assertEquals(disableCmd, executed.get(1));
        assertFalse(GppOptInSync.isOptInEnabledLocally(fakeContext));

        // 6. User turns XSecurity part back ON while KASHI_GAME_ALL is still true -> re-enables flag
        remoteXapps.edit().putBoolean(Parts.SECURITY, true).commit();
        assertEquals(3, executed.size());
        assertEquals(enableCmd, executed.get(2));
        assertTrue(GppOptInSync.isOptInEnabledLocally(fakeContext));

        // 7. ConfigBackup clear() + restore without KASHI_GAME_ALL -> disables flag cleanly
        remoteXsec.edit().clear().putBoolean(Features.FIND_DEVICE, true).putBoolean(Features.BATTERY_HEALTH, true).commit();
        assertEquals(4, executed.size());
        assertEquals(disableCmd, executed.get(3));
        assertFalse(GppOptInSync.isOptInEnabledLocally(fakeContext));

        // 8. XRING O3 (hasGpp = false): toggling KASHI_GAME_ALL ON never invokes root or creates flag
        GppOptInSync.resetForTest();
        DeviceCapabilities.setTestOverride(DeviceCapabilities.Snapshot.pad9ProMaxPreset());
        executed.clear();
        localStores.clear();
        InMemoryPrefs xringXapps = new InMemoryPrefs(Map.of(Parts.SECURITY, true));
        InMemoryPrefs xringXsec = new InMemoryPrefs();
        GppOptInSync.attachPreferences(fakeContext, xringXapps, xringXsec, recorder, Runnable::run);
        xringXsec.edit().putBoolean(Features.KASHI_GAME_ALL, true).commit();
        assertTrue("XRING device must never run GPP root opt-in", executed.isEmpty());
        assertFalse(GppOptInSync.isOptInEnabledLocally(fakeContext));
    }

    @Test
    public void gameInstallReceiverEnforcesOptInLocallyAndInRootShellCommand() {
        String cmd = GameInstallReceiver.buildSyncCommand(List.of("com.miHoYo.GenshinImpact"), 6L);
        assertTrue("Command must require /data/adb/xapps_gpp_on file",
                cmd.contains("[ -f /data/adb/xapps_gpp_on ]"));
        assertTrue("Command must reject symlinked /data/adb/xapps_gpp_on",
                cmd.contains("[ ! -L /data/adb/xapps_gpp_on ]"));
        assertTrue(cmd.contains("/data/adb/modules/xapps/sync-gpp-games.sh --no-kill com.miHoYo.GenshinImpact"));

        Map<String, InMemoryPrefs> stores = new HashMap<>();
        Context ctx = createPrefsContext(stores);
        assertFalse("Default state without prefs must keep receiver opt-in disabled",
                GameInstallReceiver.isOptInEnabled(ctx));

        stores.put("xsecurity_switches", new InMemoryPrefs(Map.of(Features.KASHI_GAME_ALL, true)));
        stores.put("xapps_hub_switches", new InMemoryPrefs(Map.of(Parts.SECURITY, true)));
        assertTrue(GameInstallReceiver.isOptInEnabled(ctx));

        stores.put("xapps_hub_switches", new InMemoryPrefs(Map.of(Parts.SECURITY, false)));
        assertFalse("Disabled XSecurity part must block GameInstallReceiver opt-in",
                GameInstallReceiver.isOptInEnabled(ctx));

        stores.put("xapps_hub_switches", new InMemoryPrefs(Map.of(Parts.SECURITY, true)));
        stores.put(GppOptInSync.STATE_PREFS, new InMemoryPrefs(Map.of(GppOptInSync.KEY_EFFECTIVE_OPT_IN, false)));
        assertFalse("Explicit STATE_PREFS effective_opt_in=false must block receiver",
                GameInstallReceiver.isOptInEnabled(ctx));

        stores.put(GppOptInSync.STATE_PREFS, new InMemoryPrefs(Map.of(GppOptInSync.KEY_EFFECTIVE_OPT_IN, true)));
        assertTrue(GameInstallReceiver.isOptInEnabled(ctx));
    }

    // --- Helpers ---------------------------------------------------------------------------------

    private void assertPostFsDeviceProfile(
            String shBin,
            String label,
            Map<String, String> props,
            boolean optInPresent,
            boolean expectFrcPropsSet,
            boolean expectOverlayKept
    ) throws Exception {
        Path sandbox = Files.createTempDirectory("xapps-postfs-" + label + "-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Path propLog = sandbox.resolve("resetprop.log");
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);

            Map<String, String> allProps = new LinkedHashMap<>(props);
            allProps.putIfAbsent("ro.build.fingerprint", "Xiaomi/" + label + "/dev:16/TEST/1");
            setupPostFsSandbox(modDir, binDir, propLog, allProps);

            Path prodOverlay = writeFile(
                    modDir.resolve("system/product/etc/displayconfig/gpp_app_list"),
                    "# Auto-synced by XApps\ncom.miHoYo.GenshinImpact\n"
            );
            Path fakeGppBin = createExecutable(sandbox.resolve("fake_gppservice"), "#!/bin/sh\nexit 0\n");
            Path optInFile = adbDir.resolve("xapps_gpp_on");
            if (optInPresent) {
                writeFile(optInFile, "1\n");
            }

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_GPP_OPT_IN", toPosixPath(shBin, optInFile));
            env.put("XAPPS_GPP_BIN_SYSEXT", toPosixPath(shBin, fakeGppBin));
            env.put("XAPPS_GPP_BIN_VENDOR", toPosixPath(shBin, sandbox.resolve("missing_gpp")));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));

            ShellResult res = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("post-fs-data.sh"))), env);
            assertEquals("post-fs-data.sh failed for " + label + ": " + res.output, 0, res.exitCode);

            String loggedProps = Files.exists(propLog) ? Files.readString(propLog, StandardCharsets.UTF_8) : "";
            assertEquals(label + ": vendor.gpp.create_frc_extension expectation mismatch -> " + loggedProps,
                    expectFrcPropsSet, loggedProps.contains("vendor.gpp.create_frc_extension=1"));
            assertEquals(label + ": vendor.gpp.dynamic.settings.enable expectation mismatch -> " + loggedProps,
                    expectFrcPropsSet, loggedProps.contains("vendor.gpp.dynamic.settings.enable=1"));
            assertEquals(label + ": overlay retention mismatch", expectOverlayKept, Files.exists(prodOverlay));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private void verifySyncLeakageAndProps(String shBin, boolean stockHasFrc) throws Exception {
        Path sandbox = Files.createTempDirectory("xapps-sync-leak-" + (stockHasFrc ? "frc-" : "sm8635-"));
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Path propLog = sandbox.resolve("resetprop.log");
            Files.createDirectories(modDir);
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);

            Path optInFile = writeFile(adbDir.resolve("xapps_gpp_on"), "1\n");
            Path prodStock = writeFile(sandbox.resolve("stock/product/gpp_app_list"),
                    "# stock\ncom.tencent.tmgp.pubgmhd\n");
            Path sysextStock = writeFile(sandbox.resolve("stock/system_ext/gpp_app_list"),
                    "# stock\ncom.tencent.tmgp.pubgmhd\n");

            List<String> mustExclude = List.of(
                    "com.android.chrome",
                    "com.chrome.beta",
                    "com.microsoft.emmx",
                    "com.android.webview",
                    "com.google.android.webview",
                    "org.chromium.webview_shell",
                    "com.github.android",
                    "org.mozilla.firefox",
                    "org.mozilla.fenix",
                    "com.brave.browser",
                    "com.opera.browser",
                    "com.opera.gx",
                    "com.vivaldi.browser",
                    "com.kiwibrowser.browser",
                    "com.UCMobile",
                    "com.UCMobile.intl",
                    "mark.via",
                    "mark.via.gp",
                    "com.quark.browser",
                    "com.baidu.searchbox",
                    "com.baidu.browser.apps",
                    "org.adblockplus.browser",
                    "com.duckduckgo.mobile.android",
                    "com.yandex.browser",
                    "com.whatsapp",
                    "org.telegram.messenger",
                    "com.discord",
                    "com.mobile.legends",
                    "com.example.randomnotes",
                    "com.mybank.wallet"
            );
            List<String> realGames = List.of(
                    "com.miHoYo.GenshinImpact",
                    "com.kurogame.wutheringwaves.global",
                    "com.tencent.tmgp.sgame"
            );
            List<String> allPm3 = new ArrayList<>();
            allPm3.addAll(mustExclude);
            allPm3.addAll(realGames);

            // Simulate raw SQLite gamebooster.db containing quickreply_table browsers/tools AND games.
            ByteArrayOutputStream dbBytes = new ByteArrayOutputStream();
            dbBytes.write("SQLite format 3\0".getBytes(StandardCharsets.US_ASCII));
            for (String p : allPm3) {
                dbBytes.write(0);
                dbBytes.write(0x1b);
                dbBytes.write(p.getBytes(StandardCharsets.UTF_8));
                dbBytes.write("AppLabel".getBytes(StandardCharsets.UTF_8));
                dbBytes.write(0);
            }
            Path fakeDb = sandbox.resolve("gamebooster.db");
            Files.write(fakeDb, dbBytes.toByteArray());

            // Seed legacy EXTRA_PKGS with polluted non-game entries to verify pruning too.
            writeFile(adbDir.resolve("xapps_gpp_extra_pkgs"),
                    "com.github.android\ncom.brave.browser\ncom.UCMobile.intl\ncom.miHoYo.GenshinImpact\n");

            Map<String, String> pkgDumps = new LinkedHashMap<>();
            pkgDumps.put("com.kurogame.wutheringwaves.global",
                    "  pkgFlags=[ HAS_CODE ALLOW_CLEAR_USER_DATA IS_GAME ]\n");
            pkgDumps.put("com.tencent.tmgp.sgame",
                    "  pkgFlags=[ HAS_CODE ]\n  category=0\n");
            pkgDumps.put("com.example.randomnotes",
                    "  pkgFlags=[ HAS_CODE ALLOW_CLEAR_USER_DATA ]\n  category=7\n");
            pkgDumps.put("com.mybank.wallet",
                    "  pkgFlags=[ HAS_CODE ]\n  category=-1\n");

            Map<String, String> props = new LinkedHashMap<>();
            props.put("ro.board.platform", stockHasFrc ? "sun" : "pineapple");
            props.put("ro.soc.manufacturer", "Qualcomm");
            props.put("ro.product.device", stockHasFrc ? "xuanyuan" : "peridot");
            props.put("ro.vendor.display.gppservice.support", "true");
            props.put("ro.build.fingerprint", "Xiaomi/test/dev:16/TEST/1");
            if (stockHasFrc) {
                props.put("ro.vendor.gpp.frc.support", "true");
            }

            setupMockCommands(
                    binDir,
                    propLog,
                    props,
                    allPm3,
                    List.of("com.miHoYo.GenshinImpact", "com.android.chrome", "com.github.android"),
                    pkgDumps
            );
            Path fakeGppBin = createExecutable(sandbox.resolve("fake_gppservice"), "#!/bin/sh\nexit 0\n");

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_GPP_OPT_IN", toPosixPath(shBin, optInFile));
            env.put("XAPPS_GPP_PROD_LIST", toPosixPath(shBin, prodStock));
            env.put("XAPPS_GPP_SYSEXT_LIST", toPosixPath(shBin, sysextStock));
            env.put("XAPPS_GPP_GB_DB", toPosixPath(shBin, fakeDb));
            env.put("XAPPS_GPP_BIN_SYSEXT", toPosixPath(shBin, fakeGppBin));
            env.put("XAPPS_GPP_BIN_VENDOR", toPosixPath(shBin, sandbox.resolve("missing_gpp")));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));
            env.put("XAPPS_NO_SQLITE3", "1");

            ShellResult res = runShell(shBin, List.of(
                    toPosixPath(shBin, resolveModuleFile("sync-gpp-games.sh")),
                    "--no-kill",
                    "com.github.android",
                    "org.mozilla.firefox",
                    "com.UCMobile.intl",
                    "mark.via.gp"
            ), env);
            assertEquals("sync-gpp-games.sh failed: " + res.output, 0, res.exitCode);

            String loggedProps = Files.exists(propLog) ? Files.readString(propLog, StandardCharsets.UTF_8) : "";
            assertEquals("vendor.gpp.create_frc_extension mismatch (stockHasFrc=" + stockHasFrc + "): " + loggedProps,
                    stockHasFrc, loggedProps.contains("vendor.gpp.create_frc_extension=1"));
            assertEquals("vendor.gpp.dynamic.settings.enable mismatch (stockHasFrc=" + stockHasFrc + "): " + loggedProps,
                    stockHasFrc, loggedProps.contains("vendor.gpp.dynamic.settings.enable=1"));

            Path outProd = modDir.resolve("system/product/etc/displayconfig/gpp_app_list");
            Path outSysExt = modDir.resolve("system/system_ext/etc/gpp_app_list");
            assertTrue("Product overlay must be generated when opt-in is enabled", Files.isRegularFile(outProd));
            assertTrue("System_ext overlay must be generated when opt-in is enabled", Files.isRegularFile(outSysExt));

            Set<String> lines = readNonCommentLines(outProd);
            assertEquals(lines, readNonCommentLines(outSysExt));

            assertTrue("Stock entry must be preserved", lines.contains("com.tencent.tmgp.pubgmhd"));
            for (String game : realGames) {
                assertTrue("Verified game must be included: " + game + " (actual=" + lines + ")",
                        lines.contains(game));
            }
            for (String forbidden : mustExclude) {
                assertFalse("Non-game / excluded package leaked into gpp_app_list: " + forbidden,
                        lines.contains(forbidden));
            }
        } finally {
            deleteRecursively(sandbox);
        }
    }

    /** Powered-off finding is only promised where the vendor manifest lists the Bluetooth finder HAL. */
    @Test
    public void postFsDataDeclaresPoweredOffFindingOnlyWithTheFinderHal() throws Exception {
        assertTrue(postFsPropsWithVendorManifest("android.hardware.bluetooth.finder")
                .contains("persist.bluetooth.finder.supported"));
        assertFalse(postFsPropsWithVendorManifest("android.hardware.bluetooth.audio")
                .contains("persist.bluetooth.finder.supported"));
        assertFalse(postFsPropsWithVendorManifest(null).contains("persist.bluetooth.finder.supported"));
    }

    /**
     * One file below system/vendor or system/odm makes overlay mount modules cover that whole partition, GPU
     * driver included. That is what separated the crashing Chrome of #6 from a working one.
     */
    @Test
    public void audioPatchIsMountedFileByFileAndNeverThroughVendorOrOdm() throws Exception {
        Path module = resolveModuleFile("post-fs-data.sh").getParent();
        for (String dir : new String[] {"system/vendor", "system/odm", "vendor", "odm"}) {
            assertFalse("module/" + dir + " must not exist", Files.exists(module.resolve(dir)));
        }
        String prepare = Files.readString(resolveModuleFile("prepare-audio.sh"), StandardCharsets.UTF_8);
        String postFs = Files.readString(resolveModuleFile("post-fs-data.sh"), StandardCharsets.UTF_8);
        assertTrue(prepare.contains("target=\"$MODDIR/audio-patched/$rel\""));
        assertTrue(postFs.contains("\"$MODDIR/audio-patched/$part/etc/audio\"/*/resourcemanager*.xml"));
        for (String script : new String[] {prepare, postFs}) {
            assertFalse(script.contains("$MODDIR/system/$rel"));
            assertFalse(script.contains("$MODDIR/system/vendor"));
            assertFalse(script.contains("$MODDIR/system/odm"));
        }
    }

    /** Only the file named after the phone's own sound card matters; those of Qualcomm's test boards do not. */
    @Test
    public void audioPatchSkipsOnlyTheFilesOfOtherKnownBoards() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        String prepare = Files.readString(resolveModuleFile("prepare-audio.sh"), StandardCharsets.UTF_8);
        String functions = prepare.substring(prepare.indexOf("is_this_board() {"), prepare.indexOf("BOARD_FOUND=0"));
        String[][] cases = {
                {"sun_mtp", "/odm/etc/audio/sku_sun/resourcemanager_sun_mtp.xml", "keep"},
                {"sun_mtp", "/vendor/etc/audio/sku_sun/resourcemanager_sun_qrd.xml", "skip"},
                {"sun_mtp", "/vendor/etc/audio/sku_sun/resourcemanager_sun_qrd_sku2.xml", "skip"},
                {"sun_mtp", "/vendor/etc/audio/sku_sun/resourcemanager_sun_cdp.xml", "skip"},
                {"canoe_mtp", "/vendor/etc/audio/sku_alor/resourcemanager_alor_mtp.xml", "skip"},
                {"sun_qrd_sku2", "/vendor/etc/audio/sku_sun/resourcemanager_sun_qrd.xml", "keep"},
                {"sun_mtp", "/odm/etc/audio/sku_sun/resourcemanager_sun_mtp_dada.xml", "keep"},
                {"sun_mtp", "/odm/etc/audio/sku_sun/resourcemanager_sun_dada.xml", "keep"},
                {"sun_mtp", "/odm/etc/resourcemanager.xml", "keep"},
        };
        Path sandbox = Files.createTempDirectory("xapps-audio-board-");
        try {
            Path cards = writeFile(sandbox.resolve("cards"),
                    " 0 [sunmtpsndcard  ]: sun-mtp-snd-car - sun-mtp-snd-card\n                      sun-mtp-snd-card\n");
            String readBoard = prepare.lines().filter(line -> line.startsWith("BOARD=$(sed")).findFirst().orElseThrow()
                    .replace("/proc/asound/cards", shellQuote(toPosixPath(shBin, cards)));
            StringBuilder script = new StringBuilder(functions).append(readBoard).append("\necho \"$BOARD\"\n");
            for (String[] c : cases) {
                script.append("BOARD=").append(c[0]).append("; if is_other_board ").append(c[1])
                        .append("; then echo skip; else echo keep; fi\n");
            }
            Path file = writeFile(sandbox.resolve("boards.sh"), script.toString());
            String[] results = runShell(shBin, List.of(toPosixPath(shBin, file)), Map.of()).output.trim().split("\\s+");
            assertEquals(cases.length + 1, results.length);
            assertEquals("sun_mtp", results[0]);
            for (int i = 0; i < cases.length; i++) {
                assertEquals(cases[i][0] + " " + cases[i][1], cases[i][2], results[i + 1]);
            }
        } finally {
            deleteRecursively(sandbox);
        }
    }

    /** KernelSU's meta-overlayfs keeps what an update dropped: audio files from build 153 would bring #6 back. */
    @Test
    public void installSetsOldPartitionsOfTheMountModulesCopyAside() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        String customize = Files.readString(resolveModuleFile("customize.sh"), StandardCharsets.UTF_8);
        String boot = Files.readString(resolveModuleFile("boot-completed.sh"), StandardCharsets.UTF_8);
        String path = "/data/adb/metamodule/mnt/xapps";
        int start = customize.indexOf("old_copy=" + path + "\n");
        int delete = boot.indexOf("rm -rf " + path + "/");
        assertTrue(start > 0 && delete > 0);
        Path sandbox = Files.createTempDirectory("xapps-old-copy-");
        try {
            Path copy = sandbox.resolve("mnt/xapps");
            Path install = writeFile(sandbox.resolve("install.sh"), "set -e\n"
                    + customize.substring(start, customize.indexOf("\n#", start) + 1).replace(path, toPosixPath(shBin, copy)));
            Path booted = writeFile(sandbox.resolve("booted.sh"), "set -e\n"
                    + boot.substring(delete, boot.indexOf('\n', delete) + 1).replace(path, toPosixPath(shBin, copy)));
            List<String> dropped = List.of("odm/etc/audio/sku_canoe/resourcemanager_canoe_mtp.xml",
                    "system_ext/etc/gpp_app_list", "vendor/etc/audio/sku_canoe/resourcemanager_canoe_mtp.xml");
            List<String> kept = List.of("product/etc/permissions/xgoogle-hyperos.xml",
                    "system/priv-app/GoogleQuickSearchBox/base.apk");
            for (String file : dropped) writeFile(copy.resolve(file), "x\n");
            for (String file : kept) writeFile(copy.resolve(file), "x\n");
            writeFile(copy.resolve("product/etc/displayconfig/gpp_app_list"), "x\n");
            Path other = writeFile(sandbox.resolve("mnt/other/vendor/etc/a.xml"), "x\n");

            // The second install without a reboot in between has nothing left to rename.
            for (int i = 0; i < 2; i++) {
                ShellResult result = runShell(shBin, List.of(toPosixPath(shBin, install)), Map.of());
                assertEquals(result.output, 0, result.exitCode);
                for (String partition : List.of("vendor", "odm", "system_ext")) {
                    assertFalse("even an empty folder covers the partition", Files.exists(copy.resolve(partition)));
                }
                List<String> files = new ArrayList<>(kept);
                for (String file : dropped) files.add("old-" + file.replaceFirst("/", ".PID/"));
                files.sort(null);
                assertEquals("still mounted until the reboot, so nothing may be deleted yet", files, relativeFiles(copy));
            }

            assertEquals(0, runShell(shBin, List.of(toPosixPath(shBin, booted)), Map.of()).exitCode);
            assertEquals(kept, relativeFiles(copy));
            assertTrue("other modules are not ours", Files.exists(other));

            deleteRecursively(sandbox.resolve("mnt"));
            for (Path script : List.of(install, booted)) {
                assertEquals("no such mount module", 0, runShell(shBin, List.of(toPosixPath(shBin, script)), Map.of()).exitCode);
            }
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private static List<String> relativeFiles(Path dir) throws IOException {
        try (var files = Files.walk(dir)) {
            return files.filter(Files::isRegularFile)
                    .map(f -> dir.relativize(f).toString().replace('\\', '/').replaceFirst("^(old-[a-z_]+)\\.\\d+/", "$1.PID/"))
                    .sorted().toList();
        }
    }

    /** The Global ROM gives Android Auto its projection role itself, and removing XApps must not take that away. */
    @Test
    public void androidAutoRoleIsTakenBackOnlyWhereItWasGivenHere() throws Exception {
        assertEquals("", autoRoleSteps(true, true));
        assertEquals("add remove", autoRoleSteps(false, true));
        assertEquals("a refused role is not ours", "add", autoRoleSteps(false, false));
    }

    private String autoRoleSteps(boolean held, boolean accepted) throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        String boot = Files.readString(resolveModuleFile("boot-completed.sh"), StandardCharsets.UTF_8);
        String uninstall = Files.readString(resolveModuleFile("uninstall.sh"), StandardCharsets.UTF_8);
        int give = boot.indexOf("    if ! cmd role get-role-holders --user 0 \"$role\"");
        int read = uninstall.indexOf("auto_role_ours=0\n");
        int take = uninstall.indexOf("    if [ \"$auto_role_ours\" = \"1\" ]; then\n");
        assertTrue(give > 0 && read > 0 && take > read);
        Path sandbox = Files.createTempDirectory("xapps-auto-role-");
        try {
            Files.createDirectories(sandbox.resolve("data/adb"));
            Path log = writeFile(sandbox.resolve("log"), "");
            String script = "cmd() {\n    case \"$2 $5 $6\" in\n"
                    + "        'get-role-holders android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION ')"
                    + (held ? " echo com.google.android.projection.gearhead" : "") + " ;;\n"
                    + "        *'-role-holder android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION com.google.android.projection.gearhead')\n"
                    + "            echo \"${2%-role-holder}\" >> " + shellQuote(toPosixPath(shBin, log)) + "\n"
                    + "            return " + (accepted ? 0 : 255) + " ;;\n    esac\n}\n"
                    + "role=android.app.role.SYSTEM_AUTOMOTIVE_PROJECTION\n"
                    + boot.substring(give, boot.indexOf("\nfi\n", give) + 1)
                    // The records are read and deleted before the background part that takes the role back.
                    + uninstall.substring(read, uninstall.indexOf("\n# HyperOS: restore", read) + 1)
                    + uninstall.substring(take, uninstall.indexOf("\n    fi\n", take) + 8);
            Path file = writeFile(sandbox.resolve("run.sh"), script.replace("/data/", toPosixPath(shBin, sandbox) + "/data/"));
            ShellResult result = runShell(shBin, List.of(toPosixPath(shBin, file)), Map.of());
            assertEquals(result.output, 0, result.exitCode);
            assertFalse("the record must not outlive the module", Files.exists(sandbox.resolve("data/adb/xapps_android_auto_role")));
            return Files.readString(log, StandardCharsets.UTF_8).trim().replaceAll("\\s+", " ");
        } finally {
            deleteRecursively(sandbox);
        }
    }

    /**
     * Every start of the audio service must find the patched config, also hours after boot (the stock one costs
     * Hey Google with the screen off), while Android 17's second zygote must not show apps our mounts.
     * M: mounted, U: unmounted, N/D: NoMount rule added/deleted, S: hold, W: wait for the service to restart.
     */
    @Test
    public void audioConfigIsBackForEveryRestartOfTheAudioService() throws Exception {
        assertEquals("KernelSU hides the mounts where no second zygote runs", "", audioSteps(false, "", "", 9, false));
        assertEquals("NoMount serves the file without a mount", "UN", audioSteps(true, "works", "", 9, false));
        assertEquals("a NoMount rule without effect is taken back", "UNDMSUWMSUWM", audioSteps(true, "broken", "", 1, false));
        assertEquals("mounted again at every restart", "SUWMSUWMSUWM", audioSteps(true, "", "", 2, false));
        assertEquals("a resetprop that cannot wait leaves the mount", "SUWM", audioSteps(true, "", "", 0, false));
        assertEquals("a service faster than us keeps the mount", "SUWM", audioSteps(true, "", "", 9, true));
        for (String shown : List.of(
                "367 136 0:142 / /product/priv-app rw shared:76 - overlay KSU ro,lowerdir=/mnt/a/xapps/system/product/priv-app",
                "367 136 0:142 / /product/priv-app rw shared:76 - overlay overlay ro,lowerdir=/data/adb/modules/a/system",
                "367 136 254:62 /adb/modules/a/system/etc/hosts /system/etc/hosts rw shared:76 - f2fs /dev/block/dm-62 rw")) {
            assertEquals("other modules' mounts show anyway: " + shown, "", audioSteps(true, "", shown, 9, false));
        }
    }

    private String audioSteps(boolean secondZygote, String noMount, String otherMount, int restarts, boolean late)
            throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        String boot = Files.readString(resolveModuleFile("boot-completed.sh"), StandardCharsets.UTF_8);
        int start = boot.indexOf("audio_mounts() {");
        int end = boot.indexOf("\nkeep_audio_config > /dev/null 2>&1 &\n", start);
        assertTrue("it must run in the background", start > 0 && end > start);
        Path sandbox = Files.createTempDirectory("xapps-audio-config-");
        try {
            String file = "etc/audio/sku_canoe/resourcemanager_canoe_mtp.xml";
            Path mod = sandbox.resolve("mod");
            writeFile(mod.resolve("audio-patched/odm/" + file), "<a/>\n");
            writeFile(mod.resolve("audio-patched/odm/" + file + ".sha256"), "0\n");
            // Patched, but not mounted at this boot (e.g. the stock file changed): must be left alone.
            writeFile(mod.resolve("audio-patched/vendor/etc/audio/sku_canoe/resourcemanager_canoe_qrd.xml"), "<a/>\n");
            writeFile(mod.resolve("mount-google.sh"),
                    "is_nomount_active() { _nm_dir=\"$MODDIR/nomount\"; return " + (noMount.isEmpty() ? 1 : 0) + "; }\n");
            createExecutable(mod.resolve("nomount/bin/nm"), "#!/bin/sh\n[ \"$1 $3\" = \"rule /odm/" + file + "\" ] || exit 9\n"
                    + "[ \"$2\" = add ] && printf N\n[ \"$2\" = del ] && printf D\nexit 0\n");

            Path proc = sandbox.resolve("proc");
            writeFile(proc.resolve("mounts"), "/dev/block/dm-62 /data f2fs rw 0 0\n"
                    + "/dev/block/dm-62 /odm/" + file + " f2fs ro 0 0\n"
                    + "/dev/block/dm-62 /odm/" + file + ".other f2fs ro 0 0\n");
            writeFile(proc.resolve("1/mountinfo"), "39 1 254:3 / / ro shared:1 - erofs /dev/block/dm-3 ro\n"
                    + "360 136 254:62 /adb/modules/xapps/audio-patched/odm/" + file + " /odm/" + file
                    + " ro shared:75 - f2fs /dev/block/dm-62 rw\n" + otherMount + "\n");
            writeFile(proc.resolve("50/maps"), "7f00 r-xp /vendor/lib64/libcodec2_audio.so\n");
            writeFile(proc.resolve("100/maps"), "7f00 r-xp /vendor/lib64/libar-pal.so\n");
            Path pid = writeFile(sandbox.resolve("pid"), "100\n");
            Path left = writeFile(sandbox.resolve("left"), restarts + "\n");
            String pidFile = shellQuote(toPosixPath(shBin, pid));
            String leftFile = shellQuote(toPosixPath(shBin, left));
            Path bin = sandbox.resolve("bin");
            createExecutable(bin.resolve("resetprop"), "#!/bin/sh\n"
                    + "[ \"$1 $2\" = '-w init.svc_debug_pid.vendor.audio-hal-aidl' ] || exit 9\nprintf W\n"
                    + "read pid < " + pidFile + "; read left < " + leftFile + "\n"
                    + "[ \"$3\" = \"$pid\" ] && [ \"$left\" -gt 0 ] || exit 1\n"
                    + "echo $((left - 1)) > " + leftFile + "; echo $((pid + 1)) > " + pidFile + "\n");

            String audio = "\"${1#/odm/}\" = " + shellQuote(file);
            Path script = writeFile(sandbox.resolve("run.sh"),
                    "MODDIR=" + shellQuote(toPosixPath(shBin, mod)) + "\n"
                            + "pidof() { return " + (secondZygote ? 0 : 1) + "; }\n"
                            + "readlink() { echo \"$2\"; }\n"
                            + "getprop() {\n    read pid < " + pidFile + "\n    case \"$1\" in\n"
                            + "        '') echo '[init.svc_debug_pid.vendor-qti-media-c2audio-hal-1-0]: [50]'\n"
                            + "            echo \"[init.svc_debug_pid.vendor.audio-hal-aidl]: [$pid]\" ;;\n"
                            + "        *c2audio*) echo 50 ;;\n        *audio-hal-aidl) echo \"$pid\" ;;\n    esac\n}\n"
                            + "mount() { shift 3; [ " + audio + " ] && printf M || printf '?'; }\n"
                            + "umount() { [ " + audio + " ] && printf U || printf '?'; }\n"
                            + "cmp() { return " + ("works".equals(noMount) ? 0 : 1) + "; }\n"
                            + "sleep() { printf S; }\n"
                            + "ls() { " + (late ? "echo 'lrwx 99 -> /dev/snd/controlC0'" : ":") + "; }\n"
                            + boot.substring(start, end + 1).replace("/proc/", toPosixPath(shBin, proc) + "/")
                            + "keep_audio_config\n");
            ShellResult result = runShell(shBin, List.of(toPosixPath(shBin, script)),
                    Map.of("PATH", toPosixPath(shBin, bin)));
            assertEquals(result.output, 0, result.exitCode);
            return result.output.trim();
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private String postFsPropsWithVendorManifest(String hal) throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull(shBin);
        Path sandbox = Files.createTempDirectory("xapps-postfs-finder-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Path rootDir = sandbox.resolve("root");
            Path propLog = sandbox.resolve("resetprop.log");
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);
            Files.createDirectories(rootDir);
            setupPostFsSandbox(modDir, binDir, propLog, Map.of("ro.product.device", "xuanyuan"));
            if (hal != null) {
                Path manifests = rootDir.resolve("vendor/etc/vintf/manifest");
                writeFile(manifests.resolve("a-other.xml"), "<manifest><hal><name>android.hardware.nfc</name></hal></manifest>\n");
                writeFile(manifests.resolve("b-bluetooth.xml"), "<manifest><hal><name>" + hal + "</name></hal></manifest>\n");
            }

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_VINTF_ROOT", toPosixPath(shBin, rootDir));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));

            ShellResult res = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("post-fs-data.sh"))), env);
            assertEquals("post-fs-data.sh failed: " + res.output, 0, res.exitCode);
            return Files.exists(propLog) ? Files.readString(propLog, StandardCharsets.UTF_8) : "";
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private void setupPostFsSandbox(Path modDir, Path binDir, Path propLog, Map<String, String> props) throws Exception {
        Files.createDirectories(modDir);
        Files.copy(resolveModuleFile("post-fs-data.sh"), modDir.resolve("post-fs-data.sh"));
        writeFile(modDir.resolve("mount-google.sh"),
                "apply_google_mount_choice() { return 1; }\nprepare_google_mount() { return 0; }\n");
        setupMockCommands(binDir, propLog, props, List.of(), List.of(), Map.of());
    }

    private void setupMockCommands(
            Path binDir,
            Path propLog,
            Map<String, String> props,
            List<String> pm3Packages,
            List<String> dumpsysGamePackages,
            Map<String, String> dumpsysPackageOutputs
    ) throws Exception {
        StringBuilder getprop = new StringBuilder("#!/bin/sh\ncase \"$1\" in\n");
        for (Map.Entry<String, String> e : props.entrySet()) {
            getprop.append("  ").append(shellQuote(e.getKey())).append(") printf '%s\\n' ")
                    .append(shellQuote(e.getValue())).append(" ;;\n");
        }
        getprop.append("  *) ;;\nesac\n");
        createExecutable(binDir.resolve("getprop"), getprop.toString());

        String shBin = resolvePosixSh();
        String resetprop = "#!/bin/sh\nprintf '%s=%s\\n' \"$1\" \"$2\" >> "
                + shellQuote(toPosixPath(shBin, propLog)) + "\nexit 0\n";
        createExecutable(binDir.resolve("resetprop"), resetprop);
        createExecutable(binDir.resolve("chcon"), "#!/bin/sh\nexit 0\n");
        createExecutable(binDir.resolve("chown"), "#!/bin/sh\nexit 0\n");
        createExecutable(binDir.resolve("settings"), "#!/bin/sh\nprintf '0\\n'\nexit 0\n");

        StringBuilder pm = new StringBuilder("#!/bin/sh\nif [ \"$1\" = \"list\" ] && [ \"$2\" = \"packages\" ]; then\n");
        for (String pkg : pm3Packages) {
            pm.append("  printf 'package:%s\\n' ").append(shellQuote(pkg)).append("\n");
        }
        pm.append("  exit 0\nfi\nexit 0\n");
        createExecutable(binDir.resolve("pm"), pm.toString());

        StringBuilder dumpsys = new StringBuilder("#!/bin/sh\n");
        dumpsys.append("if [ \"$1\" = \"-t\" ]; then shift 2; fi\n");
        dumpsys.append("if [ \"$1\" = \"game\" ]; then\n");
        for (String pkg : dumpsysGamePackages) {
            dumpsys.append("  printf '  package %s mode=1\\n' ").append(shellQuote(pkg)).append("\n");
        }
        dumpsys.append("  exit 0\nfi\n");
        dumpsys.append("if [ \"$1\" = \"package\" ]; then\n  case \"$2\" in\n");
        for (Map.Entry<String, String> e : dumpsysPackageOutputs.entrySet()) {
            dumpsys.append("    ").append(shellQuote(e.getKey())).append(") printf '%s' ")
                    .append(shellQuote(e.getValue())).append(" ;;\n");
        }
        dumpsys.append("    *) ;;\n  esac\n  exit 0\nfi\nexit 0\n");
        createExecutable(binDir.resolve("dumpsys"), dumpsys.toString());
    }

    private int runCommonPrefCheck(String shBin, String commonPosix, Path hubXml, Path secXml, Path stateXml) throws Exception {
        String cmd = ". " + shellQuote(commonPosix) + " && is_gpp_opt_in_enabled_in_prefs "
                + shellQuote(toPosixPath(shBin, hubXml)) + " "
                + shellQuote(toPosixPath(shBin, secXml)) + " "
                + shellQuote(toPosixPath(shBin, stateXml));
        return runShell(shBin, List.of("-c", cmd), Map.of()).exitCode;
    }

    private static Set<String> readNonCommentLines(Path file) throws IOException {
        Set<String> out = new LinkedHashSet<>();
        for (String line : Files.readAllLines(file, StandardCharsets.UTF_8)) {
            String t = line.trim();
            if (!t.isEmpty() && !t.startsWith("#")) {
                out.add(t);
            }
        }
        return out;
    }

    static Path resolveModuleFile(String name) {
        Path rel = Path.of("module", name);
        if (Files.isRegularFile(rel)) return rel.toAbsolutePath().normalize();
        return Path.of("..", "module", name).toAbsolutePath().normalize();
    }

    static String resolvePosixSh() {
        String os = System.getProperty("os.name", "").toLowerCase(Locale.ROOT);
        if (os.contains("win")) {
            String[] candidates = {
                    "C:\\Program Files\\Git\\usr\\bin\\sh.exe",
                    "C:\\Program Files (x86)\\Git\\usr\\bin\\sh.exe",
                    "C:\\Program Files\\Git\\bin\\sh.exe",
                    "C:\\Program Files (x86)\\Git\\bin\\sh.exe"
            };
            for (String c : candidates) {
                if (new File(c).isFile()) return c;
            }
            return null;
        }
        return new File("/bin/sh").isFile() ? "/bin/sh" : "sh";
    }

    static String toPosixPath(String shBin, Path path) {
        String abs = path.toAbsolutePath().normalize().toString();
        if (shBin != null && shBin.toLowerCase(Locale.ROOT).endsWith(".exe")) {
            String normalized = abs.replace('\\', '/');
            Matcher m = Pattern.compile("^([A-Za-z]):/(.*)$").matcher(normalized);
            if (m.matches()) {
                return "/" + m.group(1).toLowerCase(Locale.ROOT) + "/" + m.group(2);
            }
            return normalized;
        }
        return abs;
    }

    static String shellQuote(String s) {
        return "'" + s.replace("'", "'\\''") + "'";
    }

    static Path writeFile(Path path, String content) throws IOException {
        Files.createDirectories(path.getParent());
        Files.write(path, content.getBytes(StandardCharsets.UTF_8));
        return path;
    }

    static Path createExecutable(Path path, String content) throws IOException {
        writeFile(path, content);
        path.toFile().setExecutable(true, false);
        return path;
    }

    static final class ShellResult {
        final int exitCode;
        final String output;

        ShellResult(int exitCode, String output) {
            this.exitCode = exitCode;
            this.output = output;
        }
    }

    static ShellResult runShell(String shBin, List<String> args, Map<String, String> extraEnv) throws Exception {
        List<String> cmd = new ArrayList<>();
        cmd.add(shBin);
        String explicitPath = extraEnv.get("PATH");
        String shDir = toPosixPath(shBin, Path.of(shBin).getParent());
        if (explicitPath != null && !explicitPath.isEmpty()) {
            StringBuilder script = new StringBuilder();
            script.append("PATH=").append(shellQuote(explicitPath + ":" + shDir + ":/usr/bin:/bin")).append(":\"$PATH\"; export PATH; ");
            script.append("exec sh");
            for (String a : args) {
                script.append(' ').append(shellQuote(a));
            }
            cmd.add("-c");
            cmd.add(script.toString());
        } else if (!args.isEmpty() && "-c".equals(args.get(0)) && args.size() == 2) {
            cmd.add("-c");
            cmd.add("PATH=" + shellQuote(shDir + ":/usr/bin:/bin") + ":\"$PATH\"; export PATH; " + args.get(1));
        } else {
            cmd.addAll(args);
        }
        ProcessBuilder pb = new ProcessBuilder(cmd);
        pb.redirectErrorStream(true);
        for (Map.Entry<String, String> e : extraEnv.entrySet()) {
            if (!"PATH".equals(e.getKey())) {
                pb.environment().put(e.getKey(), e.getValue());
            }
        }
        Process proc = pb.start();
        proc.getOutputStream().close();
        ByteArrayOutputStream out = new ByteArrayOutputStream();
        try (InputStream in = proc.getInputStream()) {
            byte[] buf = new byte[4096];
            int n;
            while ((n = in.read(buf)) >= 0) {
                out.write(buf, 0, n);
            }
        }
        assertTrue("Shell command timed out: " + cmd, proc.waitFor(20, TimeUnit.SECONDS));
        return new ShellResult(proc.exitValue(), out.toString(StandardCharsets.UTF_8));
    }

    static void deleteRecursively(Path root) {
        if (root == null || !Files.exists(root)) return;
        try {
            Files.walk(root)
                    .sorted((a, b) -> b.compareTo(a))
                    .forEach(p -> {
                        try {
                            Files.deleteIfExists(p);
                        } catch (IOException ignored) { }
                    });
        } catch (IOException ignored) { }
    }

    private static Context createPrefsContext(Map<String, InMemoryPrefs> stores) {
        return new ContextWrapper(null) {
            @Override
            public Context getApplicationContext() {
                return this;
            }

            @Override
            public SharedPreferences getSharedPreferences(String name, int mode) {
                return stores.computeIfAbsent(name, k -> new InMemoryPrefs());
            }
        };
    }

    private static final class InMemoryPrefs implements SharedPreferences {
        private final Map<String, Object> map = new LinkedHashMap<>();
        private final CopyOnWriteArrayList<OnSharedPreferenceChangeListener> listeners = new CopyOnWriteArrayList<>();

        InMemoryPrefs() { }

        InMemoryPrefs(Map<String, ?> initial) {
            map.putAll(initial);
        }

        @Override public Map<String, ?> getAll() { return new LinkedHashMap<>(map); }
        @Override public String getString(String key, String def) { Object v = map.get(key); return v instanceof String ? (String) v : def; }
        @SuppressWarnings("unchecked")
        @Override public Set<String> getStringSet(String key, Set<String> def) { Object v = map.get(key); return v instanceof Set<?> ? new HashSet<>((Set<String>) v) : def; }
        @Override public int getInt(String key, int def) { Object v = map.get(key); return v instanceof Integer ? (Integer) v : def; }
        @Override public long getLong(String key, long def) { Object v = map.get(key); return v instanceof Long ? (Long) v : def; }
        @Override public float getFloat(String key, float def) { Object v = map.get(key); return v instanceof Float ? (Float) v : def; }
        @Override public boolean getBoolean(String key, boolean def) { Object v = map.get(key); return v instanceof Boolean ? (Boolean) v : def; }
        @Override public boolean contains(String key) { return map.containsKey(key); }
        @Override public void registerOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { if (l != null && !listeners.contains(l)) listeners.add(l); }
        @Override public void unregisterOnSharedPreferenceChangeListener(OnSharedPreferenceChangeListener l) { listeners.remove(l); }

        @Override
        public Editor edit() {
            return new Editor() {
                private boolean clearAll;
                private final Map<String, Object> puts = new LinkedHashMap<>();
                private final Set<String> removes = new LinkedHashSet<>();

                @Override public Editor putString(String k, String v) { puts.put(k, v); return this; }
                @Override public Editor putStringSet(String k, Set<String> v) { puts.put(k, v == null ? null : new LinkedHashSet<>(v)); return this; }
                @Override public Editor putInt(String k, int v) { puts.put(k, v); return this; }
                @Override public Editor putLong(String k, long v) { puts.put(k, v); return this; }
                @Override public Editor putFloat(String k, float v) { puts.put(k, v); return this; }
                @Override public Editor putBoolean(String k, boolean v) { puts.put(k, v); return this; }
                @Override public Editor remove(String k) { removes.add(k); return this; }
                @Override public Editor clear() { clearAll = true; puts.clear(); removes.clear(); return this; }
                @Override public void apply() { commit(); }

                @Override
                public boolean commit() {
                    if (clearAll) map.clear();
                    for (String r : removes) map.remove(r);
                    for (Map.Entry<String, Object> e : puts.entrySet()) {
                        if (e.getValue() == null) map.remove(e.getKey());
                        else map.put(e.getKey(), e.getValue());
                    }
                    for (OnSharedPreferenceChangeListener l : listeners) {
                        for (String r : removes) l.onSharedPreferenceChanged(InMemoryPrefs.this, r);
                        for (String k : puts.keySet()) l.onSharedPreferenceChanged(InMemoryPrefs.this, k);
                    }
                    return true;
                }
            };
        }
    }
}

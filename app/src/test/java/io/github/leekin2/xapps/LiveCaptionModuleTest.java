package io.github.leekin2.xapps;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import javax.xml.parsers.DocumentBuilderFactory;
import org.junit.Test;
import org.w3c.dom.Document;

import static io.github.leekin2.xapps.GppModuleOptInTest.ShellResult;
import static io.github.leekin2.xapps.GppModuleOptInTest.createExecutable;
import static io.github.leekin2.xapps.GppModuleOptInTest.deleteRecursively;
import static io.github.leekin2.xapps.GppModuleOptInTest.resolveModuleFile;
import static io.github.leekin2.xapps.GppModuleOptInTest.resolvePosixSh;
import static io.github.leekin2.xapps.GppModuleOptInTest.runShell;
import static io.github.leekin2.xapps.GppModuleOptInTest.toPosixPath;
import static io.github.leekin2.xapps.GppModuleOptInTest.writeFile;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * End-to-end shell tests for module/systemize-caption.sh, post-fs-data.sh Live Caption integrity
 * checks, and status.sh missing-copy warning using temporary sandboxes and fake Android tools.
 */
public final class LiveCaptionModuleTest {

    @Test
    public void markerAbsentOrSymlinkReturnsOffAndCleansStaleFiles() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-caption-off-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path romRoot = sandbox.resolve("rom");
            Path binDir = sandbox.resolve("bin");
            prepareCommonSandbox(modDir, adbDir, romRoot, binDir);

            // Seed stale caption files that must be removed when marker is absent.
            seedCaptionFiles(modDir);
            writeFile(modDir.resolve("caption-state"), "ok\n");

            ShellResult res = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals("systemize-caption.sh failed: " + res.output, 0, res.exitCode);
            assertEquals("off", res.output.trim());
            assertNoCaptionFiles(modDir);
            assertFalse(Files.exists(modDir.resolve("caption-state")));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void stagingSucceedsWithSplitsPermissionsSysconfigAndSizes() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-caption-ok-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path romRoot = sandbox.resolve("rom");
            Path binDir = sandbox.resolve("bin");
            prepareCommonSandbox(modDir, adbDir, romRoot, binDir);
            writeFile(adbDir.resolve("xapps_live_caption"), "1\n");

            Path asiSrc = romRoot.resolve("data/app/~~asi/com.google.android.as");
            Path pcsSrc = romRoot.resolve("data/app/~~pcs/com.google.android.as.oss");
            writeFile(asiSrc.resolve("base.apk"), "asi-base-content");
            writeFile(asiSrc.resolve("split_config.arm64_v8a.apk"), "asi-split");
            writeFile(pcsSrc.resolve("base.apk"), "pcs-base-content");

            installFakePmAndDumpsys(shBin, binDir,
                    List.of(asiSrc.resolve("base.apk"), asiSrc.resolve("split_config.arm64_v8a.apk")),
                    List.of(pcsSrc.resolve("base.apk")),
                    "  Package [com.google.android.as]\n"
                            + "    codePath=/data/app/~~asi/com.google.android.as\n"
                            + "    requested permissions:\n"
                            + "      android.permission.RECORD_AUDIO\n"
                            + "      com.google.android.as.CUSTOM_TEST_PERM: granted=true\n"
                            + "    install permissions:\n"
                            + "      android.permission.IGNORED_AFTER_SECTION\n",
                    "  Package [com.google.android.as.oss]\n"
                            + "    codePath=/data/app/~~pcs/com.google.android.as.oss\n"
                            + "    requested permissions:\n"
                            + "      android.permission.INTERNET\n"
                            + "      com.google.android.as.oss.CUSTOM_PCS_PERM\n");

            ShellResult res = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals("systemize-caption.sh failed: " + res.output, 0, res.exitCode);
            assertEquals("ok", res.output.trim());
            assertCaptionState(modDir, "ok");

            Path asiOut = modDir.resolve("system/priv-app/AndroidSystemIntelligence");
            Path pcsOut = modDir.resolve("system/priv-app/PrivateComputeServices");
            assertTrue(Files.isRegularFile(asiOut.resolve("base.apk")));
            assertTrue(Files.isRegularFile(asiOut.resolve("split_config.arm64_v8a.apk")));
            assertTrue(Files.isRegularFile(pcsOut.resolve("base.apk")));
            assertEquals("16 base.apk\n9 split_config.arm64_v8a.apk\n",
                    Files.readString(modDir.resolve("caption-asi.sizes"), StandardCharsets.UTF_8));
            assertEquals("16 base.apk\n",
                    Files.readString(modDir.resolve("caption-pcs.sizes"), StandardCharsets.UTF_8));

            Path permXml = modDir.resolve("system/etc/permissions/privapp-permissions-xapps-caption.xml");
            String permText = Files.readString(permXml, StandardCharsets.UTF_8);
            assertTrue(permText.contains("package=\"com.google.android.as\""));
            assertTrue(permText.contains("package=\"com.google.android.as.oss\""));
            assertTrue(permText.contains("android.permission.RECORD_AUDIO"));
            assertTrue(permText.contains("com.google.android.as.CUSTOM_TEST_PERM"));
            assertTrue(permText.contains("android.permission.SET_SYSTEM_AUDIO_CAPTION"));
            assertTrue(permText.contains("android.permission.PERSONAL_CONTEXT_PUBLISH_HINTS"));
            assertTrue(permText.contains("android.permission.PERSONAL_CONTEXT_RECEIVE_HINTS"));
            assertTrue(permText.contains("com.google.android.as.oss.CUSTOM_PCS_PERM"));
            assertTrue(permText.contains("android.permission.PROVIDE_PRIVATE_COMPUTE_SERVICES"));
            assertTrue(permText.contains("android.permission.PERSONAL_CONTEXT_RECEIVE_INSIGHTS"));
            assertFalse(permText.contains("IGNORED_AFTER_SECTION"));
            parseXml(permXml);

            Path sysXml = modDir.resolve("system/etc/sysconfig/xapps-caption.xml");
            String sysText = Files.readString(sysXml, StandardCharsets.UTF_8);
            assertTrue(sysText.contains("<feature name=\"com.google.android.feature.ASI\"/>"));
            assertTrue(sysText.contains("<allow-in-power-save package=\"com.google.android.as\"/>"));
            assertTrue(sysText.contains("<allow-in-power-save package=\"com.google.android.as.oss\"/>"));
            assertTrue(sysText.contains("<allow-in-data-usage-save package=\"com.google.android.as.oss\"/>"));
            assertFalse("Must not add allow-association entries", sysText.contains("allow-association"));
            parseXml(sysXml);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void emptyDumpsysPermissionsFailsCleanlyWithZeroLeftoverFiles() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-caption-empty-dump-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path romRoot = sandbox.resolve("rom");
            Path binDir = sandbox.resolve("bin");
            prepareCommonSandbox(modDir, adbDir, romRoot, binDir);
            writeFile(adbDir.resolve("xapps_live_caption"), "1\n");
            seedCaptionFiles(modDir);

            Path asiSrc = romRoot.resolve("data/app/~~asi/com.google.android.as");
            Path pcsSrc = romRoot.resolve("data/app/~~pcs/com.google.android.as.oss");
            writeFile(asiSrc.resolve("base.apk"), "asi-base");
            writeFile(pcsSrc.resolve("base.apk"), "pcs-base");

            installFakePmAndDumpsys(shBin, binDir,
                    List.of(asiSrc.resolve("base.apk")),
                    List.of(pcsSrc.resolve("base.apk")),
                    "",
                    "");

            ShellResult res = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals(0, res.exitCode);
            assertEquals("failed", res.output.trim());
            assertCaptionState(modDir, "failed");
            assertNoCaptionFiles(modDir);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void copyFailureLeavesNoPartialFiles() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-caption-copy-fail-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path romRoot = sandbox.resolve("rom");
            Path binDir = sandbox.resolve("bin");
            prepareCommonSandbox(modDir, adbDir, romRoot, binDir);
            writeFile(adbDir.resolve("xapps_live_caption"), "1\n");

            Path asiSrc = romRoot.resolve("data/app/~~asi/com.google.android.as");
            Path pcsSrc = romRoot.resolve("data/app/~~pcs/com.google.android.as.oss");
            writeFile(asiSrc.resolve("base.apk"), "asi-base");
            writeFile(pcsSrc.resolve("base.apk"), "pcs-base");

            installFakePmAndDumpsys(shBin, binDir,
                    List.of(asiSrc.resolve("base.apk")),
                    List.of(pcsSrc.resolve("base.apk")),
                    "  requested permissions:\n    android.permission.RECORD_AUDIO\n",
                    "  requested permissions:\n    android.permission.INTERNET\n");
            // Fail cp on PCS after ASI succeeds (simulating ENOSPC halfway).
            createExecutable(binDir.resolve("cp"),
                    "#!/bin/sh\n"
                            + "case \"$*\" in *PrivateComputeServices*) exit 1 ;; esac\n"
                            + "exec /usr/bin/cp \"$@\"\n");

            ShellResult res = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals(0, res.exitCode);
            assertEquals("failed", res.output.trim());
            assertCaptionState(modDir, "failed");
            assertNoCaptionFiles(modDir);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void stockRomAsiReturnsStockWhileOwnPreviousCopyStillReStages() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-caption-stock-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path romRoot = sandbox.resolve("rom");
            Path binDir = sandbox.resolve("bin");
            prepareCommonSandbox(modDir, adbDir, romRoot, binDir);
            writeFile(adbDir.resolve("xapps_live_caption"), "1\n");

            Path asiSrc = romRoot.resolve("data/app/~~asi/com.google.android.as");
            Path pcsSrc = romRoot.resolve("data/app/~~pcs/com.google.android.as.oss");
            writeFile(asiSrc.resolve("base.apk"), "asi-base");
            writeFile(pcsSrc.resolve("base.apk"), "pcs-base");

            // 1. Stock ROM ASI visible via Hidden system packages codePath -> stock.
            installFakePmAndDumpsys(shBin, binDir,
                    List.of(asiSrc.resolve("base.apk")),
                    List.of(pcsSrc.resolve("base.apk")),
                    "  Package [com.google.android.as]\n"
                            + "    codePath=/data/app/~~asi/com.google.android.as\n"
                            + "  Hidden system packages:\n"
                            + "    codePath=/product/priv-app/AndroidSystemIntelligence\n",
                    "  requested permissions:\n    android.permission.INTERNET\n");
            ShellResult stockRes = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals(0, stockRes.exitCode);
            assertEquals("stock", stockRes.output.trim());
            assertCaptionState(modDir, "stock");
            assertNoCaptionFiles(modDir);

            // A ROM copy counts wherever it lives, not only under priv-app.
            installFakePmAndDumpsys(shBin, binDir,
                    List.of(asiSrc.resolve("base.apk")),
                    List.of(pcsSrc.resolve("base.apk")),
                    "  Package [com.google.android.as]\n"
                            + "    codePath=/data/app/~~asi/com.google.android.as\n"
                            + "  Hidden system packages:\n"
                            + "    codePath=/product/app/DevicePersonalizationPrebuilt\n",
                    "  requested permissions:\n    android.permission.INTERNET\n");
            ShellResult appRes = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals(0, appRes.exitCode);
            assertEquals("stock", appRes.output.trim());

            // 2. Own previous copy in $ADB_DIR/modules/xapps + mounted at /system/priv-app/AndroidSystemIntelligence -> ok!
            Path ownOldAsi = adbDir.resolve("modules/xapps/system/priv-app/AndroidSystemIntelligence");
            writeFile(ownOldAsi.resolve("base.apk"), "old-asi");
            Path mountedAsi = romRoot.resolve("system/priv-app/AndroidSystemIntelligence");
            writeFile(mountedAsi.resolve("base.apk"), "mounted-asi");
            installFakePmAndDumpsys(shBin, binDir,
                    List.of(mountedAsi.resolve("base.apk")),
                    List.of(pcsSrc.resolve("base.apk")),
                    "  Package [com.google.android.as]\n"
                            + "    codePath=/system/priv-app/AndroidSystemIntelligence\n"
                            + "    requested permissions:\n"
                            + "      android.permission.RECORD_AUDIO\n",
                    "  requested permissions:\n    android.permission.INTERNET\n");
            ShellResult ownRes = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals("Expected own previous copy to re-stage: " + ownRes.output, 0, ownRes.exitCode);
            assertEquals("ok", ownRes.output.trim());
            assertCaptionState(modDir, "ok");
            assertTrue(Files.isRegularFile(modDir.resolve("system/priv-app/AndroidSystemIntelligence/base.apk")));

            // 3. PCS uninstalled afterwards -> nothing half staged, and the reason is kept.
            installFakePmAndDumpsys(shBin, binDir,
                    List.of(mountedAsi.resolve("base.apk")),
                    List.of(),
                    "  requested permissions:\n    android.permission.RECORD_AUDIO\n",
                    "");
            ShellResult missingRes = runSystemize(shBin, modDir, adbDir, romRoot, binDir);
            assertEquals(0, missingRes.exitCode);
            assertEquals("missing", missingRes.output.trim());
            assertCaptionState(modDir, "missing");
            assertNoCaptionFiles(modDir);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void postFsDataRemovesBothApkDirsAndXmlsOnDamageOrMissingSizesAndKeepsIntact() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);

        // 1. Intact caption staging stays untouched.
        runPostFsCaptionCase(shBin, "intact", modDir -> {
            seedCaptionFiles(modDir);
        }, modDir -> {
            assertTrue(Files.isRegularFile(modDir.resolve("system/priv-app/AndroidSystemIntelligence/base.apk")));
            assertTrue(Files.isRegularFile(modDir.resolve("system/priv-app/PrivateComputeServices/base.apk")));
            assertTrue(Files.isRegularFile(modDir.resolve("system/etc/permissions/privapp-permissions-xapps-caption.xml")));
            assertTrue(Files.isRegularFile(modDir.resolve("system/etc/sysconfig/xapps-caption.xml")));
        });

        // 2. Truncated ASI APK removes BOTH APK dirs and BOTH XMLs.
        runPostFsCaptionCase(shBin, "truncated", modDir -> {
            seedCaptionFiles(modDir);
            writeFile(modDir.resolve("system/priv-app/AndroidSystemIntelligence/base.apk"), "bad");
        }, LiveCaptionModuleTest::assertNoCaptionFiles);

        // 3. Missing .sizes file removes BOTH APK dirs and BOTH XMLs (no legacy exemption).
        runPostFsCaptionCase(shBin, "no-sizes", modDir -> {
            seedCaptionFiles(modDir);
            Files.delete(modDir.resolve("caption-pcs.sizes"));
        }, LiveCaptionModuleTest::assertNoCaptionFiles);

        // 4. Orphan XML without APKs is removed.
        runPostFsCaptionCase(shBin, "orphan-xml", modDir -> {
            writeFile(modDir.resolve("system/etc/permissions/privapp-permissions-xapps-caption.xml"), "<permissions/>\n");
            writeFile(modDir.resolve("system/etc/sysconfig/xapps-caption.xml"), "<config/>\n");
        }, LiveCaptionModuleTest::assertNoCaptionFiles);
    }

    @Test
    public void statusScriptWarnsWhenMarkerPresentButCaptionCopyMissing() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-caption-status-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Files.createDirectories(modDir);
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);
            GppModuleOptInTest.copyLibraries(modDir);
            Files.copy(resolveModuleFile("status.sh"), modDir.resolve("status.sh"));
            Files.copy(resolveModuleFile("hotword-status.awk"), modDir.resolve("hotword-status.awk"));
            writeFile(modDir.resolve("module.prop"), "id=xapps\nname=XApps\ndescription=init\n");
            writeFile(modDir.resolve("module.prop.base"), "id=xapps\nname=XApps\n");
            createExecutable(binDir.resolve("getprop"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("dumpsys"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("pm"), "#!/bin/sh\nexit 0\n");

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));

            // Without marker -> no Live Caption warning.
            ShellResult off = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("status.sh"))), env);
            assertEquals(0, off.exitCode);
            assertFalse(off.output.contains("Live Caption"));

            // With marker and missing copy -> WARN present.
            writeFile(adbDir.resolve("xapps_live_caption"), "1\n");
            ShellResult warn = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("status.sh"))), env);
            assertEquals(0, warn.exitCode);
            assertTrue("Expected Live Caption warning: " + warn.output,
                    warn.output.contains("WARN: Live Caption copy missing"));

            // The install could not stage the copies -> still a warning.
            writeFile(modDir.resolve("caption-state"), "failed\n");
            ShellResult failed = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("status.sh"))), env);
            assertTrue(failed.output, failed.output.contains("WARN: Live Caption copy missing"));

            // The ROM has its own Android System Intelligence -> no copy is expected.
            writeFile(modDir.resolve("caption-state"), "stock\n");
            ShellResult stock = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("status.sh"))), env);
            assertEquals(0, stock.exitCode);
            assertFalse(stock.output, stock.output.contains("Live Caption"));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private static void prepareCommonSandbox(Path modDir, Path adbDir, Path romRoot, Path binDir) throws Exception {
        Files.createDirectories(modDir);
        Files.createDirectories(adbDir);
        Files.createDirectories(romRoot);
        Files.createDirectories(binDir);
        GppModuleOptInTest.copyLibraries(modDir);
        Files.copy(resolveModuleFile("systemize-caption.sh"), modDir.resolve("systemize-caption.sh"));
        Files.copy(resolveModuleFile("mount-google.sh"), modDir.resolve("mount-google.sh"));
        createExecutable(binDir.resolve("chcon"), "#!/bin/sh\nexit 0\n");
        createExecutable(binDir.resolve("chown"), "#!/bin/sh\nexit 0\n");
    }

    private static void installFakePmAndDumpsys(
            String shBin,
            Path binDir,
            List<Path> asiApks,
            List<Path> pcsApks,
            String asiDump,
            String pcsDump
    ) throws Exception {
        StringBuilder pm = new StringBuilder("#!/bin/sh\ncase \"$1:$2\" in\n  path:com.google.android.as)\n");
        for (Path p : asiApks) {
            pm.append("    printf 'package:%s\\n' '").append(toPosixPath(shBin, p)).append("'\n");
        }
        pm.append("    ;;\n  path:com.google.android.as.oss)\n");
        for (Path p : pcsApks) {
            pm.append("    printf 'package:%s\\n' '").append(toPosixPath(shBin, p)).append("'\n");
        }
        pm.append("    ;;\nesac\n");
        createExecutable(binDir.resolve("pm"), pm.toString());

        Path asiDumpFile = binDir.resolve("asi.dump");
        Path pcsDumpFile = binDir.resolve("pcs.dump");
        writeFile(asiDumpFile, asiDump);
        writeFile(pcsDumpFile, pcsDump);
        createExecutable(binDir.resolve("dumpsys"),
                "#!/bin/sh\n"
                        + "pkg=''\n"
                        + "for a in \"$@\"; do pkg=\"$a\"; done\n"
                        + "case \"$pkg\" in\n"
                        + "  com.google.android.as) cat '" + toPosixPath(shBin, asiDumpFile) + "' ;;\n"
                        + "  com.google.android.as.oss) cat '" + toPosixPath(shBin, pcsDumpFile) + "' ;;\n"
                        + "esac\n");
    }

    private static ShellResult runSystemize(String shBin, Path modDir, Path adbDir, Path romRoot, Path binDir)
            throws Exception {
        Map<String, String> env = new LinkedHashMap<>();
        env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
        env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
        env.put("XAPPS_ROM_ROOT", toPosixPath(shBin, romRoot));
        return runShell(shBin, List.of(
                toPosixPath(shBin, modDir.resolve("systemize-caption.sh")),
                toPosixPath(shBin, modDir)
        ), env);
    }

    private static void seedCaptionFiles(Path modDir) throws Exception {
        writeFile(modDir.resolve("system/priv-app/AndroidSystemIntelligence/base.apk"), "1234567890");
        writeFile(modDir.resolve("system/priv-app/PrivateComputeServices/base.apk"), "abcdef");
        writeFile(modDir.resolve("caption-asi.sizes"), "10 base.apk\n");
        writeFile(modDir.resolve("caption-pcs.sizes"), "6 base.apk\n");
        writeFile(modDir.resolve("system/etc/permissions/privapp-permissions-xapps-caption.xml"), "<permissions/>\n");
        writeFile(modDir.resolve("system/etc/sysconfig/xapps-caption.xml"), "<config/>\n");
    }

    private static void assertNoCaptionFiles(Path modDir) {
        assertFalse(Files.exists(modDir.resolve("system/priv-app/AndroidSystemIntelligence")));
        assertFalse(Files.exists(modDir.resolve("system/priv-app/PrivateComputeServices")));
        assertFalse(Files.exists(modDir.resolve("system/etc/permissions/privapp-permissions-xapps-caption.xml")));
        assertFalse(Files.exists(modDir.resolve("system/etc/sysconfig/xapps-caption.xml")));
        assertFalse(Files.exists(modDir.resolve("caption-asi.sizes")));
        assertFalse(Files.exists(modDir.resolve("caption-pcs.sizes")));
    }

    private static void assertCaptionState(Path modDir, String expected) throws Exception {
        assertEquals(expected + "\n", Files.readString(modDir.resolve("caption-state"), StandardCharsets.UTF_8));
    }

    @FunctionalInterface
    private interface PathConsumer {
        void accept(Path modDir) throws Exception;
    }

    private static void runPostFsCaptionCase(String shBin, String label, PathConsumer setup, PathConsumer verify)
            throws Exception {
        Path sandbox = Files.createTempDirectory("xapps-postfs-caption-" + label + "-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Files.createDirectories(modDir);
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);
            GppModuleOptInTest.copyLibraries(modDir);
            Files.copy(resolveModuleFile("post-fs-data.sh"), modDir.resolve("post-fs-data.sh"));
            Files.copy(resolveModuleFile("mount-google.sh"), modDir.resolve("mount-google.sh"));
            createExecutable(binDir.resolve("getprop"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("resetprop"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("chcon"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("chown"), "#!/bin/sh\nexit 0\n");

            setup.accept(modDir);

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_GPP_OPT_IN", toPosixPath(shBin, adbDir.resolve("xapps_gpp_on")));
            env.put("XAPPS_GPP_BIN_SYSEXT", toPosixPath(shBin, sandbox.resolve("missing")));
            env.put("XAPPS_GPP_BIN_VENDOR", toPosixPath(shBin, sandbox.resolve("missing")));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));

            ShellResult res = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("post-fs-data.sh"))), env);
            assertEquals("post-fs-data.sh failed (" + label + "): " + res.output, 0, res.exitCode);
            verify.accept(modDir);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private static Document parseXml(Path xml) throws Exception {
        DocumentBuilderFactory dbf = DocumentBuilderFactory.newInstance();
        dbf.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true);
        Document doc = dbf.newDocumentBuilder().parse(xml.toFile());
        assertNotNull(doc.getDocumentElement());
        return doc;
    }
}

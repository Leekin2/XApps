package io.github.leekin2.xapps;

import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.junit.Test;

import static io.github.leekin2.xapps.GppModuleOptInTest.ShellResult;
import static io.github.leekin2.xapps.GppModuleOptInTest.createExecutable;
import static io.github.leekin2.xapps.GppModuleOptInTest.deleteRecursively;
import static io.github.leekin2.xapps.GppModuleOptInTest.resolveModuleFile;
import static io.github.leekin2.xapps.GppModuleOptInTest.resolvePosixSh;
import static io.github.leekin2.xapps.GppModuleOptInTest.runShell;
import static io.github.leekin2.xapps.GppModuleOptInTest.shellQuote;
import static io.github.leekin2.xapps.GppModuleOptInTest.toPosixPath;
import static io.github.leekin2.xapps.GppModuleOptInTest.writeFile;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

/**
 * Tests mount-google.sh integrity helpers and the post-fs-data.sh Google copy damage handling
 * using the real POSIX shell scripts in a temporary sandbox.
 */
public final class GoogleCopyIntegrityTest {

    @Test
    public void mountGoogleHelpersDetectIntactTruncatedMissingExtraAndLegacyCopies() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-google-helpers-");
        try {
            Path mountSh = resolveModuleFile("mount-google.sh");
            String mountPosix = toPosixPath(shBin, mountSh);
            Path dir = sandbox.resolve("apks");
            Files.createDirectories(dir);
            writeFile(dir.resolve("base.apk"), "1234567890");
            writeFile(dir.resolve("split_config.arm64_v8a.apk"), "abcdef");
            writeFile(dir.resolve("ignored.txt"), "not an apk");

            Path list = sandbox.resolve("google-app.sizes");
            Path script = writeFile(sandbox.resolve("check_sizes.sh"),
                    ". " + shellQuote(mountPosix) + "\n"
                            + "apk_sizes " + shellQuote(toPosixPath(shBin, dir)) + " > "
                            + shellQuote(toPosixPath(shBin, list)) + "\n");
            ShellResult gen = runShell(shBin, List.of(toPosixPath(shBin, script)), Map.of("PATH", "/usr/bin:/bin"));
            assertEquals("apk_sizes failed: " + gen.output, 0, gen.exitCode);

            String expected = "10 base.apk\n6 split_config.arm64_v8a.apk\n";
            assertEquals(expected, Files.readString(list, StandardCharsets.UTF_8));

            // 1. Intact copy -> 0
            assertEquals(0, runIntactCheck(shBin, sandbox, mountPosix, dir, list));

            // 2. Truncated APK -> 1
            writeFile(dir.resolve("base.apk"), "12345");
            assertEquals(1, runIntactCheck(shBin, sandbox, mountPosix, dir, list));
            writeFile(dir.resolve("base.apk"), "1234567890");
            assertEquals(0, runIntactCheck(shBin, sandbox, mountPosix, dir, list));

            // 3. Missing APK -> 1
            Files.delete(dir.resolve("split_config.arm64_v8a.apk"));
            assertEquals(1, runIntactCheck(shBin, sandbox, mountPosix, dir, list));
            writeFile(dir.resolve("split_config.arm64_v8a.apk"), "abcdef");
            assertEquals(0, runIntactCheck(shBin, sandbox, mountPosix, dir, list));

            // 4. Extra APK -> 1
            writeFile(dir.resolve("split_extra.apk"), "xyz");
            assertEquals(1, runIntactCheck(shBin, sandbox, mountPosix, dir, list));
            Files.delete(dir.resolve("split_extra.apk"));
            assertEquals(0, runIntactCheck(shBin, sandbox, mountPosix, dir, list));

            // 5. Missing list or empty list (old install) -> 0
            assertEquals(0, runIntactCheck(shBin, sandbox, mountPosix, dir, sandbox.resolve("missing.sizes")));
            Path emptyList = writeFile(sandbox.resolve("empty.sizes"), "");
            assertEquals(0, runIntactCheck(shBin, sandbox, mountPosix, dir, emptyList));

            // 6. Directory with no *.apk -> apk_sizes returns 1
            Path emptyDir = Files.createDirectory(sandbox.resolve("empty-apks"));
            Path emptyScript = writeFile(sandbox.resolve("check_empty.sh"),
                    ". " + shellQuote(mountPosix) + "\n"
                            + "apk_sizes " + shellQuote(toPosixPath(shBin, emptyDir)) + "\n");
            assertEquals(1, runShell(shBin, List.of(toPosixPath(shBin, emptyScript)), Map.of("PATH", "/usr/bin:/bin")).exitCode);

            // 7. Missing stat -> apk_sizes returns 1
            Path noStatScript = writeFile(sandbox.resolve("check_nostat.sh"),
                    ". " + shellQuote(mountPosix) + "\n"
                            + "PATH=/nonexistent\n"
                            + "apk_sizes " + shellQuote(toPosixPath(shBin, dir)) + "\n");
            assertEquals(1, runShell(shBin, List.of(toPosixPath(shBin, noStatScript)), Map.of("PATH", "/usr/bin:/bin")).exitCode);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @Test
    public void postFsDataKeepsIntactAndLegacyCopiesAndQuarantinesDamagedCopies() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);

        // 1. Intact copy stays mounted with .replace and no google-app-damaged.
        runPostFsCase(shBin, "intact", (modDir, adbDir, liveDir) -> {
            writeFile(liveDir.resolve("base.apk"), "1234567890");
            writeFile(liveDir.resolve("split_a.apk"), "abcdef");
            writeFile(modDir.resolve("google-app.sizes"), "10 base.apk\n6 split_a.apk\n");
        }, (modDir, liveDir) -> {
            assertTrue("Intact live dir must remain", Files.isDirectory(liveDir));
            assertTrue("Intact copy must have .replace prepared", Files.isRegularFile(liveDir.resolve(".replace")));
            assertFalse("Intact copy must not create google-app-damaged", Files.exists(modDir.resolve("google-app-damaged")));
        });

        // 2. Truncated APK is moved to google-app-damaged (replacing any older one), no empty dir/.replace left.
        runPostFsCase(shBin, "truncated", (modDir, adbDir, liveDir) -> {
            writeFile(liveDir.resolve("base.apk"), "12345");
            writeFile(liveDir.resolve("split_a.apk"), "abcdef");
            writeFile(liveDir.resolve(".replace"), "");
            writeFile(modDir.resolve("google-app.sizes"), "10 base.apk\n6 split_a.apk\n");
            writeFile(modDir.resolve("google-app-damaged/stale.apk"), "old");
        }, (modDir, liveDir) -> {
            assertFalse("Damaged live dir must be moved out of mount tree", Files.exists(liveDir));
            assertTrue("Damaged copy must be quarantined", Files.isRegularFile(modDir.resolve("google-app-damaged/base.apk")));
            assertFalse("Older damaged copy must be replaced", Files.exists(modDir.resolve("google-app-damaged/stale.apk")));
        });

        // 3. Missing split APK is quarantined.
        runPostFsCase(shBin, "missing", (modDir, adbDir, liveDir) -> {
            writeFile(liveDir.resolve("base.apk"), "1234567890");
            writeFile(modDir.resolve("google-app.sizes"), "10 base.apk\n6 split_a.apk\n");
        }, (modDir, liveDir) -> {
            assertFalse("Missing-file live dir must be moved out", Files.exists(liveDir));
            assertTrue("Missing-file copy must be quarantined", Files.isDirectory(modDir.resolve("google-app-damaged")));
        });

        // 4. Extra APK is quarantined.
        runPostFsCase(shBin, "extra", (modDir, adbDir, liveDir) -> {
            writeFile(liveDir.resolve("base.apk"), "1234567890");
            writeFile(liveDir.resolve("split_extra.apk"), "extra");
            writeFile(modDir.resolve("google-app.sizes"), "10 base.apk\n");
        }, (modDir, liveDir) -> {
            assertFalse("Extra-file live dir must be moved out", Files.exists(liveDir));
            assertTrue("Extra-file copy must be quarantined", Files.isDirectory(modDir.resolve("google-app-damaged")));
        });

        // 5. No sizes list (old install) stays mounted as before.
        runPostFsCase(shBin, "no-list", (modDir, adbDir, liveDir) -> {
            writeFile(liveDir.resolve("base.apk"), "1234567890");
        }, (modDir, liveDir) -> {
            assertTrue("Legacy install without sizes list must remain", Files.isDirectory(liveDir));
            assertTrue("Legacy install must have .replace prepared", Files.isRegularFile(liveDir.resolve(".replace")));
            assertFalse("Legacy install must not create google-app-damaged", Files.exists(modDir.resolve("google-app-damaged")));
        });

        // 6. Parked copy with xapps_google_mount_off stays parked and matches google-app.sizes.
        runPostFsCase(shBin, "parked", (modDir, adbDir, liveDir) -> {
            writeFile(adbDir.resolve("xapps_google_mount_off"), "1\n");
            writeFile(liveDir.resolve("base.apk"), "1234567890");
            writeFile(liveDir.resolve("split_a.apk"), "abcdef");
            writeFile(modDir.resolve("google-app.sizes"), "10 base.apk\n6 split_a.apk\n");
        }, (modDir, liveDir) -> {
            Path parked = modDir.resolve("google-app-off");
            assertFalse("Parked mode must not leave live dir", Files.exists(liveDir));
            assertFalse("Parked mode must not quarantine copy", Files.exists(modDir.resolve("google-app-damaged")));
            assertTrue("Parked dir must hold base.apk", Files.isRegularFile(parked.resolve("base.apk")));
            String mountPosix = toPosixPath(shBin, modDir.resolve("mount-google.sh"));
            assertEquals(0, runIntactCheck(shBin, modDir, mountPosix, parked, modDir.resolve("google-app.sizes")));
        });
    }

    @Test
    public void statusScriptReportsDamagedGoogleCopyWhenNotSystemApp() throws Exception {
        String shBin = resolvePosixSh();
        assertNotNull("POSIX sh must be available", shBin);
        Path sandbox = Files.createTempDirectory("xapps-status-damaged-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path binDir = sandbox.resolve("bin");
            Files.createDirectories(modDir);
            Files.createDirectories(binDir);
            GppModuleOptInTest.copyLibraries(modDir);
            Files.copy(resolveModuleFile("status.sh"), modDir.resolve("status.sh"));
            Files.copy(resolveModuleFile("hotword-status.awk"), modDir.resolve("hotword-status.awk"));
            writeFile(modDir.resolve("module.prop"), "id=xapps\nname=XApps\ndescription=init\n");
            writeFile(modDir.resolve("module.prop.base"), "id=xapps\nname=XApps\n");
            writeFile(modDir.resolve("google-app-damaged/base.apk"), "truncated");

            createExecutable(binDir.resolve("getprop"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("dumpsys"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("pm"), "#!/bin/sh\nexit 0\n");

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");

            ShellResult res = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("status.sh"))), env);
            assertEquals("status.sh failed: " + res.output, 0, res.exitCode);
            assertTrue("Expected damaged warning in status output: " + res.output,
                    res.output.contains("WARN: Google copy is damaged, install XApps again"));
            assertFalse("Must not report generic not-a-system-app warning: " + res.output,
                    res.output.contains("WARN: Google is not a system app"));
        } finally {
            deleteRecursively(sandbox);
        }
    }

    @FunctionalInterface
    private interface SetupCase {
        void apply(Path modDir, Path adbDir, Path liveDir) throws Exception;
    }

    @FunctionalInterface
    private interface VerifyCase {
        void check(Path modDir, Path liveDir) throws Exception;
    }

    private static void runPostFsCase(String shBin, String label, SetupCase setup, VerifyCase verify) throws Exception {
        Path sandbox = Files.createTempDirectory("xapps-postfs-google-" + label + "-");
        try {
            Path modDir = sandbox.resolve("mod");
            Path adbDir = sandbox.resolve("adb");
            Path binDir = sandbox.resolve("bin");
            Path liveDir = modDir.resolve("system/priv-app/GoogleQuickSearchBox");
            Files.createDirectories(modDir);
            Files.createDirectories(adbDir);
            Files.createDirectories(binDir);
            Files.createDirectories(liveDir);

            GppModuleOptInTest.copyLibraries(modDir);
            Files.copy(resolveModuleFile("post-fs-data.sh"), modDir.resolve("post-fs-data.sh"));
            Files.copy(resolveModuleFile("mount-google.sh"), modDir.resolve("mount-google.sh"));
            createExecutable(binDir.resolve("getprop"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("resetprop"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("chcon"), "#!/bin/sh\nexit 0\n");
            createExecutable(binDir.resolve("chown"), "#!/bin/sh\nexit 0\n");

            setup.apply(modDir, adbDir, liveDir);

            Map<String, String> env = new LinkedHashMap<>();
            env.put("PATH", toPosixPath(shBin, binDir) + ":/usr/bin:/bin");
            env.put("XAPPS_MODDIR", toPosixPath(shBin, modDir));
            env.put("XAPPS_ADB_DIR", toPosixPath(shBin, adbDir));
            env.put("XAPPS_GPP_OPT_IN", toPosixPath(shBin, adbDir.resolve("xapps_gpp_on")));
            env.put("XAPPS_GPP_BIN_SYSEXT", toPosixPath(shBin, sandbox.resolve("missing_gpp")));
            env.put("XAPPS_GPP_BIN_VENDOR", toPosixPath(shBin, sandbox.resolve("missing_gpp")));
            env.put("XAPPS_RESETPROP", toPosixPath(shBin, binDir.resolve("resetprop")));

            ShellResult res = runShell(shBin, List.of(toPosixPath(shBin, modDir.resolve("post-fs-data.sh"))), env);
            assertEquals("post-fs-data.sh failed (" + label + "): " + res.output, 0, res.exitCode);
            verify.check(modDir, liveDir);
        } finally {
            deleteRecursively(sandbox);
        }
    }

    private static int runIntactCheck(String shBin, Path workDir, String mountPosix, Path dir, Path list) throws Exception {
        Path script = writeFile(workDir.resolve("check_intact.sh"),
                ". " + shellQuote(mountPosix) + "\n"
                        + "apk_copy_intact " + shellQuote(toPosixPath(shBin, dir)) + " "
                        + shellQuote(toPosixPath(shBin, list)) + "\n");
        return runShell(shBin, List.of(toPosixPath(shBin, script)), Map.of("PATH", "/usr/bin:/bin")).exitCode;
    }
}

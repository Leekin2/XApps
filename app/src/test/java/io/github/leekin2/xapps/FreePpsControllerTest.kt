package io.github.leekin2.xapps

import io.github.leekin2.xapps.common.RootShell
import org.junit.Assert.assertEquals
import org.junit.Assert.assertFalse
import org.junit.Assert.assertNotEquals
import org.junit.Assert.assertNotNull
import org.junit.Assert.assertNull
import org.junit.Assert.assertTrue
import org.junit.Assert.fail
import org.junit.Test
import java.io.IOException
import java.nio.ByteBuffer
import java.nio.ByteOrder
import java.nio.charset.StandardCharsets
import java.nio.file.Files
import java.nio.file.Path
import javax.xml.parsers.DocumentBuilderFactory

/** Unit tests for FreePpsController, shared RootShell, bundled ELF64 binary, and module shell wiring. */
class FreePpsControllerTest {

    @Test
    fun failedToggleShowsTheRealStateInsteadOfOff() {
        val running = FreePpsController.Snapshot(FreePpsController.Status.ACTIVE)
        val timeout = FreePpsController.Snapshot(FreePpsController.Status.ERROR, errorReason = "timeout")
        assertTrue(FreePpsController.resolveAfterToggle(timeout) { running }.isActive)
        assertFalse(FreePpsController.resolveAfterToggle(timeout) { timeout }.stateKnown)

        val off = FreePpsController.Snapshot(FreePpsController.Status.INACTIVE)
        assertEquals(off, FreePpsController.resolveAfterToggle(off) { throw AssertionError("must not re-read") })
        assertTrue(off.stateKnown)
        assertFalse(FreePpsController.Snapshot(FreePpsController.Status.LOADING).stateKnown)
        assertFalse(FreePpsController.Snapshot(FreePpsController.Status.NO_ROOT).stateKnown)
    }

    @Test
    fun parseOutputHandlesAllStatusesAndFlags() {
        val active = FreePpsController.parseOutput(
            "ACTIVE node=qcom pid=4128 pd=1 flag=1 standalone=0 took_over=1 replug=1\n"
        )
        assertEquals(FreePpsController.Status.ACTIVE, active.status)
        assertTrue(active.isActive)
        assertEquals("qcom", active.node)
        assertEquals("1", active.pdValue)
        assertFalse(active.pdUnverified)
        assertFalse(active.standaloneActive)
        assertTrue(active.tookOverStandalone)
        assertTrue(active.replugHint)

        val activeUnverified = FreePpsController.parseOutput(
            "ACTIVE node=qcom pid=4128 pd=0 flag=1 standalone=0 took_over=0 replug=0\n"
        )
        assertEquals(FreePpsController.Status.ACTIVE, activeUnverified.status)
        assertEquals("0", activeUnverified.pdValue)
        assertTrue(activeUnverified.pdUnverified)

        val inactive = FreePpsController.parseOutput("warning: noise\r\nINACTIVE node=mtk pid=none pd=0 flag=0 standalone=0\r\n")
        assertEquals(FreePpsController.Status.INACTIVE, inactive.status)
        assertFalse(inactive.isActive)
        assertEquals("mtk", inactive.node)
        assertEquals("0", inactive.pdValue)

        val stale = FreePpsController.parseOutput("INACTIVE_STALE node=qcom pid=none pd=1 flag=1 standalone=0")
        assertEquals(FreePpsController.Status.INACTIVE_STALE, stale.status)
        assertFalse(stale.isActive)

        val conflict = FreePpsController.parseOutput("CONFLICT_STANDALONE node=qcom pid=none pd=1 flag=0 standalone=1")
        assertEquals(FreePpsController.Status.CONFLICT_STANDALONE, conflict.status)
        assertTrue(conflict.standaloneActive)
        assertFalse(conflict.isActive)

        val unsupported = FreePpsController.parseOutput("UNSUPPORTED node=none pid=none pd=na flag=0 standalone=0", exitCode = 2)
        assertEquals(FreePpsController.Status.UNSUPPORTED, unsupported.status)
        assertEquals("na", unsupported.pdValue)

        val missing = FreePpsController.parseOutput("MODULE_MISSING\n")
        assertEquals(FreePpsController.Status.MODULE_MISSING, missing.status)

        val binMissing = FreePpsController.parseOutput("ERROR reason=binary_missing", exitCode = 1)
        assertEquals(FreePpsController.Status.MODULE_MISSING, binMissing.status)

        val startFailed = FreePpsController.parseOutput("ERROR reason=start_failed", exitCode = 1)
        assertEquals(FreePpsController.Status.ERROR, startFailed.status)
        assertEquals("start_failed", startFailed.errorReason)

        assertEquals(FreePpsController.Status.ERROR, FreePpsController.parseOutput("", exitCode = 1).status)
        assertEquals(FreePpsController.Status.ERROR, FreePpsController.parseOutput(null, exitCode = 1).status)
        assertEquals(FreePpsController.Status.ERROR, FreePpsController.parseOutput("GARBAGE").status)
    }

    @Test
    fun parseOutputSurvivesLeadingAndTrailingStderrNoise() {
        val trailingStderr =
            "ACTIVE node=qcom pid=4128 pd=1 flag=1 standalone=0\n" +
                "freepps-ctl.sh[440]: can't open /proc/4128/cmdline: No such file or directory\n"
        val active = FreePpsController.parseOutput(trailingStderr)
        assertEquals(FreePpsController.Status.ACTIVE, active.status)
        assertEquals("qcom", active.node)
        assertEquals("1", active.pdValue)
        assertFalse(active.pdUnverified)

        val bothNoisy =
            "su: warning before status\r\n" +
                "INACTIVE node=both pid=none pd=0 flag=0 standalone=0\r\n" +
                "mksh: trailing warning line\r\n"
        val inactive = FreePpsController.parseOutput(bothNoisy)
        assertEquals(FreePpsController.Status.INACTIVE, inactive.status)
        assertEquals("both", inactive.node)
        assertEquals("0", inactive.pdValue)

        val errorPrefixNoise =
            "ERROR: unrelated su stderr\n" +
                "ACTIVE node=mtk pid=77 pd=0 flag=1 standalone=0\n"
        val mtkActive = FreePpsController.parseOutput(errorPrefixNoise)
        assertEquals(FreePpsController.Status.ACTIVE, mtkActive.status)
        assertEquals("mtk", mtkActive.node)
        assertTrue(mtkActive.pdUnverified)
    }

    @Test
    fun mapFailureDistinguishesNoRootTimeoutAndExecutionOutput() {
        assertEquals(
            FreePpsController.Status.NO_ROOT,
            FreePpsController.mapFailure(RootShell.Failure(RootShell.Reason.AUTHORIZATION)).status,
        )
        assertEquals(
            FreePpsController.Status.NO_ROOT,
            FreePpsController.mapFailure(RootShell.Failure(RootShell.Reason.UNAVAILABLE)).status,
        )
        val timeout = FreePpsController.mapFailure(RootShell.Failure(RootShell.Reason.TIMEOUT))
        assertEquals(FreePpsController.Status.ERROR, timeout.status)
        assertEquals("timeout", timeout.errorReason)

        val unsupportedExec = FreePpsController.mapFailure(
            RootShell.Failure(RootShell.Reason.EXECUTION, 2, "UNSUPPORTED node=none pid=none pd=na flag=0 standalone=0\n")
        )
        assertEquals(FreePpsController.Status.UNSUPPORTED, unsupportedExec.status)

        val generic = FreePpsController.mapFailure(IOException("broken pipe"))
        assertEquals(FreePpsController.Status.ERROR, generic.status)
        assertEquals("IOException", generic.errorReason)
    }

    @Test
    fun buildCommandRejectsUnknownOrInjectedActions() {
        val statusCmd = FreePpsController.buildCommand("status")
        assertTrue(statusCmd.contains(FreePpsController.CTL_PATH))
        assertTrue(statusCmd.contains(FreePpsController.BIN_PATH))
        assertTrue(statusCmd.contains(FreePpsController.DISABLE_MARKER))
        assertTrue(statusCmd.contains(FreePpsController.REMOVE_MARKER))
        assertTrue(statusCmd.endsWith("status"))

        val enableCmd = FreePpsController.buildCommand("enable")
        assertTrue(enableCmd.contains(FreePpsController.DISABLE_MARKER))
        assertTrue(enableCmd.contains(FreePpsController.REMOVE_MARKER))
        assertTrue(enableCmd.contains(FreePpsController.BIN_PATH))
        assertTrue(enableCmd.endsWith("enable"))

        // disable must still be able to stop a running daemon even if binary was removed or module disabled.
        val disableCmd = FreePpsController.buildCommand("disable")
        assertTrue(disableCmd.contains(FreePpsController.CTL_PATH))
        assertTrue(disableCmd.endsWith("disable"))

        for (bad in listOf("", "boot", "status; id", "enable && reboot")) {
            try {
                FreePpsController.buildCommand(bad)
                fail("Expected IllegalArgumentException for action: $bad")
            } catch (_: IllegalArgumentException) {
            }
        }
    }

    @Test
    fun freePpsRefreshRespectsCooldownAndRootDeniedPolicy() {
        // First launch (never checked) refreshes immediately.
        assertTrue(
            MainActivity.shouldRefreshFreePps(
                busy = false,
                rootDenied = false,
                status = FreePpsController.Status.LOADING,
                lastCheckedAtMs = 0L,
                nowElapsedMs = 1_000L,
            )
        )
        // Within 30s cooldown: skip redundant su calls on onResume.
        assertFalse(
            MainActivity.shouldRefreshFreePps(
                busy = false,
                rootDenied = false,
                status = FreePpsController.Status.ACTIVE,
                lastCheckedAtMs = 10_000L,
                nowElapsedMs = 39_999L,
            )
        )
        // After >= 30s: allow refresh.
        assertTrue(
            MainActivity.shouldRefreshFreePps(
                busy = false,
                rootDenied = false,
                status = FreePpsController.Status.ACTIVE,
                lastCheckedAtMs = 10_000L,
                nowElapsedMs = 40_000L,
            )
        )
        // Root denied previously: never re-prompt in onResume.
        assertFalse(
            MainActivity.shouldRefreshFreePps(
                busy = false,
                rootDenied = true,
                status = FreePpsController.Status.NO_ROOT,
                lastCheckedAtMs = 10_000L,
                nowElapsedMs = 1_000_000L,
            )
        )
        // Busy toggle in flight: skip refresh.
        assertFalse(
            MainActivity.shouldRefreshFreePps(
                busy = true,
                rootDenied = false,
                status = FreePpsController.Status.LOADING,
                lastCheckedAtMs = 0L,
                nowElapsedMs = 100_000L,
            )
        )
    }

    @Test
    fun commonRootShellExtractAfterReadyHandlesLfCrlfNoiseAndDenied() {
        assertEquals("ACTIVE node=qcom\n", RootShell.extractAfterReady("${RootShell.READY_TOKEN}\nACTIVE node=qcom\n"))
        assertEquals("ok\r\n", RootShell.extractAfterReady("su warn\r\n${RootShell.READY_TOKEN}\r\nok\r\n"))
        assertEquals("", RootShell.extractAfterReady("${RootShell.READY_TOKEN}\n"))
        assertNull(RootShell.extractAfterReady(null))
        assertNull(RootShell.extractAfterReady("Permission denied\n"))
        assertNull(RootShell.extractAfterReady(RootShell.READY_TOKEN))
        assertNull(RootShell.extractAfterReady("${RootShell.READY_TOKEN}suffix\n"))
    }

    @Test
    fun bundledBinaryIsStaticAarch64Elf64WithoutHardcodedUpstreamPaths() {
        val bin = resolveModuleFile("bin", "xapps-freepps")
        assertTrue("module/bin/xapps-freepps must exist", Files.isRegularFile(bin))
        val data = Files.readAllBytes(bin)
        assertTrue("ELF binary too small", data.size > 64 * 1024)

        // ELF64 little-endian AArch64 header
        assertEquals(0x7F.toByte(), data[0])
        assertEquals('E'.code.toByte(), data[1])
        assertEquals('L'.code.toByte(), data[2])
        assertEquals('F'.code.toByte(), data[3])
        assertEquals(2.toByte(), data[4]) // ELFCLASS64
        assertEquals(1.toByte(), data[5]) // ELFDATA2LSB

        val buf = ByteBuffer.wrap(data).order(ByteOrder.LITTLE_ENDIAN)
        val eMachine = buf.getShort(18).toInt() and 0xFFFF
        assertEquals("Expected EM_AARCH64 (183)", 183, eMachine)

        val ePhoff = buf.getLong(32).toInt()
        val ePhentsize = buf.getShort(54).toInt() and 0xFFFF
        val ePhnum = buf.getShort(56).toInt() and 0xFFFF
        var hasInterp = false
        var hasDynamic = false
        var loadSegments = 0
        for (i in 0 until ePhnum) {
            val base = ePhoff + i * ePhentsize
            val pType = buf.getInt(base)
            if (pType == 1) { // PT_LOAD
                loadSegments++
                val pAlign = buf.getLong(base + 48)
                assertEquals("PT_LOAD segment $i must use 64KB p_align for 16KB page safety", 0x10000L, pAlign)
            }
            if (pType == 3) hasInterp = true // PT_INTERP
            if (pType == 2) hasDynamic = true // PT_DYNAMIC
        }
        assertTrue("Expected at least one PT_LOAD segment", loadSegments > 0)
        assertFalse("Static xapps-freepps must not contain PT_INTERP", hasInterp)
        assertFalse("Static xapps-freepps must not contain PT_DYNAMIC", hasDynamic)

        val latin1 = String(data, StandardCharsets.ISO_8859_1)
        assertFalse("Must not hardcode /data/adb/modules/FreePPS", latin1.contains("/data/adb/modules/FreePPS"))
        assertFalse("Must not touch module.prop", latin1.contains("module.prop"))
    }

    @Test
    fun freeppsModuleScriptsAreStrictLfZeroEmojiAndProperlyWired() {
        val scripts = listOf("freepps-ctl.sh", "customize.sh", "boot-completed.sh", "uninstall.sh", "status.sh")
        for (name in scripts) {
            val file = resolveModuleFile(name)
            assertTrue("module/$name must exist", Files.isRegularFile(file))
            val raw = Files.readAllBytes(file)
            for (b in raw) {
                assertFalse("module/$name must use strict LF (0 CRLF)", b == '\r'.code.toByte())
            }
            val text = String(raw, StandardCharsets.UTF_8)
            for (cp in text.codePoints().toArray()) {
                assertFalse(
                    "module/$name must contain zero Unicode emojis (found U+${cp.toString(16)})",
                    cp >= 0x2600,
                )
            }
        }

        val badInputRedir = Regex("<[^\\n|;&]*2>/dev/null")
        val badOutputRedir = Regex("(?<![0-9&])>[^\\n|;&]*2>/dev/null")
        for (checked in listOf("freepps-ctl.sh", "uninstall.sh")) {
            val scriptText = Files.readString(resolveModuleFile(checked), StandardCharsets.UTF_8)
            assertFalse(
                "module/$checked must place 2>/dev/null BEFORE '< file' (POSIX left-to-right redirection)",
                badInputRedir.containsMatchIn(scriptText),
            )
            val badOuts = badOutputRedir.findAll(scriptText)
                .map { it.value }
                .filterNot { it.startsWith(">/dev/null") || it.startsWith("> /dev/null") }
                .toList()
            assertTrue(
                "module/$checked must place 2>/dev/null BEFORE '> file' (found $badOuts)",
                badOuts.isEmpty(),
            )
        }

        val ctl = Files.readString(resolveModuleFile("freepps-ctl.sh"), StandardCharsets.UTF_8)
        assertTrue(ctl.contains("CONFLICT_STANDALONE"))
        assertTrue(ctl.contains("INACTIVE_STALE"))
        assertTrue(ctl.contains("UNSUPPORTED"))
        assertTrue(ctl.contains("</dev/null >/dev/null 2>&1 &"))
        // Regression guard against /proc/[0-9]* fork storm on Android (>8s timeout on 1000+ processes).
        assertTrue("freepps-ctl.sh must use pidof fast path on /proc", ctl.contains("run_pidof xapps-freepps"))
        assertTrue("freepps-ctl.sh must use pidof fast path for standalone FreePPS", ctl.contains("run_pidof FreePPS"))
        assertFalse("freepps-ctl.sh must never scan /proc/[0-9]* unconditionally", ctl.contains("for pdir in /proc/[0-9]*"))
        // Regression guards for POSIX redirection, self-matching ps|sed, locking, rollback, and non-fractional sleep cap.
        assertTrue("freepps-ctl.sh must guard ps|sed self-match with [x]apps-freepps", ctl.contains("[x]apps-freepps"))
        assertTrue("freepps-ctl.sh must serialize mutating commands with ctl lock", ctl.contains("acquire_ctl_lock"))
        assertTrue("freepps-ctl.sh must roll back state flag on start_failed", ctl.contains("write_state_atomic \"\$prev_flag\""))
        assertTrue("freepps-ctl.sh must verify standalone argv0 before SIGKILL", ctl.contains("is_standalone_freepps_pid"))
        assertTrue("freepps-ctl.sh must cap fallback sleep loops to max 3 turns", ctl.contains("max_wait=3"))

        val customize = Files.readString(resolveModuleFile("customize.sh"), StandardCharsets.UTF_8)
        assertTrue(customize.contains("freepps-ctl.sh"))
        assertTrue(customize.contains("set_perm \"\$MODPATH/bin/xapps-freepps\" 0 0 0755"))

        val boot = Files.readString(resolveModuleFile("boot-completed.sh"), StandardCharsets.UTF_8)
        assertTrue(boot.contains("\"\$MODDIR/freepps-ctl.sh\" boot"))

        val uninstall = Files.readString(resolveModuleFile("uninstall.sh"), StandardCharsets.UTF_8)
        assertTrue(uninstall.contains("xapps-freepps"))
        assertTrue(uninstall.contains("/data/adb/xapps_freepps"))
        assertTrue("uninstall.sh must use pidof instead of /proc/[0-9]* fork storm", uninstall.contains("pidof xapps-freepps"))
        assertFalse("uninstall.sh must never scan /proc/[0-9]*", uninstall.contains("/proc/[0-9]*"))

        val status = Files.readString(resolveModuleFile("status.sh"), StandardCharsets.UTF_8)
        assertTrue(status.contains("INFO: FreePPS active"))
        assertFalse("status.sh must not pass filename argument to Toybox sync", status.contains("sync \"\$tmp\""))
    }

    /** Toybox tr loops at 100% CPU when read() fails, so it must never read procfs/sysfs directly. */
    @Test
    fun moduleScriptsNeverLetTrReadProcOrSysfsDirectly() {
        val direct = Regex("""\btr\s[^|]*<\s*"?(/proc/|/sys/|\$\{?PROC_ROOT|\$\{?[A-Z]+_NODE|\$\{?BAT_STATUS|\$1)""")
        // The pattern must still recognise the original bug.
        assertTrue(direct.containsMatchIn("{ tr '\\0' '\\n' 2>/dev/null < \"/proc/\$p/cmdline\"; }"))
        assertTrue(direct.containsMatchIn("{ tr -d '\\r' 2>/dev/null < \"\$1\"; }"))
        val scripts = resolveModuleFile("freepps-ctl.sh").parent.toFile()
            .listFiles { f -> f.name.endsWith(".sh") }.orEmpty()
        assertTrue(scripts.size > 5)
        val bad = scripts.flatMap { f ->
            f.readLines().mapIndexedNotNull { i, line ->
                if (direct.containsMatchIn(line)) "${f.name}:${i + 1}: ${line.trim()}" else null
            }
        }
        assertTrue("tr must read through cat: $bad", bad.isEmpty())
    }

    @Test
    fun shouldExplainFreePpsCoversAllFourCombinations() {
        assertTrue(MainActivity.shouldExplainFreePps(isActive = false, hidden = false))
        assertFalse(MainActivity.shouldExplainFreePps(isActive = false, hidden = true))
        assertFalse(MainActivity.shouldExplainFreePps(isActive = true, hidden = false))
        assertFalse(MainActivity.shouldExplainFreePps(isActive = true, hidden = true))
    }

    @Test
    fun freePpsIntroStringsPresentTranslatedAndPlaceholderFree() {
        val locales = listOf("values", "values-es", "values-ru", "values-tr", "values-zh")
        val keys = listOf(
            "freepps_intro_title",
            "freepps_intro_message",
            "freepps_intro_yes",
            "freepps_intro_no",
            "freepps_intro_hide",
        )
        val parsed = locales.associateWith { locale ->
            val file = resolveAppFile("src", "main", "res", locale, "strings.xml")
            assertTrue("Missing strings.xml for $locale", Files.isRegularFile(file))
            parseStringResources(file)
        }
        val tr = parsed.getValue("values-tr")
        for (locale in locales) {
            val map = parsed.getValue(locale)
            for (key in keys) {
                val value = map[key]
                assertNotNull("$locale missing $key", value)
                val trimmed = value!!.trim()
                assertTrue("$locale $key must not be blank", trimmed.isNotEmpty())
                assertFalse("$locale $key must not contain % placeholder", trimmed.contains('%'))
                if (locale != "values-tr") {
                    assertNotEquals("$locale $key must not match Turkish copy", tr[key], value)
                }
            }
        }
    }

    @Test
    fun freePpsIntroConfirmAlwaysEnablesExplicitly() {
        val source = Files.readString(
            resolveAppFile("src", "main", "kotlin", "io", "github", "leekin2", "xapps", "MainActivity.kt"),
            StandardCharsets.UTF_8,
        )
        val dialogCall = Regex("""FreePpsIntroDialog\([\s\S]*?onConfirm\s*=\s*\{([\s\S]*?)\},\s*\)""")
            .find(source)
        assertNotNull("MainActivity must wire FreePpsIntroDialog onConfirm", dialogCall)
        val confirmBody = dialogCall!!.groupValues[1]
        assertTrue(
            "FreePpsIntroDialog onConfirm must explicitly pass true to setFreePps",
            confirmBody.contains("setFreePps(true)"),
        )
        assertFalse(
            "FreePpsIntroDialog onConfirm must not toggle based on stale state",
            confirmBody.contains("toggleFreePps("),
        )
        assertTrue(
            "setFreePps must ignore enable requests when already active",
            source.contains("if (enable && freePpsSnapshot.isActive) return"),
        )
    }

    private fun parseStringResources(path: Path): Map<String, String> {
        val doc = DocumentBuilderFactory.newInstance().newDocumentBuilder().parse(path.toFile())
        val nodes = doc.getElementsByTagName("string")
        val result = LinkedHashMap<String, String>()
        for (i in 0 until nodes.length) {
            val item = nodes.item(i)
            val name = item.attributes?.getNamedItem("name")?.nodeValue ?: continue
            result[name] = item.textContent ?: ""
        }
        return result
    }

    private fun resolveAppFile(vararg segments: String): Path {
        var direct = Path.of("")
        var fromRoot = Path.of("app")
        for (seg in segments) {
            direct = direct.resolve(seg)
            fromRoot = fromRoot.resolve(seg)
        }
        return if (Files.isRegularFile(direct)) direct else fromRoot
    }

    private fun resolveModuleFile(vararg segments: String): Path {
        var rel = Path.of("module")
        var parentRel = Path.of("..", "module")
        for (seg in segments) {
            rel = rel.resolve(seg)
            parentRel = parentRel.resolve(seg)
        }
        return if (Files.isRegularFile(rel)) rel else parentRel
    }
}

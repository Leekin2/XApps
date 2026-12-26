package io.github.leekin2.xapps.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;
import static org.junit.Assert.assertTrue;

import java.io.File;
import java.nio.charset.StandardCharsets;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.concurrent.TimeUnit;
import org.junit.Assume;
import org.junit.Test;

/** Unit tests for RootShell stdout/stderr separation and READY_TOKEN extraction. */
public class RootShellTest {

    @Test
    public void zeroExitReturnsCleanStdoutEvenWhenStderrHasWarnings() {
        String out = RootShell.combineOutputForExit(
                0,
                "ACTIVE node=qcom pid=1234 pd=1 flag=1 standalone=0\n",
                "freepps-ctl.sh[440]: can't open /proc/999/cmdline\n"
        );
        assertEquals("ACTIVE node=qcom pid=1234 pd=1 flag=1 standalone=0\n", out);
    }

    @Test
    public void nonZeroExitIncludesStderrForDiagnosticsWhileKeepingStdoutLast() {
        String withBoth = RootShell.combineOutputForExit(
                2,
                "UNSUPPORTED node=none pid=none pd=na flag=0 standalone=0\n",
                "su: warning"
        );
        assertEquals("su: warning\nUNSUPPORTED node=none pid=none pd=na flag=0 standalone=0\n", withBoth);

        String stderrOnly = RootShell.combineOutputForExit(1, "", "Permission denied\n");
        assertEquals("Permission denied\n", stderrOnly);

        String stdoutOnly = RootShell.combineOutputForExit(1, "ERROR reason=start_failed\n", "");
        assertEquals("ERROR reason=start_failed\n", stdoutOnly);
    }

    @Test
    public void extractAfterReadyHandlesLfCrlfAndMissingToken() {
        assertEquals("ACTIVE\n", RootShell.extractAfterReady(RootShell.READY_TOKEN + "\nACTIVE\n"));
        assertEquals("OK\r\n", RootShell.extractAfterReady("noise\r\n" + RootShell.READY_TOKEN + "\r\nOK\r\n"));
        assertNull(RootShell.extractAfterReady(null));
        assertNull(RootShell.extractAfterReady("no token"));
    }

    @Test
    public void rootSideLimitOutlastsTheAppsOwnWait() {
        for (int seconds : new int[]{0, 3, 15, 30, 180}) {
            assertTrue(RootShell.rootLimitSeconds(seconds) > seconds + 5);
        }
        String wrapped = RootShell.bounded("id -u", 15);
        assertTrue(wrapped, wrapped.contains("timeout -k 5 60 sh -c \"$xapps_cmd\""));
        assertTrue("without timeout(1) the command still runs", wrapped.endsWith("else eval \"$xapps_cmd\"; fi"));
    }

    /** The wrapped command keeps quotes, variables, output and exit code. */
    @Test
    public void boundedCommandBehavesLikeThePlainOne() throws Exception {
        String sh = findShell();
        Assume.assumeTrue("no POSIX shell on this machine", sh != null);
        String command = "v=\"a b\"; printf '%s|it'\\''s|%s\\n' \"$v\" '$v'; false || exit 7";
        for (String prefix : new String[]{"PATH=/usr/bin:/bin:$PATH; ", "command() { return 1; }; "}) {
            // From a file: Windows drops double quotes from a command line argument.
            Path script = Files.createTempFile("xapps-rootshell-", ".sh");
            try {
                Files.write(script, (prefix + RootShell.bounded(command, 5) + "\n").getBytes(StandardCharsets.UTF_8));
                Process process = new ProcessBuilder(sh, script.toString().replace('\\', '/'))
                        .redirectErrorStream(true).start();
                process.getOutputStream().close();
                String output = new String(process.getInputStream().readAllBytes(), StandardCharsets.UTF_8);
                assertTrue(process.waitFor(20, TimeUnit.SECONDS));
                assertEquals("a b|it's|$v\n", output);
                assertEquals(7, process.exitValue());
            } finally {
                Files.deleteIfExists(script);
            }
        }
    }

    private static String findShell() {
        for (String path : new String[]{"C:\\Program Files\\Git\\usr\\bin\\sh.exe", "/bin/sh"}) {
            if (new File(path).isFile()) return path;
        }
        return null;
    }
}

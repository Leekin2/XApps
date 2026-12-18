package io.github.leekin2.xapps.common;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertNull;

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
}

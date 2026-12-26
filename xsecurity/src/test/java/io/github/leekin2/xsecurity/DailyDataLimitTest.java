package io.github.leekin2.xsecurity;

import static io.github.leekin2.xsecurity.DailyDataLimit.BLOCK;
import static io.github.leekin2.xsecurity.DailyDataLimit.LIFT;
import static io.github.leekin2.xsecurity.DailyDataLimit.MODE_BLOCK;
import static io.github.leekin2.xsecurity.DailyDataLimit.MODE_BOTH;
import static io.github.leekin2.xsecurity.DailyDataLimit.MODE_NOTIFY;
import static io.github.leekin2.xsecurity.DailyDataLimit.TELL;
import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotEquals;
import static org.junit.Assert.assertThrows;
import static org.junit.Assert.assertTrue;

import java.util.List;
import org.junit.Test;

/** Unit tests for DailyDataLimit decision logic and pure helpers. */
public class DailyDataLimitTest {
    private static final long MB = 1024L * 1024L;

    @Test
    public void decideBelowAtAndAboveLimitAcrossAllModes() {
        // Below limit -> nothing for any mode.
        assertEquals(0, DailyDataLimit.decide(100, MODE_BLOCK, 100 * MB - 1, false, false));
        assertEquals(0, DailyDataLimit.decide(100, MODE_NOTIFY, 100 * MB - 1, false, false));
        assertEquals(0, DailyDataLimit.decide(100, MODE_BOTH, 100 * MB - 1, false, false));

        // Exact limit -> triggers according to mode.
        assertEquals(BLOCK, DailyDataLimit.decide(100, MODE_BLOCK, 100 * MB, false, false));
        assertEquals(TELL, DailyDataLimit.decide(100, MODE_NOTIFY, 100 * MB, false, false));
        assertEquals(BLOCK | TELL, DailyDataLimit.decide(100, MODE_BOTH, 100 * MB, false, false));

        // Above limit -> same triggers.
        assertEquals(BLOCK, DailyDataLimit.decide(100, MODE_BLOCK, 150 * MB, false, false));
        assertEquals(TELL, DailyDataLimit.decide(100, MODE_NOTIFY, 150 * MB, false, false));
        assertEquals(BLOCK | TELL, DailyDataLimit.decide(100, MODE_BOTH, 150 * MB, false, false));
    }

    @Test
    public void decideLiftsOnNewDayRaisedLimitRemovedLimitAndSwitchToNotify() {
        // New day (usage reset below limit) -> LIFT.
        assertEquals(LIFT, DailyDataLimit.decide(100, MODE_BOTH, 5 * MB, true, false));
        assertEquals(LIFT, DailyDataLimit.decide(100, MODE_BLOCK, 0L, true, true));

        // Limit raised above today's usage -> LIFT.
        assertEquals(LIFT, DailyDataLimit.decide(200, MODE_BOTH, 150 * MB, true, false));

        // Limit removed -> LIFT when blocked, no-op when not blocked (even with used=-1).
        assertEquals(LIFT, DailyDataLimit.decide(0, MODE_BOTH, -1L, true, false));
        assertEquals(LIFT, DailyDataLimit.decide(0, MODE_BLOCK, 500 * MB, true, true));
        assertEquals(0, DailyDataLimit.decide(0, MODE_BOTH, 500 * MB, false, false));

        // Switched to Notify-only while still over limit -> LIFT and TELL if not yet told.
        assertEquals(LIFT | TELL, DailyDataLimit.decide(100, MODE_NOTIFY, 150 * MB, true, false));
        assertEquals(LIFT, DailyDataLimit.decide(100, MODE_NOTIFY, 150 * MB, true, true));
    }

    @Test
    public void decideDoesNothingWhenUsageIsUnreadable() {
        assertEquals(0, DailyDataLimit.decide(100, MODE_BOTH, -1L, true, false));
        assertEquals(0, DailyDataLimit.decide(100, MODE_BOTH, -1L, false, false));
        assertEquals(0, DailyDataLimit.decide(100, MODE_BLOCK, -1L, true, true));
        assertEquals(0, DailyDataLimit.decide(100, MODE_NOTIFY, -1L, true, false));
    }

    @Test
    public void decideSuppressesSecondNotificationSameDayButReappliesBlock() {
        assertEquals(BLOCK, DailyDataLimit.decide(100, MODE_BOTH, 150 * MB, true, true));
        assertEquals(BLOCK, DailyDataLimit.decide(100, MODE_BLOCK, 150 * MB, true, true));
        assertEquals(0, DailyDataLimit.decide(100, MODE_NOTIFY, 150 * MB, false, true));
    }

    @Test
    public void decideHandlesMaxLimitWithoutOverflow() {
        long maxBytes = 1_000_000L * MB;
        assertEquals(0, DailyDataLimit.decide(1_000_000, MODE_BOTH, maxBytes - 1, false, false));
        assertEquals(BLOCK | TELL, DailyDataLimit.decide(1_000_000, MODE_BOTH, maxBytes, false, false));
    }

    @Test
    public void closeToLimitAndNextDelay() {
        assertFalse(DailyDataLimit.closeToLimit(100, 50 * MB - 1, false));
        assertTrue(DailyDataLimit.closeToLimit(100, 50 * MB, false));
        assertTrue(DailyDataLimit.closeToLimit(100, 80 * MB, false));
        assertFalse(DailyDataLimit.closeToLimit(100, 80 * MB, true));
        assertFalse(DailyDataLimit.closeToLimit(0, 80 * MB, false));
        assertFalse(DailyDataLimit.closeToLimit(100, -1L, false));
        assertTrue(DailyDataLimit.closeToLimit(1_000_000, 500_000L * MB, false));
        assertFalse(DailyDataLimit.closeToLimit(1_000_000, 500_000L * MB - 1, false));

        assertEquals(300_000L, DailyDataLimit.nextDelayMs(false));
        assertEquals(60_000L, DailyDataLimit.nextDelayMs(true));
    }

    @Test
    public void firewallUriAndToldValueFormat() {
        assertEquals("content://com.miui.networkassistant.provider/temp_mobile_firewall/0/com.example.app",
                DailyDataLimit.firewallUri("com.example.app", 0));
        assertEquals("content://com.miui.networkassistant.provider/temp_mobile_firewall/1/com.example.app",
                DailyDataLimit.firewallUri("com.example.app", 1));

        assertEquals("2026358:500", DailyDataLimit.toldValue(2026358, 500));
        assertNotEquals(DailyDataLimit.toldValue(2026358, 500), DailyDataLimit.toldValue(2026358, 600));
        assertNotEquals(DailyDataLimit.toldValue(2026358, 500), DailyDataLimit.toldValue(2026359, 500));
    }

    /** StatisticAppTraffic as in Security 13.8. */
    @SuppressWarnings("unused")
    private static final class Before142 {
        private Object buildTrafficListForUid(int uid, int count, long start, long end, long step) { return null; }
    }

    /** StatisticAppTraffic as in Security 14.2. */
    @SuppressWarnings("unused")
    private static final class Since142 {
        private Object buildTrafficListForUid(int uid, int count, long start, long end, long step, boolean user) { return null; }
    }

    @Test
    public void hourlyMethodIsFoundBeforeAndSinceSecurity142() throws Exception {
        assertEquals(5, DailyDataLimit.hourlyMethod(Before142.class).getParameterCount());
        assertEquals(6, DailyDataLimit.hourlyMethod(Since142.class).getParameterCount());
        assertThrows(NoSuchMethodException.class, () -> DailyDataLimit.hourlyMethod(String.class));
    }

    @Test
    public void wholeUserRequestsKeepTheAppsOwnAnswer() {
        assertFalse(DailyDataLimit.wholeUser(List.of(10123, 12, 0L, 1L, 1L)));
        assertFalse(DailyDataLimit.wholeUser(List.of(10123, 12, 0L, 1L, 1L, false)));
        assertTrue(DailyDataLimit.wholeUser(List.of(10, 12, 0L, 1L, 1L, true)));
    }
}

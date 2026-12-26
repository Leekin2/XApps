package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertNotNull;
import static org.junit.Assert.assertTrue;

import java.util.ArrayList;
import java.util.Arrays;
import java.util.List;
import org.json.JSONArray;
import org.json.JSONObject;
import org.junit.Test;

public class RecorderComponentsTest {

    private static String sampleRecordingIslandJson(int actionCount) throws Exception {
        JSONObject timer = new JSONObject().put("timerType", 1).put("timerWhen", 1_700_000_000_000L);
        JSONObject paramIsland = new JSONObject()
                .put("bigIslandArea", new JSONObject()
                        .put("sameWidthDigitInfo", new JSONObject().put("timerInfo", new JSONObject(timer.toString()))));
        JSONObject chatInfo = new JSONObject().put("timerInfo", new JSONObject(timer.toString()));
        JSONArray actions = new JSONArray();
        for (int i = 0; i < actionCount; i++) {
            actions.put(new JSONObject()
                    .put("actionIcon", "miui.focus.pic_action_" + i)
                    .put("actionIconDark", "miui.focus.pic_action_" + i + "_dark")
                    .put("actionTitle", "Action " + i)
                    .put("actionIntentType", 2)
                    .put("actionIntent", "intent://action" + i));
        }
        JSONObject paramV2 = new JSONObject()
                .put("param_island", paramIsland)
                .put("chatInfo", chatInfo)
                .put("actions", actions);
        return new JSONObject().put("param_v2", paramV2).toString();
    }

    @Test
    public void islandJsonPrependsPauseButtonWhenRunningAndFreezesTimerWhenPaused() throws Exception {
        String raw = sampleRecordingIslandJson(2);
        String running = RecorderIslandJson.patch(raw, false, -1L, "Pause", "intent://pause", true);
        JSONObject runV2 = new JSONObject(running).getJSONObject("param_v2");
        JSONArray runActions = runV2.getJSONArray("actions");
        assertEquals(3, runActions.length());
        JSONObject first = runActions.getJSONObject(0);
        assertEquals(RecorderIslandJson.ICON_PAUSE, first.getString("actionIcon"));
        assertEquals(RecorderIslandJson.ICON_PAUSE_DARK, first.getString("actionIconDark"));
        assertEquals("Pause", first.getString("actionTitle"));
        assertEquals(2, first.getInt("actionIntentType"));
        assertEquals("intent://pause", first.getString("actionIntent"));
        assertEquals(1, runV2.getJSONObject("chatInfo").getJSONObject("timerInfo").getInt("timerType"));

        long pauseWall = 1_700_000_012_345L;
        String paused = RecorderIslandJson.patch(raw, true, pauseWall, "Resume", "intent://pause", true);
        JSONObject pausedV2 = new JSONObject(paused).getJSONObject("param_v2");
        JSONObject pausedBtn = pausedV2.getJSONArray("actions").getJSONObject(0);
        assertEquals(RecorderIslandJson.ICON_RESUME, pausedBtn.getString("actionIcon"));
        assertEquals(RecorderIslandJson.ICON_RESUME_DARK, pausedBtn.getString("actionIconDark"));

        JSONObject islandTimer = pausedV2.getJSONObject("param_island")
                .getJSONObject("bigIslandArea")
                .getJSONObject("sameWidthDigitInfo")
                .getJSONObject("timerInfo");
        assertEquals(2, islandTimer.getInt("timerType"));
        assertEquals(pauseWall, islandTimer.getLong("timerSystemCurrent"));
        assertEquals(1_700_000_000_000L, islandTimer.getLong("timerWhen"));

        JSONObject chatTimer = pausedV2.getJSONObject("chatInfo").getJSONObject("timerInfo");
        assertEquals(2, chatTimer.getInt("timerType"));
        assertEquals(pauseWall, chatTimer.getLong("timerSystemCurrent"));
        assertEquals(1_700_000_000_000L, chatTimer.getLong("timerWhen"));
    }

    @Test
    public void islandJsonRespectsThreeButtonLimitFoldableAndMalformedInput() throws Exception {
        String threeButtons = sampleRecordingIslandJson(3);
        String out3 = RecorderIslandJson.patch(threeButtons, false, -1L, "Pause", "intent://pause", true);
        assertEquals(3, new JSONObject(out3).getJSONObject("param_v2").getJSONArray("actions").length());

        // Foldable (addButton=false): no button added, timer still frozen when paused.
        String twoButtons = sampleRecordingIslandJson(2);
        String foldablePaused = RecorderIslandJson.patch(twoButtons, true, 1_700_000_020_000L, "Resume", "intent://pause", false);
        JSONObject foldV2 = new JSONObject(foldablePaused).getJSONObject("param_v2");
        assertEquals(2, foldV2.getJSONArray("actions").length());
        assertEquals(2, foldV2.getJSONObject("chatInfo").getJSONObject("timerInfo").getInt("timerType"));

        // Malformed inputs pass through untouched.
        assertEquals("{bad json", RecorderIslandJson.patch("{bad json", true, 100L, "P", "U", true));
        assertEquals("{\"other\":1}", RecorderIslandJson.patch("{\"other\":1}", true, 100L, "P", "U", true));
    }

    @Test
    public void appendFps120HandlesEnglishArabicPersianAndMismatches() {
        // English
        List<String> valuesEn = new ArrayList<>(Arrays.asList("15", "24", "30", "48", "60", "90"));
        List<String> labelsEn = new ArrayList<>(Arrays.asList("15fps", "24fps", "30fps", "48fps", "60fps", "90fps"));
        List<String> unrelated = new ArrayList<>(Arrays.asList("100Mbps", "50Mbps"));
        assertTrue(RecorderHooks.appendFps120(Arrays.asList(unrelated, labelsEn, valuesEn)));
        assertEquals("120", valuesEn.get(valuesEn.size() - 1));
        assertEquals("120fps", labelsEn.get(labelsEn.size() - 1));
        // Second call does not duplicate 120.
        assertFalse(RecorderHooks.appendFps120(Arrays.asList(labelsEn, valuesEn)));
        assertEquals(7, valuesEn.size());

        // Arabic-Indic digits (٩٠ -> ١٢٠)
        List<String> valuesAr = new ArrayList<>(Arrays.asList("30", "60", "90"));
        List<String> labelsAr = new ArrayList<>(Arrays.asList("٣٠ لقطة في الثانية", "٦٠ لقطة في الثانية", "٩٠ لقطة في الثانية"));
        assertTrue(RecorderHooks.appendFps120(Arrays.asList(valuesAr, labelsAr)));
        assertEquals("120", valuesAr.get(3));
        assertEquals("١٢٠ لقطة في الثانية", labelsAr.get(3));

        // Eastern Arabic / Persian digits (۹۰ -> ۱۲۰)
        List<String> valuesFa = new ArrayList<>(Arrays.asList("60", "90"));
        List<String> labelsFa = new ArrayList<>(Arrays.asList("۶۰ فریم بر ثانیه", "۹۰ فریم بر ثانیه"));
        assertTrue(RecorderHooks.appendFps120(Arrays.asList(valuesFa, labelsFa)));
        assertEquals("۱۲۰ فریم بر ثانیه", labelsFa.get(2));

        // Mismatched sizes -> untouched
        List<String> badValues = new ArrayList<>(Arrays.asList("30", "60", "90"));
        List<String> badLabels = new ArrayList<>(Arrays.asList("30fps", "90fps"));
        assertFalse(RecorderHooks.appendFps120(Arrays.asList(badValues, badLabels)));
        assertEquals(3, badValues.size());
        assertEquals(2, badLabels.size());

        // Max 60 (no 90) -> untouched
        List<String> max60Val = new ArrayList<>(Arrays.asList("30", "60"));
        List<String> max60Lbl = new ArrayList<>(Arrays.asList("30fps", "60fps"));
        assertFalse(RecorderHooks.appendFps120(Arrays.asList(max60Val, max60Lbl)));
        assertEquals(2, max60Val.size());
    }

    @Test
    public void strokeHistoryUndoClearAnd300CapAndPanelFiveLanguages() {
        RecorderPanel.StrokeHistory h = new RecorderPanel.StrokeHistory();
        assertTrue(h.isEmpty());
        assertFalse(h.undo());

        h.begin(0xFFFF3B30, 10f, 20f);
        h.addPoint(15f, 25f);
        h.addPoint(30f, 40f);
        h.end();
        assertEquals(1, h.size());
        assertEquals(3, h.get(0).count);

        assertTrue(h.undo());
        assertTrue(h.isEmpty());

        for (int i = 0; i < RecorderPanel.StrokeHistory.MAX_STROKES + 5; i++) {
            h.begin(i, i, i);
            h.end();
        }
        assertEquals(RecorderPanel.StrokeHistory.MAX_STROKES, h.size());
        assertEquals(5, h.get(0).color);
        assertEquals(RecorderPanel.StrokeHistory.MAX_STROKES + 4, h.get(h.size() - 1).color);

        h.clear();
        assertTrue(h.isEmpty());

        for (String lang : new String[]{"tr", "en", "ru", "es", "zh"}) {
            String[] w = RecorderPanel.wordsFor(lang);
            assertEquals(11, w.length);
            for (String item : w) {
                assertNotNull(item);
                assertFalse("Blank panel label for " + lang, item.isEmpty());
            }
        }
    }

    private static final class FakeHideHost implements RecorderScreenHider.StateMachine.Host {
        boolean apiAvailable = true;
        boolean projectionActive;
        Boolean lastAppliedHidden;
        int applyCount;
        long lastDelayMs = -1L;
        Runnable scheduled;
        int cancelCount;

        @Override public boolean isApiAvailable() { return apiAvailable; }
        @Override public boolean isRecorderProjectionActive() { return projectionActive; }
        @Override public void applyHidden(boolean hidden) { lastAppliedHidden = hidden; applyCount++; }
        @Override public void schedule(long delayMs, Runnable task) { lastDelayMs = delayMs; scheduled = task; }
        @Override public void cancelScheduled() { scheduled = null; cancelCount++; }

        void fireTimer() {
            Runnable r = scheduled;
            scheduled = null;
            if (r != null) r.run();
        }
    }

    @Test
    public void screenHiderCoversTheIslandWithEitherSwitch() {
        assertTrue(RecorderScreenHider.windowTitles(false, false).isEmpty());
        for (boolean statusBar : new boolean[]{true, false}) {
            java.util.Set<String> titles = RecorderScreenHider.windowTitles(statusBar, !statusBar);
            assertTrue(titles.contains("DynamicIslandWindow"));
            assertEquals(statusBar, titles.contains("FlaresView"));
            assertEquals(!statusBar, titles.contains("NotificationModalWindowManager"));
        }
    }

    @Test
    public void screenHiderStateMachineVerifiesHidesPollsAndRestores() {
        // 1. API unavailable -> never hides, never schedules.
        FakeHideHost noApi = new FakeHideHost();
        noApi.apiAvailable = false;
        noApi.projectionActive = true;
        RecorderScreenHider.StateMachine smNoApi = new RecorderScreenHider.StateMachine(noApi);
        smNoApi.onBroadcast(true);
        assertFalse(smNoApi.isHidden());
        assertEquals(0, noApi.applyCount);
        assertEquals(null, noApi.scheduled);

        // 2. Projection becomes active on 3rd verify attempt, then stops during poll.
        FakeHideHost host = new FakeHideHost();
        RecorderScreenHider.StateMachine sm = new RecorderScreenHider.StateMachine(host);
        sm.onBroadcast(true); // attempt 1 -> not active
        assertFalse(sm.isHidden());
        assertEquals(RecorderScreenHider.StateMachine.VERIFY_INTERVAL_MS, host.lastDelayMs);
        assertNotNull(host.scheduled);

        host.fireTimer(); // attempt 2 -> still not active
        assertFalse(sm.isHidden());
        assertNotNull(host.scheduled);

        host.projectionActive = true;
        host.fireTimer(); // attempt 3 -> verified!
        assertTrue(sm.isHidden());
        assertEquals(Boolean.TRUE, host.lastAppliedHidden);
        assertEquals(RecorderScreenHider.StateMachine.POLL_INTERVAL_MS, host.lastDelayMs);
        assertNotNull(host.scheduled);

        // Still active on poll -> stays hidden, reschedules 2s poll.
        host.fireTimer();
        assertTrue(sm.isHidden());
        assertNotNull(host.scheduled);

        // Projection ends -> immediately restores and stops polling (battery safe).
        host.projectionActive = false;
        host.fireTimer();
        assertFalse(sm.isHidden());
        assertEquals(Boolean.FALSE, host.lastAppliedHidden);
        assertEquals(null, host.scheduled);

        // 3. Five failed verify attempts -> gives up without hiding or leaving timer active.
        FakeHideHost neverActive = new FakeHideHost();
        RecorderScreenHider.StateMachine smFail = new RecorderScreenHider.StateMachine(neverActive);
        smFail.onBroadcast(true); // attempt 1
        for (int i = 0; i < 4; i++) {
            assertNotNull(neverActive.scheduled);
            neverActive.fireTimer(); // attempts 2..5
        }
        assertFalse(smFail.isHidden());
        assertEquals(0, neverActive.applyCount);
        assertEquals(null, neverActive.scheduled);

        // 4. Broadcast recording=false while hidden immediately restores and cancels timer.
        FakeHideHost stopHost = new FakeHideHost();
        stopHost.projectionActive = true;
        RecorderScreenHider.StateMachine smStop = new RecorderScreenHider.StateMachine(stopHost);
        smStop.onBroadcast(true);
        assertTrue(smStop.isHidden());
        smStop.onBroadcast(false);
        assertFalse(smStop.isHidden());
        assertEquals(Boolean.FALSE, stopHost.lastAppliedHidden);
        assertEquals(null, stopHost.scheduled);
    }
}

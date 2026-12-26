package io.github.leekin2.xsecurity;

import static org.junit.Assert.assertEquals;
import static org.junit.Assert.assertFalse;
import static org.junit.Assert.assertTrue;

import org.junit.Test;

public class RecorderTimelineTest {

    @Test
    public void neverPausedPassesThroughBitExactIncludingDecreasingPts() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/hevc");
        tl.track(1, "audio/mp4a-latm");

        assertEquals(100_000L, tl.map(0, 100_000L, true));
        assertEquals(116_667L, tl.map(0, 116_667L, false));
        // Decreasing PTS must pass through untouched when pause was never used.
        assertEquals(110_000L, tl.map(0, 110_000L, false));
        assertEquals(90_000L, tl.map(1, 90_000L, false));
        assertEquals(85_000L, tl.map(1, 85_000L, false));
        assertFalse(tl.paused());
        assertEquals(0L, tl.finishedPauseMs());
        assertEquals(-1L, tl.pausedAtMs());
    }

    @Test
    public void singlePauseAndResumeRemovesPausedGap() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/avc");
        tl.track(1, "audio/mp4a-latm");

        assertEquals(0L, tl.map(0, 0L, true));
        assertEquals(16_667L, tl.map(0, 16_667L, false));
        assertEquals(33_334L, tl.map(0, 33_334L, false));
        assertEquals(20_000L, tl.map(1, 20_000L, false));

        assertTrue(tl.pause(1_000L));
        assertEquals(RecorderTimeline.DROP, tl.map(0, 50_000L, false));
        assertEquals(RecorderTimeline.DROP, tl.map(1, 55_000L, false));
        assertEquals(RecorderTimeline.DROP, tl.map(0, 5_000_000L, true));

        assertTrue(tl.resume(6_000L));
        assertEquals(5_000L, tl.finishedPauseMs());

        // Non-key video frame after video drop must be dropped until key frame arrives.
        assertEquals(RecorderTimeline.DROP, tl.map(0, 5_016_667L, false));

        // Key frame arrives and establishes new offset: maxOut (33_334) + gap (16_667) = 50_001.
        long resumedVideo = tl.map(0, 5_033_334L, true);
        assertEquals(50_001L, resumedVideo);
        long nextVideo = tl.map(0, 5_050_001L, false);
        assertEquals(66_668L, nextVideo);
    }

    @Test
    public void twoPauseResumeRoundsAccumulateOffsetsCorrectly() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/avc");

        assertEquals(0L, tl.map(0, 0L, true));
        assertEquals(20_000L, tl.map(0, 20_000L, false));
        assertEquals(40_000L, tl.map(0, 40_000L, false));

        // Round 1: pause 2s
        assertTrue(tl.pause(100L));
        assertEquals(RecorderTimeline.DROP, tl.map(0, 60_000L, false));
        assertTrue(tl.resume(2_100L));

        assertEquals(60_000L, tl.map(0, 2_040_000L, true));
        assertEquals(80_000L, tl.map(0, 2_060_000L, false));

        // Round 2: pause 3s
        assertTrue(tl.pause(3_000L));
        assertEquals(RecorderTimeline.DROP, tl.map(0, 2_080_000L, false));
        assertTrue(tl.resume(6_000L));

        assertEquals(100_000L, tl.map(0, 5_060_000L, true));
        assertEquals(120_000L, tl.map(0, 5_080_000L, false));
        assertEquals(5_000L, tl.finishedPauseMs());
    }

    @Test
    public void needKeyDropsNonKeyVideoWhileAudioFlowsAndPreservesAvDelta() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/hevc");
        tl.track(1, "audio/mp4a-latm");

        assertEquals(0L, tl.map(0, 0L, true));
        assertEquals(16_000L, tl.map(0, 16_000L, false));
        assertEquals(10_000L, tl.map(1, 10_000L, false));

        assertTrue(tl.pause(500L));
        assertEquals(RecorderTimeline.DROP, tl.map(0, 32_000L, false));
        assertTrue(tl.resume(5_500L));

        // Non-key video frame dropped; does NOT consume resync.
        assertEquals(RecorderTimeline.DROP, tl.map(0, 5_000_000L, false));

        // Audio arrives first at raw 5_010_000 -> mapped to maxOut(16_000) + gap(16_000) = 32_000.
        long audioOut = tl.map(1, 5_010_000L, false);
        assertEquals(32_000L, audioOut);

        // Still non-key video -> dropped.
        assertEquals(RecorderTimeline.DROP, tl.map(0, 5_016_000L, false));

        // Key video arrives at raw 5_032_000 -> uses same offset as audio, preserving +22_000 us delta.
        long videoOut = tl.map(0, 5_032_000L, true);
        assertEquals(32_000L + (5_032_000L - 5_010_000L), videoOut);
    }

    @Test
    public void audioFallingBehindIsDroppedWhileVideoIsNudgedBy100Us() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/avc");
        tl.track(1, "audio/mp4a-latm");

        assertEquals(100_000L, tl.map(0, 100_000L, true));
        assertEquals(120_000L, tl.map(0, 120_000L, false));
        assertEquals(110_000L, tl.map(1, 110_000L, false));

        assertTrue(tl.pause(100L));
        assertTrue(tl.resume(200L));

        // Video resyncs at 120_000 + 20_000 = 140_000 (offset = 500_000 - 140_000 = 360_000).
        assertEquals(140_000L, tl.map(0, 500_000L, true));
        // Video sample with non-increasing raw PTS is nudged by +100 us, never dropped.
        assertEquals(140_100L, tl.map(0, 495_000L, false));

        // Audio sample with raw PTS mapping to <= 110_000 (470_000 - 360_000 = 110_000) is dropped.
        assertEquals(RecorderTimeline.DROP, tl.map(1, 470_000L, false));
        assertEquals(RecorderTimeline.DROP, tl.map(1, 460_000L, false));
        // Audio sample ahead of 110_000 passes.
        assertEquals(115_000L, tl.map(1, 475_000L, false));
    }

    @Test
    public void otherAndUnknownTracksPassThroughEvenWithZeroPtsAndPaused() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/avc");
        tl.track(2, "application/octet-stream");

        assertEquals(10_000L, tl.map(0, 10_000L, true));
        assertTrue(tl.pause(50L));
        assertEquals(0L, tl.map(2, 0L, false));
        assertEquals(0L, tl.map(99, 0L, false));
        assertTrue(tl.resume(500L));
        assertEquals(0L, tl.map(2, 0L, false));
    }

    @Test
    public void firstSampleOfEachAvTrackIsNeverDroppedEvenWhenPausedBeforeStart() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/hevc");
        tl.track(1, "audio/mp4a-latm");

        // Paused before any sample arrives.
        assertTrue(tl.pause(1_000L));
        // First video and first audio sample must be written so tracks are never empty.
        assertEquals(0L, tl.map(0, 0L, false));
        assertEquals(5_000L, tl.map(1, 5_000L, false));
        // Subsequent samples while paused are dropped.
        assertEquals(RecorderTimeline.DROP, tl.map(0, 16_667L, false));
        assertEquals(RecorderTimeline.DROP, tl.map(1, 25_000L, false));

        assertTrue(tl.resume(2_000L));
        assertEquals(RecorderTimeline.DROP, tl.map(0, 1_016_667L, false));
        long v = tl.map(0, 1_033_334L, true);
        assertTrue(v > 5_000L);

        // Also test pause->resume before any sample ever arrives.
        RecorderTimeline tl2 = new RecorderTimeline();
        tl2.track(0, "video/avc");
        tl2.track(1, "audio/mp4a-latm");
        assertTrue(tl2.pause(100L));
        assertTrue(tl2.resume(600L));
        assertEquals(0L, tl2.map(0, 0L, true));
        assertEquals(10_000L, tl2.map(1, 10_000L, false));
        assertEquals(16_667L, tl2.map(0, 16_667L, false));
    }

    @Test
    public void pauseResumeStateTransitionsAndDurationTotals() {
        RecorderTimeline tl = new RecorderTimeline();
        assertFalse(tl.paused());
        assertFalse(tl.resume(100L));
        assertEquals(-1L, tl.pausedAtMs());
        assertEquals(0L, tl.finishedPauseMs());

        assertTrue(tl.pause(1_000L));
        assertTrue(tl.paused());
        assertFalse(tl.pause(1_200L));
        assertEquals(1_000L, tl.pausedAtMs());
        assertEquals(0L, tl.finishedPauseMs());

        assertTrue(tl.resume(3_500L));
        assertFalse(tl.paused());
        assertEquals(-1L, tl.pausedAtMs());
        assertEquals(2_500L, tl.finishedPauseMs());

        assertTrue(tl.pause(5_000L));
        assertTrue(tl.resume(6_250L));
        assertEquals(3_750L, tl.finishedPauseMs());
    }

    @Test
    public void sixtySecond120FpsSimulationStrictlyIncreasingAndAccurateDuration() {
        RecorderTimeline tl = new RecorderTimeline();
        tl.track(0, "video/hevc");
        tl.track(1, "audio/mp4a-latm");

        final long totalRawUs = 60_000_000L; // 60 s wall-clock recording
        final long videoStepUs = 8_333L;     // ~120 fps
        final long audioStepUs = 21_333L;    // 1024 samples @ 48 kHz

        // Pause windows in microseconds: [10s..18s] (8s) and [35s..42s] (7s) => 15s paused.
        long pause1StartUs = 10_000_000L, pause1EndUs = 18_000_000L;
        long pause2StartUs = 35_000_000L, pause2EndUs = 42_000_000L;
        long expectedDurationUs = totalRawUs - ((pause1EndUs - pause1StartUs) + (pause2EndUs - pause2StartUs));

        long nextVideoUs = 0L;
        long nextAudioUs = 0L;
        long lastVideoOut = Long.MIN_VALUE;
        long lastAudioOut = Long.MIN_VALUE;
        long videoCount = 0L;
        long audioCount = 0L;
        int frameIdx = 0;

        boolean p1Done = false, r1Done = false, p2Done = false, r2Done = false;
        boolean forceSyncAfterResume = false;

        while (nextVideoUs <= totalRawUs || nextAudioUs <= totalRawUs) {
            boolean isVideo = nextVideoUs <= nextAudioUs;
            long nowUs = isVideo ? nextVideoUs : nextAudioUs;
            long nowMs = nowUs / 1_000L;

            if (!p1Done && nowUs >= pause1StartUs) {
                assertTrue(tl.pause(pause1StartUs / 1_000L));
                p1Done = true;
            }
            if (!r1Done && nowUs >= pause1EndUs) {
                assertTrue(tl.resume(pause1EndUs / 1_000L));
                r1Done = true;
                forceSyncAfterResume = true;
            }
            if (!p2Done && nowUs >= pause2StartUs) {
                assertTrue(tl.pause(pause2StartUs / 1_000L));
                p2Done = true;
            }
            if (!r2Done && nowUs >= pause2EndUs) {
                assertTrue(tl.resume(pause2EndUs / 1_000L));
                r2Done = true;
                forceSyncAfterResume = true;
            }

            if (isVideo) {
                // Request sync frame arrives 2 frames after resume, plus periodic 1-second I-frames.
                boolean key = (frameIdx % 120 == 0);
                if (forceSyncAfterResume && (frameIdx % 3 == 0)) {
                    key = true;
                    forceSyncAfterResume = false;
                }
                long out = tl.map(0, nextVideoUs, key);
                if (out != RecorderTimeline.DROP) {
                    assertTrue("Video PTS must be strictly increasing: " + out + " <= " + lastVideoOut,
                            out > lastVideoOut);
                    lastVideoOut = out;
                    videoCount++;
                }
                frameIdx++;
                nextVideoUs += videoStepUs;
            } else {
                long out = tl.map(1, nextAudioUs, false);
                if (out != RecorderTimeline.DROP) {
                    assertTrue("Audio PTS must be strictly increasing: " + out + " <= " + lastAudioOut,
                            out > lastAudioOut);
                    lastAudioOut = out;
                    audioCount++;
                }
                nextAudioUs += audioStepUs;
            }
        }

        assertTrue("Expected substantial video frames", videoCount > 5000);
        assertTrue("Expected substantial audio frames", audioCount > 2000);
        assertEquals(15_000L, tl.finishedPauseMs());
        long diffVideoMs = Math.abs(lastVideoOut - expectedDurationUs) / 1_000L;
        long diffAudioMs = Math.abs(lastAudioOut - expectedDurationUs) / 1_000L;
        assertTrue("Video duration off by " + diffVideoMs + " ms", diffVideoMs <= 150L);
        assertTrue("Audio duration off by " + diffAudioMs + " ms", diffAudioMs <= 150L);
    }
}

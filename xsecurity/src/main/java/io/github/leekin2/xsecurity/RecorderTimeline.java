package io.github.leekin2.xsecurity;

import java.util.HashMap;
import java.util.Map;

/**
 * Rewrites MediaMuxer sample timestamps so paused intervals are omitted from the recorded video.
 * Called concurrently from video and audio encoder threads; all methods are synchronized and never
 * invoke MediaMuxer.
 */
final class RecorderTimeline {
    static final int VIDEO = 1;
    static final int AUDIO = 2;
    static final int OTHER = 0;
    static final long DROP = Long.MIN_VALUE;

    private static final long DEFAULT_GAP_US = 16_667L;
    private static final long MIN_GAP_US = 1_000L;
    private static final long MAX_GAP_US = 100_000L;
    private static final long VIDEO_NUDGE_US = 100L;

    private static final class TrackState {
        final int kind;
        boolean seenFirst;
        boolean hasLastRaw;
        long lastRawPts;
        boolean hasLastOut;
        long lastOutPts;

        TrackState(int kind) {
            this.kind = kind;
        }
    }

    private final Map<Integer, TrackState> tracks = new HashMap<>();
    private boolean paused;
    private boolean everPaused;
    private boolean needKey;
    private boolean needResync;
    private boolean hasOffset;
    private long offsetUs;
    private boolean hasMaxOut;
    private long maxOutUs;
    private long videoGapUs = DEFAULT_GAP_US;
    private long pausedAtMs = -1L;
    private long finishedPauseMs;

    synchronized void track(int index, String mime) {
        if (index < 0) return;
        int kind = OTHER;
        if (mime != null) {
            if (mime.startsWith("video/")) kind = VIDEO;
            else if (mime.startsWith("audio/")) kind = AUDIO;
        }
        tracks.put(index, new TrackState(kind));
    }

    synchronized boolean pause(long nowMs) {
        if (paused) return false;
        paused = true;
        everPaused = true;
        pausedAtMs = nowMs;
        needResync = false;
        return true;
    }

    synchronized boolean resume(long nowMs) {
        if (!paused) return false;
        long duration = nowMs - pausedAtMs;
        if (duration > 0L) finishedPauseMs += duration;
        paused = false;
        pausedAtMs = -1L;
        needResync = true;
        for (TrackState ts : tracks.values()) {
            ts.hasLastRaw = false;
        }
        return true;
    }

    synchronized boolean paused() {
        return paused;
    }

    synchronized long finishedPauseMs() {
        return finishedPauseMs;
    }

    synchronized long pausedAtMs() {
        return paused ? pausedAtMs : -1L;
    }

    synchronized long map(int track, long ptsUs, boolean keyFrame) {
        TrackState ts = tracks.get(track);
        if (ts == null || ts.kind == OTHER) return ptsUs;

        if (!everPaused) {
            recordOutput(ts, ptsUs, ptsUs);
            return ptsUs;
        }

        if (paused) {
            if (!ts.seenFirst) {
                long out = hasOffset ? (ptsUs - offsetUs) : ptsUs;
                recordOutput(ts, ptsUs, out);
                return out;
            }
            if (ts.kind == VIDEO) needKey = true;
            return DROP;
        }

        if (ts.seenFirst && ts.kind == VIDEO && needKey) {
            if (!keyFrame) return DROP;
            needKey = false;
        }

        if (needResync) {
            if (hasMaxOut) {
                offsetUs = ptsUs - (maxOutUs + videoGapUs);
                hasOffset = true;
            }
            needResync = false;
        }

        long out = hasOffset ? (ptsUs - offsetUs) : ptsUs;
        if (ts.hasLastOut) {
            if (ts.kind == VIDEO) {
                if (out <= ts.lastOutPts) out = ts.lastOutPts + VIDEO_NUDGE_US;
            } else if (ts.kind == AUDIO) {
                if (out <= ts.lastOutPts) return DROP;
            }
        }
        recordOutput(ts, ptsUs, out);
        return out;
    }

    private void recordOutput(TrackState ts, long rawPtsUs, long outUs) {
        if (ts.kind == VIDEO) {
            if (ts.hasLastRaw) {
                long diff = rawPtsUs - ts.lastRawPts;
                if (diff > 0L) {
                    videoGapUs = Math.max(MIN_GAP_US, Math.min(MAX_GAP_US, diff));
                    ts.lastRawPts = rawPtsUs;
                }
            } else {
                ts.lastRawPts = rawPtsUs;
                ts.hasLastRaw = true;
            }
        }
        ts.seenFirst = true;
        ts.lastOutPts = outUs;
        ts.hasLastOut = true;
        if (!hasMaxOut || outUs > maxOutUs) {
            maxOutUs = outUs;
            hasMaxOut = true;
        }
    }
}

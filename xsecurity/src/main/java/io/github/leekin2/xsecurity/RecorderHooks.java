package io.github.leekin2.xsecurity;

import android.app.Notification;
import android.app.NotificationManager;
import android.content.Context;
import android.content.Intent;
import android.graphics.Bitmap;
import android.graphics.Canvas;
import android.graphics.Paint;
import android.graphics.Path;
import android.graphics.drawable.Icon;
import android.hardware.display.DisplayManager;
import android.media.MediaCodec;
import android.media.MediaCrypto;
import android.media.MediaFormat;
import android.media.MediaMuxer;
import android.os.Bundle;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.os.UserHandle;
import android.view.Display;
import android.view.Surface;
import android.widget.Chronometer;
import java.io.FileDescriptor;
import java.lang.ref.WeakReference;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.nio.ByteBuffer;
import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.ConcurrentHashMap;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Hooks for Xiaomi Screen Recorder (com.miui.screenrecorder):
 * - Pause/resume with MediaMuxer timestamp rewriting, Super Island button + timer freeze, and
 *   floating-window Chronometer sync.
 * - 120 fps option on >= 120 Hz displays + low-latency operating-rate hint for high-fps encodes.
 * - Floating control pill + full-screen drawing overlay.
 * - Recording state broadcasts for System UI status-bar / notification hiding.
 */
final class RecorderHooks {
    static final String RECORDER_PKG = "com.miui.screenrecorder";
    static final String SYSTEM_UI_PKG = "com.android.systemui";
    static final String ACTION_PAUSE = "io.github.leekin2.xapps.rec.PAUSE";
    static final String ACTION_STATE = "io.github.leekin2.xapps.rec.STATE";
    static final String EXTRA_RECORDING = "recording";

    private static final String ISLAND_RECEIVER = "com.miui.screenrecorder.service.IslandActionReceiver";
    private static final int ISLAND_NOTIFICATION_ID = 120;
    private static final long PANEL_SHOW_DELAY_MS = 700L;
    private static final long RECENT_ISLAND_WINDOW_MS = 5_000L;
    private static final int ICON_SIZE_PX = 96;

    private final Hooks hooks;
    private final ClassLoader loader;
    private final Handler main = new Handler(Looper.getMainLooper());
    private final Set<String> loggedOnce = ConcurrentHashMap.newKeySet();

    private final Object sessionLock = new Object();
    private final WeakHashMap<MediaMuxer, RecorderTimeline> timelines = new WeakHashMap<>();
    private volatile Session activeSession;
    private volatile Session lastSession;

    private volatile WeakReference<MediaCodec> videoEncoderRef;
    private volatile WeakReference<Object> islandMgrRef;
    private volatile Method islandNotifyMethod;
    private volatile Field islandStartTimeField;
    private volatile WeakReference<Chronometer> chronometerRef;

    private volatile long lastIslandNotifyElapsedMs = -1L;
    private volatile long lastIslandRawStartWallMs;
    private volatile boolean lastIslandMicOn;

    private final ThreadLocal<Boolean> refreshingIsland = new ThreadLocal<>();

    private RecorderPanel panel;
    private Runnable pendingPanelShow;
    private boolean wantPause;
    private boolean wantFps120;
    private boolean wantDraw;
    private boolean wantHideAny;
    private boolean foldable;

    private volatile Bitmap bmpPauseLight;
    private volatile Bitmap bmpPauseDark;
    private volatile Bitmap bmpResumeLight;
    private volatile Bitmap bmpResumeDark;

    private static final class Session {
        final MediaMuxer muxer;
        final RecorderTimeline timeline = new RecorderTimeline();
        volatile boolean ended;
        volatile boolean islandUsed;
        volatile long rawIslandStartWallMs;
        volatile boolean lastIslandMicOn;
        volatile long pausedAtWallMs = -1L;
        /** Where the recorder's own timer started, read at the first pause; -1 until then. */
        volatile long rawChronoBase = -1L;
        volatile boolean savingAdjusted;

        Session(MediaMuxer muxer) {
            this.muxer = muxer;
        }
    }

    RecorderHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install(String apkPath, String dataDir) {
        wantPause = Features.enabled(Features.REC_PAUSE);
        wantFps120 = Features.enabled(Features.REC_FPS_120);
        wantDraw = Features.enabled(Features.REC_DRAW);
        wantHideAny = Features.enabled(Features.REC_HIDE_STATUS_BAR)
                || Features.enabled(Features.REC_HIDE_NOTIFICATIONS);
        if (!wantPause && !wantFps120 && !wantDraw && !wantHideAny) return;

        foldable = isFoldableDevice(loader);
        int installed = 0;

        if (wantPause || wantDraw || wantHideAny) {
            installed += installSessionHooks();
        }
        if (wantPause || wantFps120) {
            installed += installCodecConfigureHook();
        }
        if (wantPause) {
            installed += installIslandReceiverAndNotifyHooks();
            installed += installChronometerHooks();
        }
        if (apkPath != null && !apkPath.isEmpty()) {
            try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
                if (wantPause || wantDraw || wantHideAny) {
                    deoptimizeMuxerCallers(targets);
                }
                if (wantPause) {
                    installed += installIslandDexHooks(targets);
                    installed += deoptimizeSwitchWindow(targets);
                }
                if (wantFps120) {
                    installed += installFps120Hook(targets);
                }
            } catch (Throwable t) {
                logOnce("dex_scan", "RecorderHooks DexKit scan failed", t);
            }
        }

        hooks.info("RecorderHooks ready (pause=" + wantPause + ", fps120=" + wantFps120
                + ", draw=" + wantDraw + ", hide=" + wantHideAny + ", hooks=" + installed + ")");
    }

    private int installSessionHooks() {
        int count = 0;
        try {
            Constructor<MediaMuxer> ctor = MediaMuxer.class.getDeclaredConstructor(FileDescriptor.class, int.class);
            hooks.install(ctor, chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof MediaMuxer muxer) {
                        onSessionStarted(muxer);
                    }
                } catch (Throwable t) {
                    logOnce("muxer_ctor", "RecorderHooks muxer start hook error", t);
                }
                return res;
            });
            count++;
        } catch (Throwable t) {
            logOnce("install_muxer_ctor", "RecorderHooks: MediaMuxer(fd, int) unavailable", t);
        }

        try {
            Method addTrack = MediaMuxer.class.getDeclaredMethod("addTrack", MediaFormat.class);
            hooks.install(addTrack, chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof MediaMuxer muxer) {
                        // The one-line constructor may have been compiled into its caller.
                        if (timelineFor(muxer) == null) onSessionStarted(muxer);
                        RecorderTimeline tl = timelineFor(muxer);
                        if (wantPause && tl != null && res instanceof Integer idx) {
                            Object fmtObj = chain.getArg(0);
                            String mime = fmtObj instanceof MediaFormat fmt
                                    ? fmt.getString(MediaFormat.KEY_MIME) : null;
                            tl.track(idx, mime);
                        }
                    }
                } catch (Throwable t) {
                    logOnce("muxer_add_track", "RecorderHooks addTrack error", t);
                }
                return res;
            });
            count++;
        } catch (Throwable t) {
            logOnce("install_add_track", "RecorderHooks: MediaMuxer.addTrack unavailable", t);
        }

        if (wantPause) {
            try {
                Method writeSample = MediaMuxer.class.getDeclaredMethod(
                        "writeSampleData", int.class, ByteBuffer.class, MediaCodec.BufferInfo.class);
                hooks.install(writeSample, chain -> {
                    Object[] rewritten = null;
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof MediaMuxer muxer) {
                            RecorderTimeline tl = timelineFor(muxer);
                            if (tl != null) {
                                int trackIdx = (int) chain.getArg(0);
                                Object infoObj = chain.getArg(2);
                                if (infoObj instanceof MediaCodec.BufferInfo info) {
                                    boolean keyFrame = (info.flags & MediaCodec.BUFFER_FLAG_KEY_FRAME) != 0;
                                    long mapped = tl.map(trackIdx, info.presentationTimeUs, keyFrame);
                                    if (mapped == RecorderTimeline.DROP) return null;
                                    if (mapped != info.presentationTimeUs) {
                                        MediaCodec.BufferInfo copy = new MediaCodec.BufferInfo();
                                        copy.set(info.offset, info.size, mapped, info.flags);
                                        rewritten = chain.getArgs().toArray();
                                        rewritten[2] = copy;
                                    }
                                }
                            }
                        }
                    } catch (Throwable t) {
                        logOnce("muxer_write", "RecorderHooks writeSampleData error", t);
                    }
                    // Outside the guard: the app must see a failed write once, not have it repeated.
                    return rewritten != null ? chain.proceed(rewritten) : chain.proceed();
                });
                count++;
            } catch (Throwable t) {
                logOnce("install_write_sample", "RecorderHooks: MediaMuxer.writeSampleData unavailable", t);
            }
        }

        for (String methodName : new String[]{"stop", "release"}) {
            try {
                Method m = MediaMuxer.class.getDeclaredMethod(methodName);
                hooks.install(m, chain -> {
                    try {
                        Object self = chain.getThisObject();
                        if (self instanceof MediaMuxer muxer) {
                            onSessionEnding(muxer);
                        }
                    } catch (Throwable t) {
                        logOnce("muxer_" + methodName, "RecorderHooks muxer " + methodName + " error", t);
                    }
                    return chain.proceed();
                });
                count++;
            } catch (Throwable t) {
                logOnce("install_" + methodName, "RecorderHooks: MediaMuxer." + methodName + " unavailable", t);
            }
        }
        return count;
    }

    private int installCodecConfigureHook() {
        try {
            Method cfg = codecConfigureMethod();
            int flagsIndex = cfg.getParameterCount() - 1;
            hooks.install(cfg, chain -> {
                try {
                    Object fmtObj = chain.getArg(0);
                    int flags = (int) chain.getArg(flagsIndex);
                    if (flags == MediaCodec.CONFIGURE_FLAG_ENCODE && fmtObj instanceof MediaFormat fmt) {
                        String mime = fmt.getString(MediaFormat.KEY_MIME);
                        if (mime != null && mime.startsWith("video/")) {
                            if (wantPause && chain.getThisObject() instanceof MediaCodec codec) {
                                videoEncoderRef = new WeakReference<>(codec);
                            }
                            if (wantFps120) {
                                applyHighFpsCodecHints(fmt);
                            }
                        }
                    }
                } catch (Throwable t) {
                    logOnce("codec_configure", "RecorderHooks MediaCodec.configure error", t);
                }
                return chain.proceed();
            });
            return 1;
        } catch (Throwable t) {
            logOnce("install_codec_cfg", "RecorderHooks: MediaCodec.configure unavailable", t);
            return 0;
        }
    }

    /** The public overload only forwards to the private one and may be compiled into its caller. */
    private static Method codecConfigureMethod() throws NoSuchMethodException {
        for (Method m : MediaCodec.class.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if ("configure".equals(m.getName()) && p.length == 5 && p[0] == MediaFormat.class
                    && p[1] == Surface.class && p[2] == MediaCrypto.class && p[4] == int.class) {
                return m;
            }
        }
        return MediaCodec.class.getDeclaredMethod(
                "configure", MediaFormat.class, Surface.class, MediaCrypto.class, int.class);
    }

    private static void applyHighFpsCodecHints(MediaFormat fmt) {
        try {
            if (!fmt.containsKey(MediaFormat.KEY_FRAME_RATE)) return;
            Number n = fmt.getNumber(MediaFormat.KEY_FRAME_RATE);
            int fps = n != null ? Math.round(n.floatValue()) : 0;
            if (fps >= 100) {
                fmt.setInteger(MediaFormat.KEY_OPERATING_RATE, fps);
                fmt.setInteger(MediaFormat.KEY_PRIORITY, 0);
            }
        } catch (Throwable ignored) { }
    }

    private int installIslandReceiverAndNotifyHooks() {
        int count = 0;
        try {
            Class<?> recvCls = Class.forName(ISLAND_RECEIVER, false, loader);
            Method onReceive = recvCls.getDeclaredMethod("onReceive", Context.class, Intent.class);
            hooks.install(onReceive, chain -> {
                try {
                    Object intentObj = chain.getArg(1);
                    if (intentObj instanceof Intent intent && ACTION_PAUSE.equals(intent.getAction())) {
                        main.post(this::toggle);
                        return null;
                    }
                } catch (Throwable t) {
                    logOnce("island_receiver", "RecorderHooks IslandActionReceiver error", t);
                }
                return chain.proceed();
            });
            count++;
        } catch (Throwable t) {
            hooks.info("RecorderHooks: IslandActionReceiver unavailable; Super Island action skipped");
        }

        // The short overloads only forward; whichever one survives inlining adds the icons.
        int notify = hookNotify("notifyAsUser", 1, String.class, int.class, Notification.class, UserHandle.class)
                + hookNotify("notify", 1, String.class, int.class, Notification.class)
                + hookNotify("notify", 0, int.class, Notification.class);
        if (notify == 0) hooks.info("RecorderHooks: NotificationManager notify hook unavailable");
        return count + notify;
    }

    private int hookNotify(String name, int idIndex, Class<?>... types) {
        try {
            hooks.install(NotificationManager.class.getDeclaredMethod(name, types), chain -> {
                try {
                    if ((int) chain.getArg(idIndex) == ISLAND_NOTIFICATION_ID
                            && chain.getArg(idIndex + 1) instanceof Notification n && n.extras != null) {
                        injectIslandIcons(n);
                    }
                } catch (Throwable t) {
                    logOnce("notify_icons", "RecorderHooks NotificationManager icon injection error", t);
                }
                return chain.proceed();
            });
            return 1;
        } catch (Throwable missing) {
            return 0;
        }
    }

    /** MediaMuxer's short methods can be compiled into their callers, which would skip the session hooks. */
    private void deoptimizeMuxerCallers(DexTargets targets) {
        for (String name : new String[]{"<init>", "stop", "release"}) {
            try {
                List<Method> callers = targets.matching("rec_muxer_" + name.replaceAll("[<>]", "") + "_v1", () ->
                        MethodMatcher.create().addInvoke(MethodMatcher.create()
                                .declaredClass("android.media.MediaMuxer").name(name)));
                for (Method m : callers) hooks.deoptimize(m);
            } catch (Throwable t) {
                hooks.info("RecorderHooks: callers of MediaMuxer." + name + " not found ("
                        + t.getClass().getSimpleName() + ")");
            }
        }
    }

    private int installIslandDexHooks(DexTargets targets) {
        int count = 0;
        try {
            Class<?> mgrCls = targets.classUsing("rec_island_v1", "RecorderIslandManager", "notify island, ongoing=");
            if (mgrCls != null) {
                Method notifyRec = findUniquePublicMethod(mgrCls, void.class, long.class, boolean.class);
                Method notifySaving = findUniquePublicMethod(mgrCls, void.class, String.class);
                Field startField = findUniqueInstanceLongField(mgrCls);
                islandNotifyMethod = notifyRec;
                islandStartTimeField = startField;
                for (Method m : mgrCls.getDeclaredMethods()) {
                    if (m.getReturnType() == void.class) hooks.deoptimize(m);
                }

                if (notifyRec != null) {
                    hooks.install(notifyRec, chain -> {
                        Object[] shifted = null;
                        try {
                            Object self = chain.getThisObject();
                            if (self != null) islandMgrRef = new WeakReference<>(self);
                            long rawStart = (long) chain.getArg(0);
                            boolean micOn = (boolean) chain.getArg(1);
                            boolean internal = Boolean.TRUE.equals(refreshingIsland.get());
                            if (!internal) {
                                lastIslandNotifyElapsedMs = SystemClock.elapsedRealtime();
                                lastIslandRawStartWallMs = rawStart;
                                lastIslandMicOn = micOn;
                            }
                            Session s = activeSession;
                            if (s != null && !s.ended) {
                                s.islandUsed = true;
                                if (!internal) {
                                    s.rawIslandStartWallMs = rawStart;
                                    s.lastIslandMicOn = micOn;
                                }
                                long finished = s.timeline.finishedPauseMs();
                                if (finished > 0L) {
                                    shifted = chain.getArgs().toArray();
                                    shifted[0] = s.rawIslandStartWallMs + finished;
                                }
                            }
                        } catch (Throwable t) {
                            logOnce("island_notify", "RecorderHooks island notify hook error", t);
                        }
                        return shifted != null ? chain.proceed(shifted) : chain.proceed();
                    });
                    count++;
                }

                if (notifySaving != null && startField != null) {
                    hooks.install(notifySaving, chain -> {
                        try {
                            Session s = activeSession;
                            if (s == null) s = lastSession;
                            if (s != null && !s.savingAdjusted && s.timeline.paused()) {
                                long pausedAt = s.timeline.pausedAtMs();
                                if (pausedAt >= 0L) {
                                    long ongoing = Math.max(0L, SystemClock.elapsedRealtime() - pausedAt);
                                    if (ongoing > 0L) {
                                        Object self = chain.getThisObject();
                                        if (self != null) {
                                            long cur = startField.getLong(self);
                                            if (cur > 0L) {
                                                startField.setLong(self, cur + ongoing);
                                                s.savingAdjusted = true;
                                            }
                                        }
                                    }
                                }
                            }
                        } catch (Throwable t) {
                            logOnce("island_saving", "RecorderHooks island saving hook error", t);
                        }
                        return chain.proceed();
                    });
                    count++;
                }
            } else {
                hooks.info("RecorderHooks: RecorderIslandManager not found; Super Island pause disabled");
            }
        } catch (Throwable t) {
            hooks.info("RecorderHooks: RecorderIslandManager hook skipped (" + t.getClass().getSimpleName() + ")");
        }

        try {
            Class<?> jsonCls = targets.classUsing("rec_island_json_v1", "IslandParamBuilder", "buildRecording failed: ");
            if (jsonCls != null) {
                Method buildRec = findStaticBuildRecording(jsonCls);
                if (buildRec != null) {
                    hooks.install(buildRec, chain -> {
                        Object res = chain.proceed();
                        if (!(res instanceof String json)) return res;
                        try {
                            Session s = activeSession;
                            boolean isPaused = s != null && !s.ended && s.timeline.paused();
                            long pausedWall = (s != null && s.pausedAtWallMs > 0L)
                                    ? s.pausedAtWallMs : System.currentTimeMillis();
                            String[] w = RecorderPanel.words();
                            String title = isPaused ? w[1] : w[0];
                            String uri = buildIslandActionUri();
                            return RecorderIslandJson.patch(json, isPaused, pausedWall, title, uri, !foldable);
                        } catch (Throwable t) {
                            logOnce("island_json", "RecorderHooks IslandParamBuilder hook error", t);
                            return json;
                        }
                    });
                    count++;
                }
            } else {
                hooks.info("RecorderHooks: IslandParamBuilder not found; Super Island JSON skipped");
            }
        } catch (Throwable t) {
            hooks.info("RecorderHooks: IslandParamBuilder hook skipped (" + t.getClass().getSimpleName() + ")");
        }

        return count;
    }

    private int installChronometerHooks() {
        int count = 0;
        try {
            Method setBase = Chronometer.class.getDeclaredMethod("setBase", long.class);
            hooks.install(setBase, chain -> {
                Object[] shifted = null;
                try {
                    if (chain.getThisObject() instanceof Chronometer ch) {
                        // The recorder starts its timer just before it opens the file, so there is no session yet.
                        chronometerRef = new WeakReference<>(ch);
                        Session s = activeSession;
                        // A window rebuilt after a pause passes on the shifted base of the old one.
                        if (s != null && !s.ended && s.rawChronoBase >= 0L) {
                            shifted = chain.getArgs().toArray();
                            shifted[0] = s.rawChronoBase + skippedMs(s);
                        }
                    }
                } catch (Throwable t) {
                    logOnce("chrono_setbase", "RecorderHooks Chronometer.setBase error", t);
                }
                return shifted != null ? chain.proceed(shifted) : chain.proceed();
            });
            count++;
        } catch (Throwable t) {
            logOnce("install_chrono_base", "RecorderHooks: Chronometer.setBase unavailable", t);
        }

        try {
            Method start = Chronometer.class.getDeclaredMethod("start");
            hooks.install(start, chain -> {
                Object res = chain.proceed();
                try {
                    Session s = activeSession;
                    if (s != null && !s.ended && s.timeline.paused()
                            && chain.getThisObject() instanceof Chronometer ch) {
                        ch.stop();
                    }
                } catch (Throwable t) {
                    logOnce("chrono_start", "RecorderHooks Chronometer.start error", t);
                }
                return res;
            });
            count++;
        } catch (Throwable t) {
            logOnce("install_chrono_start", "RecorderHooks: Chronometer.start unavailable", t);
        }
        return count;
    }

    /** Finished pauses plus the one in progress, so a window rebuilt while paused shows the frozen time. */
    private static long skippedMs(Session s) {
        long pausedAt = s.timeline.pausedAtMs();
        long ongoing = pausedAt >= 0L ? Math.max(0L, SystemClock.elapsedRealtime() - pausedAt) : 0L;
        return s.timeline.finishedPauseMs() + ongoing;
    }

    private int deoptimizeSwitchWindow(DexTargets targets) {
        int count = 0;
        try {
            Class<?> winCls = targets.classUsing("rec_switch_win_v1", "RecorderSwitchWindow", "notifyViewChanged  ");
            if (winCls == null) {
                hooks.info("RecorderHooks: RecorderSwitchWindow not found; deoptimize skipped");
                return 0;
            }
            for (Method m : winCls.getDeclaredMethods()) {
                if (m.getReturnType() != void.class) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == int.class && p[1] == long.class) {
                    hooks.deoptimize(m);
                    count++;
                }
            }
        } catch (Throwable t) {
            hooks.info("RecorderHooks: RecorderSwitchWindow deoptimize skipped (" + t.getClass().getSimpleName() + ")");
        }
        return count;
    }

    private int installFps120Hook(DexTargets targets) {
        try {
            Class<?> cfgCls = targets.classUsing("rec_config_v1", "defaultFrames = ");
            if (cfgCls == null) {
                hooks.info("RecorderHooks: ScreenRecorderConfig not found; 120 fps disabled");
                return 0;
            }
            List<Method> methods = targets.matching("rec_config_frames_v1", () ->
                    MethodMatcher.create()
                            .declaredClass(cfgCls.getName())
                            .returnType("void")
                            .paramCount(2)
                            .usingStrings(List.of("defaultFrames = ")));
            Method target = null;
            for (Method m : methods) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                Class<?>[] p = m.getParameterTypes();
                if (p.length == 2 && p[0] == int.class && p[1] == int.class) {
                    target = m;
                    break;
                }
            }
            if (target == null) {
                hooks.info("RecorderHooks: frame init method not found; 120 fps disabled");
                return 0;
            }
            hooks.install(target, chain -> {
                Object res = chain.proceed();
                try {
                    int max = (int) chain.getArg(0);
                    if (max >= 90 && maxDisplayRefreshRate(Features.currentApplication()) >= 119f) {
                        List<List<String>> lists = collectStaticStringArrayLists(cfgCls);
                        appendFps120(lists);
                    }
                } catch (Throwable t) {
                    logOnce("fps120_init", "RecorderHooks 120 fps list append error", t);
                }
                return res;
            });
            return 1;
        } catch (Throwable t) {
            hooks.info("RecorderHooks: 120 fps hook skipped (" + t.getClass().getSimpleName() + ")");
            return 0;
        }
    }

    private void onSessionStarted(MediaMuxer muxer) {
        Session session = new Session(muxer);
        Session previous;
        synchronized (sessionLock) {
            previous = activeSession;
            timelines.put(muxer, session.timeline);
            activeSession = session;
            if (lastIslandNotifyElapsedMs >= 0L
                    && SystemClock.elapsedRealtime() - lastIslandNotifyElapsedMs < RECENT_ISLAND_WINDOW_MS) {
                session.islandUsed = true;
                session.rawIslandStartWallMs = lastIslandRawStartWallMs;
                session.lastIslandMicOn = lastIslandMicOn;
            }
        }
        if (previous != null && !previous.ended) {
            previous.ended = true;
        }
        main.post(() -> {
            try {
                if (activeSession != session || session.ended) return;
                cancelPendingPanel();
                dismissPanel();
                if (wantHideAny) sendRecordingStateBroadcast(true);
                if (wantDraw || wantPause) {
                    pendingPanelShow = () -> {
                        try {
                            if (activeSession != session || session.ended) return;
                            boolean needPanel = wantDraw || (wantPause && (!session.islandUsed || foldable));
                            if (!needPanel) return;
                            Context app = Features.currentApplication();
                            if (app == null) return;
                            dismissPanel();
                            panel = new RecorderPanel(app, main, hooks, wantPause, wantDraw,
                                    session.timeline.paused(), this::toggle);
                            panel.show();
                        } catch (Throwable t) {
                            logOnce("panel_show", "RecorderHooks panel show error", t);
                        }
                    };
                    main.postDelayed(pendingPanelShow, PANEL_SHOW_DELAY_MS);
                }
            } catch (Throwable t) {
                logOnce("session_start_ui", "RecorderHooks session start UI error", t);
            }
        });
    }

    private void onSessionEnding(MediaMuxer muxer) {
        Session ending = null;
        synchronized (sessionLock) {
            Session cur = activeSession;
            if (cur != null && cur.muxer == muxer && !cur.ended) {
                cur.ended = true;
                ending = cur;
                lastSession = cur;
                activeSession = null;
                lastIslandNotifyElapsedMs = -1L;
            }
        }
        if (ending == null) return;
        main.post(() -> {
            try {
                cancelPendingPanel();
                dismissPanel();
                if (wantHideAny) sendRecordingStateBroadcast(false);
            } catch (Throwable t) {
                logOnce("session_end_ui", "RecorderHooks session end UI error", t);
            }
        });
    }

    private void toggle() {
        try {
            Session s = activeSession;
            if (s == null || s.ended) return;
            long nowElapsed = SystemClock.elapsedRealtime();
            long nowWall = System.currentTimeMillis();
            boolean nowPaused;
            if (!s.timeline.paused()) {
                if (!s.timeline.pause(nowElapsed)) return;
                s.pausedAtWallMs = nowWall;
                nowPaused = true;
            } else {
                if (!s.timeline.resume(nowElapsed)) return;
                s.pausedAtWallMs = -1L;
                nowPaused = false;
                requestVideoSyncFrame();
            }

            refreshIsland(s);
            refreshChronometer(s, nowPaused);
            if (panel != null) {
                panel.setPaused(nowPaused);
            }
        } catch (Throwable t) {
            logOnce("toggle", "RecorderHooks toggle failed", t);
        }
    }

    private void requestVideoSyncFrame() {
        WeakReference<MediaCodec> ref = videoEncoderRef;
        MediaCodec codec = ref != null ? ref.get() : null;
        if (codec == null) return;
        try {
            Bundle params = new Bundle();
            params.putInt(MediaCodec.PARAMETER_KEY_REQUEST_SYNC_FRAME, 0);
            codec.setParameters(params);
        } catch (Throwable ignored) { }
    }

    private void refreshIsland(Session s) {
        if (!s.islandUsed || islandNotifyMethod == null) return;
        WeakReference<Object> ref = islandMgrRef;
        Object mgr = ref != null ? ref.get() : null;
        if (mgr == null || s.rawIslandStartWallMs <= 0L) return;
        refreshingIsland.set(Boolean.TRUE);
        try {
            islandNotifyMethod.invoke(mgr, s.rawIslandStartWallMs, s.lastIslandMicOn);
        } catch (Throwable t) {
            logOnce("refresh_island", "RecorderHooks island refresh failed", t);
        } finally {
            refreshingIsland.remove();
        }
    }

    private void refreshChronometer(Session s, boolean nowPaused) {
        WeakReference<Chronometer> ref = chronometerRef;
        Chronometer ch = ref != null ? ref.get() : null;
        if (ch == null) return;
        try {
            if (nowPaused) {
                if (s.rawChronoBase < 0L) s.rawChronoBase = ch.getBase();
                ch.stop();
            } else {
                if (s.rawChronoBase >= 0L) ch.setBase(s.rawChronoBase + skippedMs(s));
                ch.start();
            }
        } catch (Throwable t) {
            logOnce("refresh_chrono", "RecorderHooks Chronometer refresh failed", t);
        }
    }

    private void sendRecordingStateBroadcast(boolean recording) {
        try {
            Context app = Features.currentApplication();
            if (app == null) return;
            Intent intent = new Intent(ACTION_STATE)
                    .setPackage(SYSTEM_UI_PKG)
                    .putExtra(EXTRA_RECORDING, recording)
                    .addFlags(Intent.FLAG_RECEIVER_FOREGROUND);
            app.sendBroadcast(intent);
        } catch (Throwable t) {
            logOnce("state_broadcast", "RecorderHooks state broadcast failed", t);
        }
    }

    private void cancelPendingPanel() {
        if (pendingPanelShow != null) {
            main.removeCallbacks(pendingPanelShow);
            pendingPanelShow = null;
        }
    }

    private void dismissPanel() {
        if (panel != null) {
            try { panel.dismiss(); } catch (Throwable ignored) { }
            panel = null;
        }
    }

    private RecorderTimeline timelineFor(MediaMuxer muxer) {
        synchronized (sessionLock) {
            return timelines.get(muxer);
        }
    }

    private void injectIslandIcons(Notification n) {
        String param = n.extras.getString("miui.focus.param");
        if (param == null || !param.contains(ACTION_PAUSE)) return;
        Bundle pics = n.extras.getBundle("miui.focus.pics");
        if (pics == null) {
            pics = new Bundle();
            n.extras.putBundle("miui.focus.pics", pics);
        }
        ensureIslandBitmaps();
        if (param.contains(RecorderIslandJson.ICON_RESUME)) {
            pics.putParcelable(RecorderIslandJson.ICON_RESUME, Icon.createWithBitmap(bmpResumeLight));
            pics.putParcelable(RecorderIslandJson.ICON_RESUME_DARK, Icon.createWithBitmap(bmpResumeDark));
        }
        if (param.contains(RecorderIslandJson.ICON_PAUSE)) {
            pics.putParcelable(RecorderIslandJson.ICON_PAUSE, Icon.createWithBitmap(bmpPauseLight));
            pics.putParcelable(RecorderIslandJson.ICON_PAUSE_DARK, Icon.createWithBitmap(bmpPauseDark));
        }
    }

    private void ensureIslandBitmaps() {
        if (bmpPauseLight != null) return;
        synchronized (this) {
            if (bmpPauseLight != null) return;
            bmpPauseLight = drawIslandIcon(false, 0xFF333333);
            bmpPauseDark = drawIslandIcon(false, 0xFFFFFFFF);
            bmpResumeLight = drawIslandIcon(true, 0xFF333333);
            bmpResumeDark = drawIslandIcon(true, 0xFFFFFFFF);
        }
    }

    private static Bitmap drawIslandIcon(boolean resume, int color) {
        Bitmap bmp = Bitmap.createBitmap(ICON_SIZE_PX, ICON_SIZE_PX, Bitmap.Config.ARGB_8888);
        Canvas canvas = new Canvas(bmp);
        float size = ICON_SIZE_PX;
        float cx = size * 0.5f;
        float cy = size * 0.5f;
        float stroke = size * 0.07f;

        Paint ring = new Paint(Paint.ANTI_ALIAS_FLAG);
        ring.setStyle(Paint.Style.STROKE);
        ring.setStrokeWidth(stroke);
        ring.setColor(color);
        canvas.drawCircle(cx, cy, (size - stroke) * 0.5f, ring);

        Paint fill = new Paint(Paint.ANTI_ALIAS_FLAG);
        fill.setStyle(Paint.Style.FILL);
        fill.setColor(color);
        if (!resume) {
            float barW = size * 0.095f;
            float barH = size * 0.36f;
            float gap = size * 0.09f;
            float top = cy - barH * 0.5f;
            float bottom = cy + barH * 0.5f;
            float r = barW * 0.45f;
            canvas.drawRoundRect(cx - gap * 0.5f - barW, top, cx - gap * 0.5f, bottom, r, r, fill);
            canvas.drawRoundRect(cx + gap * 0.5f, top, cx + gap * 0.5f + barW, bottom, r, r, fill);
        } else {
            Path tri = new Path();
            float halfH = size * 0.19f;
            float left = cx - size * 0.10f;
            float right = cx + size * 0.21f;
            tri.moveTo(left, cy - halfH);
            tri.lineTo(right, cy);
            tri.lineTo(left, cy + halfH);
            tri.close();
            canvas.drawPath(tri, fill);
        }
        return bmp;
    }

    private static String buildIslandActionUri() {
        return new Intent(ACTION_PAUSE)
                .setClassName(RECORDER_PKG, ISLAND_RECEIVER)
                .addFlags(Intent.FLAG_RECEIVER_FOREGROUND)
                .toUri(Intent.URI_INTENT_SCHEME);
    }

    private static boolean isFoldableDevice(ClassLoader loader) {
        try {
            Class<?> sp = Class.forName("android.os.SystemProperties", false, loader);
            Method getInt = sp.getMethod("getInt", String.class, int.class);
            int multi = (Integer) getInt.invoke(null, "persist.sys.multi_display_type", 1);
            int legacy = (Integer) getInt.invoke(null, "persist.sys.muiltdisplay_type", 0);
            return FlagshipAppHooks.isFoldableDisplayType(multi, legacy);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static float maxDisplayRefreshRate(Context ctx) {
        if (ctx == null) return 0f;
        try {
            DisplayManager dm = ctx.getSystemService(DisplayManager.class);
            Display d = dm != null ? dm.getDisplay(Display.DEFAULT_DISPLAY) : null;
            if (d == null) return 0f;
            Display.Mode[] modes = d.getSupportedModes();
            float max = 0f;
            if (modes != null) {
                for (Display.Mode m : modes) {
                    if (m.getRefreshRate() > max) max = m.getRefreshRate();
                }
            }
            return max;
        } catch (Throwable ignored) {
            return 0f;
        }
    }

    @SuppressWarnings("unchecked")
    private static List<List<String>> collectStaticStringArrayLists(Class<?> cls) {
        List<List<String>> result = new ArrayList<>();
        for (Field f : cls.getDeclaredFields()) {
            if (!Modifier.isStatic(f.getModifiers())) continue;
            if (!ArrayList.class.isAssignableFrom(f.getType())) continue;
            try {
                f.setAccessible(true);
                Object val = f.get(null);
                if (val instanceof ArrayList<?> list && !list.isEmpty()) {
                    boolean allStrings = true;
                    for (Object item : list) {
                        if (!(item instanceof String)) {
                            allStrings = false;
                            break;
                        }
                    }
                    if (allStrings) {
                        result.add((List<String>) list);
                    }
                }
            } catch (Throwable ignored) { }
        }
        return result;
    }

    /**
     * Pure-Java helper that finds the matching frame-rate value list (all ASCII digits ending in
     * "90") and localized label list (same size, last item containing 90 in ASCII or localized
     * decimal digits) and appends 120 to both. Returns true when appended.
     */
    static boolean appendFps120(List<? extends List<String>> candidates) {
        if (candidates == null || candidates.size() < 2) return false;
        List<String> values = null;
        for (List<String> list : candidates) {
            if (isFrameValueList(list)) {
                if (values != null) return false;
                values = list;
            }
        }
        if (values == null || values.contains("120")) return false;
        int size = values.size();

        List<String> labels = null;
        String newLabel = null;
        for (List<String> list : candidates) {
            if (list == values || list == null || list.size() != size) continue;
            String last = list.get(size - 1);
            String replaced = replaceLocalized90With120(last);
            if (replaced != null) {
                if (labels != null) return false;
                labels = list;
                newLabel = replaced;
            }
        }
        if (labels == null || newLabel == null) return false;

        values.add("120");
        labels.add(newLabel);
        return true;
    }

    private static boolean isFrameValueList(List<String> list) {
        if (list == null || list.isEmpty()) return false;
        for (String item : list) {
            if (item == null || item.isEmpty()) return false;
            for (int i = 0; i < item.length(); i++) {
                char c = item.charAt(i);
                if (c < '0' || c > '9') return false;
            }
        }
        return "90".equals(list.get(list.size() - 1));
    }

    static String replaceLocalized90With120(String label) {
        if (label == null || label.length() < 2) return null;
        for (int i = 0; i < label.length() - 1; i++) {
            char c9 = label.charAt(i);
            char c0 = label.charAt(i + 1);
            if (Character.digit(c9, 10) == 9 && Character.digit(c0, 10) == 0 && (c9 - 9) == c0) {
                // Ensure it is not part of a larger number.
                if (i > 0 && Character.isDigit(label.charAt(i - 1))) continue;
                if (i + 2 < label.length() && Character.isDigit(label.charAt(i + 2))) continue;
                char d1 = (char) (c0 + 1);
                char d2 = (char) (c0 + 2);
                return label.substring(0, i) + d1 + d2 + c0 + label.substring(i + 2);
            }
        }
        return null;
    }

    private static Method findUniquePublicMethod(Class<?> cls, Class<?> ret, Class<?>... params) {
        Method match = null;
        for (Method m : cls.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isPublic(mods) || Modifier.isStatic(mods) || m.isSynthetic() || m.isBridge()) continue;
            if (m.getReturnType() != ret) continue;
            if (!java.util.Arrays.equals(m.getParameterTypes(), params)) continue;
            if (match != null) return null;
            match = m;
        }
        if (match != null) match.setAccessible(true);
        return match;
    }

    private static Field findUniqueInstanceLongField(Class<?> cls) {
        Field match = null;
        for (Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            if (f.getType() != long.class) continue;
            if (match != null) return null;
            match = f;
        }
        if (match != null) match.setAccessible(true);
        return match;
    }

    private static Method findStaticBuildRecording(Class<?> cls) {
        Class<?>[] expected = {
                String.class, String.class, long.class, boolean.class,
                String.class, String.class, String.class, String.class
        };
        Method match = null;
        for (Method m : cls.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (!Modifier.isStatic(mods) || m.isSynthetic() || m.isBridge()) continue;
            if (m.getReturnType() != String.class) continue;
            if (!java.util.Arrays.equals(m.getParameterTypes(), expected)) continue;
            if (match != null) return null;
            match = m;
        }
        if (match != null) match.setAccessible(true);
        return match;
    }

    private void logOnce(String key, String message, Throwable t) {
        if (loggedOnce.add(key)) {
            hooks.error(message, t);
        }
    }
}

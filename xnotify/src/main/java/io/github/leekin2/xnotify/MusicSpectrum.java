package io.github.leekin2.xnotify;

import android.annotation.SuppressLint;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.graphics.Canvas;
import android.graphics.LinearGradient;
import android.graphics.Paint;
import android.graphics.Shader;
import android.media.AudioAttributes;
import android.media.AudioDeviceCallback;
import android.media.AudioDeviceInfo;
import android.media.AudioManager;
import android.media.AudioPlaybackConfiguration;
import android.media.audiofx.Visualizer;
import android.os.Handler;
import android.os.HandlerThread;
import android.os.Looper;
import android.os.PowerManager;
import android.os.Process;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import io.github.libxposed.api.XposedInterface;
import java.lang.ref.WeakReference;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.Locale;
import java.util.Objects;
import java.util.concurrent.atomic.AtomicIntegerArray;
import java.util.concurrent.atomic.AtomicReference;
import java.util.function.LongSupplier;

/**
 * Replaces the music island's canned Lottie wave animation with live 4-band audio spectrum bars
 * (bass to treble) painted in HyperOS's album-art gradient.
 *
 * Architecture (v2):
 * 1. HostContext: always resolves com.android.systemui (UID 10206) via ActivityThread rather than
 *    miui.systemui.plugin's PluginContextWrapper (UID 1000) for AudioManager/PowerManager/receivers.
 * 2. MediaBridge: hooks MiuiIslandMediaControllerImpl to obtain active appUid, playbackLocation
 *    (local vs remote cast), and track identity.
 * 3. PlaybackTracker: registers AudioManager.AudioPlaybackCallback + AudioDeviceCallback + volume
 *    and screen receivers on HostContext to discover the active media audioSessionId and per-app /
 *    SoundAssistant / master mute state in real time.
 * 4. SpectrumEngine: runs ALL Visualizer Binder IPC, capture, and band-RMS + PEAK_RMS DSP on a
 *    dedicated HandlerThread ("xnotify-spectrum") — zero IPC on the SystemUI main thread / onDraw.
 *    Tries Visualizer(activeSessionId) first to bypass AudioOut_D (PRIMARY|FAST) blindness on
 *    DEEP_BUFFER / DIRECT / OFFLOAD tracks, falling back once to Visualizer(0) before yielding to
 *    HyperOS's native animation.
 * 5. State machine: distinguishes LIVE_SILENT_HOLD (quiet intro/buffering while callbacks stay
 *    alive — never jumps to fake Lottie) from true probe/HAL failure (FALLBACK_NATIVE) and mute
 *    (MUTED_IDLE). Suppresses asynchronous Lottie restarts via registerLottieCallback().
 */
final class MusicSpectrum {
    private static final String TAG = "XNotify";
    private static final String HOLDER = "miui.systemui.dynamicisland.module.IslandIconViewHolder";
    private static final String HOLDER_COMPANION = HOLDER + "$Companion";
    private static final String MEDIA_CONTROLLER =
            "com.android.systemui.statusbar.notification.mediaisland.MiuiIslandMediaControllerImpl";

    private static final class MainHandler {
        static final Handler INSTANCE = new Handler(Looper.getMainLooper());
    }

    private static final float[] BAND_EDGES = {40f, 250f, 1000f, 4000f, 14000f};
    /** Mild 1/f pink-noise tilt compensation from bass to treble. */
    private static final float[] BAND_WEIGHTS = {0.85f, 1.00f, 1.15f, 1.35f};

    /** Timing and DSP constants (package-private for unit tests). */
    static final long NO_CALLBACK_FALLBACK_MS = 1_500L;
    static final long SESSION_PROBE_MS = 1_200L;
    static final long GLOBAL_PROBE_MS = 1_200L;
    static final long SILENT_FALLBACK_MS = 1_800L;
    static final long MID_SONG_SILENT_FALLBACK_MS = 3_500L;
    static final long SILENT_HOLD_MS = 450L;
    static final long RETRY_COOLDOWN_MS = 10_000L;
    static final long MIN_REPROBE_MS = 1_000L;
    static final long SILENT_REPROBE_MS = 15_000L;
    static final long ROUTE_SETTLE_MS = 350L;
    static final long[] SERVER_DIED_BACKOFF_MS = {1_000L, 3_000L, 10_000L};
    static final int MAX_FALLBACK_REPROBES = 3;
    static final float SIGNAL_EPSILON = 0.005f;
    static final float REST_LEVEL = 0.12f;
    /** Peak-RMS noise gate in milliBels (-58 dBFS); suppresses SCALING_MODE_NORMALIZED floor hiss. */
    static final int RMS_SILENCE_GATE_MB = -5_800;
    static final int RMS_SOFT_KNEE_END_MB = -4_200;
    /** Lower RMS gate for post-volume global mix Visualizer(0) so low volume steps stay alive. */
    static final int SESSION_ZERO_RMS_SILENCE_GATE_MB = -6_800;
    static final int SESSION_ZERO_RMS_SOFT_KNEE_END_MB = -5_200;
    static final float NOISE_FLOOR_DB = 8.0f;
    static final float MIN_ADAPTIVE_RANGE_DB = 28.0f;
    static final float MAX_ADAPTIVE_RANGE_DB = 42.0f;
    static final int PLAYER_STATE_STARTED = 2;
    static final int PLAYER_TYPE_SOUNDPOOL = 3;
    static final int PLAYBACK_LOCATION_LOCAL = 0;
    static final int PLAYBACK_LOCATION_LOCAL_CAST = 1;
    static final int PLAYBACK_LOCATION_REMOTE = 2;

    static final String ACTION_VOLUME_CHANGED = "android.media.VOLUME_CHANGED_ACTION";
    static final String ACTION_STREAM_MUTE_CHANGED = "android.media.STREAM_MUTE_CHANGED_ACTION";
    static final String ACTION_MASTER_MUTE_CHANGED = "android.media.MASTER_MUTE_CHANGED_ACTION";
    static final String EXTRA_VOLUME_STREAM_TYPE = "android.media.EXTRA_VOLUME_STREAM_TYPE";

    enum RenderMode {
        PROBING,
        LIVE_BARS,
        LIVE_SILENT_HOLD,
        MUTED_IDLE,
        IDLE_PAUSED,
        FALLBACK_NATIVE
    }

    enum EngineState {
        STOPPED,
        PROBING,
        LIVE_ACTIVE,
        LIVE_SILENT_HOLD,
        FALLBACK_NATIVE
    }

    /** Immutable snapshot extracted from MiuiIslandMediaControllerImpl / MediaData. */
    static final class MediaSnapshot {
        static final MediaSnapshot EMPTY = new MediaSnapshot(-1, null, false, false, null, null);
        final int appUid;
        final String packageName;
        final boolean playing;
        final boolean remotePlayback;
        final String notificationKey;
        final String trackFingerprint;

        MediaSnapshot(int appUid, String packageName, boolean playing, boolean remotePlayback,
                String notificationKey, String trackFingerprint) {
            this.appUid = appUid;
            this.packageName = packageName;
            this.playing = playing;
            this.remotePlayback = remotePlayback;
            this.notificationKey = notificationKey;
            this.trackFingerprint = trackFingerprint;
        }
    }

    /** Testable projection of android.media.AudioPlaybackConfiguration. */
    static final class PlaybackInfo {
        final int sessionId;
        final int clientUid;
        final int playerState;
        final int playerType;
        final int usage;
        final boolean muted;
        final int mutedBy;
        final boolean spatialized;

        PlaybackInfo(int sessionId, int clientUid, int playerState, int playerType, int usage,
                boolean muted, int mutedBy, boolean spatialized) {
            this.sessionId = sessionId;
            this.clientUid = clientUid;
            this.playerState = playerState;
            this.playerType = playerType;
            this.usage = usage;
            this.muted = muted;
            this.mutedBy = mutedBy;
            this.spatialized = spatialized;
        }

        boolean isEffectivelyMuted() {
            return muted || mutedBy != 0;
        }
    }

    /** Minimal abstraction over android.media.audiofx.Visualizer for deterministic JVM testing. */
    interface VisualizerHandle {
        boolean getEnabled();
        int setEnabled(boolean enabled);
        int[] getCaptureSizeRange();
        int setCaptureSize(int size);
        int setScalingMode(int mode);
        int setMeasurementMode(int mode);
        int getMeasurementPeakRms(Visualizer.MeasurementPeakRms out);
        int getMaxCaptureRate();
        int setDataCaptureListener(Visualizer.OnDataCaptureListener listener, int rate,
                boolean waveform, boolean fft);
        void setServerDiedListener(Runnable onServerDied);
        void release();
    }

    interface VisualizerFactory {
        VisualizerHandle create(int audioSessionId);
    }

    private static final class LottieMethods {
        final Method pauseAnimation;
        final Method resumeAnimation;
        final Method playAnimation;
        final Method isAnimating;

        LottieMethods(Class<?> type) {
            pauseAnimation = findNoArgMethod(type, "pauseAnimation");
            resumeAnimation = findNoArgMethod(type, "resumeAnimation");
            playAnimation = findNoArgMethod(type, "playAnimation");
            isAnimating = findNoArgMethod(type, "isAnimating");
        }

        private static Method findNoArgMethod(Class<?> type, String name) {
            try {
                Method m = type.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private static final ClassValue<LottieMethods> LOTTIE_METHODS = new ClassValue<>() {
        @Override
        protected LottieMethods computeValue(Class<?> type) {
            return new LottieMethods(type);
        }
    };

    /** Cached reflection helpers for @SystemApi / @hide Android 15-17 audio methods. */
    private static final class AudioCompat {
        private static final Method APC_GET_SESSION_ID = findMethod(AudioPlaybackConfiguration.class, "getSessionId");
        private static final Method APC_GET_CLIENT_UID = findMethod(AudioPlaybackConfiguration.class, "getClientUid");
        private static final Method APC_GET_PLAYER_STATE = findMethod(AudioPlaybackConfiguration.class, "getPlayerState");
        private static final Method APC_GET_PLAYER_TYPE = findMethod(AudioPlaybackConfiguration.class, "getPlayerType");
        private static final Method APC_IS_MUTED = findMethod(AudioPlaybackConfiguration.class, "isMuted");
        private static final Method APC_GET_MUTED_BY = findMethod(AudioPlaybackConfiguration.class, "getMutedBy");
        private static final Method AM_IS_MASTER_MUTE = findMethod(AudioManager.class, "isMasterMute");
        private static final Method VIS_SET_SERVER_DIED = findServerDiedMethod();

        private static Method findMethod(Class<?> cls, String name) {
            try {
                Method m = cls.getMethod(name);
                m.setAccessible(true);
                return m;
            } catch (Throwable ignored) {
                try {
                    Method m = cls.getDeclaredMethod(name);
                    m.setAccessible(true);
                    return m;
                } catch (Throwable ignored2) {
                    return null;
                }
            }
        }

        private static Method findServerDiedMethod() {
            try {
                for (Method m : Visualizer.class.getDeclaredMethods()) {
                    if ("setServerDiedListener".equals(m.getName()) && m.getParameterCount() == 1) {
                        m.setAccessible(true);
                        return m;
                    }
                }
            } catch (Throwable ignored) { }
            return null;
        }

        static boolean isMasterMute(AudioManager am) {
            if (am == null || AM_IS_MASTER_MUTE == null) return false;
            try {
                return Boolean.TRUE.equals(AM_IS_MASTER_MUTE.invoke(am));
            } catch (Throwable ignored) {
                return false;
            }
        }

        static List<PlaybackInfo> toPlaybackInfos(List<AudioPlaybackConfiguration> configs) {
            List<PlaybackInfo> out = new ArrayList<>();
            if (configs == null || configs.isEmpty()) return out;
            for (AudioPlaybackConfiguration cfg : configs) {
                if (cfg == null) continue;
                int sessionId = invokeInt(APC_GET_SESSION_ID, cfg, 0);
                int clientUid = invokeInt(APC_GET_CLIENT_UID, cfg, -1);
                int state = invokeInt(APC_GET_PLAYER_STATE, cfg, -1);
                int type = invokeInt(APC_GET_PLAYER_TYPE, cfg, -1);
                boolean muted = invokeBool(APC_IS_MUTED, cfg, false);
                int mutedBy = invokeInt(APC_GET_MUTED_BY, cfg, 0);
                int usage = AudioAttributes.USAGE_UNKNOWN;
                try {
                    AudioAttributes attr = cfg.getAudioAttributes();
                    if (attr != null) usage = attr.getUsage();
                } catch (Throwable ignored) { }
                out.add(new PlaybackInfo(sessionId, clientUid, state, type, usage, muted, mutedBy, false));
            }
            return out;
        }

        static Object createServerDiedProxy(Class<?> iface, Runnable callback) {
            return java.lang.reflect.Proxy.newProxyInstance(
                    iface.getClassLoader(),
                    new Class<?>[]{iface},
                    (p, m, args) -> {
                        String name = m.getName();
                        if ("onServerDied".equals(name)) {
                            callback.run();
                            return null;
                        }
                        if ("hashCode".equals(name) && m.getParameterCount() == 0) {
                            return System.identityHashCode(p);
                        }
                        if ("equals".equals(name) && m.getParameterCount() == 1) {
                            return args != null && args[0] == p;
                        }
                        if ("toString".equals(name) && m.getParameterCount() == 0) {
                            return "XNotifyVisualizerServerDiedListener";
                        }
                        Class<?> ret = m.getReturnType();
                        if (ret == boolean.class) return Boolean.FALSE;
                        if (ret == int.class) return 0;
                        return null;
                    });
        }

        static void attachServerDiedListener(Visualizer v, Runnable callback) {
            if (v == null || callback == null || VIS_SET_SERVER_DIED == null) return;
            try {
                Class<?> iface = VIS_SET_SERVER_DIED.getParameterTypes()[0];
                Object proxy = createServerDiedProxy(iface, callback);
                VIS_SET_SERVER_DIED.invoke(v, proxy);
            } catch (Throwable ignored) { }
        }

        private static int invokeInt(Method m, Object target, int fallback) {
            if (m == null || target == null) return fallback;
            try {
                Object r = m.invoke(target);
                return r instanceof Integer i ? i : fallback;
            } catch (Throwable ignored) {
                return fallback;
            }
        }

        private static boolean invokeBool(Method m, Object target, boolean fallback) {
            if (m == null || target == null) return fallback;
            try {
                Object r = m.invoke(target);
                return r instanceof Boolean b ? b : fallback;
            } catch (Throwable ignored) {
                return fallback;
            }
        }
    }

    private static final class AndroidVisualizerHandle implements VisualizerHandle {
        private final Visualizer delegate;

        AndroidVisualizerHandle(int audioSessionId) {
            this.delegate = new Visualizer(audioSessionId);
        }

        @Override public boolean getEnabled() { return delegate.getEnabled(); }
        @Override public int setEnabled(boolean enabled) { return delegate.setEnabled(enabled); }
        @Override public int[] getCaptureSizeRange() { return Visualizer.getCaptureSizeRange(); }
        @Override public int setCaptureSize(int size) { return delegate.setCaptureSize(size); }
        @Override public int setScalingMode(int mode) { return delegate.setScalingMode(mode); }
        @Override public int setMeasurementMode(int mode) { return delegate.setMeasurementMode(mode); }
        @Override public int getMeasurementPeakRms(Visualizer.MeasurementPeakRms out) { return delegate.getMeasurementPeakRms(out); }
        @Override public int getMaxCaptureRate() { return Visualizer.getMaxCaptureRate(); }
        @Override public int setDataCaptureListener(Visualizer.OnDataCaptureListener l, int r, boolean w, boolean f) {
            return delegate.setDataCaptureListener(l, r, w, f);
        }
        @Override public void setServerDiedListener(Runnable onServerDied) {
            AudioCompat.attachServerDiedListener(delegate, onServerDied);
        }
        @Override public void release() { delegate.release(); }
    }

    static Object createServerDiedProxy(Class<?> iface, Runnable callback) {
        return AudioCompat.createServerDiedProxy(iface, callback);
    }

    private final XposedInterface xposed;

    MusicSpectrum(XposedInterface xposed) {
        this.xposed = xposed;
    }

    void install(ClassLoader systemUi) throws Exception {
        SpectrumEngine.INSTANCE.setXposed(xposed);
        hookMediaController(systemUi);
        SystemUiPlugin.onLoaded(xposed, systemUi, this::hookPlugin);
    }

    /**
     * Bridges MiuiIslandMediaControllerImpl (com.android.systemui) to SpectrumEngine so we know
     * the exact active media appUid, remote-cast state, and track changes without guessing.
     */
    private void hookMediaController(ClassLoader systemUi) {
        try {
            Class<?> ctrl = Class.forName(MEDIA_CONTROLLER, false, systemUi);
            Field castTypeField = findFieldOptional(ctrl, "castDeviceType");
            AtomicReference<MediaFields> mediaFieldsRef = new AtomicReference<>();

            for (Method m : ctrl.getDeclaredMethods()) {
                if ("addDynamicIslandView".equals(m.getName()) && m.getParameterCount() == 3) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            String argKey = chain.getArg(0) instanceof String s ? s : null;
                            Object mediaData = chain.getArg(2);
                            if (mediaData != null) {
                                MediaFields mf = mediaFieldsRef.get();
                                if (mf == null || mf.owner != mediaData.getClass()) {
                                    mf = new MediaFields(mediaData.getClass());
                                    mediaFieldsRef.set(mf);
                                }
                                String castType = castTypeField != null && self != null
                                        && castTypeField.get(self) instanceof String s ? s : "local";
                                SpectrumEngine.INSTANCE.onMediaUpdated(mf.read(mediaData, castType, argKey));
                            }
                        } catch (Throwable ignored) { }
                        return result;
                    });
                } else if (m.getName().startsWith("removeDynamicIslandView") && m.getParameterCount() == 2) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object arg0 = chain.getArg(0);
                            if (arg0 instanceof String key) {
                                SpectrumEngine.INSTANCE.onMediaRemoved(key);
                            }
                        } catch (Throwable ignored) { }
                        return result;
                    });
                }
            }
            deoptimizeByName(ctrl, "onCastInfoChanged", "reInflateView$2");
            try {
                Class<?> lambda = Class.forName(
                        MEDIA_CONTROLLER + "$mediaDataChangeListener$1$$ExternalSyntheticLambda0", false, systemUi);
                deoptimizeByName(lambda, "invoke");
            } catch (Throwable ignored) { }
        } catch (Throwable ignored) {
            // Optional enrichment; spectrum still operates via IslandIconViewHolder + AudioPlaybackCallback.
        }
    }

    private static final class MediaFields {
        final Class<?> owner;
        final Field appUid;
        final Field packageName;
        final Field isPlaying;
        final Field playbackLocation;
        final Field notificationKey;
        final Field mediaId;
        final Field song;
        final Field artist;

        MediaFields(Class<?> owner) {
            this.owner = owner;
            this.appUid = findFieldOptional(owner, "appUid");
            this.packageName = findFieldOptional(owner, "packageName");
            this.isPlaying = findFieldOptional(owner, "isPlaying");
            this.playbackLocation = findFieldOptional(owner, "playbackLocation");
            this.notificationKey = findFieldOptional(owner, "notificationKey");
            this.mediaId = findFieldOptional(owner, "mediaId");
            this.song = findFieldOptional(owner, "song");
            this.artist = findFieldOptional(owner, "artist");
        }

        MediaSnapshot read(Object data, String castDeviceType, String fallbackKey) {
            int uid = readInt(appUid, data, -1);
            String pkg = readStr(packageName, data);
            boolean playing = readBool(isPlaying, data, false);
            int loc = readInt(playbackLocation, data, PLAYBACK_LOCATION_LOCAL);
            String key = readStr(notificationKey, data);
            if (key == null || key.isEmpty()) key = fallbackKey;
            String mid = readStr(mediaId, data);
            String title = readStr(song, data);
            String art = readStr(artist, data);
            String fp = (pkg != null ? pkg : "") + "|" + (mid != null ? mid : "")
                    + "|" + (title != null ? title : "") + "|" + (art != null ? art : "");
            boolean remote = isRemotePlayback(loc, castDeviceType);
            return new MediaSnapshot(uid, pkg, playing, remote, key, fp);
        }

        private static int readInt(Field f, Object o, int def) {
            if (f == null || o == null) return def;
            try {
                Object v = f.get(o);
                return v instanceof Number n ? n.intValue() : def;
            } catch (Throwable ignored) {
                return def;
            }
        }

        private static boolean readBool(Field f, Object o, boolean def) {
            if (f == null || o == null) return def;
            try { return Boolean.TRUE.equals(f.get(o)); } catch (Throwable ignored) { return def; }
        }

        private static String readStr(Field f, Object o) {
            if (f == null || o == null) return null;
            try {
                Object v = f.get(o);
                return v != null ? v.toString() : null;
            } catch (Throwable ignored) {
                return null;
            }
        }
    }

    private void hookPlugin(ClassLoader plugin) {
        Class<?> holder;
        try {
            holder = Class.forName(HOLDER, false, plugin);
        } catch (ClassNotFoundException e) {
            return;
        }
        try {
            Method play = holder.getDeclaredMethod("playAnimation");
            Field container = field(holder, "iconContainer");
            Field lottie = field(holder, "lottieView");
            Field picInfo = field(holder, "picInfo");
            Field top = field(holder, "gradientTopColor");
            Field bottom = field(holder, "gradientBottomColor");
            final AtomicReference<Method> getPicCache = new AtomicReference<>();

            xposed.hook(play).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                postMain(() -> {
                    try {
                        if (self == null) return;
                        String pic = readPic(picInfo, self, getPicCache);
                        Object rawContainer = container.get(self);
                        Object rawLottie = lottie.get(self);
                        if (rawContainer instanceof ViewGroup vg) {
                            apply(xposed, vg, rawLottie instanceof View v ? v : null, pic, top, bottom, self);
                        }
                    } catch (Throwable t) {
                        Log.w(TAG, "Music island: bars not shown", t);
                    }
                });
                return result;
            });

            // A4 fix: IslandIconViewHolder.playAnimation() loads Lottie asynchronously and starts
            // playback inside playAnimation$lambda$4, immediately followed by registerLottieCallback().
            // Hooking registerLottieCallback() reliably suppresses software Lottie animation without
            // hardcoding any R8-generated lambda name.
            Method registerLottie = findMethodOptional(holder, "registerLottieCallback");
            if (registerLottie != null) {
                xposed.hook(registerLottie).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    postMain(() -> {
                        try {
                            if (self == null) return;
                            Object rawContainer = container.get(self);
                            if (rawContainer instanceof ViewGroup vg) {
                                Bars bars = findBars(vg);
                                if (bars != null) bars.onLottieAsyncReady();
                            }
                        } catch (Throwable ignored) { }
                    });
                    return result;
                });
            }

            for (Method m : holder.getDeclaredMethods()) {
                String name = m.getName();
                int params = m.getParameterCount();
                if ("bind".equals(name) && params == 2) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        postMain(() -> {
                            try {
                                if (self == null) return;
                                Object rawContainer = container.get(self);
                                if (!(rawContainer instanceof ViewGroup vg)) return;
                                String pic = readPic(picInfo, self, getPicCache);
                                Object rawLottie = lottie.get(self);
                                View wave = rawLottie instanceof View v ? v : null;
                                boolean lottieVisible = wave != null && wave.getVisibility() == View.VISIBLE;
                                if (shouldDetachForBind(pic, lottieVisible)) {
                                    detachExisting(vg);
                                } else {
                                    apply(xposed, vg, wave, pic, top, bottom, self);
                                }
                            } catch (Throwable ignored) { }
                        });
                        return result;
                    });
                } else if ("onDetach".equals(name) && params == 0) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        postMain(() -> {
                            try {
                                if (self == null) return;
                                Object rawContainer = container.get(self);
                                if (rawContainer instanceof ViewGroup vg) detachExisting(vg);
                            } catch (Throwable ignored) { }
                        });
                        return result;
                    });
                } else if ("onHidden".equals(name) && params == 0) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        postMain(() -> {
                            try {
                                if (self == null) return;
                                Object rawContainer = container.get(self);
                                if (rawContainer instanceof ViewGroup vg) {
                                    Bars bars = findBars(vg);
                                    if (bars != null) bars.onHostHidden();
                                }
                            } catch (Throwable ignored) { }
                        });
                        return result;
                    });
                } else if ("onShow".equals(name) && params == 0) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        Object self = chain.getThisObject();
                        postMain(() -> {
                            try {
                                if (self == null) return;
                                Object rawContainer = container.get(self);
                                if (rawContainer instanceof ViewGroup vg) {
                                    Bars bars = findBars(vg);
                                    if (bars != null) bars.onHostShown();
                                }
                            } catch (Throwable ignored) { }
                        });
                        return result;
                    });
                }
            }

            // A11 fix: immediately repaint paused/muted bars as soon as async album-art palette
            // updates either top or bottom gradient color, and deoptimize Companion setters.
            try {
                Class<?> companion = Class.forName(HOLDER_COMPANION, false, plugin);
                for (String setterName : new String[]{"setGradientTopColor", "setGradientBottomColor"}) {
                    try {
                        Method setter = companion.getDeclaredMethod(setterName, int.class);
                        xposed.hook(setter).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                            Object result = chain.proceed();
                            postMain(SpectrumEngine.INSTANCE::notifyPaletteChangedOnMain);
                            return result;
                        });
                        try { xposed.deoptimize(setter); } catch (Throwable ignored) { }
                    } catch (Throwable ignored) { }
                }
                for (Method cm : companion.getDeclaredMethods()) {
                    if (!Modifier.isAbstract(cm.getModifiers()) && !Modifier.isNative(cm.getModifiers())) {
                        String cmName = cm.getName();
                        if (!"setGradientTopColor".equals(cmName) && !"setGradientBottomColor".equals(cmName)) {
                            try { xposed.deoptimize(cm); } catch (Throwable ignored) { }
                        }
                    }
                }
            } catch (Throwable ignored) { }

            // Deoptimize callers of private final playAnimation(), registerLottieCallback(), and
            // gradient setters so Android 16/17 ART JIT/AOT cannot inline and bypass the hooks.
            deoptimizeByName(holder, "setSmallIcon", "setFixIcon", "setIcon", "bind", "updatePartial", "onShow");
            for (Method m : holder.getDeclaredMethods()) {
                String mn = m.getName();
                if (mn.startsWith("playAnimation$") || mn.contains("Gradient") || mn.contains("Color")) {
                    try { xposed.deoptimize(m); } catch (Throwable ignored) { }
                }
            }
            logInfo(xposed, "Music island: live spectrum v2 ready");
        } catch (Throwable t) {
            logWarn(xposed, "Music island: HyperOS layout differs, wave animation kept", t);
        }
    }

    private static void logInfo(XposedInterface xposed, String message) {
        Log.i(TAG, message);
        if (xposed != null) {
            try { xposed.log(Log.INFO, TAG, message); } catch (Throwable ignored) { }
        }
    }

    private static void logWarn(XposedInterface xposed, String message, Throwable t) {
        Log.w(TAG, message, t);
        if (xposed != null) {
            try { xposed.log(Log.WARN, TAG, message, t); } catch (Throwable ignored) { }
        }
    }

    private static void postMain(Runnable task) {
        Handler main = MainHandler.INSTANCE;
        if (Looper.myLooper() == main.getLooper()) task.run(); else main.post(task);
    }

    /** Always prefer the host SystemUI Application context (UID 10206), never PluginContextWrapper (UID 1000). */
    @SuppressLint("PrivateApi")
    static Context resolveHostContext(Context fallback) {
        try {
            Class<?> at = Class.forName("android.app.ActivityThread");
            Object app = at.getMethod("currentApplication").invoke(null);
            if (app instanceof Context c) return c;
        } catch (Throwable ignored) { }
        if (fallback != null) {
            Context app = fallback.getApplicationContext();
            return app != null ? app : fallback;
        }
        return null;
    }

    private static String readPic(Field picInfo, Object self, AtomicReference<Method> getPicCache) throws Exception {
        Object info = picInfo.get(self);
        if (info == null) return null;
        Method getPic = getPicCache.get();
        if (getPic == null || !getPic.getDeclaringClass().isInstance(info)) {
            getPic = info.getClass().getMethod("getPic");
            getPic.setAccessible(true);
            getPicCache.set(getPic);
        }
        Object rawPic = getPic.invoke(info);
        return rawPic instanceof String s ? s : null;
    }

    private void deoptimizeByName(Class<?> owner, String... names) {
        for (Method m : owner.getDeclaredMethods()) {
            for (String name : names) {
                if (name.equals(m.getName())) {
                    try { xposed.deoptimize(m); } catch (Throwable ignored) { }
                    break;
                }
            }
        }
    }

    // --- Pure, unit-testable decision & DSP logic -----------------------------------------------

    static boolean isMusicPic(String pic) {
        return "musicWave".equals(pic) || "musicPause".equals(pic);
    }

    static boolean shouldDetachForBind(String pic, boolean lottieVisible) {
        return !isMusicPic(pic) || !lottieVisible;
    }

    static boolean isRemotePlayback(int playbackLocation, String castDeviceType) {
        if (playbackLocation == PLAYBACK_LOCATION_REMOTE) return true;
        if (castDeviceType == null || castDeviceType.isEmpty()) {
            return playbackLocation == PLAYBACK_LOCATION_LOCAL_CAST;
        }
        String norm = castDeviceType.trim().toLowerCase(Locale.ROOT);
        if (norm.isEmpty()) {
            return playbackLocation == PLAYBACK_LOCATION_LOCAL_CAST;
        }
        if (playbackLocation == PLAYBACK_LOCATION_LOCAL && isLocalAudioDeviceType(norm)) {
            return false;
        }
        return !"local".equals(norm) && !"headset".equals(norm);
    }

    private static boolean isLocalAudioDeviceType(String norm) {
        return "local".equals(norm)
                || "headset".equals(norm)
                || "phone".equals(norm)
                || "tablet".equals(norm)
                || "speaker".equals(norm)
                || "builtin_speaker".equals(norm)
                || "car".equals(norm)
                || "auto".equals(norm)
                || "aux".equals(norm)
                || "line_out".equals(norm)
                || "unknown".equals(norm)
                || "none".equals(norm)
                || "default".equals(norm)
                || "bt".equals(norm)
                || "a2dp".equals(norm)
                || "ble".equals(norm)
                || "le_audio".equals(norm)
                || norm.startsWith("bt_")
                || norm.startsWith("bt-")
                || norm.startsWith("usb")
                || norm.contains("bluetooth")
                || norm.contains("headset")
                || norm.contains("headphone")
                || norm.contains("earphone")
                || norm.contains("wired")
                || norm.contains("a2dp")
                || norm.contains("le_audio")
                || norm.contains("hearing_aid");
    }

    static boolean isVisualizerSuccess(int... statuses) {
        if (statuses == null) return false;
        for (int status : statuses) {
            if (status != Visualizer.SUCCESS) return false;
        }
        return true;
    }

    static boolean hasSignal(float[] levels) {
        if (levels == null) return false;
        for (float v : levels) {
            if (v > SIGNAL_EPSILON) return true;
        }
        return false;
    }

    /** True when STREAM_MUSIC volume is 0 or explicitly muted. */
    static boolean isMusicMuted(int streamVolume, boolean streamMute) {
        return streamVolume <= 0 || streamMute;
    }

    /**
     * Unified mute check covering STREAM_MUSIC == 0, stream mute, master mute, and per-app /
     * SoundAssistant / port mute reported directly by AudioFlinger via AudioPlaybackConfiguration.
     */
    static boolean isEffectivelyMuted(int streamVolume, boolean streamMute, boolean masterMute,
            PlaybackInfo matchedPlayback) {
        return isEffectivelyMuted(streamVolume, streamMute, masterMute, matchedPlayback, -1);
    }

    /**
     * UID-aware mute check so another app's per-app/SoundAssistant mute never contaminates
     * a known active media app whose own AudioPlaybackConfiguration has not started yet.
     */
    static boolean isEffectivelyMuted(int streamVolume, boolean streamMute, boolean masterMute,
            PlaybackInfo matchedPlayback, int preferredAppUid) {
        if (streamVolume <= 0 || streamMute || masterMute) return true;
        if (matchedPlayback == null) return false;
        if (preferredAppUid > 0 && matchedPlayback.clientUid > 0
                && matchedPlayback.clientUid != preferredAppUid) {
            return false;
        }
        return matchedPlayback.isEffectivelyMuted();
    }

    private static boolean isMediaCandidate(PlaybackInfo info) {
        if (info == null) return false;
        if (info.playerState != PLAYER_STATE_STARTED) return false;
        if (info.playerType == PLAYER_TYPE_SOUNDPOOL) return false;
        return info.usage == AudioAttributes.USAGE_MEDIA
                || info.usage == AudioAttributes.USAGE_GAME
                || info.usage == AudioAttributes.USAGE_UNKNOWN;
    }

    /**
     * Selects the best active media playback configuration for Visualizer targeting and mute checks.
     * Preference order:
     * 1. Active playback matching the island media app's UID (preferring USAGE_MEDIA, sessionId > 0, unmuted).
     * 2. Any active USAGE_MEDIA playback with sessionId > 0.
     * 3. Any active USAGE_GAME / USAGE_UNKNOWN playback with sessionId > 0.
     */
    static PlaybackInfo selectTargetPlayback(List<PlaybackInfo> active, int preferredAppUid) {
        if (active == null || active.isEmpty()) return null;
        PlaybackInfo best = null;
        int bestScore = Integer.MIN_VALUE;
        for (int i = 0; i < active.size(); i++) {
            PlaybackInfo info = active.get(i);
            if (!isMediaCandidate(info)) continue;
            int score = 0;
            if (preferredAppUid > 0 && info.clientUid == preferredAppUid) {
                score += 10_000;
            }
            if (info.usage == AudioAttributes.USAGE_MEDIA) {
                score += 1_000;
            } else if (info.usage == AudioAttributes.USAGE_GAME) {
                score += 200;
            }
            if (info.sessionId > 0) {
                score += 500;
            }
            if (!info.isEffectivelyMuted()) {
                score += 100;
            }
            // Prefer later entries when otherwise tied (most recently started player).
            score += i;
            if (score >= bestScore) {
                bestScore = score;
                best = info;
            }
        }
        return best;
    }

    /**
     * Selects the target audioSessionId from an active playback match, returning 0 (global mix)
     * when no dedicated non-zero session is available.
     */
    static int selectTargetSessionId(List<PlaybackInfo> active, int preferredAppUid) {
        PlaybackInfo matched = selectTargetPlayback(active, preferredAppUid);
        return matched != null && matched.sessionId > 0 ? matched.sessionId : 0;
    }

    /**
     * Returns true only when probing fails (no callback or all-zero FFT past the probe window)
     * or when callbacks completely stop arriving mid-song (preempted / audioserver died).
     * Quiet passages while callbacks remain alive do NOT trigger fallback.
     */
    static boolean isCaptureSilent(long nowMs, long startMs, long lastCallbackMs, long lastSignalMs) {
        if (startMs <= 0L || nowMs <= startMs) return false;
        long sinceStart = nowMs - startMs;
        if (lastCallbackMs < startMs) {
            return sinceStart >= NO_CALLBACK_FALLBACK_MS;
        }
        if ((nowMs - lastCallbackMs) >= NO_CALLBACK_FALLBACK_MS) {
            return true;
        }
        if (lastSignalMs < startMs) {
            return sinceStart >= SILENT_FALLBACK_MS;
        }
        // Callbacks are alive and signal was already confirmed for this capture session:
        // quiet intros / buffering hold at rest instead of falling back to fake Lottie.
        return false;
    }

    /**
     * Pure v2 state transition for Bars rendering.
     * Key invariant: once LIVE_BARS is confirmed, mid-song silence while callbacks stay alive
     * transitions to LIVE_SILENT_HOLD (resting bars, Visualizer kept open) and NEVER falls back
     * to HyperOS's canned Lottie animation.
     */
    static RenderMode nextRenderMode(RenderMode current, boolean playing, boolean muted,
            boolean remotePlayback, boolean captureOk, boolean hasLiveSignal,
            boolean callbackAlive, boolean probeTimedOut) {
        if (!playing) {
            if (current == RenderMode.LIVE_BARS
                    || current == RenderMode.LIVE_SILENT_HOLD
                    || current == RenderMode.IDLE_PAUSED) {
                return RenderMode.IDLE_PAUSED;
            }
            if (current == RenderMode.MUTED_IDLE) {
                return RenderMode.MUTED_IDLE;
            }
            return RenderMode.FALLBACK_NATIVE;
        }
        if (remotePlayback) {
            return RenderMode.FALLBACK_NATIVE;
        }
        if (muted) {
            return RenderMode.MUTED_IDLE;
        }
        if (!captureOk) {
            return RenderMode.FALLBACK_NATIVE;
        }
        if (hasLiveSignal) {
            return RenderMode.LIVE_BARS;
        }
        if (current == RenderMode.LIVE_BARS || current == RenderMode.LIVE_SILENT_HOLD) {
            return callbackAlive ? RenderMode.LIVE_SILENT_HOLD : RenderMode.FALLBACK_NATIVE;
        }
        if (probeTimedOut) {
            return RenderMode.FALLBACK_NATIVE;
        }
        return RenderMode.PROBING;
    }

    /** Backward-compatible 6-argument overload for existing callers and tests. */
    static RenderMode nextRenderMode(RenderMode current, boolean playing, boolean muted,
            boolean captureOk, boolean hasLiveSignal, boolean silentTimedOut) {
        boolean isLive = current == RenderMode.LIVE_BARS || current == RenderMode.LIVE_SILENT_HOLD;
        boolean callbackAlive = isLive ? !silentTimedOut : true;
        boolean probeTimedOut = !isLive && silentTimedOut;
        return nextRenderMode(current, playing, muted, false, captureOk, hasLiveSignal,
                callbackAlive, probeTimedOut);
    }

    /** Backward-compatible 5-argument overload assuming unmuted STREAM_MUSIC. */
    static RenderMode nextRenderMode(RenderMode current, boolean playing, boolean captureOk,
            boolean hasLiveSignal, boolean silentTimedOut) {
        return nextRenderMode(current, playing, false, captureOk, hasLiveSignal, silentTimedOut);
    }

    /**
     * Maps an EngineState snapshot to Bars RenderMode.
     * Crucially, when Bars is already LIVE_BARS / LIVE_SILENT_HOLD and the engine enters PROBING
     * (e.g. screen-on, track switch, or Bluetooth session rebind), callbackAlive stays true so
     * bars ease smoothly in LIVE_SILENT_HOLD instead of flashing canned Lottie.
     */
    static RenderMode computeRenderMode(RenderMode current, boolean playing, EngineState eng,
            boolean muted, boolean remote) {
        // When engine is STOPPED solely because the screen turned off, host hid, or view is
        // attaching while still playing & unmuted, keep owned bars parked instead of waking Lottie.
        if (eng == EngineState.STOPPED && playing && !muted && !remote) {
            if (current == RenderMode.LIVE_BARS
                    || current == RenderMode.LIVE_SILENT_HOLD
                    || current == RenderMode.IDLE_PAUSED
                    || current == RenderMode.MUTED_IDLE) {
                return current;
            }
        }
        boolean captureOk = eng != EngineState.FALLBACK_NATIVE;
        boolean hasLive = eng == EngineState.LIVE_ACTIVE;
        boolean callbackAlive = eng == EngineState.LIVE_ACTIVE
                || eng == EngineState.LIVE_SILENT_HOLD
                || eng == EngineState.PROBING;
        boolean probeTimedOut = eng == EngineState.FALLBACK_NATIVE;
        return nextRenderMode(current, playing, muted, remote, captureOk, hasLive, callbackAlive, probeTimedOut);
    }

    static boolean shouldSuppressWave(RenderMode mode, boolean suppressWaveWhileProbing) {
        return mode == RenderMode.LIVE_BARS
                || mode == RenderMode.LIVE_SILENT_HOLD
                || mode == RenderMode.MUTED_IDLE
                || mode == RenderMode.IDLE_PAUSED
                || (mode == RenderMode.PROBING && suppressWaveWhileProbing);
    }

    static boolean shouldRebindActiveVisualizer(int boundSessionId, int desiredSession,
            String reason, boolean eventTrigger) {
        if (boundSessionId != desiredSession) {
            if (desiredSession > 0) return true;
            if (boundSessionId > 0 && ("media-track-changed".equals(reason)
                    || "route-settle".equals(reason)
                    || "playback-config-changed".equals(reason)
                    || "media-removed".equals(reason)
                    || "silent-hold-rebind".equals(reason))) {
                return true;
            }
        }
        return eventTrigger && ("route-settle".equals(reason)
                || "media-track-changed".equals(reason)
                || "server-died-retry".equals(reason)
                || "silent-hold-rebind".equals(reason));
    }

    static boolean shouldRebindStuckSilentHold(long nowMs, long silentHoldSinceMs, boolean alreadyRebound) {
        if (alreadyRebound || silentHoldSinceMs <= 0L) return false;
        long elapsed = nowMs - silentHoldSinceMs;
        return elapsed >= MID_SONG_SILENT_FALLBACK_MS;
    }

    static boolean shouldReprobeFromFallback(long nowMs, long fallbackAtMs, boolean stateChanged) {
        if (fallbackAtMs <= 0L) return true;
        long elapsed = nowMs - fallbackAtMs;
        if (elapsed < 0L) return true;
        return elapsed >= (stateChanged ? MIN_REPROBE_MS : SILENT_REPROBE_MS);
    }

    static boolean shouldScheduleFallbackReprobe(int reprobeCount) {
        return reprobeCount >= 0 && reprobeCount < MAX_FALLBACK_REPROBES;
    }

    /**
     * Bounded reprobe gate while in FALLBACK_NATIVE: strong user/route/track triggers use
     * MIN_REPROBE_MS; playback-config changes require RETRY_COOLDOWN_MS within MAX_FALLBACK_REPROBES;
     * steady/unrelated events require SILENT_REPROBE_MS within MAX_FALLBACK_REPROBES.
     */
    static boolean canReprobeFromFallback(long nowMs, long fallbackAtMs,
            boolean strongStateChange, boolean targetSessionChanged, int reprobeCount) {
        if (strongStateChange) {
            return shouldReprobeFromFallback(nowMs, fallbackAtMs, true);
        }
        if (!shouldScheduleFallbackReprobe(reprobeCount)) {
            return false;
        }
        if (targetSessionChanged) {
            if (fallbackAtMs <= 0L) return true;
            long elapsed = nowMs - fallbackAtMs;
            return elapsed < 0L || elapsed >= RETRY_COOLDOWN_MS;
        }
        return shouldReprobeFromFallback(nowMs, fallbackAtMs, false);
    }

    static boolean isStrongReprobeReason(String reason) {
        return "media-track-changed".equals(reason)
                || "route-settle".equals(reason)
                || "screen-on".equals(reason)
                || "volume-changed".equals(reason)
                || "bind".equals(reason)
                || "host-shown".equals(reason)
                || "visible".equals(reason)
                || "media-removed".equals(reason)
                || "server-died-retry".equals(reason);
    }

    static boolean isSameTargetPlayback(PlaybackInfo a, PlaybackInfo b) {
        if (a == b) return true;
        if (a == null || b == null) return false;
        return a.sessionId == b.sessionId
                && a.clientUid == b.clientUid
                && a.isEffectivelyMuted() == b.isEffectivelyMuted();
    }

    static long serverDiedBackoffMs(int attempt) {
        if (attempt <= 0) return SERVER_DIED_BACKOFF_MS[0];
        int idx = Math.min(attempt, SERVER_DIED_BACKOFF_MS.length - 1);
        return SERVER_DIED_BACKOFF_MS[idx];
    }

    /** Caps capture rate at 20 Hz without ever exceeding a HAL maxRate below 10 Hz. */
    static int computeCaptureRate(int maxRate) {
        return maxRate <= 0 ? 10_000 : Math.min(20_000, maxRate);
    }

    /** Ensures bar gradient colors are opaque and visible on the black Dynamic Island pill. */
    static int sanitizeBarColor(int color) {
        if (color == 0) return 0xFFFFFFFF;
        int rgb = color & 0x00FFFFFF;
        if (rgb == 0) return 0xFFFFFFFF;
        int r = (rgb >>> 16) & 0xFF;
        int g = (rgb >>> 8) & 0xFF;
        int b = rgb & 0xFF;
        if ((r * 299 + g * 587 + b * 114) / 1000 < 28) {
            return 0xFFFFFFFF;
        }
        int alpha = (color >>> 24) & 0xFF;
        return alpha == 0 ? (0xFF000000 | rgb) : color;
    }

    /** Returns the RMS silence gate in mB: lower for post-volume session 0 at low volume steps. */
    static int rmsSilenceGateMb(int boundSessionId, int streamVolume, int maxVolume) {
        if (boundSessionId > 0) return RMS_SILENCE_GATE_MB;
        if (streamVolume > 0 && maxVolume > 0 && streamVolume * 4 <= maxVolume) {
            return SESSION_ZERO_RMS_SILENCE_GATE_MB - 400; // -72 dBFS at <=25% volume on session 0
        }
        return SESSION_ZERO_RMS_SILENCE_GATE_MB;
    }

    /**
     * Safely initializes a VisualizerHandle, explicitly disabling it first when native_setup
     * returns ALREADY_EXISTS in STATE_ENABLED (mState == 2) to prevent IllegalStateException on
     * setCaptureSize().
     */
    static boolean configureVisualizer(VisualizerHandle v, Visualizer.OnDataCaptureListener listener,
            Runnable onServerDied) {
        if (v == null || listener == null) return false;
        if (v.getEnabled()) {
            int disableStatus = v.setEnabled(false);
            if (!isVisualizerSuccess(disableStatus)) return false;
        }
        int sizeStatus = Visualizer.SUCCESS;
        int[] range = v.getCaptureSizeRange();
        if (range != null && range.length >= 2 && range[1] > 0) {
            sizeStatus = v.setCaptureSize(Math.max(range[0], Math.min(1024, range[1])));
        }
        int scalingStatus = v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED);
        try {
            v.setMeasurementMode(Visualizer.MEASUREMENT_MODE_PEAK_RMS);
        } catch (Throwable ignored) {
            // Optional on some HAL implementations; FFT works without PEAK_RMS.
        }
        if (onServerDied != null) {
            try { v.setServerDiedListener(onServerDied); } catch (Throwable ignored) { }
        }
        int captureRate = computeCaptureRate(v.getMaxCaptureRate());
        int listenerStatus = v.setDataCaptureListener(listener, captureRate, false, true);
        int enableStatus = v.setEnabled(true);
        return isVisualizerSuccess(sizeStatus, scalingStatus, listenerStatus, enableStatus)
                && v.getEnabled();
    }

    /**
     * Opens a Visualizer for preferredSessionId first, falling back once to session 0 (global mix)
     * if opening or configuring the dedicated session fails. Returns the bound sessionId or -1 on
     * total failure, always releasing any partially-initialized handle.
     */
    static final class OpenResult {
        final VisualizerHandle handle;
        final int boundSessionId;
        final boolean fellBackToGlobal;

        OpenResult(VisualizerHandle handle, int boundSessionId, boolean fellBackToGlobal) {
            this.handle = handle;
            this.boundSessionId = boundSessionId;
            this.fellBackToGlobal = fellBackToGlobal;
        }
    }

    static OpenResult openVisualizerWithFallback(VisualizerFactory factory, int preferredSessionId,
            int failedSessionId, Visualizer.OnDataCaptureListener listener, Runnable onServerDied) {
        if (factory == null || listener == null) return null;
        int firstSession = (preferredSessionId > 0 && preferredSessionId != failedSessionId)
                ? preferredSessionId : 0;
        VisualizerHandle first = tryOpenSingle(factory, firstSession, listener, onServerDied);
        if (first != null) {
            return new OpenResult(first, firstSession, firstSession == 0 && preferredSessionId > 0);
        }
        if (firstSession > 0) {
            VisualizerHandle global = tryOpenSingle(factory, 0, listener, onServerDied);
            if (global != null) {
                return new OpenResult(global, 0, true);
            }
        }
        return null;
    }

    private static VisualizerHandle tryOpenSingle(VisualizerFactory factory, int sessionId,
            Visualizer.OnDataCaptureListener listener, Runnable onServerDied) {
        VisualizerHandle v = null;
        try {
            v = factory.create(sessionId);
            if (configureVisualizer(v, listener, onServerDied)) {
                return v;
            }
        } catch (Throwable t) {
            Log.w(TAG, "Music island: Visualizer(" + sessionId + ") open failed", t);
        }
        if (v != null) {
            try { v.setEnabled(false); } catch (Throwable ignored) { }
            try { v.release(); } catch (Throwable ignored) { }
        }
        return null;
    }

    /**
     * Frame-rate independent exponential smoothing so 60 Hz, 90 Hz, and 120 Hz LTPO displays
     * animate at identical physical speed.
     */
    static float stepSmoothedLevel(float current, float target, long dtMs) {
        long clampedDt = Math.max(1L, Math.min(120L, dtMs));
        double tau = target > current ? 35.0 : 140.0;
        float alpha = (float) (1.0 - Math.exp(-clampedDt / tau));
        return current + (target - current) * alpha;
    }

    /**
     * Bass, low-mid, high-mid, and treble (0..1) using band RMS blended with peak, pink-noise
     * tilt compensation, PEAK_RMS noise-floor gating, and slow adaptive peak tracking.
     */
    static void analyseFftRms(byte[] fft, int samplingRate, int rmsMb, boolean hasRmsMb,
            float[] adaptivePeakDb, float[] out) {
        analyseFftRms(fft, samplingRate, rmsMb, hasRmsMb,
                RMS_SILENCE_GATE_MB, RMS_SOFT_KNEE_END_MB, adaptivePeakDb, out);
    }

    static void analyseFftRms(byte[] fft, int samplingRate, int rmsMb, boolean hasRmsMb,
            int silenceGateMb, int softKneeEndMb, float[] adaptivePeakDb, float[] out) {
        if (fft == null || out == null || out.length < Bars.COUNT || samplingRate <= 0) return;
        int bins = fft.length / 2;
        if (bins < 8) return;
        float nyquist = samplingRate / 2000f; // Hz (samplingRate is in milliHertz)
        if (nyquist <= 0f) return;

        float rmsGate = 1f;
        if (hasRmsMb) {
            if (rmsMb <= silenceGateMb) {
                for (int i = 0; i < Bars.COUNT; i++) out[i] = 0f;
                return;
            }
            if (rmsMb < softKneeEndMb && softKneeEndMb > silenceGateMb) {
                rmsGate = (rmsMb - silenceGateMb)
                        / (float) (softKneeEndMb - silenceGateMb);
            }
        }

        for (int band = 0; band < Bars.COUNT; band++) {
            int rawFrom = (int) (BAND_EDGES[band] / nyquist * bins);
            if (rawFrom >= bins) {
                out[band] = 0f;
                continue;
            }
            int from = Math.max(1, rawFrom);
            int rawTo = (int) (BAND_EDGES[band + 1] / nyquist * bins);
            int to = Math.min(bins, Math.max(from + 1, rawTo));
            int count = to - from;
            double sumSq = 0.0;
            float maxMag = 0f;
            for (int k = from; k < to; k++) {
                float re = fft[2 * k];
                float im = fft[2 * k + 1];
                double magSq = (double) re * re + (double) im * im;
                sumSq += magSq;
                float mag = (float) Math.sqrt(magSq);
                if (mag > maxMag) maxMag = mag;
            }
            float rms = (float) Math.sqrt(sumSq / count);
            float blended = rms * 0.92f + maxMag * 0.08f;
            float weighted = blended * BAND_WEIGHTS[band];
            float db = (float) (20.0 * Math.log10(Math.max(1.0, weighted)));
            float aboveFloor = Math.max(0f, db - NOISE_FLOOR_DB);

            float range = 34.0f;
            if (adaptivePeakDb != null && adaptivePeakDb.length >= Bars.COUNT) {
                float prev = adaptivePeakDb[band];
                if (prev < MIN_ADAPTIVE_RANGE_DB) prev = MIN_ADAPTIVE_RANGE_DB;
                float updated = aboveFloor > prev
                        ? prev + (aboveFloor - prev) * 0.35f
                        : Math.max(MIN_ADAPTIVE_RANGE_DB, prev * 0.985f);
                updated = Math.min(MAX_ADAPTIVE_RANGE_DB, updated);
                adaptivePeakDb[band] = updated;
                range = updated;
            }
            float norm = Math.max(0f, Math.min(1f, (aboveFloor / range) * rmsGate));
            out[band] = norm;
        }
    }

    /** Stateless wrapper kept for backward compatibility with existing unit tests. */
    static void analyseFft(byte[] fft, int samplingRate, float[] out) {
        analyseFftRms(fft, samplingRate, 0, false, null, out);
    }

    // --- View lookup & Lottie helpers -----------------------------------------------------------

    private static Bars findBars(ViewGroup container) {
        if (container == null) return null;
        for (int i = 0; i < container.getChildCount(); i++) {
            if (container.getChildAt(i) instanceof Bars bars) return bars;
        }
        return null;
    }

    private static void detachExisting(ViewGroup container) {
        Bars existing = findBars(container);
        if (existing != null) existing.detach();
    }

    private static void apply(XposedInterface xposed, ViewGroup container, View wave, String pic,
            Field top, Field bottom, Object holder) {
        if (container == null) return;
        Bars existing = findBars(container);
        boolean music = isMusicPic(pic);
        if (!music || wave == null || wave.getParent() != container) {
            if (existing != null) existing.detach();
            return;
        }
        if (existing == null) {
            existing = new Bars(container.getContext(), xposed, top, bottom);
            // Bind wave, playing state, and palette BEFORE addView triggers onAttachedToWindow().
            existing.bind(wave, "musicWave".equals(pic), holder);
            container.addView(existing, copyWaveLayoutParams(container, wave));
        } else {
            syncBarsLayoutParams(container, existing, wave);
            existing.bind(wave, "musicWave".equals(pic), holder);
        }
    }

    private static ViewGroup.LayoutParams copyWaveLayoutParams(ViewGroup container, View wave) {
        ViewGroup.LayoutParams waveParams = wave.getLayoutParams();
        if (container instanceof FrameLayout) {
            if (waveParams instanceof FrameLayout.LayoutParams fp) return new FrameLayout.LayoutParams(fp);
            if (waveParams instanceof ViewGroup.MarginLayoutParams mp) return new FrameLayout.LayoutParams(mp);
            if (waveParams != null) return new FrameLayout.LayoutParams(waveParams);
            return new FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
        }
        if (waveParams instanceof ViewGroup.MarginLayoutParams mp) return new ViewGroup.MarginLayoutParams(mp);
        if (waveParams != null) return new ViewGroup.LayoutParams(waveParams);
        return new ViewGroup.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
    }

    private static void syncBarsLayoutParams(ViewGroup container, Bars bars, View wave) {
        ViewGroup.LayoutParams waveParams = wave.getLayoutParams();
        ViewGroup.LayoutParams curParams = bars.getLayoutParams();
        if (waveParams == null || curParams == null) return;
        if (curParams.width != waveParams.width || curParams.height != waveParams.height) {
            bars.setLayoutParams(copyWaveLayoutParams(container, wave));
        }
    }

    private static void pauseWaveAnimation(View wave) {
        if (wave == null) return;
        LottieMethods methods = LOTTIE_METHODS.get(wave.getClass());
        if (methods.pauseAnimation == null) return;
        try {
            // Always invoke pauseAnimation() even when isAnimating() == false so Lottie's pending
            // onVisibleAction=PLAY (queued while invisible) is cleared and cannot auto-start later.
            methods.pauseAnimation.invoke(wave);
        } catch (Throwable ignored) { }
    }

    private static void resumeWaveAnimation(View wave) {
        if (wave == null || !wave.isAttachedToWindow() || wave.getVisibility() != View.VISIBLE) return;
        LottieMethods methods = LOTTIE_METHODS.get(wave.getClass());
        try {
            if (methods.isAnimating != null && Boolean.TRUE.equals(methods.isAnimating.invoke(wave))) {
                return;
            }
            if (methods.resumeAnimation != null) {
                methods.resumeAnimation.invoke(wave);
            } else if (methods.playAnimation != null) {
                methods.playAnimation.invoke(wave);
            }
        } catch (Throwable ignored) { }
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    private static Field findFieldOptional(Class<?> owner, String name) {
        for (Class<?> c = owner; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    private static Method findMethodOptional(Class<?> owner, String name) {
        try {
            Method m = owner.getDeclaredMethod(name);
            m.setAccessible(true);
            return m;
        } catch (Throwable ignored) {
            return null;
        }
    }

    // --- Background SpectrumEngine (all Visualizer IPC & DSP off main thread) -------------------

    static final class SpectrumEngine {
        static final SpectrumEngine INSTANCE = new SpectrumEngine();

        private final List<Bars> mainClients = new ArrayList<>();
        private final AtomicIntegerArray levelBits = new AtomicIntegerArray(Bars.COUNT);
        private final float[] adaptivePeakDb = new float[Bars.COUNT];
        private final float[] scratchLevels = new float[Bars.COUNT];
        private final Visualizer.MeasurementPeakRms peakRmsScratch = new Visualizer.MeasurementPeakRms();
        private final Object mediaPendingLock = new Object();

        private volatile XposedInterface xposed;
        private volatile EngineState publishedState = EngineState.STOPPED;
        private volatile boolean publishedMuted;
        private volatile boolean publishedRemote;
        private volatile int publishedSessionId = -1;
        private volatile MediaSnapshot pendingMedia = MediaSnapshot.EMPTY;

        private volatile HandlerThread workerThread;
        private volatile Handler workerHandler;

        // State owned exclusively by workerThread (or test thread in directTestMode):
        private Context hostContext;
        private AudioManager audioManager;
        private PowerManager powerManager;
        private boolean listenersRegistered;
        private AudioManager.AudioPlaybackCallback playbackCallback;
        private AudioDeviceCallback deviceCallback;
        private BroadcastReceiver systemReceiver;

        private MediaSnapshot media = MediaSnapshot.EMPTY;
        private List<PlaybackInfo> activePlaybacks = new ArrayList<>();
        private boolean anyClientAttached;
        private boolean anyClientActive; // attached && visible && playing && screenOn
        private boolean screenOn = true;

        private VisualizerHandle visualizer;
        private int boundSessionId = -1;
        private int failedSessionId = -1;
        private boolean triedGlobalFallback;
        private boolean retriedLiveSession;
        private long generation;
        private long captureStartedAt;
        private long lastCallbackAt;
        private long lastSignalAt;
        private long silentHoldSinceAt;
        private boolean silentHoldRebound;
        private long lastFailureAt = -1L;
        private int fallbackReprobes;
        private int serverDiedAttempts;
        private boolean inServerDiedRecovery;
        private int lastStreamVolume = -1;
        private int lastMaxStreamVolume = 15;

        private final VisualizerFactory factory;
        private final LongSupplier clockMs;
        private final boolean directTestMode;
        long testLastWatchdogDelayMs = -1L;
        long testLastFallbackReprobeDelayMs = -1L;
        long testLastServerDiedDelayMs = -1L;
        long testLastSettleDelayMs = -1L;
        boolean testMutedOverride;

        private final Runnable wakeClientsTask = this::wakeClientsForFrame;
        private final Runnable probeTimeoutTask = () -> safeWorkerRun("watchdog", this::onProbeOrWatchdogTick);
        private final Runnable settleReevalTask = () -> safeWorkerRun("route-settle", () -> {
            refreshAudioSnapshotLocked();
            evaluate("route-settle", true);
        });
        private final Runnable fallbackReprobeTask = () -> safeWorkerRun("fallback-reprobe", this::onFallbackReprobeTick);
        private final Runnable serverDiedRetryTask = () -> safeWorkerRun("server-died-retry", () -> {
            refreshAudioSnapshotLocked();
            evaluate("server-died-retry", true);
        });

        private SpectrumEngine() {
            this.factory = AndroidVisualizerHandle::new;
            this.clockMs = SystemClock::elapsedRealtime;
            this.directTestMode = false;
        }

        /** Package-private deterministic constructor for JVM unit tests (no HandlerThread / Binder). */
        SpectrumEngine(VisualizerFactory factory, LongSupplier clockMs) {
            this.factory = factory;
            this.clockMs = clockMs;
            this.directTestMode = true;
        }

        void setXposed(XposedInterface xposed) {
            this.xposed = xposed;
        }

        float level(int band) {
            return Float.intBitsToFloat(levelBits.get(band));
        }

        EngineState state() {
            return publishedState;
        }

        boolean isMutedSnapshot() {
            return publishedMuted;
        }

        boolean isRemoteSnapshot() {
            return publishedRemote;
        }

        int boundSessionIdForTest() {
            return boundSessionId;
        }

        int failedSessionIdForTest() {
            return failedSessionId;
        }

        int fallbackReprobesForTest() {
            return fallbackReprobes;
        }

        int serverDiedAttemptsForTest() {
            return serverDiedAttempts;
        }

        long generationForTest() {
            return generation;
        }

        void setClientStateForTest(boolean attached, boolean active, boolean screen) {
            this.anyClientAttached = attached;
            this.anyClientActive = active;
            this.screenOn = screen;
        }

        void setActivePlaybacksForTest(List<PlaybackInfo> list) {
            this.activePlaybacks = list == null ? new ArrayList<>() : new ArrayList<>(list);
        }

        void setMediaForTest(MediaSnapshot snapshot) {
            this.media = snapshot == null ? MediaSnapshot.EMPTY : snapshot;
            this.publishedRemote = this.media.remotePlayback;
        }

        void evaluateForTest(String reason, boolean eventTrigger) {
            evaluate(reason, eventTrigger);
        }

        void onPlaybackConfigChangedForTest(List<PlaybackInfo> configs) {
            PlaybackInfo prev = selectTargetPlayback(activePlaybacks, media.appUid);
            activePlaybacks = configs == null ? new ArrayList<>() : new ArrayList<>(configs);
            PlaybackInfo next = selectTargetPlayback(activePlaybacks, media.appUid);
            boolean targetChanged = !isSameTargetPlayback(prev, next);
            evaluate("playback-config-changed", targetChanged);
        }

        void onFftFrameForTest(byte[] fft, int samplingRate) {
            onFftFrameLocked(generation, fft, samplingRate);
        }

        void onWatchdogTickForTest() {
            onProbeOrWatchdogTick();
        }

        void onFallbackReprobeTickForTest() {
            onFallbackReprobeTick();
        }

        void onServerDiedForTest() {
            onServerDiedLocked(generation);
        }

        void onServerDiedRetryTickForTest() {
            evaluate("server-died-retry", true);
        }

        private void safeWorkerRun(String tag, Runnable task) {
            try {
                task.run();
            } catch (Throwable t) {
                logWarn(xposed, "Music island: worker error in " + tag, t);
            }
        }

        private void postWorker(Handler h, String tag, Runnable task) {
            if (h == null) return;
            h.post(() -> safeWorkerRun(tag, task));
        }

        private synchronized Handler ensureWorker() {
            Handler h = workerHandler;
            if (h == null) {
                HandlerThread t = new HandlerThread("xnotify-spectrum", Process.THREAD_PRIORITY_BACKGROUND);
                t.setUncaughtExceptionHandler((thread, throwable) ->
                        logWarn(xposed, "Music island: uncaught spectrum worker error", throwable));
                t.start();
                h = new Handler(t.getLooper());
                workerThread = t;
                workerHandler = h;
            }
            return h;
        }

        /** Main thread only. */
        void registerClient(Bars bars, Context fallbackCtx) {
            if (!mainClients.contains(bars)) {
                mainClients.add(bars);
            }
            Context resolved = resolveHostContext(fallbackCtx);
            pushClientSummaryToWorker(resolved, "client-register", false);
        }

        /** Main thread only. */
        void unregisterClient(Bars bars) {
            mainClients.remove(bars);
            pushClientSummaryToWorker(null, "client-unregister", false);
        }

        /** Main thread only. */
        void onClientStateChanged(Bars bars, String reason, boolean forceReprobe) {
            Context resolved = bars != null ? resolveHostContext(bars.getContext()) : null;
            pushClientSummaryToWorker(resolved, reason, forceReprobe);
        }

        /** Main thread only. */
        void notifyPaletteChangedOnMain() {
            for (int i = 0; i < mainClients.size(); i++) {
                mainClients.get(i).onPaletteUpdated();
            }
        }

        private static boolean shouldIgnorePausedMediaUpdate(MediaSnapshot current, MediaSnapshot incoming) {
            if (current == null || incoming == null) return false;
            return !incoming.playing && current.playing
                    && incoming.notificationKey != null
                    && !Objects.equals(incoming.notificationKey, current.notificationKey);
        }

        void onMediaUpdated(MediaSnapshot snapshot) {
            if (snapshot == null) return;
            synchronized (mediaPendingLock) {
                if (shouldIgnorePausedMediaUpdate(pendingMedia, snapshot)) return;
                pendingMedia = snapshot;
                publishedRemote = snapshot.remotePlayback;
            }
            Handler h = workerHandler;
            // Only wake the background worker if a Dynamic Island Bars client has attached.
            if (h == null) return;
            postWorker(h, "media-updated", () -> {
                if (shouldIgnorePausedMediaUpdate(media, snapshot)) return;
                boolean trackChanged = !Objects.equals(media.trackFingerprint, snapshot.trackFingerprint)
                        || media.appUid != snapshot.appUid
                        || media.remotePlayback != snapshot.remotePlayback;
                media = snapshot;
                publishedRemote = snapshot.remotePlayback;
                if (anyClientAttached) {
                    refreshAudioSnapshotLocked();
                    evaluate(trackChanged ? "media-track-changed" : "media-updated", trackChanged);
                }
            });
        }

        void onMediaRemoved(String key) {
            synchronized (mediaPendingLock) {
                if (key == null || key.equals(pendingMedia.notificationKey)) {
                    pendingMedia = MediaSnapshot.EMPTY;
                    publishedRemote = false;
                }
            }
            Handler h = workerHandler;
            if (h == null) return;
            postWorker(h, "media-removed", () -> {
                if (key == null || key.equals(media.notificationKey)) {
                    boolean wasRemote = media.remotePlayback;
                    media = MediaSnapshot.EMPTY;
                    publishedRemote = false;
                    if (anyClientAttached) {
                        refreshAudioSnapshotLocked();
                        evaluate("media-removed", wasRemote || publishedState == EngineState.FALLBACK_NATIVE);
                    }
                }
            });
        }

        private void pushClientSummaryToWorker(Context ctxCandidate, String reason, boolean forceReprobe) {
            final boolean attached = !mainClients.isEmpty();
            boolean active = false;
            for (int i = 0; i < mainClients.size(); i++) {
                if (mainClients.get(i).wantsLiveCapture()) {
                    active = true;
                    break;
                }
            }
            final boolean activeNow = active;
            Handler h = workerHandler;
            if (!attached && h == null) return;
            postWorker(ensureWorker(), reason, () -> {
                if (ctxCandidate != null && hostContext == null) {
                    hostContext = ctxCandidate;
                    initSystemServicesLocked();
                }
                boolean wasAttached = anyClientAttached;
                boolean wasActive = anyClientActive;
                anyClientAttached = attached;
                anyClientActive = activeNow;
                if (!attached) {
                    teardownAllLocked();
                    return;
                }
                if (!wasAttached) {
                    synchronized (mediaPendingLock) {
                        media = pendingMedia;
                        publishedRemote = media.remotePlayback;
                    }
                }
                boolean resumed = !wasActive && activeNow;
                if (resumed) {
                    failedSessionId = -1;
                    triedGlobalFallback = false;
                    retriedLiveSession = false;
                    fallbackReprobes = 0;
                    inServerDiedRecovery = false;
                }
                ensureListenersRegisteredLocked();
                refreshAudioSnapshotLocked();
                evaluate(reason, forceReprobe || resumed);
            });
        }

        private void initSystemServicesLocked() {
            if (hostContext == null) return;
            try {
                if (audioManager == null) audioManager = hostContext.getSystemService(AudioManager.class);
                if (powerManager == null) powerManager = hostContext.getSystemService(PowerManager.class);
                screenOn = powerManager == null || powerManager.isInteractive();
                if (audioManager != null) {
                    int maxVol = audioManager.getStreamMaxVolume(AudioManager.STREAM_MUSIC);
                    if (maxVol > 0) lastMaxStreamVolume = maxVol;
                }
            } catch (Throwable ignored) { }
        }

        private void ensureListenersRegisteredLocked() {
            if (listenersRegistered || hostContext == null) return;
            initSystemServicesLocked();
            if (audioManager != null) {
                if (playbackCallback == null) {
                    try {
                        playbackCallback = new AudioManager.AudioPlaybackCallback() {
                            @Override
                            public void onPlaybackConfigChanged(List<AudioPlaybackConfiguration> configs) {
                                safeWorkerRun("playback-config-changed", () -> {
                                    PlaybackInfo prev = selectTargetPlayback(activePlaybacks, media.appUid);
                                    activePlaybacks = AudioCompat.toPlaybackInfos(configs);
                                    PlaybackInfo next = selectTargetPlayback(activePlaybacks, media.appUid);
                                    boolean targetChanged = !isSameTargetPlayback(prev, next);
                                    evaluate("playback-config-changed", targetChanged);
                                });
                            }
                        };
                        audioManager.registerAudioPlaybackCallback(playbackCallback, workerHandler);
                    } catch (Throwable ignored) {
                        playbackCallback = null;
                    }
                }
                if (deviceCallback == null) {
                    try {
                        deviceCallback = new AudioDeviceCallback() {
                            @Override
                            public void onAudioDevicesAdded(AudioDeviceInfo[] added) {
                                safeWorkerRun("audio-devices-added", SpectrumEngine.this::scheduleRouteSettleLocked);
                            }

                            @Override
                            public void onAudioDevicesRemoved(AudioDeviceInfo[] removed) {
                                safeWorkerRun("audio-devices-removed", SpectrumEngine.this::scheduleRouteSettleLocked);
                            }
                        };
                        audioManager.registerAudioDeviceCallback(deviceCallback, workerHandler);
                    } catch (Throwable ignored) {
                        deviceCallback = null;
                    }
                }
            }
            if (systemReceiver == null) {
                try {
                    IntentFilter filter = new IntentFilter();
                    filter.addAction(Intent.ACTION_SCREEN_OFF);
                    filter.addAction(Intent.ACTION_SCREEN_ON);
                    filter.addAction(ACTION_VOLUME_CHANGED);
                    filter.addAction(ACTION_STREAM_MUTE_CHANGED);
                    filter.addAction(ACTION_MASTER_MUTE_CHANGED);
                    filter.addAction(AudioManager.ACTION_AUDIO_BECOMING_NOISY);
                    systemReceiver = new BroadcastReceiver() {
                        @Override
                        public void onReceive(Context context, Intent intent) {
                            if (intent == null) return;
                            String action = intent.getAction();
                            Handler h = workerHandler;
                            if (h == null) return;
                            if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                                postWorker(h, "screen-off", () -> {
                                    screenOn = false;
                                    evaluate("screen-off", false);
                                });
                            } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                                postWorker(h, "screen-on", () -> {
                                    screenOn = true;
                                    refreshAudioSnapshotLocked();
                                    evaluate("screen-on", true);
                                });
                            } else if (ACTION_VOLUME_CHANGED.equals(action)
                                    || ACTION_STREAM_MUTE_CHANGED.equals(action)) {
                                int stream = intent.getIntExtra(EXTRA_VOLUME_STREAM_TYPE, AudioManager.STREAM_MUSIC);
                                if (stream != AudioManager.STREAM_MUSIC) return;
                                postWorker(h, "volume-changed", () -> {
                                    refreshAudioSnapshotLocked();
                                    evaluate("volume-changed", true);
                                });
                            } else if (ACTION_MASTER_MUTE_CHANGED.equals(action)) {
                                postWorker(h, "master-mute-changed", () -> {
                                    refreshAudioSnapshotLocked();
                                    evaluate("volume-changed", true);
                                });
                            } else if (AudioManager.ACTION_AUDIO_BECOMING_NOISY.equals(action)) {
                                postWorker(h, "becoming-noisy", SpectrumEngine.this::scheduleRouteSettleLocked);
                            }
                        }
                    };
                    hostContext.registerReceiver(systemReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                    listenersRegistered = true;
                } catch (Throwable t) {
                    systemReceiver = null;
                    logWarn(xposed, "Music island: host receiver registration failed", t);
                }
            } else {
                listenersRegistered = true;
            }
        }

        private void scheduleRouteSettleLocked() {
            failedSessionId = -1;
            fallbackReprobes = 0;
            testLastSettleDelayMs = ROUTE_SETTLE_MS;
            if (workerHandler == null) return;
            workerHandler.removeCallbacks(settleReevalTask);
            workerHandler.postDelayed(settleReevalTask, ROUTE_SETTLE_MS);
        }

        private void schedulePendingReevalLocked(long delayMs) {
            testLastSettleDelayMs = delayMs;
            if (workerHandler == null) return;
            workerHandler.removeCallbacks(settleReevalTask);
            workerHandler.postDelayed(settleReevalTask, delayMs);
        }

        private void scheduleFallbackReprobeIfAllowedLocked() {
            if (!shouldScheduleFallbackReprobe(fallbackReprobes)) return;
            testLastFallbackReprobeDelayMs = SILENT_REPROBE_MS;
            if (workerHandler == null) return;
            workerHandler.removeCallbacks(fallbackReprobeTask);
            workerHandler.postDelayed(fallbackReprobeTask, SILENT_REPROBE_MS);
        }

        private void cancelScheduledFallbackReprobeLocked() {
            testLastFallbackReprobeDelayMs = -1L;
            if (workerHandler != null) {
                workerHandler.removeCallbacks(fallbackReprobeTask);
            }
        }

        private void scheduleServerDiedRetryLocked(long delayMs) {
            testLastServerDiedDelayMs = delayMs;
            if (workerHandler == null) return;
            workerHandler.removeCallbacks(serverDiedRetryTask);
            workerHandler.postDelayed(serverDiedRetryTask, delayMs);
        }

        private void cancelScheduledRetriesLocked() {
            testLastFallbackReprobeDelayMs = -1L;
            testLastServerDiedDelayMs = -1L;
            testLastSettleDelayMs = -1L;
            if (workerHandler != null) {
                workerHandler.removeCallbacks(fallbackReprobeTask);
                workerHandler.removeCallbacks(serverDiedRetryTask);
                workerHandler.removeCallbacks(settleReevalTask);
            }
        }

        private void unregisterListenersLocked() {
            if (!listenersRegistered && playbackCallback == null && deviceCallback == null && systemReceiver == null) {
                return;
            }
            if (audioManager != null) {
                if (playbackCallback != null) {
                    try { audioManager.unregisterAudioPlaybackCallback(playbackCallback); } catch (Throwable ignored) { }
                    playbackCallback = null;
                }
                if (deviceCallback != null) {
                    try { audioManager.unregisterAudioDeviceCallback(deviceCallback); } catch (Throwable ignored) { }
                    deviceCallback = null;
                }
            }
            if (systemReceiver != null && hostContext != null) {
                try { hostContext.unregisterReceiver(systemReceiver); } catch (Throwable ignored) { }
                systemReceiver = null;
            }
            listenersRegistered = false;
        }

        private void refreshAudioSnapshotLocked() {
            if (powerManager != null) {
                try { screenOn = powerManager.isInteractive(); } catch (Throwable ignored) { }
            }
            if (audioManager != null) {
                try {
                    activePlaybacks = AudioCompat.toPlaybackInfos(audioManager.getActivePlaybackConfigurations());
                } catch (Throwable ignored) { }
            }
        }

        private boolean computeMutedLocked(PlaybackInfo matched) {
            if (directTestMode) {
                return testMutedOverride
                        || isEffectivelyMuted(1, false, false, matched, media.appUid);
            }
            int vol = 1;
            boolean streamMute = false;
            boolean masterMute = false;
            if (audioManager != null) {
                try {
                    vol = audioManager.getStreamVolume(AudioManager.STREAM_MUSIC);
                    lastStreamVolume = vol;
                    streamMute = audioManager.isStreamMute(AudioManager.STREAM_MUSIC);
                    masterMute = AudioCompat.isMasterMute(audioManager);
                } catch (Throwable ignored) { }
            }
            return isEffectivelyMuted(vol, streamMute, masterMute, matched, media.appUid);
        }

        private void clearLevelsLocked() {
            int zero = Float.floatToRawIntBits(0f);
            for (int i = 0; i < Bars.COUNT; i++) {
                levelBits.set(i, zero);
                adaptivePeakDb[i] = MIN_ADAPTIVE_RANGE_DB;
            }
            lastCallbackAt = 0L;
            lastSignalAt = 0L;
            captureStartedAt = 0L;
            silentHoldSinceAt = 0L;
            silentHoldRebound = false;
        }

        private void releaseVisualizerLocked() {
            testLastWatchdogDelayMs = -1L;
            if (workerHandler != null) {
                workerHandler.removeCallbacks(probeTimeoutTask);
            }
            generation++;
            if (visualizer != null) {
                try { visualizer.setEnabled(false); } catch (Throwable ignored) { }
                try { visualizer.release(); } catch (Throwable ignored) { }
                visualizer = null;
            }
            boundSessionId = -1;
            publishedSessionId = -1;
            clearLevelsLocked();
        }

        private void teardownAllLocked() {
            cancelScheduledRetriesLocked();
            releaseVisualizerLocked();
            unregisterListenersLocked();
            publishedState = EngineState.STOPPED;
            publishedMuted = false;
            failedSessionId = -1;
            triedGlobalFallback = false;
            retriedLiveSession = false;
            fallbackReprobes = 0;
            serverDiedAttempts = 0;
            inServerDiedRecovery = false;
        }

        private void publishAndNotifyMain(EngineState nextState, boolean muted, boolean remote, String reason) {
            boolean changed = publishedState != nextState
                    || publishedMuted != muted
                    || publishedRemote != remote;
            publishedState = nextState;
            publishedMuted = muted;
            publishedRemote = remote;
            if (changed && !directTestMode) {
                logInfo(xposed, "Music island: engine -> " + nextState
                        + " (session=" + publishedSessionId + ", muted=" + muted
                        + ", remote=" + remote + ", reason=" + reason + ")");
            }
            if (directTestMode) return;
            postMain(() -> {
                for (int i = 0; i < mainClients.size(); i++) {
                    mainClients.get(i).onEngineUpdated(nextState, muted, remote, reason);
                }
            });
        }

        private void evaluate(String reason, boolean eventTrigger) {
            if (!anyClientAttached || !anyClientActive || !screenOn) {
                releaseVisualizerLocked();
                cancelScheduledRetriesLocked();
                if (!anyClientActive || !anyClientAttached) {
                    // Pause / detach clears blacklist and reprobe counter so resume gets a fresh probe.
                    failedSessionId = -1;
                    triedGlobalFallback = false;
                    retriedLiveSession = false;
                    fallbackReprobes = 0;
                    inServerDiedRecovery = false;
                }
                PlaybackInfo matched = selectTargetPlayback(activePlaybacks, media.appUid);
                boolean muted = computeMutedLocked(matched);
                publishAndNotifyMain(EngineState.STOPPED, muted, media.remotePlayback, reason);
                return;
            }

            if (media.remotePlayback) {
                releaseVisualizerLocked();
                cancelScheduledRetriesLocked();
                publishAndNotifyMain(EngineState.FALLBACK_NATIVE, false, true, "remote-cast");
                return;
            }

            PlaybackInfo matched = selectTargetPlayback(activePlaybacks, media.appUid);
            boolean muted = computeMutedLocked(matched);
            if (muted) {
                releaseVisualizerLocked();
                cancelScheduledRetriesLocked();
                failedSessionId = -1;
                triedGlobalFallback = false;
                retriedLiveSession = false;
                fallbackReprobes = 0;
                serverDiedAttempts = 0;
                inServerDiedRecovery = false;
                publishAndNotifyMain(EngineState.STOPPED, true, false, reason + ":muted");
                return;
            }

            boolean strongTrigger = eventTrigger && isStrongReprobeReason(reason);
            boolean configChangedTrigger = eventTrigger && "playback-config-changed".equals(reason);
            boolean scheduledFallbackTrigger = "fallback-reprobe".equals(reason);
            boolean silentHoldRebindTrigger = eventTrigger && "silent-hold-rebind".equals(reason);

            if (strongTrigger || configChangedTrigger || scheduledFallbackTrigger || silentHoldRebindTrigger) {
                failedSessionId = -1;
                retriedLiveSession = false;
                if (strongTrigger && !"server-died-retry".equals(reason)) {
                    fallbackReprobes = 0;
                    inServerDiedRecovery = false;
                }
            }

            int desiredSession = matched != null && matched.sessionId > 0 ? matched.sessionId : 0;
            if (desiredSession > 0 && desiredSession == failedSessionId) {
                desiredSession = 0;
            }

            // Already running: rebind on concrete session switch, route-settle, media-track-changed
            // (including desiredSession == 0), silent-hold-rebind, or server-died-retry.
            if (visualizer != null) {
                if (!shouldRebindActiveVisualizer(boundSessionId, desiredSession, reason, eventTrigger)) {
                    if (publishedMuted || publishedRemote) {
                        publishAndNotifyMain(publishedState, false, false, reason);
                    }
                    return;
                }
                releaseVisualizerLocked();
                triedGlobalFallback = false;
            }

            if (publishedState == EngineState.FALLBACK_NATIVE) {
                long now = clockMs.getAsLong();
                if (scheduledFallbackTrigger) {
                    // Already validated by onFallbackReprobeTick (SILENT_REPROBE_MS + MAX_FALLBACK_REPROBES).
                } else if (strongTrigger) {
                    if (!"server-died-retry".equals(reason)
                            && !shouldReprobeFromFallback(now, lastFailureAt, true)) {
                        long wait = Math.max(50L, MIN_REPROBE_MS - Math.max(0L, now - lastFailureAt));
                        schedulePendingReevalLocked(wait);
                        return;
                    }
                } else {
                    if (!canReprobeFromFallback(now, lastFailureAt, false, configChangedTrigger, fallbackReprobes)) {
                        return;
                    }
                    fallbackReprobes++;
                }
            }

            cancelScheduledFallbackReprobeLocked();
            triedGlobalFallback = (desiredSession == 0);
            startVisualizerLocked(desiredSession, reason);
        }

        private void startVisualizerLocked(int sessionId, String reason) {
            releaseVisualizerLocked();
            final long myGen = ++generation;
            Visualizer.OnDataCaptureListener listener = new Visualizer.OnDataCaptureListener() {
                @Override public void onWaveFormDataCapture(Visualizer vis, byte[] wave, int samplingRate) { }
                @Override public void onFftDataCapture(Visualizer vis, byte[] fft, int samplingRate) {
                    if (directTestMode) {
                        onFftFrameLocked(myGen, fft, samplingRate);
                        return;
                    }
                    HandlerThread wt = workerThread;
                    if (wt != null && Looper.myLooper() == wt.getLooper()) {
                        safeWorkerRun("fft-frame", () -> onFftFrameLocked(myGen, fft, samplingRate));
                    } else {
                        Handler h = workerHandler;
                        if (h != null) {
                            final byte[] copy = fft != null ? fft.clone() : null;
                            postWorker(h, "fft-frame", () -> onFftFrameLocked(myGen, copy, samplingRate));
                        }
                    }
                }
            };
            Runnable diedCb = () -> {
                if (directTestMode) {
                    onServerDiedLocked(myGen);
                    return;
                }
                Handler h = workerHandler;
                if (h != null) postWorker(h, "server-died", () -> onServerDiedLocked(myGen));
            };
            OpenResult opened = openVisualizerWithFallback(factory, sessionId, failedSessionId, listener, diedCb);
            if (opened == null) {
                if (sessionId > 0) failedSessionId = sessionId;
                lastFailureAt = clockMs.getAsLong();
                publishAndNotifyMain(EngineState.FALLBACK_NATIVE, false, false, "init-failed");
                if (inServerDiedRecovery && serverDiedAttempts < SERVER_DIED_BACKOFF_MS.length) {
                    long delay = serverDiedBackoffMs(serverDiedAttempts++);
                    scheduleServerDiedRetryLocked(delay);
                } else {
                    inServerDiedRecovery = false;
                    scheduleFallbackReprobeIfAllowedLocked();
                }
                return;
            }
            if (opened.fellBackToGlobal && sessionId > 0) {
                failedSessionId = sessionId;
                triedGlobalFallback = true;
            }
            visualizer = opened.handle;
            boundSessionId = opened.boundSessionId;
            publishedSessionId = opened.boundSessionId;
            captureStartedAt = clockMs.getAsLong();
            lastCallbackAt = 0L;
            lastSignalAt = 0L;
            // Do NOT reset serverDiedAttempts here: only reset on first confirmed live FFT frame
            // so rapid audioserver crash loops advance through 1s -> 3s -> 10s backoff.
            publishAndNotifyMain(EngineState.PROBING, false, false, reason + ":s" + opened.boundSessionId);
            scheduleWatchdogLocked(opened.boundSessionId > 0 ? SESSION_PROBE_MS : GLOBAL_PROBE_MS);
        }

        private void scheduleWatchdogLocked(long delayMs) {
            testLastWatchdogDelayMs = delayMs;
            if (workerHandler == null) return;
            workerHandler.removeCallbacks(probeTimeoutTask);
            workerHandler.postDelayed(probeTimeoutTask, delayMs);
        }

        private void onFftFrameLocked(long gen, byte[] fft, int samplingRate) {
            if (gen != generation || visualizer == null) return;
            int rmsMb = 0;
            boolean hasRms = false;
            try {
                if (visualizer.getMeasurementPeakRms(peakRmsScratch) == Visualizer.SUCCESS) {
                    rmsMb = peakRmsScratch.mRms;
                    hasRms = true;
                }
            } catch (Throwable ignored) { }

            int gateMb = rmsSilenceGateMb(boundSessionId, lastStreamVolume, lastMaxStreamVolume);
            int kneeEndMb = gateMb + (RMS_SOFT_KNEE_END_MB - RMS_SILENCE_GATE_MB);
            analyseFftRms(fft, samplingRate, rmsMb, hasRms, gateMb, kneeEndMb, adaptivePeakDb, scratchLevels);
            boolean signal = hasSignal(scratchLevels);
            for (int i = 0; i < Bars.COUNT; i++) {
                levelBits.set(i, Float.floatToRawIntBits(scratchLevels[i]));
            }
            long now = clockMs.getAsLong();
            lastCallbackAt = now;
            if (signal) {
                lastSignalAt = now;
                silentHoldSinceAt = 0L;
                silentHoldRebound = false;
                retriedLiveSession = false;
                fallbackReprobes = 0;
                serverDiedAttempts = 0;
                inServerDiedRecovery = false;
                cancelScheduledFallbackReprobeLocked();
                if (publishedState != EngineState.LIVE_ACTIVE) {
                    publishAndNotifyMain(EngineState.LIVE_ACTIVE, false, false, "live-fft:s" + boundSessionId);
                } else if (!directTestMode) {
                    postMain(wakeClientsTask);
                }
                scheduleWatchdogLocked(NO_CALLBACK_FALLBACK_MS);
            } else if (publishedState == EngineState.LIVE_ACTIVE) {
                if (lastSignalAt > 0L && (now - lastSignalAt) >= SILENT_HOLD_MS) {
                    silentHoldSinceAt = now;
                    silentHoldRebound = false;
                    publishAndNotifyMain(EngineState.LIVE_SILENT_HOLD, false, false, "quiet-passage");
                } else if (!directTestMode) {
                    postMain(wakeClientsTask);
                }
                scheduleWatchdogLocked(NO_CALLBACK_FALLBACK_MS);
            } else if (publishedState == EngineState.LIVE_SILENT_HOLD) {
                if (silentHoldSinceAt <= 0L) silentHoldSinceAt = now;
                if (shouldRebindStuckSilentHold(now, silentHoldSinceAt, silentHoldRebound)) {
                    // Prolonged all-zero FFT on an open Visualizer (e.g. route switch or stale
                    // PlaybackThread): rebind once into PROBING so bars recover or fall back cleanly
                    // instead of freezing flatline forever.
                    silentHoldRebound = true;
                    refreshAudioSnapshotLocked();
                    evaluate("silent-hold-rebind", true);
                    return;
                }
                scheduleWatchdogLocked(NO_CALLBACK_FALLBACK_MS);
            }
        }

        private void wakeClientsForFrame() {
            for (int i = 0; i < mainClients.size(); i++) {
                mainClients.get(i).onNewFftFrame();
            }
        }

        private void onProbeOrWatchdogTick() {
            if (visualizer == null || !anyClientActive || !screenOn) return;
            long now = clockMs.getAsLong();
            if (publishedState == EngineState.PROBING) {
                // If callbacks are actively arriving on a dedicated session during a quiet intro or
                // network buffering, wait out the full SILENT_FALLBACK_MS before switching sessions.
                if (boundSessionId > 0 && lastCallbackAt >= captureStartedAt
                        && !isCaptureSilent(now, captureStartedAt, lastCallbackAt, lastSignalAt)) {
                    long remaining = Math.max(100L, SILENT_FALLBACK_MS - Math.max(0L, now - captureStartedAt));
                    scheduleWatchdogLocked(remaining);
                    return;
                }
                boolean callbacksAlive = lastCallbackAt >= captureStartedAt;
                if (boundSessionId > 0 && !triedGlobalFallback) {
                    failedSessionId = boundSessionId;
                    triedGlobalFallback = true;
                    startVisualizerLocked(0, "session-silent-fallback-global");
                    return;
                }
                if (boundSessionId > 0 && !callbacksAlive) {
                    failedSessionId = boundSessionId;
                }
                releaseVisualizerLocked();
                lastFailureAt = now;
                publishAndNotifyMain(EngineState.FALLBACK_NATIVE, false, false,
                        !callbacksAlive ? "no-callback" : "silent-probe");
                scheduleFallbackReprobeIfAllowedLocked();
                return;
            }
            if ((publishedState == EngineState.LIVE_ACTIVE || publishedState == EngineState.LIVE_SILENT_HOLD)
                    && (now - lastCallbackAt) >= NO_CALLBACK_FALLBACK_MS) {
                // Callbacks stopped completely (preempted / audioserver hiccup): retry the live
                // dedicated session once before blacklisting it and falling back to session 0.
                int prevSession = boundSessionId;
                releaseVisualizerLocked();
                if (prevSession > 0 && !retriedLiveSession) {
                    retriedLiveSession = true;
                    startVisualizerLocked(prevSession, "callback-lost-reopen");
                } else if (prevSession > 0 && !triedGlobalFallback) {
                    failedSessionId = prevSession;
                    triedGlobalFallback = true;
                    startVisualizerLocked(0, "callback-lost-fallback-global");
                } else {
                    lastFailureAt = now;
                    publishAndNotifyMain(EngineState.FALLBACK_NATIVE, false, false, "callback-lost");
                    scheduleFallbackReprobeIfAllowedLocked();
                }
            }
        }

        private void onFallbackReprobeTick() {
            if (!anyClientActive || !screenOn || media.remotePlayback
                    || publishedState != EngineState.FALLBACK_NATIVE) {
                return;
            }
            if (!shouldScheduleFallbackReprobe(fallbackReprobes)) {
                return;
            }
            long now = clockMs.getAsLong();
            if (!shouldReprobeFromFallback(now, lastFailureAt, false)) {
                long remaining = Math.max(100L, SILENT_REPROBE_MS - Math.max(0L, now - lastFailureAt));
                testLastFallbackReprobeDelayMs = remaining;
                if (workerHandler != null) {
                    workerHandler.removeCallbacks(fallbackReprobeTask);
                    workerHandler.postDelayed(fallbackReprobeTask, remaining);
                }
                return;
            }
            fallbackReprobes++;
            failedSessionId = -1;
            triedGlobalFallback = false;
            retriedLiveSession = false;
            refreshAudioSnapshotLocked();
            evaluate("fallback-reprobe", true);
        }

        private void onServerDiedLocked(long gen) {
            if (gen != generation) return;
            releaseVisualizerLocked();
            if (!anyClientActive || !screenOn) {
                publishAndNotifyMain(EngineState.STOPPED, publishedMuted, publishedRemote, "server-died-idle");
                return;
            }
            long delay = serverDiedBackoffMs(serverDiedAttempts++);
            inServerDiedRecovery = true;
            publishAndNotifyMain(EngineState.FALLBACK_NATIVE, false, false, "server-died");
            scheduleServerDiedRetryLocked(delay);
        }
    }

    // --- Pure, VSYNC-paced Bars View (zero Binder IPC in onDraw) --------------------------------

    private static final class Bars extends View {
        static final int COUNT = 4;
        /** ~30 FPS cap aligned to VSYNC so LTPO displays are not pinned to 120 Hz. */
        private static final long MIN_FRAME_INTERVAL_MS = 32L;

        private final XposedInterface xposed;
        private final Field top, bottom;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] shown = new float[COUNT];
        private final Runnable vsyncTick = () -> {
            vsyncScheduled = false;
            invalidate();
        };

        private View wave;
        private WeakReference<Object> holderRef;
        private boolean playing;
        private boolean hostHidden;
        private boolean registered;
        private boolean vsyncScheduled;
        private boolean suppressWaveWhileProbing;
        private boolean lastReportedActive;
        private boolean paletteDirty = true;
        private int cachedTopColor = 0xFFFFFFFF;
        private int cachedBottomColor = 0xFFFFFFFF;
        private RenderMode mode = RenderMode.PROBING;
        private long lastDrawMs;
        private int gradientTop, gradientBottom, gradientHeight;

        Bars(Context context, XposedInterface xposed, Field top, Field bottom) {
            super(context);
            this.xposed = xposed;
            this.top = top;
            this.bottom = bottom;
            for (int i = 0; i < COUNT; i++) shown[i] = REST_LEVEL;
        }

        boolean wantsLiveCapture() {
            boolean active = isAttachedToWindow() && !hostHidden && isShown()
                    && wave != null && wave.getParent() == getParent()
                    && wave.getVisibility() == VISIBLE && playing;
            lastReportedActive = active;
            return active;
        }

        private boolean ownsWaveSuppression() {
            return shouldSuppressWave(mode, suppressWaveWhileProbing);
        }

        private void cancelVsync() {
            if (vsyncScheduled) {
                removeCallbacks(vsyncTick);
                vsyncScheduled = false;
            }
        }

        private void scheduleVsyncFrame() {
            if (vsyncScheduled || !isAttachedToWindow() || hostHidden || !isShown()) return;
            vsyncScheduled = true;
            long now = SystemClock.elapsedRealtime();
            long wait = MIN_FRAME_INTERVAL_MS - (now - lastDrawMs);
            if (wait <= 4L) {
                postOnAnimation(vsyncTick);
            } else {
                postOnAnimationDelayed(vsyncTick, wait);
            }
        }

        private void applyWaveVisibility() {
            if (wave == null || wave.getParent() != getParent()) return;
            if (ownsWaveSuppression()) {
                wave.setAlpha(0f);
                pauseWaveAnimation(wave);
            } else {
                wave.setAlpha(1f);
                if (playing) resumeWaveAnimation(wave);
            }
        }

        private void transitionMode(RenderMode next, String reason) {
            if (mode == next) return;
            RenderMode prev = mode;
            // Suppress fake 5-bar Lottie flash while PROBING after resume (IDLE_PAUSED -> Play)
            // or unmute (MUTED_IDLE -> Unmute), or re-probing from live bars.
            if (next == RenderMode.PROBING) {
                suppressWaveWhileProbing = (prev == RenderMode.IDLE_PAUSED
                        || prev == RenderMode.MUTED_IDLE
                        || prev == RenderMode.LIVE_BARS
                        || prev == RenderMode.LIVE_SILENT_HOLD);
            } else if (next == RenderMode.FALLBACK_NATIVE) {
                suppressWaveWhileProbing = false;
            }
            mode = next;
            logInfo(xposed, "Music island: mode " + prev + " -> " + next + " (" + reason + ")");
            applyWaveVisibility();
        }

        void bind(View wave, boolean playing, Object holder) {
            boolean waveChanged = this.wave != wave;
            boolean wasPlaying = this.playing;
            if (waveChanged && this.wave != null) {
                this.wave.setAlpha(1f);
            }
            this.wave = wave;
            this.playing = playing;
            this.hostHidden = false;
            this.holderRef = holder == null ? null : new WeakReference<>(holder);
            this.paletteDirty = true;
            cancelVsync();

            boolean stateChanged = waveChanged || (wasPlaying != playing);
            syncModeFromEngine(stateChanged ? "bind-changed" : "bind");
            applyWaveVisibility();
            if (registered) {
                boolean reprobe = playing && (stateChanged || mode == RenderMode.FALLBACK_NATIVE);
                SpectrumEngine.INSTANCE.onClientStateChanged(this, "bind", reprobe);
            }
            invalidate();
        }

        /** Called by registerLottieCallback() hook right after async Lottie loading starts playback. */
        void onLottieAsyncReady() {
            if (ownsWaveSuppression() && wave != null && wave.getParent() == getParent()) {
                wave.setAlpha(0f);
                pauseWaveAnimation(wave);
            }
        }

        void onPaletteUpdated() {
            paletteDirty = true;
            if (isAttachedToWindow() && isShown() && ownsWaveSuppression()) {
                invalidate();
            }
        }

        void onHostHidden() {
            hostHidden = true;
            cancelVsync();
            if (registered) {
                SpectrumEngine.INSTANCE.onClientStateChanged(this, "host-hidden", false);
            }
        }

        void onHostShown() {
            hostHidden = false;
            if (registered) {
                SpectrumEngine.INSTANCE.onClientStateChanged(this, "host-shown", true);
            }
            applyWaveVisibility();
            invalidate();
        }

        void onEngineUpdated(EngineState state, boolean muted, boolean remote, String reason) {
            if (!isAttachedToWindow() || wave == null) return;
            // When engine is STOPPED solely because the screen turned off or the island hid
            // while still playing & unmuted, keep our current mode parked without waking Lottie.
            if (state == EngineState.STOPPED && playing && !muted && !remote) {
                cancelVsync();
                return;
            }
            RenderMode next = computeMode(state, muted, remote);
            transitionMode(next, reason);
            if (next == RenderMode.MUTED_IDLE) {
                for (int i = 0; i < COUNT; i++) shown[i] = REST_LEVEL;
                cancelVsync();
                invalidate();
            } else if (next == RenderMode.LIVE_BARS
                    || next == RenderMode.LIVE_SILENT_HOLD
                    || next == RenderMode.IDLE_PAUSED) {
                scheduleVsyncFrame();
            } else {
                cancelVsync();
                invalidate();
            }
        }

        void onNewFftFrame() {
            if (mode == RenderMode.LIVE_BARS && !hostHidden && isAttachedToWindow() && isShown()) {
                scheduleVsyncFrame();
            }
        }

        private void syncModeFromEngine(String reason) {
            EngineState state = SpectrumEngine.INSTANCE.state();
            boolean muted = SpectrumEngine.INSTANCE.isMutedSnapshot();
            boolean remote = SpectrumEngine.INSTANCE.isRemoteSnapshot();
            // Same STOPPED protection as onEngineUpdated: never wake Lottie when screen is off
            // or host is hidden while still playing & unmuted.
            if (state == EngineState.STOPPED && playing && !muted && !remote) {
                cancelVsync();
                return;
            }
            RenderMode next = computeMode(state, muted, remote);
            transitionMode(next, reason);
        }

        private RenderMode computeMode(EngineState eng, boolean muted, boolean remote) {
            return computeRenderMode(mode, playing, eng, muted, remote);
        }

        void detach() {
            cancelVsync();
            if (registered) {
                registered = false;
                SpectrumEngine.INSTANCE.unregisterClient(this);
            }
            mode = RenderMode.PROBING;
            suppressWaveWhileProbing = false;
            hostHidden = false;
            lastReportedActive = false;
            if (wave != null) {
                wave.setAlpha(1f);
                wave = null;
            }
            holderRef = null;
            if (getParent() instanceof ViewGroup parent) parent.removeView(this);
        }

        @Override
        protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (!registered) {
                registered = true;
                SpectrumEngine.INSTANCE.registerClient(this, getContext());
            }
            syncModeFromEngine("attach");
            applyWaveVisibility();
            invalidate();
        }

        @Override
        protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            cancelVsync();
            if (registered) {
                registered = false;
                SpectrumEngine.INSTANCE.unregisterClient(this);
            }
            if (wave != null) wave.setAlpha(1f);
        }

        @Override
        public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            if (!visible) {
                cancelVsync();
                if (registered) {
                    SpectrumEngine.INSTANCE.onClientStateChanged(this, "invisible", false);
                }
            } else {
                if (!hostHidden && registered) {
                    SpectrumEngine.INSTANCE.onClientStateChanged(this, "visible", true);
                }
                applyWaveVisibility();
                invalidate();
            }
        }

        @Override
        protected void onDraw(Canvas canvas) {
            if (!isAttachedToWindow() || hostHidden || wave == null || wave.getParent() != getParent()
                    || wave.getVisibility() != VISIBLE || !isShown()) {
                cancelVsync();
                if (registered && lastReportedActive) {
                    SpectrumEngine.INSTANCE.onClientStateChanged(this, "wave-hidden", false);
                }
                return;
            }
            // Pure rendering only — zero Binder IPC, zero Visualizer calls, zero per-frame reflection.
            if (mode == RenderMode.FALLBACK_NATIVE
                    || (mode == RenderMode.PROBING && !suppressWaveWhileProbing)) {
                return;
            }
            long now = SystemClock.elapsedRealtime();
            long dt = lastDrawMs > 0L ? (now - lastDrawMs) : MIN_FRAME_INTERVAL_MS;
            lastDrawMs = now;

            if (mode == RenderMode.MUTED_IDLE || mode == RenderMode.PROBING) {
                for (int i = 0; i < COUNT; i++) shown[i] = REST_LEVEL;
                drawBars(canvas);
                return;
            }

            boolean moving = false;
            boolean liveActive = (mode == RenderMode.LIVE_BARS && playing);
            for (int i = 0; i < COUNT; i++) {
                float target = liveActive
                        ? REST_LEVEL + (1f - REST_LEVEL) * SpectrumEngine.INSTANCE.level(i)
                        : REST_LEVEL;
                shown[i] = stepSmoothedLevel(shown[i], target, dt);
                if (Math.abs(target - shown[i]) > 0.004f) {
                    moving = true;
                } else if (!liveActive) {
                    shown[i] = REST_LEVEL;
                }
            }
            drawBars(canvas);
            if (liveActive || moving) {
                scheduleVsyncFrame();
            }
        }

        private void drawBars(Canvas canvas) {
            int w = getWidth(), h = getHeight();
            if (w <= 0 || h <= 0) return;
            float gap = w * 0.12f;
            float bar = (w - gap * (COUNT + 1)) / COUNT;
            if (bar <= 0f) return;
            updatePaint(h);
            float radius = bar / 2f;
            for (int i = 0; i < COUNT; i++) {
                float height = Math.max(bar, h * 0.8f * shown[i]);
                float left = gap + i * (bar + gap);
                float topY = (h - height) / 2f;
                canvas.drawRoundRect(left, topY, left + bar, topY + height, radius, radius, paint);
            }
        }

        private static int readColorField(Field f, Object target) {
            try {
                Object val = f.get(target);
                return val instanceof Number n ? n.intValue() : 0;
            } catch (Throwable ignored) {
                return 0;
            }
        }

        private void refreshPaletteCache() {
            paletteDirty = false;
            int t = 0, b = 0;
            try {
                boolean topStatic = Modifier.isStatic(top.getModifiers());
                boolean bottomStatic = Modifier.isStatic(bottom.getModifiers());
                Object holder = holderRef == null ? null : holderRef.get();
                Object targetTop = topStatic ? null : holder;
                Object targetBottom = bottomStatic ? null : holder;
                if ((topStatic || targetTop != null) && (bottomStatic || targetBottom != null)) {
                    t = readColorField(top, targetTop);
                    b = readColorField(bottom, targetBottom);
                }
            } catch (Throwable ignored) { }
            cachedTopColor = sanitizeBarColor(t);
            cachedBottomColor = sanitizeBarColor(b);
        }

        private void updatePaint(int h) {
            if (paletteDirty) {
                refreshPaletteCache();
            }
            int t = cachedTopColor;
            int b = cachedBottomColor;
            if (t != gradientTop || b != gradientBottom || h != gradientHeight || paint.getShader() == null) {
                gradientTop = t;
                gradientBottom = b;
                gradientHeight = h;
                paint.setShader(new LinearGradient(0, 0, 0, h, t, b, Shader.TileMode.CLAMP));
            }
        }
    }
}

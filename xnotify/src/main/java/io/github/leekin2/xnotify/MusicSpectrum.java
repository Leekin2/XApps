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
import android.media.audiofx.Visualizer;
import android.os.Handler;
import android.os.Looper;
import android.os.PowerManager;
import android.os.SystemClock;
import android.util.Log;
import android.view.View;
import android.view.ViewGroup;
import android.widget.FrameLayout;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicIntegerArray;

/**
 * The music island's right side plays a canned wave animation that ignores the song. Replace it
 * with bars that follow the music actually playing (bass to treble), in the colours HyperOS
 * already takes from the album art. Paused music rests the bars low; if the audio cannot be read,
 * HyperOS's own animation stays.
 */
final class MusicSpectrum {
    private static final String TAG = "XNotify";
    private static final String HOLDER = "miui.systemui.dynamicisland.module.IslandIconViewHolder";
    private static final class MainHandler {
        static final Handler INSTANCE = new Handler(Looper.getMainLooper());
    }
    private static final float[] BAND_EDGES = {40f, 250f, 1000f, 4000f, 14000f};

    private final XposedInterface xposed;

    MusicSpectrum(XposedInterface xposed) {
        this.xposed = xposed;
    }

    void install(ClassLoader systemUi) throws Exception {
        SystemUiPlugin.onLoaded(xposed, systemUi, this::hookPlugin);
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
            final Method[] getPicCache = new Method[1];
            xposed.hook(play).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                Runnable apply = () -> {
                    try {
                        if (self == null) return;
                        Object info = picInfo.get(self);
                        String pic = null;
                        if (info != null) {
                            Method getPic = getPicCache[0];
                            if (getPic == null || !getPic.getDeclaringClass().isInstance(info)) {
                                getPic = info.getClass().getMethod("getPic");
                                getPicCache[0] = getPic;
                            }
                            pic = (String) getPic.invoke(info);
                        }
                        apply((ViewGroup) container.get(self), (View) lottie.get(self), pic, top, bottom);
                    } catch (Throwable t) {
                        Log.w(TAG, "Music island: bars not shown", t);
                    }
                };
                Handler main = MainHandler.INSTANCE;
                if (Looper.myLooper() == main.getLooper()) apply.run(); else main.post(apply);
                return result;
            });
            Log.i(TAG, "Music island: live spectrum ready");
        } catch (Throwable t) {
            Log.w(TAG, "Music island: HyperOS layout differs, wave animation kept", t);
        }
    }

    private static void apply(ViewGroup container, View wave, String pic, Field top, Field bottom) {
        if (container == null) return;
        Bars existing = null;
        for (int i = 0; i < container.getChildCount(); i++) {
            if (container.getChildAt(i) instanceof Bars bars) {
                existing = bars;
                break;
            }
        }
        boolean music = "musicWave".equals(pic) || "musicPause".equals(pic);
        if (!music || wave == null || wave.getParent() != container) {
            if (existing != null) existing.detach();
            return;
        }
        if (existing == null) {
            existing = new Bars(container.getContext(), top, bottom);
            ViewGroup.LayoutParams waveParams = wave.getLayoutParams();
            FrameLayout.LayoutParams params;
            if (waveParams instanceof FrameLayout.LayoutParams fp) {
                params = new FrameLayout.LayoutParams(fp);
            } else if (waveParams instanceof ViewGroup.MarginLayoutParams mp) {
                params = new FrameLayout.LayoutParams(mp);
            } else if (waveParams != null) {
                params = new FrameLayout.LayoutParams(waveParams);
            } else {
                params = new FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT);
            }
            container.addView(existing, params);
        }
        existing.bind(wave, "musicWave".equals(pic));
    }

    /** Bass, low-mid, high-mid and treble, each as 0..1 on a log scale. Safe for any sampling rate. */
    static void analyseFft(byte[] fft, int samplingRate, float[] out) {
        if (fft == null || out == null || out.length < Bars.COUNT || samplingRate <= 0) return;
        int bins = fft.length / 2;
        if (bins < 8) return;
        float nyquist = samplingRate / 2000f; // Hz (samplingRate is in milliHertz)
        if (nyquist <= 0f) return;
        for (int band = 0; band < Bars.COUNT; band++) {
            int rawFrom = (int) (BAND_EDGES[band] / nyquist * bins);
            if (rawFrom >= bins) {
                out[band] = 0f;
                continue;
            }
            int from = Math.max(1, rawFrom);
            int rawTo = (int) (BAND_EDGES[band + 1] / nyquist * bins);
            int to = Math.min(bins, Math.max(from + 1, rawTo));
            float peak = 0f;
            for (int k = from; k < to; k++) {
                float re = fft[2 * k], im = fft[2 * k + 1];
                float mag = (float) Math.hypot(re, im);
                if (mag > peak) peak = mag;
            }
            // About 48 dB of range above the noise floor.
            double db = 20.0 * Math.log10(Math.max(1.0, peak));
            out[band] = (float) Math.max(0.0, Math.min(1.0, (db - 6.0) / 36.0));
        }
    }

    private static Field field(Class<?> owner, String name) throws NoSuchFieldException {
        Field f = owner.getDeclaredField(name);
        f.setAccessible(true);
        return f;
    }

    /** One shared capture of what the phone is playing; FFT only, never the sound itself. */
    private static final class Capture {
        private static Visualizer visualizer;
        private static final List<Bars> USERS = new ArrayList<>();
        /** Lock-free float bits shared between Visualizer callback thread and UI draw thread. */
        private static final AtomicIntegerArray LEVEL_BITS = new AtomicIntegerArray(Bars.COUNT);
        private static final float[] SCRATCH = new float[Bars.COUNT];

        /** When opening the capture last failed; it is not retried on every frame. */
        private static long failedAt = -1;

        static float level(int band) {
            return Float.intBitsToFloat(LEVEL_BITS.get(band));
        }

        private static void clearLevels() {
            int zero = Float.floatToRawIntBits(0f);
            for (int i = 0; i < Bars.COUNT; i++) LEVEL_BITS.set(i, zero);
        }

        static synchronized boolean acquire(Bars bars) {
            if (visualizer == null && failedAt >= 0 && SystemClock.elapsedRealtime() - failedAt < 60_000L) return false;
            if (!USERS.contains(bars)) USERS.add(bars);
            if (visualizer != null) return true;
            Visualizer v = null;
            try {
                v = new Visualizer(0);
                int[] range = Visualizer.getCaptureSizeRange();
                if (range != null && range.length >= 2 && range[1] > 0) {
                    v.setCaptureSize(Math.max(range[0], Math.min(1024, range[1])));
                }
                v.setScalingMode(Visualizer.SCALING_MODE_NORMALIZED);
                int maxRate = Visualizer.getMaxCaptureRate();
                int captureRate = maxRate <= 0 ? 4000 : Math.min(maxRate, Math.max(4000, maxRate / 2));
                v.setDataCaptureListener(new Visualizer.OnDataCaptureListener() {
                    @Override public void onWaveFormDataCapture(Visualizer vis, byte[] wave, int samplingRate) { }
                    @Override public void onFftDataCapture(Visualizer vis, byte[] fft, int samplingRate) { analyse(fft, samplingRate); }
                }, captureRate, false, true);
                v.setEnabled(true);
                visualizer = v;
                failedAt = -1;
                return true;
            } catch (Throwable t) {
                if (v != null) {
                    try { v.setEnabled(false); } catch (Throwable ignored) { }
                    try { v.release(); } catch (Throwable ignored) { }
                }
                if (failedAt < 0) Log.w(TAG, "Music island: audio levels unavailable", t);
                failedAt = SystemClock.elapsedRealtime();
                USERS.remove(bars);
                return false;
            }
        }

        static synchronized void release(Bars bars) {
            USERS.remove(bars);
            if (USERS.isEmpty() && visualizer != null) {
                try { visualizer.setEnabled(false); } catch (Throwable ignored) { }
                try { visualizer.release(); } catch (Throwable ignored) { }
                visualizer = null;
                clearLevels();
            }
        }

        private static void analyse(byte[] fft, int samplingRate) {
            synchronized (SCRATCH) {
                analyseFft(fft, samplingRate, SCRATCH);
                for (int i = 0; i < Bars.COUNT; i++) {
                    LEVEL_BITS.set(i, Float.floatToRawIntBits(SCRATCH[i]));
                }
            }
        }
    }

    /** The bars drawn in place of HyperOS's wave animation. */
    private static final class Bars extends View {
        static final int COUNT = 4;
        /** ~20 FPS: matches the FFT rate and avoids pinning SystemUI / LTPO display to 120 Hz. */
        private static final long FRAME_MS = 50L;
        private final Field top, bottom;
        private final PowerManager power;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final float[] shown = new float[COUNT];
        private final Runnable nextFrame = this::invalidate;
        private final BroadcastReceiver screenReceiver = new BroadcastReceiver() {
            @Override public void onReceive(Context context, Intent intent) {
                if (intent == null) return;
                String action = intent.getAction();
                if (Intent.ACTION_SCREEN_OFF.equals(action)) {
                    removeCallbacks(nextFrame);
                    releaseCapture();
                } else if (Intent.ACTION_SCREEN_ON.equals(action)) {
                    if (isAttachedToWindow() && isShown() && wave != null) invalidate();
                }
            }
        };
        private View wave;
        private boolean playing, capturing;
        private Context receiverContext;
        private int gradientTop, gradientBottom, gradientHeight;

        Bars(Context context, Field top, Field bottom) {
            super(context);
            this.top = top;
            this.bottom = bottom;
            PowerManager pm = context.getSystemService(PowerManager.class);
            if (pm == null) {
                Context app = fallbackApplicationContext();
                if (app != null) pm = app.getSystemService(PowerManager.class);
            }
            this.power = pm;
        }

        @SuppressLint("PrivateApi")
        private static Context fallbackApplicationContext() {
            try {
                Class<?> at = Class.forName("android.app.ActivityThread");
                Object app = at.getMethod("currentApplication").invoke(null);
                return app instanceof Context c ? c : null;
            } catch (Throwable ignored) {
                return null;
            }
        }

        private boolean screenOn() {
            return power == null || power.isInteractive();
        }

        private void releaseCapture() {
            if (capturing) {
                Capture.release(this);
                capturing = false;
            }
        }

        void bind(View wave, boolean playing) {
            this.wave = wave;
            this.playing = playing;
            wave.setAlpha(0f);
            if (!playing) {
                // Paused music rests the bars low without keeping the AudioEffect Visualizer active.
                releaseCapture();
            } else if (isAttachedToWindow() && isShown() && screenOn()) {
                if (!capturing) capturing = Capture.acquire(this);
                if (!capturing) {
                    // No audio levels: give the island its own animation back.
                    detach();
                    return;
                }
            }
            removeCallbacks(nextFrame);
            invalidate();
        }

        void detach() {
            removeCallbacks(nextFrame);
            if (wave != null) {
                wave.setAlpha(1f);
                wave = null;
            }
            releaseCapture();
            if (getParent() instanceof ViewGroup parent) parent.removeView(this);
        }

        @Override protected void onAttachedToWindow() {
            super.onAttachedToWindow();
            if (receiverContext == null) {
                IntentFilter filter = new IntentFilter();
                filter.addAction(Intent.ACTION_SCREEN_OFF);
                filter.addAction(Intent.ACTION_SCREEN_ON);
                Context ctx = getContext();
                Context appCtx = ctx == null ? null : ctx.getApplicationContext();
                Context[] candidates = {ctx, appCtx, fallbackApplicationContext()};
                for (int i = 0; i < candidates.length; i++) {
                    Context candidate = candidates[i];
                    if (candidate == null) continue;
                    boolean seen = false;
                    for (int j = 0; j < i; j++) {
                        if (candidates[j] == candidate) {
                            seen = true;
                            break;
                        }
                    }
                    if (seen) continue;
                    try {
                        candidate.registerReceiver(screenReceiver, filter, Context.RECEIVER_NOT_EXPORTED);
                        receiverContext = candidate;
                        break;
                    } catch (Throwable ignored) { }
                }
            }
            if (wave != null && wave.getParent() == getParent()) wave.setAlpha(0f);
            if (playing && isShown() && screenOn() && !capturing) capturing = Capture.acquire(this);
            invalidate();
        }

        @Override protected void onDetachedFromWindow() {
            super.onDetachedFromWindow();
            if (receiverContext != null) {
                try { receiverContext.unregisterReceiver(screenReceiver); } catch (Throwable ignored) { }
                receiverContext = null;
            }
            removeCallbacks(nextFrame);
            releaseCapture();
            if (wave != null) wave.setAlpha(1f);
        }

        /** Screen off or island hidden: the capture is let go until the bars show again. */
        @Override public void onVisibilityAggregated(boolean visible) {
            super.onVisibilityAggregated(visible);
            if (!visible) {
                removeCallbacks(nextFrame);
                releaseCapture();
            } else {
                invalidate();
            }
        }

        @Override protected void onDraw(Canvas canvas) {
            // Follow the wave animation's own visibility, so the bars never outlive it.
            if (!isAttachedToWindow() || wave == null || wave.getParent() != getParent()
                    || wave.getVisibility() != VISIBLE || !isShown() || !screenOn()) {
                removeCallbacks(nextFrame);
                releaseCapture();
                return;
            }
            if (playing && !capturing) {
                capturing = Capture.acquire(this);
                if (!capturing) {
                    post(this::detach);
                    return;
                }
            } else if (!playing && capturing) {
                releaseCapture();
            }
            boolean moving = false;
            for (int i = 0; i < COUNT; i++) {
                float target = playing ? 0.12f + 0.88f * Capture.level(i) : 0.12f;
                float rate = target > shown[i] ? 0.65f : 0.22f;
                shown[i] += (target - shown[i]) * rate;
                if (Math.abs(target - shown[i]) > 0.005f) moving = true;
            }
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
            if (playing || moving) {
                removeCallbacks(nextFrame);
                postDelayed(nextFrame, FRAME_MS);
            }
        }

        private void updatePaint(int h) {
            int t = 0, b = 0;
            boolean readOk = false;
            try {
                t = top.getInt(null);
                b = bottom.getInt(null);
                readOk = true;
            } catch (Throwable ignored) { }
            if (!readOk || t == 0 || b == 0) {
                t = 0xFFFFFFFF;
                b = 0xFFFFFFFF;
            }
            if (t != gradientTop || b != gradientBottom || h != gradientHeight || paint.getShader() == null) {
                gradientTop = t;
                gradientBottom = b;
                gradientHeight = h;
                paint.setShader(new LinearGradient(0, 0, 0, h, t, b, Shader.TileMode.CLAMP));
            }
        }
    }
}

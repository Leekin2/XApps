package io.github.leekin2.xsecurity;

import android.content.Context;
import android.graphics.Canvas;
import android.graphics.ColorFilter;
import android.graphics.Paint;
import android.graphics.PixelFormat;
import android.graphics.RectF;
import android.graphics.drawable.Drawable;
import android.media.AudioManager;
import android.media.MediaMetadata;
import android.media.session.MediaController;
import android.media.session.MediaSessionManager;
import android.media.session.PlaybackState;
import android.os.Handler;
import android.os.Looper;
import android.os.SystemClock;
import android.view.Gravity;
import android.view.KeyEvent;
import android.view.MotionEvent;
import android.view.View;
import android.view.WindowManager;
import android.widget.FrameLayout;
import android.widget.ImageView;
import android.widget.TextView;
import android.widget.Toast;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.WeakHashMap;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Quick buttons inside the Video Toolbox (version-independent via DexKit):
 * - Sleep timer (15 / 30 / 60 / 90 min or end of current video)
 * - Touch lock (full-screen touch shield unlocked by holding the lock icon)
 * - No heads-up mode switcher (Off / Landscape / Always) when VIDEO_NO_HEADSUP is enabled
 */
final class VideoTools {
    private static final int SLEEP = 1, LOCK = 2, HEADS_UP = 3;
    private static final int[] MINUTES = {0, 15, 30, 60, 90, -1};
    private static volatile Handler mainHandler;
    private static final Map<Object, Integer> OURS = Collections.synchronizedMap(new WeakHashMap<>());
    private static volatile int sleepStep;
    private static volatile long sleepAt;
    private static final Runnable PAUSE = VideoTools::pause;
    private static volatile View lockView;
    private static volatile Runnable activeRelease;
    private final Hooks hooks;
    private final ClassLoader loader;
    private final boolean addSleepLock;
    private final boolean addHeadsUp;

    VideoTools(Hooks hooks, ClassLoader loader, boolean addSleepLock, boolean addHeadsUp) {
        this.hooks = hooks;
        this.loader = loader;
        this.addSleepLock = addSleepLock;
        this.addHeadsUp = addHeadsUp;
    }

    void install(DexTargets targets) throws Throwable {
        if (!addSleepLock && !addHeadsUp) return;
        // Resolve the obfuscated Video Toolbox enum (ib.b), function item (jb.h), group (jb.i) and factory (hb.i).
        Class<?> type = targets.classUsing("vt_enum", "DISPLAY_STYLE", "SRS_PREMIUM_SOUND", "VIDEO_DOLBY");
        if (type == null) type = Class.forName("ib.b", false, loader);
        Class<?> item = targets.outerClassUsing("vt_item", "VBFunction", "disConnect: ", "connectSuccess: ");
        if (item == null) item = Class.forName("jb.h", false, loader);

        Constructor<?> make = item.getDeclaredConstructor(int.class, int.class, type);
        make.setAccessible(true);
        Object[] enumConstants = type.getEnumConstants();
        if (enumConstants == null || enumConstants.length == 0) throw new NoSuchFieldException("Video toolbox enum type empty");
        // Prefer an enum constant that hits the no-op default branch in VideoBoxViewAdapter's
        // switch (e.g. SETTINGS/PRIVACY/VISUAL) so cycling Sleep Timer / No Heads-Up keeps the
        // Video Toolbox open instead of auto-closing like SCREEN_RECORD.
        Object keepOpenType = pickNonClosingEnum(enumConstants);
        Object lockType = enumConstants[0];

        // Find the factory method: static (Context, boolean, boolean) -> GroupClass whose GroupClass has add(ItemBase).
        List<Method> factories = targets.matching("vt_factory", () -> MethodMatcher.create()
                .paramTypes("android.content.Context", "boolean", "boolean"));
        Method factory = null;
        Method addItem = null;
        for (Method m : factories) {
            if (!Modifier.isStatic(m.getModifiers())) continue;
            Class<?> ret = m.getReturnType();
            if (ret == void.class || ret.isPrimitive() || ret.getName().startsWith("java.") || ret.getName().startsWith("android.")) continue;
            Method candidateAdd = findAddMethod(ret, item);
            if (candidateAdd != null) {
                factory = m;
                addItem = candidateAdd;
                break;
            }
        }
        // Fallback for stock 13.8.0 if factory was inlined differently.
        if (factory == null) {
            Class<?> group = Class.forName("jb.i", false, loader);
            Class<?> list = Class.forName("hb.i", false, loader);
            addItem = findAddMethod(group, item);
            for (Method m : list.getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if (m.getReturnType() == group && p.length == 3 && p[0] == Context.class && p[1] == boolean.class && p[2] == boolean.class) {
                    factory = m;
                    break;
                }
            }
        }
        if (factory == null || addItem == null) throw new NoSuchMethodException("Video toolbox quick functions factory not found");
        addItem.setAccessible(true);
        final Method add = addItem;
        hooks.install(factory, chain -> {
            Object result = chain.proceed();
            if (result != null && chain.getArg(0) instanceof Context ctx) {
                try {
                    int title = ctx.getResources().getIdentifier("vb_settings", "string", "com.miui.securitycenter");
                    if (addSleepLock) {
                        Object sleep = make.newInstance(title, 0, keepOpenType);
                        Object lock = make.newInstance(title, 0, lockType);
                        OURS.put(sleep, SLEEP);
                        OURS.put(lock, LOCK);
                        add.invoke(result, sleep);
                        add.invoke(result, lock);
                    }
                    if (addHeadsUp) {
                        Object hu = make.newInstance(title, 0, keepOpenType);
                        OURS.put(hu, HEADS_UP);
                        add.invoke(result, hu);
                    }
                } catch (Throwable failure) {
                    hooks.error("video toolbox quick functions add failed", failure);
                }
            }
            return result;
        });
        hooks.deoptimize(factory);
        for (Method caller : factory.getDeclaringClass().getDeclaredMethods()) {
            if (!Modifier.isAbstract(caller.getModifiers()) && !caller.equals(factory)) {
                hooks.deoptimize(caller);
            }
        }

        // Bind cell: void (int, View) on item class.
        Method bindMethod = null;
        for (Method m : item.getDeclaredMethods()) {
            Class<?>[] p = m.getParameterTypes();
            if (m.getReturnType() == void.class && p.length == 2 && p[0] == int.class && p[1] == View.class) {
                bindMethod = m;
                break;
            }
        }
        if (bindMethod == null) throw new NoSuchMethodException("Video toolbox item bind(int, View) not found");
        hooks.install(bindMethod, chain -> {
            Integer which = OURS.get(chain.getThisObject());
            if (which == null) return chain.proceed();
            bind((View) chain.getArg(1), which);
            return null;
        });
        hooks.deoptimize(bindMethod);

        Method onClickMethod = item.getDeclaredMethod("onClick", View.class);
        hooks.install(onClickMethod, chain -> {
            Integer which = OURS.get(chain.getThisObject());
            if (which == null) return chain.proceed();
            if (!(chain.getArg(0) instanceof View view) || view.getContext() == null) return null;
            Context ctx = view.getContext();
            if (which == SLEEP) {
                sleep(ctx);
            } else if (which == LOCK) {
                lock(ctx);
            } else if (which == HEADS_UP) {
                int mode = KashiSecurityHooks.cycleVideoHeadsUpMode(ctx);
                Toast.makeText(ctx, KashiSecurityHooks.videoHeadsUpModeLabel(mode), Toast.LENGTH_SHORT).show();
            }
            bind(view, which);
            return null;
        });
        hooks.deoptimize(onClickMethod);

        // Availability / enabled boolean() methods on item class: ours are always enabled (true) and not special-disabled (false).
        // Resolve strictly structurally (superclass override -> true; subclass-only boolean() -> false)
        // with zero hardcoded R8 single-letter method names.
        Class<?> itemSuper = item.getSuperclass();
        for (Method m : item.getDeclaredMethods()) {
            if (m.getReturnType() != boolean.class || m.getParameterCount() != 0
                    || Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) continue;
            boolean overridesSuper = false;
            if (itemSuper != null && itemSuper != Object.class) {
                try {
                    itemSuper.getDeclaredMethod(m.getName());
                    overridesSuper = true;
                } catch (NoSuchMethodException ignored) { }
            }
            final boolean answer = overridesSuper;
            hooks.install(m, chain -> {
                if (OURS.get(chain.getThisObject()) == null) return chain.proceed();
                return answer;
            });
            hooks.deoptimize(m);
        }
    }

    private static Object pickNonClosingEnum(Object[] constants) {
        for (String preferred : new String[]{"SETTINGS", "PRIVACY", "VISUAL", "LIGHT", "FACE"}) {
            for (Object c : constants) {
                if (c instanceof Enum<?> e && preferred.equals(e.name())) return c;
            }
        }
        return constants[0];
    }

    private static Method findAddMethod(Class<?> groupClass, Class<?> itemClass) {
        for (Method m : groupClass.getDeclaredMethods()) {
            if (m.getParameterCount() == 1 && m.getReturnType() == void.class
                    && m.getParameterTypes()[0].isAssignableFrom(itemClass)
                    && m.getParameterTypes()[0] != Object.class) {
                return m;
            }
        }
        return null;
    }

    /** 0:Sleep, 1:off, 2:pauses in %d min, 3:pauses at end, 4:no length, 5:Touch lock, 6:locked, 7:unlocked, 8:No heads-up, 9:End short, 10:Always short. */
    static String[] wordsForLang(String lang) {
        switch (lang == null ? "" : lang) {
            case "tr": return new String[] {"Uyku zamanlayıcısı", "Uyku zamanlayıcısı kapalı", "Video %d dk sonra durur", "Video bu bölüm bitince durur", "Video süresi bilinmiyor, zamanlayıcı kapalı", "Dokunma kilidi", "Dokunma kilitlendi. Açmak için kilide basılı tutun", "Dokunma kilidi açıldı", "Uyarı engeli", "Bitişte", "Her zaman"};
            case "ru": return new String[] {"Таймер сна", "Таймер сна выключен", "Видео остановится через %d мин", "Видео остановится в конце", "Длина видео неизвестна, таймер выключен", "Блокировка касаний", "Касания заблокированы. Удерживайте замок, чтобы снять", "Блокировка снята", "Без баннеров", "В конце", "Всегда"};
            case "es": return new String[] {"Temporizador", "Temporizador apagado", "El vídeo se pausa en %d min", "El vídeo se pausa al terminar", "Duración desconocida, temporizador apagado", "Bloqueo táctil", "Toques bloqueados. Mantén el candado para desbloquear", "Toques desbloqueados", "Sin banners", "Al final", "Siempre"};
            case "zh": return new String[] {"睡眠定时", "睡眠定时已关闭", "视频将在 %d 分钟后暂停", "本视频结束后暂停", "无法获取视频时长，定时已关闭", "触摸锁", "已锁定触摸，长按锁图标解锁", "已解锁触摸", "屏蔽通知", "播完暂停", "始终屏蔽"};
            default: return new String[] {"Sleep timer", "Sleep timer off", "Video pauses in %d min", "Video pauses when this one ends", "No video length to wait for, sleep timer off", "Touch lock", "Touch locked. Hold the lock icon to unlock", "Touch unlocked", "No heads-up", "End", "Always"};
        }
    }

    private static String[] words() {
        return wordsForLang(java.util.Locale.getDefault().getLanguage());
    }

    private static void bind(View cell, int which) {
        if (cell == null) return;
        try {
            // Cancel any recycled SRS_PREMIUM_SOUND async state callback stored on this cell.
            Object pending = cell.getTag(33554432);
            if (pending instanceof Runnable r) {
                cell.removeCallbacks(r);
                cell.setTag(33554432, null);
            }
            Object holder = cell.getTag();
            if (holder == null) return;
            String[] w = words();
            boolean on;
            String label;
            if (which == SLEEP) {
                on = sleepStep != 0;
                label = sleepStep == 0 ? w[0] : MINUTES[sleepStep] > 0
                        ? String.format(java.util.Locale.getDefault(), "%d'", Math.max(1, (sleepAt - SystemClock.uptimeMillis()) / 60_000 + 1)) : w[9];
            } else if (which == LOCK) {
                on = lockView != null;
                label = w[5];
            } else {
                int mode = KashiSecurityHooks.videoHeadsUpMode(cell.getContext());
                on = mode != KashiSecurityHooks.MODE_OFF;
                label = mode == KashiSecurityHooks.MODE_ALWAYS ? w[10] : w[8];
            }
            for (Class<?> cur = holder.getClass(); cur != null && cur != Object.class; cur = cur.getSuperclass()) {
                for (Field f : cur.getDeclaredFields()) {
                    if (Modifier.isStatic(f.getModifiers())) continue;
                    f.setAccessible(true);
                    Object v = f.get(holder);
                    if (v instanceof TextView tv) {
                        // Skip & hide the recycled DYNAMIC_FPS floating badge TextView (R.id.title_float).
                        if (isFloatingBadge(tv)) {
                            tv.setVisibility(View.GONE);
                        } else {
                            tv.setVisibility(View.VISIBLE);
                            tv.setText(label);
                            tv.setSelected(on);
                            tv.setEnabled(true);
                        }
                    }
                    if (v instanceof ImageView iv) {
                        // Apply dim alpha inside Glyph (never iv.setAlpha) so recycled stock cells keep full 1.0 alpha.
                        iv.setImageDrawable(new Glyph(which, on ? 255 : 191));
                        iv.setSelected(on);
                        iv.setEnabled(true);
                    }
                }
            }
            cell.setEnabled(true);
        } catch (Throwable ignored) { }
    }

    private static boolean isFloatingBadge(TextView tv) {
        int id = tv.getId();
        if (id == View.NO_ID) return false;
        try {
            return "title_float".equals(tv.getResources().getResourceEntryName(id));
        } catch (Throwable ignored) {
            return false;
        }
    }

    // --- Sleep timer --------------------------------------------------------------------------

    private static Handler mainHandler() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    private static void sleep(Context context) {
        String[] w = words();
        Handler main = mainHandler();
        main.removeCallbacks(PAUSE);
        sleepStep = (sleepStep + 1) % MINUTES.length;
        int minutes = MINUTES[sleepStep];
        if (minutes == 0) {
            Toast.makeText(context, w[1], Toast.LENGTH_SHORT).show();
            return;
        }
        long delay;
        if (minutes > 0) {
            delay = minutes * 60_000L;
            Toast.makeText(context, String.format(java.util.Locale.getDefault(), w[2], minutes), Toast.LENGTH_SHORT).show();
        } else {
            delay = remaining(context);
            if (delay <= 0) {
                sleepStep = 0;
                Toast.makeText(context, w[4], Toast.LENGTH_SHORT).show();
                return;
            }
            Toast.makeText(context, w[3], Toast.LENGTH_SHORT).show();
        }
        // Align sleepAt with Handler's uptimeMillis clock so countdown display and pause never drift.
        sleepAt = SystemClock.uptimeMillis() + delay;
        main.postAtTime(PAUSE, sleepAt);
    }

    /** Time left in the video playing now, from its media session. */
    private static long remaining(Context context) {
        try {
            MediaSessionManager msm = context.getSystemService(MediaSessionManager.class);
            if (msm == null) return -1;
            java.util.List<MediaController> sessions = msm.getActiveSessions(null);
            if (sessions == null) return -1;
            for (MediaController c : sessions) {
                PlaybackState s = c.getPlaybackState();
                MediaMetadata m = c.getMetadata();
                if (s == null || m == null || s.getState() != PlaybackState.STATE_PLAYING) continue;
                long duration = m.getLong(MediaMetadata.METADATA_KEY_DURATION);
                long left = computeRemainingVideoMs(
                        duration, s.getPosition(), s.getLastPositionUpdateTime(),
                        s.getPlaybackSpeed(), SystemClock.elapsedRealtime());
                if (left > 0) return left;
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    /** Computes remaining playback ms, guarding against unset update timestamps or non-positive speeds. */
    static long computeRemainingVideoMs(long durationMs, long basePosMs, long lastUpdateMs,
                                        float playbackSpeed, long nowElapsedMs) {
        if (durationMs <= 0) return -1;
        long pos = Math.max(0L, basePosMs);
        if (lastUpdateMs > 0 && nowElapsedMs > lastUpdateMs && playbackSpeed > 0f && Float.isFinite(playbackSpeed)) {
            pos += (long) ((nowElapsedMs - lastUpdateMs) * playbackSpeed);
        }
        if (pos >= durationMs) return -1;
        return Math.max(1000L, durationMs - pos - 1500L);
    }

    private static void pause() {
        sleepStep = 0;
        try {
            Context context = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
            if (context == null) return;
            AudioManager audio = context.getSystemService(AudioManager.class);
            if (audio == null) return;
            long now = SystemClock.uptimeMillis();
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_DOWN, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
            audio.dispatchMediaKeyEvent(new KeyEvent(now, now, KeyEvent.ACTION_UP, KeyEvent.KEYCODE_MEDIA_PAUSE, 0));
        } catch (Throwable t) {
            android.util.Log.w("XSecurity", "sleep timer pause", t);
        }
    }

    // --- Touch lock ---------------------------------------------------------------------------

    private static void lock(Context context) {
        String[] w = words();
        if (lockView != null) { unlock(context); return; }
        Context app = context.getApplicationContext();
        if (app == null) app = context;
        WindowManager wm = app.getSystemService(WindowManager.class);
        if (wm == null) return;
        Context finalApp = app;
        float dp = app.getResources().getDisplayMetrics().density;
        FrameLayout shield = new FrameLayout(app);
        shield.setOnTouchListener((v, e) -> true); // swallow every touch
        ImageView icon = new ImageView(app);
        icon.setImageDrawable(new Glyph(LOCK));
        int size = (int) (48 * dp);
        int pad = (int) (10 * dp);
        icon.setPadding(pad, pad, pad, pad);
        android.graphics.drawable.GradientDrawable bg = new android.graphics.drawable.GradientDrawable();
        bg.setColor(0x66000000);
        bg.setCornerRadius(size / 2f);
        icon.setBackground(bg);
        FrameLayout.LayoutParams lp = new FrameLayout.LayoutParams(size, size, Gravity.CENTER_VERTICAL | Gravity.END);
        lp.setMarginEnd((int) (24 * dp));
        shield.addView(icon, lp);
        Runnable release = () -> unlock(finalApp);
        Handler main = mainHandler();
        icon.setOnTouchListener((v, e) -> {
            int action = e.getActionMasked();
            if (action == MotionEvent.ACTION_DOWN) {
                v.setAlpha(0.5f);
                main.removeCallbacks(release);
                main.postDelayed(release, 1000);
            } else if (action == MotionEvent.ACTION_UP || action == MotionEvent.ACTION_CANCEL) {
                v.setAlpha(1f);
                main.removeCallbacks(release);
            }
            return true;
        });
        WindowManager.LayoutParams params = new WindowManager.LayoutParams(
                WindowManager.LayoutParams.MATCH_PARENT, WindowManager.LayoutParams.MATCH_PARENT,
                WindowManager.LayoutParams.TYPE_APPLICATION_OVERLAY,
                WindowManager.LayoutParams.FLAG_NOT_FOCUSABLE | WindowManager.LayoutParams.FLAG_LAYOUT_IN_SCREEN,
                PixelFormat.TRANSLUCENT);
        params.layoutInDisplayCutoutMode = WindowManager.LayoutParams.LAYOUT_IN_DISPLAY_CUTOUT_MODE_ALWAYS;
        try {
            wm.addView(shield, params);
            lockView = shield;
            activeRelease = release;
            Toast.makeText(app, w[6], Toast.LENGTH_LONG).show();
        } catch (Throwable t) {
            android.util.Log.w("XSecurity", "touch lock overlay failed", t);
        }
    }

    private static void unlock(Context context) {
        Runnable release = activeRelease;
        if (release != null) {
            mainHandler().removeCallbacks(release);
            activeRelease = null;
        }
        View view = lockView;
        lockView = null;
        if (view == null) return;
        try {
            Context app = context.getApplicationContext();
            WindowManager wm = (app != null ? app : context).getSystemService(WindowManager.class);
            if (wm != null) wm.removeView(view);
        } catch (Throwable ignored) { }
        Toast.makeText(context, words()[7], Toast.LENGTH_SHORT).show();
    }

    /** Moon (sleep), padlock (touch lock), or crossed bell (no heads-up), in white like toolbox icons. */
    private static final class Glyph extends Drawable {
        private final int kind;
        private final Paint paint = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final Paint cut = new Paint(Paint.ANTI_ALIAS_FLAG);
        private final RectF workRect = new RectF();

        Glyph(int kind) {
            this(kind, 255);
        }

        Glyph(int kind, int alpha) {
            this.kind = kind;
            paint.setColor((Math.max(0, Math.min(255, alpha)) << 24) | 0x00FFFFFF);
            paint.setStrokeCap(Paint.Cap.ROUND);
            cut.setXfermode(new android.graphics.PorterDuffXfermode(android.graphics.PorterDuff.Mode.CLEAR));
        }

        @Override public void draw(Canvas canvas) {
            float w = getBounds().width(), h = getBounds().height(), s = Math.min(w, h);
            if (s <= 0) return;
            float l = getBounds().left + (w - s) / 2, t = getBounds().top + (h - s) / 2;
            if (kind == LOCK) {
                paint.setStyle(Paint.Style.FILL);
                workRect.set(l + s * 0.22f, t + s * 0.45f, l + s * 0.78f, t + s * 0.88f);
                canvas.drawRoundRect(workRect, s * 0.08f, s * 0.08f, paint);
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(s * 0.09f);
                workRect.set(l + s * 0.32f, t + s * 0.15f, l + s * 0.68f, t + s * 0.6f);
                canvas.drawArc(workRect, 180, 180, false, paint);
            } else if (kind == HEADS_UP) {
                paint.setStyle(Paint.Style.STROKE);
                paint.setStrokeWidth(s * 0.08f);
                workRect.set(l + s * 0.24f, t + s * 0.20f, l + s * 0.76f, t + s * 0.74f);
                canvas.drawArc(workRect, 180, 180, false, paint);
                canvas.drawLine(l + s * 0.24f, t + s * 0.47f, l + s * 0.20f, t + s * 0.70f, paint);
                canvas.drawLine(l + s * 0.76f, t + s * 0.47f, l + s * 0.80f, t + s * 0.70f, paint);
                canvas.drawLine(l + s * 0.18f, t + s * 0.70f, l + s * 0.82f, t + s * 0.70f, paint);
                canvas.drawCircle(l + s * 0.50f, t + s * 0.81f, s * 0.055f, paint);
                // Diagonal slash across bell
                canvas.drawLine(l + s * 0.18f, t + s * 0.18f, l + s * 0.82f, t + s * 0.82f, paint);
            } else {
                paint.setStyle(Paint.Style.FILL);
                int save = canvas.saveLayer(l, t, l + s, t + s, null);
                canvas.drawCircle(l + s * 0.5f, t + s * 0.5f, s * 0.32f, paint);
                canvas.drawCircle(l + s * 0.65f, t + s * 0.38f, s * 0.27f, cut);
                canvas.restoreToCount(save);
            }
        }

        @Override public void setAlpha(int alpha) { paint.setAlpha(alpha); }
        @Override public void setColorFilter(ColorFilter filter) { paint.setColorFilter(filter); }
        @Override public int getOpacity() { return PixelFormat.TRANSLUCENT; }
    }
}

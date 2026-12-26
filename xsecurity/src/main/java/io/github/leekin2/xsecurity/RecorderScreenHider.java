package io.github.leekin2.xsecurity;

import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.media.projection.MediaProjectionManager;
import android.os.Handler;
import android.os.Looper;
import android.view.View;
import android.view.WindowManager;
import java.lang.reflect.Method;
import java.util.HashSet;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Hides System UI's status bar and/or notification windows, the Super Island included, from screen
 * recordings while Xiaomi Screen Recorder is actively capturing. Runs inside com.android.systemui
 * and installs nothing when both switches are off.
 */
final class RecorderScreenHider {
    private static final String STATUS_BAR_VIEW = "com.android.systemui.statusbar.window.StatusBarWindowView";
    private static final String SHADE_VIEW = "com.android.systemui.shade.NotificationShadeWindowView";
    private static final String PERMISSION_CAPTURE = "android.permission.CAPTURE_VIDEO_OUTPUT";

    private final Hooks hooks;
    private final ClassLoader loader;
    private final Handler main = new Handler(Looper.getMainLooper());
    /** Window root to whether its surface callback is attached. */
    private final WeakHashMap<View, Boolean> trackedViews = new WeakHashMap<>();
    private final AtomicBoolean receiverRegistered = new AtomicBoolean(false);
    private final AtomicBoolean errorLogged = new AtomicBoolean(false);

    private volatile Context appContext;
    private volatile Method getActiveProjectionInfo;
    private volatile boolean projectionLookupDone;
    private Runnable scheduledTask;
    private StateMachine stateMachine;

    /** Pure-Java state machine for verify / hide / poll / restore lifecycle (unit tested). */
    static final class StateMachine {
        static final int MAX_VERIFY_ATTEMPTS = 5;
        static final long VERIFY_INTERVAL_MS = 300L;
        static final long POLL_INTERVAL_MS = 2_000L;

        interface Host {
            boolean isApiAvailable();
            boolean isRecorderProjectionActive();
            void applyHidden(boolean hidden);
            void schedule(long delayMs, Runnable task);
            void cancelScheduled();
        }

        private enum State { IDLE, VERIFYING, HIDDEN }

        private final Host host;
        private State state = State.IDLE;
        private int attempts;

        StateMachine(Host host) {
            this.host = host;
        }

        boolean isHidden() {
            return state == State.HIDDEN;
        }

        void onBroadcast(boolean recording) {
            if (!recording) {
                restoreIfNeeded();
                return;
            }
            if (!host.isApiAvailable()) {
                return;
            }
            if (state == State.HIDDEN) {
                if (!host.isRecorderProjectionActive()) {
                    restoreIfNeeded();
                }
                return;
            }
            host.cancelScheduled();
            state = State.VERIFYING;
            attempts = 0;
            verifyStep();
        }

        private void verifyStep() {
            if (state != State.VERIFYING) return;
            attempts++;
            if (host.isRecorderProjectionActive()) {
                state = State.HIDDEN;
                attempts = 0;
                host.applyHidden(true);
                host.schedule(POLL_INTERVAL_MS, this::pollStep);
                return;
            }
            if (attempts < MAX_VERIFY_ATTEMPTS) {
                host.schedule(VERIFY_INTERVAL_MS, this::verifyStep);
            } else {
                state = State.IDLE;
                attempts = 0;
            }
        }

        private void pollStep() {
            if (state != State.HIDDEN) return;
            if (host.isRecorderProjectionActive()) {
                host.schedule(POLL_INTERVAL_MS, this::pollStep);
            } else {
                restoreIfNeeded();
            }
        }

        private void restoreIfNeeded() {
            host.cancelScheduled();
            boolean wasHidden = (state == State.HIDDEN);
            state = State.IDLE;
            attempts = 0;
            if (wasHidden) {
                host.applyHidden(false);
            }
        }
    }

    RecorderScreenHider(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    void install() {
        boolean hideStatusBar = Features.enabled(Features.REC_HIDE_STATUS_BAR);
        boolean hideNotif = Features.enabled(Features.REC_HIDE_NOTIFICATIONS);
        if (!hideStatusBar && !hideNotif) return;

        stateMachine = new StateMachine(new StateMachine.Host() {
            @Override public boolean isApiAvailable() {
                return CaptureHidden.isAvailable();
            }
            @Override public boolean isRecorderProjectionActive() {
                return isScreenRecorderCapturing();
            }
            @Override public void applyHidden(boolean hidden) {
                applyToTrackedViews(hidden);
            }
            @Override public void schedule(long delayMs, Runnable task) {
                cancelScheduled();
                scheduledTask = () -> {
                    scheduledTask = null;
                    try { task.run(); } catch (Throwable t) { logOnce("RecorderScreenHider timer error", t); }
                };
                main.postDelayed(scheduledTask, delayMs);
            }
            @Override public void cancelScheduled() {
                if (scheduledTask != null) {
                    main.removeCallbacks(scheduledTask);
                    scheduledTask = null;
                }
            }
        });

        int installed = 0;
        if (hideStatusBar) installed += hookWindowAttach(STATUS_BAR_VIEW);
        if (hideNotif) installed += hookWindowAttach(SHADE_VIEW);
        installed += hookAddedWindows(windowTitles(hideStatusBar, hideNotif));

        if (installed > 0) {
            hooks.info("RecorderScreenHider ready (statusBar=" + hideStatusBar
                    + ", notifications=" + hideNotif + ", hooks=" + installed + ")");
        }
    }

    private int hookWindowAttach(String className) {
        try {
            Class<?> cls = Class.forName(className, false, loader);
            Method onAttach = findDeclaredOrInherited(cls, "onAttachedToWindow");
            if (onAttach == null) {
                hooks.info("RecorderScreenHider: onAttachedToWindow missing on " + className);
                return 0;
            }
            hooks.install(onAttach, chain -> {
                Object res = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self instanceof View view && cls.isInstance(view)) {
                        onWindowAttached(view);
                    }
                } catch (Throwable t) {
                    logOnce("RecorderScreenHider attach error", t);
                }
                return res;
            });
            return 1;
        } catch (Throwable t) {
            hooks.info("RecorderScreenHider: " + className + " unavailable (" + t.getClass().getSimpleName() + ")");
            return 0;
        }
    }

    /** Titles of the windows System UI and its plugin open next to the status bar and the shade. */
    static Set<String> windowTitles(boolean statusBar, boolean notifications) {
        Set<String> titles = new HashSet<>();
        if (statusBar || notifications) {
            // The island and the focus notification sit on the status bar and show notifications.
            titles.add("DynamicIslandWindow");
            titles.add("system_ui_focus_notification_decor_window");
        }
        if (statusBar) titles.add("FlaresView"); // privacy dot over full-screen apps
        if (notifications) titles.add("NotificationModalWindowManager"); // long-pressed notification
        return titles;
    }

    private int hookAddedWindows(Set<String> titles) {
        try {
            Method add = null;
            for (Method m : Class.forName("android.view.WindowManagerGlobal").getDeclaredMethods()) {
                Class<?>[] p = m.getParameterTypes();
                if ("addView".equals(m.getName()) && p.length >= 2 && p[0] == View.class) add = m;
            }
            if (add == null) {
                hooks.info("RecorderScreenHider: WindowManagerGlobal.addView missing");
                return 0;
            }
            add.setAccessible(true);
            hooks.install(add, chain -> {
                Object res = chain.proceed();
                try {
                    if (chain.getArg(0) instanceof View view
                            && chain.getArg(1) instanceof WindowManager.LayoutParams lp
                            && titles.contains(String.valueOf(lp.getTitle()))) {
                        whenAttached(view);
                    }
                } catch (Throwable t) {
                    logOnce("RecorderScreenHider window error", t);
                }
                return res;
            });
            return 1;
        } catch (Throwable t) {
            hooks.info("RecorderScreenHider: added windows unavailable (" + t.getClass().getSimpleName() + ")");
            return 0;
        }
    }

    /** A new window gets its ViewRootImpl with the first traversal, not when addView returns. */
    private void whenAttached(View view) {
        if (view.isAttachedToWindow()) {
            onWindowAttached(view);
            return;
        }
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override public void onViewAttachedToWindow(View v) {
                try {
                    v.removeOnAttachStateChangeListener(this);
                    onWindowAttached(v);
                } catch (Throwable t) {
                    logOnce("RecorderScreenHider window error", t);
                }
            }
            @Override public void onViewDetachedFromWindow(View v) { }
        });
    }

    private void onWindowAttached(View view) {
        Context ctx = view.getContext();
        if (ctx != null && appContext == null) {
            appContext = ctx.getApplicationContext();
        }
        registerReceiverOnce();
        // Every attach brings a new ViewRootImpl, so the callback is added each time.
        boolean attached = CaptureHidden.attachCallback(view, this::hiding, null) != null;
        synchronized (trackedViews) {
            trackedViews.put(view, attached);
        }
        if (hiding()) CaptureHidden.setHidden(view, true);
    }

    private boolean hiding() {
        return stateMachine != null && stateMachine.isHidden();
    }

    private void registerReceiverOnce() {
        Context ctx = appContext;
        if (ctx == null || !receiverRegistered.compareAndSet(false, true)) return;
        try {
            BroadcastReceiver receiver = new BroadcastReceiver() {
                @Override
                public void onReceive(Context context, Intent intent) {
                    try {
                        if (intent == null || !RecorderHooks.ACTION_STATE.equals(intent.getAction())) return;
                        boolean recording = intent.getBooleanExtra(RecorderHooks.EXTRA_RECORDING, false);
                        if (stateMachine != null) {
                            stateMachine.onBroadcast(recording);
                        }
                    } catch (Throwable t) {
                        logOnce("RecorderScreenHider broadcast error", t);
                    }
                }
            };
            IntentFilter filter = new IntentFilter(RecorderHooks.ACTION_STATE);
            ctx.registerReceiver(receiver, filter, PERMISSION_CAPTURE, main, Context.RECEIVER_EXPORTED);
        } catch (Throwable t) {
            receiverRegistered.set(false);
            logOnce("RecorderScreenHider receiver registration failed", t);
        }
    }

    private void applyToTrackedViews(boolean hidden) {
        synchronized (trackedViews) {
            for (Map.Entry<View, Boolean> entry : trackedViews.entrySet()) {
                View v = entry.getKey();
                if (v == null) continue;
                try {
                    if (hidden && !entry.getValue()) {
                        entry.setValue(CaptureHidden.attachCallback(v, this::hiding, null) != null);
                    }
                    CaptureHidden.setHidden(v, hidden);
                } catch (Throwable ignored) { }
            }
        }
    }

    private boolean isScreenRecorderCapturing() {
        Context ctx = appContext;
        if (ctx == null) return false;
        try {
            MediaProjectionManager mpm = ctx.getSystemService(MediaProjectionManager.class);
            if (mpm == null) return false;
            if (!projectionLookupDone) {
                try {
                    Method m = MediaProjectionManager.class.getMethod("getActiveProjectionInfo");
                    m.setAccessible(true);
                    getActiveProjectionInfo = m;
                } catch (Throwable ignored) {
                    getActiveProjectionInfo = null;
                } finally {
                    projectionLookupDone = true;
                }
            }
            Method m = getActiveProjectionInfo;
            if (m == null) return false;
            Object info = m.invoke(mpm);
            if (info == null) return false;
            Object pkg = info.getClass().getMethod("getPackageName").invoke(info);
            return RecorderHooks.RECORDER_PKG.equals(pkg);
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static Method findDeclaredOrInherited(Class<?> cls, String name) {
        Class<?> cur = cls;
        while (cur != null && cur != Object.class) {
            try {
                Method m = cur.getDeclaredMethod(name);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
                cur = cur.getSuperclass();
            }
        }
        return null;
    }

    private void logOnce(String msg, Throwable t) {
        if (errorLogged.compareAndSet(false, true)) {
            hooks.error(msg, t);
        }
    }
}

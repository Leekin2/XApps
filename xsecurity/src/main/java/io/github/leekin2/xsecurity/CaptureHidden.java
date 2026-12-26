package io.github.leekin2.xsecurity;

import android.os.Handler;
import android.view.SurfaceControl;
import android.view.View;
import java.lang.reflect.Method;
import java.lang.reflect.Proxy;
import java.util.Collections;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.concurrent.atomic.AtomicBoolean;
import java.util.function.BooleanSupplier;

/**
 * Hides a window's SurfaceControl from screen capture / screenshots via SurfaceControl.Transaction
 * .setSkipScreenshot(SurfaceControl, boolean) and re-applies the flag across surface recreations.
 */
final class CaptureHidden {
    private static final long PANEL_RETRY_INTERVAL_MS = 25L;
    private static final long PANEL_RETRY_TIMEOUT_MS = 500L;

    private static final AtomicBoolean INITIALIZED = new AtomicBoolean(false);
    private static final AtomicBoolean LOGGED_UNAVAILABLE = new AtomicBoolean(false);

    /**
     * Windows whose layer still carries the flag. A closed notification shade has no surface here to
     * clear, yet the system shows the same layer again later: it is cleared as soon as it returns.
     */
    private static final Set<View> FLAGGED =
            Collections.synchronizedSet(Collections.newSetFromMap(new WeakHashMap<>()));

    private static volatile Method getViewRootImplMethod;
    private static volatile Method getSurfaceControlMethod;
    private static volatile Method setSkipScreenshotMethod;
    private static volatile Method addSurfaceCallbackMethod;
    private static volatile Method removeSurfaceCallbackMethod;
    private static volatile Class<?> surfaceCallbackClass;

    private CaptureHidden() { }

    private static void ensureResolved() {
        if (INITIALIZED.get()) return;
        synchronized (CaptureHidden.class) {
            if (INITIALIZED.get()) return;
            try {
                Method vriMethod = View.class.getMethod("getViewRootImpl");
                vriMethod.setAccessible(true);
                Class<?> vriCls = vriMethod.getReturnType();
                Method scMethod = vriCls.getMethod("getSurfaceControl");
                scMethod.setAccessible(true);
                Method skipMethod = SurfaceControl.Transaction.class
                        .getDeclaredMethod("setSkipScreenshot", SurfaceControl.class, boolean.class);
                skipMethod.setAccessible(true);

                getViewRootImplMethod = vriMethod;
                getSurfaceControlMethod = scMethod;
                setSkipScreenshotMethod = skipMethod;

                try {
                    Class<?> cbCls = Class.forName("android.view.ViewRootImpl$SurfaceChangedCallback",
                            false, vriCls.getClassLoader());
                    Method addCb = vriCls.getMethod("addSurfaceChangedCallback", cbCls);
                    addCb.setAccessible(true);
                    Method remCb = null;
                    try {
                        remCb = vriCls.getMethod("removeSurfaceChangedCallback", cbCls);
                        remCb.setAccessible(true);
                    } catch (Throwable ignored) { }
                    surfaceCallbackClass = cbCls;
                    addSurfaceCallbackMethod = addCb;
                    removeSurfaceCallbackMethod = remCb;
                } catch (Throwable ignored) { }
            } catch (Throwable ignored) {
                getViewRootImplMethod = null;
                getSurfaceControlMethod = null;
                setSkipScreenshotMethod = null;
            } finally {
                INITIALIZED.set(true);
            }
        }
    }

    static boolean isAvailable() {
        ensureResolved();
        return getViewRootImplMethod != null
                && getSurfaceControlMethod != null
                && setSkipScreenshotMethod != null;
    }

    static boolean setHidden(View view, boolean hidden) {
        return applyWithTransaction(view, null, hidden);
    }

    private static boolean applyWithTransaction(View view, Object maybeTx, boolean hidden) {
        if (view == null || !isAvailable()) return false;
        try {
            Object vri = getViewRootImplMethod.invoke(view);
            if (vri == null) return false;
            Object scObj = getSurfaceControlMethod.invoke(vri);
            if (!(scObj instanceof SurfaceControl sc) || !sc.isValid()) return false;
            if (maybeTx instanceof SurfaceControl.Transaction tx) {
                setSkipScreenshotMethod.invoke(tx, sc, hidden);
            } else {
                try (SurfaceControl.Transaction tx = new SurfaceControl.Transaction()) {
                    setSkipScreenshotMethod.invoke(tx, sc, hidden);
                    tx.apply();
                }
            }
            if (hidden) FLAGGED.add(view);
            else FLAGGED.remove(view);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    /**
     * Registers a SurfaceChangedCallback on {@code view}'s ViewRootImpl so recreated or replaced
     * surfaces immediately receive the skip-screenshot flag while {@code shouldHide} is true, and
     * lose a leftover flag once it is false.
     * Returns the proxy token (or null if unavailable) for later removal via {@link #detachCallback}.
     */
    static Object attachCallback(View view, BooleanSupplier shouldHide, Runnable onApplied) {
        if (view == null || !isAvailable()) return null;
        if (surfaceCallbackClass == null || addSurfaceCallbackMethod == null) return null;
        try {
            Object vri = getViewRootImplMethod.invoke(view);
            if (vri == null) return null;
            Object proxy = Proxy.newProxyInstance(
                    surfaceCallbackClass.getClassLoader(),
                    new Class<?>[]{surfaceCallbackClass},
                    (p, method, args) -> {
                        String name = method.getName();
                        if ("equals".equals(name)) {
                            return args != null && args.length == 1 && p == args[0];
                        }
                        if ("hashCode".equals(name)) {
                            return System.identityHashCode(p);
                        }
                        if ("toString".equals(name)) {
                            return "XSecurityCaptureHiddenCallback";
                        }
                        if ("surfaceCreated".equals(name) || "surfaceReplaced".equals(name)) {
                            try {
                                boolean hide = shouldHide != null && shouldHide.getAsBoolean();
                                if (hide || FLAGGED.contains(view)) {
                                    Object tx = (args != null && args.length > 0) ? args[0] : null;
                                    boolean ok = applyWithTransaction(view, tx, hide);
                                    if (ok && hide && onApplied != null) onApplied.run();
                                }
                            } catch (Throwable ignored) { }
                        }
                        return null;
                    });
            addSurfaceCallbackMethod.invoke(vri, proxy);
            return proxy;
        } catch (Throwable ignored) {
            return null;
        }
    }

    static void detachCallback(View view, Object token) {
        if (view == null || token == null || removeSurfaceCallbackMethod == null || getViewRootImplMethod == null) {
            return;
        }
        try {
            Object vri = getViewRootImplMethod.invoke(view);
            if (vri != null) {
                removeSurfaceCallbackMethod.invoke(vri, token);
            }
        } catch (Throwable ignored) { }
    }

    /**
     * Keeps a newly added overlay view invisible (alpha 0) until setSkipScreenshot(true) is applied
     * and a surface-change callback is attached, falling back to visible after 500 ms if the API is
     * absent or the surface does not become ready in time.
     */
    static Handle hidePanelWhenReady(View view, Handler main, Hooks hooks) {
        Handle handle = new Handle(view, main);
        if (view == null || main == null) return handle;
        try {
            view.setAlpha(0f);
            if (!isAvailable()) {
                if (LOGGED_UNAVAILABLE.compareAndSet(false, true) && hooks != null) {
                    hooks.info("CaptureHidden: setSkipScreenshot API unavailable; panel stays visible in capture");
                }
                view.setAlpha(1f);
                return handle;
            }
            if (setHidden(view, true)) {
                handle.callbackToken = attachCallback(view, () -> !handle.cancelled, null);
                view.setAlpha(1f);
                return handle;
            }
            final long deadline = android.os.SystemClock.uptimeMillis() + PANEL_RETRY_TIMEOUT_MS;
            final Runnable[] pollRef = new Runnable[1];
            Runnable reveal = () -> {
                if (handle.cancelled) return;
                if (pollRef[0] != null) main.removeCallbacks(pollRef[0]);
                try { view.setAlpha(1f); } catch (Throwable ignored) { }
            };
            pollRef[0] = () -> {
                if (handle.cancelled) return;
                try {
                    if (handle.callbackToken == null) {
                        handle.callbackToken = attachCallback(view, () -> !handle.cancelled, () -> main.post(reveal));
                    }
                    if (setHidden(view, true)) {
                        reveal.run();
                        return;
                    }
                    if (android.os.SystemClock.uptimeMillis() < deadline) {
                        main.postDelayed(pollRef[0], PANEL_RETRY_INTERVAL_MS);
                    } else {
                        if (LOGGED_UNAVAILABLE.compareAndSet(false, true) && hooks != null) {
                            hooks.info("CaptureHidden: timed out waiting for surface; revealing panel");
                        }
                        reveal.run();
                    }
                } catch (Throwable ignored) {
                    reveal.run();
                }
            };
            handle.pendingPoll = pollRef[0];
            main.post(pollRef[0]);
        } catch (Throwable ignored) {
            try { view.setAlpha(1f); } catch (Throwable ignored2) { }
        }
        return handle;
    }

    static final class Handle {
        private final View view;
        private final Handler main;
        volatile boolean cancelled;
        volatile Object callbackToken;
        volatile Runnable pendingPoll;

        Handle(View view, Handler main) {
            this.view = view;
            this.main = main;
        }

        void release() {
            cancelled = true;
            try {
                if (main != null && pendingPoll != null) main.removeCallbacks(pendingPoll);
            } catch (Throwable ignored) { }
            detachCallback(view, callbackToken);
            callbackToken = null;
        }
    }
}

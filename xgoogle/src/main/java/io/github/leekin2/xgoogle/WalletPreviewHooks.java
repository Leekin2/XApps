package io.github.leekin2.xgoogle;

import android.app.Activity;
import android.app.Application;
import android.app.KeyguardManager;
import android.os.Bundle;
import android.view.ViewTreeObserver;
import android.view.Window;
import java.lang.ref.WeakReference;
import java.util.concurrent.atomic.AtomicBoolean;

/** Google Wallet's tap-to-pay screen over the lock screen. */
final class WalletPreviewHooks {
    /** Waiting for the lock after "Open Wallet"; only this activity's finish is held. */
    private static volatile WeakReference<Activity> heldPreview = new WeakReference<>(null);
    private static volatile boolean unlocking;
    /** Sending Wallet's own deferred lock request. */
    private static volatile boolean requesting;
    private static final AtomicBoolean installed = new AtomicBoolean();

    private static boolean isPreview(Activity activity) {
        return activity != null && WalletPowerPolicy.isQuickDrawPreview(activity.getClass().getName(),
                activity.getIntent() == null ? null : activity.getIntent().getAction());
    }

    private static void releaseHold(Activity activity) {
        if (heldPreview.get() == activity) heldPreview = new WeakReference<>(null);
    }

    static void install(HookInstaller hooks, ClassLoader loader, String apkPath, String dataDir) {
        if (!FeatureConfig.enabled(FeaturePolicy.WALLET) || !installed.compareAndSet(false, true)) return;
        int mark = hooks.mark();
        try {
            // Wallet asks for the lock (to verify the person) as this screen starts, before it is
            // on screen; HyperOS then cancels the request and Wallet closes the screen. Never answer
            // it falsely (skipping it made Wallet treat the phone as verified and offer "Hold to
            // reader" without any check): send the real request once the screen has focus, so the
            // fingerprint/PIN prompt shows over it.
            hooks.install(KeyguardManager.class.getDeclaredMethod("requestDismissKeyguard",
                    Activity.class, KeyguardManager.KeyguardDismissCallback.class), chain -> {
                Activity activity = (Activity) chain.getArg(0);
                if (requesting || !FeatureConfig.enabled(FeaturePolicy.WALLET) || activity == null
                        || !isPreview(activity) || activity.hasWindowFocus()) return chain.proceed();
                Window window = activity.getWindow();
                if (window == null) return chain.proceed();
                KeyguardManager keyguard = (KeyguardManager) chain.getThisObject();
                if (keyguard == null) return chain.proceed();
                KeyguardManager.KeyguardDismissCallback callback = (KeyguardManager.KeyguardDismissCallback) chain.getArg(1);
                AtomicBoolean done = new AtomicBoolean();
                ViewTreeObserver.OnWindowFocusChangeListener focusListener = new ViewTreeObserver.OnWindowFocusChangeListener() {
                    @Override public void onWindowFocusChanged(boolean focused) {
                        if (!focused || !done.compareAndSet(false, true)) return;
                        Window currentWindow = activity.getWindow();
                        if (currentWindow != null) {
                            ViewTreeObserver vto = currentWindow.getDecorView().getViewTreeObserver();
                            if (vto.isAlive()) vto.removeOnWindowFocusChangeListener(this);
                        }
                        if (activity.isFinishing() || activity.isDestroyed()) return;
                        requesting = true;
                        try { keyguard.requestDismissKeyguard(activity, callback); }
                        catch (Throwable error) { hooks.error("WALLET lock request failed", error); }
                        finally { requesting = false; }
                    }
                };
                window.getDecorView().getViewTreeObserver().addOnWindowFocusChangeListener(focusListener);
                activity.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                    @Override public void onActivityCreated(Activity a, Bundle s) { }
                    @Override public void onActivityStarted(Activity a) { }
                    @Override public void onActivityResumed(Activity a) { }
                    @Override public void onActivityPaused(Activity a) { }
                    @Override public void onActivityStopped(Activity a) { }
                    @Override public void onActivitySaveInstanceState(Activity a, Bundle out) { }
                    @Override public void onActivityDestroyed(Activity a) {
                        if (a != activity) return;
                        if (done.compareAndSet(false, true)) {
                            Window currentWindow = activity.getWindow();
                            if (currentWindow != null) {
                                ViewTreeObserver vto = currentWindow.getDecorView().getViewTreeObserver();
                                if (vto.isAlive()) vto.removeOnWindowFocusChangeListener(focusListener);
                            }
                        }
                        activity.unregisterActivityLifecycleCallbacks(this);
                    }
                });
                return null;
            });
            // "Open Wallet" starts the full app and closes this screen straight away; the app then
            // waits behind the lock screen. Ask for the lock first and keep this screen open until
            // it is answered: once unlocked the app opens and the screen closes, as Wallet meant.
            hooks.install(Activity.class.getDeclaredMethod("startActivity", android.content.Intent.class, Bundle.class), chain -> {
                Activity from = (Activity) chain.getThisObject();
                android.content.Intent intent = (android.content.Intent) chain.getArg(0);
                if (unlocking || !FeatureConfig.enabled(FeaturePolicy.WALLET) || intent == null || intent.getComponent() == null
                        || !WalletPowerPolicy.WALLET_PACKAGE.equals(intent.getComponent().getPackageName())
                        || !isPreview(from)) return chain.proceed();
                KeyguardManager keyguard = from.getSystemService(KeyguardManager.class);
                if (keyguard == null || !keyguard.isDeviceLocked()) return chain.proceed();
                Bundle options = (Bundle) chain.getArg(1);
                heldPreview = new WeakReference<>(from);
                from.registerActivityLifecycleCallbacks(new Application.ActivityLifecycleCallbacks() {
                    @Override public void onActivityCreated(Activity a, Bundle s) { }
                    @Override public void onActivityStarted(Activity a) { }
                    @Override public void onActivityResumed(Activity a) { }
                    @Override public void onActivityPaused(Activity a) { }
                    @Override public void onActivityStopped(Activity a) { }
                    @Override public void onActivitySaveInstanceState(Activity a, Bundle out) { }
                    @Override public void onActivityDestroyed(Activity a) {
                        if (a != from) return;
                        releaseHold(from);
                        from.unregisterActivityLifecycleCallbacks(this);
                    }
                });
                try {
                    keyguard.requestDismissKeyguard(from, new KeyguardManager.KeyguardDismissCallback() {
                        @Override public void onDismissSucceeded() {
                            releaseHold(from);
                            if (from.isDestroyed()) return;
                            unlocking = true;
                            try { from.startActivity(intent, options); }
                            catch (Throwable error) { hooks.error("WALLET open after unlock failed", error); }
                            finally { unlocking = false; }
                            from.finishAndRemoveTask();
                        }
                        @Override public void onDismissCancelled() { releaseHold(from); }
                        @Override public void onDismissError() { releaseHold(from); }
                    });
                } catch (Throwable error) {
                    releaseHold(from);
                    throw error;
                }
                return null;
            });
            // Wallet closes the screen with finishAndRemoveTask(); hold both ways of closing it.
            for (String close : new String[]{"finish", "finishAndRemoveTask"}) {
                hooks.install(Activity.class.getDeclaredMethod(close), chain -> {
                    Activity current = (Activity) chain.getThisObject();
                    return current != null && heldPreview.get() == current && isPreview(current) ? null : chain.proceed();
                });
            }
            hooks.info("WALLET Open Wallet asks for the lock on the tap-to-pay screen");
        } catch (Throwable failure) {
            installed.set(false);
            hooks.unhookSince(mark);
            hooks.error("WALLET Open Wallet hook unavailable; original behavior retained", failure);
        }
    }
    private WalletPreviewHooks() {}
}

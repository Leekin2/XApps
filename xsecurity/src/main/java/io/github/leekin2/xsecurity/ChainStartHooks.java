package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.content.Intent;
import android.view.View;
import android.view.Window;
import android.view.WindowManager;
import android.widget.Button;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/** Optional one-time approval, limited to Xiaomi's validated app-to-app launch dialog.
 * Inspired by HyperCeiler RemoveOpenAppConfirmationPopup (AGPL-3.0), without a global TextView hook.
 */
final class ChainStartHooks {
    static boolean accepts(String action, int type, boolean restricted, boolean store) {
        return ("android.app.action.CHECK_ALLOW_START_ACTIVITY".equals(action)
                || "android.app.action.CHECK_ALLOW_START_ACTIVITY_PAD".equals(action))
                && type != 10034 && !restricted && !store;
    }

    static void install(Hooks hooks, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> activity = loader.loadClass("com.miui.wakepath.ui.ConfirmStartActivity");
        Class<?> dialog = loader.loadClass("miuix.appcompat.app.AlertDialog");
        Method created = resolveOnDialogCreated(activity, dialog);
        if (created == null) throw new NoSuchMethodException("ConfirmStartActivity dialog callback not found");
        Method button = dialog.getMethod("getButton", int.class);
        Method getDialogWindow = dialog.getMethod("getWindow");
        hooks.install(created, chain -> {
            Object result = chain.proceed(); // Xiaomi performs validation and builds the dialog first.
            if (!(chain.getThisObject() instanceof Activity owner)) return result;
            Intent intent = owner.getIntent();
            if (!Features.enabled(Features.CHAIN_START_ONCE) || intent == null
                    || !accepts(intent.getAction(), intent.getIntExtra("dialogType", -1),
                        intent.getBooleanExtra("restrictForChain", false), intent.getBooleanExtra("restrictForGetApps", false))) return result;
            Object dlg = chain.getArg(0);
            if (dlg == null) return result;
            Object view = button.invoke(dlg, 3); // Inspected Xiaomi button: Allow once.
            if (!(view instanceof Button once) || once.getId() != 3) return result;
            int label = owner.getResources().getIdentifier("button_text_once_accept", "string", owner.getPackageName());
            if (label == 0 || !owner.getString(label).contentEquals(once.getText())) return result;
            // Hide both dialog and host windows before the first frame draws so the popup never flashes.
            hideWindow(owner.getWindow());
            try {
                if (getDialogWindow.invoke(dlg) instanceof Window dw) hideWindow(dw);
            } catch (Throwable ignored) { }
            try { owner.overridePendingTransition(0, 0); } catch (Throwable ignored) { }
            if (once.isEnabled()) {
                once.performClick();
                if (!owner.isFinishing() && !owner.isDestroyed()) {
                    once.post(() -> {
                        if (Features.enabled(Features.CHAIN_START_ONCE) && !owner.isFinishing() && !owner.isDestroyed()
                                && once.isAttachedToWindow() && once.isEnabled()) {
                            once.performClick();
                        }
                    });
                }
            } else {
                once.post(() -> {
                    if (Features.enabled(Features.CHAIN_START_ONCE) && !owner.isFinishing() && !owner.isDestroyed()
                            && once.isAttachedToWindow() && once.isEnabled()) {
                        once.performClick();
                    }
                });
            }
            return result;
        });
        hooks.info("App-to-app launch: one-time approval ready");
    }

    /**
     * Resolves {@code ConfirmStartActivity}'s dialog-creation callback.
     * Tries the canonical {@code onDialogCreated(AlertDialog)} name first (CN builds), then falls
     * back to the unique non-static {@code void(AlertDialog)} method for R8-minified Global builds.
     */
    static Method resolveOnDialogCreated(Class<?> activity, Class<?> dialog) {
        if (activity == null || dialog == null) return null;
        try {
            return activity.getDeclaredMethod("onDialogCreated", dialog);
        } catch (NoSuchMethodException ignored) {
            // Fall back to unique signature resolution (0 hardcoded R8 names).
        }
        Method match = null;
        for (Method m : activity.getDeclaredMethods()) {
            int mods = m.getModifiers();
            if (Modifier.isStatic(mods) || Modifier.isAbstract(mods) || m.isSynthetic() || m.isBridge()) continue;
            if (m.getReturnType() != void.class || m.getParameterCount() != 1) continue;
            if (m.getParameterTypes()[0] == dialog) {
                if (match != null) return null; // Ambiguous
                match = m;
            }
        }
        return match;
    }

    private static void hideWindow(Window window) {
        if (window == null) return;
        try {
            window.setWindowAnimations(0);
            window.setDimAmount(0f);
            WindowManager.LayoutParams lp = window.getAttributes();
            if (lp != null) {
                lp.alpha = 0f;
                lp.dimAmount = 0f;
                window.setAttributes(lp);
            }
            View decor = window.getDecorView();
            if (decor != null) decor.setAlpha(0f);
        } catch (Throwable ignored) { }
    }

    private ChainStartHooks() { }
}

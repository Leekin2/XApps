package io.github.leekin2.xnotify;

import android.graphics.Outline;
import android.view.View;
import android.view.ViewOutlineProvider;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.Arrays;

/** Optional presentation changes for the HyperOS notification shade. */
final class ShadeOptions {
    private static final int TAG_ROUND_CLEAR_LISTENER = 0x7f0f_5ee8;
    private static final ViewOutlineProvider CIRCLE_OUTLINE = new ViewOutlineProvider() {
        @Override public void getOutline(View v, Outline outline) {
            int width = v.getWidth(), height = v.getHeight();
            int size = Math.min(width, height);
            int x = (width - size) / 2, y = (height - size) / 2;
            if (size > 0) outline.setOval(x, y, x + size, y + size);
            else outline.setEmpty();
        }
    };

    private ShadeOptions() {}

    static void roundClear(XposedInterface xposed, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> controller = Class.forName("com.android.systemui.shade.NotificationDismissViewController", false, loader);
        Field dismissView = findField(controller, "dismissView");
        Method init = controller.getDeclaredMethod("onInit");
        xposed.hook(init).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object result = chain.proceed();
            Object self = chain.getThisObject();
            Object rawView = self == null ? null : dismissView.get(self);
            if (rawView instanceof View view) {
                applyCircleOutline(view);
                if (view.getTag(TAG_ROUND_CLEAR_LISTENER) == null) {
                    view.setTag(TAG_ROUND_CLEAR_LISTENER, Boolean.TRUE);
                    view.addOnLayoutChangeListener((v, l, t, r, b, ol, ot, or, ob) -> {
                        if (v.getOutlineProvider() != CIRCLE_OUTLINE
                                || (r - l) != (or - ol) || (b - t) != (ob - ot)) {
                            applyCircleOutline(v);
                        }
                    });
                    view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
                        @Override public void onViewAttachedToWindow(View v) {
                            v.post(() -> applyCircleOutline(v));
                        }
                        @Override public void onViewDetachedFromWindow(View v) { }
                    });
                }
            }
            return result;
        });
    }

    private static void applyCircleOutline(View view) {
        if (view == null) return;
        if (view.getOutlineProvider() != CIRCLE_OUTLINE) {
            view.setOutlineProvider(CIRCLE_OUTLINE);
        }
        if (!view.getClipToOutline()) {
            view.setClipToOutline(true);
        }
        view.invalidateOutline();
    }

    private static Field findField(Class<?> type, String name) throws NoSuchFieldException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f;
            } catch (NoSuchFieldException ignored) { }
        }
        throw new NoSuchFieldException(type.getName() + "." + name);
    }

    static void carrier(XposedInterface xposed, ClassLoader loader, String label) throws ReflectiveOperationException {
        Class<?> controller = Class.forName("com.android.systemui.statusbar.policy.MiuiCarrierTextController", false, loader);
        Method changed = findMethod(controller, "onCustomCarrierChanged", String[].class);
        xposed.hook(changed).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
            Object raw = chain.getArg(0);
            if (!(raw instanceof String[] nativeNames) || nativeNames.length == 0) return chain.proceed();
            String[] names = new String[nativeNames.length];
            Arrays.fill(names, label);
            // HyperOS still decides which SIMs exist and when to show no service or emergency.
            return chain.proceed(new Object[] {names});
        });
        for (Method m : controller.getDeclaredMethods()) {
            if (!"onCustomCarrierChanged".equals(m.getName())
                    && (m.getName().contains("Carrier") || m.getName().contains("Custom"))) {
                try { xposed.deoptimize(m); } catch (Throwable ignored) { }
            }
        }
    }

    private static Method findMethod(Class<?> type, String name, Class<?>... params) throws NoSuchMethodException {
        try {
            return type.getMethod(name, params);
        } catch (NoSuchMethodException ignored) { }
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) { }
        }
        throw new NoSuchMethodException(type.getName() + "." + name);
    }
}

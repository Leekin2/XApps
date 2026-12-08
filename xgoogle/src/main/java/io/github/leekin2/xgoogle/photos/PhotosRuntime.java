package io.github.leekin2.xgoogle.photos;

import android.app.Application;
import io.github.leekin2.xgoogle.AppDexTargets;
import io.github.leekin2.xgoogle.FinalFields;
import java.lang.reflect.Field;
import java.lang.reflect.Method;

/**
 * Runtime helpers bridging hidden Android APIs and XGoogle's shared DexKit / Unsafe utilities.
 */
final class PhotosRuntime {
    private static volatile Application cachedApp;
    private static volatile Method currentApplicationMethod;

    static void captureApplication(Object candidate) {
        if (candidate instanceof Application) {
            cachedApp = (Application) candidate;
        }
    }

    static Application currentApplication() {
        Application app = cachedApp;
        if (app != null) return app;
        try {
            Method method = currentApplicationMethod;
            if (method == null) {
                Class<?> at = Class.forName("android.app.ActivityThread");
                method = at.getDeclaredMethod("currentApplication");
                method.setAccessible(true);
                currentApplicationMethod = method;
            }
            Object result = method.invoke(null);
            if (result instanceof Application) {
                cachedApp = (Application) result;
                return cachedApp;
            }
        } catch (Throwable ignored) {
        }
        return null;
    }

    static void writeStaticField(Class<?> owner, String fieldName, Object value) {
        try {
            Field field = owner.getDeclaredField(fieldName);
            FinalFields.set(field, null, value);
        } catch (Throwable ignored) {
        }
    }

    static void loadDexKit() {
        AppDexTargets.loadNative();
    }

    private PhotosRuntime() { }
}

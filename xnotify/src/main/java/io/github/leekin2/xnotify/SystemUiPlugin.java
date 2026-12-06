package io.github.leekin2.xnotify;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Xiaomi's island and focus notification code lives in the System UI plugin
 * (miui.systemui.plugin), whose class loader appears only when System UI loads it. Features
 * register here and receive each plugin class loader once.
 */
final class SystemUiPlugin {
    private static final List<Consumer<ClassLoader>> LISTENERS = new ArrayList<>();
    private static final Set<ClassLoader> SEEN = Collections.newSetFromMap(new WeakHashMap<>());
    private static boolean installed;

    private SystemUiPlugin() {
    }

    static void onLoaded(XposedInterface xposed, ClassLoader systemUi, Consumer<ClassLoader> listener) throws Exception {
        if (listener == null) return;
        List<ClassLoader> seenSnapshot;
        synchronized (SystemUiPlugin.class) {
            if (!installed) {
                Class<?> factory = Class.forName("com.android.systemui.shared.plugins.PluginInstance$PluginFactory", false, systemUi);
                Method createLoader = factory.getDeclaredMethod("createClassLoader");
                xposed.hook(createLoader).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    if (result instanceof ClassLoader loader) {
                        List<Consumer<ClassLoader>> listeners;
                        synchronized (SystemUiPlugin.class) {
                            if (!SEEN.add(loader)) return result;
                            listeners = new ArrayList<>(LISTENERS);
                        }
                        for (Consumer<ClassLoader> each : listeners) {
                            try { each.accept(loader); } catch (Throwable ignored) { }
                        }
                    }
                    return result;
                });
                installed = true;
            }
            if (!LISTENERS.contains(listener)) LISTENERS.add(listener);
            seenSnapshot = new ArrayList<>(SEEN);
        }
        // Notify outside locks to avoid lock-ordering deadlocks during plugin class loading.
        for (ClassLoader seen : seenSnapshot) {
            try { listener.accept(seen); } catch (Throwable ignored) { }
        }
    }
}

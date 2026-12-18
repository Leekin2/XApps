package io.github.leekin2.xnotify;

import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.ArrayList;
import java.util.Collections;
import java.util.ConcurrentModificationException;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;
import java.util.function.Consumer;

/**
 * Xiaomi's island and focus notification code lives in the System UI plugin
 * (miui.systemui.plugin), whose class loader appears only when System UI loads it. Features
 * register here and receive each plugin class loader once, including loaders already cached before
 * the hook attached and loaders observed via PluginInstance.loadPlugin() when ART inlines
 * createClassLoader().
 */
final class SystemUiPlugin {
    private static final List<Consumer<ClassLoader>> LISTENERS = new ArrayList<>();
    private static final Set<ClassLoader> SEEN = Collections.newSetFromMap(new WeakHashMap<>());
    private static boolean installed;

    private SystemUiPlugin() {
    }

    static void onLoaded(XposedInterface xposed, ClassLoader systemUi, Consumer<ClassLoader> listener) throws Exception {
        if (xposed == null || systemUi == null || listener == null) return;
        List<ClassLoader> seenSnapshot;
        List<ClassLoader> newlyDiscovered = new ArrayList<>();
        List<Consumer<ClassLoader>> priorListeners;
        synchronized (SystemUiPlugin.class) {
            if (!installed) {
                boolean hooked = false;
                Throwable factoryFailure = null;
                try {
                    Class<?> factory = Class.forName("com.android.systemui.shared.plugins.PluginInstance$PluginFactory", false, systemUi);
                    Method createLoader = factory.getDeclaredMethod("createClassLoader");
                    xposed.hook(createLoader).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        if (result instanceof ClassLoader loader && loader != systemUi) {
                            dispatch(loader);
                        }
                        return result;
                    });
                    // Android 16/17 ART can inline final createClassLoader() into createPlugin / createPluginContext.
                    deoptimizeByName(xposed, factory, "createPlugin", "createPluginContext");
                    hooked = true;
                } catch (Throwable t) {
                    factoryFailure = t;
                }
                // Secondary safety net if PluginFactory changed or was inlined.
                try {
                    Class<?> instance = Class.forName("com.android.systemui.shared.plugins.PluginInstance", false, systemUi);
                    Method load = instance.getDeclaredMethod("loadPlugin");
                    xposed.hook(load).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        Object result = chain.proceed();
                        try {
                            Object self = chain.getThisObject();
                            ClassLoader loader = extractPluginLoader(self);
                            if (loader != null && loader != systemUi) dispatch(loader);
                        } catch (Throwable ignored) { }
                        return result;
                    });
                    hooked = true;
                } catch (Throwable ignored) { }
                if (!hooked) {
                    if (factoryFailure instanceof Exception e) throw e;
                    throw new IllegalStateException("System UI plugin hook unavailable", factoryFailure);
                }
                installed = true;
            }
            priorListeners = new ArrayList<>(LISTENERS);
            if (!LISTENERS.contains(listener)) LISTENERS.add(listener);
            // Collect any plugin loaders MiuiSystemUI already cached before this hook installed.
            for (ClassLoader cached : collectCachedPluginLoaders(systemUi)) {
                if (SEEN.add(cached)) {
                    newlyDiscovered.add(cached);
                }
            }
            seenSnapshot = new ArrayList<>(SEEN);
        }
        // Notify outside locks to avoid lock-ordering deadlocks during plugin class loading.
        for (ClassLoader seen : seenSnapshot) {
            try { listener.accept(seen); } catch (Throwable ignored) { }
        }
        if (!newlyDiscovered.isEmpty() && !priorListeners.isEmpty()) {
            for (Consumer<ClassLoader> prior : priorListeners) {
                if (prior == listener) continue;
                for (ClassLoader fresh : newlyDiscovered) {
                    try { prior.accept(fresh); } catch (Throwable ignored) { }
                }
            }
        }
    }

    private static void dispatch(ClassLoader loader) {
        List<Consumer<ClassLoader>> listeners;
        synchronized (SystemUiPlugin.class) {
            if (!SEEN.add(loader)) return;
            listeners = new ArrayList<>(LISTENERS);
        }
        for (Consumer<ClassLoader> each : listeners) {
            try { each.accept(loader); } catch (Throwable ignored) { }
        }
    }

    static List<ClassLoader> snapshotPluginLoaders(Map<?, ?> map, ClassLoader exclude) {
        if (map == null) return Collections.emptyList();
        for (int attempt = 0; attempt < 3; attempt++) {
            List<ClassLoader> found = new ArrayList<>();
            try {
                for (Object v : map.values()) {
                    if (v instanceof ClassLoader cl && cl != exclude) found.add(cl);
                }
                return found;
            } catch (ConcurrentModificationException | ArrayIndexOutOfBoundsException retry) {
                // PluginInstanceInjector.sClassLoaders is an unsynchronized ArrayMap; retry cleanly.
            } catch (Throwable ignored) {
                return found;
            }
        }
        return Collections.emptyList();
    }

    private static List<ClassLoader> collectCachedPluginLoaders(ClassLoader systemUi) {
        try {
            Class<?> injector = Class.forName("com.miui.systemui.plugin.PluginInstanceInjector", false, systemUi);
            Field mapField = injector.getDeclaredField("sClassLoaders");
            mapField.setAccessible(true);
            Object mapObj = mapField.get(null);
            if (mapObj instanceof Map<?, ?> map) {
                return snapshotPluginLoaders(map, systemUi);
            }
        } catch (Throwable ignored) { }
        return Collections.emptyList();
    }

    private static ClassLoader extractPluginLoader(Object instance) {
        if (instance == null) return null;
        try {
            Field dataField = instance.getClass().getDeclaredField("pluginData");
            dataField.setAccessible(true);
            Object data = dataField.get(instance);
            if (data != null) {
                Field ctxField = data.getClass().getDeclaredField("context");
                ctxField.setAccessible(true);
                Object ctx = ctxField.get(data);
                if (ctx != null) {
                    Object cl = ctx.getClass().getMethod("getClassLoader").invoke(ctx);
                    if (cl instanceof ClassLoader loader) return loader;
                }
            }
        } catch (Throwable ignored) { }
        return null;
    }

    private static void deoptimizeByName(XposedInterface xposed, Class<?> owner, String... names) {
        for (Method m : owner.getDeclaredMethods()) {
            for (String n : names) {
                if (n.equals(m.getName())) {
                    try { xposed.deoptimize(m); } catch (Throwable ignored) { }
                    break;
                }
            }
        }
    }
}

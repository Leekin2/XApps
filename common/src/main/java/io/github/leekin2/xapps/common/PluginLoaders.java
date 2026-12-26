package io.github.leekin2.xapps.common;

import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.function.Supplier;

/**
 * Reflection helpers for System UI plugin class loaders across HyperOS 2 (Android 15)
 * and HyperOS 3/4 (Android 16/17). Uses pure reflection without Android framework types.
 */
public final class PluginLoaders {
    public static final String FACTORY = "com.android.systemui.shared.plugins.PluginInstance$PluginFactory";
    public static final String INSTANCE = "com.android.systemui.shared.plugins.PluginInstance";
    private static final String INJECTOR = "com.miui.systemui.plugin.PluginInstanceInjector";

    private PluginLoaders() {
    }

    /** Returns the zero-arg createClassLoader() method on PluginFactory, or null on HyperOS 2. */
    public static Method createClassLoader(Class<?> factory) {
        if (factory == null) return null;
        try {
            return factory.getDeclaredMethod("createClassLoader");
        } catch (Throwable ignored) {
            return null;
        }
    }

    /** Returns non-abstract createPlugin / createPluginContext methods declared on PluginFactory. */
    public static List<Method> users(Class<?> factory) {
        if (factory == null) return Collections.emptyList();
        List<Method> result = new ArrayList<>();
        try {
            for (Method m : factory.getDeclaredMethods()) {
                if (Modifier.isAbstract(m.getModifiers())) continue;
                String name = m.getName();
                if ("createPlugin".equals(name) || "createPluginContext".equals(name)) {
                    result.add(m);
                }
            }
        } catch (Throwable ignored) { }
        return result;
    }

    /**
     * Reads the plugin ClassLoader from a HyperOS 2 PluginFactory via its Supplier field
     * (mClassLoaderFactory, or the sole Supplier instance field if renamed).
     */
    public static ClassLoader ofFactory(Object factory) {
        if (factory == null) return null;
        try {
            Field field = findSupplierField(factory.getClass());
            if (field == null) return null;
            field.setAccessible(true);
            Object supplier = field.get(factory);
            if (!(supplier instanceof Supplier<?>)) return null;
            Object loader = ((Supplier<?>) supplier).get();
            return loader instanceof ClassLoader ? (ClassLoader) loader : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Extracts the plugin ClassLoader from a loaded PluginInstance: tries HyperOS 4's
     * pluginData.context.getClassLoader() first, then HyperOS 2's mPluginContext.getClassLoader().
     */
    public static ClassLoader ofInstance(Object instance) {
        if (instance == null) return null;
        try {
            Object data = readField(instance, "pluginData");
            if (data != null) {
                ClassLoader cl = contextLoader(readField(data, "context"));
                if (cl != null) return cl;
            }
            return contextLoader(readField(instance, "mPluginContext"));
        } catch (Throwable ignored) {
            return null;
        }
    }

    /**
     * Returns available static sClassLoaders maps in order: PluginInstanceInjector (HyperOS 4)
     * and PluginInstance (HyperOS 2).
     */
    public static List<Map<?, ?>> caches(ClassLoader systemUi) {
        if (systemUi == null) return Collections.emptyList();
        List<Map<?, ?>> maps = new ArrayList<>(2);
        for (String name : new String[]{INJECTOR, INSTANCE}) {
            try {
                Class<?> cls = Class.forName(name, false, systemUi);
                Field field = cls.getDeclaredField("sClassLoaders");
                field.setAccessible(true);
                Object value = field.get(null);
                if (value instanceof Map<?, ?> map) {
                    maps.add(map);
                }
            } catch (Throwable ignored) { }
        }
        return maps;
    }

    private static Field findSupplierField(Class<?> type) {
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                return c.getDeclaredField("mClassLoaderFactory");
            } catch (NoSuchFieldException ignored) { }
        }
        Field sole = null;
        for (Class<?> c = type; c != null && c != Object.class; c = c.getSuperclass()) {
            for (Field f : c.getDeclaredFields()) {
                if (Modifier.isStatic(f.getModifiers())) continue;
                if (Supplier.class.isAssignableFrom(f.getType())) {
                    if (sole != null) return null;
                    sole = f;
                }
            }
        }
        return sole;
    }

    private static Object readField(Object target, String name) {
        for (Class<?> c = target.getClass(); c != null && c != Object.class; c = c.getSuperclass()) {
            try {
                Field f = c.getDeclaredField(name);
                f.setAccessible(true);
                return f.get(target);
            } catch (NoSuchFieldException ignored) {
            } catch (Throwable ignored) {
                return null;
            }
        }
        return null;
    }

    private static ClassLoader contextLoader(Object context) {
        if (context == null) return null;
        try {
            Method getCl = context.getClass().getMethod("getClassLoader");
            try { getCl.setAccessible(true); } catch (Throwable ignored) { }
            Object cl = getCl.invoke(context);
            return cl instanceof ClassLoader ? (ClassLoader) cl : null;
        } catch (Throwable ignored) {
            return null;
        }
    }
}

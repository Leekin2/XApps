package io.github.leekin2.xgoogle;

import android.content.Context;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Set;

/**
 * Google location accuracy: China ROMs name Xiaomi's own provider (MetokNLP) as the only network
 * location and geocoding service. With this on, system_server instead picks the best system service
 * by its declared version, as Android does without a fixed package: Google Play services declares a
 * higher version, so it wins while it is there, and Xiaomi's provider takes over again if Play
 * services is disabled or removed. Fused location stays with the ROM.
 */
final class LocationHooks {
    private static final Set<String> ACTIONS = Set.of(
            "com.android.location.service.v3.NetworkLocationProvider",
            "com.android.location.service.GeocodeProvider");
    private static final String SUPPLIER = "com.android.server.servicewatcher.CurrentUserServiceSupplier";

    static void hookSystem(HookInstaller hooks, ClassLoader loader) {
        try {
            Class<?> supplier = Class.forName(SUPPLIER, false, loader);
            Method create = supplier.getDeclaredMethod("create", Context.class, String.class, String.class, String.class, String.class);
            create.setAccessible(true);
            // The providers are created once at boot; keep ART from inlining the config call into them.
            for (String caller : new String[]{"ProxyLocationProvider", "ProxyGeocodeProvider"}) {
                try {
                    Class<?> type = Class.forName("com.android.server.location.provider.proxy." + caller, false, loader);
                    for (java.lang.reflect.Constructor<?> constructor : type.getDeclaredConstructors()) hooks.deoptimize(constructor);
                    for (Method method : type.getDeclaredMethods()) {
                        if (method.getName().startsWith("create") && !Modifier.isNative(method.getModifiers())
                                && !Modifier.isAbstract(method.getModifiers())) hooks.deoptimize(method);
                    }
                } catch (ClassNotFoundException ignored) { }
            }
            int hooked = 0;
            for (Method fromConfig : supplier.getDeclaredMethods()) {
                Class<?>[] params = fromConfig.getParameterTypes();
                if (!"createFromConfig".equals(fromConfig.getName()) || Modifier.isAbstract(fromConfig.getModifiers())
                        || params.length < 4 || params[0] != Context.class || params[1] != String.class) continue;
                hooks.install(fromConfig, chain -> {
                    Object rawAction = chain.getArg(1);
                    if (!(rawAction instanceof String action) || !ACTIONS.contains(action)
                            || !FeatureConfig.enabled(FeaturePolicy.LOCATION)) return chain.proceed();
                    hooks.info("LOCATION: " + action + " picks the best system provider");
                    try {
                        return create.invoke(null, chain.getArg(0), action, null, null, null);
                    } catch (InvocationTargetException failure) {
                        Throwable cause = failure.getCause();
                        hooks.error("LOCATION: provider override failed; keeping ROM provider", cause != null ? cause : failure);
                        return chain.proceed();
                    } catch (Throwable failure) {
                        hooks.error("LOCATION: provider override failed; keeping ROM provider", failure);
                        return chain.proceed();
                    }
                });
                hooked++;
            }
            if (hooked == 0) throw new NoSuchMethodException("createFromConfig");
            hooks.info("LOCATION: provider selection hooked (" + hooked + " overload(s))");
        } catch (Throwable error) {
            hooks.error("LOCATION: ROM provider kept", error);
        }
    }

    private LocationHooks() {}
}

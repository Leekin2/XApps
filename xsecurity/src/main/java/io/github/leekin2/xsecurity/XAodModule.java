package io.github.leekin2.xsecurity;

import io.github.leekin2.xapps.common.PluginLoaders;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.lang.reflect.Method;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.WeakHashMap;

/**
 * XAod: the always-on display part of XApps. HyperOS runs the AOD (com.miui.aod) inside System UI
 * as a plugin, so its code appears there with its own class loader when System UI loads it; the
 * AOD app's own process is hooked too, for builds that run it there. It has its own switch on the
 * XApps home screen and shares XSecurity's settings store and hook helpers.
 */
public final class XAodModule extends XposedModule {
    private static final String SYSTEM_SERVER = "android";
    private static final String AOD = "com.miui.aod";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String SETTINGS = "com.android.settings";
    private static final String MARKER = "com.miui.aod.Utils";
    /** HyperOS's lock screen editor runs in its own process of the AOD app. */
    private static final String EDITOR = "com.miui.aod:keyguardeditor";
    private static final String[] SWITCHES = {
            Features.AOD_GRAYSCALE, Features.AOD_LUNAR, Features.AOD_EDITOR_UNLOCK, Features.AOD_FULLSCREEN,
            Features.AOD_FLAGSHIP, Features.AOD_TIMEOUT, Features.AOD_BATTERY_CUTOFF, Features.AOD_BURNIN,
            Features.AOD_GLOW, Features.AOD_CHARGING, Features.AOD_NOW_PLAYING, Features.AOD_DARK_OFF,
            Features.AOD_KITS, Features.AOD_ALL, Features.AOD_SCREEN_STATE, Features.AOD_SMART_SENSOR,
            Features.AOD_STANDARD_SENSORS
    };
    private final Hooks hooks = new Hooks(this);
    private final Set<ClassLoader> done = Collections.newSetFromMap(new WeakHashMap<>());
    private volatile String process;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        process = param.getProcessName();
        boolean isSystemServer = SYSTEM_SERVER.equals(process);
        if (!isSystemServer && !AOD.equals(process) && !SYSTEM_UI.equals(process)
                && !EDITOR.equals(process) && !SETTINGS.equals(process)) {
            return;
        }
        try { Features.attach(getRemotePreferences(Features.GROUP)); }
        catch (Throwable failure) { hooks.error("Settings unavailable; defaults used", failure); }
        // Hook miui.util.FeatureParser early (before MiuiConfigs.<clinit> or Utils.<clinit> runs)
        // so HyperOS 3/4 SystemUI, MiuiAod, KeyguardEditor and Settings see Full Screen AOD supported.
        if (!isSystemServer && Features.allowAodHardware() && Features.enabled(Features.AOD_FULLSCREEN)) {
            AodHooks.installFullscreenFeatureFlag(hooks, XAodModule.class.getClassLoader());
        }
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        if (param == null) return;
        if (!Features.ready()) {
            try { Features.attach(getRemotePreferences(Features.GROUP)); }
            catch (Throwable failure) { hooks.error("XAod system_server: settings unavailable", failure); }
        }
        if (!Features.ready()) {
            hooks.info("XAod system_server: settings unavailable; step permission hooks kept off");
            return;
        }
        try {
            new StepPermissionHooks(hooks, param.getClassLoader()).install();
        } catch (Throwable failure) {
            hooks.error("XAod system_server: StepPermissionHooks failed", failure);
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (!param.isFirstPackage()) return;
        String name = param.getPackageName();
        if (!Features.ready() && (AOD.equals(name) || SYSTEM_UI.equals(name) || SETTINGS.equals(name))) {
            try { Features.attach(getRemotePreferences(Features.GROUP)); }
            catch (Throwable ignored) { }
        }
        boolean aodHw = Features.allowAodHardware();
        if (AOD.equals(name) && AOD.equals(process)) {
            if (aodHw) install(param.getClassLoader());
        } else if (AOD.equals(name) && EDITOR.equals(process)) {
            installEditor(param.getClassLoader());
        } else if (SETTINGS.equals(name) && SETTINGS.equals(process)) {
            if (aodHw && Features.enabled(Features.AOD_FULLSCREEN)) {
                AodHooks.installFullscreenFeatureFlag(hooks, param.getClassLoader());
            }
        } else if (SYSTEM_UI.equals(name) && SYSTEM_UI.equals(process)) {
            AodHooks.settleFullscreenSetting(hooks);
            // Nothing else to do in System UI while every XAod switch is off.
            if (!anyOn()) { hooks.info("XAod: every switch is off"); return; }
            if (aodHw && Features.enabled(Features.AOD_FULLSCREEN)) {
                AodHooks.installSystemUiFullscreenAod(hooks, param.getClassLoader());
            }
            if (aodHw) watchPlugins(param.getClassLoader());
            installKeyguardExtras(param.getClassLoader());
        }
    }

    private static boolean anyOn() {
        for (String key : SWITCHES) {
            if (Features.enabled(key)) return true;
        }
        return false;
    }

    /** Each System UI plugin gets its own class loader; the AOD's is the one that has its classes. */
    private void watchPlugins(ClassLoader systemUi) {
        // First check if MiuiSystemUI already cached the AOD plugin class loader before our hook attached.
        checkCachedPluginLoaders(systemUi);
        boolean hooked = false;
        try {
            Class<?> factory = Class.forName(PluginLoaders.FACTORY, false, systemUi);
            Method create = PluginLoaders.createClassLoader(factory);
            if (create != null) {
                hooks.install(create, chain -> {
                    Object result = chain.proceed();
                    if (result instanceof ClassLoader) {
                        tryInstallPluginLoader((ClassLoader) result, systemUi);
                    }
                    return result;
                });
                // On Android 16/17 ART, final createClassLoader() can be inlined into createPlugin / createPluginContext.
                deoptimizeByName(factory, "createPlugin", "createPluginContext");
                hooked = true;
                hooks.info("AOD plugin watch ready");
            } else {
                List<Method> users = PluginLoaders.users(factory);
                if (users.isEmpty()) throw new NoSuchMethodException("createClassLoader");
                for (Method user : users) {
                    hooks.install(user, chain -> {
                        ClassLoader made = PluginLoaders.ofFactory(chain.getThisObject());
                        if (made != null) tryInstallPluginLoader(made, systemUi);
                        return chain.proceed();
                    });
                }
                try {
                    deoptimizeByName(Class.forName(PluginLoaders.INSTANCE, false, systemUi), "loadPlugin");
                } catch (Throwable ignored) { }
                hooked = true;
                hooks.info("AOD plugin watch ready (HyperOS 2)");
            }
        } catch (Throwable failure) {
            hooks.error("AOD plugin factory watch unavailable", failure);
        }
        // Secondary safety net: observe PluginInstance.loadPlugin() in case PluginFactory changes or was inlined.
        try {
            Class<?> instance = Class.forName(PluginLoaders.INSTANCE, false, systemUi);
            Method load = instance.getDeclaredMethod("loadPlugin");
            hooks.install(load, chain -> {
                Object result = chain.proceed();
                try {
                    Object self = chain.getThisObject();
                    if (self != null) inspectPluginInstance(self, systemUi);
                } catch (Throwable ignored) { }
                return result;
            });
            hooked = true;
        } catch (Throwable ignored) { }
        if (!hooked) {
            hooks.error("AOD plugin watch unavailable on this System UI", null);
        }
    }

    private void checkCachedPluginLoaders(ClassLoader systemUi) {
        for (Map<?, ?> map : PluginLoaders.caches(systemUi)) {
            try {
                Object aodLoader = map.get(AOD);
                if (aodLoader instanceof ClassLoader) {
                    tryInstallPluginLoader((ClassLoader) aodLoader, systemUi);
                } else {
                    for (Object v : map.values()) {
                        if (v instanceof ClassLoader) tryInstallPluginLoader((ClassLoader) v, systemUi);
                    }
                }
            } catch (Throwable ignored) { }
        }
    }

    private void inspectPluginInstance(Object instance, ClassLoader systemUi) {
        ClassLoader cl = PluginLoaders.ofInstance(instance);
        if (cl != null) tryInstallPluginLoader(cl, systemUi);
    }

    private void deoptimizeByName(Class<?> owner, String... names) {
        for (Method m : owner.getDeclaredMethods()) {
            for (String n : names) {
                if (n.equals(m.getName())) {
                    hooks.deoptimize(m);
                    break;
                }
            }
        }
    }

    private void tryInstallPluginLoader(ClassLoader loader, ClassLoader systemUi) {
        if (loader == null || loader == systemUi) return;
        try {
            Class<?> marker = Class.forName(MARKER, false, loader);
            // Only the AOD plugin's own copy, not one System UI shares with every plugin.
            if (marker.getClassLoader() == loader) install(loader);
        } catch (Throwable notAod) {
            // Another plugin or incompatible loader; never break plugin loading.
        }
    }

    /** Installed independently of plugin watching so lock screen kits/extras survive PluginFactory changes. */
    private void installKeyguardExtras(ClassLoader systemUi) {
        if (!Features.enabled(Features.AOD_GLOW) && !Features.enabled(Features.AOD_CHARGING)
                && !Features.enabled(Features.AOD_NOW_PLAYING) && !Features.enabled(Features.AOD_KITS)) {
            return;
        }
        try {
            AodOverlay.installKeyguard(hooks, systemUi);
            hooks.info("full screen AOD extras ready");
        } catch (Throwable failure) {
            hooks.error("full screen AOD extras unavailable", failure);
        }
    }

    private void install(ClassLoader loader) {
        if (loader == null) return;
        synchronized (done) {
            if (!done.add(loader)) return;
        }
        new AodHooks(hooks, loader).install();
    }

    private void installEditor(ClassLoader loader) {
        if (loader == null) return;
        synchronized (done) {
            if (!done.add(loader)) return;
        }
        new AodHooks(hooks, loader).installEditor();
    }
}

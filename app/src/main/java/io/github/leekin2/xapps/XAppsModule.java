package io.github.leekin2.xapps;

import android.content.SharedPreferences;
import android.util.Log;
import io.github.leekin2.xgoogle.XGoogleModule;
import io.github.leekin2.xnotify.XNotifyModule;
import io.github.leekin2.xsecurity.XAodModule;
import io.github.leekin2.xsecurity.XSecurityModule;
import io.github.libxposed.api.XposedModule;
import io.github.libxposed.api.XposedModuleInterface;
import java.util.ArrayList;
import java.util.List;
import java.util.function.Supplier;

/**
 * The single LSPosed entry. Each part (XGoogle, XSecurity, XNotify, XAod) stays its own module
 * class and runs on XApps' framework connection; a part switched off in XApps is never created, so
 * it puts no hook anywhere. A part that throws is logged and the others carry on.
 */
public final class XAppsModule extends XposedModule {
    private static final String TAG = "XApps";
    private static final String SETTINGS = "com.android.settings";
    private volatile XposedModule[] parts = new XposedModule[0];
    private volatile String processName;
    private volatile boolean settingsEntryNeeded;

    @Override
    public void onModuleLoaded(XposedModuleInterface.ModuleLoadedParam param) {
        if (param == null) return;
        processName = param.getProcessName();
        SharedPreferences prefs = null;
        try {
            prefs = getRemotePreferences(Parts.GROUP);
        } catch (Throwable unavailable) {
            Log.w(TAG, "Settings unavailable; every part kept on", unavailable);
        }
        List<XposedModule> loaded = new ArrayList<>(4);
        add(loaded, prefs, Parts.GOOGLE, XGoogleModule::new);
        add(loaded, prefs, Parts.SECURITY, XSecurityModule::new);
        add(loaded, prefs, Parts.NOTIFY, XNotifyModule::new);
        add(loaded, prefs, Parts.AOD, XAodModule::new);
        List<XposedModule> ready = new ArrayList<>(loaded.size());
        boolean needSettings = false;
        for (XposedModule part : loaded) {
            try {
                part.onModuleLoaded(param);
                ready.add(part);
                if (part instanceof XAodModule || part instanceof XSecurityModule) {
                    needSettings = true;
                }
            } catch (Throwable failure) {
                Log.e(TAG, part.getClass().getSimpleName() + " failed to load; disabling part in this process", failure);
            }
        }
        settingsEntryNeeded = needSettings;
        parts = ready.toArray(new XposedModule[0]);
    }

    private void add(List<XposedModule> target, SharedPreferences prefs, String key, Supplier<XposedModule> create) {
        boolean def = Parts.defaultEnabled(key);
        boolean enabled = def;
        if (prefs != null) {
            try {
                enabled = prefs.getBoolean(key, def);
            } catch (Throwable failure) {
                Log.w(TAG, "Invalid switch value for " + key + "; using default (" + def + ")", failure);
                enabled = def;
            }
        }
        if (!enabled) return;
        try {
            XposedModule part = create.get();
            part.attachFramework(this, () -> { });
            target.add(part);
        } catch (Throwable failure) {
            Log.e(TAG, "Part " + key + " failed to initialize", failure);
        }
    }

    @Override
    public void onSystemServerStarting(XposedModuleInterface.SystemServerStartingParam param) {
        if (param == null) return;
        for (XposedModule part : parts) {
            try {
                part.onSystemServerStarting(param);
            } catch (Throwable failure) {
                Log.e(TAG, part.getClass().getSimpleName() + " failed in system_server", failure);
            }
        }
    }

    @Override
    public void onPackageLoaded(XposedModuleInterface.PackageLoadedParam param) {
        if (param == null) return;
        String pkg = param.getPackageName();
        for (XposedModule part : parts) {
            try {
                part.onPackageLoaded(param);
            } catch (Throwable failure) {
                Log.e(TAG, part.getClass().getSimpleName() + " failed in " + pkg, failure);
            }
        }
    }

    @Override
    public void onPackageReady(XposedModuleInterface.PackageReadyParam param) {
        if (param == null) return;
        String pkg = param.getPackageName();
        for (XposedModule part : parts) {
            try {
                part.onPackageReady(param);
            } catch (Throwable failure) {
                Log.e(TAG, part.getClass().getSimpleName() + " failed in " + pkg, failure);
            }
        }
        // Keep Settings entries (XAod/Kits rows and native enhanced keyboard unlock) active even
        // when Parts.NOTIFY is switched off, as long as Parts.AOD or Parts.SECURITY is enabled.
        // SettingsEntry.install is idempotent via AtomicBoolean.
        if (param.isFirstPackage() && SETTINGS.equals(pkg) && settingsEntryNeeded) {
            String proc = processName;
            if (proc == null || SETTINGS.equals(proc)) {
                try {
                    io.github.leekin2.xnotify.SettingsEntry.install(this, param.getClassLoader());
                } catch (Throwable failure) {
                    Log.e(TAG, "SettingsEntry failed in " + pkg, failure);
                }
            }
        }
    }
}

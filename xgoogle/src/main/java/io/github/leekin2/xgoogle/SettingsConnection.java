package io.github.leekin2.xgoogle;

import android.content.Context;
import android.content.SharedPreferences;
import android.os.Handler;
import android.os.Looper;
import android.util.Log;
import io.github.libxposed.service.XposedService;
import io.github.libxposed.service.XposedServiceHelper;
import java.lang.ref.WeakReference;
import java.util.ArrayList;
import java.util.List;
import java.util.concurrent.atomic.AtomicBoolean;

/** One process listener; activities are never retained by the framework service. */
final class SettingsConnection {
    private static volatile Handler mainHandler;
    private static final AtomicBoolean registered = new AtomicBoolean();
    private static WeakReference<MainActivity> activity = new WeakReference<>(null);
    private static volatile XposedService service;

    private static Handler main() {
        Handler h = mainHandler;
        if (h == null) {
            h = new Handler(Looper.getMainLooper());
            mainHandler = h;
        }
        return h;
    }

    /** Scopes added after the first release; LSPosed does not add them to existing installs. */
    private static final String[] LATER_SCOPES = {"com.miui.securitycore", "com.android.camera"};
    private static volatile Context app;

    /** From the application: connect early so missing scopes are offered even without the UI. */
    static void start(Context context) {
        if (context != null) {
            Context appCtx = context.getApplicationContext();
            app = appCtx != null ? appCtx : context;
        }
        register();
    }

    static void connect(MainActivity value) {
        XposedService current;
        synchronized (SettingsConnection.class) {
            activity = new WeakReference<>(value);
            current = service;
        }
        register();
        // Re-read in case register() synchronously delivered an already-bound service.
        XposedService latest = service;
        if (latest == current) value.onFrameworkChanged(latest);
    }

    private static void register() {
        if (registered.compareAndSet(false, true)) {
            io.github.leekin2.xapps.common.ServiceHub.register(new XposedServiceHelper.OnServiceListener() {
                @Override public void onServiceBind(XposedService value) { update(value); }
                @Override public void onServiceDied(XposedService value) {
                    synchronized (SettingsConnection.class) {
                        if (service != value) return;
                    }
                    update(null);
                }
            });
        }
    }

    private static void update(XposedService value) {
        MainActivity target;
        synchronized (SettingsConnection.class) {
            service = value;
            target = activity.get();
        }
        if (value != null) {
            moveSettingsGroup(value);
            requestLaterScopes(value);
            dropIntegrityScopes(value, null);
        }
        if (target != null && !target.isDestroyed() && !target.isFinishing()) {
            target.runOnUiThread(() -> {
                if (!target.isDestroyed() && !target.isFinishing()) target.onFrameworkChanged(value);
            });
        }
    }

    /** Copies the settings saved under the old group name to the current one, once, then clears the old group. */
    private static void moveSettingsGroup(XposedService value) {
        try {
            SharedPreferences current = value.getRemotePreferences(FeatureConfig.GROUP);
            SharedPreferences old = value.getRemotePreferences(FeatureConfig.OLD_GROUP);
            if (current == null || old == null) return;
            java.util.Map<String, ?> saved = old.getAll();
            if (saved.isEmpty()) return;
            if (current.getAll().isEmpty()) {
                SharedPreferences.Editor editor = current.edit();
                for (java.util.Map.Entry<String, ?> entry : saved.entrySet()) {
                    Object v = entry.getValue();
                    if (v instanceof Boolean) editor.putBoolean(entry.getKey(), (Boolean) v);
                    else if (v instanceof Integer) editor.putInt(entry.getKey(), (Integer) v);
                    else if (v instanceof Long) editor.putLong(entry.getKey(), (Long) v);
                    else if (v instanceof Float) editor.putFloat(entry.getKey(), (Float) v);
                    else if (v instanceof String) editor.putString(entry.getKey(), (String) v);
                    else if (v instanceof java.util.Set) {
                        @SuppressWarnings("unchecked") java.util.Set<String> set = (java.util.Set<String>) v;
                        editor.putStringSet(entry.getKey(), set);
                    }
                }
                // Keep the old group when the copy cannot be saved; hooks still read it then.
                if (!editor.commit()) return;
            }
            old.edit().clear().commit();
            Log.i("XGoogle", "Moved " + saved.size() + " settings to the " + FeatureConfig.GROUP + " group");
        } catch (Throwable t) {
            Log.w("XGoogle", "Settings group move failed", t);
        }
    }

    static synchronized void detach(MainActivity value) {
        if (activity.get() == value) activity.clear();
    }
    /** LSPosed shows a one-tap approval notice; asked once per version so a "no" is not repeated. */
    private static void requestLaterScopes(XposedService value) {
        try {
            Context context = app;
            if (context == null) return;
            List<String> scope = value.getScope();
            if (scope == null) scope = List.of();
            List<String> missing = new ArrayList<>();
            for (String s : LATER_SCOPES) {
                if (scope.contains(s)) continue;
                try { context.getPackageManager().getPackageInfo(s, 0); missing.add(s); }
                catch (android.content.pm.PackageManager.NameNotFoundException notInstalled) { }
            }
            if (missing.isEmpty()) return;
            SharedPreferences prefs = context.getSharedPreferences("xgoogle_scope", Context.MODE_PRIVATE);
            long version = context.getPackageManager().getPackageInfo(context.getPackageName(), 0).getLongVersionCode();
            if (prefs.getLong("asked", 0) == version) return;
            prefs.edit().putLong("asked", version).apply();
            value.requestScope(missing, new XposedService.OnScopeEventListener() { });
        } catch (Throwable t) {
            Log.w("XGoogle", "Scope request failed", t);
        }
    }

    /**
     * Only Timeline needs Play services and GSF; an older XGoogle recommended them, and LSPosed
     * keeps them ticked. Being hooked inside Play services can cost the Play Integrity verdicts,
     * so without Timeline they are taken out of the scope. [timeline] null reads the saved switch.
     */
    static void dropIntegrityScopes(XposedService value, Boolean timeline) {
        XposedService current = value != null ? value : service;
        if (current == null) return;
        try {
            boolean on;
            if (timeline != null) {
                on = timeline;
            } else {
                SharedPreferences prefs = current.getRemotePreferences(FeatureConfig.GROUP);
                if (prefs == null) return;
                on = prefs.getBoolean(FeaturePolicy.TIMELINE, FeaturePolicy.defaultValue(FeaturePolicy.TIMELINE));
            }
            if (on) return;
            List<String> scope = current.getScope();
            if (scope == null) return;
            List<String> drop = new ArrayList<>();
            for (String name : new String[]{TimelineHooks.GMS, TimelineHooks.GSF}) if (scope.contains(name)) drop.add(name);
            if (drop.isEmpty()) return;
            current.removeScope(drop);
            Log.i("XGoogle", "Removed unused scopes " + drop);
        } catch (Throwable t) {
            Log.w("XGoogle", "Scope removal failed", t);
        }
    }

    enum ScopeResult { OK, DENIED, SYSTEM_MISSING }

    /**
     * Turning a switch on asks LSPosed for that feature's missing app scopes straight away; the
     * switch is saved either way. LSPosed cannot add the system framework from a
     * request, so a missing "system" is only reported.
     */
    static void requestScopes(Context context, String feature, java.util.function.Consumer<ScopeResult> done) {
        XposedService current = service;
        if (current == null || context == null) { Log.i("XGoogle", "Scope check for " + feature + " skipped: LSPosed not connected"); return; }
        try {
            List<String> scope = current.getScope();
            if (scope == null) scope = List.of();
            boolean systemMissing = false;
            List<String> missing = new ArrayList<>();
            for (String name : FeatureScopes.required(context, feature)) {
                if (scope.contains(name)) continue;
                if (FeatureScopes.SYSTEM.equals(name)) { systemMissing = true; continue; }
                try { context.getPackageManager().getPackageInfo(name, 0); missing.add(name); }
                catch (android.content.pm.PackageManager.NameNotFoundException notInstalled) { }
            }
            ScopeResult after = systemMissing ? ScopeResult.SYSTEM_MISSING : ScopeResult.OK;
            Log.i("XGoogle", "Scope check for " + feature + ": missing=" + missing + " systemMissing=" + systemMissing);
            if (missing.isEmpty()) { if (systemMissing && done != null) main().post(() -> done.accept(after)); return; }
            current.requestScope(missing, new XposedService.OnScopeEventListener() {
                @Override public void onScopeRequestApproved(List<String> approved) {
                    Log.i("XGoogle", "Scope request approved: " + approved);
                    if (done != null) main().post(() -> done.accept(after));
                }
                @Override public void onScopeRequestFailed(String message) {
                    Log.w("XGoogle", "Scope request failed: " + message);
                    if (done != null) main().post(() -> done.accept(ScopeResult.DENIED));
                }
            });
        } catch (Throwable t) {
            Log.w("XGoogle", "Scope request failed", t);
        }
    }

    static List<String> currentScope() {
        XposedService current = service;
        if (current == null) return null;
        try { return current.getScope(); }
        catch (Throwable t) { Log.w("XGoogle", "Reading LSPosed scope failed", t); return null; }
    }

    private SettingsConnection() { }
}

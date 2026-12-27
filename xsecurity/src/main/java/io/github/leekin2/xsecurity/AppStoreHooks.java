package io.github.leekin2.xsecurity;

import android.content.Intent;
import android.net.Uri;

import java.lang.reflect.Method;

/**
 * App store redirects. The China ROM pushes every market:// link straight to GetApps. This
 * intercepts those redirects in system_server so the user can choose a store (e.g. Google Play),
 * and can open GetApps detail pages as a mini/floating window.
 *
 * Ported from HyperCeiler (AGPL-3.0) rule systemframework/others/BypassForceMiAppStore, rewritten
 * against this module's hook API. The rewrite is narrowed to market://details?id= intents so other
 * ACTION_VIEW intents are untouched. See NOTICE.
 */
final class AppStoreHooks {
    private final Hooks hooks;
    private final ClassLoader loader;

    AppStoreHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        boolean chooser = Features.enabled(Features.STORE_FORCE_CHOOSER);
        boolean mini = Features.enabled(Features.STORE_GETAPPS_MINI);
        if (!chooser && !mini) return;
        try { hookStartActivity(); hooks.info("app-store redirect ready (chooser=" + chooser + ", mini=" + mini + ")"); }
        catch (Throwable t) { hooks.error("app-store redirect unavailable; stock behaviour kept", t); }
    }

    private void hookStartActivity() throws ReflectiveOperationException {
        Class<?> atms = loader.loadClass("com.android.server.wm.ActivityTaskManagerService");
        int hooked = 0;
        for (Method method : atms.getDeclaredMethods()) {
            if (!isAppStart(method.getName())) continue;
            int idx = -1;
            Class<?>[] params = method.getParameterTypes();
            for (int i = 0; i < params.length; i++) {
                if (params[i] == Intent.class) { idx = i; break; }
            }
            if (idx < 0) continue;
            final int intentIdx = idx;
            final int resolvedTypeIdx = (idx + 1 < params.length && params[idx + 1] == String.class) ? idx + 1 : -1;
            hooks.install(method, chain -> {
                try {
                    Object raw = chain.getArg(intentIdx);
                    if (raw instanceof Intent intent) {
                        String caller = intentIdx > 1 && chain.getArg(1) instanceof String pkg ? pkg : null;
                        Intent updated = rewrite(intent, caller);
                        if (updated != intent) {
                            if (Intent.ACTION_CHOOSER.equals(updated.getAction())) {
                                // Names the missing app when HyperOS itself asked for the store.
                                hooks.info("store chooser for " + intent.getData().getQueryParameter("id")
                                        + ", asked by " + caller);
                            }
                            Object[] args = chain.getArgs().toArray();
                            args[intentIdx] = updated;
                            // Clear stale resolvedType from the original intent so rewritten / chooser intents resolve cleanly.
                            if (resolvedTypeIdx >= 0) args[resolvedTypeIdx] = null;
                            return chain.proceed(args);
                        }
                    }
                } catch (Throwable ignored) { }
                return chain.proceed();
            });
            hooked++;
        }
        if (hooked == 0) throw new NoSuchMethodException("ActivityTaskManagerService.startActivity");
    }

    /**
     * The methods an app's own start goes through. startActivityAsCaller is left out on purpose: the
     * chooser opens the picked store with it, and rewriting that start only asked again, so GetApps
     * never opened.
     */
    static boolean isAppStart(String method) {
        return "startActivity".equals(method) || "startActivityAsUser".equals(method);
    }

    static boolean isRewritableMarketParts(String scheme, String host, String path, String id) {
        if (!"market".equals(scheme) && !"mimarket".equals(scheme)) return false;
        if (!"details".equals(host)) return false;
        if (path != null && !path.isEmpty() && !"/".equals(path) && !"/detailmini".equals(path)) return false;
        return id != null && !id.isEmpty();
    }

    /**
     * True for a mimarket link to one of Xiaomi's own parts. Only GetApps answers mimarket, and HyperOS
     * opens it by itself when a part is missing (Security Center does so for com.miui.securitymanager).
     * No other store has these, so a chooser would only stand in the way.
     */
    static boolean isXiaomiPart(String scheme, String id) {
        if (!"mimarket".equals(scheme) || id == null) return false;
        if ("com.android.chrome".equals(id) || "com.android.vending".equals(id)) return false;
        return id.startsWith("com.miui.") || id.startsWith("com.xiaomi.") || id.startsWith("com.mi.")
                || id.startsWith("com.android.");
    }

    /**
     * GetApps uses the mimarket scheme; as market any store can answer the link. Xiaomi's own parts keep
     * theirs: a start passes through more than one of the hooked methods, and the next one would no
     * longer recognise the part and show the chooser after all.
     */
    static String storeScheme(String scheme, String id) {
        return "mimarket".equals(scheme) && !isXiaomiPart(scheme, id) ? "market" : scheme;
    }

    private static boolean isGetApps(String pkg) {
        return "com.xiaomi.market".equals(pkg) || "com.xiaomi.mipicks".equals(pkg);
    }

    /**
     * True when the store has been chosen already: the link names Google Play (the app-details row does),
     * or a store is moving between its own pages. GetApps passes the very link it was opened with on to
     * its detail page, so asking there would bring the chooser back right after GetApps was picked.
     */
    static boolean isStoreChosen(String caller, String target) {
        return "com.android.vending".equals(target) || isGetApps(caller) || (caller != null && caller.equals(target));
    }

    /**
     * Rewrites a market://details redirect; returns the intent to start (a chooser when enabled),
     * or the original intent unchanged for everything else.
     */
    private Intent rewrite(Intent intent, String caller) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return intent;
        Uri data = intent.getData();
        if (data == null || !data.isHierarchical()) return intent;

        String scheme = data.getScheme();
        String path = data.getPath();
        String id = data.getQueryParameter("id");
        if (!isRewritableMarketParts(scheme, data.getHost(), path, id)) return intent;

        boolean chooser = Features.enabled(Features.STORE_FORCE_CHOOSER) && !isXiaomiPart(scheme, id);
        boolean mini = Features.enabled(Features.STORE_GETAPPS_MINI);
        if (!chooser && !mini) return intent;

        String target = intent.getComponent() != null ? intent.getComponent().getPackageName() : intent.getPackage();
        if (isStoreChosen(caller, target)) return intent;

        // Operate on a fresh copy so the caller's Intent is never mutated in place and
        // updated != intent always triggers resolvedType cleanup in hookStartActivity().
        Intent copy = new Intent(intent);
        Uri rewritten = data;
        String type = copy.getType();
        String storeScheme = storeScheme(scheme, id);
        if (!storeScheme.equals(scheme)) {
            rewritten = rewritten.buildUpon().scheme(storeScheme).build();
        }
        if (chooser) {
            // Chooser mode must keep standard market://details?id=... so Google Play and other
            // stores match cleanly (never append GetApps-only /detailmini when chooser is enabled).
            if ("/detailmini".equals(path)) {
                rewritten = rewritten.buildUpon().path("").build();
            }
            if (!rewritten.equals(data)) {
                if (type != null) copy.setDataAndType(rewritten, type); else copy.setData(rewritten);
            }
            // Drop forced GetApps package/component (both CN com.xiaomi.market and Global com.xiaomi.mipicks).
            if (copy.getPackage() != null) copy.setPackage(null);
            if (copy.getComponent() != null && isGetApps(copy.getComponent().getPackageName())) copy.setComponent(null);
            copy.removeFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
            Intent chooserIntent = Intent.createChooser(copy, null);
            // Intent.createChooser drops FLAG_ACTIVITY_NEW_TASK; preserve it for non-Activity callers.
            if ((intent.getFlags() & Intent.FLAG_ACTIVITY_NEW_TASK) != 0) {
                chooserIntent.addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
            }
            return chooserIntent;
        }
        // GetApps mini floating window mode (only when STORE_FORCE_CHOOSER is off):
        // preserve GetApps package targeting so /detailmini routes to GetApps, not Play Store.
        if (mini && (path == null || path.isEmpty() || "/".equals(path))) {
            rewritten = rewritten.buildUpon().path("/detailmini").build();
        }
        if (!rewritten.equals(data)) {
            if (type != null) copy.setDataAndType(rewritten, type); else copy.setData(rewritten);
        }
        copy.removeFlags(Intent.FLAG_ACTIVITY_RESET_TASK_IF_NEEDED);
        return copy;
    }
}

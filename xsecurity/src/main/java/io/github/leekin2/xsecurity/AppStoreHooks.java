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
            String mn = method.getName();
            if (!"startActivity".equals(mn)
                    && !"startActivityAsUser".equals(mn)
                    && !"startActivityAsCaller".equals(mn)) continue;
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
                        Intent updated = rewrite(intent);
                        if (updated != intent) {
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

    static boolean isRewritableMarketParts(String scheme, String host, String path, String id) {
        if (!"market".equals(scheme) && !"mimarket".equals(scheme)) return false;
        if (!"details".equals(host)) return false;
        if (path != null && !path.isEmpty() && !"/".equals(path) && !"/detailmini".equals(path)) return false;
        return id != null && !id.isEmpty();
    }

    /**
     * Rewrites a market://details redirect; returns the intent to start (a chooser when enabled),
     * or the original intent unchanged for everything else.
     */
    private Intent rewrite(Intent intent) {
        if (intent == null || !Intent.ACTION_VIEW.equals(intent.getAction())) return intent;
        Uri data = intent.getData();
        if (data == null || !data.isHierarchical()) return intent;

        String scheme = data.getScheme();
        String path = data.getPath();
        if (!isRewritableMarketParts(scheme, data.getHost(), path, data.getQueryParameter("id"))) return intent;

        boolean chooser = Features.enabled(Features.STORE_FORCE_CHOOSER);
        boolean mini = Features.enabled(Features.STORE_GETAPPS_MINI);
        if (!chooser && !mini) return intent;

        // An explicit Play Store action (including the app-details row) is already a user choice.
        // Keep its package and URI instead of applying GetApps paths or the store chooser.
        if ("com.android.vending".equals(intent.getPackage())
                || (intent.getComponent() != null
                && "com.android.vending".equals(intent.getComponent().getPackageName()))) return intent;

        // Operate on a fresh copy so the caller's Intent is never mutated in place and
        // updated != intent always triggers resolvedType cleanup in hookStartActivity().
        Intent copy = new Intent(intent);
        Uri rewritten = data;
        String type = copy.getType();
        // GetApps uses the mimarket scheme; normalise it so any store can handle it.
        if ("mimarket".equals(scheme)) {
            rewritten = rewritten.buildUpon().scheme("market").build();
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
            if (copy.getComponent() != null) {
                String cmpPkg = copy.getComponent().getPackageName();
                if ("com.xiaomi.market".equals(cmpPkg) || "com.xiaomi.mipicks".equals(cmpPkg)) {
                    copy.setComponent(null);
                }
            }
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

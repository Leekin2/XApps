package io.github.leekin2.xsecurity;

import android.app.Activity;
import android.content.Context;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import org.json.JSONObject;

/** Adapted from HyperCeiler's DisableGameBoosterAds (AGPL-3.0). */
final class GameCenterHooks {
    static void install(Hooks hooks, ClassLoader loader) throws ReflectiveOperationException {
        install(hooks, loader, null, null);
    }

    static void install(Hooks hooks, ClassLoader loader, String apkPath, String dataDir) throws ReflectiveOperationException {
        int hooked = 0;
        boolean configHooked = false;
        boolean offerHooked = false;
        try {
            Method config = loader.loadClass("com.miui.gamebooster.SysInfoUtil")
                    .getDeclaredMethod("getConfigrationJson", Context.class);
            if (Modifier.isStatic(config.getModifiers()) && config.getReturnType() == String.class) {
                hookConfigMethod(hooks, config);
                configHooked = true;
                hooked++;
            }
        } catch (Throwable ignored) { }

        try {
            Method offer = loader.loadClass("com.miui.gamebooster.xunyou.XunyouNewUserDialogHelper")
                    .getDeclaredMethod("showXunyouNewUserDialog", Activity.class);
            if (offer.getReturnType() == void.class) {
                hooks.install(offer, chain -> Features.enabled(Features.GAME_CENTER_ADS_OFF) ? null : chain.proceed());
                hooks.deoptimize(offer);
                offerHooked = true;
                hooked++;
            }
        } catch (Throwable ignored) { }

        // DexKit fallback for R8-obfuscated com.miui.securityadd builds (HyperOS 2/3/4).
        if ((!configHooked || !offerHooked) && apkPath != null && !apkPath.isEmpty()) {
            try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
                if (!configHooked) {
                    for (Method m : targets.usingStrings("gc_config_intl_v1", "java.lang.String", "is_international")) {
                        if (m.getParameterCount() <= 1 && !Modifier.isAbstract(m.getModifiers())) {
                            hookConfigMethod(hooks, m);
                            configHooked = true;
                            hooked++;
                        }
                    }
                }
                if (!offerHooked) {
                    for (Method m : targets.usingStrings("gc_xunyou_dialog_v1", "void", "gt_xunyou_net_privacy_alter_not_show")) {
                        hooks.install(m, chain -> Features.enabled(Features.GAME_CENTER_ADS_OFF) ? null : chain.proceed());
                        hooks.deoptimize(m);
                        offerHooked = true;
                        hooked++;
                    }
                }
            } catch (Throwable ignored) { }
        }

        if (hooked == 0) throw new NoSuchMethodException("Game Center promotion methods not found");
        hooks.info("Game Center promotion rules ready (" + hooked + " hooks)");
    }

    private static void hookConfigMethod(Hooks hooks, Method config) {
        hooks.install(config, chain -> {
            Object result = chain.proceed();
            if (!Features.enabled(Features.GAME_CENTER_ADS_OFF) || !(result instanceof String json)) return result;
            return patchInternationalConfigJson(json);
        });
        hooks.deoptimize(config);
    }

    static String patchInternationalConfigJson(String json) {
        if (json == null || json.isEmpty()) return json;
        try {
            JSONObject settings = new JSONObject(json);
            if (!settings.has("is_international")) return json;
            return settings.put("is_international", true).toString();
        } catch (org.json.JSONException malformed) {
            return json;
        }
    }

    private GameCenterHooks() { }
}

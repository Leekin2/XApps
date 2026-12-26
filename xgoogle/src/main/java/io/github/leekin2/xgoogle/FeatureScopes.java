package io.github.leekin2.xgoogle;

import android.content.Context;
import android.content.pm.ApplicationInfo;
import android.content.pm.PackageManager;
import java.util.List;
import java.util.function.Predicate;

/**
 * The LSPosed scopes each switch works in on HyperOS. Every app is recommended in scope.list except
 * Google Play services and GSF: being hooked there can cost the Play Integrity verdicts, so only
 * Timeline asks for them, and Google Wallet: a payment app stays out of the scope until its switch
 * is turned on. The optional features' apps (Photos, Maps, Scanner) are recommended but not ticked by
 * the XApps module; they are asked for when their switch is turned on, and their hooks do nothing
 * while it is off.
 */
final class FeatureScopes {
    static final String SYSTEM = "system";
    private static final String GOOGLE = "com.google.android.googlequicksearchbox";
    private static final String SYSTEM_UI = "com.android.systemui";
    private static final String XIAOAI = "com.miui.voiceassist";
    private static final String[] LAUNCHERS = {"com.miui.home", "com.mi.android.globallauncher"};
    static List<String> required(String feature) {
        return switch (feature) {
            case FeaturePolicy.HEY_GOOGLE, FeaturePolicy.HEY_GOOGLE_DSP -> List.of(SYSTEM, GOOGLE);
            case FeaturePolicy.NAVIGATION -> List.of(SYSTEM, SYSTEM_UI, "com.miui.voiceassist", "com.android.settings", GOOGLE);
            // The tick comes from the system now; XiaoAi only sends it when it is the one answering.
            case FeaturePolicy.CIRCLE_VIBRATE -> List.of(SYSTEM);
            // The gesture choices only refine Circle to Search, which already asks for its scopes.
            case FeaturePolicy.CIRCLE_LONG_PRESS, FeaturePolicy.CIRCLE_SIDE_HOLD, FeaturePolicy.CIRCLE_DOUBLE_TAP -> List.of();
            case FeaturePolicy.TIMELINE -> List.of(TimelineHooks.GMS, TimelineHooks.GSF, TimelineHooks.MAPS);
            case FeaturePolicy.PASSKEY -> List.of(SYSTEM, PasskeyHooks.SETTINGS, PasskeyHooks.SECURITY, PasskeyHooks.SCANNER);
            case FeaturePolicy.PHOTOS_UNLIMITED, FeaturePolicy.PHOTOS_DCIM -> List.of(PhotosUnlimitedHooks.PHOTOS);
            // The companion changes the key setting; system_server is already in every install's scope.
            case FeaturePolicy.POWER_KEY -> List.of(SYSTEM, GOOGLE);
            case FeaturePolicy.LOCATION -> List.of(SYSTEM);
            case FeaturePolicy.GOOGLE_TTS -> List.of(SYSTEM, "com.android.settings");
            case FeaturePolicy.LIVE_CAPTION -> List.of(SYSTEM);
            case FeaturePolicy.GOOGLE_ENTRY -> List.of("com.android.settings");
            case FeaturePolicy.GMS -> List.of(SYSTEM, SYSTEM_UI);
            case FeaturePolicy.LENS, FeaturePolicy.LIVE_TRANSLATE -> List.of(GOOGLE);
            case FeaturePolicy.CAMERA_LENS -> List.of(GOOGLE, "com.android.camera");
            case FeaturePolicy.WALLET -> List.of(SYSTEM, SYSTEM_UI, "com.miui.securitycore", "com.google.android.apps.walletnfcrel");
            case FeaturePolicy.QUICK_ENTRIES -> List.of(SYSTEM, SYSTEM_UI, "com.miui.aod", GOOGLE);
            default -> List.of();
        };
    }

    /**
     * The scopes this phone needs. The launcher is asked for only where it has to answer the double
     * tap itself: its code is Java (HyperOS 2/3) and there is no XiaoAi whose request the system answers.
     */
    static List<String> required(Context context, String feature) {
        if (!FeaturePolicy.CIRCLE_DOUBLE_TAP.equals(feature)) return required(feature);
        if (context == null) return List.of();
        PackageManager pm = context.getPackageManager();
        if (pm == null) return List.of();
        return doubleTapScopes(isInstalled(pm, XIAOAI), pkg -> isHookable(pm, pkg));
    }

    static List<String> doubleTapScopes(boolean xiaoAiInstalled, Predicate<String> hookable) {
        if (xiaoAiInstalled || hookable == null) return List.of();
        for (String pkg : LAUNCHERS) {
            if (hookable.test(pkg)) return List.of(pkg);
        }
        return List.of();
    }

    private static boolean isInstalled(PackageManager pm, String pkg) {
        try {
            pm.getPackageInfo(pkg, 0);
            return true;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private static boolean isHookable(PackageManager pm, String pkg) {
        try {
            ApplicationInfo info = pm.getApplicationInfo(pkg, 0);
            return (info.flags & ApplicationInfo.FLAG_HAS_CODE) != 0;
        } catch (Throwable ignored) {
            return false;
        }
    }
    private FeatureScopes() { }
}

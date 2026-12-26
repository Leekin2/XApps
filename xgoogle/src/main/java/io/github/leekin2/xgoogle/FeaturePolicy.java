package io.github.leekin2.xgoogle;

import android.content.Context;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.lang.reflect.Method;

/** Defaults retain verified features; newly added integrations are opt-in. */
public final class FeaturePolicy {
    public static final String NAVIGATION="navigation", GMS="gms",
            GOOGLE_ENTRY="google_entry", SEARCH_BAR="search_bar", HEY_GOOGLE="hey_google", HEY_GOOGLE_DSP="hey_google_dsp", LENS="lens",
            WALLET="wallet", QUICK_ENTRIES="quick_entries", LIVE_TRANSLATE="live_translate",
            CIRCLE_VIBRATE="circle_vibrate", CAMERA_LENS="camera_lens",
            // Per gesture: on opens Circle to Search, off leaves the gesture to XiaoAi.
            CIRCLE_LONG_PRESS="circle_long_press", CIRCLE_SIDE_HOLD="circle_side_hold", CIRCLE_DOUBLE_TAP="circle_double_tap",
            TIMELINE="timeline", PASSKEY="passkey", PHOTOS_UNLIMITED="photos_unlimited", PHOTOS_DCIM="photos_dcim",
            // HyperOS: long-press power opens Google (on) or the system's own choice, XiaoAi (off).
            POWER_KEY="power_key",
            // Network location and geocoding from Google Play services instead of the ROM's provider.
            LOCATION="location",
            // Route third-party text-to-speech through Google Text-to-Speech instead of Xiaomi's engine.
            GOOGLE_TTS="google_tts",
            // Stage user-installed ASI/PCS as privileged apps and enable the system captions service.
            LIVE_CAPTION="live_caption";

    private static volatile Method currentApplicationMethod;

    public static boolean isSupported(Context context, String key) {
        return DeviceCapabilities.isFeatureSupported(context, DeviceCapabilities.MODULE_XGOOGLE, key);
    }

    public static boolean isSupported(String key) {
        return isSupported(currentApplication(), key);
    }

    public static String unsupportedReasonCode(Context context, String key) {
        return DeviceCapabilities.unsupportedReasonCode(context, DeviceCapabilities.MODULE_XGOOGLE, key);
    }

    public static boolean defaultValue(Context context, String key) {
        if (!isSupported(context, key)) return false;
        if (HEY_GOOGLE_DSP.equals(key)) {
            return !DeviceCapabilities.isTablet() || DeviceCapabilities.hasAdspHotword(context);
        }
        return NAVIGATION.equals(key) || POWER_KEY.equals(key) || CIRCLE_LONG_PRESS.equals(key)
                || CIRCLE_SIDE_HOLD.equals(key) || LENS.equals(key) || LIVE_TRANSLATE.equals(key)
                || GOOGLE_ENTRY.equals(key);
    }

    public static boolean defaultValue(String key) {
        return defaultValue(currentApplication(), key);
    }

    public static boolean effective(Context context, String key, boolean requested, boolean companionReady) {
        if (!requested) return false;
        if (!isSupported(context, key)) return false;
        return !HEY_GOOGLE.equals(key) || companionReady;
    }

    public static boolean effective(String key, boolean requested, boolean companionReady) {
        return effective(currentApplication(), key, requested, companionReady);
    }

    static Context currentApplication() {
        try {
            Method method = currentApplicationMethod;
            if (method == null) {
                method = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                currentApplicationMethod = method;
            }
            return (Context) method.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private FeaturePolicy() {}
}

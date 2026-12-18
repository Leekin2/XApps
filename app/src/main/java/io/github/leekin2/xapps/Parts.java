package io.github.leekin2.xapps;

import android.content.SharedPreferences;
import io.github.leekin2.xapps.common.DeviceCapabilities;

/** XApps' own switches: which module parts run. Kept in LSPosed's remote preferences. */
public final class Parts {
    public static final String GROUP = "xapps";
    public static final String GOOGLE = "google";
    public static final String SECURITY = "security";
    public static final String NOTIFY = "notify";
    public static final String AOD = "aod";

    /**
     * Hardware-aware default for each part: on phones ({@code !isTablet()}), every part including
     * XAod always defaults to {@code true}; on tablets, XAod defaults to {@code hasAodHardware()}.
     */
    public static boolean defaultEnabled(String key) {
        if (AOD.equals(key)) {
            return !DeviceCapabilities.isTablet() || DeviceCapabilities.hasAodHardware();
        }
        return true;
    }

    /** Reads whether a part is enabled, falling back to {@link #defaultEnabled(String)}. */
    public static boolean isEnabled(SharedPreferences prefs, String key) {
        boolean def = defaultEnabled(key);
        if (prefs == null) return def;
        try {
            return prefs.getBoolean(key, def);
        } catch (Throwable ignored) {
            return def;
        }
    }

    private Parts() { }
}

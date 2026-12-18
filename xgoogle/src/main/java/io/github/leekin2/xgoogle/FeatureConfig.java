package io.github.leekin2.xgoogle;

import android.content.Context;
import android.content.SharedPreferences;

public final class FeatureConfig {
    /** LSPosed settings group. */
    public static final String GROUP="xgoogle";
    /** The group's name before XApps; read until the app has moved its settings to GROUP. */
    public static final String OLD_GROUP="coogle";
    private static volatile SharedPreferences preferences;
    public static void attach(SharedPreferences value) { preferences=value; }
    public static boolean enabled(String key) {
        return enabled(FeaturePolicy.currentApplication(), key);
    }
    public static boolean enabled(Context context, String key) {
        if (!FeaturePolicy.isSupported(context, key)) return false;
        SharedPreferences p=preferences;
        boolean def=FeaturePolicy.defaultValue(context, key);
        boolean requested=def;
        boolean companionReady=false;
        if (p!=null) {
            try { requested=p.getBoolean(key,def); }
            catch (RuntimeException ignored) { requested=def; }
            if (requested && FeaturePolicy.HEY_GOOGLE.equals(key)) {
                try { companionReady=p.getBoolean("companion_ready",false); }
                catch (RuntimeException ignored) { companionReady=false; }
            }
        }
        return FeaturePolicy.effective(context, key, requested, companionReady);
    }
    private FeatureConfig() {}
}

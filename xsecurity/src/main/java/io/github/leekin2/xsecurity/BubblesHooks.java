package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.ArrayMap;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.util.List;

/**
 * Expands MIUI Chat Bubbles ({@code BubblesSettings.getDefaultBubbles()}) so every installed
 * launchable app can be selected for bubble notifications, not just Xiaomi's hardcoded China list.
 */
final class BubblesHooks {
    private BubblesHooks() { }

    static void install(Hooks hooks, ClassLoader loader) throws Throwable {
        Class<?> settings = Class.forName("com.miui.bubbles.settings.BubblesSettings", false, loader);
        Class<?> bubbleAppCls = Class.forName("com.miui.bubbles.settings.BubbleApp", false, loader);
        Method getDefault = settings.getDeclaredMethod("getDefaultBubbles");
        Constructor<?> newBubble = bubbleAppCls.getDeclaredConstructor(String.class, int.class);
        newBubble.setAccessible(true);
        Method setChecked = bubbleAppCls.getMethod("setChecked", boolean.class);

        Field ctxField = null;
        Field userField = null;
        for (Field f : settings.getDeclaredFields()) {
            if (f.getType() == Context.class && ctxField == null) { f.setAccessible(true); ctxField = f; }
            if (f.getType() == int.class && f.getName().toLowerCase(java.util.Locale.ROOT).contains("user")) {
                f.setAccessible(true);
                userField = f;
            }
        }
        final Field fCtx = ctxField;
        final Field fUser = userField;

        hooks.install(getDefault, chain -> {
            Object res = chain.proceed();
            if (!(res instanceof ArrayMap<?, ?> rawMap)) return res;
            try {
                @SuppressWarnings("unchecked")
                ArrayMap<String, Object> map = (ArrayMap<String, Object>) rawMap;
                Object self = chain.getThisObject();
                Context ctx = fCtx != null ? (Context) fCtx.get(self) : null;
                if (ctx == null) return res;
                int userId = fUser != null ? fUser.getInt(self) : 0;
                PackageManager pm = ctx.getPackageManager();
                Intent main = new Intent(Intent.ACTION_MAIN).addCategory(Intent.CATEGORY_LAUNCHER);
                List<ResolveInfo> apps = queryForUser(pm, main, userId);
                if (apps != null) {
                    for (ResolveInfo ri : apps) {
                        if (ri.activityInfo == null) continue;
                        String pkg = ri.activityInfo.packageName;
                        if (pkg == null || pkg.isEmpty() || map.containsKey(pkg)) continue;
                        Object item = newBubble.newInstance(pkg, userId);
                        setChecked.invoke(item, false);
                        map.put(pkg, item);
                    }
                }
            } catch (Throwable t) {
                hooks.error("bubbles all apps", t);
            }
            return res;
        });
    }

    private static volatile Method cachedQueryAsUser;

    @SuppressWarnings("unchecked")
    private static List<ResolveInfo> queryForUser(PackageManager pm, Intent intent, int userId) {
        int myUserId = android.os.Process.myUid() / 100_000;
        if (userId < 0 || userId == myUserId) {
            return pm.queryIntentActivities(intent, 0);
        }
        try {
            Method m = cachedQueryAsUser;
            if (m == null) {
                m = pm.getClass().getMethod("queryIntentActivitiesAsUser", Intent.class, int.class, int.class);
                m.setAccessible(true);
                cachedQueryAsUser = m;
            }
            Object out = m.invoke(pm, intent, 0, userId);
            return out instanceof List<?> ? (List<ResolveInfo>) out : java.util.Collections.emptyList();
        } catch (Throwable ignored) {
            return java.util.Collections.emptyList();
        }
    }
}

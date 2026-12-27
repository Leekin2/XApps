package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.content.pm.ResolveInfo;
import android.util.ArrayMap;
import java.lang.reflect.Constructor;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.Collection;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * Message bubbles for every app; HyperOS shows them for a short list of chat apps only. Android 14
 * moved them from the Security app ({@link #install}) to System UI ({@link #installSystemUi}).
 */
final class BubblesHooks {
    private static final String SHELL = "com.android.wm.shell.multitasking.miuifreeform.miuibubbles.";

    private BubblesHooks() { }

    /**
     * Android 14 and later. A small window pinned to the screen edge shows new messages as a bubble
     * when its app is on Xiaomi's list ({@code default_bubble_apps}); other apps get the ordinary
     * pop-up. With the switch on every pinned app counts, and the apps on the list keep the choice
     * made there. The shell's own tables are only read: it reads them from other threads as well,
     * without a lock, so adding to them is not safe.
     */
    static void installSystemUi(Hooks hooks, ClassLoader loader) throws ReflectiveOperationException {
        Class<?> settings;
        try {
            // Initialized before hooking: ART may drop a hook on a static method of a class it has yet to set up.
            settings = Class.forName(SHELL + "settings.MiuiBubbleSettings", true, loader);
        } catch (ClassNotFoundException absent) {
            hooks.info("chat bubbles: this System UI has none");
            return;
        }
        Method shows = settings.getDeclaredMethod("isAppEnableBubbleNotification", String.class, int.class);
        Class<?> bubble = Class.forName(SHELL + "MiuiBubble", false, loader);
        Method packageName = bubble.getMethod("getPackageName");
        Method userId = bubble.getMethod("getUserId");
        Field listed = staticField(settings, Map.class);
        Field pinned = staticField(settings, Set.class);
        hooks.install(shows, chain -> {
            // Runs first because it also drops the windows that are no longer pinned.
            Object stock = chain.proceed();
            if (Boolean.TRUE.equals(stock)) return stock;
            synchronized (settings) {
                return pinnedOffList((Map<?, ?>) listed.get(null), (Collection<?>) pinned.get(null),
                        packageName, userId, (String) chain.getArg(0), (Integer) chain.getArg(1));
            }
        });
        hooks.info("chat bubbles: on for every app pinned to the edge");
    }

    /** True when {@code name} has a pinned window and is not on Xiaomi's list. */
    static boolean pinnedOffList(Map<?, ?> listed, Collection<?> pinned, Method packageName, Method userId,
            String name, int user) throws ReflectiveOperationException {
        if (name == null || listed.containsKey(name)) return false;
        for (Object bubble : pinned) {
            if (name.equals(packageName.invoke(bubble)) && Integer.valueOf(user).equals(userId.invoke(bubble))) return true;
        }
        return false;
    }

    /** The only static field of that kind; the names are not part of any API. */
    static Field staticField(Class<?> owner, Class<?> type) throws NoSuchFieldException {
        Field found = null;
        for (Field field : owner.getDeclaredFields()) {
            if (!Modifier.isStatic(field.getModifiers()) || !type.isAssignableFrom(field.getType())) continue;
            if (found != null) throw new NoSuchFieldException(owner.getName() + ": more than one static " + type.getSimpleName());
            found = field;
        }
        if (found == null) throw new NoSuchFieldException(owner.getName() + ": no static " + type.getSimpleName());
        found.setAccessible(true);
        return found;
    }

    /** Until Android 13: the Security app offers every launchable app in its list, not only Xiaomi's few. */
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

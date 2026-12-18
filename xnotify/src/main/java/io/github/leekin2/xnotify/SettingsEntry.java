package io.github.leekin2.xnotify;

import android.content.ActivityNotFoundException;
import android.content.ComponentName;
import android.content.Context;
import android.content.Intent;
import android.content.pm.PackageManager;
import android.os.Bundle;
import android.util.Log;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import io.github.libxposed.api.XposedInterface;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.lang.reflect.Proxy;
import java.util.ArrayList;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * HyperOS Settings gets XApps rows under Notifications and Control centre (XNotify's notification
 * switches) and AOD / Lock screen (XAod and Lock screen kits), opening XApps' own screens where
 * the choices are stored.
 */
public final class SettingsEntry {
    private static final String TAG = "XNotify";
    private static final String PAGE = "com.android.settings.NotificationControlCenterSettings";
    private static final String[] AOD_PAGES = {
            "com.android.settings.AodAndLockScreenSettings",
            "com.android.settings.security.LockscreenDashboardFragment"
    };
    private static final String VALUE_PREF = "com.android.settingslib.miuisettings.preference.ValuePreference";
    private static final String XAPPS = "io.github.leekin2.xapps";
    private static final String KEY_MORE = "xapps_notification_extras";
    private static final String KEY_AOD = "xapps_aod_extras";
    private static final String KEY_KITS = "xapps_lock_kits";
    private static final String IME_UTILS = "com.android.settings.inputmethod.InputMethodFunctionSelectUtils";
    private static final String KEYBOARD_PAGE = "com.android.settings.language.MiuiLanguageAndInputSettings";
    private static final Object CUSTOM_IME_LOCK = new Object();
    private static final AtomicBoolean INSTALLED = new AtomicBoolean(false);
    private static volatile boolean lastAodRows;

    private SettingsEntry() {
    }

    static void resetForTest() {
        INSTALLED.set(false);
        lastAodRows = false;
    }

    public static boolean install(XposedInterface xposed, ClassLoader loader) throws Exception {
        if (xposed == null || loader == null) return false;
        if (!INSTALLED.compareAndSet(false, true)) return lastAodRows;

        boolean notifyPart = remoteBool(xposed, "xapps", "notify", true);
        boolean aodRow = shouldInstallAodSettingsRows(xposed);
        boolean kitsRow = shouldInstallKitsSettingsRow(xposed);
        boolean keyboard = remoteBool(xposed, "xapps", "security", true)
                && remoteBool(xposed, "xsecurity", "enhanced_keyboard", false);
        lastAodRows = aodRow;

        Map<Method, List<java.util.function.Consumer<Object>>> handlers = new LinkedHashMap<>();
        if (notifyPart) {
            try {
                Class<?> page = Class.forName(PAGE, false, loader);
                Method onCreate = method(page, "onCreate", Bundle.class);
                handlers.computeIfAbsent(onCreate, k -> new ArrayList<>()).add(self -> {
                    if (page.isInstance(self)) {
                        try { addRows(self); } catch (Throwable t) { Log.w(TAG, "Settings rows not added", t); }
                    }
                });
            } catch (Throwable t) {
                Log.w(TAG, "Notification Settings page unavailable: " + PAGE, t);
            }
        }
        // Apply DeviceCapabilities.hasAodHardware() only to the OLED AOD row (KEY_AOD);
        // Lock screen kits (KEY_KITS) remain accessible on LCD tablets via :keyguardeditor.
        if (aodRow || kitsRow) {
            for (String aodClass : AOD_PAGES) {
                try {
                    Class<?> aodPage = Class.forName(aodClass, false, loader);
                    Method aodCreate = method(aodPage, "onCreate", Bundle.class);
                    handlers.computeIfAbsent(aodCreate, k -> new ArrayList<>()).add(self -> {
                        if (aodPage.isInstance(self)) {
                            try { addAodRow(self, loader, kitsRow, aodRow); }
                            catch (Throwable t) { Log.w(TAG, "AOD Settings row not added", t); }
                        }
                    });
                } catch (Throwable t) {
                    Log.w(TAG, "AOD Settings page unavailable: " + aodClass, t);
                }
            }
        }
        // Hook each unique onCreate declaration only once (pages often share a superclass onCreate).
        for (Map.Entry<Method, List<java.util.function.Consumer<Object>>> entry : handlers.entrySet()) {
            List<java.util.function.Consumer<Object>> callbacks = entry.getValue();
            try {
                xposed.hook(entry.getKey()).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                    Object result = chain.proceed();
                    Object self = chain.getThisObject();
                    if (self != null) {
                        for (java.util.function.Consumer<Object> cb : callbacks) cb.accept(self);
                    }
                    return result;
                });
            } catch (Throwable t) {
                Log.w(TAG, "Settings onCreate hook failed for " + entry.getKey(), t);
            }
        }
        if (keyboard) hookNativeKeyboardSettings(xposed, loader);
        return aodRow;
    }

    static boolean shouldInstallAodSettingsRows(XposedInterface xposed) {
        boolean isTablet = DeviceCapabilities.isTablet();
        boolean hasAodHw = DeviceCapabilities.hasAodHardware();
        boolean defaultEnabled = !isTablet || hasAodHw;
        boolean aodPart = remoteBool(xposed, "xapps", "aod", defaultEnabled);
        return shouldInstallAodSettingsRows(isTablet, hasAodHw, aodPart);
    }

    static boolean shouldInstallAodSettingsRows(boolean isTablet, boolean hasAodHardware, boolean aodPartEnabled) {
        if (!isTablet) return aodPartEnabled;
        if (!hasAodHardware && !aodPartEnabled) return false;
        return aodPartEnabled;
    }

    static boolean shouldInstallAodSettingsRows(boolean hasAodHardware, boolean aodPartEnabled) {
        return shouldInstallAodSettingsRows(DeviceCapabilities.isTablet(), hasAodHardware, aodPartEnabled);
    }

    /**
     * Lock screen kits work on LCD devices via :keyguardeditor without OLED AOD hardware, so
     * KEY_KITS must stay accessible on LCD tablets even when Parts.AOD defaults to off.
     */
    static boolean shouldInstallKitsSettingsRow(XposedInterface xposed) {
        if (DeviceCapabilities.isTablet() && !DeviceCapabilities.hasAodHardware()) {
            return remoteBool(xposed, "xapps", "aod", true)
                    || remoteBool(xposed, "xapps", "security", true);
        }
        return remoteBool(xposed, "xapps", "aod", true);
    }

    /**
     * Unlocks Xiaomi's OWN native "Full-screen keyboard optimization" (miui_bottom_manager),
     * keyboard theme sync, and privacy keyboard options inside Settings › Languages & input
     * for Gboard and every third-party keyboard — instead of redirecting out to XApps.
     */
    private static void hookNativeKeyboardSettings(XposedInterface xposed, ClassLoader loader) {
        try {
            // Initialize before hooking static methods so ART <clinit>/FixupStaticTrampolines
            // completes first and does not overwrite our hooks or leave sCustomIme uninitialized.
            Class<?> utils = Class.forName(IME_UTILS, true, loader);
            Field customImeField = null;
            try {
                customImeField = utils.getDeclaredField("sCustomIme");
                customImeField.setAccessible(true);
                addCustomIme(customImeField, "com.google.android.inputmethod.latin");
            } catch (Throwable ignored) { }

            int hooked = 0;
            for (Method m : utils.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class) continue;
                String name = m.getName();
                if ("isMiuiImeBottomSupport".equals(name) || "isMiuiInputMethod".equals(name)) {
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> true);
                    hooked++;
                } else if ("isSupportedPrivacyInputMode".equals(name) || name.startsWith("isSupported")) {
                    // Stock CN Settings calls isMiuiInputMethod() && isSupportedPrivacyInputMode(ctx),
                    // where getApplicationInfo(..., GET_META_DATA).metaData.getBoolean(...) throws
                    // NullPointerException on 3rd-party IMEs without <meta-data> (e.g. OpenBoard/HeliBoard).
                    xposed.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        try {
                            return chain.proceed();
                        } catch (NullPointerException npe) {
                            return Boolean.FALSE;
                        }
                    });
                }
            }
            // Deoptimize callers on InputMethodFunctionSelectUtils and MiuiLanguageAndInputSettings
            // so Android 16/17 ART does not inline isMiuiImeBottomSupport / isMiuiInputMethod.
            for (Method m : utils.getDeclaredMethods()) {
                String name = m.getName();
                if (!"isMiuiImeBottomSupport".equals(name) && !"isMiuiInputMethod".equals(name)
                        && !Modifier.isAbstract(m.getModifiers()) && !Modifier.isNative(m.getModifiers())) {
                    try { xposed.deoptimize(m); } catch (Throwable ignored) { }
                }
            }
            Class<?> kbdPage = null;
            try {
                kbdPage = Class.forName(KEYBOARD_PAGE, false, loader);
                for (Method m : kbdPage.getDeclaredMethods()) {
                    if (Modifier.isAbstract(m.getModifiers()) || Modifier.isNative(m.getModifiers())) continue;
                    String name = m.getName();
                    if ("onCreate".equals(name) || "onResume".equals(name)
                            || name.contains("InputMethod") || name.contains("Ime")
                            || name.contains("Privacy") || name.contains("Miui")) {
                        try { xposed.deoptimize(m); } catch (Throwable ignored) { }
                    }
                }
            } catch (Throwable ignored) { }

            Field imeField = customImeField;
            if (imeField != null && kbdPage != null) {
                try {
                    Method update = method(kbdPage, "updateInputMethodPreferenceViews");
                    Method getContext = kbdPage.getMethod("getContext");
                    Method getCurrentIme = utils.getMethod("getCurrentInputMethod", Context.class);
                    xposed.hook(update).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).intercept(chain -> {
                        try {
                            Object self = chain.getThisObject();
                            Object rawCtx = self == null ? null : getContext.invoke(self);
                            if (rawCtx instanceof Context ctx) {
                                Object rawCur = getCurrentIme.invoke(null, ctx);
                                if (rawCur instanceof String cur && !cur.isEmpty()) addCustomIme(imeField, cur);
                            }
                        } catch (Throwable ignored) { }
                        return chain.proceed();
                    });
                } catch (Throwable ignored) { }
            }
            if (hooked > 0) Log.i(TAG, "HyperOS Settings: native enhanced keyboard options unlocked (" + hooked + ")");
        } catch (Throwable t) {
            Log.w(TAG, "HyperOS Settings: native keyboard unlock unavailable", t);
        }
    }

    @SuppressWarnings("unchecked")
    private static void addCustomIme(Field field, String pkg) throws IllegalAccessException {
        synchronized (CUSTOM_IME_LOCK) {
            Object list = field.get(null);
            if (!(list instanceof List)) return;
            List<String> custom = (List<String>) list;
            if (custom.contains(pkg)) return;
            if (!Modifier.isFinal(field.getModifiers())) {
                Class<?> fieldType = field.getType();
                if (fieldType.isAssignableFrom(CopyOnWriteArrayList.class)) {
                    List<String> copy = new CopyOnWriteArrayList<>(custom);
                    copy.add(pkg);
                    field.set(null, copy);
                    return;
                }
                if (fieldType.isAssignableFrom(ArrayList.class)) {
                    List<String> copy = new ArrayList<>(custom);
                    copy.add(pkg);
                    field.set(null, copy);
                    return;
                }
            }
            try {
                custom.add(pkg);
            } catch (UnsupportedOperationException ignored) { }
        }
    }

    private static boolean remoteBool(XposedInterface xposed, String group, String key, boolean byDefault) {
        try { return xposed.getRemotePreferences(group).getBoolean(key, byDefault); } catch (Throwable t) { return byDefault; }
    }

    private static void addAodRow(Object fragment, ClassLoader loader, boolean showKits, boolean showAod) throws Exception {
        if (!showKits && !showAod) return;
        Context context = (Context) fragment.getClass().getMethod("getContext").invoke(fragment);
        if (context == null) return;
        Method find = method(fragment.getClass(), "findPreference", CharSequence.class);
        boolean hasKits = !showKits || find.invoke(fragment, KEY_KITS) != null;
        boolean hasAod = !showAod || find.invoke(fragment, KEY_AOD) != null;
        if (hasKits && hasAod) return;
        Object section = find.invoke(fragment, "lock_screen_display_category");
        if (section == null) section = find.invoke(fragment, "others_category");
        if (section == null) section = method(fragment.getClass(), "getPreferenceScreen").invoke(fragment);
        if (section == null) return;
        Class<?> rowType = Class.forName(VALUE_PREF, false, loader);
        String[] t = aodTexts(context);
        if (!hasKits) add(section, row(rowType, context, KEY_KITS, t[2], t[3], "io.github.leekin2.xsecurity.KitsActivity"));
        if (!hasAod) add(section, row(rowType, context, KEY_AOD, t[0], t[1], "io.github.leekin2.xsecurity.AodActivity"));
    }

    private static void addRows(Object fragment) throws Exception {
        Context context = (Context) fragment.getClass().getMethod("getContext").invoke(fragment);
        if (context == null) return;
        Method find = method(fragment.getClass(), "findPreference", CharSequence.class);
        Object section = find.invoke(fragment, "notification_settings");
        if (section == null) return;
        if (find.invoke(fragment, KEY_MORE) != null) return;
        // Same row type as the page's own "Notification animation" row, so it looks native.
        Object sample = find.invoke(fragment, "notification_light_effect");
        if (sample == null) sample = find.invoke(fragment, "notification_managing");
        if (sample == null) return;
        Class<?> rowType = sample.getClass();
        String[] t = texts(context);
        add(section, row(rowType, context, KEY_MORE, t[0], t[1], "io.github.leekin2.xnotify.SettingsActivity"));
    }

    private static Object row(Class<?> type, Context context, String key, String title, String summary, String activity) throws Exception {
        Intent intent = new Intent().setComponent(new ComponentName(XAPPS, activity))
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK);
        PackageManager pm = context.getPackageManager();
        if (pm == null || pm.resolveActivity(intent, 0) == null) return null;
        Object row = type.getConstructor(Context.class).newInstance(context);
        method(type, "setKey", String.class).invoke(row, key);
        method(type, "setTitle", CharSequence.class).invoke(row, title);
        method(type, "setSummary", CharSequence.class).invoke(row, summary);
        if (!attachSafeClickListener(type, row, context, intent)) {
            method(type, "setIntent", Intent.class).invoke(row, intent);
        }
        return row;
    }

    private static boolean attachSafeClickListener(Class<?> type, Object row, Context context, Intent intent) {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            for (Method m : c.getDeclaredMethods()) {
                if (!"setOnPreferenceClickListener".equals(m.getName()) || m.getParameterCount() != 1) continue;
                Class<?> listenerType = m.getParameterTypes()[0];
                if (!listenerType.isInterface()) continue;
                try {
                    m.setAccessible(true);
                    Object listener = Proxy.newProxyInstance(
                            listenerType.getClassLoader(),
                            new Class<?>[]{listenerType},
                            (proxy, method, args) -> {
                                String name = method.getName();
                                if ("onPreferenceClick".equals(name)) {
                                    try {
                                        context.startActivity(intent);
                                    } catch (Throwable t) {
                                        Log.w(TAG, "Failed to open XApps settings screen", t);
                                    }
                                    return Boolean.TRUE;
                                }
                                if ("hashCode".equals(name) && method.getParameterCount() == 0) {
                                    return System.identityHashCode(proxy);
                                }
                                if ("equals".equals(name) && method.getParameterCount() == 1) {
                                    return args != null && args[0] == proxy;
                                }
                                if ("toString".equals(name) && method.getParameterCount() == 0) {
                                    return "XNotifySettingsClickListener";
                                }
                                Class<?> ret = method.getReturnType();
                                if (ret == boolean.class) return Boolean.FALSE;
                                if (ret == int.class) return 0;
                                return null;
                            });
                    m.invoke(row, listener);
                    return true;
                } catch (Throwable ignored) {
                }
            }
        }
        return false;
    }

    private static void add(Object group, Object row) throws Exception {
        if (group == null || row == null) return;
        for (Method m : group.getClass().getMethods()) {
            if (m.getName().equals("addPreference") && m.getParameterCount() == 1
                    && m.getParameterTypes()[0].isInstance(row)) {
                m.invoke(group, row);
                return;
            }
        }
    }

    private static Method method(Class<?> type, String name, Class<?>... params) throws NoSuchMethodException {
        for (Class<?> c = type; c != null; c = c.getSuperclass()) {
            try {
                Method m = c.getDeclaredMethod(name, params);
                m.setAccessible(true);
                return m;
            } catch (NoSuchMethodException ignored) {
            }
        }
        throw new NoSuchMethodException(name);
    }

    /** Extras title and summary in the device language. */
    private static String[] texts(Context context) {
        switch (Texts.primaryLocale(context).getLanguage()) {
            case "tr":
                return new String[] {"Bildirim eklentileri", "Parçacıklı temizleme, canlı şarj ve müzik adası (XApps)"};
            case "ru":
                return new String[] {"Дополнения уведомлений", "Очистка частицами, мощность зарядки и музыка на острове (XApps)"};
            case "es":
                return new String[] {"Extras de notificaciones", "Borrado con partículas, carga y música en la isla (XApps)"};
            case "zh":
                return new String[] {"通知扩展", "粒子清除动画、实时充电功率与音乐岛（XApps）"};
            default:
                return new String[] {"Notification extras", "Particle clear-all, live charging and music island (XApps)"};
        }
    }

    private static String[] aodTexts(Context context) {
        switch (Texts.primaryLocale(context).getLanguage()) {
            case "tr":
                return new String[] {"Her zaman açık ekran eklentileri (XAod)", "Zamanlayıcı, pil sınırı, kenar ışığı, şarj bilgisi, çalan şarkı ve kitler (XApps)",
                        "Kilit ekranı kitleri", "Saatin altına tarih, hava, alarm, pil ve daha fazlasını ekleyin (XApps)"};
            case "ru":
                return new String[] {"Дополнения AOD (XAod)", "Таймер, порог заряда, подсветка краёв, зарядка, музыка и виджеты (XApps)",
                        "Виджеты экрана блокировки", "Дата, погода, будильник, батарея и другое под часами (XApps)"};
            case "es":
                return new String[] {"Extras de pantalla siempre activa (XAod)", "Temporizador, límite de batería, brillo de borde, carga, música y kits (XApps)",
                        "Kits de pantalla de bloqueo", "Fecha, tiempo, alarma, batería y más bajo el reloj (XApps)"};
            case "zh":
                return new String[] {"息屏显示扩展（XAod）", "定时关闭、电量下限、边缘光效、充电信息、正在播放与小组件（XApps）",
                        "锁屏小组件", "在时钟下方添加日期、天气、闹钟、电量等（XApps）"};
            default:
                return new String[] {"Always-on display extras (XAod)", "Timer, battery cutoff, edge glow, charging info, now playing and kits (XApps)",
                        "Lock screen kits", "Add date, weather, alarm, battery and more under the clock (XApps)"};
        }
    }
}

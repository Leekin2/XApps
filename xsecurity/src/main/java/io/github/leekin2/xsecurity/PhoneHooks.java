package io.github.leekin2.xsecurity;

import android.content.Context;
import android.os.PersistableBundle;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;

/**
 * Phone app (com.android.phone).
 * - SIM_MENUS: Keeps Xiaomi's own "carrier check disabled" switches for VoLTE and VoWiFi on —
 *   the ones its secret codes *#*#86583#*#* and *#*#869434#*#* toggle.
 * - BACKUP_CALLING: Cross-SIM VoWiFi CarrierConfig, ImsManager platform support, TeleService
 *   Voice Link UI unlock, and QCOM Cross-SIM IMS toggle sync so one SIM's Wi-Fi Calling / IMS
 *   can route over the other SIM's mobile data when Wi-Fi is absent.
 */
final class PhoneHooks {
    private static final String INJECTOR = "com.android.phone.CarrierConfigLoaderInjector";
    private static final String IMS_UTILS = "com.android.phone.MiuiImsPhoneUtils";
    private static final String CARRIER_CONFIG_LOADER = "com.android.phone.CarrierConfigLoader";
    private static final String IMS_MANAGER = "com.android.ims.ImsManager";
    private static final String MIUI_PHONE_UTILS = "com.android.phone.MiuiPhoneUtils";
    private static final String FIVE_G_CLOUD = "com.android.phone.FiveGCloudController";
    private static final String IMS_ADAPTER = "com.android.services.telephony.ims.ImsAdapter";
    private static final String WIFI_CALL_SWITCH_VIEW = "com.android.phone.settings.WifiCallSwitchView";
    private static final String PHONE_ADAPTER = "com.android.phone.PhoneAdapter";
    private static final String QC_VOICE_LINK = "com.android.phone.QcVoiceLinkController";

    private static final String KEY_CROSS_SIM_IMS_AVAILABLE = "carrier_cross_sim_ims_available_bool";
    private static final String KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC = "enable_cross_sim_calling_on_opportunistic_data_bool";
    private static final String KEY_CARRIER_WFC_IMS_AVAILABLE = "carrier_wfc_ims_available_bool";
    private static final String KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING = "carrier_volte_override_wfc_provisioning_bool";
    private static final String KEY_SUPPORT_VOICE_LINK_SCENE = "config_support_voice_link_scene";

    private volatile Method imsGetInstance;
    private volatile Method imsSetCrossSim;
    private volatile Method adapterIsCrossSimEnabledByUser;
    private volatile Method currentAppMethod;

    private final Hooks hooks;
    private final ClassLoader loader;

    PhoneHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        boolean simMenus = Features.enabled(Features.SIM_MENUS);
        boolean backupCalling = Features.enabled(Features.BACKUP_CALLING);
        if (!simMenus && !backupCalling) return;

        if (simMenus) installSimMenus();
        if (backupCalling) installBackupCalling(simMenus);
    }

    private void installSimMenus() {
        try {
            Class<?> injector = Class.forName(INJECTOR, false, loader);
            Method volte = injector.getDeclaredMethod("isVolteForceEnabled", Context.class);
            Method vowifi = injector.getDeclaredMethod("isVoWifiForceEnabled", Context.class);
            Method support = Class.forName(IMS_UTILS, false, loader)
                    .getDeclaredMethod("supportSecretCodeForVolteAndWfc", PersistableBundle.class);
            if (volte.getReturnType() != boolean.class || vowifi.getReturnType() != boolean.class
                    || support.getReturnType() != boolean.class) {
                throw new IllegalStateException("Unknown phone app methods");
            }
            hooks.constant(volte, true);
            hooks.constant(vowifi, true);
            // Without this the boot-time config pass sees "unsupported" and skips the overrides.
            hooks.constant(support, true);
            // Small static callers can be JIT-inlined; keep the config pass interpreted.
            for (Method method : injector.getDeclaredMethods()) {
                if (method.getName().equals("updateVoLTECarrierConfig")) hooks.deoptimize(method);
            }
            hooks.info("phone: VoLTE / VoWiFi SIM menus ready");
        } catch (Throwable failure) {
            hooks.error("phone: SIM menus unavailable; stock settings kept", failure);
        }
    }

    private void installBackupCalling(boolean simMenusActive) {
        int hooked = 0;
        try {
            Class<?> configLoader = Class.forName(CARRIER_CONFIG_LOADER, false, loader);
            for (Method method : configLoader.getDeclaredMethods()) {
                String name = method.getName();
                if (Modifier.isAbstract(method.getModifiers())) continue;
                if (("getConfigForSubIdWithFeature".equals(name) || "getConfigForSubId".equals(name))
                        && method.getReturnType() == PersistableBundle.class) {
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (res instanceof PersistableBundle orig && Features.enabled(Features.BACKUP_CALLING)) {
                            return withBackupCallingKeys(orig);
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("updateConfigForPhoneId".equals(name)
                        || "notifyConfigChangedForSubId".equals(name)
                        || "broadcastConfigChangedIntent".equals(name)
                        || "onConfigurationChanged".equals(name)) {
                    hooks.deoptimize(method);
                }
            }
        } catch (Throwable failure) {
            hooks.error("phone: Backup Calling CarrierConfigLoader unavailable", failure);
        }

        // Keep CarrierConfigLoaderInjector from stripping WFC/Cross-SIM keys when SIM_MENUS is off.
        try {
            Class<?> injector = Class.forName(INJECTOR, false, loader);
            for (Method method : injector.getDeclaredMethods()) {
                if (!"updateVoLTECarrierConfig".equals(method.getName())
                        || Modifier.isAbstract(method.getModifiers())) continue;
                if (!simMenusActive) hooks.deoptimize(method);
                hooks.install(method, chain -> {
                    Object res = chain.proceed();
                    if (Features.enabled(Features.BACKUP_CALLING)) {
                        for (Object arg : chain.getArgs()) {
                            if (arg instanceof PersistableBundle bundle) {
                                try { putBackupCallingKeys(bundle); } catch (Throwable ignored) { }
                            }
                        }
                    }
                    return res;
                });
                hooked++;
            }
        } catch (Throwable ignored) { }

        Class<?> imsMgr = loadOptionalClass(IMS_MANAGER);
        if (imsMgr != null) {
            for (Method method : imsMgr.getDeclaredMethods()) {
                if ("isCrossSimEnabledByPlatform".equals(method.getName())
                        && method.getReturnType() == boolean.class
                        && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.install(method, chain ->
                            Features.enabled(Features.BACKUP_CALLING) ? true : chain.proceed());
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        }

        hooked += hookTeleServiceVoiceLink();

        if (hooked > 0) {
            hooks.info("phone: Backup Calling (Cross-SIM VoWiFi) ready (" + hooked + " hooks)");
        } else {
            hooks.error("phone: Backup Calling targets not found", new NoSuchMethodException("Backup Calling"));
        }
    }

    private int hookTeleServiceVoiceLink() {
        int hooked = 0;

        // 1. Unlock TeleService Voice Link ("Data-assisted calling") feature support.
        try {
            Class<?> utils = Class.forName(MIUI_PHONE_UTILS, false, loader);
            for (Method method : utils.getDeclaredMethods()) {
                if ("isSupportVoiceLinkFeature".equals(method.getName())
                        && method.getReturnType() == boolean.class
                        && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.install(method, chain ->
                            Features.enabled(Features.BACKUP_CALLING) ? true : chain.proceed());
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }

        // 2. Defeat cloud kill-switch for voice_link_feature.
        try {
            Class<?> cloud = Class.forName(FIVE_G_CLOUD, false, loader);
            for (Method method : cloud.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if ("isFeatureDisabledByCloud".equals(method.getName())
                        && method.getReturnType() == boolean.class
                        && p.length == 1 && p[0] == String.class
                        && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.install(method, chain -> {
                        if (Features.enabled(Features.BACKUP_CALLING)
                                && "voice_link_feature".equals(chain.getArg(0))) {
                            return false;
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }

        try {
            Class<?> adapter = Class.forName(IMS_ADAPTER, false, loader);
            for (Method method : adapter.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if ("setCrossSimCallingDisabledByCloud".equals(method.getName())
                        && method.getReturnType() == void.class
                        && p.length == 1 && p[0] == Context.class
                        && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.install(method, chain ->
                            Features.enabled(Features.BACKUP_CALLING) ? null : chain.proceed());
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }

        // 3. Defeat per-carrier hide/disable list in WifiCallSwitchView.
        try {
            Class<?> switchView = Class.forName(WIFI_CALL_SWITCH_VIEW, false, loader);
            for (Method method : switchView.getDeclaredMethods()) {
                String name = method.getName();
                if (Modifier.isAbstract(method.getModifiers())) continue;
                Class<?>[] p = method.getParameterTypes();
                if ("shouldHideVoiceLinkButton".equals(name)
                        && method.getReturnType() == boolean.class
                        && p.length == 1 && p[0] == int.class) {
                    hooks.install(method, chain ->
                            Features.enabled(Features.BACKUP_CALLING) ? false : chain.proceed());
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("updateVoiceLinkUI".equals(name)) {
                    hooks.deoptimize(method);
                }
            }
        } catch (Throwable ignored) { }

        // 4. QCOM CN ROM: persist ImsManager.setCrossSimCallingEnabled(enabled) directly when toggled
        // without calling VoiceLinkController.init() (which on CN/smart_dual_sim tears Cross-SIM down).
        try {
            Class<?> phoneAdapter = Class.forName(PHONE_ADAPTER, false, loader);
            for (Method method : phoneAdapter.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if ("setCrossSimCallingEnabled".equals(method.getName())
                        && p.length == 3 && p[0] == Context.class
                        && p[1] == int.class && p[2] == boolean.class
                        && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (Features.enabled(Features.BACKUP_CALLING)) {
                            Context ctx = chain.getArg(0) instanceof Context c ? c : null;
                            int slotId = chain.getArg(1) instanceof Integer s ? s : -1;
                            boolean enabled = Boolean.TRUE.equals(chain.getArg(2));
                            if (ctx != null && slotId >= 0) {
                                applyImsCrossSim(ctx, slotId, enabled);
                            }
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }

        // 5. Global ROM safety: prevent QcVoiceLinkController from turning off user-enabled Cross-SIM.
        try {
            Class<?> qcVoiceLink = Class.forName(QC_VOICE_LINK, false, loader);
            for (Method method : qcVoiceLink.getDeclaredMethods()) {
                Class<?>[] p = method.getParameterTypes();
                if ("setVodataFeature".equals(method.getName())
                        && p.length == 3 && p[0] == int.class
                        && p[1] == boolean.class && p[2] == boolean.class
                        && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.install(method, chain -> {
                        if (Features.enabled(Features.BACKUP_CALLING)
                                && Boolean.FALSE.equals(chain.getArg(1))
                                && chain.getArg(0) instanceof Integer slotId && slotId >= 0) {
                            Context ctx = resolveContext(chain.getThisObject());
                            if (ctx != null && isCrossSimEnabledByUser(ctx, slotId)) {
                                return null;
                            }
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }

        return hooked;
    }

    private Class<?> loadOptionalClass(String name) {
        try { return Class.forName(name, false, loader); }
        catch (ClassNotFoundException ignored) { }
        try { return Class.forName(name, false, PhoneHooks.class.getClassLoader()); }
        catch (ClassNotFoundException ignored) { }
        return null;
    }

    private void applyImsCrossSim(Context ctx, int slotId, boolean enabled) {
        try {
            Method getInst = imsGetInstance;
            Method setCross = imsSetCrossSim;
            if (getInst == null || setCross == null) {
                Class<?> imsMgr = loadOptionalClass(IMS_MANAGER);
                if (imsMgr == null) return;
                getInst = imsMgr.getMethod("getInstance", Context.class, int.class);
                setCross = imsMgr.getMethod("setCrossSimCallingEnabled", boolean.class);
                imsGetInstance = getInst;
                imsSetCrossSim = setCross;
            }
            Object mgr = getInst.invoke(null, ctx, slotId);
            if (mgr != null) setCross.invoke(mgr, enabled);
        } catch (Throwable ignored) { }
    }

    private boolean isCrossSimEnabledByUser(Context ctx, int slotId) {
        try {
            Method m = adapterIsCrossSimEnabledByUser;
            if (m == null) {
                Class<?> phoneAdapter = Class.forName(PHONE_ADAPTER, false, loader);
                m = phoneAdapter.getDeclaredMethod("isCrossSimCallingEnabledByUser", Context.class, int.class);
                m.setAccessible(true);
                adapterIsCrossSimEnabledByUser = m;
            }
            return Boolean.TRUE.equals(m.invoke(null, ctx, slotId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Context resolveContext(Object instance) {
        for (Class<?> cls = instance == null ? null : instance.getClass(); cls != null; cls = cls.getSuperclass()) {
            for (Field f : cls.getDeclaredFields()) {
                if (Context.class.isAssignableFrom(f.getType())) {
                    try {
                        f.setAccessible(true);
                        Object v = f.get(instance);
                        if (v instanceof Context c) return c;
                    } catch (Throwable ignored) { }
                }
            }
        }
        try {
            Method m = currentAppMethod;
            if (m == null) {
                m = Class.forName("android.app.ActivityThread").getMethod("currentApplication");
                currentAppMethod = m;
            }
            return (Context) m.invoke(null);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static PersistableBundle withBackupCallingKeys(PersistableBundle orig) {
        if (orig.getBoolean(KEY_CROSS_SIM_IMS_AVAILABLE, false)
                && orig.getBoolean(KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC, false)
                && orig.getBoolean(KEY_CARRIER_WFC_IMS_AVAILABLE, false)
                && orig.getBoolean(KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING, false)
                && orig.getInt(KEY_SUPPORT_VOICE_LINK_SCENE, 0) == 31) {
            return orig;
        }
        // Clone so shared/cached or PersistableBundle.EMPTY instances are never mutated in place.
        PersistableBundle copy = new PersistableBundle(orig);
        putBackupCallingKeys(copy);
        return copy;
    }

    private static void putBackupCallingKeys(PersistableBundle bundle) {
        bundle.putBoolean(KEY_CROSS_SIM_IMS_AVAILABLE, true);
        bundle.putBoolean(KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC, true);
        bundle.putBoolean(KEY_CARRIER_WFC_IMS_AVAILABLE, true);
        bundle.putBoolean(KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING, true);
        bundle.putInt(KEY_SUPPORT_VOICE_LINK_SCENE, 31);
    }
}

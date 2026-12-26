package io.github.leekin2.xsecurity;

import android.app.Application;
import android.content.BroadcastReceiver;
import android.content.Context;
import android.content.Intent;
import android.content.IntentFilter;
import android.content.SharedPreferences;
import android.os.Binder;
import android.os.PersistableBundle;
import android.provider.Settings;
import android.telephony.CarrierConfigManager;
import android.telephony.SubscriptionInfo;
import android.telephony.SubscriptionManager;
import java.io.File;
import java.lang.reflect.Field;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.concurrent.atomic.AtomicBoolean;

/**
 * Phone app (com.android.phone).
 * - SIM_MENUS: Keeps Xiaomi's hidden SIM & 5G carrier-check overrides on across reboots —
 *   VoLTE (*#*#86583#*#*), VoWiFi (*#*#869434#*#*), 5G SA / Standalone (*#*#726633#*#*),
 *   secondary-SIM 5G SA (*#*#842372#*#*), VoNR (*#*#8667#*#*), 5G switch & preferred network
 *   type (*#*#54638#*#* / *#*#34834#*#*), 5G carrier aggregation (NR-CA), Allow 2G switch,
 *   and Preferred Networks / UPLMN (*#*#46361#*#*). Each extra menu remains gated by hardware
 *   capability checks so unsupported devices never get broken toggles.
 * - BACKUP_CALLING: Cross-SIM VoWiFi & home/roaming WFC CarrierConfig, ImsManager &
 *   PhoneInterfaceManager hooks, TeleService Voice Link UI unlock, dynamic QCOM
 *   qti-telephony-common PathClassLoader hook for C_IWLAN boot sync, and QCOM Cross-SIM IMS
 *   toggle sync so one SIM's Wi-Fi Calling / IMS can route over the other SIM's mobile data
 *   when Wi-Fi is absent (including while the voice SIM is OOS or roaming).
 */
final class PhoneHooks {
    private static final String INJECTOR = "com.android.phone.CarrierConfigLoaderInjector";
    private static final String IMS_UTILS = "com.android.phone.MiuiImsPhoneUtils";
    private static final String CARRIER_CONFIG_LOADER = "com.android.phone.CarrierConfigLoader";
    private static final String PHONE_INTERFACE_MANAGER = "com.android.phone.PhoneInterfaceManager";
    private static final String IMS_MANAGER = "com.android.ims.ImsManager";
    private static final String MIUI_PHONE_UTILS = "com.android.phone.MiuiPhoneUtils";
    private static final String FIVE_G_UTILS = "com.android.phone.utils.FiveGUtils";
    private static final String FIVE_G_MANAGER_BASE = "com.android.phone.FiveGManagerBase";
    private static final String NETWORK_MODE_MANAGER = "com.android.phone.NetworkModeManager";
    private static final String DEFAULT_SIM_MANAGER = "miui.telephony.DefaultSimManager";
    private static final String MIUI_TELEPHONY_MANAGER = "miui.telephony.TelephonyManager";
    private static final String FIVE_G_CLOUD = "com.android.phone.FiveGCloudController";
    private static final String TELEPHONY_CLOUD = "com.android.phone.CloudController.TelephonyCloudController";
    private static final String MIUI_TELEPHONY = "miui.telephony.MiuiTelephony";
    private static final String IMS_ADAPTER = "com.android.services.telephony.ims.ImsAdapter";
    private static final String WIFI_CALL_SWITCH_VIEW = "com.android.phone.settings.WifiCallSwitchView";
    private static final String PHONE_ADAPTER = "com.android.phone.PhoneAdapter";
    private static final String QC_VOICE_LINK = "com.android.phone.QcVoiceLinkController";
    private static final String TELEPHONY_COMPONENT_FACTORY =
            "com.android.internal.telephony.TelephonyComponentFactory";
    private static final String TELEPHONY_INJECTED_COMPONENTS =
            "com.android.internal.telephony.TelephonyComponentFactory$InjectedComponents";
    private static final String QTI_DATA_NETWORK_CONTROLLER =
            "com.qualcomm.qti.internal.telephony.data.QtiDataNetworkController";
    private static final String QTI_EXT_PHONE_OBSERVER =
            "com.qualcomm.qti.internal.telephony.data.QtiDataNetworkController$PhoneExtPhoneEventObserver";
    private static final String EXT_TELEPHONY_MANAGER = "com.qti.extphone.ExtTelephonyManager";

    private static final int WFC_MODE_CELLULAR_PREFERRED = 1;
    private static final int WFC_MODE_WIFI_PREFERRED = 2;
    private static final String WFC_BACKUP_PREFS = "xsecurity_wfc_backup";

    private static final String KEY_CROSS_SIM_IMS_AVAILABLE = "carrier_cross_sim_ims_available_bool";
    private static final String KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC = "enable_cross_sim_calling_on_opportunistic_data_bool";
    private static final String KEY_CARRIER_WFC_IMS_AVAILABLE = "carrier_wfc_ims_available_bool";
    private static final String KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING = "carrier_volte_override_wfc_provisioning_bool";
    private static final String KEY_CARRIER_DEFAULT_WFC_IMS_MODE = "carrier_default_wfc_ims_mode_int";
    private static final String KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED = "carrier_default_wfc_ims_roaming_enabled_bool";
    private static final String KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_MODE = "carrier_default_wfc_ims_roaming_mode_int";
    private static final String KEY_EDITABLE_WFC_MODE = "editable_wfc_mode_bool";
    private static final String KEY_EDITABLE_WFC_ROAMING_MODE = "editable_wfc_roaming_mode_bool";
    private static final String KEY_EXTRA_SHOW_ROAMING_WFC_MODE = "extra_show_roaming_wfc_mode_option";
    private static final String KEY_HIDE_WFC_MODE_OPTION = "hide_wfc_mode_option";
    private static final String KEY_HIDE_WFC_MODE_IN_ROAMING = "hide_wfc_mode_option_in_roaming";
    private static final String KEY_CARRIER_HIDE_WFC = "carrier_hide_wfc_bool";
    private static final String KEY_CROSS_SIM_SPN_FORMAT = "cross_sim_spn_format_int";
    private static final String KEY_SUPPORT_VOICE_LINK_SCENE = "config_support_voice_link_scene";
    private static final String KEY_SHOW_VONR_ICON_IN_STATUSBAR = "config_show_vonr_icon_in_statusbar";

    private volatile Method imsGetInstance;
    private volatile Method imsSetCrossSim;
    private volatile Method imsIsWfcEnabledByUser;
    private volatile Method imsIsWfcRoamingEnabledByUser;
    private volatile Method imsIsCrossSimEnabledByUser;
    private volatile Method imsSetWfcRoamingSetting;
    private volatile Method imsGetWfcMode;
    private volatile Method imsSetWfcMode;
    private volatile Method adapterGetInstance;
    private volatile Method adapterIsCrossSimEnabledByUser;
    private volatile Method phoneInterfaceGetSlotIndex;
    private volatile Method currentAppMethod;
    private volatile Field qtiCiwlanByPlatformField;
    private volatile Field qtiPhoneField;
    private volatile Method phoneGetContext;
    private volatile Method phoneGetSubId;
    private volatile Method phoneGetPhoneId;
    private volatile Method miuiIs5gSaSupported;
    private volatile Method fiveGUtilsIsVoNrSupported;
    private volatile boolean fiveGUtilsIsVoNrTakesSlot;
    private volatile Method fiveGUtilsIsDualSaSupported;
    private volatile Method defaultDataSlotIdMethod;
    private volatile Method fiveGMgrGetInstance;
    private volatile Method fiveGMgrIsUserFiveGEnabled;
    private volatile Method miuiTmGetDefault;
    private volatile Method miuiTmIsNrCaSupported;
    private volatile Boolean cachedMtkOrXring;
    private final ThreadLocal<Boolean> readingRawWfcMode = new ThreadLocal<>();
    private final ThreadLocal<Boolean> syncingCrossSim = new ThreadLocal<>();
    private final AtomicBoolean qtiDncHooked = new AtomicBoolean(false);

    private final Hooks hooks;
    private final ClassLoader loader;

    PhoneHooks(Hooks hooks, ClassLoader loader) { this.hooks = hooks; this.loader = loader; }

    void install() {
        if (!Features.allowTelephony()) return;
        boolean simMenus = Features.enabled(Features.SIM_MENUS);
        boolean imsIcons = Features.enabled(Features.IMS_ICONS);
        boolean backupCalling = Features.enabled(Features.BACKUP_CALLING);
        if (!backupCalling) restoreWfcWhenOff();
        if (!simMenus && !imsIcons && !backupCalling) return;

        if (simMenus) installSimMenus();
        int carrierConfigHooks = hookCarrierConfig(simMenus);
        if (backupCalling) installBackupCalling(carrierConfigHooks);
    }

    private void installSimMenus() {
        int coreHooked = 0;
        Class<?> injector = loadOptionalClass(INJECTOR);
        if (injector != null) {
            try {
                Method volte = injector.getDeclaredMethod("isVolteForceEnabled", Context.class);
                if (volte.getReturnType() == boolean.class) {
                    hooks.constant(volte, true);
                    coreHooked++;
                }
            } catch (Throwable failure) {
                hooks.error("phone: isVolteForceEnabled unavailable", failure);
            }
            try {
                Method vowifi = injector.getDeclaredMethod("isVoWifiForceEnabled", Context.class);
                if (vowifi.getReturnType() == boolean.class) {
                    hooks.constant(vowifi, true);
                    coreHooked++;
                }
            } catch (Throwable failure) {
                hooks.error("phone: isVoWifiForceEnabled unavailable", failure);
            }
            try {
                // Small static callers can be JIT-inlined; keep the config pass interpreted.
                for (Method method : injector.getDeclaredMethods()) {
                    if (method.getName().equals("updateVoLTECarrierConfig")) hooks.deoptimize(method);
                }
            } catch (Throwable ignored) { }
            try {
                Method uplmn = injector.getDeclaredMethod("isShowUPlmnPreference", Context.class);
                if (uplmn.getReturnType() == boolean.class) {
                    hooks.install(uplmn, chain ->
                            Features.enabled(Features.SIM_MENUS) ? true : chain.proceed());
                    hooks.deoptimize(uplmn);
                    coreHooked++;
                }
            } catch (Throwable ignored) { }
        }
        Class<?> imsUtils = loadOptionalClass(IMS_UTILS);
        if (imsUtils != null) {
            try {
                Method support = imsUtils.getDeclaredMethod("supportSecretCodeForVolteAndWfc", PersistableBundle.class);
                if (support.getReturnType() == boolean.class) {
                    // Without this the boot-time config pass sees "unsupported" and skips the overrides.
                    hooks.constant(support, true);
                    coreHooked++;
                }
            } catch (Throwable failure) {
                hooks.error("phone: supportSecretCodeForVolteAndWfc(PersistableBundle) unavailable", failure);
            }
            try {
                // Also keep the zero-arg and slot-arg secret-code checks unlocked.
                for (Method m : imsUtils.getDeclaredMethods()) {
                    if (!"supportSecretCodeForVolteAndWfc".equals(m.getName())
                            || m.getReturnType() != boolean.class
                            || Modifier.isAbstract(m.getModifiers())) continue;
                    Class<?>[] p = m.getParameterTypes();
                    if (p.length == 0 || (p.length == 1 && p[0] == int.class)) {
                        hooks.install(m, chain ->
                                Features.enabled(Features.SIM_MENUS) ? true : chain.proceed());
                        hooks.deoptimize(m);
                        coreHooked++;
                    }
                }
            } catch (Throwable ignored) { }
        }

        int extraHooked = 0;
        try {
            extraHooked = installHidden5gAndSimMenus();
        } catch (Throwable failure) {
            hooks.error("phone: hidden 5G/SIM menus unavailable", failure);
        }
        if (coreHooked > 0 || extraHooked > 0) {
            hooks.info("phone: VoLTE / VoWiFi / 5G SA / VoNR SIM menus ready (core="
                    + coreHooked + ", extra=" + extraHooked + ")");
        } else {
            hooks.error("phone: SIM menus unavailable; stock settings kept",
                    new NoSuchMethodException("SIM menus"));
        }
    }

    /**
     * Unlocks Xiaomi's hidden 5G SA (*#*#726633#*#*), vice-SIM 5G SA (*#*#842372#*#*),
     * VoNR (*#*#8667#*#*), 5G switch & preferred network type (*#*#54638#*#* / *#*#34834#*#*),
     * 5G carrier aggregation (NR-CA), and Allow 2G switches while preserving hardware checks.
     */
    private int installHidden5gAndSimMenus() {
        int hooked = 0;

        // 1. MiuiPhoneUtils: SA/VoNR secret-code carrier checks, NR-CA switch, Allow 2G switch.
        try {
            Class<?> miuiPhoneUtils = loadOptionalClass(MIUI_PHONE_UTILS);
            if (miuiPhoneUtils != null) {
                for (Method method : miuiPhoneUtils.getDeclaredMethods()) {
                    if (Modifier.isAbstract(method.getModifiers())
                            || method.getReturnType() != boolean.class) continue;
                    String name = method.getName();
                    Class<?>[] p = method.getParameterTypes();
                    if (("isSupportSecretCodeForSA".equals(name) || "isSupportSecretCodeForVoNR".equals(name))
                            && (p.length == 0 || (p.length == 1 && p[0] == int.class))) {
                        hooks.install(method, chain ->
                                Features.enabled(Features.SIM_MENUS) ? true : chain.proceed());
                        hooks.deoptimize(method);
                        hooked++;
                    } else if ("showFiveGCarrierAggregation".equals(name) && p.length == 0) {
                        hooks.install(method, chain -> {
                            Object res = chain.proceed();
                            if (!Boolean.TRUE.equals(res) && Features.enabled(Features.SIM_MENUS)
                                    && isNrCaSupportedByHardware()) {
                                return true;
                            }
                            return res;
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    } else if ("isSupportEnable2GSwitch".equals(name) && p.length == 1) {
                        hooks.install(method, chain -> {
                            Object res = chain.proceed();
                            if (!Boolean.TRUE.equals(res) && Features.enabled(Features.SIM_MENUS)
                                    && chain.getArg(0) != null) {
                                return true;
                            }
                            return res;
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) { }

        // 2. FiveGManagerBase: 5G SA secret-code availability and 5G switch carrier availability.
        try {
            Class<?> fiveGMgr = loadOptionalClass(FIVE_G_MANAGER_BASE);
            if (fiveGMgr != null) {
                for (Method method : fiveGMgr.getDeclaredMethods()) {
                    if (Modifier.isAbstract(method.getModifiers())
                            || method.getReturnType() != boolean.class) continue;
                    String name = method.getName();
                    Class<?>[] p = method.getParameterTypes();
                    if ("is5GSaModeAvailableBySecretCode".equals(name) && p.length == 0) {
                        hooks.install(method, chain ->
                                Features.enabled(Features.SIM_MENUS) ? true : chain.proceed());
                        hooks.deoptimize(method);
                        hooked++;
                    } else if ("is5GSwitchCarrierAvailable".equals(name)
                            && p.length == 1 && p[0] == int.class) {
                        hooks.install(method, chain ->
                                Features.enabled(Features.SIM_MENUS) ? true : chain.proceed());
                        hooks.deoptimize(method);
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) { }

        // 3. FiveGUtils: 5G SA, 5G network mode, vice-SIM 5G SA, VoNR, and 5G/preferred network visibility.
        try {
            Class<?> fiveGUtils = loadOptionalClass(FIVE_G_UTILS);
            if (fiveGUtils != null) {
                for (Method method : fiveGUtils.getDeclaredMethods()) {
                    if (Modifier.isAbstract(method.getModifiers())
                            || method.getReturnType() != boolean.class) continue;
                    String name = method.getName();
                    Class<?>[] p = method.getParameterTypes();
                    if ("isFiveGNetworkForceVisable".equals(name) && p.length == 0) {
                        hooks.install(method, chain ->
                                Features.enabled(Features.SIM_MENUS) ? true : chain.proceed());
                        hooks.deoptimize(method);
                        hooked++;
                    } else if ("isNetworkModeInVisableByDevelopOption".equals(name) && p.length == 0) {
                        hooks.install(method, chain ->
                                Features.enabled(Features.SIM_MENUS) ? false : chain.proceed());
                        hooks.deoptimize(method);
                        hooked++;
                    } else if (("shouldShow5GSaSwitch".equals(name) || "shouldShow5GNetworkMode".equals(name))
                            && p.length == 0) {
                        hooks.install(method, chain -> {
                            Object res = chain.proceed();
                            if (!Boolean.TRUE.equals(res) && Features.enabled(Features.SIM_MENUS)
                                    && is5gSaSupportedByHardware()) {
                                return true;
                            }
                            return res;
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    } else if ("shouldShowViceSaSwitch".equals(name)
                            && p.length == 1 && p[0] == int.class) {
                        hooks.install(method, chain -> {
                            Object res = chain.proceed();
                            if (!Boolean.TRUE.equals(res) && Features.enabled(Features.SIM_MENUS)
                                    && chain.getArg(0) instanceof Integer slotId
                                    && shouldUnlockViceSa(slotId, getDefaultDataSlotId(),
                                            isDualSaSupportedByHardware(), isUserFiveGEnabledForSlot(slotId))) {
                                return true;
                            }
                            return res;
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    } else if ("isVonrSwitchVisiable".equals(name)
                            && p.length == 1 && p[0] == int.class) {
                        hooks.install(method, chain -> {
                            Object res = chain.proceed();
                            if (!Boolean.TRUE.equals(res) && Features.enabled(Features.SIM_MENUS)
                                    && chain.getArg(0) instanceof Integer slotId
                                    && shouldUnlockVonr(slotId, getDefaultDataSlotId(),
                                            is5gSaSupportedByHardware(), isVoNrSupportedByHardware(slotId),
                                            isDualSaSupportedByHardware())) {
                                return true;
                            }
                            return res;
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) { }

        // 4. NetworkModeManager: keep Preferred Network Type visible on TR/CN/carrier-restricted builds.
        try {
            Class<?> networkModeMgr = loadOptionalClass(NETWORK_MODE_MANAGER);
            if (networkModeMgr != null) {
                for (Method method : networkModeMgr.getDeclaredMethods()) {
                    if (Modifier.isAbstract(method.getModifiers())
                            || method.getReturnType() != boolean.class) continue;
                    if ("isRemoveNetworkModeSettings".equals(method.getName())
                            && method.getParameterCount() == 1) {
                        hooks.install(method, chain -> {
                            Object res = chain.proceed();
                            if (Boolean.TRUE.equals(res) && Features.enabled(Features.SIM_MENUS)) {
                                return false;
                            }
                            return res;
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) { }

        return hooked;
    }

    private boolean is5gSaSupportedByHardware() {
        try {
            Method m = miuiIs5gSaSupported;
            if (m == null) {
                m = Class.forName(MIUI_PHONE_UTILS, false, loader).getDeclaredMethod("is5gSaSupported");
                m.setAccessible(true);
                miuiIs5gSaSupported = m;
            }
            return Boolean.TRUE.equals(m.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isVoNrSupportedByHardware() {
        return isVoNrSupportedByHardware(-1);
    }

    private boolean isVoNrSupportedByHardware(int slotId) {
        try {
            Method m = fiveGUtilsIsVoNrSupported;
            boolean takesSlot = fiveGUtilsIsVoNrTakesSlot;
            if (m == null) {
                Class<?> cls = Class.forName(FIVE_G_UTILS, false, loader);
                try {
                    m = cls.getDeclaredMethod("isVoNRSupported");
                    takesSlot = false;
                } catch (NoSuchMethodException noZeroArg) {
                    m = cls.getDeclaredMethod("isVoNRSupported", int.class);
                    takesSlot = true;
                }
                m.setAccessible(true);
                fiveGUtilsIsVoNrTakesSlot = takesSlot;
                fiveGUtilsIsVoNrSupported = m;
            }
            if (takesSlot) {
                int targetSlot = slotId >= 0 ? slotId : Math.max(0, getDefaultDataSlotId());
                if (Boolean.TRUE.equals(m.invoke(null, targetSlot))) return true;
                return slotId < 0 && targetSlot != 0 && Boolean.TRUE.equals(m.invoke(null, 0));
            }
            return Boolean.TRUE.equals(m.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isDualSaSupportedByHardware() {
        try {
            Method m = fiveGUtilsIsDualSaSupported;
            if (m == null) {
                m = Class.forName(FIVE_G_UTILS, false, loader).getDeclaredMethod("isDualSaSupported");
                m.setAccessible(true);
                fiveGUtilsIsDualSaSupported = m;
            }
            return Boolean.TRUE.equals(m.invoke(null));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int getDefaultDataSlotId() {
        try {
            Method m = defaultDataSlotIdMethod;
            if (m == null) {
                m = Class.forName(DEFAULT_SIM_MANAGER, false, loader).getMethod("getDefaultDataSlotId");
                m.setAccessible(true);
                defaultDataSlotIdMethod = m;
            }
            Object r = m.invoke(null);
            return r instanceof Integer i ? i : -1;
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private boolean isUserFiveGEnabledForSlot(int slotId) {
        try {
            Method getInst = fiveGMgrGetInstance;
            Method isEnabled = fiveGMgrIsUserFiveGEnabled;
            if (getInst == null || isEnabled == null) {
                Class<?> cls = Class.forName(FIVE_G_MANAGER_BASE, false, loader);
                getInst = cls.getMethod("getInstance");
                isEnabled = cls.getMethod("isUserFiveGEnabled", int.class);
                getInst.setAccessible(true);
                isEnabled.setAccessible(true);
                fiveGMgrGetInstance = getInst;
                fiveGMgrIsUserFiveGEnabled = isEnabled;
            }
            Object inst = getInst.invoke(null);
            return inst != null && Boolean.TRUE.equals(isEnabled.invoke(inst, slotId));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isNrCaSupportedByHardware() {
        try {
            Method getDef = miuiTmGetDefault;
            Method isNrCa = miuiTmIsNrCaSupported;
            if (getDef == null || isNrCa == null) {
                Class<?> cls = Class.forName(MIUI_TELEPHONY_MANAGER, false, loader);
                getDef = cls.getMethod("getDefault");
                isNrCa = cls.getMethod("isNrCaSupported");
                getDef.setAccessible(true);
                isNrCa.setAccessible(true);
                miuiTmGetDefault = getDef;
                miuiTmIsNrCaSupported = isNrCa;
            }
            Object tm = getDef.invoke(null);
            return tm != null && Boolean.TRUE.equals(isNrCa.invoke(tm));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private int hookCarrierConfig(boolean simMenusActive) {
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
                        if (res instanceof PersistableBundle orig) {
                            return applyCarrierConfigOverrides(orig, null);
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("getConfigSubsetForSubIdWithFeature".equals(name)
                        && method.getReturnType() == PersistableBundle.class) {
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (res instanceof PersistableBundle orig) {
                            String[] requestedKeys = null;
                            for (Object arg : chain.getArgs()) {
                                if (arg instanceof String[] keys) {
                                    requestedKeys = keys;
                                    break;
                                }
                            }
                            return applyCarrierConfigOverrides(orig, requestedKeys);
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
            hooks.error("phone: CarrierConfigLoader unavailable", failure);
        }

        // Keep CarrierConfigLoaderInjector aligned for VoNR icon visibility and Backup Calling keys.
        try {
            Class<?> injector = Class.forName(INJECTOR, false, loader);
            for (Method method : injector.getDeclaredMethods()) {
                if (!"updateVoLTECarrierConfig".equals(method.getName())
                        || Modifier.isAbstract(method.getModifiers())) continue;
                if (!simMenusActive) hooks.deoptimize(method);
                hooks.install(method, chain -> {
                    Object res = chain.proceed();
                    boolean vonrIcon = (Features.enabled(Features.SIM_MENUS) || Features.enabled(Features.IMS_ICONS))
                            && isVoNrSupportedByHardware();
                    boolean backup = Features.enabled(Features.BACKUP_CALLING);
                    if (vonrIcon || backup) {
                        for (Object arg : chain.getArgs()) {
                            if (arg instanceof PersistableBundle bundle) {
                                try {
                                    if (vonrIcon) bundle.putBoolean(KEY_SHOW_VONR_ICON_IN_STATUSBAR, true);
                                    if (backup) putBackupCallingKeys(bundle);
                                } catch (Throwable ignored) { }
                            }
                        }
                    }
                    return res;
                });
                hooked++;
            }
        } catch (Throwable ignored) { }

        return hooked;
    }

    private void installBackupCalling(int carrierConfigHooks) {
        int hooked = carrierConfigHooks;

        hooked += hookImsManager();
        hooked += hookPhoneInterfaceManager();
        hooked += hookTeleServiceVoiceLink();
        hooked += hookQtiCrossSim();

        if (hooked > 0) {
            hooks.info("phone: Backup Calling (Cross-SIM VoWiFi) ready (" + hooked + " hooks)");
        } else {
            hooks.error("phone: Backup Calling targets not found", new NoSuchMethodException("Backup Calling"));
        }
    }

    private int hookImsManager() {
        int hooked = 0;
        Class<?> imsMgr = loadOptionalClass(IMS_MANAGER);
        if (imsMgr == null) return 0;

        try {
            for (Method method : imsMgr.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) continue;
                String name = method.getName();
                Class<?>[] p = method.getParameterTypes();
                if ("isCrossSimEnabledByPlatform".equals(name)
                        && method.getReturnType() == boolean.class
                        && p.length == 0) {
                    hooks.install(method, chain ->
                            Features.enabled(Features.BACKUP_CALLING) ? true : chain.proceed());
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("isWfcRoamingEnabledByUser".equals(name)
                        && method.getReturnType() == boolean.class
                        && p.length == 0) {
                    // HyperOS WifiCallSwitchView has no separate roaming-WFC enable toggle; keep
                    // roaming WFC enabled whenever the user has WFC enabled on that SIM so stale
                    // wfc_ims_roaming_enabled=0 DB values never block roaming Cross-SIM / VoWiFi.
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (!Boolean.TRUE.equals(res) && !Boolean.TRUE.equals(readingRawWfcMode.get())
                                && Features.enabled(Features.BACKUP_CALLING)
                                && invokeImsBoolean(chain.getThisObject(), true)) {
                            return true;
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("getWfcMode".equals(name)
                        && method.getReturnType() == int.class
                        && p.length == 1 && p[0] == boolean.class) {
                    // When WFC + Cross-SIM are enabled on this SIM, upgrade Cellular Preferred (1) to
                    // Wi-Fi Preferred (2) for both roaming=true and roaming=false (an OOS SIM reports
                    // NOT_ROAMING and reads home mode). Preserves Wi-Fi Only (0) and leaves SIMs
                    // without Cross-SIM enabled untouched.
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (!Boolean.TRUE.equals(readingRawWfcMode.get())
                                && Features.enabled(Features.BACKUP_CALLING)
                                && res instanceof Integer mode && mode == WFC_MODE_CELLULAR_PREFERRED) {
                            readingRawWfcMode.set(Boolean.TRUE);
                            try {
                                if (invokeImsBoolean(chain.getThisObject(), true)
                                        && invokeImsBoolean(chain.getThisObject(), false)) {
                                    return WFC_MODE_WIFI_PREFERRED;
                                }
                            } finally {
                                readingRawWfcMode.remove();
                            }
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }
        return hooked;
    }

    /**
     * Bridges HyperOS's QCOM UI switch ({@code Settings.Global["cross_sim_call_<subId>"]}) into
     * AOSP's {@code PhoneInterfaceManager} ({@code ITelephony}) boundary. Because Qualcomm loads
     * {@code QtiDataNetworkController} in a child PathClassLoader, hooking the AOSP boundary
     * guarantees {@code ImsMmTelManager.isCrossSimCallingEnabled()} sees the user's switch and
     * prevents boot-time/smart-dual-sim passes from wiping {@code cross_sim_calling_enabled=0}
     * while the user's switch is still ON.
     */
    private int hookPhoneInterfaceManager() {
        int hooked = 0;
        try {
            Class<?> pim = Class.forName(PHONE_INTERFACE_MANAGER, false, loader);
            for (Method method : pim.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) continue;
                String name = method.getName();
                Class<?>[] p = method.getParameterTypes();
                if ("isCrossSimCallingEnabledByUser".equals(name)
                        && method.getReturnType() == boolean.class
                        && p.length == 1 && p[0] == int.class) {
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (!Boolean.TRUE.equals(res) && Features.enabled(Features.BACKUP_CALLING)
                                && chain.getArg(0) instanceof Integer subId && subId >= 0) {
                            Object pimObj = chain.getThisObject();
                            Context ctx = resolveContext(pimObj);
                            if (isCrossSimSettingOnForSub(pimObj, ctx, subId)) {
                                return true;
                            }
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("setCrossSimCallingEnabled".equals(name)
                        && method.getReturnType() == void.class
                        && p.length == 2 && p[0] == int.class && p[1] == boolean.class) {
                    hooks.install(method, chain -> {
                        if (Features.enabled(Features.BACKUP_CALLING)
                                && !Boolean.TRUE.equals(syncingCrossSim.get())
                                && chain.getArg(0) instanceof Integer subId && subId >= 0) {
                            Object pimObj = chain.getThisObject();
                            Context ctx = resolveContext(pimObj);
                            boolean requested = Boolean.TRUE.equals(chain.getArg(1));
                            if (!requested && isCrossSimSettingOnForSub(pimObj, ctx, subId)) {
                                // Proceed first so PhoneInterfaceManager enforces MODIFY_PHONE_STATE
                                // / carrier privilege before any WFC preference mutation occurs.
                                Object res = chain.proceed(new Object[]{subId, Boolean.TRUE});
                                syncWfcPrefsForSubId(pimObj, ctx, subId);
                                hooks.info("phone: Backup Calling preserved Cross-SIM=true for subId=" + subId);
                                return res;
                            }
                            if (requested) {
                                Object res = chain.proceed();
                                syncWfcPrefsForSubId(pimObj, ctx, subId);
                                hooks.info("phone: Backup Calling setCrossSimCallingEnabled(subId=" + subId + ", true)");
                                return res;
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

        // 2. Defeat cloud kill-switch for voice_link_feature (FiveGCloudController + Android 17 TelephonyCloudController).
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
            Class<?> tcc = Class.forName(TELEPHONY_CLOUD, false, loader);
            Field disabledFlag = tcc.getDeclaredField("CLOUD_VOICE_LINK_FEATURE_DISABLED");
            if (disabledFlag.getType() == boolean.class && Modifier.isStatic(disabledFlag.getModifiers())) {
                disabledFlag.setAccessible(true);
                disabledFlag.setBoolean(null, false);
                hooked++;
                for (Method m : tcc.getDeclaredMethods()) {
                    if ("updateCloudControlInfo".equals(m.getName()) && !Modifier.isAbstract(m.getModifiers())) {
                        hooks.install(m, chain -> {
                            Object res = chain.proceed();
                            if (Features.enabled(Features.BACKUP_CALLING)) {
                                try { disabledFlag.setBoolean(null, false); } catch (Throwable ignored) { }
                            }
                            return res;
                        });
                        hooks.deoptimize(m);
                        hooked++;
                    }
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

        // 4. QCOM CN ROM: persist ImsManager.setCrossSimCallingEnabled(enabled) + roaming WFC
        // preference directly when toggled without calling VoiceLinkController.init() (which on
        // CN/smart_dual_sim tears Cross-SIM down).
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

    /**
     * Qualcomm C_IWLAN / Cross-SIM platform & boot-sync hooks (inside com.android.phone).
     * {@code qti-telephony-common.jar} is dynamically loaded by
     * {@code TelephonyComponentFactory$InjectedComponents.makeInjectedInstance()} into a child
     * {@code PathClassLoader}, so we hook both any already-loaded instance and
     * {@code makeInjectedInstance()} to attach to {@code QtiDataNetworkController} as soon as it
     * is created.
     */
    private int hookQtiCrossSim() {
        int hooked = 0;

        try {
            Class<?> extTelMgr = loadOptionalClass(EXT_TELEPHONY_MANAGER);
            if (extTelMgr != null) {
                for (Method method : extTelMgr.getDeclaredMethods()) {
                    Class<?>[] p = method.getParameterTypes();
                    if ("isEpdgOverCellularDataSupported".equals(method.getName())
                            && method.getReturnType() == boolean.class
                            && p.length == 1 && p[0] == int.class
                            && !Modifier.isAbstract(method.getModifiers())) {
                        hooks.install(method, chain ->
                                Features.enabled(Features.BACKUP_CALLING) ? true : chain.proceed());
                        hooks.deoptimize(method);
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) { }

        // 1. Try direct loader and any already-initialized TelephonyComponentFactory injected loader.
        hooked += tryHookQtiDncFromLoader(loader);
        if (!qtiDncHooked.get()) {
            ClassLoader injectedLoader = resolveInjectedQtiClassLoader();
            if (injectedLoader != null) {
                hooked += tryHookQtiDncFromLoader(injectedLoader);
            }
        }

        // 2. Hook TelephonyComponentFactory$InjectedComponents.makeInjectedInstance() so we catch
        // qti-telephony-common.jar's child PathClassLoader right when PhoneFactory initializes it.
        if (!qtiDncHooked.get()) {
            try {
                Class<?> injectedCls = loadOptionalClass(TELEPHONY_INJECTED_COMPONENTS);
                if (injectedCls != null) {
                    for (Method method : injectedCls.getDeclaredMethods()) {
                        if ("makeInjectedInstance".equals(method.getName())
                                && method.getParameterTypes().length == 0
                                && !Modifier.isAbstract(method.getModifiers())) {
                            hooks.install(method, chain -> {
                                Object res = chain.proceed();
                                if (Features.enabled(Features.BACKUP_CALLING) && !qtiDncHooked.get()) {
                                    ClassLoader qtiLoader = extractInjectedLoader(chain.getThisObject());
                                    if (qtiLoader != null) {
                                        int n = tryHookQtiDncFromLoader(qtiLoader);
                                        if (n > 0) {
                                            hooks.info("phone: Backup Calling hooked QtiDataNetworkController (" + n + " hooks)");
                                        }
                                    }
                                }
                                return res;
                            });
                            hooks.deoptimize(method);
                            hooked++;
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }

        return hooked;
    }

    private int tryHookQtiDncFromLoader(ClassLoader cl) {
        if (cl == null || qtiDncHooked.get()) return 0;
        Class<?> qtiDnc = loadClassFrom(QTI_DATA_NETWORK_CONTROLLER, cl);
        if (qtiDnc == null) return 0;
        if (!qtiDncHooked.compareAndSet(false, true)) return 0;

        int hooked = 0;
        try {
            for (Method method : qtiDnc.getDeclaredMethods()) {
                if (Modifier.isAbstract(method.getModifiers())) continue;
                String name = method.getName();
                Class<?>[] p = method.getParameterTypes();
                if ("isCrossSimCallingEnabledByUser".equals(name)
                        && method.getReturnType() == boolean.class
                        && p.length == 0) {
                    hooks.install(method, chain -> {
                        Object res = chain.proceed();
                        if (!Boolean.TRUE.equals(res) && Features.enabled(Features.BACKUP_CALLING)
                                && isQtiCrossSimEnabledInSettings(chain.getThisObject())) {
                            return true;
                        }
                        return res;
                    });
                    hooks.deoptimize(method);
                    hooked++;
                } else if ("sendCrossSimCallingEnabled".equals(name)
                        && method.getReturnType() == void.class
                        && p.length == 0) {
                    hooks.install(method, chain -> {
                        if (Features.enabled(Features.BACKUP_CALLING)) {
                            Object dnc = chain.getThisObject();
                            forceQtiCiwlanSupported(dnc);
                            syncQtiWfcIfCrossSimOn(dnc);
                        }
                        return chain.proceed();
                    });
                    hooks.deoptimize(method);
                    hooked++;
                }
            }
        } catch (Throwable ignored) { }

        try {
            Class<?> extObserver = loadClassFrom(QTI_EXT_PHONE_OBSERVER, cl);
            if (extObserver != null) {
                for (Method method : extObserver.getDeclaredMethods()) {
                    Class<?>[] p = method.getParameterTypes();
                    if ("onEpdgOverCellularDataSupported".equals(method.getName())
                            && p.length == 2 && p[0] == int.class && p[1] == boolean.class
                            && !Modifier.isAbstract(method.getModifiers())) {
                        hooks.install(method, chain -> {
                            if (Features.enabled(Features.BACKUP_CALLING)
                                    && Boolean.FALSE.equals(chain.getArg(1))) {
                                return chain.proceed(new Object[]{chain.getArg(0), Boolean.TRUE});
                            }
                            return chain.proceed();
                        });
                        hooks.deoptimize(method);
                        hooked++;
                    }
                }
            }
        } catch (Throwable ignored) { }

        if (hooked == 0) {
            qtiDncHooked.set(false);
        }
        return hooked;
    }

    private ClassLoader resolveInjectedQtiClassLoader() {
        try {
            Class<?> factoryCls = loadOptionalClass(TELEPHONY_COMPONENT_FACTORY);
            if (factoryCls == null) return null;
            Field instField = findField(factoryCls, "sInstance");
            if (instField == null) return null;
            instField.setAccessible(true);
            Object factory = instField.get(null);
            if (factory == null) return null;
            Field compField = findField(factory.getClass(), "mInjectedComponents");
            if (compField == null) return null;
            compField.setAccessible(true);
            return extractInjectedLoader(compField.get(factory));
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static ClassLoader extractInjectedLoader(Object injectedComponents) {
        if (injectedComponents == null) return null;
        try {
            Field f = findField(injectedComponents.getClass(), "mInjectedInstance");
            if (f == null) return null;
            f.setAccessible(true);
            Object injected = f.get(injectedComponents);
            return injected != null ? injected.getClass().getClassLoader() : null;
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static Class<?> loadClassFrom(String name, ClassLoader cl) {
        if (cl == null) return null;
        try { return Class.forName(name, false, cl); }
        catch (ClassNotFoundException | LinkageError ignored) { return null; }
    }

    private Class<?> loadOptionalClass(String name) {
        try { return Class.forName(name, false, loader); }
        catch (ClassNotFoundException | LinkageError ignored) { }
        try { return Class.forName(name, false, PhoneHooks.class.getClassLoader()); }
        catch (ClassNotFoundException | LinkageError ignored) { }
        return null;
    }

    static boolean shouldUnlockViceSa(int slotId, int defaultDataSlotId, boolean dualSaSupported, boolean userFiveGEnabled) {
        return slotId >= 0 && slotId != defaultDataSlotId && dualSaSupported && userFiveGEnabled;
    }

    static boolean shouldUnlockVonr(int slotId, int defaultDataSlotId, boolean saSupported,
                                    boolean vonrSupported, boolean dualSaSupported) {
        if (slotId < 0 || !saSupported || !vonrSupported) return false;
        return (defaultDataSlotId >= 0 && slotId == defaultDataSlotId) || dualSaSupported;
    }

    private boolean invokeImsBoolean(Object imsManager, boolean wfcCheck) {
        if (imsManager == null) return false;
        try {
            Method m = wfcCheck ? imsIsWfcEnabledByUser : imsIsCrossSimEnabledByUser;
            if (m == null) {
                Class<?> cls = imsManager.getClass();
                m = cls.getMethod(wfcCheck ? "isWfcEnabledByUser" : "isCrossSimCallingEnabledByUser");
                if (wfcCheck) imsIsWfcEnabledByUser = m;
                else imsIsCrossSimEnabledByUser = m;
            }
            return Boolean.TRUE.equals(m.invoke(imsManager));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private Object getImsManagerInstance(Context ctx, int slotId) {
        try {
            Method getInst = imsGetInstance;
            if (getInst == null) {
                Class<?> imsMgr = loadOptionalClass(IMS_MANAGER);
                if (imsMgr == null) return null;
                getInst = imsMgr.getMethod("getInstance", Context.class, int.class);
                imsGetInstance = getInst;
            }
            return getInst.invoke(null, ctx, slotId);
        } catch (Throwable ignored) {
            return null;
        }
    }

    static String crossSimSettingKey(int id) {
        return "cross_sim_call_" + id;
    }

    private static boolean isCrossSimSettingOn(Context ctx, int id) {
        if (ctx == null || id < 0) return false;
        try {
            return Settings.Global.getInt(ctx.getContentResolver(), crossSimSettingKey(id), 0) == 1;
        } catch (Throwable ignored) {
            return false;
        }
    }

    private boolean isMtkOrXring() {
        Boolean cached = cachedMtkOrXring;
        if (cached != null) return cached;
        boolean result = false;
        try {
            Class<?> mt = loadOptionalClass(MIUI_TELEPHONY);
            if (mt != null) {
                try {
                    if (Boolean.TRUE.equals(mt.getField("IS_MTK").get(null))) result = true;
                } catch (Throwable ignored) { }
                try {
                    if (Boolean.TRUE.equals(mt.getField("IS_XRING").get(null))) result = true;
                } catch (Throwable ignored) { }
            }
        } catch (Throwable ignored) { }
        cachedMtkOrXring = result;
        return result;
    }

    private boolean isCrossSimSettingOnForSub(Object phoneInterfaceMgr, Context ctx, int subId) {
        if (ctx == null || subId < 0) return false;
        // On MTK/XRING, PhoneAdapter stores "cross_sim_call_<slotId>" (0/1). Resolve slotId FIRST
        // so SIM 1 (slotId=0, subId=1) never reads SIM 2's cross_sim_call_1 key by mistake.
        if (isMtkOrXring() && phoneInterfaceMgr != null) {
            long token = Binder.clearCallingIdentity();
            try {
                Method getSlot = phoneInterfaceGetSlotIndex;
                if (getSlot == null) {
                    getSlot = phoneInterfaceMgr.getClass().getDeclaredMethod("getSlotIndexOrException", int.class);
                    getSlot.setAccessible(true);
                    phoneInterfaceGetSlotIndex = getSlot;
                }
                Object slotObj = getSlot.invoke(phoneInterfaceMgr, subId);
                if (slotObj instanceof Integer slotId && slotId >= 0) {
                    return isCrossSimSettingOn(ctx, slotId);
                }
            } catch (Throwable ignored) {
            } finally {
                Binder.restoreCallingIdentity(token);
            }
        }
        return isCrossSimSettingOn(ctx, subId);
    }

    private void syncWfcPrefsForSubId(Object phoneInterfaceMgr, Context ctx, int subId) {
        if (phoneInterfaceMgr == null || ctx == null || subId < 0) return;
        if (Boolean.TRUE.equals(syncingCrossSim.get())) return;
        syncingCrossSim.set(Boolean.TRUE);
        long token = Binder.clearCallingIdentity();
        try {
            Method getSlot = phoneInterfaceGetSlotIndex;
            if (getSlot == null) {
                getSlot = phoneInterfaceMgr.getClass().getDeclaredMethod("getSlotIndexOrException", int.class);
                getSlot.setAccessible(true);
                phoneInterfaceGetSlotIndex = getSlot;
            }
            Object slotObj = getSlot.invoke(phoneInterfaceMgr, subId);
            if (!(slotObj instanceof Integer slotId) || slotId < 0) return;
            Object mgr = getImsManagerInstance(ctx, slotId);
            if (mgr != null && invokeImsBoolean(mgr, true)) {
                applyWfcPrefs(ctx, subId, mgr);
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(token);
            syncingCrossSim.remove();
        }
    }

    /** Decision for restoring saved WFC settings when Backup Calling is turned off. */
    static final class WfcRestorePlan {
        static final WfcRestorePlan NONE = new WfcRestorePlan(false, -1, -1);
        final boolean disableRoaming;
        final int restoreHomeMode;
        final int restoreRoamMode;

        WfcRestorePlan(boolean disableRoaming, int restoreHomeMode, int restoreRoamMode) {
            this.disableRoaming = disableRoaming;
            this.restoreHomeMode = restoreHomeMode;
            this.restoreRoamMode = restoreRoamMode;
        }
    }

    static WfcRestorePlan decideWfcRestore(boolean hasSaved, int savedRoamingState,
            int savedHomeMode, int savedRoamMode,
            int currentRawHomeMode, int currentRawRoamMode) {
        if (!hasSaved) return WfcRestorePlan.NONE;
        boolean disableRoaming = savedRoamingState == 0;
        int nextHome = (currentRawHomeMode == WFC_MODE_WIFI_PREFERRED
                && savedHomeMode >= 0 && savedHomeMode != WFC_MODE_WIFI_PREFERRED)
                ? savedHomeMode : -1;
        int nextRoam = (currentRawRoamMode == WFC_MODE_WIFI_PREFERRED
                && savedRoamMode >= 0 && savedRoamMode != WFC_MODE_WIFI_PREFERRED)
                ? savedRoamMode : -1;
        return new WfcRestorePlan(disableRoaming, nextHome, nextRoam);
    }

    private static SharedPreferences wfcBackupPrefs(Context ctx) {
        if (ctx == null) return null;
        try {
            Context app = ctx.getApplicationContext() != null ? ctx.getApplicationContext() : ctx;
            Context storage = app.createDeviceProtectedStorageContext();
            return (storage != null ? storage : app).getSharedPreferences(WFC_BACKUP_PREFS, Context.MODE_PRIVATE);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private static String wfcSavedKey(int subId) { return "sub_" + subId + "_saved"; }
    private static String wfcRoamingKey(int subId) { return "sub_" + subId + "_roaming"; }
    private static String wfcHomeModeKey(int subId) { return "sub_" + subId + "_home_mode"; }
    private static String wfcRoamModeKey(int subId) { return "sub_" + subId + "_roam_mode"; }

    private int resolveSubIdForSlot(Context ctx, int slotId) {
        if (ctx == null || slotId < 0) return -1;
        long token = Binder.clearCallingIdentity();
        try {
            SubscriptionManager sm = ctx.getSystemService(SubscriptionManager.class);
            if (sm != null) {
                SubscriptionInfo info = sm.getActiveSubscriptionInfoForSimSlotIndex(slotId);
                if (info != null && info.getSubscriptionId() >= 0) {
                    return info.getSubscriptionId();
                }
            }
        } catch (Throwable ignored) {
        } finally {
            Binder.restoreCallingIdentity(token);
        }
        try {
            Method getSubId = SubscriptionManager.class.getMethod("getSubId", int.class);
            Object res = getSubId.invoke(null, slotId);
            if (res instanceof int[] ids && ids.length > 0 && ids[0] >= 0) {
                return ids[0];
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    /** The stored value, without this module's own "roaming on" answer; otherwise the snapshot always says "on". */
    private int readWfcRoamingState(Object imsManager) {
        if (imsManager == null) return -1;
        try {
            Method m = imsIsWfcRoamingEnabledByUser;
            if (m == null) {
                m = imsManager.getClass().getMethod("isWfcRoamingEnabledByUser");
                imsIsWfcRoamingEnabledByUser = m;
            }
            readingRawWfcMode.set(Boolean.TRUE);
            try {
                Object v = m.invoke(imsManager);
                if (v instanceof Boolean b) return b ? 1 : 0;
            } finally {
                readingRawWfcMode.remove();
            }
        } catch (Throwable ignored) { }
        return -1;
    }

    private int readRawWfcMode(Object imsManager, boolean roaming) {
        if (imsManager == null) return -1;
        try {
            Method getMode = imsGetWfcMode;
            if (getMode == null) {
                getMode = imsManager.getClass().getMethod("getWfcMode", boolean.class);
                imsGetWfcMode = getMode;
            }
            readingRawWfcMode.set(Boolean.TRUE);
            try {
                Object current = getMode.invoke(imsManager, roaming);
                return current instanceof Integer mode ? mode : -1;
            } finally {
                readingRawWfcMode.remove();
            }
        } catch (Throwable ignored) {
            return -1;
        }
    }

    private void snapshotWfcPrefsOnce(Context ctx, int subId, Object imsManager) {
        if (ctx == null || subId < 0 || imsManager == null) return;
        SharedPreferences sp = wfcBackupPrefs(ctx);
        if (sp == null || sp.getBoolean(wfcSavedKey(subId), false)) return;
        int roamingState = readWfcRoamingState(imsManager);
        int homeMode = readRawWfcMode(imsManager, false);
        int roamMode = readRawWfcMode(imsManager, true);
        if (roamingState < 0 && homeMode < 0 && roamMode < 0) return;
        try {
            sp.edit()
                    .putBoolean(wfcSavedKey(subId), true)
                    .putInt(wfcRoamingKey(subId), roamingState)
                    .putInt(wfcHomeModeKey(subId), homeMode)
                    .putInt(wfcRoamModeKey(subId), roamMode)
                    .apply();
        } catch (Throwable ignored) { }
    }

    private void restoreWfcPrefsIfSaved(Context ctx, int subId, Object imsManager) {
        if (ctx == null || subId < 0 || imsManager == null) return;
        SharedPreferences sp = wfcBackupPrefs(ctx);
        if (sp == null) return;
        boolean hasSaved = sp.getBoolean(wfcSavedKey(subId), false);
        if (!hasSaved) return;
        int savedRoaming = sp.getInt(wfcRoamingKey(subId), -1);
        int savedHome = sp.getInt(wfcHomeModeKey(subId), -1);
        int savedRoam = sp.getInt(wfcRoamModeKey(subId), -1);
        int curHome = readRawWfcMode(imsManager, false);
        int curRoam = readRawWfcMode(imsManager, true);
        WfcRestorePlan plan = decideWfcRestore(true, savedRoaming, savedHome, savedRoam, curHome, curRoam);
        if (plan.disableRoaming) {
            try {
                Method setRoaming = imsSetWfcRoamingSetting;
                if (setRoaming == null) {
                    setRoaming = imsManager.getClass().getMethod("setWfcRoamingSetting", boolean.class);
                    imsSetWfcRoamingSetting = setRoaming;
                }
                setRoaming.invoke(imsManager, false);
            } catch (Throwable ignored) { }
        }
        if (plan.restoreHomeMode >= 0 || plan.restoreRoamMode >= 0) {
            try {
                Method setMode = imsSetWfcMode;
                if (setMode == null) {
                    setMode = imsManager.getClass().getMethod("setWfcMode", int.class, boolean.class);
                    imsSetWfcMode = setMode;
                }
                if (plan.restoreHomeMode >= 0) {
                    setMode.invoke(imsManager, plan.restoreHomeMode, false);
                }
                if (plan.restoreRoamMode >= 0) {
                    setMode.invoke(imsManager, plan.restoreRoamMode, true);
                }
            } catch (Throwable ignored) { }
        }
        try {
            sp.edit()
                    .remove(wfcSavedKey(subId))
                    .remove(wfcRoamingKey(subId))
                    .remove(wfcHomeModeKey(subId))
                    .remove(wfcRoamModeKey(subId))
                    .apply();
        } catch (Throwable ignored) { }
    }

    /**
     * Backup Calling was turned off in XApps: put back the Wi-Fi calling settings it changed, for each
     * SIM as soon as its carrier configuration is loaded. Phones that never used it get no hook.
     */
    private void restoreWfcWhenOff() {
        if (!new File("/data/user_de/0/com.android.phone/shared_prefs/" + WFC_BACKUP_PREFS + ".xml").exists()) return;
        try {
            AtomicBoolean started = new AtomicBoolean();
            hooks.install(Application.class.getDeclaredMethod("onCreate"), chain -> {
                Object res = chain.proceed();
                if (chain.getThisObject() instanceof Context app && started.compareAndSet(false, true)) awaitWfcRestore(app);
                return res;
            });
        } catch (Throwable failure) {
            hooks.error("phone: Wi-Fi calling settings cannot be put back", failure);
        }
    }

    private void awaitWfcRestore(Context app) {
        try {
            SharedPreferences saved = wfcBackupPrefs(app);
            if (saved == null || saved.getAll().isEmpty()) return;
            app.registerReceiver(new BroadcastReceiver() {
                @Override public void onReceive(Context context, Intent intent) {
                    int subId = intent.getIntExtra(SubscriptionManager.EXTRA_SUBSCRIPTION_INDEX, -1);
                    int slotId = intent.getIntExtra(SubscriptionManager.EXTRA_SLOT_INDEX, -1);
                    if (slotId < 0 || !saved.getBoolean(wfcSavedKey(subId), false)) return;
                    BroadcastReceiver self = this;
                    new Thread(() -> {
                        restoreWfcPrefsIfSaved(app, subId, getImsManagerInstance(app, slotId));
                        hooks.info("phone: Backup Calling is off, Wi-Fi calling settings put back (slot=" + slotId + ")");
                        if (!saved.getAll().isEmpty()) return;
                        try { app.unregisterReceiver(self); } catch (Throwable ignored) { }
                    }, "XSecurity-wfc").start();
                }
            }, new IntentFilter(CarrierConfigManager.ACTION_CARRIER_CONFIG_CHANGED), Context.RECEIVER_NOT_EXPORTED);
        } catch (Throwable failure) {
            hooks.error("phone: Wi-Fi calling settings cannot be put back", failure);
        }
    }

    private void applyWfcPrefs(Context ctx, int subId, Object imsManager) {
        if (imsManager == null) return;
        snapshotWfcPrefsOnce(ctx, subId, imsManager);
        try {
            Method setRoaming = imsSetWfcRoamingSetting;
            if (setRoaming == null) {
                setRoaming = imsManager.getClass().getMethod("setWfcRoamingSetting", boolean.class);
                imsSetWfcRoamingSetting = setRoaming;
            }
            setRoaming.invoke(imsManager, true);
        } catch (Throwable ignored) { }
        try {
            Method setMode = imsSetWfcMode;
            if (setMode == null) {
                setMode = imsManager.getClass().getMethod("setWfcMode", int.class, boolean.class);
                imsSetWfcMode = setMode;
            }
            // Upgrade both roaming (true) and home/OOS (false) Cellular Preferred (1) to Wi-Fi
            // Preferred (2). Persisting writes to siminfo and fires ImsConfigImpl's ContentObservers
            // so the Qualcomm modem receives VOICE_OVER_WIFI_MODE=2 & VOICE_OVER_WIFI_ROAMING_MODE=2.
            for (boolean roaming : new boolean[]{true, false}) {
                int mode = readRawWfcMode(imsManager, roaming);
                if (mode == WFC_MODE_CELLULAR_PREFERRED) {
                    setMode.invoke(imsManager, WFC_MODE_WIFI_PREFERRED, roaming);
                }
            }
        } catch (Throwable ignored) { }
    }

    private void applyImsCrossSim(Context ctx, int slotId, boolean enabled) {
        if (Boolean.TRUE.equals(syncingCrossSim.get())) return;
        syncingCrossSim.set(Boolean.TRUE);
        try {
            Object mgr = getImsManagerInstance(ctx, slotId);
            if (mgr == null) return;
            int subId = resolveSubIdForSlot(ctx, slotId);
            if (enabled) {
                applyWfcPrefs(ctx, subId, mgr);
            } else {
                restoreWfcPrefsIfSaved(ctx, subId, mgr);
            }
            Method setCross = imsSetCrossSim;
            if (setCross == null) {
                setCross = mgr.getClass().getMethod("setCrossSimCallingEnabled", boolean.class);
                imsSetCrossSim = setCross;
            }
            setCross.invoke(mgr, enabled);
            hooks.info("phone: Backup Calling applied Cross-SIM slot=" + slotId + " enabled=" + enabled);
        } catch (Throwable failure) {
            hooks.error("phone: Backup Calling applyImsCrossSim failed (slot=" + slotId + ", enabled=" + enabled + ")", failure);
        } finally {
            syncingCrossSim.remove();
        }
    }

    private void forceQtiCiwlanSupported(Object qtiDnc) {
        if (qtiDnc == null) return;
        try {
            Field f = qtiCiwlanByPlatformField;
            if (f == null) {
                f = findField(qtiDnc.getClass(), "mIsCiwlanFeatureEnabledByPlatform");
                if (f == null) return;
                f.setAccessible(true);
                qtiCiwlanByPlatformField = f;
            }
            f.setBoolean(qtiDnc, true);
        } catch (Throwable ignored) { }
    }

    private Object getQtiPhone(Object qtiDnc) {
        if (qtiDnc == null) return null;
        try {
            Field f = qtiPhoneField;
            if (f == null) {
                f = findField(qtiDnc.getClass(), "mPhone");
                if (f == null) return null;
                f.setAccessible(true);
                qtiPhoneField = f;
            }
            return f.get(qtiDnc);
        } catch (Throwable ignored) {
            return null;
        }
    }

    private boolean isQtiCrossSimEnabledInSettings(Object qtiDnc) {
        try {
            Object phone = getQtiPhone(qtiDnc);
            if (phone == null) return false;
            return isCrossSimSettingOn(invokePhoneContext(phone), invokePhoneInt(phone, true));
        } catch (Throwable ignored) {
            return false;
        }
    }

    private void syncQtiWfcIfCrossSimOn(Object qtiDnc) {
        try {
            Object phone = getQtiPhone(qtiDnc);
            if (phone == null) return;
            Context ctx = invokePhoneContext(phone);
            int subId = invokePhoneInt(phone, true);
            int phoneId = invokePhoneInt(phone, false);
            if (ctx == null || phoneId < 0) return;
            Object mgr = getImsManagerInstance(ctx, phoneId);
            if (mgr == null) return;
            if ((isCrossSimSettingOn(ctx, subId) || invokeImsBoolean(mgr, false))
                    && invokeImsBoolean(mgr, true)) {
                applyWfcPrefs(ctx, subId, mgr);
            }
        } catch (Throwable ignored) { }
    }

    private Context invokePhoneContext(Object phone) throws Exception {
        Method m = phoneGetContext;
        if (m == null) {
            m = phone.getClass().getMethod("getContext");
            phoneGetContext = m;
        }
        Object v = m.invoke(phone);
        return v instanceof Context c ? c : null;
    }

    private int invokePhoneInt(Object phone, boolean subId) throws Exception {
        Method m = subId ? phoneGetSubId : phoneGetPhoneId;
        if (m == null) {
            m = phone.getClass().getMethod(subId ? "getSubId" : "getPhoneId");
            if (subId) phoneGetSubId = m;
            else phoneGetPhoneId = m;
        }
        Object v = m.invoke(phone);
        return v instanceof Integer i ? i : -1;
    }

    private static Field findField(Class<?> cls, String name) {
        for (Class<?> c = cls; c != null; c = c.getSuperclass()) {
            try { return c.getDeclaredField(name); }
            catch (NoSuchFieldException ignored) { }
        }
        return null;
    }

    private boolean isCrossSimEnabledByUser(Context ctx, int slotId) {
        try {
            Method getInst = adapterGetInstance;
            Method m = adapterIsCrossSimEnabledByUser;
            if (getInst == null || m == null) {
                Class<?> phoneAdapter = Class.forName(PHONE_ADAPTER, false, loader);
                getInst = phoneAdapter.getMethod("getInstance");
                m = phoneAdapter.getDeclaredMethod("isCrossSimCallingEnabledByUser", Context.class, int.class);
                m.setAccessible(true);
                adapterGetInstance = getInst;
                adapterIsCrossSimEnabledByUser = m;
            }
            Object instance = getInst.invoke(null);
            return instance != null && Boolean.TRUE.equals(m.invoke(instance, ctx, slotId));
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

    private PersistableBundle applyCarrierConfigOverrides(PersistableBundle orig, String[] requestedKeys) {
        if (orig == null) return null;
        try {
            boolean wantVonr = (Features.enabled(Features.SIM_MENUS) || Features.enabled(Features.IMS_ICONS))
                    && isVoNrSupportedByHardware();
            boolean wantBackup = Features.enabled(Features.BACKUP_CALLING);
            if (!wantVonr && !wantBackup) return orig;

            if (requestedKeys != null && requestedKeys.length > 0) {
                PersistableBundle copy = null;
                for (String key : requestedKeys) {
                    if (key == null) continue;
                    if (wantVonr && KEY_SHOW_VONR_ICON_IN_STATUSBAR.equals(key)
                            && !orig.getBoolean(KEY_SHOW_VONR_ICON_IN_STATUSBAR, false)) {
                        if (copy == null) copy = new PersistableBundle(orig);
                        copy.putBoolean(KEY_SHOW_VONR_ICON_IN_STATUSBAR, true);
                    } else if (wantBackup) {
                        copy = putBackupCallingKeyIfMatched(orig, copy, key);
                    }
                }
                return copy != null ? copy : orig;
            }

            boolean needVonrIcon = wantVonr && !orig.getBoolean(KEY_SHOW_VONR_ICON_IN_STATUSBAR, false);
            boolean needBackup = wantBackup && !hasAllBackupCallingKeys(orig);
            if (!needVonrIcon && !needBackup) return orig;
            // Clone so shared/cached or PersistableBundle.EMPTY instances are never mutated in place.
            PersistableBundle copy = new PersistableBundle(orig);
            if (needVonrIcon) copy.putBoolean(KEY_SHOW_VONR_ICON_IN_STATUSBAR, true);
            if (needBackup) putBackupCallingKeys(copy);
            return copy;
        } catch (Throwable failure) {
            hooks.error("phone: CarrierConfig override failed; stock config kept", failure);
            return orig;
        }
    }

    private static PersistableBundle putBackupCallingKeyIfMatched(
            PersistableBundle orig, PersistableBundle copy, String key) {
        switch (key) {
            case KEY_CROSS_SIM_IMS_AVAILABLE:
            case KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC:
            case KEY_CARRIER_WFC_IMS_AVAILABLE:
            case KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING:
            case KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED:
            case KEY_EDITABLE_WFC_MODE:
            case KEY_EDITABLE_WFC_ROAMING_MODE:
            case KEY_EXTRA_SHOW_ROAMING_WFC_MODE:
                if (!orig.getBoolean(key, false)) {
                    if (copy == null) copy = new PersistableBundle(orig);
                    copy.putBoolean(key, true);
                }
                break;
            case KEY_HIDE_WFC_MODE_OPTION:
            case KEY_HIDE_WFC_MODE_IN_ROAMING:
            case KEY_CARRIER_HIDE_WFC:
                if (orig.getBoolean(key, true)) {
                    if (copy == null) copy = new PersistableBundle(orig);
                    copy.putBoolean(key, false);
                }
                break;
            case KEY_CARRIER_DEFAULT_WFC_IMS_MODE:
            case KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_MODE:
                if (orig.getInt(key, -1) != WFC_MODE_WIFI_PREFERRED) {
                    if (copy == null) copy = new PersistableBundle(orig);
                    copy.putInt(key, WFC_MODE_WIFI_PREFERRED);
                }
                break;
            case KEY_CROSS_SIM_SPN_FORMAT:
                if (orig.getInt(key, -1) != 1) {
                    if (copy == null) copy = new PersistableBundle(orig);
                    copy.putInt(key, 1);
                }
                break;
            case KEY_SUPPORT_VOICE_LINK_SCENE:
                if (orig.getInt(key, 0) != 31) {
                    if (copy == null) copy = new PersistableBundle(orig);
                    copy.putInt(key, 31);
                }
                break;
            default:
                break;
        }
        return copy;
    }

    static boolean hasAllBackupCallingKeys(PersistableBundle orig) {
        if (orig == null) return false;
        return orig.getBoolean(KEY_CROSS_SIM_IMS_AVAILABLE, false)
                && orig.getBoolean(KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC, false)
                && orig.getBoolean(KEY_CARRIER_WFC_IMS_AVAILABLE, false)
                && orig.getBoolean(KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING, false)
                && orig.getInt(KEY_CARRIER_DEFAULT_WFC_IMS_MODE, -1) == WFC_MODE_WIFI_PREFERRED
                && orig.getBoolean(KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED, false)
                && orig.getInt(KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_MODE, -1) == WFC_MODE_WIFI_PREFERRED
                && orig.getBoolean(KEY_EDITABLE_WFC_MODE, false)
                && orig.getBoolean(KEY_EDITABLE_WFC_ROAMING_MODE, false)
                && orig.getBoolean(KEY_EXTRA_SHOW_ROAMING_WFC_MODE, false)
                && !orig.getBoolean(KEY_HIDE_WFC_MODE_OPTION, true)
                && !orig.getBoolean(KEY_HIDE_WFC_MODE_IN_ROAMING, true)
                && !orig.getBoolean(KEY_CARRIER_HIDE_WFC, true)
                && orig.getInt(KEY_CROSS_SIM_SPN_FORMAT, -1) == 1
                && orig.getInt(KEY_SUPPORT_VOICE_LINK_SCENE, 0) == 31;
    }

    static void putBackupCallingKeys(PersistableBundle bundle) {
        bundle.putBoolean(KEY_CROSS_SIM_IMS_AVAILABLE, true);
        bundle.putBoolean(KEY_ENABLE_CROSS_SIM_OPPORTUNISTIC, true);
        bundle.putBoolean(KEY_CARRIER_WFC_IMS_AVAILABLE, true);
        bundle.putBoolean(KEY_CARRIER_VOLTE_OVERRIDE_WFC_PROVISIONING, true);
        bundle.putInt(KEY_CARRIER_DEFAULT_WFC_IMS_MODE, WFC_MODE_WIFI_PREFERRED);
        bundle.putBoolean(KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_ENABLED, true);
        bundle.putInt(KEY_CARRIER_DEFAULT_WFC_IMS_ROAMING_MODE, WFC_MODE_WIFI_PREFERRED);
        bundle.putBoolean(KEY_EDITABLE_WFC_MODE, true);
        bundle.putBoolean(KEY_EDITABLE_WFC_ROAMING_MODE, true);
        bundle.putBoolean(KEY_EXTRA_SHOW_ROAMING_WFC_MODE, true);
        bundle.putBoolean(KEY_HIDE_WFC_MODE_OPTION, false);
        bundle.putBoolean(KEY_HIDE_WFC_MODE_IN_ROAMING, false);
        bundle.putBoolean(KEY_CARRIER_HIDE_WFC, false);
        bundle.putInt(KEY_CROSS_SIM_SPN_FORMAT, 1);
        bundle.putInt(KEY_SUPPORT_VOICE_LINK_SCENE, 31);
    }
}

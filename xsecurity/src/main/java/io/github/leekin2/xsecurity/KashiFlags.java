package io.github.leekin2.xsecurity;

import android.content.Context;
import android.content.Intent;
import android.hardware.Sensor;
import android.hardware.SensorManager;
import io.github.leekin2.xapps.common.DeviceCapabilities;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.luckypray.dexkit.query.matchers.MethodMatcher;
import org.luckypray.dexkit.wrap.DexMethod;

/**
 * Version-independent feature flag definitions for Security Center, resolved via DexKit string and
 * call-graph anchors (cached per APK build in {@link DexTargets}) so every flag group works across
 * Security 13.6.x, 13.7.x, 13.8.0, 13.8.1 and newer builds without hardcoded R8 names.
 */
final class KashiFlags {
    private KashiFlags() { }

    /**
     * Runtime sensor gate returned when {@link #resolveGroup} runs during early {@code onPackageReady}
     * before {@code ActivityThread.currentApplication()} exists.
     */
    enum SensorGate {
        GYROSCOPE,
        CAR_SICKNESS;

        boolean isSatisfied() {
            Context ctx = Features.currentApplication();
            return switch (this) {
                case GYROSCOPE -> hasGyroscope(ctx);
                case CAR_SICKNESS -> Features.enabled(Features.CAR_SICKNESS) && hasCarSicknessSensors(ctx);
            };
        }
    }

    private static volatile Boolean cachedHasGyroscope;
    private static volatile Boolean cachedHasCarSicknessSensors;

    record Exact(String group, String className, String methodName, int argc, String answer) { }

    /**
     * Class anchor:
     * - starts with "@" -> fixed non-obfuscated class name
     * - starts with "#" -> logical key in CLASS_ANCHORS
     * - null -> global method search across APK
     */
    record StrFlag(String group, String id, String classAnchor, int argc, String answer, String... strings) { }

    /** Logical obfuscated class keys -> unique strings identifying each class. */
    private static final Map<String, String[]> CLASS_ANCHORS = Map.ofEntries(
            Map.entry("#am_ads", new String[] {"am_notification_data", "am_global_adv_cache_data_save_time"}),
            Map.entry("#pj_p", new String[] {"key_hp_optimize_point_value", "key_sc_setting_news_recommend"}),
            Map.entry("#p8_i", new String[] {"BeautyUtils", "pref_support_front_light"}),
            Map.entry("#q8_f", new String[] {"ConversationBoxVoicePrintManager", "persist.vendor.audio.vpnr.config"}),
            Map.entry("#q8_v", new String[] {"ConversationManager", "pref_is_phone_support_conversation"}),
            Map.entry("#s8_b", new String[] {"conversation_box_support_feature", "ConversationManager"}),
            Map.entry("#w8_ga", new String[] {"support_voip_record", "support_conversation_toolbox_voiprecord"}),
            Map.entry("#w8_ha", new String[] {"isSupportCallTranslation", "ruyi", "rothko"}),
            Map.entry("#w8_ia", new String[] {"read state from cache : ", "remote support: ", "checkIsDeviceSupport fail "}),
            Map.entry("#gb_perf", new String[] {"support_displayfeature_gamemode_HDR", "DisplayEnhanceHelper"}),
            Map.entry("#gb_b", new String[] {"ro.vendor.touchfeature.type", "support_game_turbo_func_flags"}),
            Map.entry("#gb_b2", new String[] {"GyroBoostHelper", "ro.miui.support.gyroboost"}),
            Map.entry("#gb_o0", new String[] {"GameBoosterFeatureUtils", "support_game_gunsight", "remove_vgpaper"}),
            Map.entry("#gb_t", new String[] {"DisplayFeatureGameModeU", "ro.vendor.gcp.enable"}),
            Map.entry("#gb_v1", new String[] {"com.tencent.tmgp.sgame", "com.tencent.lolm", "com.netease.sky5"}),
            Map.entry("#gb_x", new String[] {"DYNAMIC_PERFORMANCE_STATUS", "persist.sys.smartop.support_dynamic_performance"}),
            Map.entry("#i9_b", new String[] {"VibrationUtils", "getGameMotorAppList"}),
            Map.entry("#l9_b", new String[] {"DedicatedNetBoosterFeatureUtils", "config_dba_game_whitelist"}),
            Map.entry("#q9_a", new String[] {"GBToolsFunctionManager", "getSupportFunctions: error"}),
            Map.entry("#s9_a", new String[] {"GameAudioUtils", "gt_global_sound_effect_switch"}),
            Map.entry("#ua_b", new String[] {"SMotionManager", "SUPER_MISTOUCH"}),
            Map.entry("#z9_c", new String[] {"miui.intent.action.AD_TRANS", "support_wild_boost"}),
            Map.entry("#cp_e", new String[] {"ChargeProtectionUtils", "closeCommonProtect: "}),
            Map.entry("#cp_s", new String[] {"SmartChargeProtectManager", "key_support_night_charge"}),
            Map.entry("#nh_g", new String[] {"PowerSaverUtils", "persist.sys.power_mode_support"}),
            Map.entry("#oh_v", new String[] {"PowerNoticeUI", "/system/media/audio/ui/charging.ogg"}),
            Map.entry("#rk_j", new String[] {"SuperPowerUtils", "support_wild_boost_bat_perf"}),
            Map.entry("#xh_c", new String[] {"BatteryHealthUtils", "pc_sec_user0_ui_soh"}),
            Map.entry("#xh_c0", new String[] {"PowerUtils", "POWER_SUPERSAVE_MODE_OPEN"}),
            Map.entry("#xh_k0", new String[] {"hammerhead", "game_IsAntiMsg"}),
            Map.entry("#cm_b0", new String[] {"isProtectedDataApp", "CommonUtils"}),
            Map.entry("#cm_b2", new String[] {"ShutDownPasswordUtils", "is not support shutdown password, not above os3 version"}),
            Map.entry("#el_m", new String[] {"settings_sms_risk_warn_enable", "content://com.android.mms.prefprovider/showTemplate"}),
            Map.entry("#r6_b", new String[] {"support_travel_comfort_solution", "jinghu", "violin"}),
            Map.entry("#t7_a", new String[] {"DockFeature", "isSupportDock: isSupportFreeform="}),
            Map.entry("#lb_g", new String[] {"DisplayEffectUtils", "support_videobox_cinema_adapt_ce"}),
            Map.entry("#lb_p", new String[] {"SpatializerWrapper", "persist.vendor.audio.cinema.support"}),
            Map.entry("#lb_q", new String[] {"TheatreModeUtils", "put lut prop : "}),
            Map.entry("#lb_v", new String[] {"VideoBoxUtils", "startVideoBoxMode"}),
            Map.entry("#lb_x", new String[] {"VideoEffectUtils", "ro.vendor.media.video.frc.support"})
    );

    /** Non-obfuscated public methods whose names stay stable across builds. */
    private static final Exact[] EXACTS = {
            new Exact("SYSTEM", "com.miui.bubbles.utils.BubbleUpManager", "isSupportBubbleUpNotification", 0, "true"),
            new Exact("SYSTEM", "com.miui.common.card.models.CommonlyUsedFunctionCardModel", "isEditBtnVisible", 0, "0"),
            new Exact("SYSTEM", "com.miui.earthquakewarning.utils.Utils", "showEqmEntry", 1, "true"),
            new Exact("SYSTEM", "com.miui.electricrisk.AiGuardUtils", "checkServiceAvailable", 0, "true"),
            new Exact("SYSTEM", "com.miui.electricrisk.AiGuardUtils", "isPhoneScamSupported", 1, "true"),
            new Exact("SYSTEM", "com.miui.securitycenter.osbot.handler.FraudProtectHandler", "checkServiceAvailable", 0, "true"),
            new Exact("SYSTEM", "com.miui.securitycenter.osbot.handler.FraudProtectHandler", "isPhoneScamSupported", 1, "true"),
            new Exact("SYSTEM", "com.miui.warningcenter.caraccident.CarAccidentUtils", "isSupportCarAccidentAudioDetect", 0, "true"),
            new Exact("SYSTEM", "com.miui.warningcenter.caraccident.CarAccidentUtils", "isSupportCarAccidentDetect", 1, "true"),
    };

    /** String-anchored methods across all 6 feature groups. */
    private static final StrFlag[] STRING_FLAGS = {
            // --- ADS ---
            new StrFlag("ADS", "ads_am_enable", "#am_ads", 0, "false", "am_ads_enable"),
            new StrFlag("ADS", "ads_am_update", "#am_ads", 0, "false", "am_update_app_notify"),
            new StrFlag("ADS", "ads_sc_news", "#pj_p", 0, "false", "key_sc_setting_news_recommend"),

            // --- CALL ---
            new StrFlag("CALL", "call_p8i_mars", "#p8_i", 0, "true", "mars"),
            new StrFlag("CALL", "call_p8i_light", "#p8_i", 0, "true", "pref_support_front_light"),
            new StrFlag("CALL", "call_p8i_vcb", "#p8_i", 0, "true", "persist.vendor.vcb.ability"),
            new StrFlag("CALL", "call_q8f_vpnr", "#q8_f", 0, "true", "ro.vendor.audio.vpnr.support"),
            new StrFlag("CALL", "call_q8v_conv", "#q8_v", 0, "true", "pref_is_phone_support_conversation"),
            new StrFlag("CALL", "call_q8v_meet", "#q8_v", 0, "true", "ro.vendor.audio.meeting.mode"),
            new StrFlag("CALL", "call_q8v_gest", "#q8_v", 0, "true", "isAppSupportGesture :"),
            new StrFlag("CALL", "call_s8b_denoise", "#s8_b", 1, "true", "android.media.audiofx.DeNoiseUtils", "isDeNoiseAvailable"),
            new StrFlag("CALL", "call_s8b_prop", "#s8_b", 0, "true", "ro.vendor.audio.denoiseutils"),
            new StrFlag("CALL", "call_w8g_voiprec", "#w8_ga", 0, "true", "support_voip_record", "support_conversation_toolbox_voiprecord"),
            new StrFlag("CALL", "call_w8g_region", "#w8_ga", 0, "true", "ro.miui.region", "CN"),
            new StrFlag("CALL", "call_w8h_dev", "#w8_ha", 0, "true", "ruyi", "rothko", "degas"),
            new StrFlag("CALL", "call_w8i_vtcam", "#w8_ia", 0, "true", "read state from cache : ", "remote support: "),

            // --- POWER ---
            new StrFlag("POWER", "pwr_night_chg", "@com.miui.powercenter.charge.protect.NightChargeProtectManager", 0, "true", "persist.vendor.night.charge"),
            new StrFlag("POWER", "pwr_cp_s_key", "#cp_s", 0, "true", "key_support_night_charge"),
            new StrFlag("POWER", "pwr_cp_s_prop", "#cp_s", 0, "true", "persist.vendor.night.charge"),
            new StrFlag("POWER", "pwr_nhg_perf", "#nh_g", 0, "true", "persist.sys.power_mode_support"),
            new StrFlag("POWER", "pwr_nhg_stable", "#nh_g", 0, "true", "is stable ", ", is table "),
            new StrFlag("POWER", "pwr_ohv_ext", "#oh_v", 0, "true", "support_extreme_battery_saver"),
            new StrFlag("POWER", "pwr_rkj_wild", "#rk_j", 0, "true", "support_wild_boost_bat_perf"),
            new StrFlag("POWER", "pwr_xhc_life", "#xh_c", 0, "true", "isBatteryLifeFunctionSupported"),
            new StrFlag("POWER", "pwr_xhc_obs", "#xh_c", 0, "true", "obsidian", "malachite"),
            new StrFlag("POWER", "pwr_xhc_roth", "#xh_c", 0, "true", "rothko", "degas"),
            new StrFlag("POWER", "pwr_xhc0_hang", "#xh_c0", 0, "true", "support_hangup_while_screen_off"),
            new StrFlag("POWER", "pwr_top_speed", null, 0, "true", "persist.vendor.accelerate.charge"),

            // --- SYSTEM ---
            new StrFlag("SYSTEM", "sys_am_force", "@com.miui.appmanager.AppManageUtils", 1, "true", "ro.miui.support_force_enable", "miui.supportDisabled"),
            new StrFlag("SYSTEM", "sys_am_blk", "@com.miui.appmanager.AppManageUtils", 2, "false", "com.facemoji.lite.xiaomi", "com.tiktok.manager"),
            new StrFlag("SYSTEM", "sys_b0_prot", "#cm_b0", 3, "false", "isProtectedDataApp"),
            new StrFlag("SYSTEM", "sys_b2_shut", "#cm_b2", 1, "true", "is not support shutdown password, not above os3 version"),
            new StrFlag("SYSTEM", "sys_r6b_travel", "#r6_b", 0, "true", "support_travel_comfort_solution"),
            new StrFlag("SYSTEM", "sys_t7a_dock", "#t7_a", 1, "true", "isSupportDock: isSupportFreeform="),

            // --- VIDEO ---
            new StrFlag("VIDEO", "vid_snd_surr", "@com.miui.gamebooster.videobox.utils.MiSoundEffectUtils", 0, "true", "ro.vendor.audio.surround.support"),
            new StrFlag("VIDEO", "vid_snd_voc", "@com.miui.gamebooster.videobox.utils.MiSoundEffectUtils", 0, "true", "ro.vendor.audio.vocal.support"),
            new StrFlag("VIDEO", "vid_lbg_3d", "#lb_g", 0, "true", "support_videobox_cinema_adapt_ce"),
            new StrFlag("VIDEO", "vid_lbg_disp", "#lb_g", 0, "true", "support_videobox_display_effect"),
            new StrFlag("VIDEO", "vid_lbg_style", "#lb_g", 0, "true", "ro.vendor.media.video.style.support"),
            new StrFlag("VIDEO", "vid_lbp_cin", "#lb_p", 0, "true", "persist.vendor.audio.cinema.support"),
            new StrFlag("VIDEO", "vid_lbp_imm", "#lb_p", 0, "true", "isSupportImmersionSound: "),
            new StrFlag("VIDEO", "vid_lbq_3d", "#lb_q", 1, "true", "isSupportCinemaVisionWith3d: "),
            new StrFlag("VIDEO", "vid_lbq_feat", "#lb_q", 1, "true", "supportTheatreModeFeature = "),
            new StrFlag("VIDEO", "vid_lbq_imm", "#lb_q", 0, "true", "Immersive="),
            new StrFlag("VIDEO", "vid_lbv_box", "#lb_v", 0, "true", "is_support_video_tool_box"),
            new StrFlag("VIDEO", "vid_lbx_frc", "#lb_x", 0, "true", "ro.vendor.media.video.frc.support"),
            new StrFlag("VIDEO", "vid_lbx_ais", "#lb_x", 0, "true", "debug.config.media.video.ais.support"),
            new StrFlag("VIDEO", "vid_lbx_vpp", "#lb_x", 0, "true", "ro.vendor.media.video.vpp.support"),
            new StrFlag("VIDEO", "vid_lbx_dv_app", "#lb_x", 1, "true", "isAppSupportDolbyVision: pkgName = "),
            new StrFlag("VIDEO", "vid_lbx_meet", "#lb_x", 0, "true", "ro.vendor.media.video.meeting.support"),
            new StrFlag("VIDEO", "vid_lbx_dv_dev", "#lb_x", 0, "true", "isDeviceSupportDolbyVision = "),
            new StrFlag("VIDEO", "vid_lbx_conv_ais", "#lb_x", 1, "true", "isSupportConversationAIS return false cause of pkgName is null"),

            // --- GAME ---
            new StrFlag("GAME", "gm_beauty", "@com.miui.gamebooster.beauty.BeautyService", 1, "true", "topActivity = ", "sceneOneSupport = "),
            new StrFlag("GAME", "gm_perf_hdr", "#gb_perf", 1, "true", "support_displayfeature_gamemode_HDR"),
            new StrFlag("GAME", "gm_mute_start", "@com.miui.gamebooster.utils.AppVolumeController$a", 1, "true", "isMuteStartSupported: false, is international build"),
            new StrFlag("GAME", "gm_ve_res", "@com.miui.gamebooster.utils.GameBoxVisionEnhanceUtils", 0, "true", "isSupportResolution "),
            new StrFlag("GAME", "gm_upq_prop", "@com.miui.gamebooster.utils.UPQModeUtils", 0, "true", "persist.sys.smartop.support_ysre"),
            new StrFlag("GAME", "gm_b_touch", "#gb_b", 0, "true", "ro.vendor.touchfeature.type", "support_game_turbo_func_flags"),
            new StrFlag("GAME", "gm_b2_gyro_g", "#gb_b2", 1, "true", "GyroBoostHelper", ", support: "),
            new StrFlag("GAME", "gm_b2_gyro_d", "#gb_b2", 0, "true", "ro.miui.support.gyroboost"),
            new StrFlag("GAME", "gm_gpu_upq_0", "@com.miui.gamebooster.utils.gpu.GpuUPQModeUtils", 0, "true", "persist.sys.smartop.support_ysre"),
            new StrFlag("GAME", "gm_o0_vgpaper", "#gb_o0", 0, "false", "remove_vgpaper"),
            new StrFlag("GAME", "gm_o0_dfps", "#gb_o0", 0, "true", "support_video_dfps"),
            new StrFlag("GAME", "gm_o0_voice", "#gb_o0", 0, "true", "ro.vendor.audio.voice.change.support"),
            new StrFlag("GAME", "gm_o0_macro", "#gb_o0", 0, "true", "support_mi_game_macro"),
            new StrFlag("GAME", "gm_o0_vid", "#gb_o0", 0, "true", "debug.game.video.support"),
            new StrFlag("GAME", "gm_o0_disp", "#gb_o0", 0, "true", "support_displayfeature_gamemode"),
            new StrFlag("GAME", "gm_o0_stable", "#gb_o0", 0, "true", "stable"),
            new StrFlag("GAME", "gm_o0_wifill", "#gb_o0", 0, "true", "support_wifi_low_latency_mode"),
            new StrFlag("GAME", "gm_o0_rps", "#gb_o0", 0, "true", "support_network_rps_mode"),
            new StrFlag("GAME", "gm_o0_netopt", "#gb_o0", 0, "true", "isSupportNetworkOpt : "),
            new StrFlag("GAME", "gm_o0_paper", "#gb_o0", 0, "true", "support_paper_eyecare"),
            new StrFlag("GAME", "gm_o0_mirihi", "#gb_o0", 0, "true", "hasMirihiSupport"),
            new StrFlag("GAME", "gm_o0_smartchg", "#gb_o0", 0, "true", "isSupportSlowCharging: persist.vendor.smartchg = "),
            new StrFlag("GAME", "gm_o0_touch", "#gb_o0", 0, "true", "support_touchfeature_gamemode"),
            new StrFlag("GAME", "gm_o0_mitime", "#gb_o0", 0, "true", "support_game_mi_time"),
            new StrFlag("GAME", "gm_o0_dsda", "#gb_o0", 0, "true", "miui_dsda"),
            new StrFlag("GAME", "gm_o0_holdon", "#gb_o0", 0, "false", "remove_screen_off_hold_on"),
            new StrFlag("GAME", "gm_o0_gunsight", "#gb_o0", 0, "true", "support_game_gunsight"),
            new StrFlag("GAME", "gm_o0_dualdata", "#gb_o0", 0, "true", "config_is_dual_data_support"),
            new StrFlag("GAME", "gm_o0_mtkhdr", "#gb_o0", 0, "true", "ro.vendor.pq.disp_game_HDR_support"),
            new StrFlag("GAME", "gm_o0_viceims", "#gb_o0", 0, "true", "isViceImsAutoRejectSupport"),
            new StrFlag("GAME", "gm_o0_aiacc", "#gb_o0", 1, "true", "isSupportAIAccelerate : "),
            new StrFlag("GAME", "gm_o0_voiceassist", "#gb_o0", 1, "true", "com.miui.voiceassist"),
            new StrFlag("GAME", "gm_o0_aisub", "#gb_o0", 1, "true", "checkAISubtitle Result = "),
            new StrFlag("GAME", "gm_o0_gaud", "#gb_o0", 0, "true", "ro.vendor.audio.game.effect"),
            new StrFlag("GAME", "gm_o0_gwsd", "#gb_o0", 0, "true", "isGwsdSupport"),
            new StrFlag("GAME", "gm_o0_gmode", "#gb_o0", 0, "true", "ro.vendor.audio.game.mode"),
            new StrFlag("GAME", "gm_o0_dim", "#gb_o0", 0, "true", "support_game_dim"),
            new StrFlag("GAME", "gm_o0_cepheus", "#gb_o0", 0, "true", "cepheus", "grus"),
            new StrFlag("GAME", "gm_o0_autobr", "#gb_o0", 0, "true", "support_autobrightness_optimize"),
            new StrFlag("GAME", "gm_o0_cell", "#gb_o0", 0, "true", "isCellularNetworkSupport"),
            new StrFlag("GAME", "gm_o0_ndds", "#gb_o0", 0, "true", "support_disable_ndds_sim"),
            new StrFlag("GAME", "gm_t_hdr", "#gb_t", 0, "true", "support_displayfeature_gamemode_HDR"),
            new StrFlag("GAME", "gm_t_gcp", "#gb_t", 0, "true", "ro.vendor.gcp.enable"),
            new StrFlag("GAME", "gm_v1_pubg", "#gb_v1", 1, "true", "com.tencent.tmgp.sgame", "com.tencent.tmgp.pubgmhd"),
            new StrFlag("GAME", "gm_x_dynperf", "#gb_x", 0, "true", "persist.sys.smartop.support_dynamic_performance"),
            new StrFlag("GAME", "gm_i9_eff", "#i9_b", 0, "true", "ro.vendor.audio.game.effect"),
            new StrFlag("GAME", "gm_i9_vib", "#i9_b", 0, "true", "ro.vendor.audio.game.vibrate"),
            new StrFlag("GAME", "gm_i9_pubg", "#i9_b", 0, "true", "com.tencent.tmgp.pubgmhd"),
            new StrFlag("GAME", "gm_l9_dba", "#l9_b", 1, "true", "config_dba_game_whitelist"),
            new StrFlag("GAME", "gm_s9_imm", "#s9_a", 0, "true", "isGameImmersionSoundSupported: "),
            new StrFlag("GAME", "gm_ua_algo", "#ua_b", 0, "true", "SUPER ALGO"),
            new StrFlag("GAME", "gm_ua_chip", "#ua_b", 0, "true", "SUPER CHIP"),
            new StrFlag("GAME", "gm_ua_core", "#ua_b", 0, "true", "SUPER CORE"),
            new StrFlag("GAME", "gm_ua_hot", "#ua_b", 0, "true", "SUPER_HOTAREA"),
            new StrFlag("GAME", "gm_ua_mis", "#ua_b", 0, "true", "SUPER_MISTOUCH"),
            new StrFlag("GAME", "gm_ua_vib", "#ua_b", 0, "true", "SUPER_VIBRATOR"),
            new StrFlag("GAME", "gm_z9_wild", "#z9_c", 0, "true", "support_wild_boost"),
    };

    /** Resolves all methods and constant answers for one flag group using DexKit. */
    static Map<Method, Object> resolveGroup(String group, DexTargets targets, ClassLoader loader) {
        Map<Method, Object> out = new LinkedHashMap<>();
        Context ctx = Features.currentApplication();
        boolean hasTelephony = Features.allowTelephony(ctx);
        boolean hasVibrator = Features.allowVibrator(ctx);
        boolean hasWireless = Features.allowWirelessCharging();
        boolean allowSuperRes = isSuperResFlagsAllowed(
                Features.enabled(Features.GT_SUPER_RES),
                DeviceCapabilities.isXringSoc(),
                DeviceCapabilities.hasGpp(),
                SecurityHooks.isSuperResHardwareSupported());
        if ("CALL".equals(group) && !hasTelephony) {
            return out;
        }
        Map<String, Class<?>> classCache = new HashMap<>();

        // 1. Exact non-obfuscated methods
        for (Exact e : EXACTS) {
            if (!e.group().equals(group)) continue;
            if (!isExactAllowed(e.className(), e.methodName(), hasTelephony, hasVibrator, hasWireless)) continue;
            try {
                Class<?> cls = Class.forName(e.className(), false, loader);
                for (Method m : cls.getDeclaredMethods()) {
                    if (m.getName().equals(e.methodName()) && m.getParameterCount() == e.argc()
                            && fits(m.getReturnType(), e.answer())) {
                        out.putIfAbsent(m, answer(m.getReturnType(), e.answer()));
                    }
                }
            } catch (Throwable ignored) { }
        }

        // 2. String-anchored methods
        for (StrFlag f : STRING_FLAGS) {
            if (!f.group().equals(group)) continue;
            if (!isStringFlagAllowed(f.id(), hasTelephony, hasVibrator, hasWireless, allowSuperRes)) continue;
            SensorGate gate = sensorGateForFlag(f.id());
            if (gate != null) {
                if (gate == SensorGate.CAR_SICKNESS && !Features.enabled(Features.CAR_SICKNESS)) continue;
                if (ctx != null && !isSensorGateSatisfied(gate, ctx)) continue;
            }
            try {
                Class<?> owner = resolveClass(f.classAnchor(), classCache, targets, loader);
                if (f.classAnchor() != null && owner == null) continue;
                String ret = returnTypeName(f.answer());
                List<Method> found = owner != null
                        ? targets.inClassUsing("kf_" + f.id(), owner, ret, f.argc(), f.strings())
                        : targets.matching("kf_" + f.id(), () -> {
                            MethodMatcher mm = MethodMatcher.create().returnType(ret).usingStrings(List.of(f.strings()));
                            if (f.argc() >= 0) mm.paramCount(f.argc());
                            return mm;
                        });
                for (Method m : found) {
                    if (acceptStringFlagMethod(f.id(), m) && fits(m.getReturnType(), f.answer())) {
                        Object value = (gate != null && ctx == null) ? gate : answer(m.getReturnType(), f.answer());
                        out.putIfAbsent(m, value);
                    }
                }
            } catch (Throwable ignored) { }
        }

        // 3. Structural resolvers for stringless methods in each group
        try {
            switch (group) {
                case "CALL" -> resolveCallStructural(out, classCache, targets, loader);
                case "VIDEO" -> resolveVideoStructural(out, classCache, targets, loader);
                case "GAME" -> resolveGameStructural(out, classCache, targets, loader, hasTelephony, hasVibrator, hasWireless, allowSuperRes);
                case "POWER" -> resolvePowerStructural(out, classCache, targets, loader);
                case "SYSTEM" -> resolveSystemStructural(out, classCache, targets, loader, ctx, hasTelephony, hasVibrator, hasWireless);
            }
        } catch (Throwable ignored) { }

        return out;
    }

    /** Gates exact-named cellular/scam/accident flags on real device hardware. */
    static boolean isExactAllowed(String className, String methodName,
            boolean hasTelephony, boolean hasVibrator, boolean hasWireless) {
        if (className == null || methodName == null) return false;
        if (!hasTelephony) {
            if ("com.miui.securitycenter.osbot.handler.FraudProtectHandler".equals(className)) return false;
            if ("com.miui.warningcenter.caraccident.CarAccidentUtils".equals(className)) return false;
            if ("com.miui.electricrisk.AiGuardUtils".equals(className)
                    && "isPhoneScamSupported".equals(methodName)) return false;
        }
        return true;
    }

    /** Gates SR/FRC/GPP/UPQ game flags strictly on feature toggle + non-XRING GPP/SR hardware. */
    static boolean isSuperResFlagsAllowed(boolean featureEnabled, boolean xringSoc,
            boolean hasGpp, boolean superResHwSupported) {
        return featureEnabled && !xringSoc && (hasGpp || superResHwSupported);
    }

    private static SensorGate sensorGateForFlag(String flagId) {
        if ("gm_b2_gyro_d".equals(flagId) || "gm_b2_gyro_g".equals(flagId)) {
            return SensorGate.GYROSCOPE;
        }
        if ("sys_r6b_travel".equals(flagId)) {
            return SensorGate.CAR_SICKNESS;
        }
        return null;
    }

    private static boolean isSensorGateSatisfied(SensorGate gate, Context ctx) {
        return switch (gate) {
            case GYROSCOPE -> hasGyroscope(ctx);
            case CAR_SICKNESS -> hasCarSicknessSensors(ctx);
        };
    }

    static boolean hasGyroscope(Context ctx) {
        Boolean cached = cachedHasGyroscope;
        if (cached != null) return cached;
        Context resolved = ctx != null ? ctx : Features.currentApplication();
        if (resolved == null) return false;
        try {
            Object raw = resolved.getSystemService(Context.SENSOR_SERVICE);
            if (raw instanceof SensorManager sm) {
                boolean ok = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
                cachedHasGyroscope = ok;
                return ok;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    static boolean hasCarSicknessSensors(Context ctx) {
        Boolean cached = cachedHasCarSicknessSensors;
        if (cached != null) return cached;
        Context resolved = ctx != null ? ctx : Features.currentApplication();
        if (resolved == null) return false;
        try {
            Object raw = resolved.getSystemService(Context.SENSOR_SERVICE);
            if (raw instanceof SensorManager sm) {
                boolean hasGyro = sm.getDefaultSensor(Sensor.TYPE_GYROSCOPE) != null;
                boolean hasAccel = sm.getDefaultSensor(Sensor.TYPE_ACCELEROMETER) != null
                        || sm.getDefaultSensor(Sensor.TYPE_LINEAR_ACCELERATION) != null;
                boolean ok = hasGyro && hasAccel;
                cachedHasCarSicknessSensors = ok;
                return ok;
            }
        } catch (Throwable ignored) { }
        return false;
    }

    /** Gates string-anchored cellular/SIM, vibrator/4D-haptic, and reverse-wireless flags on device hardware. */
    static boolean isStringFlagAllowed(String flagId,
            boolean hasTelephony, boolean hasVibrator, boolean hasWireless) {
        return isStringFlagAllowed(flagId, hasTelephony, hasVibrator, hasWireless, true);
    }

    /** Gates string-anchored flags including SR/FRC/GPP/UPQ hardware capability. */
    static boolean isStringFlagAllowed(String flagId,
            boolean hasTelephony, boolean hasVibrator, boolean hasWireless, boolean allowSuperRes) {
        if (flagId == null) return false;
        if (!allowSuperRes) {
            switch (flagId) {
                case "gm_ve_res":
                case "gm_upq_prop":
                case "gm_gpu_upq_0":
                case "gm_gpu_upq_1":
                    return false;
                default:
                    break;
            }
        }
        if (!hasTelephony) {
            if (flagId.startsWith("call_")) return false;
            switch (flagId) {
                case "gm_o0_dsda":
                case "gm_o0_dualdata":
                case "gm_o0_viceims":
                case "gm_o0_gwsd":
                case "gm_o0_cell":
                case "gm_o0_ndds":
                case "pwr_xhc0_hang":
                    return false;
                default:
                    break;
            }
        }
        if (!hasVibrator) {
            switch (flagId) {
                case "gm_i9_vib":
                case "gm_i9_eff":
                case "gm_i9_pubg":
                case "gm_ua_vib":
                    return false;
                default:
                    break;
            }
        }
        if (!hasWireless) {
            String lower = flagId.toLowerCase(java.util.Locale.ROOT);
            if (lower.contains("wls") || lower.contains("wireless")) return false;
        }
        return true;
    }

    /** Gates structural DexKit matchers that touch telephony or SMS/SIM APIs. */
    static boolean isStructuralAllowed(String id,
            boolean hasTelephony, boolean hasVibrator, boolean hasWireless) {
        return isStructuralAllowed(id, hasTelephony, hasVibrator, hasWireless, true);
    }

    static boolean isStructuralAllowed(String id,
            boolean hasTelephony, boolean hasVibrator, boolean hasWireless, boolean allowSuperRes) {
        if (id == null) return false;
        if (!hasTelephony && ("kf_o0_u0".equals(id) || "kf_elm_o".equals(id) || "CALL".equals(id))) {
            return false;
        }
        if (!allowSuperRes && ("kf_ve".equals(id) || "kf_upq".equals(id) || "kf_gpu_upq".equals(id))) {
            return false;
        }
        return true;
    }

    /** Builds a parameter-signature-aware cache key for {@link DexTargets#invokedBy} so R8 overloads never collide. */
    static String invokedByCacheKey(String prefix, Method method) {
        StringBuilder sb = new StringBuilder(prefix).append('_').append(method.getName()).append('(');
        Class<?>[] params = method.getParameterTypes();
        for (int i = 0; i < params.length; i++) {
            if (i > 0) sb.append(',');
            sb.append(params[i].getName());
        }
        sb.append(")->").append(method.getReturnType().getName());
        return sb.toString();
    }

    private static Class<?> resolveClass(String anchor, Map<String, Class<?>> cache, DexTargets targets, ClassLoader loader) {
        if (anchor == null) return null;
        if (cache.containsKey(anchor)) return cache.get(anchor);
        Class<?> cls = null;
        try {
            if (anchor.startsWith("@")) {
                cls = Class.forName(anchor.substring(1), false, loader);
            } else if (anchor.startsWith("#")) {
                String[] strings = CLASS_ANCHORS.get(anchor);
                if (strings != null) {
                    // Explicit inner-class anchors keep inner class; all others climb to the outer class.
                    boolean allowInner = anchor.equals("#w8_ga") || anchor.equals("#w8_ha") || anchor.equals("#w8_ia");
                    cls = allowInner
                            ? targets.classUsing("kf_cls_" + anchor.substring(1), strings)
                            : targets.outerClassUsing("kf_cls_" + anchor.substring(1), strings);
                }
            }
        } catch (Throwable ignored) { }
        cache.put(anchor, cls);
        return cls;
    }

    // --- Structural resolvers -------------------------------------------------------------------

    private static void resolveCallStructural(Map<Method, Object> out, Map<String, Class<?>> cache,
                                              DexTargets targets, ClassLoader loader) throws Throwable {
        // p8.a: find its inner enum ("aisubtitle", "portrait_center", "vt_camera", "privacy_global")
        Class<?> p8aEnum = targets.classUsing("kf_cls_p8a_enum", "aisubtitle", "portrait_center", "vt_camera", "privacy_global");
        Class<?> p8a = p8aEnum != null ? p8aEnum.getEnclosingClass() : null;
        List<Method> p8aFlags = new ArrayList<>();
        if (p8a != null) {
            // Exclude SPLIT_SCENE-only helpers (those invoke java.util.Set.size()).
            List<Method> sizeCheckers = targets.matching("kf_p8a_size", () -> MethodMatcher.create()
                    .declaredClass(p8a.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().declaredClass("java.util.Set").name("size")));
            for (Method m : p8a.getDeclaredMethods()) {
                if (m.getReturnType() != boolean.class || m.getParameterCount() != 0
                        || Modifier.isStatic(m.getModifiers()) || Modifier.isAbstract(m.getModifiers())) continue;
                if (sizeCheckers.contains(m)) continue;
                out.putIfAbsent(m, true);
                p8aFlags.add(m);
            }
        }
        // p8.i: H/J/K invoke p8.a boolean() methods; U invokes b0 ("mars")
        Class<?> p8i = resolveClass("#p8_i", cache, targets, loader);
        if (p8i != null && p8a != null) {
            for (Method m : targets.matching("kf_p8i_delegates", () -> MethodMatcher.create()
                    .declaredClass(p8i.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().declaredClass(p8a.getName()).returnType("boolean").paramCount(0)))) {
                out.putIfAbsent(m, true);
            }
            List<Method> mars = targets.inClassUsing("kf_call_p8i_mars", p8i, "boolean", 0, "mars");
            if (!mars.isEmpty()) {
                String desc = new DexMethod(mars.get(0)).serialize();
                for (Method m : targets.matching("kf_p8i_u", () -> MethodMatcher.create()
                        .declaredClass(p8i.getName()).returnType("boolean").paramCount(0)
                        .addInvoke(MethodMatcher.create().descriptor(desc)))) {
                    out.putIfAbsent(m, true);
                }
            }
        }
        // q8.v: b0/c0/e0/f0/g0 invoke p8.a boolean() methods
        Class<?> q8v = resolveClass("#q8_v", cache, targets, loader);
        if (q8v != null && p8a != null) {
            for (Method m : targets.matching("kf_q8v_delegates", () -> MethodMatcher.create()
                    .declaredClass(q8v.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().declaredClass(p8a.getName()).returnType("boolean").paramCount(0)))) {
                out.putIfAbsent(m, true);
            }
        }
    }

    private static void resolveVideoStructural(Map<Method, Object> out, Map<String, Class<?>> cache,
                                               DexTargets targets, ClassLoader loader) throws Throwable {
        // lb.v (VideoBoxUtils): f invokes e; g invokes MiSoundEffectUtils; i invokes remove_screen_off_hold_on
        Class<?> lbv = resolveClass("#lb_v", cache, targets, loader);
        if (lbv != null) {
            List<Method> eMethods = targets.inClassUsing("kf_vid_lbv_box", lbv, "boolean", 0, "is_support_video_tool_box");
            if (!eMethods.isEmpty()) {
                String eDesc = new DexMethod(eMethods.get(0)).serialize();
                for (Method m : targets.matching("kf_lbv_f", () -> MethodMatcher.create()
                        .declaredClass(lbv.getName()).returnType("boolean").paramCount(0)
                        .addInvoke(MethodMatcher.create().descriptor(eDesc)))) {
                    out.putIfAbsent(m, true);
                }
            }
            for (Method m : targets.matching("kf_lbv_g", () -> MethodMatcher.create()
                    .declaredClass(lbv.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().declaredClass("com.miui.gamebooster.videobox.utils.MiSoundEffectUtils")))) {
                out.putIfAbsent(m, true);
            }
            for (Method m : targets.matching("kf_lbv_i", () -> MethodMatcher.create()
                    .declaredClass(lbv.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().usingStrings(List.of("remove_screen_off_hold_on"))))) {
                out.putIfAbsent(m, true);
            }
        }

        // lb.x (VideoEffectUtils): invoke chain from C/H/K/m/y + TheatreModeUtils.c
        Class<?> lbx = resolveClass("#lb_x", cache, targets, loader);
        if (lbx != null) {
            List<Method> cList = targets.inClassUsing("kf_vid_lbx_frc", lbx, "boolean", 0, "ro.vendor.media.video.frc.support");
            List<Method> hList = targets.inClassUsing("kf_vid_lbx_ais", lbx, "boolean", 0, "debug.config.media.video.ais.support");
            List<Method> kList = targets.inClassUsing("kf_vid_lbx_vpp", lbx, "boolean", 0, "ro.vendor.media.video.vpp.support");
            List<Method> mList = targets.inClassUsing("kf_vid_lbx_dv_app", lbx, "boolean", 1, "isAppSupportDolbyVision: pkgName = ");
            List<Method> yList = targets.inClassUsing("kf_vid_lbx_conv_ais", lbx, "boolean", 1, "isSupportConversationAIS return false cause of pkgName is null");

            List<Method> aList = findCallersInClass(targets, "kf_lbx_a", lbx, cList, 0);
            List<Method> iList = findCallersInClass(targets, "kf_lbx_i", lbx, kList, 0);
            List<Method> zList = findCallersInClass(targets, "kf_lbx_z", lbx, aList, 1);
            List<Method> xList = findCallersInClass(targets, "kf_lbx_x", lbx, hList, 1);
            List<Method> wList = findCallersInClass(targets, "kf_lbx_w", lbx, iList, 1);
            List<Method> eList = findCallersInClass(targets, "kf_lbx_e", lbx, mList, 1);
            List<Method> gList = findCallersInClass(targets, "kf_lbx_g", lbx, yList, 2);

            for (List<Method> group : List.of(aList, iList, zList, xList, wList, eList, gList)) {
                for (Method m : group) out.putIfAbsent(m, true);
            }
            // l, n, o, p are 1-arg (String) boolean helpers in lbx invoked by w, x, z
            for (Method caller : concat(wList, xList, zList)) {
                for (Method called : targets.invokedBy(invokedByCacheKey("kf_lbx_sub", caller), caller)) {
                    if (called.getDeclaringClass() == lbx && called.getReturnType() == boolean.class
                            && called.getParameterCount() == 1 && called.getParameterTypes()[0] == String.class) {
                        out.putIfAbsent(called, true);
                    }
                }
            }
            // E(String) is invoked by TheatreModeUtils.c ("isSupportCinemaVisionWith3d: ")
            Class<?> lbq = resolveClass("#lb_q", cache, targets, loader);
            if (lbq != null) {
                for (Method c : targets.inClassUsing("kf_vid_lbq_3d", lbq, "boolean", 1, "isSupportCinemaVisionWith3d: ")) {
                    for (Method called : targets.invokedBy(invokedByCacheKey("kf_lbq_c_inv", c), c)) {
                        if (called.getDeclaringClass() == lbx && called.getReturnType() == boolean.class
                                && called.getParameterCount() == 1 && called.getParameterTypes()[0] == String.class) {
                            out.putIfAbsent(called, true);
                        }
                    }
                }
            }
        }
    }

    private static void resolveGameStructural(Map<Method, Object> out, Map<String, Class<?>> cache,
                                              DexTargets targets, ClassLoader loader,
                                              boolean hasTelephony, boolean hasVibrator, boolean hasWireless,
                                              boolean allowSuperRes) throws Throwable {
        // GameBoxVisionEnhanceUtils, UPQModeUtils and GpuUPQModeUtils are strictly gated on GT_SUPER_RES + GPP hardware.
        if (isStructuralAllowed("kf_ve", hasTelephony, hasVibrator, hasWireless, allowSuperRes)) {
            // GameBoxVisionEnhanceUtils: W/X invoke m(int[], int); S/T/c0/f0 invoke W/X; Q invoked by T
            try {
                Class<?> ve = Class.forName("com.miui.gamebooster.utils.GameBoxVisionEnhanceUtils", false, loader);
                Method helperM = null;
                for (Method m : ve.getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (m.getReturnType() == boolean.class && p.length == 2 && p[0] == int[].class && p[1] == int.class) {
                        helperM = m;
                        break;
                    }
                }
                if (helperM != null) {
                    String mDesc = new DexMethod(helperM).serialize();
                    List<Method> wx = targets.matching("kf_ve_wx", () -> MethodMatcher.create()
                            .declaredClass(ve.getName()).returnType("boolean").paramCount(0)
                            .addInvoke(MethodMatcher.create().descriptor(mDesc)));
                    for (Method m : wx) out.putIfAbsent(m, true);
                    List<Method> callers = findCallersInClass(targets, "kf_ve_stcf", ve, wx, 0);
                    for (Method m : callers) {
                        out.putIfAbsent(m, true);
                        for (Method sub : targets.invokedBy(invokedByCacheKey("kf_ve_sub", m), m)) {
                            if (sub.getDeclaringClass() == ve && sub.getReturnType() == boolean.class
                                    && sub.getParameterCount() == 0 && Modifier.isStatic(sub.getModifiers())) {
                                out.putIfAbsent(sub, true);
                            }
                        }
                    }
                }
                // O(): static boolean() referencing miui.os.Build.IS_INTERNATIONAL_BUILD
                for (Method m : targets.matching("kf_ve_o", () -> MethodMatcher.create()
                        .declaredClass(ve.getName()).returnType("boolean").paramCount(0)
                        .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                                .declaredClass("miui.os.Build").name("IS_INTERNATIONAL_BUILD")))) {
                    if (Modifier.isStatic(m.getModifiers())) out.putIfAbsent(m, true);
                }
                // h0(): private static boolean() reading volatile boolean field (enableSuperResolutionWithFrameInsert)
                for (Method m : targets.matching("kf_ve_h0", () -> MethodMatcher.create()
                        .declaredClass(ve.getName()).returnType("boolean").paramCount(0)
                        .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                                .declaredClass(ve.getName()).type("boolean").modifiers(Modifier.VOLATILE)))) {
                    if (Modifier.isStatic(m.getModifiers())) out.putIfAbsent(m, true);
                }
                // V() (isGameSupportVisionEnhance) & g0() (isSupportSuperResolutionWithFrameInsert):
                // t.c() invokes Y() (static boolean) and V() (volatile instance boolean).
                List<Method> tInvokedVe = new ArrayList<>();
                Class<?> gbt = resolveClass("#gb_t", cache, targets, loader);
                if (gbt != null) {
                    for (Method tc : targets.inClassUsing("kf_gm_t_hdr", gbt, "boolean", 0, "support_displayfeature_gamemode_HDR")) {
                        for (Method called : targets.invokedBy(invokedByCacheKey("kf_gbt_inv", tc), tc)) {
                            if (called.getDeclaringClass() == ve && called.getReturnType() == boolean.class && called.getParameterCount() == 0) {
                                tInvokedVe.add(called);
                            }
                        }
                    }
                }
                for (Method m : targets.matching("kf_ve_v", () -> MethodMatcher.create()
                        .declaredClass(ve.getName()).returnType("boolean").paramCount(0)
                        .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                                .declaredClass(ve.getName()).type("boolean").modifiers(Modifier.VOLATILE)))) {
                    if (!Modifier.isStatic(m.getModifiers()) && tInvokedVe.contains(m)) {
                        out.putIfAbsent(m, true);
                    }
                }
                // g0(): public instance boolean() reading a static boolean field directly, with 0 invokes, excluding Y() (invoked by t.c)
                for (Method m : targets.matching("kf_ve_g0", () -> MethodMatcher.create()
                        .declaredClass(ve.getName()).returnType("boolean").paramCount(0)
                        .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                                .declaredClass(ve.getName()).type("boolean").modifiers(Modifier.STATIC)))) {
                    if (!Modifier.isStatic(m.getModifiers()) && Modifier.isPublic(m.getModifiers())
                            && !tInvokedVe.contains(m)
                            && targets.invokedBy(invokedByCacheKey("kf_ve_g0_inv", m), m).isEmpty()) {
                        out.putIfAbsent(m, true);
                    }
                }
            } catch (Throwable ignored) { }

            // UPQModeUtils: f(String) invokes g() ("persist.sys.smartop.support_ysre"); j(String) invokes TextUtils.equals
            try {
                Class<?> upq = Class.forName("com.miui.gamebooster.utils.UPQModeUtils", false, loader);
                List<Method> gList = targets.inClassUsing("kf_gm_upq_prop", upq, "boolean", 0, "persist.sys.smartop.support_ysre");
                for (Method m : findCallersInClass(targets, "kf_upq_f", upq, gList, 1)) out.putIfAbsent(m, true);
                for (Method m : targets.matching("kf_upq_j", () -> MethodMatcher.create()
                        .declaredClass(upq.getName()).returnType("boolean").paramTypes("java.lang.String")
                        .addInvoke(MethodMatcher.create().declaredClass("android.text.TextUtils").name("equals")))) {
                    out.putIfAbsent(m, true);
                }
            } catch (Throwable ignored) { }

            // GpuUPQModeUtils: narrow 1-arg boolean(String) lookup to the static method that both
            // validates "pkgName" and invokes the 0-arg persist.sys.smartop.support_ysre checker.
            try {
                Class<?> gpuUpq = Class.forName("com.miui.gamebooster.utils.gpu.GpuUPQModeUtils", false, loader);
                List<Method> propChecks = targets.inClassUsing("kf_gm_gpu_upq_0", gpuUpq, "boolean", 0, "persist.sys.smartop.support_ysre");
                for (int i = 0; i < propChecks.size(); i++) {
                    String propDesc = new DexMethod(propChecks.get(i)).serialize();
                    for (Method m : targets.matching("kf_gpu_upq_1_v2_" + i, () -> MethodMatcher.create()
                            .declaredClass(gpuUpq.getName())
                            .returnType("boolean")
                            .paramTypes("java.lang.String")
                            .usingStrings(List.of("pkgName"))
                            .addInvoke(MethodMatcher.create().descriptor(propDesc)))) {
                        if (Modifier.isStatic(m.getModifiers())) {
                            out.putIfAbsent(m, true);
                        }
                    }
                }
            } catch (Throwable ignored) { }
        }

        // o0 (GameBoosterFeatureUtils): c0 (90321), e0 (invokes C), w (invokes K), u0 (SubscriptionManager), D(boolean), x/z (>= 12)
        Class<?> o0 = resolveClass("#gb_o0", cache, targets, loader);
        if (o0 != null) {
            for (Method m : targets.matching("kf_o0_c0", () -> MethodMatcher.create()
                    .declaredClass(o0.getName()).returnType("boolean").paramCount(0).usingNumbers(90321))) {
                out.putIfAbsent(m, true);
            }
            List<Method> voice = targets.inClassUsing("kf_gm_o0_voice", o0, "boolean", 0, "ro.vendor.audio.voice.change.support");
            for (Method m : findCallersInClass(targets, "kf_o0_e0", o0, voice, 0)) out.putIfAbsent(m, true);
            List<Method> disp = targets.inClassUsing("kf_gm_o0_disp", o0, "boolean", 0, "support_displayfeature_gamemode");
            for (Method m : findCallersInClass(targets, "kf_o0_w", o0, disp, 0)) out.putIfAbsent(m, true);
            if (isStructuralAllowed("kf_o0_u0", hasTelephony, hasVibrator, hasWireless)) {
                for (Method m : targets.matching("kf_o0_u0", () -> MethodMatcher.create()
                        .declaredClass(o0.getName()).returnType("boolean").paramCount(0)
                        .addInvoke(MethodMatcher.create().declaredClass("miui.telephony.SubscriptionManager").name("getDefault")))) {
                    out.putIfAbsent(m, true);
                }
            }
            for (Method m : targets.matching("kf_o0_d_bool", () -> MethodMatcher.create()
                    .declaredClass(o0.getName()).returnType("boolean").paramTypes("boolean")
                    .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                            .declaredClass("miui.os.Build").name("IS_INTERNATIONAL_BUILD")))) {
                out.putIfAbsent(m, true);
            }
        }

        // gb_b (AdvanceSettingsUtil): y() invokes Set.size(), plus b$a (SMotion ModeValues)
        Class<?> gbb = resolveClass("#gb_b", cache, targets, loader);
        if (gbb != null) {
            for (Method m : targets.matching("kf_gbb_y", () -> MethodMatcher.create()
                    .declaredClass(gbb.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().declaredClass("java.util.Set").name("size")))) {
                if (!Modifier.isStatic(m.getModifiers())) out.putIfAbsent(m, true);
            }
            // Collect inner-class methods invoked by AdvanceSettingsUtil first so unrelated inner
            // listeners/helpers are not touched on newer builds.
            List<Method> gbbInvokedInner = new ArrayList<>();
            for (Method gm : gbb.getDeclaredMethods()) {
                for (Method called : targets.invokedBy(invokedByCacheKey("kf_gbb_inv", gm), gm)) {
                    Class<?> decl = called.getDeclaringClass();
                    if (decl.getEnclosingClass() == gbb && called.getReturnType() == boolean.class
                            && called.getParameterCount() == 0
                            && !Modifier.isStatic(called.getModifiers())
                            && !Modifier.isAbstract(called.getModifiers())) {
                        gbbInvokedInner.add(called);
                    }
                }
            }
            if (!gbbInvokedInner.isEmpty()) {
                for (Method m : gbbInvokedInner) out.putIfAbsent(m, true);
            } else {
                for (Class<?> inner : gbb.getDeclaredClasses()) {
                    if (inner.isInterface() || inner.isEnum() || inner.isAnonymousClass()
                            || inner.getInterfaces().length > 0 || inner.getSuperclass() != Object.class) continue;
                    for (Method m : inner.getDeclaredMethods()) {
                        if (m.getReturnType() == boolean.class && m.getParameterCount() == 0
                                && !Modifier.isStatic(m.getModifiers()) && !Modifier.isAbstract(m.getModifiers())
                                && !Modifier.isPrivate(m.getModifiers()) && !m.isSynthetic() && !m.isBridge()) {
                            out.putIfAbsent(m, true);
                        }
                    }
                }
            }
        }

        // q9.a (GBToolsFunctionManager): (Context, String) -> boolean = false, resolved via getLocalFunctionData / getSupportFunctions call graph.
        Class<?> q9a = resolveClass("#q9_a", cache, targets, loader);
        if (q9a != null) {
            List<Method> q9aMatched = new ArrayList<>();
            for (Method localData : targets.matching("kf_q9a_local_v2", () -> MethodMatcher.create()
                    .declaredClass(q9a.getName()).returnType("java.util.List")
                    .usingStrings(List.of("getLocalFunctionData: ")))) {
                for (Method called : targets.invokedBy(invokedByCacheKey("kf_q9a_local_inv", localData), localData)) {
                    Class<?>[] p = called.getParameterTypes();
                    if (called.getDeclaringClass() == q9a && called.getReturnType() == boolean.class
                            && p.length == 2 && p[0] == Context.class && p[1] == String.class
                            && !q9aMatched.contains(called)) {
                        q9aMatched.add(called);
                    }
                }
            }
            if (q9aMatched.isEmpty()) {
                for (Method gs : targets.matching("kf_q9a_gs", () -> MethodMatcher.create()
                        .declaredClass(q9a.getName()).usingStrings(List.of("getSupportFunctions: error")))) {
                    for (Method called : targets.invokedBy(invokedByCacheKey("kf_q9a_inv", gs), gs)) {
                        Class<?>[] p = called.getParameterTypes();
                        if (called.getDeclaringClass() == q9a && called.getReturnType() == boolean.class
                                && p.length == 2 && p[0] == Context.class && p[1] == String.class
                                && !q9aMatched.contains(called)) {
                            q9aMatched.add(called);
                        }
                    }
                }
            }
            if (q9aMatched.isEmpty()) {
                List<Method> allTwoArg = new ArrayList<>();
                for (Method m : q9a.getDeclaredMethods()) {
                    Class<?>[] p = m.getParameterTypes();
                    if (m.getReturnType() == boolean.class && p.length == 2
                            && p[0] == Context.class && p[1] == String.class
                            && !m.isSynthetic() && !m.isBridge()) {
                        allTwoArg.add(m);
                    }
                }
                if (allTwoArg.size() == 1) {
                    q9aMatched.add(allTwoArg.get(0));
                }
            }
            for (Method m : q9aMatched) out.putIfAbsent(m, false);
        }

        // v1: g(String)=true (gunsight whitelist), m(String)=false (macro blacklist).
        // Deliberately skip overriding GameInfoUtils.p / v1.k so automatic migratePerformanceLevel FRC migration never triggers.
        Class<?> v1 = resolveClass("#gb_v1", cache, targets, loader);
        if (v1 != null) {
            List<Method> gunList = targets.inClassUsing("kf_v1_gunlist", v1, "java.util.ArrayList", 0, "gb_game_gunsight");
            for (Method m : findCallersInClass(targets, "kf_v1_g", v1, gunList, 1)) {
                if (m.getParameterTypes()[0] == String.class) out.putIfAbsent(m, true);
            }
            List<Method> macroBlk = targets.inClassUsing("kf_v1_macroblk", v1, "java.util.ArrayList", 0, "pref_gb_unsupport_macro_apps");
            for (Method m : findCallersInClass(targets, "kf_v1_m", v1, macroBlk, 1)) {
                if (m.getParameterTypes()[0] == String.class) out.putIfAbsent(m, false);
            }
        }
    }

    private static void resolvePowerStructural(Map<Method, Object> out, Map<String, Class<?>> cache,
                                               DexTargets targets, ClassLoader loader) throws Throwable {
        // #cp_e (ChargeProtectionUtils): Bit 2 (80% protect) only; excludes Bit 16 (e.l()).
        Class<?> cpe = resolveClass("#cp_e", cache, targets, loader);
        if (cpe != null) {
            for (Method m : targets.matching("kf_pwr_cp_e_smart_bit2", () -> MethodMatcher.create()
                    .declaredClass(cpe.getName()).returnType("boolean").paramCount(0)
                    .usingStrings(List.of("persist.vendor.smartchg")).usingNumbers(2))) {
                if (Modifier.isStatic(m.getModifiers())) out.putIfAbsent(m, true);
            }
        }
        // nh.g.N(): static boolean() referencing miui.os.Build.IS_INTERNATIONAL_BUILD (skip A() which invokes external user/e checks)
        Class<?> nhg = resolveClass("#nh_g", cache, targets, loader);
        if (nhg != null) {
            for (Method m : targets.matching("kf_nhg_n", () -> MethodMatcher.create()
                    .declaredClass(nhg.getName()).returnType("boolean").paramCount(0)
                    .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                            .declaredClass("miui.os.Build").name("IS_INTERNATIONAL_BUILD")))) {
                if (!Modifier.isStatic(m.getModifiers())) continue;
                boolean onlyLocal = true;
                for (Method sub : targets.invokedBy(invokedByCacheKey("kf_nhg_inv", m), m)) {
                    if (sub.getDeclaringClass() != nhg) { onlyLocal = false; break; }
                }
                if (onlyLocal) out.putIfAbsent(m, true);
            }
        }
        // xh.k0.j(): static boolean() referencing miui.os.Build.IS_INTERNATIONAL_BUILD
        Class<?> xhk0 = resolveClass("#xh_k0", cache, targets, loader);
        if (xhk0 != null) {
            for (Method m : targets.matching("kf_xhk0_j", () -> MethodMatcher.create()
                    .declaredClass(xhk0.getName()).returnType("boolean").paramCount(0)
                    .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                            .declaredClass("miui.os.Build").name("IS_INTERNATIONAL_BUILD")))) {
                if (Modifier.isStatic(m.getModifiers())) out.putIfAbsent(m, true);
            }
        }
    }

    private static void resolveSystemStructural(Map<Method, Object> out, Map<String, Class<?>> cache,
                                                DexTargets targets, ClassLoader loader, Context ctx,
                                                boolean hasTelephony, boolean hasVibrator, boolean hasWireless) throws Throwable {
        // com.miui.electricrisk.m.o(): 0-arg boolean using number 10042 (OP_REAL_MIUI_END)
        if (isStructuralAllowed("kf_elm_o", hasTelephony, hasVibrator, hasWireless)) {
            Class<?> elm = resolveClass("#el_m", cache, targets, loader);
            if (elm != null) {
                for (Method m : targets.matching("kf_elm_o", () -> MethodMatcher.create()
                        .declaredClass(elm.getName()).returnType("boolean").paramCount(0).usingNumbers(10042))) {
                    out.putIfAbsent(m, true);
                }
            }
        }
        // r6.b.d(): 0-arg static boolean invoking List.contains — gated on CAR_SICKNESS + gyro/accelerometer hardware.
        if (Features.enabled(Features.CAR_SICKNESS) && (ctx == null || hasCarSicknessSensors(ctx))) {
            Class<?> r6b = resolveClass("#r6_b", cache, targets, loader);
            if (r6b != null) {
                Object answerVal = (ctx == null) ? SensorGate.CAR_SICKNESS : Boolean.TRUE;
                for (Method m : targets.matching("kf_r6b_d", () -> MethodMatcher.create()
                        .declaredClass(r6b.getName()).returnType("boolean").paramCount(0)
                        .addInvoke(MethodMatcher.create().declaredClass("java.util.List").name("contains")))) {
                    if (Modifier.isStatic(m.getModifiers())) out.putIfAbsent(m, answerVal);
                }
            }
        }
    }

    private static List<Method> findCallersInClass(DexTargets targets, String key, Class<?> owner,
                                                   List<Method> callees, int argc) throws Throwable {
        List<Method> out = new ArrayList<>();
        for (int i = 0; i < callees.size(); i++) {
            String desc = new DexMethod(callees.get(i)).serialize();
            List<Method> found = targets.matching(key + "_" + i, () -> {
                MethodMatcher mm = MethodMatcher.create().declaredClass(owner.getName())
                        .returnType("boolean").addInvoke(MethodMatcher.create().descriptor(desc));
                if (argc >= 0) mm.paramCount(argc);
                return mm;
            });
            for (Method m : found) if (!out.contains(m)) out.add(m);
        }
        return out;
    }

    @SafeVarargs
    private static List<Method> concat(List<Method>... lists) {
        List<Method> out = new ArrayList<>();
        for (List<Method> l : lists) if (l != null) out.addAll(l);
        return out;
    }

    private static String returnTypeName(String answer) {
        return switch (answer) {
            case "true", "false" -> "boolean";
            case "null" -> "android.content.Intent";
            default -> "int";
        };
    }

    /**
     * Guards ambiguous string anchors against matching inverted/blacklist helper methods.
     * In BatteryHealthUtils (xh.c), "obsidian"/"malachite" appears in both the public 4-level
     * helper y() (intended true) and the private V2-SOH blacklist C() (forcing true breaks native
     * battery health % on HyperOS 3/4 flagships).
     */
    static boolean acceptStringFlagMethod(String flagId, Method method) {
        if (method == null) return false;
        if ("pwr_xhc_obs".equals(flagId)) {
            return Modifier.isPublic(method.getModifiers());
        }
        return true;
    }

    /** Exposes string-flag anchor strings by flag id for unit tests. */
    static String[] stringFlagAnchors(String flagId) {
        if (flagId == null) return null;
        for (StrFlag f : STRING_FLAGS) {
            if (flagId.equals(f.id())) return f.strings().clone();
        }
        return null;
    }

    static boolean fits(Class<?> type, String value) {
        return switch (value) {
            case "true", "false" -> type == boolean.class;
            case "null" -> type == Intent.class;
            default -> type == int.class || type == long.class;
        };
    }

    static Object answer(Class<?> type, String value) {
        if ("true".equals(value)) return Boolean.TRUE;
        if ("false".equals(value)) return Boolean.FALSE;
        if ("null".equals(value)) return null;
        if (type == long.class) return Long.valueOf(Long.parseLong(value));
        return Integer.valueOf(Integer.parseInt(value));
    }
}

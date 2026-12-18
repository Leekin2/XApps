package io.github.leekin2.xsecurity;

import android.content.Context;
import android.os.SystemClock;
import android.view.View;
import android.view.ViewTreeObserver;
import java.lang.ref.WeakReference;
import java.lang.reflect.Method;
import java.lang.reflect.Modifier;
import java.util.ArrayList;
import java.util.List;
import java.util.WeakHashMap;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Charging unlocks, Game Turbo and network hooks in the Security app. Charging and Game Turbo ones
 * follow HyperCeiler's Security rules; the network ones were found in the Security app's own code
 * (13.5.8 and 13.6.5), where the network assistant turns mobile data or the hotspot off by itself.
 */
final class SecurityExtraHooks {
    private static final long SCRAMBLE_DEBOUNCE_MS = 250L;
    private static final ExecutorService EB_EXECUTOR = Executors.newSingleThreadExecutor();

    private static final class PadScrambleState {
        boolean listenerAttached;
        boolean initialPosted;
        boolean hadFocus;
        long lastShuffleMs;
        ViewTreeObserver.OnWindowFocusChangeListener focusListener;
        WeakReference<ViewTreeObserver> attachedVtoRef = new WeakReference<>(null);
    }

    private final Hooks hooks;
    private final ClassLoader loader;
    private final WeakHashMap<View, PadScrambleState> padStates = new WeakHashMap<>();

    SecurityExtraHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    // --- Charging unlocks ---------------------------------------------------------------------

    /**
     * Smart charging (80% charge protection Bit 2 & PowerUtils Bit 8) on phones whose kernel flag
     * says no. Narrowed strictly to those two 0-arg checks so 1-arg bitmask helpers, Bit 16,
     * Bit 32 (setWlsTxSpeed), and HyperOS 4.1 Bit 11 (SmartThermalCharge) are never hooked.
     */
    void smartCharge(DexTargets targets) throws Throwable {
        int hooked = 0;
        Class<?> cpE = targets.outerClassUsing("smart_chg_cp_e_cls", "ChargeProtectionUtils", "closeCommonProtect: ");
        if (cpE != null) {
            for (Method method : targets.matching("smart_chg_cp_e_bit2", () -> MethodMatcher.create()
                    .declaredClass(cpE.getName()).returnType("boolean").paramCount(0)
                    .usingStrings(List.of("persist.vendor.smartchg")).usingNumbers(2))) {
                if (Modifier.isStatic(method.getModifiers())) {
                    hooks.constant(method, true);
                    hooked++;
                }
            }
        }
        Class<?> powerUtils = targets.outerClassUsing("smart_chg_power_utils_cls", "PowerUtils", "POWER_SUPERSAVE_MODE_OPEN");
        if (powerUtils != null) {
            for (Method method : targets.matching("smart_chg_power_utils_bit8", () -> MethodMatcher.create()
                    .declaredClass(powerUtils.getName()).returnType("boolean").paramCount(0)
                    .usingStrings(List.of("persist.vendor.smartchg")).usingNumbers(8))) {
                if (Modifier.isStatic(method.getModifiers())) {
                    hooks.constant(method, true);
                    hooked++;
                }
            }
        }
        if (hooked == 0) throw new NoSuchMethodException("Smart charge checks not found");
    }

    /** Super wireless (reverse) charging speed option and its "connected" tip. */
    void superWireless(DexTargets targets) throws Throwable {
        if (!Features.allowWirelessCharging()) return;
        List<Method> support = targets.usingStrings("super_wls", "boolean", "persist.vendor.tx.speed.control");
        if (support.isEmpty()) throw new NoSuchMethodException("Super wireless charge check not found");
        for (Method method : support) hooks.constant(method, true);
        for (Method tip : targets.matching("super_wls_tip", () -> MethodMatcher.create().usingStrings(List.of("key_is_connected_super_wls_tx")))) {
            if (tip.getReturnType() == boolean.class) {
                hooks.constant(tip, true);
            } else if (tip.getReturnType() == void.class && tip.getParameterCount() == 1 && tip.getParameterTypes()[0] == boolean.class) {
                hooks.install(tip, chain -> chain.proceed(new Object[]{true}));
            }
        }
    }

    // --- Game Turbo ---------------------------------------------------------------------------

    /** Wild Boost on devices whose "support_wild_boost" answer is no. */
    void wildBoost(DexTargets targets) throws Throwable {
        List<Method> methods = targets.usingStrings("wild_boost", "boolean", "support_wild_boost");
        if (methods.isEmpty()) throw new NoSuchMethodException("Wild Boost check not found");
        for (Method method : methods) hooks.constant(method, true);
    }

    /** No Wild mode / game toasts over the game. */
    void gameToasts(DexTargets targets) throws Throwable {
        int count = 0;
        for (String text : new String[]{"showWildModeToastView: ", "cancel game toast , isCanceled : "}) {
            for (Method method : targets.matching("game_toast_" + text.length(), () -> MethodMatcher.create().usingStrings(List.of(text)))) {
                if (method.getReturnType() != void.class) continue;
                hooks.constant(method, null);
                count++;
            }
        }
        if (count == 0) throw new NoSuchMethodException("Game toasts not found");
    }

    /** Macros (Game Turbo's recorded taps) for every game, also those on Xiaomi's block list. */
    void macroAllGames(DexTargets targets) throws Throwable {
        List<Method> lists = new ArrayList<>();
        for (Method method : targets.matching("macro_list", () -> MethodMatcher.create().usingStrings(List.of("pref_gb_unsupport_macro_apps")))) {
            if (method.getParameterCount() == 0 && java.util.List.class.isAssignableFrom(method.getReturnType())) lists.add(method);
        }
        if (lists.isEmpty()) throw new NoSuchMethodException("Macro block list not found");
        for (Method method : lists) hooks.install(method, chain -> new ArrayList<String>());
        // The "is this game blocked" check that reads the list.
        for (int i = 0; i < lists.size(); i++) {
            String descriptor = new org.luckypray.dexkit.wrap.DexMethod(lists.get(i)).serialize();
            for (Method check : targets.matching("macro_check_" + i, () -> MethodMatcher.create().returnType("boolean")
                    .addInvoke(MethodMatcher.create().descriptor(descriptor)))) {
                hooks.constant(check, false);
            }
        }
        // The macro status provider's "may this game use macros" answers.
        // Exclude private helpers and API 37's inverted-polarity hasNoUsingMacroInSettings
        // (uses "macro_game_using_status") as well as wrapper checks that call another 3-arg gate.
        for (Class<?> status : targets.classesUsing("macro_status", "content://com.xiaomi.macro.MacroStatusProvider/game_macro_change")) {
            List<Method> invertedChecks = targets.inClassUsing(
                    "macro_nousing_v1", status, "boolean", 2, "macro_game_using_status");
            List<Method> threeArgPublic = new ArrayList<>();
            for (Method m : status.getDeclaredMethods()) {
                if (Modifier.isPublic(m.getModifiers()) && !Modifier.isAbstract(m.getModifiers())
                        && m.getReturnType() == boolean.class && m.getParameterCount() == 3) {
                    threeArgPublic.add(m);
                }
            }
            for (Method method : status.getDeclaredMethods()) {
                if (!Modifier.isPublic(method.getModifiers()) || Modifier.isAbstract(method.getModifiers())
                        || method.getReturnType() != boolean.class) continue;
                int pc = method.getParameterCount();
                if (pc == 2) {
                    if (invertedChecks.contains(method)) continue;
                    hooks.constant(method, true);
                } else if (pc == 3) {
                    boolean delegatesToSibling = false;
                    try {
                        for (Method invoked : targets.invokedBy("macro_3arg_inv_" + method.getName(), method)) {
                            if (threeArgPublic.contains(invoked) && !invoked.equals(method)) {
                                delegatesToSibling = true;
                                break;
                            }
                        }
                    } catch (Throwable ignored) { }
                    if (!delegatesToSibling) {
                        hooks.constant(method, true);
                    }
                }
            }
        }
    }

    /** The crosshair (gunsight) service for every game. */
    void crosshairService(DexTargets targets) throws Throwable {
        int count = 0;
        for (Class<?> owner : targets.classesUsing("gunsight", "gb_game_collimator_status")) {
            for (Method method : owner.getDeclaredMethods()) {
                if (method.getReturnType() == boolean.class && method.getParameterCount() == 1
                        && method.getParameterTypes()[0] == String.class && !Modifier.isAbstract(method.getModifiers())) {
                    hooks.constant(method, true);
                    count++;
                }
            }
        }
        if (count == 0) throw new NoSuchMethodException("Crosshair support check not found");
    }

    /** Video toolbox effects stay on when the phone warms up (its board temperature reads 0). */
    void videoTemperature(DexTargets targets) throws Throwable {
        List<Method> methods = targets.usingStrings("video_temp", "float", "read board temp fail, node=");
        if (methods.isEmpty()) throw new NoSuchMethodException("Video toolbox temperature not found");
        for (Method method : methods) hooks.constant(method, 0.0f);
    }

    /**
     * "Play video sound with screen off" in the video toolbox. The Security app hides it on Global
     * ROMs and where the device flag remove_screen_off_hold_on is set, although the shortcut only
     * asks the framework to keep the video app running. Shown only when that framework call exists,
     * so the button is never added where it would do nothing.
     */
    void screenOffSound(DexTargets targets) throws Throwable {
        Class<?> transactions = Class.forName("android.os.MiuiBinderTransaction$IActivityManager", false, null);
        transactions.getDeclaredField("TRANSACT_ID_SET_PACKAGE_HOLD_ON");
        int count = 0;
        List<Method> found = new ArrayList<>();
        for (Class<?> owner : targets.classesUsing("vb_utils", "resetVideoBoxMode")) {
            for (Method method : targets.matching("vb_hold_on_" + owner.getName(), () -> MethodMatcher.create()
                    .declaredClass(owner.getName()).returnType("boolean").paramCount(0)
                    .addInvoke(MethodMatcher.create().usingStrings(List.of("remove_screen_off_hold_on"))))) {
                if (!java.lang.reflect.Modifier.isStatic(method.getModifiers())) continue;
                found.add(method);
            }
        }
        // Exactly one check is expected; anything else is a different app version, left alone.
        if (found.size() != 1) throw new NoSuchMethodException("Screen-off sound check not unique: " + found.size());
        for (Method method : found) {
            hooks.constant(method, true);
            count++;
        }
        hooks.info("video toolbox: screen-off sound checks=" + count);
    }

    /** Global and China Security 13.8.1 use the same Mi Music radar intent. */
    void videoMusicRadar(DexTargets targets) throws Throwable {
        List<Method> checks = new ArrayList<>();
        for (Class<?> owner : targets.classesUsing("video_music_radar_owner", "miui-music://radar?miref=VideoToolBox")) {
            for (Method method : targets.matching("video_music_radar_region_" + owner.getName(),
                    () -> MethodMatcher.create().declaredClass(owner.getName())
                            .returnType("boolean").paramTypes("android.content.Context")
                            .usingStrings(List.of("com.miui.player")).usingNumbers(List.of(11110)))) {
                if (Modifier.isStatic(method.getModifiers())) checks.add(method);
            }
        }
        if (checks.size() != 1) throw new NoSuchMethodException("Music radar region check not unique: " + checks.size());
        hooks.install(checks.get(0), chain -> {
            if (Boolean.TRUE.equals(chain.proceed())) return true;
            if (!Features.enabled(Features.VIDEO_MUSIC_RADAR) || !(chain.getArg(0) instanceof Context context)) return false;
            var pm = context.getPackageManager();
            var intent = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("miui-music://radar?miref=VideoToolBox")).setPackage("com.miui.player");
            try {
                return pm.getPackageInfo("com.miui.player", 0).getLongVersionCode() >= 11110
                        && intent.resolveActivity(pm) != null;
            } catch (android.content.pm.PackageManager.NameNotFoundException missing) {
                return false;
            }
        });
    }

    /** Dolby in the video toolbox without the game permission check. */
    void videoDolby(DexTargets targets) throws Throwable {
        int count = 0;
        for (Class<?> owner : targets.classesUsing("dolby_owner", "checkMiGamePermission error")) {
            for (Method method : targets.matching("dolby_" + owner.getName(), () -> MethodMatcher.create()
                    .declaredClass(owner.getName()).usingStrings(List.of("dolby")))) {
                if (method.getReturnType() != void.class) continue;
                hooks.constant(method, null);
                count++;
            }
        }
        if (count == 0) throw new NoSuchMethodException("Dolby check not found");
    }

    // --- Network ------------------------------------------------------------------------------

    /**
     * When the monthly data plan runs out, the network assistant turns mobile data off and sets its
     * policy to "off". Both are skipped; the over-limit notification still comes.
     */
    void keepMobileData() throws Throwable {
        Class<?> telephony = Class.forName("com.miui.networkassistant.utils.TelephonyUtil", false, loader);
        Method set = telephony.getDeclaredMethod("setMobileDataState", android.content.Context.class, boolean.class);
        hooks.install(set, chain -> {
            if (Boolean.FALSE.equals(chain.getArg(1)) && isCalledFromTrafficSimManager()) return null;
            return chain.proceed();
        });
        Method putInt = android.provider.Settings.Secure.class.getMethod("putInt", android.content.ContentResolver.class, String.class, int.class);
        hooks.install(putInt, chain -> {
            if ("mobile_policy".equals(chain.getArg(1)) && Integer.valueOf(0).equals(chain.getArg(2))
                    && isCalledFromTrafficSimManager()) {
                return true;
            }
            return chain.proceed();
        });
    }

    private static boolean isCalledFromTrafficSimManager() {
        for (StackTraceElement frame : new Throwable().getStackTrace()) {
            if (frame.getClassName().startsWith("com.miui.networkassistant.service.tm.TrafficSimManager")) {
                return true;
            }
        }
        return false;
    }

    /** The hotspot stays on past its daily limit; a warning notification is shown instead. */
    void keepHotspot() throws Throwable {
        Class<?> tether = Class.forName("com.miui.networkassistant.service.tm.TetherStatsManager", false, loader);
        Method over = tether.getDeclaredMethod("onTetherStatsOverLimit");
        java.lang.reflect.Field contextField = null;
        for (java.lang.reflect.Field field : tether.getDeclaredFields()) {
            if (field.getType() == android.content.Context.class) { field.setAccessible(true); contextField = field; }
        }
        final java.lang.reflect.Field context = contextField;
        Method warnMethod = null;
        try {
            Class<?> notify = Class.forName("com.miui.networkassistant.utils.NotificationUtil", false, loader);
            warnMethod = notify.getDeclaredMethod("sendTetherOverLimitWaringNotify", android.content.Context.class);
            warnMethod.setAccessible(true);
        } catch (Throwable unavailable) {
            hooks.error("hotspot warning method unavailable", unavailable);
        }
        final Method warn = warnMethod;
        hooks.install(over, chain -> {
            try {
                Object ctx = context == null ? null : context.get(chain.getThisObject());
                if (warn != null && ctx != null) warn.invoke(null, ctx);
            } catch (Throwable unavailable) {
                hooks.error("hotspot warning", unavailable);
            }
            return null;
        });
    }

    // --- More from HyperCeiler's Security rules ------------------------------------------------

    /** Low-temperature extreme endurance (battery lasts longer in the cold) on every device. */
    void lowTempEndurance(DexTargets targets) throws Throwable {
        List<Method> methods = targets.usingStrings("low_temp", "boolean", "low_temperature_extreme_endurance_support");
        if (methods.isEmpty()) throw new NoSuchMethodException("Low temperature endurance check not found");
        for (Method method : methods) hooks.constant(method, true);
    }

    /** Keep support discovery and sensor/state checks together. */
    void carSickness(DexTargets targets) throws Throwable {
        new CarSicknessHooks(hooks, loader).install(targets);
    }

    /**
     * Shows "Noise reduction" in the call toolbox. The Security app shows it only when the vendor
     * audio declares voice-print noise reduction (ro.vendor.audio.vpnr.scene). The button only sends
     * audio parameters, so on audio hardware without the algorithm it changes nothing.
     */
    void callNoiseReduction(DexTargets targets) throws Throwable {
        List<Method> found = new ArrayList<>();
        for (Method method : targets.usingStrings("call_vpnr", "boolean", "ro.vendor.audio.vpnr.scene")) {
            if (method.getParameterCount() == 0 && Modifier.isStatic(method.getModifiers())) found.add(method);
        }
        // Exactly one check is expected; anything else is a different app version, left alone.
        if (found.size() != 1) throw new NoSuchMethodException("Call noise reduction check not unique: " + found.size());
        hooks.constant(found.get(0), true);
    }

    /** Beauty in video calls: face tracking, privacy camera and auto light. */
    void callBeauty(DexTargets targets) throws Throwable {
        int count = 0;
        for (Method method : targets.usingStrings("beauty_pc", "boolean", "persist.vendor.camera.facetracker.support")) {
            hooks.constant(method, true);
            count++;
        }
        Class<?> beautyCls = targets.outerClassUsing("beauty_utils_cls", "BeautyUtils", "pref_support_front_light");
        if (beautyCls != null) {
            for (Method method : targets.inClassUsing("beauty_light_v2", beautyCls, "boolean", 0, "taoyao", "IN")) {
                hooks.constant(method, true);
                count++;
            }
        }
        for (Method privacy : targets.matching("beauty_privacy_v2", () -> MethodMatcher.create()
                .returnType("boolean").usingStrings(List.of("persist.sys.privacy_camera")))) {
            if (privacy.getReturnType() != boolean.class) continue;
            Class<?>[] types = privacy.getParameterTypes();
            if (types.length >= 1 && types[0] == boolean.class) {
                hooks.install(privacy, chain -> {
                    Object[] args = chain.getArgs().toArray();
                    args[0] = true;
                    return chain.proceed(args);
                });
                count++;
            } else if (types.length == 0) {
                hooks.constant(privacy, true);
                count++;
            }
            for (Method method : privacy.getDeclaringClass().getDeclaredMethods()) {
                if (method.getReturnType() == boolean.class && method.getParameterCount() == 0
                        && !Modifier.isAbstract(method.getModifiers()) && !method.equals(privacy)) {
                    String cacheKey = "beauty_privacy_" + privacy.getDeclaringClass().getName() + "_" + method.getName();
                    for (Method called : targets.invokedBy(cacheKey, method)) {
                        if (called.equals(privacy)) { hooks.constant(method, true); count++; break; }
                    }
                }
            }
        }
        if (count == 0) throw new NoSuchMethodException("Beauty checks not found");
    }

    /**
     * HyperOS 4.1 Sustained Frame Rate / Efficiency Boost: lifts the Global ROM region lock inside
     * GameBoxVisionEnhanceUtils while respecting Joyose's real isSupportEfficiencyBoost(pkg) result
     * (never forces the support getter to true blindly).
     */
    void efficiencyBoost(DexTargets targets) throws Throwable {
        if (!isInternationalBuild()) return;
        Class<?> utils;
        try {
            utils = Class.forName("com.miui.gamebooster.utils.GameBoxVisionEnhanceUtils", false, loader);
        } catch (ClassNotFoundException absent) {
            return;
        }
        String clsName = utils.getName();
        List<Method> initMethods = targets.matching("eb_init_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).returnType("void").paramCount(0)
                .usingStrings(List.of("isSupportEfficiencyBoost = ")));
        List<Method> bindMethods = targets.matching("eb_bind_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).returnType("void").paramTypes("java.lang.String")
                .usingStrings(List.of("bindEfficiencyBoostState: pkgName = ")));
        List<Method> syncMethods = targets.matching("eb_sync_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).returnType("void").paramCount(0)
                .usingStrings(List.of("gamebooster_efficiency_boost_cross_process")));
        List<Method> saveMemMethods = targets.matching("eb_save_mem_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).returnType("void").paramTypes("java.lang.String", "boolean")
                .usingStrings(List.of("setEfficiencyBoostMemory fail: ")));
        List<Method> applySvcMethods = targets.matching("eb_apply_svc_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).returnType("void").paramTypes("boolean")
                .usingStrings(List.of("setEfficiencyBoostEnable: curPkg = ")));
        List<Method> removeMethods = targets.matching("eb_remove_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).modifiers(Modifier.STATIC).returnType("void")
                .paramTypes("android.content.Context", "java.lang.String")
                .usingStrings(List.of("disableEfficiencyBoostForRemovedGame: ")));
        List<Method> bindDisableMethods = targets.matching("eb_bind_disable_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).modifiers(Modifier.STATIC).returnType("void")
                .paramTypes("android.content.Context", "java.lang.String")
                .usingStrings(List.of("disableEfficiencyBoost: bind fail")));
        if (initMethods.size() != 1 || bindMethods.size() != 1 || syncMethods.size() != 1
                || saveMemMethods.size() != 1 || applySvcMethods.size() != 1 || removeMethods.size() != 1) {
            return; // Older SecurityCenter build without HyperOS 4.1 Efficiency Boost.
        }
        Method initMethod = initMethods.get(0);
        Method bindStateMethod = bindMethods.get(0);
        Method syncSettingsMethod = syncMethods.get(0);
        Method saveMemMethod = saveMemMethods.get(0);
        Method applySvcMethod = applySvcMethods.get(0);
        Method removeMethod = removeMethods.get(0);
        Method bindDisableMethod = bindDisableMethods.size() == 1 ? bindDisableMethods.get(0) : null;
        bindStateMethod.setAccessible(true);
        syncSettingsMethod.setAccessible(true);
        saveMemMethod.setAccessible(true);
        applySvcMethod.setAccessible(true);
        if (bindDisableMethod != null) bindDisableMethod.setAccessible(true);

        String saveMemDesc = new org.luckypray.dexkit.wrap.DexMethod(saveMemMethod).serialize();
        List<Method> toggleMethods = targets.matching("eb_toggle_v1", () -> MethodMatcher.create()
                .declaredClass(clsName).returnType("void").paramTypes("boolean")
                .addInvoke(MethodMatcher.create().descriptor(saveMemDesc)));
        if (toggleMethods.size() != 1) return;
        Method toggleMethod = toggleMethods.get(0);

        // Resolve fields structurally (zero hardcoded R8 field names):
        // serviceField: IGPUTunerInterface; curPkgField: unique String instance field;
        // mState: boolean field used by toggleMethod (F0);
        // mSupport: boolean field used by both bindStateMethod (n) and syncSettingsMethod (O0), excluding mState;
        // mConfig: remaining boolean field used by bindStateMethod (n).
        java.lang.reflect.Field serviceField = null;
        List<java.lang.reflect.Field> boolFields = new ArrayList<>();
        for (java.lang.reflect.Field f : utils.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers())) continue;
            f.setAccessible(true);
            if ("com.xiaomi.joyose.securitycenter.IGPUTunerInterface".equals(f.getType().getName())) {
                serviceField = f;
            } else if (f.getType() == boolean.class) {
                boolFields.add(f);
            }
        }
        java.lang.reflect.Field curPkgField = findUniqueStringField(utils);
        if (serviceField == null || curPkgField == null) return;
        java.lang.reflect.Field mStateField = null;
        List<java.lang.reflect.Field> bindUsed = new ArrayList<>();
        List<java.lang.reflect.Field> syncUsed = new ArrayList<>();
        for (java.lang.reflect.Field f : boolFields) {
            final String fName = f.getName();
            if (methodUsesField(targets, "eb_f_tog_" + fName, toggleMethod, clsName, fName)) {
                mStateField = f;
            }
            if (methodUsesField(targets, "eb_f_bind_" + fName, bindStateMethod, clsName, fName)) {
                bindUsed.add(f);
            }
            if (methodUsesField(targets, "eb_f_sync_" + fName, syncSettingsMethod, clsName, fName)) {
                syncUsed.add(f);
            }
        }
        java.lang.reflect.Field mSupportField = null;
        java.lang.reflect.Field mConfigField = null;
        for (java.lang.reflect.Field f : bindUsed) {
            if (f == mStateField) continue;
            if (syncUsed.contains(f)) {
                mSupportField = f;
            } else {
                mConfigField = f;
            }
        }
        if (mStateField == null || mSupportField == null || mConfigField == null) return;

        final java.lang.reflect.Field fSvc = serviceField;
        final java.lang.reflect.Field fPkg = curPkgField;
        final java.lang.reflect.Field fSup = mSupportField;
        final java.lang.reflect.Field fCfg = mConfigField;
        final java.lang.reflect.Field fState = mStateField;
        final Method mIsSupportEb = serviceField.getType().getMethod("isSupportEfficiencyBoost", String.class);

        hooks.install(initMethod, chain -> {
            Object res = chain.proceed();
            Object self = chain.getThisObject();
            if (self == null || !isJoyoseEfficiencyBoostApiReady()) return res;
            try {
                Object svc = fSvc.get(self);
                String pkg = (String) fPkg.get(self);
                if (svc == null || pkg == null || pkg.isEmpty()) return res;
                boolean[] sup = (boolean[]) mIsSupportEb.invoke(svc, pkg);
                boolean supported = sup != null && sup.length > 0 && sup[0];
                boolean cfg = sup != null && sup.length > 1 && sup[1];
                fSup.setBoolean(self, supported);
                fCfg.setBoolean(self, cfg);
                if (supported) {
                    bindStateMethod.invoke(self, pkg);
                    syncSettingsMethod.invoke(self);
                } else {
                    // Clear stale state so an unsupported game never inherits the previous game's flag.
                    fState.setBoolean(self, false);
                    syncSettingsMethod.invoke(self);
                }
            } catch (Throwable ignored) { }
            return res;
        });

        hooks.install(toggleMethod, chain -> {
            Object self = chain.getThisObject();
            if (self == null || !(chain.getArg(0) instanceof Boolean enable)) return chain.proceed();
            try {
                String pkg = (String) fPkg.get(self);
                fState.setBoolean(self, enable);
                if (pkg != null && !pkg.isEmpty()) saveMemMethod.invoke(self, pkg, enable);
                syncSettingsMethod.invoke(self);
                EB_EXECUTOR.execute(() -> {
                    try { applySvcMethod.invoke(self, enable); } catch (Throwable ignored) { }
                });
                return null;
            } catch (Throwable ignored) {
                return chain.proceed();
            }
        });

        hooks.install(removeMethod, chain -> {
            if (!(chain.getArg(0) instanceof Context ctx) || !(chain.getArg(1) instanceof String pkg) || pkg.isEmpty()) {
                return chain.proceed();
            }
            try {
                android.provider.Settings.Global.putInt(ctx.getContentResolver(), "gamebooster_eb_switch_" + pkg, -1);
            } catch (Throwable ignored) { }
            if (bindDisableMethod != null && isJoyoseEfficiencyBoostApiReady()) {
                Context appCtx = ctx.getApplicationContext();
                EB_EXECUTOR.execute(() -> {
                    try { bindDisableMethod.invoke(null, appCtx != null ? appCtx : ctx, pkg); } catch (Throwable ignored) { }
                });
            }
            return null;
        });
        hooks.info("Game Turbo Efficiency Boost (Global) ready");
    }

    static java.lang.reflect.Field findUniqueStringField(Class<?> cls) {
        if (cls == null) return null;
        java.lang.reflect.Field found = null;
        int stringCount = 0;
        for (java.lang.reflect.Field f : cls.getDeclaredFields()) {
            if (Modifier.isStatic(f.getModifiers()) || f.getType() != String.class) continue;
            stringCount++;
            found = f;
        }
        if (stringCount != 1) return null;
        found.setAccessible(true);
        return found;
    }

    private static boolean methodUsesField(DexTargets targets, String key, Method target,
                                           String clsName, String fieldName) throws ReflectiveOperationException {
        List<Method> matched = targets.matching(key, () -> MethodMatcher.create()
                .declaredClass(clsName).name(target.getName()).paramCount(target.getParameterCount())
                .addUsingField(org.luckypray.dexkit.query.matchers.FieldMatcher.create()
                        .declaredClass(clsName).name(fieldName).type("boolean")));
        return matched.contains(target);
    }

    private static volatile int cachedJoyoseApiVer = Integer.MIN_VALUE;

    private static boolean isJoyoseEfficiencyBoostApiReady() {
        int v = cachedJoyoseApiVer;
        if (v == Integer.MIN_VALUE) {
            try {
                Context app = (Context) Class.forName("android.app.ActivityThread").getMethod("currentApplication").invoke(null);
                if (app == null) return false;
                var ai = app.getPackageManager().getApplicationInfo("com.xiaomi.joyose",
                        android.content.pm.PackageManager.GET_META_DATA);
                v = ai.metaData != null ? ai.metaData.getInt("joyose_game_turbo_api_version", -1) : -1;
                if (v > 0) {
                    cachedJoyoseApiVer = v;
                }
            } catch (Throwable ignored) {
                return false;
            }
        }
        return v > 3;
    }

    private static boolean isInternationalBuild() {
        try {
            return Class.forName("miui.os.Build").getField("IS_INTERNATIONAL_BUILD").getBoolean(null);
        } catch (Throwable ignored) {
            return false;
        }
    }

    /** The new video box (theatre mode page) on every device. */
    void newVideoBox(DexTargets targets) throws Throwable {
        List<Method> methods = targets.matching("vb_mode", () -> MethodMatcher.create()
                .usingStrings(List.of("TheatreModeUtils")).usingNumbers(List.of(32)));
        int count = 0;
        for (Method method : methods) {
            if (method.getReturnType() == boolean.class) { hooks.constant(method, true); count++; }
        }
        if (count == 0) throw new NoSuchMethodException("New video box check not found");
    }

    /** The app lock's number pad shows its digits in a new order every time. */
    void appLockScramble() throws Throwable {
        Class<?> pad = Class.forName("com.miui.applicationlock.widget.MiuiNumericInputView", false, loader);
        java.lang.reflect.Constructor<?>[] constructors = pad.getDeclaredConstructors();
        if (constructors.length == 0) throw new NoSuchMethodException("Numeric pad constructor");
        for (java.lang.reflect.Constructor<?> constructor : constructors) {
            hooks.install(constructor, chain -> {
                Object result = chain.proceed();
                Object self = chain.getThisObject();
                // The digit views are usually added after the constructor returns, so shuffling here
                // finds an empty pad. Defer to the next UI pass and track attach/focus lifecycles
                // because MiuiNumericInputView does not override onAttachedToWindow on HyperOS 4.x.
                if (self instanceof View view) {
                    attachScrambleLifecycle(view);
                    PadScrambleState st = stateFor(view);
                    if (!st.initialPosted) {
                        st.initialPosted = true;
                        view.post(() -> shuffleIfDue(view, true));
                    }
                }
                return result;
            });
        }
        // Optional direct hooks when a build overrides these callbacks on MiuiNumericInputView.
        try {
            Method onAttached = pad.getDeclaredMethod("onAttachedToWindow");
            hooks.install(onAttached, chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof View v) shuffleIfDue(v, false);
                else shuffleSafely(chain.getThisObject());
                return result;
            });
        } catch (NoSuchMethodException ignored) { }
        try {
            Method onVis = pad.getDeclaredMethod("onVisibilityChanged", View.class, int.class);
            hooks.install(onVis, chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof View v && chain.getArg(1) instanceof Integer vis) {
                    PadScrambleState st = stateFor(v);
                    if (shouldReshuffleOnVisibility(vis, st.lastShuffleMs, safeUptimeMs())) {
                        shuffleIfDue(v, false);
                    }
                }
                return result;
            });
        } catch (NoSuchMethodException ignored) { }
        try {
            Method onFocus = pad.getDeclaredMethod("onWindowFocusChanged", boolean.class);
            hooks.install(onFocus, chain -> {
                Object result = chain.proceed();
                if (chain.getThisObject() instanceof View v && chain.getArg(0) instanceof Boolean hasFocus) {
                    onPadFocusChanged(v, hasFocus);
                }
                return result;
            });
        } catch (NoSuchMethodException ignored) { }
    }

    private PadScrambleState stateFor(View view) {
        synchronized (padStates) {
            PadScrambleState state = padStates.get(view);
            if (state == null) {
                state = new PadScrambleState();
                padStates.put(view, state);
            }
            return state;
        }
    }

    private void attachScrambleLifecycle(View view) {
        PadScrambleState state = stateFor(view);
        if (state.listenerAttached) return;
        state.listenerAttached = true;
        view.addOnAttachStateChangeListener(new View.OnAttachStateChangeListener() {
            @Override
            public void onViewAttachedToWindow(View v) {
                v.post(() -> shuffleIfDue(v, false));
                detachFocusListener(v, state);
                try {
                    ViewTreeObserver vto = v.getViewTreeObserver();
                    if (vto != null && vto.isAlive()) {
                        // Hold a WeakReference to the View so PadScrambleState (value in padStates)
                        // never strongly retains its own WeakHashMap key or enclosing Activity.
                        WeakReference<View> viewRef = new WeakReference<>(v);
                        ViewTreeObserver.OnWindowFocusChangeListener listener = hasFocus -> {
                            View padView = viewRef.get();
                            if (padView != null) onPadFocusChanged(padView, hasFocus);
                        };
                        state.focusListener = listener;
                        state.attachedVtoRef = new WeakReference<>(vto);
                        vto.addOnWindowFocusChangeListener(listener);
                    }
                } catch (Throwable ignored) { }
            }

            @Override
            public void onViewDetachedFromWindow(View v) {
                detachFocusListener(v, state);
                state.hadFocus = false;
            }
        });
    }

    private static void detachFocusListener(View view, PadScrambleState state) {
        ViewTreeObserver.OnWindowFocusChangeListener listener = state.focusListener;
        ViewTreeObserver prevVto = state.attachedVtoRef.get();
        state.focusListener = null;
        state.attachedVtoRef = new WeakReference<>(null);
        if (listener == null) return;
        try {
            if (prevVto != null && prevVto.isAlive()) {
                prevVto.removeOnWindowFocusChangeListener(listener);
            }
            ViewTreeObserver curVto = view.getViewTreeObserver();
            if (curVto != null && curVto != prevVto && curVto.isAlive()) {
                curVto.removeOnWindowFocusChangeListener(listener);
            }
        } catch (Throwable ignored) { }
    }

    private void onPadFocusChanged(View view, boolean hasFocus) {
        PadScrambleState state = stateFor(view);
        boolean hadFocus = state.hadFocus;
        state.hadFocus = hasFocus;
        if (shouldReshuffleOnFocus(hadFocus, hasFocus, view.isShown(), state.lastShuffleMs, safeUptimeMs())) {
            shuffleIfDue(view, false);
        }
    }

    private void shuffleIfDue(View view, boolean force) {
        PadScrambleState state = stateFor(view);
        long now = safeUptimeMs();
        if (!force && state.lastShuffleMs != 0L && (now - state.lastShuffleMs) < SCRAMBLE_DEBOUNCE_MS) {
            return;
        }
        if (shuffleSafely(view)) {
            state.lastShuffleMs = now == 0L ? 1L : now;
        }
    }

    /** Pure focus-transition gate so cached pads reshuffle on every new unlock without double-shuffling. */
    static boolean shouldReshuffleOnFocus(
            boolean hadFocus,
            boolean hasFocus,
            boolean isShown,
            long lastShuffleMs,
            long nowMs
    ) {
        if (hadFocus || !hasFocus || !isShown) return false;
        return lastShuffleMs == 0L || (nowMs - lastShuffleMs) >= SCRAMBLE_DEBOUNCE_MS;
    }

    /** Pure visibility-transition gate for builds that toggle pad visibility instead of detaching. */
    static boolean shouldReshuffleOnVisibility(int visibility, long lastShuffleMs, long nowMs) {
        if (visibility != View.VISIBLE) return false;
        return lastShuffleMs == 0L || (nowMs - lastShuffleMs) >= SCRAMBLE_DEBOUNCE_MS;
    }

    private static long safeUptimeMs() {
        try {
            return SystemClock.uptimeMillis();
        } catch (Throwable ignored) {
            return System.currentTimeMillis();
        }
    }

    private boolean shuffleSafely(Object view) {
        try {
            if (view instanceof android.widget.LinearLayout) return shuffle((android.widget.LinearLayout) view);
            hooks.info("app lock pad: not a LinearLayout (" + (view == null ? "null" : view.getClass().getName()) + ")");
            return false;
        } catch (Throwable failure) {
            hooks.error("app lock pad", failure);
            return false;
        }
    }

    /** Digits 1-9 and 0 change places; the bottom-left and bottom-right keys stay. */
    private boolean shuffle(android.widget.LinearLayout keys) {
        int rows = keys.getChildCount();
        if (rows < 4) { hooks.info("app lock pad: rows=" + rows + " (expected >=4); layout differs on this build"); return false; }
        List<android.view.View> digits = new ArrayList<>();
        android.view.View bottomLeft = null;
        android.view.View bottomRight = null;
        for (int row = 0; row < 4; row++) {
            android.view.View child = keys.getChildAt(row);
            if (!(child instanceof android.view.ViewGroup) || ((android.view.ViewGroup) child).getChildCount() < 3) {
                hooks.info("app lock pad: row " + row + " is " + (child == null ? "null" : child.getClass().getSimpleName())
                        + "; layout differs on this build");
                return false;
            }
            android.view.ViewGroup cols = (android.view.ViewGroup) child;
            for (int col = 0; col < 3; col++) {
                android.view.View key = cols.getChildAt(col);
                if (row == 3 && col == 0) bottomLeft = key;
                else if (row == 3 && col == 2) bottomRight = key;
                else digits.add(key);
            }
        }
        for (int row = 0; row < 4; row++) ((android.view.ViewGroup) keys.getChildAt(row)).removeAllViews();
        java.util.Collections.shuffle(digits);
        int next = 0;
        for (int row = 0; row < 4; row++) {
            android.view.ViewGroup cols = (android.view.ViewGroup) keys.getChildAt(row);
            for (int col = 0; col < 3; col++) {
                if (row == 3 && col == 0) cols.addView(bottomLeft);
                else if (row == 3 && col == 2) cols.addView(bottomRight);
                else cols.addView(digits.get(next++));
            }
        }
        hooks.info("app lock pad: shuffled");
        return true;
    }

    /** No low battery pop-up and sound from the Security app. */
    void quietLowBattery() throws Throwable {
        Class<?> system = android.provider.Settings.System.class;
        Method getInt = system.getMethod("getInt", android.content.ContentResolver.class, String.class, int.class);
        Method getIntPlain = system.getMethod("getInt", android.content.ContentResolver.class, String.class);
        Method getString = system.getMethod("getString", android.content.ContentResolver.class, String.class);
        hooks.install(getInt, chain -> "low_battery_dialog_disabled".equals(chain.getArg(1)) ? Integer.valueOf(1) : chain.proceed());
        hooks.install(getIntPlain, chain -> "low_battery_dialog_disabled".equals(chain.getArg(1)) ? Integer.valueOf(1) : chain.proceed());
        hooks.install(getString, chain -> "low_battery_sound".equals(chain.getArg(1)) ? null : chain.proceed());
    }

    /**
     * App info's "App info" page gets more rows, as in HyperCeiler: version code, UID, data folder,
     * APK file, minimum and target SDK, then Open in Play Store. Metadata rows copy their values.
     * Play Store placement follows HyperCeiler's securitycenter/app/AppDetails (AGPL-3.0;
     * Copyright 2023-2026 HyperCeiler Contributions); see NOTICE.
     */
    void moreAppDetails() throws Throwable {
        Class<?> fragment = Class.forName("com.miui.appmanager.fragment.AMAppInformationFragment", false, loader);
        Class<?> category = Class.forName("androidx.preference.PreferenceCategory", false, loader);
        Method addRow = null;
        java.lang.reflect.Field infoField = null;
        java.lang.reflect.Field categoryField = null;
        for (Method method : fragment.getDeclaredMethods()) {
            Class<?>[] t = method.getParameterTypes();
            if (method.getReturnType() == void.class && t.length == 3 && t[0] == String.class && t[1] == String.class && t[2] == String.class) addRow = method;
        }
        for (java.lang.reflect.Field field : fragment.getDeclaredFields()) {
            if (field.getType() == android.content.pm.PackageInfo.class) { field.setAccessible(true); infoField = field; }
            if (category.isAssignableFrom(field.getType())) { field.setAccessible(true); categoryField = field; }
        }
        if (addRow == null || infoField == null || categoryField == null) throw new NoSuchMethodException("App information rows");
        Class<?> text = Class.forName("miuix.preference.TextPreference", false, loader);
        Class<?> preference = Class.forName("androidx.preference.Preference", false, loader);
        Class<?> groupType = Class.forName("androidx.preference.PreferenceGroup", false, loader);
        // The click listener's interface is renamed in some builds: take it from the setter.
        Method setOnClickFound = null;
        for (Method method : preference.getMethods()) {
            if (method.getName().equals("setOnPreferenceClickListener") && method.getParameterCount() == 1) setOnClickFound = method;
        }
        final Method setOnClick = setOnClickFound;
        final Class<?> clickListener = setOnClick == null ? null : setOnClick.getParameterTypes()[0];
        java.lang.reflect.Constructor<?> newText = text.getConstructor(Context.class);
        Method setKey = preference.getMethod("setKey", String.class);
        Method setTitle = preference.getMethod("setTitle", CharSequence.class);
        Method setText = text.getMethod("setText", String.class);
        Method add = groupType.getMethod("addPreference", preference);
        Method find = groupType.getMethod("findPreference", CharSequence.class);
        Method context = fragment.getMethod("getContext");
        final java.lang.reflect.Field info = infoField;
        final java.lang.reflect.Field group = categoryField;
        final android.os.Handler mainHandler = new android.os.Handler(android.os.Looper.getMainLooper());
        hooks.install(addRow, chain -> {
            Object result = chain.proceed();
            java.lang.ref.WeakReference<Object> selfRef = new java.lang.ref.WeakReference<>(chain.getThisObject());
            // The stock rows come in one go; ours follow once they are all in.
            mainHandler.post(() -> {
                Object self = selfRef.get();
                if (self == null) return;
                try {
                    Object section = group.get(self);
                    android.content.pm.PackageInfo pkg = (android.content.pm.PackageInfo) info.get(self);
                    Context ctx = (Context) context.invoke(self);
                    if (section == null || pkg == null || pkg.applicationInfo == null || ctx == null
                            || (find.invoke(section, "xsecurity_uid") != null || find.invoke(section, "xsecurity_installed") != null)) return;
                    boolean tr = "tr".equals(java.util.Locale.getDefault().getLanguage());
                    android.content.pm.ApplicationInfo app = pkg.applicationInfo;
                    java.util.List<String[]> rows = new java.util.ArrayList<>();
                    if (Features.enabled(Features.APP_INFO)) {
                        rows.add(new String[] {"xsecurity_version_code", tr ? "Sürüm kodu" : "Version code", String.valueOf(pkg.getLongVersionCode())});
                        rows.add(new String[] {"xsecurity_uid", "UID", String.valueOf(app.uid)});
                        rows.add(new String[] {"xsecurity_data", tr ? "Veri klasörü" : "Data folder", app.dataDir != null ? app.dataDir : ""});
                        rows.add(new String[] {"xsecurity_apk", tr ? "APK dosyası" : "APK file", app.sourceDir != null ? app.sourceDir : ""});
                        rows.add(new String[] {"xsecurity_min_sdk", tr ? "En düşük SDK" : "Minimum SDK", String.valueOf(app.minSdkVersion)});
                        rows.add(new String[] {"xsecurity_target_sdk", tr ? "Hedef SDK" : "Target SDK", String.valueOf(app.targetSdkVersion)});
                        rows.add(new String[] {"xsecurity_play_store", tr ? "Play Store’da aç" : "Open in Play Store", ""});
                    }
                    if (Features.enabled(Features.APP_INFO_MORE)) {
                        rows.addAll(AppInfoMore.rows(ctx, pkg, tr));
                    } else if (Features.enabled(Features.DAILY_DATA_LIMIT)) {
                        rows.add(new String[] {"xsecurity_data_limit",
                                tr ? "Günlük mobil veri sınırı" : "Daily mobile data limit",
                                DailyDataLimit.summary(ctx, pkg.packageName, tr)});
                    }
                    for (String[] row : rows) {
                        Object item = newText.newInstance(ctx);
                        setKey.invoke(item, row[0]);
                        setTitle.invoke(item, row[1]);
                        setText.invoke(item, row[2]);
                        if (clickListener == null || !clickListener.isInterface()) { add.invoke(section, item); continue; }
                        final Object rowItem = item;
                        Runnable refreshDataLimit = "xsecurity_data_limit".equals(row[0])
                                ? () -> {
                                    try {
                                        setText.invoke(rowItem, DailyDataLimit.summary(ctx, pkg.packageName, tr));
                                    } catch (Throwable ignored) { }
                                }
                                : null;
                        Object listener = java.lang.reflect.Proxy.newProxyInstance(loader, new Class<?>[]{clickListener}, (proxy, method, args) -> {
                            switch (method.getName()) {
                                case "hashCode":
                                    return System.identityHashCode(proxy);
                                case "equals":
                                    return args != null && args.length == 1 && proxy == args[0];
                                case "toString":
                                    return "xsecurity_play_store".equals(row[0]) ? "xsecurity_play_store" : "xsecurity_copy";
                                default:
                                    if (AppInfoMore.click(ctx, pkg, row[0], tr, refreshDataLimit)) return true;
                                    if ("xsecurity_play_store".equals(row[0])) {
                                        openPlayStore(ctx, pkg.packageName, tr);
                                        return true;
                                    }
                                    android.content.ClipboardManager clip = (android.content.ClipboardManager) ctx.getSystemService(Context.CLIPBOARD_SERVICE);
                                    if (clip != null) {
                                        clip.setPrimaryClip(android.content.ClipData.newPlainText(row[1], row[2]));
                                        android.widget.Toast.makeText(ctx, tr ? "Kopyalandı" : "Copied", android.widget.Toast.LENGTH_SHORT).show();
                                    }
                                    return true;
                            }
                        });
                        setOnClick.invoke(item, listener);
                        add.invoke(section, item);
                    }
                } catch (Throwable failure) {
                    hooks.error("more app details", failure);
                }
            });
            return result;
        });
    }

    private void openPlayStore(Context context, String packageName, boolean tr) {
        try {
            android.content.Intent intent = new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("market://details?id=" + packageName))
                    .setPackage("com.android.vending")
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK);
            context.startActivity(intent);
            return;
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            // No usable Play Store app: open the same listing on the Play website.
        }
        try {
            context.startActivity(new android.content.Intent(android.content.Intent.ACTION_VIEW,
                    android.net.Uri.parse("https://play.google.com/store/apps/details?id=" + packageName))
                    .addFlags(android.content.Intent.FLAG_ACTIVITY_NEW_TASK));
        } catch (android.content.ActivityNotFoundException | SecurityException unavailable) {
            hooks.error("Play Store listing unavailable", unavailable);
            android.widget.Toast.makeText(context,
                    tr ? "Play Store veya bağlantıyı açabilecek bir uygulama bulunamadı" : "No app can open the Play Store listing",
                    android.widget.Toast.LENGTH_LONG).show();
        }
    }
}

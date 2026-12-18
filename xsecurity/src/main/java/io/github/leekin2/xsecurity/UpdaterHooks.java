package io.github.leekin2.xsecurity;

import java.lang.reflect.Method;
import java.util.List;
import org.luckypray.dexkit.query.matchers.MethodMatcher;

/**
 * Hooks in the system updater (com.android.updater), as HyperCeiler's "Updater" page does,
 * hardened for HyperOS 4 (deoptimization + getBoolean + obfuscated wrapper + ZIP preservation
 * on failed VAB installation).
 */
final class UpdaterHooks {
    private static final String FEATURE_OTA_VALIDATE = "support_ota_validate";
    private final Hooks hooks;
    private final ClassLoader loader;

    UpdaterHooks(Hooks hooks, ClassLoader loader) {
        this.hooks = hooks;
        this.loader = loader;
    }

    static boolean isOtaValidateFeature(Object arg) {
        return FEATURE_OTA_VALIDATE.equals(arg);
    }

    /** Preserves the downloaded/local OTA ZIP when VAB installation fails so the user need not re-download. */
    static boolean shouldPreserveZipOnDelete(Object reason) {
        return "onInstallFailed".equals(reason);
    }

    void install(String apkPath, String dataDir) {
        boolean ota = Features.enabled(Features.UPDATER_OTA_VALIDATE);
        boolean noAuto = Features.enabled(Features.UPDATER_NO_AUTO_DIALOG);
        if (!ota && !noAuto) return;
        if (ota) run("OTA validation off", this::otaValidation);
        try (DexTargets targets = new DexTargets(loader, apkPath, dataDir)) {
            if (ota) {
                run("OTA validate wrapper off", () -> otaValidateWrapper(targets));
                run("OTA keep ZIP on install failure", () -> preserveZipOnInstallFailed(targets));
            }
            if (noAuto) {
                run("auto update dialog off", () -> autoUpdateDialog(targets));
            }
        } catch (Throwable failure) {
            hooks.error("Updater scan unavailable", failure);
        }
    }

    private interface Step { void run() throws Throwable; }

    private void run(String name, Step step) {
        try {
            step.run();
            hooks.info(name + " ready");
        } catch (Throwable failure) {
            hooks.error(name + " unavailable; stock behaviour kept", failure);
        }
    }

    /**
     * A local ROM package is first sent to Xiaomi's server for approval when the device lists the
     * "support_ota_validate" feature; without it the updater installs a full package directly (the
     * package's own signature is still checked by the system). Only for VAB devices.
     */
    private void otaValidation() throws Throwable {
        Class<?> parser = Class.forName("miui.util.FeatureParser", false, loader);
        Method hasFeature = parser.getDeclaredMethod("hasFeature", String.class, int.class);
        hooks.install(hasFeature, chain -> {
            if (isOtaValidateFeature(chain.getArg(0))) return false;
            return chain.proceed();
        });
        hooks.deoptimizeReported(hasFeature);
        try {
            Method getBoolean = parser.getDeclaredMethod("getBoolean", String.class, boolean.class);
            hooks.install(getBoolean, chain -> {
                if (isOtaValidateFeature(chain.getArg(0))) return false;
                return chain.proceed();
            });
            hooks.deoptimizeReported(getBoolean);
        } catch (NoSuchMethodException ignored) { }
    }

    /** Hooks the obfuscated static wrapper (e.g. f0.l.o1()) directly in case ART inlines FeatureParser. */
    private void otaValidateWrapper(DexTargets targets) throws Throwable {
        List<Method> methods = targets.matching("updater_ota_validate_wrapper",
                () -> MethodMatcher.create()
                        .returnType("boolean")
                        .paramCount(0)
                        .usingStrings(List.of(FEATURE_OTA_VALIDATE)));
        if (methods.isEmpty()) throw new NoSuchMethodException("OTA validate wrapper not found");
        for (Method method : methods) {
            hooks.constant(method, false);
            hooks.deoptimizeReported(method);
        }
    }

    /**
     * On VAB install failure ("Couldn't update system / Download ROM and try updating again"),
     * Updater2#onInstallFailed calls its cleanup helper with "onInstallFailed", immediately
     * deleting the downloaded/picked multi-GB OTA ZIP. Skip that deletion while still allowing
     * post-success cleanup ("onInstallSuccess", "dealOTAUpdateComplete", "dealLocalUpdateComplete").
     */
    private void preserveZipOnInstallFailed(DexTargets targets) throws Throwable {
        List<Method> methods = targets.matching("updater_delete_files",
                () -> MethodMatcher.create()
                        .returnType("void")
                        .paramCount(1)
                        .paramTypes(List.of("java.lang.String"))
                        .usingStrings(List.of(" Remove file: ", "deleteUpdateFiles: ")));
        if (methods.isEmpty()) throw new NoSuchMethodException("Updater ZIP delete helper not found");
        for (Method method : methods) {
            hooks.install(method, chain -> {
                if (Features.enabled(Features.UPDATER_OTA_VALIDATE)
                        && shouldPreserveZipOnDelete(chain.getArg(0))) {
                    hooks.info("Updater: kept downloaded OTA ZIP after onInstallFailed");
                    return null;
                }
                return chain.proceed();
            });
            hooks.deoptimizeReported(method);
        }
    }

    /** "Turn on automatic updates?" asks again every three days; the check that shows it does nothing. */
    private void autoUpdateDialog(DexTargets targets) throws Throwable {
        List<Method> methods = targets.usingStrings("updater_auto_dialog", "void", "isShowAutoSetDialog: interval ");
        if (methods.isEmpty()) throw new NoSuchMethodException("Auto update dialog check not found");
        for (Method method : methods) hooks.constant(method, null);
    }
}

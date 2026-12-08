package io.github.leekin2.xgoogle.migration

import io.github.leekin2.xgoogle.FeatureConfig
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.SystemCompatibility
import io.github.leekin2.xgoogle.migration.compat.ModernHookRuntime
import io.github.libxposed.api.XposedModule
import java.util.concurrent.atomic.AtomicBoolean

/** Entry point for the Google-related features migrated from ONextBox. */
object MigrationEntry {
    private val wakeScheduled = AtomicBoolean()

    @JvmStatic fun attach(module: XposedModule) = ModernHookRuntime.attach(module)

    @JvmStatic fun hookPackage(packageName: String, loader: ClassLoader) {
        if (packageName == "com.android.systemui") {
            // Wallet hooks check the switch on every press, so turning it on needs no restart.
            runHook("WalletPowerHooks.hookSystemUi") { WalletPowerHooks.hookSystemUi(loader) }
            runHook("wakeModuleApp") { wakeModuleApp() }
            runHook("AssistantShortcutReceiver") { AssistantShortcutReceiver.install() }
            if (FeatureConfig.enabled(FeaturePolicy.GMS)) {
                runHook("QuickShareTileHooks.install") { QuickShareTileHooks.install(loader) }
            }
            if (FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES)) {
                runHook("NativeQuickEntryHooks") { NativeQuickEntryHooks.install(loader) }
                runHook("KeyguardShortcutHooks.installInSystemUi") { KeyguardShortcutHooks.installInSystemUi() }
                runHook("HomeControlsHooks.install") { HomeControlsHooks.install() }
            } else {
                runHook("HomeControlsHooks.restore") { HomeControlsHooks.restore() }
            }
            runHook("AssistantHooker:systemui") { AssistantHooker.hook(packageName, loader) }
            return
        }
        if (packageName == PowerKeyWalletOption.PACKAGE) {
            runHook("PowerKeyWalletOption") { PowerKeyWalletOption.install(loader) }
            return
        }
        if (packageName == KeyguardShortcutHooks.AOD_PACKAGE) {
            if (FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES)) {
                runHook("KeyguardShortcutHooks.install") { KeyguardShortcutHooks.install(loader) }
            }
            return
        }
        if (packageName == "com.android.settings") {
            if (SystemCompatibility.isHyperOs()) {
                runHook("GoogleSettingsEntryHooks") { GoogleSettingsEntryHooks.install(loader) }
            }
            runHook("AssistantHooker:settings") { AssistantHooker.hook(packageName, loader) }
            return
        }
        if (packageName == XiaoAiNavRedirectHooks.XIAOAI_PACKAGE) {
            if (FeatureConfig.enabled(FeaturePolicy.NAVIGATION)) {
                runHook("XiaoAiNavRedirectHooks.install") { XiaoAiNavRedirectHooks.install(loader) }
            }
            return
        }
        if (packageName == "com.google.android.apps.walletnfcrel") {
            if (FeatureConfig.enabled(FeaturePolicy.WALLET)) {
                runHook("WalletPowerHooks.hookPackage") { WalletPowerHooks.hookPackage(packageName, loader) }
            }
            return
        }
        if (packageName == "com.google.android.googlequicksearchbox") {
            runHook("OkGoogleHotwordCompatibilityHooker.hookGoogleApp") {
                OkGoogleHotwordCompatibilityHooker.hookGoogleApp(loader)
            }
        } else {
            runHook("AssistantHooker:$packageName") { AssistantHooker.hook(packageName, loader) }
        }
    }

    /**
     * Starts XGoogle's own process shortly after SystemUI so LSPosed can connect it and offer
     * scopes added in an update (it never adds them to existing installs by itself).
     */
    private fun wakeModuleApp() {
        if (!wakeScheduled.compareAndSet(false, true)) return
        android.os.Handler(android.os.Looper.getMainLooper()).postDelayed({
            // Run the cross-process provider call off SystemUI's main thread to avoid UI jank.
            Thread({
                runCatching {
                    val context = Class.forName("android.app.ActivityThread")
                        .getMethod("currentApplication").invoke(null) as? android.content.Context
                        ?: return@runCatching
                    context.contentResolver.call(
                        android.net.Uri.parse("content://io.github.leekin2.xapps.XposedService"),
                        "wake",
                        null,
                        null,
                    )
                }.onFailure { HookLog.w("MigrationEntry", "XApps app not reachable for the scope check", it) }
            }, "XGoogle-wake").apply { isDaemon = true }.start()
        }, 30_000)
    }

    @JvmStatic fun hookSystem(loader: ClassLoader) {
        runHook("AssistantKeepAliveHooks") { AssistantKeepAliveHooks.install(loader) }
        runHook("AutomotiveRoleHooks") { AutomotiveRoleHooks.install(loader) }
        runHook("WalletPowerHooks.hook") { WalletPowerHooks.hook(loader) }
        runHook("GmsRegionRestrictionHooker") { GmsRegionRestrictionHooker.hook(loader) }
        runHook("AssistantHooker:system") { AssistantHooker.hook("system", loader) }
        runHook("OkGoogleHotwordCompatibilityHooker.hookSystemServer") {
            OkGoogleHotwordCompatibilityHooker.hookSystemServer(loader)
        }
        runHook("HomeControlsHooks.hookSystem") { HomeControlsHooks.hookSystem(loader) }
        runHook("XiaoAiNavRedirectHooks.hookSystem") { XiaoAiNavRedirectHooks.hookSystem(loader) }
        runHook("PowerKeyAssistantHooks.hookSystem") { PowerKeyAssistantHooks.hookSystem(loader) }
        runHook("DocumentsUiStartHooks") { DocumentsUiStartHooks.install(loader) }
        // Quick Share works only with the GMS restriction removed; its downloads link is fixed with it.
        if (FeatureConfig.enabled(FeaturePolicy.GMS)) {
            runHook("QuickShareTileHooks.hookSystem") { QuickShareTileHooks.hookSystem(loader) }
        }
    }

    private inline fun runHook(name: String, block: () -> Unit) {
        runCatching(block).onFailure { HookLog.w("MigrationEntry", "$name failed", it) }
    }
}

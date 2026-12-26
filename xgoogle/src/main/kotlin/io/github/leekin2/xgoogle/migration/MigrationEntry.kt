package io.github.leekin2.xgoogle.migration

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import io.github.leekin2.xapps.common.DeviceCapabilities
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
            val app = AssistantRuntime.currentApplication()
            val pmReady = WalletPowerHooks.isPackageManagerReady(app)
            if (!pmReady || WalletPowerHooks.shouldInstall(app) || LspConfig.isEnabled(app, FeaturePolicy.QUICK_ENTRIES)) {
                runHook("WalletPowerHooks.hookSystemUi") { WalletPowerHooks.hookSystemUi(loader) }
            }
            runHook("wakeModuleApp") { wakeModuleApp() }
            runHook("AssistantShortcutReceiver") { AssistantShortcutReceiver.install() }
            if (LspConfig.isEnabled(FeaturePolicy.GMS)) {
                runHook("QuickShareTileHooks.install") { QuickShareTileHooks.install(loader) }
            }
            if (LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) {
                runHook("NativeQuickEntryHooks") { NativeQuickEntryHooks.install(loader) }
                runHook("KeyguardShortcutHooks.installInSystemUi") { KeyguardShortcutHooks.installInSystemUi(loader) }
                runHook("HomeControlsHooks.install") { HomeControlsHooks.install() }
            } else {
                runHook("HomeControlsHooks.restore") { HomeControlsHooks.restore() }
            }
            runHook("AssistantHooker:systemui") { AssistantHooker.hook(packageName, loader) }
            return
        }
        if (packageName == PowerKeyWalletOption.PACKAGE) {
            val app = AssistantRuntime.currentApplication()
            if (!WalletPowerHooks.isPackageManagerReady(app) || PowerKeyWalletOption.shouldInstall(app)) {
                runHook("PowerKeyWalletOption") { PowerKeyWalletOption.install(loader) }
            }
            return
        }
        if (packageName == KeyguardShortcutHooks.AOD_PACKAGE) {
            if (LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) {
                runHook("KeyguardShortcutHooks.install") { KeyguardShortcutHooks.install(loader) }
            }
            return
        }
        if (packageName == "com.android.settings") {
            if (runCatching { SystemCompatibility.isHyperOs() }.getOrDefault(false)) {
                runHook("GoogleSettingsEntryHooks") { GoogleSettingsEntryHooks.install(loader) }
            }
            runHook("AssistantHooker:settings") { AssistantHooker.hook(packageName, loader) }
            return
        }
        if (packageName == XiaoAiNavRedirectHooks.XIAOAI_PACKAGE) {
            if (LspConfig.isEnabled(FeaturePolicy.NAVIGATION)) {
                runHook("XiaoAiNavRedirectHooks.install") { XiaoAiNavRedirectHooks.install(loader) }
            }
            return
        }
        if (packageName in HomeDoubleTapHooks.PACKAGES) {
            if (LspConfig.isEnabled(FeaturePolicy.NAVIGATION)) {
                runHook("HomeDoubleTapHooks.install") { HomeDoubleTapHooks.install(loader) }
            }
            return
        }
        if (packageName == "com.google.android.apps.walletnfcrel") {
            val app = AssistantRuntime.currentApplication()
            if (!WalletPowerHooks.isPackageManagerReady(app) || LspConfig.isEnabled(app, FeaturePolicy.WALLET)) {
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

    internal fun canWakeModuleNow(context: Context?): Boolean =
        context != null && DeviceCapabilities.isUserUnlocked(context)

    /**
     * Starts XGoogle's own process shortly after SystemUI so LSPosed can connect it and offer
     * scopes added in an update (it never adds them to existing installs by itself).
     * Defers during Direct Boot (FBE locked) until ACTION_USER_UNLOCKED so the non-directBootAware
     * XposedService provider never logs an "Unknown authority" exception.
     */
    private fun wakeModuleApp() {
        val looper = android.os.Looper.getMainLooper() ?: return
        if (!wakeScheduled.compareAndSet(false, true)) return
        val handler = android.os.Handler(looper)
        val posted = runCatching {
            handler.postDelayed({
                val context = AssistantRuntime.currentApplication() ?: return@postDelayed
                if (canWakeModuleNow(context)) {
                    dispatchWakeThread(context)
                } else {
                    deferWakeUntilUnlocked(context, handler)
                }
            }, 30_000)
        }.getOrDefault(false)
        if (!posted) wakeScheduled.set(false)
    }

    private fun deferWakeUntilUnlocked(context: Context, handler: android.os.Handler) {
        val appContext = context.applicationContext ?: context
        val fired = AtomicBoolean(false)
        val receiver = object : BroadcastReceiver() {
            override fun onReceive(c: Context, intent: Intent) {
                if (intent.action != Intent.ACTION_USER_UNLOCKED) return
                if (!fired.compareAndSet(false, true)) return
                runCatching { appContext.unregisterReceiver(this) }
                handler.postDelayed({
                    if (canWakeModuleNow(appContext)) dispatchWakeThread(appContext)
                }, 3_000)
            }
        }
        val registered = runCatching {
            appContext.registerReceiver(
                receiver,
                IntentFilter(Intent.ACTION_USER_UNLOCKED),
                Context.RECEIVER_NOT_EXPORTED,
            )
        }.isSuccess
        if (registered && canWakeModuleNow(appContext) && fired.compareAndSet(false, true)) {
            runCatching { appContext.unregisterReceiver(receiver) }
            dispatchWakeThread(appContext)
        }
    }

    private fun dispatchWakeThread(context: Context) {
        // Run the cross-process provider call off SystemUI's main thread to avoid UI jank.
        runCatching {
            Thread({
                if (!canWakeModuleNow(context)) return@Thread
                runCatching {
                    context.contentResolver.call(
                        android.net.Uri.parse("content://io.github.leekin2.xapps.XposedService"),
                        "wake",
                        null,
                        null,
                    )
                }.onFailure { err ->
                    if (DeviceCapabilities.isUserUnlocked(context)) {
                        HookLog.w("MigrationEntry", "XApps app not reachable for the scope check", err)
                    }
                }
            }, "XGoogle-wake").apply { isDaemon = true }.start()
        }.onFailure { HookLog.w("MigrationEntry", "Failed to start XApps wake thread", it) }
    }

    @JvmStatic fun hookSystem(loader: ClassLoader) {
        val systemCtx = AssistantRuntime.findSystemContext()
        val pmReady = WalletPowerHooks.isPackageManagerReady(systemCtx)
        runHook("AssistantKeepAliveHooks") { AssistantKeepAliveHooks.install(loader) }
        if (!pmReady || AutomotiveRoleHooks.shouldInstall(systemCtx)) {
            runHook("AutomotiveRoleHooks") { AutomotiveRoleHooks.install(loader) }
        }
        if (!pmReady || WalletPowerHooks.shouldInstall(systemCtx)) {
            runHook("WalletPowerHooks.hook") { WalletPowerHooks.hook(loader) }
        } else if (LspConfig.isEnabled(systemCtx, FeaturePolicy.QUICK_ENTRIES)) {
            runHook("WalletPowerHooks.hookKeyguardBridge") { WalletPowerHooks.hookKeyguardBridge(loader) }
        }
        runHook("GmsRegionRestrictionHooker") { GmsRegionRestrictionHooker.hook(loader) }
        runHook("AssistantHooker:system") { AssistantHooker.hook("system", loader) }
        runHook("OkGoogleHotwordCompatibilityHooker.hookSystemServer") {
            OkGoogleHotwordCompatibilityHooker.hookSystemServer(loader)
        }
        runHook("SoundTriggerCallGuardHooks") {
            SoundTriggerCallGuardHooks.install(loader)
        }
        runHook("HomeControlsHooks.hookSystem") { HomeControlsHooks.hookSystem(loader) }
        runHook("XiaoAiNavRedirectHooks.hookSystem") { XiaoAiNavRedirectHooks.hookSystem(loader) }
        runHook("PowerKeyAssistantHooks.hookSystem") { PowerKeyAssistantHooks.hookSystem(loader) }
        runHook("DocumentsUiStartHooks") { DocumentsUiStartHooks.install(loader) }
        // Quick Share works only with the GMS restriction removed; its downloads link is fixed with it.
        if (LspConfig.isEnabled(FeaturePolicy.GMS)) {
            runHook("QuickShareTileHooks.hookSystem") { QuickShareTileHooks.hookSystem(loader) }
        }
        if (LspConfig.isEnabled(FeaturePolicy.LIVE_CAPTION)) {
            runHook("LiveCaptionHooks") { LiveCaptionHooks.install(loader) }
        }
    }

    private inline fun runHook(name: String, block: () -> Unit) {
        runCatching(block).onFailure { HookLog.w("MigrationEntry", "$name failed", it) }
    }
}

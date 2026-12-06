package io.github.leekin2.xgoogle.migration

import android.app.role.RoleManager
import android.content.Context
import android.content.pm.PackageManager
import io.github.leekin2.xgoogle.FeatureConfig
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect

/** Offer the native Wallet tile on CN ROMs; its action and setup requirements remain native. */
internal object NativeQuickEntryHooks {
    fun install(loader: ClassLoader) {
        val key = "quick-entry:wallet-tile"
        if (!installedHooks.add(key)) return
        runCatching { hookWalletTile(loader) }
            .onSuccess { HookLog.i("NativeQuickEntries", "Restored wallet tile") }
            .onFailure {
                installedHooks.remove(key)
                HookLog.w("NativeQuickEntries", "Could not restore wallet tile; original behavior retained", it)
            }
    }

    private fun hookWalletTile(loader: ClassLoader) {
        val cls = ModernReflect.findClass("com.android.systemui.qs.tiles.QuickAccessWalletTile", loader)
        val contextField = ModernReflect.findField(cls, "mContext")
        val hostField = ModernReflect.findField(cls, "mHost")
        val getUserId = ModernReflect.findMethodExact(hostField.type, "getUserId", emptyArray())
        ModernReflect.findAndHookMethod(cls, "isAvailable", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES)) return
                val tile = param.thisObject ?: return
                val context = contextField.get(tile) as? Context ?: return
                val host = hostField.get(tile) ?: return
                val pm = context.packageManager
                val walletRoleAvailable = getUserId.invoke(host) == 0 &&
                    context.getSystemService(RoleManager::class.java)?.isRoleAvailable("android.app.role.WALLET") == true
                // Same native conditions, excluding only the export-region test.
                param.result = (walletRoleAvailable || pm.hasSystemFeature(PackageManager.FEATURE_NFC_HOST_CARD_EMULATION)) &&
                    !pm.hasSystemFeature("org.chromium.arc")
            }
        })
    }

}

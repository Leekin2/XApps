package io.github.leekin2.xgoogle.migration

import android.app.role.RoleManager
import android.content.Context
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.WalletPowerPolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect
import java.lang.reflect.Method
import java.util.Optional

/** Offer the native Wallet tile on CN ROMs; its action and setup requirements remain native. */
internal object NativeQuickEntryHooks {
    // HyperOS 4+ stripped QSHost to a 0-method marker interface; getUserId() lives on the runtime
    // adapter (MiuiQSHostAdapter), so resolve and cache per runtime host class.
    private val hostGetUserIdCache = object : ClassValue<Optional<Method>>() {
        override fun computeValue(type: Class<*>): Optional<Method> = Optional.ofNullable(
            runCatching { ModernReflect.findMethodExact(type, "getUserId", emptyArray()) }.getOrNull(),
        )
    }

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

    /**
     * On tablets, avoids the non-NFC trap where android.app.role.WALLET reports available via
     * fallback_enabled=true even though the tablet has neither NFC HCE nor Google Wallet.
     * On phones (!isTablet), retains 100% original XApps behavior regardless of hardware flags.
     */
    internal fun isWalletTileSupported(
        isTablet: Boolean,
        hasNfcHce: Boolean,
        walletInstalled: Boolean,
        walletRoleAvailable: Boolean,
        isArc: Boolean,
    ): Boolean {
        if (isArc) return false
        if (!isTablet) return walletRoleAvailable || hasNfcHce
        if (hasNfcHce) return true
        return walletRoleAvailable && walletInstalled
    }

    internal fun isWalletTileSupported(context: Context, walletRoleAvailable: Boolean, isArc: Boolean): Boolean {
        val isTablet = DeviceCapabilities.isTablet()
        val hasNfcHce = DeviceCapabilities.hasNfcHce(context)
        val walletInstalled = !isTablet || hasNfcHce ||
            DeviceCapabilities.isPackageInstalled(context, WalletPowerPolicy.WALLET_PACKAGE)
        return isWalletTileSupported(isTablet, hasNfcHce, walletInstalled, walletRoleAvailable, isArc)
    }

    private fun hookWalletTile(loader: ClassLoader) {
        val cls = ModernReflect.findClass("com.android.systemui.qs.tiles.QuickAccessWalletTile", loader)
        val contextField = ModernReflect.findField(cls, "mContext")
        val hostField = runCatching { ModernReflect.findField(cls, "mHost") }.getOrNull()
        val getCurrentTileUser = runCatching {
            ModernReflect.findMethodExact(cls, "getCurrentTileUser", emptyArray())
        }.getOrNull()
        check(hostField != null || getCurrentTileUser != null) {
            "Neither mHost nor getCurrentTileUser found on ${cls.name}"
        }
        ModernReflect.findAndHookMethod(cls, "isAvailable", object : ModernMethodHook() {
            override fun beforeHookedMethod(param: MethodHookParam) {
                if (!LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) return
                val tile = param.thisObject ?: return
                val context = contextField.get(tile) as? Context ?: return
                val pm = context.packageManager ?: return
                val host = hostField?.let { runCatching { it.get(tile) }.getOrNull() }
                val userId = resolveTileUserId(tile, host, getCurrentTileUser) ?: return
                val walletRoleAvailable = userId == 0 && runCatching {
                    context.getSystemService(RoleManager::class.java)?.isRoleAvailable("android.app.role.WALLET") == true
                }.getOrDefault(false)
                val isArc = runCatching { pm.hasSystemFeature("org.chromium.arc") }.getOrDefault(false)
                param.result = isWalletTileSupported(context, walletRoleAvailable, isArc)
            }
        })
    }

    internal fun resolveTileUserId(tile: Any, host: Any?, fallbackGetCurrentTileUser: Method?): Int? {
        if (host != null) {
            val hostMethod = hostGetUserIdCache.get(host.javaClass).orElse(null)
            if (hostMethod != null) {
                val id = runCatching { hostMethod.invoke(host) as? Int }.getOrNull()
                if (id != null) return id
            }
        }
        val tileMethod = fallbackGetCurrentTileUser
            ?: runCatching { ModernReflect.findMethodExact(tile.javaClass, "getCurrentTileUser", emptyArray()) }.getOrNull()
            ?: return null
        return runCatching { tileMethod.invoke(tile) as? Int }.getOrNull()
    }
}

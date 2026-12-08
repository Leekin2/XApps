package io.github.leekin2.xgoogle.migration

import android.app.Activity
import android.app.KeyguardManager
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.net.Uri
import android.os.Handler
import android.os.Looper
import android.os.UserHandle
import io.github.leekin2.xgoogle.FeatureConfig
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.WalletPowerPolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect
import java.lang.reflect.Method

/** Native wallet route; member bindings are resolved once per process. */
internal object WalletPowerHooks {
    private const val XAPPS_PACKAGE = "io.github.leekin2.xapps"
    private const val KEYGUARD_BRIDGE = "io.github.leekin2.xgoogle.KeyguardLaunchActivity"
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val startActivityAsUserMethod: Method by lazy {
        Context::class.java.getMethod("startActivityAsUser", Intent::class.java, UserHandle::class.java)
    }
    private val currentApplicationMethod: Method by lazy {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication")
    }
    fun hookPackage(packageName: String, loader: ClassLoader) {
        // Do not force Google Wallet's preview screen over the lock screen:
        // locked devices must authenticate first via KeyguardLaunchActivity.
    }

    fun hook(loader: ClassLoader) {
        hookHyperOs(loader)
    }

    /**
     * Opens Google Wallet when unlocked; when the device is locked, launches XGoogle's transparent
     * keyguard bridge so HyperOS prompts for fingerprint/PIN first and only opens Wallet after unlock.
     */
    private fun openGoogleWallet(context: Context, user: Int, afterUnlock: Boolean = false): Boolean {
        runCatching { context.packageManager.getPackageInfo(WalletPowerPolicy.WALLET_PACKAGE, 0) }.getOrNull() ?: return false
        val keyguard = context.getSystemService(KeyguardManager::class.java)
        val locked = keyguard != null && if (afterUnlock) keyguard.isDeviceLocked else (keyguard.isKeyguardLocked || keyguard.isDeviceLocked)
        val intent = if (locked) {
            Intent(Intent.ACTION_VIEW, Uri.parse("xgoogle://keyguard/wallet"))
                .setClassName(XAPPS_PACKAGE, KEYGUARD_BRIDGE)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    or Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        } else {
            Intent(WalletPowerPolicy.QUICKDRAW_ACTION)
                .setClassName(WalletPowerPolicy.WALLET_PACKAGE, WalletPowerPolicy.QUICKDRAW_ACTIVITY)
                .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                    or Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
        }
        return try {
            startActivityAsUserMethod.invoke(context, intent, UserHandle.getUserHandleForUid(user * 100000))
            true
        } catch (t: Throwable) {
            HookLog.w("WalletPowerHooks", "Google Wallet not opened; HyperOS handles the power key", t)
            false
        }
    }

    private fun currentUser(): Int = AssistantRuntime.resolveCurrentUserId()

    /**
     * Allow XGoogle's transparent KeyguardLaunchActivity bridge (not Wallet itself) to wake and
     * request unlock over the HyperOS lock screen even if HyperOS's "Show on lock screen" op is off.
     */
    private fun allowKeyguardBridgeWhenLocked(loader: ClassLoader) {
        val key = "wallet:show-bridge-when-locked"
        if (!installedHooks.add(key)) return
        runCatching {
            val record = ModernReflect.findClass("com.android.server.wm.ActivityRecord", loader)
            val component = ModernReflect.findField(record, "mActivityComponent")
            ModernReflect.findAndHookMethod(record, "canShowWhenLocked", object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result == true) return
                    val recordObj = param.thisObject ?: return
                    val name = component.get(recordObj) as? android.content.ComponentName ?: return
                    if (name.packageName == XAPPS_PACKAGE && name.className == KEYGUARD_BRIDGE
                        && (FeatureConfig.enabled(FeaturePolicy.WALLET) || FeatureConfig.enabled(FeaturePolicy.QUICK_ENTRIES))) {
                        param.result = true
                    }
                }
            })
            HookLog.i("WalletPowerHooks", "Keyguard unlock bridge allowed over the HyperOS lock screen")
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w("WalletPowerHooks", "Keyguard unlock bridge left to HyperOS lock screen permission", it)
        }
    }

    private fun hookHyperOs(loader: ClassLoader) {
        allowKeyguardBridgeWhenLocked(loader)
        val key = "wallet:hyperos-default-wallet"
        if (installedHooks.add(key)) {
            runCatching {
                val target = ModernReflect.findClass("com.miui.server.input.util.ShortCutActionsUtils", loader)
                val contextField = ModernReflect.findField(target, "mContext")
                require(Context::class.java.isAssignableFrom(contextField.type))
                ModernReflect.findAndHookMethod(target, "launchDefaultWallet",
                    object : ModernMethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!FeatureConfig.enabled(FeaturePolicy.WALLET)) return
                            val context = contextField.get(param.thisObject ?: return) as? Context ?: return
                            if (openGoogleWallet(context, currentUser())) param.result = true
                        }
                    },
                )
                HookLog.i("WalletPowerHooks", "Installed HyperOS power key route to Google Wallet")
            }.onFailure {
                installedHooks.remove(key)
                HookLog.w("WalletPowerHooks", "HyperOS wallet binding unavailable; original behavior retained", it)
            }
        }
        hookMiPay(loader)
    }

    /**
     * HyperOS 3 (and a power key left on Xiaomi's Smart Cards) opens com.miui.tsmclient through
     * launchMiPay instead. While the Wallet switch is on, a double press opens Google Wallet there
     * too; other shortcuts that open Smart Cards are left alone.
     */
    private fun hookMiPay(loader: ClassLoader) {
        val key = "wallet:hyperos-mipay"
        if (!installedHooks.add(key)) return
        runCatching {
            val target = ModernReflect.findClass("com.miui.server.input.util.ShortCutActionsUtils", loader)
            val method = target.getDeclaredMethod("launchMiPay", String::class.java)
            require(method.returnType == Boolean::class.javaPrimitiveType)
            val contextField = ModernReflect.findField(target, "mContext")
            require(Context::class.java.isAssignableFrom(contextField.type))
            ModernReflect.findAndHookMethod(target, "launchMiPay", String::class.java,
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!FeatureConfig.enabled(FeaturePolicy.WALLET)) return
                        if (param.args.firstOrNull() != "double_click_power_key") return
                        val context = contextField.get(param.thisObject ?: return) as? Context ?: return
                        if (openGoogleWallet(context, currentUser())) param.result = true
                    }
                },
            )
            HookLog.i("WalletPowerHooks", "Smart Cards power key route goes to Google Wallet")
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w("WalletPowerHooks", "Smart Cards power key route unavailable; original behavior retained", it)
        }
    }

    /**
     * With the wallet picked for the power key, Android's own gesture service hands the double
     * press to SystemUI, which looks for the same missing quick access wallet. Open Google Wallet.
     */
    /** XGoogle's lock screen Wallet shortcut asks SystemUI to open Wallet. */
    const val SHOW_WALLET = "io.github.leekin2.xgoogle.SHOW_WALLET"

    /**
     * HyperOS asks before one app opens another ("chain start"), and over the lock screen that
     * question stays hidden, so the shortcut seemed to do nothing. SystemUI opens Wallet as for a
     * double press of the power key.
     */
    private fun listenForShortcut() {
        val key = "wallet:shortcut-receiver"
        if (!installedHooks.add(key)) return
        mainHandler.post {
            runCatching {
                val app = currentApplicationMethod.invoke(null) as Context
                app.registerReceiver(object : BroadcastReceiver() {
                    override fun onReceive(c: Context, intent: Intent) {
                        resultCode = if (FeatureConfig.enabled(FeaturePolicy.WALLET) && openGoogleWallet(c, currentUser(), afterUnlock = true)) 1 else 0
                    }
                }, IntentFilter(SHOW_WALLET), AssistantShortcutReceiver.PERMISSION, null, Context.RECEIVER_EXPORTED)
            }.onFailure {
                installedHooks.remove(key)
                HookLog.w("WalletPowerHooks", "Wallet shortcut receiver unavailable", it)
            }
        }
    }

    fun hookSystemUi(loader: ClassLoader) {
        listenForShortcut()
        val key = "wallet:systemui-gesture"
        if (!installedHooks.add(key)) return
        runCatching {
            val target = ModernReflect.findClass("com.android.systemui.statusbar.phone.CentralSurfacesCommandQueueCallbacks", loader)
            ModernReflect.findAndHookMethod(target, "onWalletLaunchGestureDetected",
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        if (!FeatureConfig.enabled(FeaturePolicy.WALLET)) return
                        val context = runCatching { currentApplicationMethod.invoke(null) as? Context }.getOrNull() ?: return
                        if (openGoogleWallet(context, currentUser())) param.result = null
                    }
                },
            )
            HookLog.i("WalletPowerHooks", "Installed SystemUI wallet gesture route to Google Wallet")
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w("WalletPowerHooks", "SystemUI wallet binding unavailable; original behavior retained", it)
        }
    }
}

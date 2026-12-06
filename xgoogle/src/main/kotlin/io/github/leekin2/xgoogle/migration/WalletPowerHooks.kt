package io.github.leekin2.xgoogle.migration

import android.app.Activity
import android.app.Application
import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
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
import java.util.concurrent.atomic.AtomicBoolean

/** Native wallet route; member bindings are resolved once per process. */
internal object WalletPowerHooks {
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val startActivityAsUserMethod: Method by lazy {
        Context::class.java.getMethod("startActivityAsUser", Intent::class.java, UserHandle::class.java)
    }
    private val currentApplicationMethod: Method by lazy {
        Class.forName("android.app.ActivityThread").getMethod("currentApplication")
    }
    fun hookPackage(packageName: String, loader: ClassLoader) {
        if (packageName != "com.google.android.apps.walletnfcrel") return
        showOverLockScreen()
    }

    /**
     * On HyperOS the tap-to-pay screen opened by the power key waits behind the lock screen until
     * it is unlocked. Show it over the lock screen like on Pixel; paying still needs Google's own
     * verification.
     */
    private fun showOverLockScreen() {
        val key = "wallet:show-over-lockscreen"
        if (!installedHooks.add(key)) return
        runCatching {
            ModernReflect.findAndHookMethod(android.app.Instrumentation::class.java, "callActivityOnCreate",
                Activity::class.java, android.os.Bundle::class.java,
                object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val activity = param.args.firstOrNull() as? Activity ?: return
                        if (!FeatureConfig.enabled(FeaturePolicy.WALLET)) return
                        val className = activity.componentName?.className ?: return
                        if (!WalletPowerPolicy.isQuickDrawPreview(className, activity.intent?.action)) return
                        activity.setShowWhenLocked(true)
                        activity.setTurnScreenOn(true)
                        // Not still over the lock screen the next time the phone wakes; always clean up on destroy.
                        val done = AtomicBoolean(false)
                        val offReceiver = object : android.content.BroadcastReceiver() {
                            override fun onReceive(context: android.content.Context, intent: android.content.Intent) {
                                if (done.compareAndSet(false, true)) {
                                    runCatching { activity.unregisterReceiver(this) }
                                }
                                activity.finish()
                            }
                        }
                        activity.registerReceiver(offReceiver,
                            android.content.IntentFilter(android.content.Intent.ACTION_SCREEN_OFF),
                            android.content.Context.RECEIVER_EXPORTED)
                        activity.registerActivityLifecycleCallbacks(object : Application.ActivityLifecycleCallbacks {
                            override fun onActivityCreated(a: Activity, s: Bundle?) = Unit
                            override fun onActivityStarted(a: Activity) = Unit
                            override fun onActivityResumed(a: Activity) = Unit
                            override fun onActivityPaused(a: Activity) = Unit
                            override fun onActivityStopped(a: Activity) = Unit
                            override fun onActivitySaveInstanceState(a: Activity, s: Bundle) = Unit
                            override fun onActivityDestroyed(a: Activity) {
                                if (a === activity) {
                                    if (done.compareAndSet(false, true)) {
                                        runCatching { activity.unregisterReceiver(offReceiver) }
                                    }
                                    runCatching { activity.unregisterActivityLifecycleCallbacks(this) }
                                }
                            }
                        })
                    }
                },
            )
            HookLog.i("WalletPowerHooks", "Tap-to-pay screen shows over the lock screen")
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w("WalletPowerHooks", "Tap-to-pay screen stays behind the lock screen", it)
        }
    }

    fun hook(loader: ClassLoader) {
        hookHyperOs(loader)
    }

    /** Google Wallet's tap-to-pay screen; it shows over the lock screen and asks for the lock itself. */
    private fun openGoogleWallet(context: Context, user: Int): Boolean {
        runCatching { context.packageManager.getPackageInfo(WalletPowerPolicy.WALLET_PACKAGE, 0) }.getOrNull() ?: return false
        val intent = Intent(WalletPowerPolicy.QUICKDRAW_ACTION)
            .setClassName(WalletPowerPolicy.WALLET_PACKAGE, WalletPowerPolicy.QUICKDRAW_ACTIVITY)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP
                // It shows over the lock screen: close it once it is left or the screen goes off.
                or Intent.FLAG_ACTIVITY_NO_HISTORY or Intent.FLAG_ACTIVITY_EXCLUDE_FROM_RECENTS)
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
     * HyperOS 4 opens the wallet role holder's quick access wallet on a double press of the power
     * key. Google's quick access wallet lives in Play services, not in Google Wallet, so HyperOS
     * finds no wallet and only shows "Can't open the default wallet". Open Google Wallet instead.
     */
    /**
     * HyperOS has its own "Show on lock screen" app permission, and a reinstalled Google Wallet
     * starts without it: the tap-to-pay screen then stays behind the lock screen. Let that one
     * screen show over the lock screen while the Wallet switch is on.
     */
    private fun showQuickDrawWhenLocked(loader: ClassLoader) {
        val key = "wallet:show-quickdraw-when-locked"
        if (!installedHooks.add(key)) return
        runCatching {
            val record = ModernReflect.findClass("com.android.server.wm.ActivityRecord", loader)
            val component = ModernReflect.findField(record, "mActivityComponent")
            val intentField = ModernReflect.findField(record, "intent")
            ModernReflect.findAndHookMethod(record, "canShowWhenLocked", object : ModernMethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.result == true) return
                    val recordObj = param.thisObject ?: return
                    val name = component.get(recordObj) as? android.content.ComponentName ?: return
                    if (name.packageName != WalletPowerPolicy.WALLET_PACKAGE) return
                    val action = (intentField.get(recordObj) as? Intent)?.action
                    if (!WalletPowerPolicy.isQuickDrawPreview(name.className, action)) return
                    // Only while the switch is on. Not gated on mShowWhenLocked: with the permission
                    // off HyperOS never records the screen's own request (XGoogle's Wallet hook makes it).
                    if (FeatureConfig.enabled(FeaturePolicy.WALLET)) param.result = true
                }
            })
            HookLog.i("WalletPowerHooks", "Tap-to-pay screen may show over the HyperOS lock screen")
        }.onFailure {
            installedHooks.remove(key)
            HookLog.w("WalletPowerHooks", "Tap-to-pay screen left to HyperOS's lock screen permission", it)
        }
    }

    private fun hookHyperOs(loader: ClassLoader) {
        showQuickDrawWhenLocked(loader)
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
                        resultCode = if (FeatureConfig.enabled(FeaturePolicy.WALLET) && openGoogleWallet(c, currentUser())) 1 else 0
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

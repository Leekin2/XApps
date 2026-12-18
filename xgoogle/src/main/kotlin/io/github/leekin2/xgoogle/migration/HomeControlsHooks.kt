package io.github.leekin2.xgoogle.migration

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Handler
import android.os.Looper
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log

/**
 * The lock screen Home shortcut opens Android's device controls over the lock screen, as on the
 * global ROM, where Google Home shows its own panel. SystemUI embeds that panel, but HyperOS
 * starts it as a task of its own, which may not show over the lock screen: the lock screen comes
 * back, SystemUI opens the panel again, and it loops. Let that panel show over the lock screen,
 * as the embedded one does.
 */
internal object HomeControlsHooks {
    const val ACTION = "io.github.leekin2.xgoogle.SHOW_HOME_CONTROLS"
    private const val CONTROLS_PAGE = "com.android.systemui.action.controls.page"
    private val HOME_PANEL = android.content.ComponentName("com.google.android.apps.chromecast.app",
        "com.google.android.apps.chromecast.app.systemcontrol.panel.GoogleHomePanelActivity")
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }

    /** system_server: the panel SystemUI opens may show over the lock screen. */
    fun hookSystem(loader: ClassLoader) {
        val key = "home-controls:show-when-locked"
        if (!installedHooks.add(key)) return
        runCatching {
            val record = XposedHelpers.findClass("com.android.server.wm.ActivityRecord", loader)
            val component = XposedHelpers.findField(record, "mActivityComponent")
            val from = XposedHelpers.findField(record, "launchedFromPackage")
            val method = XposedHelpers.findMethodExact(record, "canShowWhenLocked", emptyArray())
            XposedBridge.hookMethod(method, object : XC_MethodHook() {
                override fun afterHookedMethod(param: MethodHookParam) {
                    if (param.throwable != null || param.result == true) return
                    val recordObj = param.thisObject ?: return
                    if (component.get(recordObj) != HOME_PANEL) return
                    if (from.get(recordObj) != "com.android.systemui") return
                    if (LspConfig.isEnabled(FeaturePolicy.QUICK_ENTRIES)) param.result = true
                }
            })
            log("Google Home's device controls panel may show over the lock screen")
        }.onFailure { installedHooks.remove(key); log("Google Home panel left behind the lock screen", it) }
    }

    /** SystemUI, with the lock screen shortcuts off: give back the user's lock screen controls setting. */
    fun restore() {
        AssistantRuntime.runWithApplication(
            handler = mainHandler,
            action = { context ->
                val resolver = context.contentResolver
                val saved = android.provider.Settings.Secure.getString(resolver, SAVED) ?: return@runWithApplication
                if (android.provider.Settings.Secure.getInt(resolver, SHOW_CONTROLS, 0) == 1) {
                    android.provider.Settings.Secure.putInt(resolver, SHOW_CONTROLS, saved.toIntOrNull() ?: 0)
                }
                android.provider.Settings.Secure.putString(resolver, SAVED, null)
                log("Restored the lock screen device controls setting")
            },
            onFailure = { log("Lock screen device controls setting not restored", it) },
        )
    }

    /** SystemUI: XGoogle's lock screen shortcut asks for the device controls. */
    fun install() {
        val key = "home-controls:receiver"
        if (!installedHooks.add(key)) return
        AssistantRuntime.runWithApplication(
            handler = mainHandler,
            action = { context ->
                context.registerReceiver(
                    object : BroadcastReceiver() {
                        override fun onReceive(c: Context, intent: Intent) {
                            if (intent.action != ACTION) return
                            resultCode = runCatching { if (show(c)) 1 else 0 }
                                .onFailure { log("Home controls broadcast failed", it) }
                                .getOrDefault(0)
                        }
                    },
                    IntentFilter(ACTION),
                    AssistantShortcutReceiver.PERMISSION,
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            },
            onFailure = {
                installedHooks.remove(key)
                log("Home controls receiver unavailable", it)
            },
        )
    }

    private const val SHOW_CONTROLS = "lockscreen_show_controls"
    /** The user's own value, kept while XGoogle turns the switch on. */
    private const val SAVED = "xgoogle_saved_lockscreen_show_controls"

    private fun show(context: Context): Boolean = runCatching {
        // Android's own switch for "Show device controls" on the lock screen; remember the user's.
        val resolver = context.contentResolver
        val current = android.provider.Settings.Secure.getInt(resolver, SHOW_CONTROLS, 0)
        if (current != 1) {
            android.provider.Settings.Secure.putString(resolver, SAVED, current.toString())
            android.provider.Settings.Secure.putInt(resolver, SHOW_CONTROLS, 1)
        }
        context.startActivity(Intent(CONTROLS_PAGE).setPackage(context.packageName)
            .addFlags(Intent.FLAG_ACTIVITY_NEW_TASK or Intent.FLAG_ACTIVITY_CLEAR_TOP))
        true
    }.getOrElse { log("Home controls not shown", it); false }
}

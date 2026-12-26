// Derived from MiToverG422/ONextBox, commit 1ce6ad3559c9c6ba33f8d8179b1ede55198961e2. GPL-3.0. See LICENSE and NOTICE.txt.
package io.github.leekin2.xgoogle.migration

import android.content.ContentResolver
import android.content.Context
import android.provider.Settings
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantFeatureHooks.hookContextualSearchSystemFeature
import io.github.leekin2.xgoogle.migration.AssistantPowerHooks.isPowerAssistantEnabled
import io.github.leekin2.xgoogle.migration.AssistantRuntime.SETTINGS_PACKAGE
import io.github.leekin2.xgoogle.migration.AssistantRuntime.SECURE_DISABLE_GOOGLE_ASSIST_POWER_WAKEUP
import io.github.leekin2.xgoogle.migration.AssistantRuntime.SYSTEM_QUICK_TURN_ON_VOICE_ASSISTANT
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks

internal object AssistantSettingsHooks {
    /** Contextual-search settings visibility and the power-key assistant setting. */
    fun hookSettings(classLoader: ClassLoader) {
        if (LspConfig.isAssistantNativeCircleEnabledXposed()) {
            hookContextualSearchSystemFeature(SETTINGS_PACKAGE, classLoader)
        }
        hookSettingsPowerMenuDetails(classLoader)
    }
    private fun hookSettingsPowerMenuDetails(classLoader: ClassLoader) {
        val utilsClass = XposedHelpers.findClassIfExists(
            "com.android.settings.gestures.PowerMenuSettingsUtils",
            classLoader,
        ) ?: return
        var hookedCount = 0
        listOf(
            "isLongPressPowerSettingAvailable",
            "isLongPressPowerForAssistantEnabled",
            "setLongPressPowerForAssistant",
            "setLongPressPowerForPowerMenu",
        ).forEach { methodName ->
            val key = "settings:power-menu-utils:$methodName"
            if (!installedHooks.add(key)) return@forEach
            runCatching {
                val handles = XposedBridge.hookAllMethods(
                    utilsClass,
                    methodName,
                    object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            if (!LspConfig.isEnabled(FeaturePolicy.POWER_KEY)) return
                            val context = param.args.firstOrNull() as? Context ?: return
                            when (methodName) {
                                "isLongPressPowerSettingAvailable" -> param.result = true
                                "isLongPressPowerForAssistantEnabled" ->
                                    param.result = isPowerAssistantEnabled(context)

                                "setLongPressPowerForAssistant" -> {
                                    writeNativePowerChoice(context, assistant = true)
                                    param.result = true
                                }

                                "setLongPressPowerForPowerMenu" -> {
                                    writeNativePowerChoice(context, assistant = false)
                                    param.result = true
                                }
                            }
                        }
                    },
                )
                if (handles.isEmpty()) {
                    installedHooks.remove(key)
                } else {
                    hookedCount++
                }
            }.onFailure {
                installedHooks.remove(key)
                log("Failed to bridge $methodName to the power-key assistant setting", it)
            }
        }
        if (hookedCount > 0) {
            log("Connected the power-menu settings to the power-key assistant setting")
        }
    }
    private fun writeNativePowerChoice(context: Context, assistant: Boolean) {
        val resolver = context.contentResolver ?: return
        runCatching {
            Settings.System.putInt(
                resolver,
                SYSTEM_QUICK_TURN_ON_VOICE_ASSISTANT,
                if (assistant) 1 else 0,
            )
        }.onFailure { log("Failed to write $SYSTEM_QUICK_TURN_ON_VOICE_ASSISTANT", it) }
        runCatching {
            Settings.Secure.putInt(
                resolver,
                SECURE_DISABLE_GOOGLE_ASSIST_POWER_WAKEUP,
                if (assistant) 0 else 1,
            )
        }.onFailure { log("Failed to write $SECURE_DISABLE_GOOGLE_ASSIST_POWER_WAKEUP", it) }
        putGlobalKeepingOriginal(resolver, "power_button_long_press", if (assistant) 5 else 1, setOf("5", "1"))
        if (assistant) putGlobalKeepingOriginal(resolver, "key_chord_power_volume_up", 2, setOf("2"))
    }

    /** Remembers the phone's own value before the first change; module/uninstall.sh puts it back. */
    private fun putGlobalKeepingOriginal(resolver: ContentResolver, key: String, value: Int, ours: Set<String>) {
        runCatching {
            val savedKey = SAVED_GLOBAL_PREFIX + key
            if (Settings.Global.getString(resolver, savedKey) == null) {
                Settings.Global.putString(resolver, savedKey, originalToSave(Settings.Global.getString(resolver, key), ours))
            }
            Settings.Global.putInt(resolver, key, value)
        }.onFailure { log("Failed to write $key", it) }
    }

    /**
     * Up to build 152 [ours] were written without saving anything, so finding one of them unsaved says
     * nothing about the phone's own value; HyperOS ships these keys unset.
     */
    internal fun originalToSave(current: String?, ours: Set<String>): String =
        if (current == null || current in ours) SAVED_UNSET else current

    internal const val SAVED_GLOBAL_PREFIX = "xgoogle_saved_"
    internal const val SAVED_UNSET = "unset"
}

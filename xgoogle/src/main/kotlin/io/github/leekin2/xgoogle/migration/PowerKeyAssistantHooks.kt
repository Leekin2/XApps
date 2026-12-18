package io.github.leekin2.xgoogle.migration

import android.content.ContentResolver
import android.database.ContentObserver
import android.net.Uri
import android.os.Binder
import android.os.Handler
import android.os.Looper
import android.provider.Settings
import java.lang.ref.WeakReference
import java.lang.reflect.Method
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantRuntime.GOOGLE_APP_PACKAGE
import io.github.leekin2.xgoogle.migration.AssistantRuntime.SECURE_ASSISTANT
import io.github.leekin2.xgoogle.migration.AssistantRuntime.SECURE_VOICE_INTERACTION_SERVICE
import io.github.leekin2.xgoogle.migration.AssistantRuntime.findSystemContext
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.AssistantRuntime.resolveDefaultAssistant

/**
 * HyperOS: the companion points the power-key long press at Google (launch_google_search).
 * While the user has chosen another assistant or none, the system sees the key as unassigned,
 * so a long press opens HyperOS's own power menu at its usual speed instead of Google's edge
 * light. A change of the default assistant takes effect at once.
 */
internal object PowerKeyAssistantHooks {
    private const val POWER_LONG_PRESS = "long_press_power_key"
    private const val GOOGLE_SEARCH = "launch_google_search"
    private const val NONE = "none"
    private const val USER_ALL = -1

    @Volatile
    private var observer: ContentObserver? = null
    @Volatile
    private var activePowerRuleRef: WeakReference<Any>? = null

    private val registerObserverForUserMethod: Method? by lazy {
        runCatching {
            ContentResolver::class.java.getMethod(
                "registerContentObserver",
                Uri::class.java,
                Boolean::class.javaPrimitiveType,
                ContentObserver::class.java,
                Int::class.javaPrimitiveType,
            )
        }.getOrNull()
    }

    private fun googleIsAssistant(): Boolean {
        val context = findSystemContext() ?: return true
        val token = Binder.clearCallingIdentity()
        return try {
            runCatching { resolveDefaultAssistant(context)?.packageName == GOOGLE_APP_PACKAGE }.getOrDefault(true)
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    fun hookSystem(classLoader: ClassLoader) {
        val rule = XposedHelpers.findClassIfExists("com.android.server.policy.MiuiSingleKeyRule", classLoader) ?: return
        val powerRule = XposedHelpers.findClassIfExists(
            "com.android.server.input.shortcut.singlekeyrule.PowerKeyRule", classLoader) ?: return
        val key = "system:power-key-assistant:${powerRule.name}"
        if (!installedHooks.add(key)) return
        runCatching {
            XposedBridge.atomic {
                val getFunction = rule.declaredMethods.filter {
                    it.name == "getFunction" && it.parameterTypes.contentEquals(arrayOf(String::class.java))
                }
                check(getFunction.isNotEmpty()) { "MiuiSingleKeyRule.getFunction(String) was not found" }
                getFunction.forEach { method ->
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun afterHookedMethod(param: MethodHookParam) {
                            if (param.throwable != null) return
                            if (param.args.firstOrNull() != POWER_LONG_PRESS || param.result != GOOGLE_SEARCH) return
                            if (!googleIsAssistant()) param.result = NONE
                        }
                    })
                }
                // The power menu timing is set from the function when the rule starts; follow the
                // default assistant from then on.
                XposedBridge.hookAllMethods(powerRule, "init", object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null) return
                        watchAssistant(param.thisObject ?: return)
                    }
                })
            }
            log("Power-key long press goes to Google only while Google is the default assistant")
        }.onFailure {
            installedHooks.remove(key)
            log("Power-key assistant check unavailable", it)
        }
    }

    private fun refreshPowerBehavior() {
        val powerRule = activePowerRuleRef?.get() ?: return
        runCatching {
            val helper = XposedHelpers.getObjectField(powerRule, "mMiuiShortcutTriggerHelper") ?: return@runCatching
            val function = XposedHelpers.callMethod(powerRule, "getFunction", POWER_LONG_PRESS) as? String
            XposedHelpers.callMethod(helper, "setVeryLongPressPowerBehavior")
            XposedHelpers.callMethod(helper, "setLongPressPowerBehavior", function)
        }.onFailure { log("Power menu behavior not refreshed", it) }
    }

    private fun registerObserver(resolver: ContentResolver, uri: Uri, watcher: ContentObserver) {
        val forUser = registerObserverForUserMethod
        if (forUser != null && runCatching { forUser.invoke(resolver, uri, false, watcher, USER_ALL) }.isSuccess) {
            return
        }
        resolver.registerContentObserver(uri, false, watcher)
    }

    private fun watchAssistant(powerRule: Any) {
        activePowerRuleRef = WeakReference(powerRule)
        if (observer != null) {
            refreshPowerBehavior()
            return
        }
        val context = runCatching { XposedHelpers.getObjectField(powerRule, "mContext") as? android.content.Context }
            .getOrNull() ?: findSystemContext() ?: return
        val watcher = object : ContentObserver(Handler(Looper.getMainLooper())) {
            override fun onChange(selfChange: Boolean) = refreshPowerBehavior()
        }
        synchronized(this) {
            if (observer != null) {
                refreshPowerBehavior()
                return
            }
            val resolver = context.contentResolver
            runCatching {
                registerObserver(resolver, Settings.Secure.getUriFor(SECURE_ASSISTANT), watcher)
                registerObserver(resolver, Settings.Secure.getUriFor(SECURE_VOICE_INTERACTION_SERVICE), watcher)
                observer = watcher
            }.onFailure {
                try { resolver.unregisterContentObserver(watcher) } catch (_: Throwable) {}
                log("Failed to register assistant observer for power key", it)
                return
            }
        }
        refreshPowerBehavior()
    }
}

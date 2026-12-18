// Derived from MiToverG422/ONextBox, commit 1ce6ad3559c9c6ba33f8d8179b1ede55198961e2. GPL-3.0. See LICENSE and NOTICE.txt.
package io.github.leekin2.xgoogle.migration

import android.app.Application
import android.app.ActivityManager
import android.content.Context
import android.os.Bundle
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernHookRegistry
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.AssistantFeatureHooks.hookContextualSearchSystemFeature
import io.github.leekin2.xgoogle.migration.ContextualSearchHooks.triggerCircleToSearch
import io.github.leekin2.xgoogle.migration.AssistantRuntime.SYSTEM_UI_PACKAGE
import io.github.leekin2.xgoogle.migration.AssistantRuntime.INVOCATION_TYPE_CIRCLE_TO_SEARCH
import io.github.leekin2.xgoogle.migration.AssistantRuntime.INVOCATION_TYPE_CIRCLE_TO_SEARCH_ALTERNATE
import io.github.leekin2.xgoogle.migration.AssistantRuntime.findSystemContext
import io.github.leekin2.xgoogle.migration.AssistantRuntime.isGestureCircleToSearchEnabled
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.systemContext
import java.lang.reflect.Method
import java.lang.reflect.Modifier

internal object AssistantSystemUiHooks {
    internal data class StartAssistTarget(val method: Method, val bundleIndex: Int)

    internal fun resolveStartAssistTargets(assistManagerClass: Class<*>): List<StartAssistTarget> {
        fun findMatching(name: String): List<StartAssistTarget> =
            assistManagerClass.declaredMethods.mapNotNull { method ->
                if (method.name != name || Modifier.isAbstract(method.modifiers)) return@mapNotNull null
                val bundleIndex = method.parameterTypes.indexOfFirst { it == Bundle::class.java }
                if (bundleIndex < 0) return@mapNotNull null
                StartAssistTarget(method, bundleIndex)
            }
        return findMatching("startAssist\$1").ifEmpty { findMatching("startAssist") }
    }

    fun hookSystemUi(classLoader: ClassLoader) {
        hookSystemUiRoutes(classLoader)
        if ("systemui:native-assistant-route-scope" !in installedHooks) {
            hookSystemUiAttachRetry()
        }
    }
    /** The contextual-search feature gate and the assistant route. */
    private fun hookSystemUiRoutes(classLoader: ClassLoader) {
        if (LspConfig.isAssistantNativeCircleEnabledXposed()) {
            hookContextualSearchSystemFeature(SYSTEM_UI_PACKAGE, classLoader)
        }
        hookAssistManagerRoute(classLoader)
    }
    /** Circle to Search requests reach AssistManager.startAssist; send them to the native service. */
    private fun hookAssistManagerRoute(classLoader: ClassLoader) {
        val assistManagerClass = XposedHelpers.findClassIfExists(
            "com.android.systemui.assist.AssistManager",
            classLoader,
        ) ?: return
        val key = "systemui:native-assistant-route-scope"
        if (!installedHooks.add(key)) return
        runCatching {
            val activityManager = runCatching {
                XposedHelpers.findField(assistManagerClass, "mActivityManager")
                    .takeIf { ActivityManager::class.java.isAssignableFrom(it.type) }
            }.getOrNull()
            val targets = resolveStartAssistTargets(assistManagerClass)
            if (targets.isEmpty()) {
                installedHooks.remove(key)
                log("No compatible startAssist(Bundle) method found on ${assistManagerClass.name}")
                return
            }
            XposedBridge.atomic {
                targets.forEach { target ->
                    val hook = object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val bundle = param.args.getOrNull(target.bundleIndex) as? Bundle ?: return
                            val type = bundle.getInt("invocation_type", 0)
                            if (type != INVOCATION_TYPE_CIRCLE_TO_SEARCH &&
                                type != INVOCATION_TYPE_CIRCLE_TO_SEARCH_ALTERNATE) return
                            val contextArg = param.args.firstOrNull { it is Context } as? Context
                            val ctx = systemContext ?: contextArg?.applicationContext ?: contextArg ?: findSystemContext()
                            if (!LspConfig.isAssistantNativeCircleEnabledXposed() ||
                                !LspConfig.isEnabled(FeaturePolicy.CIRCLE_LONG_PRESS) ||
                                !isGestureCircleToSearchEnabled(ctx)) return
                            val manager = param.thisObject ?: return
                            val activity = (activityManager?.let {
                                runCatching { it.get(manager) as? ActivityManager }.getOrNull()
                            } ?: ctx?.getSystemService(ActivityManager::class.java)) ?: return
                            val lockTaskState = runCatching { activity.lockTaskModeState }.getOrDefault(-1)
                            // Route every circle request before the assistant picker/metrics path.
                            // Keep native recognition, animation and lock-task restrictions intact.
                            if (lockTaskState == 0 && triggerCircleToSearch()) {
                                param.result = null
                            }
                        }
                    }
                    XposedBridge.hookMethod(target.method, hook)
                }
            }
            val sigs = targets.joinToString { "${it.method.name}(params=${it.method.parameterCount},bundleIdx=${it.bundleIndex})" }
            log("Hooked the SystemUI assistant route for Circle to Search: $sigs")
        }.onFailure {
            installedHooks.remove(key)
            log("Failed to hook the SystemUI assistant route", it)
        }
    }
    private fun hookSystemUiAttachRetry() {
        val key = "systemui:application-attach"
        if (!installedHooks.add(key)) return
        runCatching {
            val attach = XposedHelpers.findMethodExact(
                Application::class.java,
                "attach",
                arrayOf(Context::class.java),
            )
            ModernHookRegistry.installCompat(
                key,
                attach,
                object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        val context = param.args.firstOrNull() as? Context ?: return
                        if (systemContext == null) {
                            systemContext = context.applicationContext ?: context
                        }
                        sequenceOf(
                            context.classLoader,
                            param.thisObject?.javaClass?.classLoader,
                            Thread.currentThread().contextClassLoader,
                        ).filterNotNull().distinct().forEach { classLoader ->
                            hookSystemUiRoutes(classLoader)
                        }
                        if ("systemui:native-assistant-route-scope" in installedHooks) {
                            ModernHookRegistry.unhook(key)
                        }
                    }
                },
            )
        }.onFailure {
            installedHooks.remove(key)
            log("Failed to install SystemUI assistant retry", it)
        }
    }
}

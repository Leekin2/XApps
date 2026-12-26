package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.graphics.Rect
import android.view.MotionEvent
import android.view.View
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import java.lang.reflect.Modifier

/**
 * HyperOS 2 Global launcher: when no app is bound to nav-handle double tap, NavStubView lets
 * the first tap pass through to the app behind it (making the handle untouchable for 400 ms)
 * so the second tap never arrives. Keep the handle receiving taps in that case and open Circle
 * to Search on double tap.
 */
internal object HomeDoubleTapHooks {
    val PACKAGES = setOf("com.miui.home", "com.mi.android.globallauncher")
    private const val ENTRY_POINT_LONG_PRESS = 1

    internal fun shouldOpen(
        circleOn: Boolean,
        doubleTapOn: Boolean,
        lineVisible: Boolean,
        hasOwnTarget: Boolean,
    ): Boolean = circleOn && doubleTapOn && lineVisible && !hasOwnTarget

    fun install(loader: ClassLoader) {
        val key = "home:double-tap"
        if (!installedHooks.add(key)) return
        runCatching {
            val navStubView = XposedHelpers.findClass("com.miui.home.recents.NavStubView", loader)
            val isSupportThroughPass = XposedHelpers.findMethodExact(
                navStubView,
                "isSupportThroughPass",
                arrayOf(Float::class.javaPrimitiveType!!, Float::class.javaPrimitiveType!!, MotionEvent::class.java),
            )
            val managerField = XposedHelpers.findField(navStubView, "mNavStubGestureEventManager")
            val listenerField = XposedHelpers.findField(navStubView, "mNavStubGestureListener")

            val managerClass = XposedHelpers.findClass("com.miui.home.recents.gesture.NavStubGestureEventManager", loader)
            val onDoubleTap = XposedHelpers.findMethodExact(managerClass, "onDoubleTap", emptyArray())
            val isSupportDoubleAction = XposedHelpers.findMethodExact(managerClass, "isSupportDoubleAction", emptyArray())
            val lineVisibleField = XposedHelpers.findField(managerClass, "isGestureLineVisible")
            val flagsField = XposedHelpers.findField(managerClass, "systemUiStateFlag")

            val listenerClass = XposedHelpers.findClass("com.miui.home.recents.gesture.NavStubGestureListener", loader)
            val getHotAreaRect = XposedHelpers.findMethodExact(listenerClass, "getHotAreaRect", emptyArray())

            val ctsHelper = XposedHelpers.findClass("com.miui.home.recents.cts.CircleToSearchHelper", loader)
            val isSupportInvoke = XposedHelpers.findMethodExact(
                ctsHelper,
                "isSupportInvokeCircleToSearch",
                arrayOf(Context::class.java, Int::class.javaPrimitiveType!!),
            )
            val invokeCts = XposedHelpers.findMethodExact(
                ctsHelper,
                "invokeCircleToSearch",
                arrayOf(Context::class.java, Int::class.javaPrimitiveType!!, Int::class.javaPrimitiveType!!),
            )

            fun ready(manager: Any, context: Context): Boolean {
                val circleOn = LspConfig.isAssistantNativeCircleEnabledXposed()
                if (!circleOn) return false
                val doubleTapOn = LspConfig.isEnabled(FeaturePolicy.CIRCLE_DOUBLE_TAP)
                if (!doubleTapOn) return false
                val lineVisible = lineVisibleField.getBoolean(manager)
                if (!lineVisible) return false
                val hasOwnTarget = isSupportDoubleAction.invoke(manager) as? Boolean ?: return false
                if (!shouldOpen(circleOn, doubleTapOn, lineVisible, hasOwnTarget)) return false
                val flags = flagsField.getInt(manager)
                return isSupportInvoke.invoke(null, context, flags) as? Boolean == true
            }

            XposedBridge.atomic {
                XposedBridge.hookMethod(isSupportThroughPass, object : XC_MethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) {
                        if (param.throwable != null || param.result != true) return
                        val down = param.args.getOrNull(2) as? MotionEvent ?: return
                        val view = param.thisObject as? View ?: return
                        val listener = listenerField.get(view) ?: return
                        val rect = getHotAreaRect.invoke(listener) as? Rect ?: return
                        if (!rect.contains(down.rawX.toInt(), down.rawY.toInt())) return
                        val manager = managerField.get(view) ?: return
                        val context = view.context ?: return
                        if (ready(manager, context)) param.result = false
                    }
                })
                XposedBridge.hookMethod(onDoubleTap, object : XC_MethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) {
                        val manager = param.thisObject ?: return
                        val context = AssistantRuntime.currentApplication() ?: return
                        if (!ready(manager, context)) return
                        val flags = flagsField.getInt(manager)
                        if (invokeCts.invoke(null, context, flags, ENTRY_POINT_LONG_PRESS) as? Boolean == true) {
                            XiaoAiNavRedirectHooks.tick(context)
                            param.result = null
                        }
                    }
                })
            }

            // Small onDoubleTap() can be inlined into NavStubGestureListener callers.
            listenerClass.declaredMethods
                .filter { !Modifier.isAbstract(it.modifiers) && (it.name == "onDoubleTap" || it.name == "triggerGestureListener") }
                .forEach { XposedBridge.deoptimize(it) }
            log("Nav-handle double tap opens Circle to Search from the launcher")
        }.onFailure {
            installedHooks.remove(key)
            log("Launcher nav-handle double tap unavailable", it)
        }
    }
}

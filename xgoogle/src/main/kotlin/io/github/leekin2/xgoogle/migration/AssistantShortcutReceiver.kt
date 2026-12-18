package io.github.leekin2.xgoogle.migration

import android.content.BroadcastReceiver
import android.content.Context
import android.content.Intent
import android.content.IntentFilter
import android.os.Bundle
import android.os.Handler
import android.os.IBinder
import android.os.Looper
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import java.lang.reflect.Method

/**
 * The lock screen Assistant shortcut should open Gemini like a long press of the power key does.
 * Only the system can start that assistant session; XGoogle's shortcut screen asks SystemUI for
 * it with this broadcast, which only apps signed like XGoogle may send. The Circle to Search tile
 * asks the same way: SystemUI closes the control center first, so the search sees the app below.
 */
internal object AssistantShortcutReceiver {
    const val ACTION = "io.github.leekin2.xgoogle.SHOW_ASSISTANT"
    const val CIRCLE_ACTION = "io.github.leekin2.xgoogle.CIRCLE_TO_SEARCH"
    const val PERMISSION = "io.github.leekin2.xgoogle.permission.SHOW_ASSISTANT"
    /** Long enough for the control center to finish closing before the screen is captured. */
    private const val CIRCLE_DELAY_MS = 400L
    private const val SHOW_SOURCE_ASSIST_GESTURE = 4
    private val mainHandler by lazy { Handler(Looper.getMainLooper()) }
    private val getServiceMethod: Method by lazy {
        Class.forName("android.os.ServiceManager").getMethod("getService", String::class.java)
    }
    private val asVoiceServiceMethod: Method by lazy {
        Class.forName("com.android.internal.app.IVoiceInteractionManagerService\$Stub")
            .getMethod("asInterface", IBinder::class.java)
    }
    @Volatile
    private var showSessionMethod: Method? = null
    @Volatile
    private var collapsePanelsMethod: Method? = null

    fun install() {
        val key = "assistant-shortcut-receiver"
        if (!installedHooks.add(key)) return
        AssistantRuntime.runWithApplication(
            handler = mainHandler,
            action = { context ->
                context.registerReceiver(
                    object : BroadcastReceiver() {
                        override fun onReceive(c: Context, intent: Intent) {
                            resultCode = runCatching {
                                when (intent.action) {
                                    CIRCLE_ACTION -> circleToSearch(c)
                                    ACTION -> if (showAssistant()) 1 else 0
                                    else -> 0
                                }
                            }.onFailure { log("Assistant shortcut broadcast failed", it) }.getOrDefault(0)
                        }
                    },
                    IntentFilter(ACTION).apply { addAction(CIRCLE_ACTION) },
                    PERMISSION,
                    null,
                    Context.RECEIVER_EXPORTED,
                )
            },
            onFailure = {
                installedHooks.remove(key)
                log("Assistant shortcut receiver unavailable", it)
            },
        )
    }

    private fun circleToSearch(context: Context): Int {
        if (!LspConfig.isAssistantNativeCircleEnabledXposed()) return 0
        runCatching {
            val statusBar = context.getSystemService("statusbar") ?: return@runCatching
            val cached = collapsePanelsMethod
            val collapse = if (cached != null && cached.declaringClass.isInstance(statusBar)) {
                cached
            } else {
                statusBar.javaClass.getMethod("collapsePanels").also { collapsePanelsMethod = it }
            }
            collapse.invoke(statusBar)
        }.onFailure { log("Control center not collapsed", it) }
        mainHandler.postDelayed({
            runCatching { ContextualSearchHooks.triggerCircleToSearch() }
                .onFailure { log("Delayed Circle to Search trigger failed", it) }
        }, CIRCLE_DELAY_MS)
        return 1
    }

    private fun showAssistant(): Boolean = runCatching {
        val binder = getServiceMethod.invoke(null, "voiceinteraction") as? IBinder ?: return@runCatching false
        val service = asVoiceServiceMethod.invoke(null, binder) ?: return@runCatching false
        val cached = showSessionMethod
        val show = if (cached != null && cached.declaringClass.isInstance(service)) {
            cached
        } else {
            service.javaClass.methods.first {
                it.name == "showSessionForActiveService" &&
                    it.parameterTypes.size == 5 &&
                    it.parameterTypes[0] == Bundle::class.java &&
                    it.parameterTypes[1] == Int::class.javaPrimitiveType
            }.also { showSessionMethod = it }
        }
        val args = Bundle().apply { putInt("invocation_type", 1) }
        show.invoke(service, args, SHOW_SOURCE_ASSIST_GESTURE, null, null, null) as? Boolean ?: true
    }.getOrElse { log("Assistant session not shown", it); false }
}

// Derived from MiToverG422/ONextBox, commit 1ce6ad3559c9c6ba33f8d8179b1ede55198961e2. GPL-3.0. See LICENSE and NOTICE.txt.
package io.github.leekin2.xgoogle.migration

import android.annotation.SuppressLint
import android.app.ActivityManager
import android.content.ComponentName
import android.content.Context
import android.os.Handler
import android.os.HandlerThread
import android.os.Process
import android.provider.Settings
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicReference

@SuppressLint("StaticFieldLeak")
internal object AssistantRuntime {
    private const val TAG = "AssistantBridge-Assistant"
    const val SYSTEM_PACKAGE = "system"
    const val ANDROID_PACKAGE = "android"
    const val SYSTEM_UI_PACKAGE = "com.android.systemui"
    const val SETTINGS_PACKAGE = "com.android.settings"
    const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"
    const val CONTEXTUAL_SEARCH_SYSTEM_FEATURE =
        "com.google.android.feature.CONTEXTUAL_SEARCH"
    const val SECURE_ASSISTANT = "assistant"
    const val SECURE_VOICE_INTERACTION_SERVICE = "voice_interaction_service"
    const val SECURE_DISABLE_GOOGLE_ASSIST_POWER_WAKEUP =
        "disable_google_asssist_power_wakeup"
    const val SYSTEM_QUICK_TURN_ON_VOICE_ASSISTANT =
        "quick_turn_on_voice_assistant"
    private const val SECURE_GESTURE_CIRCLE_TO_SEARCH_ENABLED =
        "circle_to_search_enable_navi"
    const val ASSISTANT_ROLE = "android.app.role.ASSISTANT"
    const val VOICE_INTERACTION_SERVICE_ACTION =
        "android.service.voice.VoiceInteractionService"
    const val BIND_VOICE_INTERACTION_PERMISSION =
        "android.permission.BIND_VOICE_INTERACTION"
    const val INVOCATION_TYPE_POWER_BUTTON_LONG_PRESS = 6
    const val INVOCATION_TYPE_CIRCLE_TO_SEARCH = 8
    const val INVOCATION_TYPE_CIRCLE_TO_SEARCH_ALTERNATE = 1000
    private val contextFieldCache = object : ClassValue<AtomicReference<Field?>>() {
        override fun computeValue(type: Class<*>): AtomicReference<Field?> = AtomicReference(null)
    }
    private val getCurrentUserMethod: Method? by lazy {
        runCatching {
            ActivityManager::class.java.getDeclaredMethod("getCurrentUser").apply { isAccessible = true }
        }.getOrNull()
    }
    private val currentActivityThreadMethod: Method? by lazy {
        runCatching { Class.forName("android.app.ActivityThread").getMethod("currentActivityThread") }.getOrNull()
    }
    private val currentApplicationMethod: Method? by lazy {
        runCatching { Class.forName("android.app.ActivityThread").getMethod("currentApplication") }.getOrNull()
    }
    private val getSystemContextMethod: Method? by lazy {
        runCatching { Class.forName("android.app.ActivityThread").getMethod("getSystemContext") }.getOrNull()
    }
    val bgHandler: Handler by lazy {
        val thread = HandlerThread("XGoogle-MigrationBg").apply { isDaemon = true }
        thread.start()
        Handler(thread.looper)
    }
    fun currentApplication(): Context? = runCatching {
        currentApplicationMethod?.invoke(null) as? Context
    }.getOrNull()
    fun runWithApplication(
        handler: Handler,
        maxAttempts: Int = 15,
        retryDelayMs: Long = 200L,
        action: (Context) -> Unit,
        onFailure: (Throwable) -> Unit,
    ) {
        fun attempt(remaining: Int) {
            runCatching {
                val app = currentApplication()
                if (app != null) {
                    action(app)
                } else if (remaining > 1) {
                    if (!handler.postDelayed({ attempt(remaining - 1) }, retryDelayMs)) {
                        onFailure(IllegalStateException("Handler rejected application retry"))
                    }
                } else {
                    onFailure(IllegalStateException("ActivityThread.currentApplication() remained null"))
                }
            }.onFailure { error ->
                try { onFailure(error) } catch (_: Throwable) {}
            }
        }
        runCatching {
            if (!handler.post { attempt(maxAttempts) }) {
                onFailure(IllegalStateException("Handler rejected initial post"))
            }
        }.onFailure { error ->
            try { onFailure(error) } catch (_: Throwable) {}
        }
    }
    fun findContext(source: Any?): Context? {
        val direct = source as? Context
        if (direct != null) return direct
        if (source != null) {
            contextFieldCache.get(source.javaClass).get()?.let { field ->
                (runCatching { field.get(source) }.getOrNull() as? Context)?.let { return it }
            }
        }
        return findFieldValue(source, Context::class.java) ?: findSystemContext()
    }
    private fun <T> findFieldValue(source: Any?, type: Class<T>, depth: Int = 0): T? {
        if (source == null || depth > 2) return null
        val cls = source.javaClass
        var current: Class<*>? = cls
        while (current != null) {
            for (field in current.declaredFields) {
                if (Modifier.isStatic(field.modifiers) || field.type.isPrimitive) continue
                val value = runCatching {
                    field.isAccessible = true
                    field.get(source)
                }.getOrNull()
                if (type.isInstance(value)) {
                    if (depth == 0 && type == Context::class.java) contextFieldCache.get(cls).set(field)
                    return type.cast(value)
                }
                if (field.name == "this$0") {
                    findFieldValue(value, type, depth + 1)?.let { return it }
                }
            }
            current = current.superclass
        }
        return null
    }
    fun findSystemContext(): Context? {
        systemContext?.let { return it }
        return runCatching {
            val thread = currentActivityThreadMethod?.invoke(null) ?: return@runCatching null
            getSystemContextMethod?.invoke(thread) as? Context
        }.onSuccess { context ->
            if (context != null) systemContext = context
        }.getOrNull()
    }
    fun resolveDefaultAssistant(context: Context): ComponentName? {
        return runCatching {
            val resolver = context.contentResolver ?: return@runCatching null
            val assistComponent = Settings.Secure.getString(resolver, SECURE_ASSISTANT)
                ?.takeIf(String::isNotBlank)
                ?.let(ComponentName::unflattenFromString)
            if (assistComponent != null) return@runCatching assistComponent
            Settings.Secure.getString(resolver, SECURE_VOICE_INTERACTION_SERVICE)
                ?.takeIf(String::isNotBlank)
                ?.let(ComponentName::unflattenFromString)
        }.getOrNull()
    }
    fun isGestureCircleToSearchEnabled(context: Context?): Boolean {
        context ?: return false
        return runCatching {
            val resolver = context.contentResolver ?: return@runCatching false
            Settings.Secure.getInt(
                resolver,
                SECURE_GESTURE_CIRCLE_TO_SEARCH_ENABLED,
                1,
            ) == 1
        }.getOrDefault(false)
    }
    fun resolveCurrentUserId(): Int {
        return runCatching {
            getCurrentUserMethod?.invoke(null) as? Int
        }.getOrNull() ?: (Process.myUid() / 100_000)
    }
    fun extractUserId(value: Any?): Int? {
        if (value == null) return null
        if (value is Int) return value
        listOf("getUserIdentifier", "getIdentifier").forEach { methodName ->
            val result = runCatching {
                value.javaClass.getMethod(methodName).invoke(value) as? Int
            }.getOrNull()
            if (result != null) return result
        }
        return runCatching {
            val userHandle = value.javaClass.getMethod("getUserHandle").invoke(value)
                ?: return@runCatching null
            userHandle.javaClass.getMethod("getIdentifier").invoke(userHandle) as? Int
        }.getOrNull()
    }
    fun log(message: String, throwable: Throwable? = null) {
        HookLog.i(TAG, message, throwable)
    }
    val installedHooks = ConcurrentHashMap.newKeySet<String>()
    @Volatile
    var systemContext: Context? = null
}

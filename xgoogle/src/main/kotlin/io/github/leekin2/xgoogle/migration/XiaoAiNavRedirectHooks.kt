package io.github.leekin2.xgoogle.migration

import android.content.ComponentName
import android.content.Intent
import android.os.Binder
import android.os.Process
import android.os.SystemClock
import io.github.leekin2.xapps.common.DeviceCapabilities
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import io.github.leekin2.xgoogle.migration.ContextualSearchHooks.triggerCircleToSearch
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicLong

/**
 * HyperOS 4: the native (Rust) launcher hands the nav-handle long press to XiaoAi's
 * VoiceService as ACTION_ASSIST, like the double tap and the side swipe-and-hold. Each gesture has its
 * own setting: on answers it with Circle to Search, off leaves it untouched to XiaoAi (screen
 * recognition, the intent ball or whatever the system sets). A request without a trigger stays with XiaoAi.
 */
internal object XiaoAiNavRedirectHooks {
    const val XIAOAI_PACKAGE = "com.miui.voiceassist"
    private const val START_NOT_STICKY = 2
    /** The launcher names the gesture: NavLongPress, NavDoubleClick or SideSlideHold. */
    private const val TRIGGER_TYPE = "triggerType"
    private const val LONG_PRESS = "NavLongPress"
    private const val DOUBLE_TAP = "NavDoubleClick"
    private const val SIDE_HOLD = "SideSlideHold"
    /** The side hold sends the ball press, then its release or cancel under the same trigger. */
    private const val FUNCTION_KEY = "voice_assist_function_key"
    private const val BALL_PRESS = "home_intentional_ball"
    private const val TRIGGER_FROM = "triggerFrom"
    private val TRUSTED_TRIGGER_SOURCES = setOf("MiuiHome", "PocoHome", "com.mi.android.globallauncher")
    private val VOICE_SERVICE = ComponentName(XIAOAI_PACKAGE, "com.xiaomi.voiceassistant.VoiceService")

    private const val DEBOUNCE_MS = 1000L
    private const val PER_USER_RANGE = 100_000
    private const val CALLER_CACHE_TTL_MS = 60_000L
    private const val MAX_CALLER_CACHE_SIZE = 256
    private val TRUSTED_GESTURE_PACKAGES = setOf(
        "com.miui.home",
        "com.mi.android.globallauncher",
        "com.android.systemui",
    )
    private data class CallerCacheEntry(val trusted: Boolean, val expiresAtMs: Long)
    private val trustedCallerCache = ConcurrentHashMap<Int, CallerCacheEntry>()
    private val lastRedirectAt = AtomicLong(-DEBOUNCE_MS)

    /** Only system/root, HyperOS launcher, or SystemUI may trigger Circle to Search via startService. */
    private fun isTrustedGestureCaller(): Boolean {
        val callingUid = Binder.getCallingUid()
        if (callingUid < 0) return false
        val appId = callingUid % PER_USER_RANGE
        if (appId == Process.SYSTEM_UID || appId == Process.ROOT_UID) return true
        if (appId < Process.FIRST_APPLICATION_UID || appId > Process.LAST_APPLICATION_UID) return false
        val now = SystemClock.elapsedRealtime()
        trustedCallerCache[callingUid]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.trusted
        }
        val context = AssistantRuntime.findSystemContext() ?: return false
        val token = Binder.clearCallingIdentity()
        val packages = try {
            runCatching { context.packageManager.getPackagesForUid(callingUid) }.getOrNull()
        } finally {
            Binder.restoreCallingIdentity(token)
        } ?: return false
        val trusted = packages.any { it in TRUSTED_GESTURE_PACKAGES }
        if (trustedCallerCache.size >= MAX_CALLER_CACHE_SIZE) trustedCallerCache.clear()
        trustedCallerCache[callingUid] = CallerCacheEntry(trusted, now + CALLER_CACHE_TTL_MS)
        return trusted
    }

    /** Claims the debounce window atomically; returns the previous timestamp or null if already triggered recently. */
    private fun claimRedirectSlot(now: Long): Long? {
        while (true) {
            val prev = lastRedirectAt.get()
            if (now - prev < DEBOUNCE_MS) return null
            if (lastRedirectAt.compareAndSet(prev, now)) return prev
        }
    }

    private fun releaseRedirectSlot(claimedAt: Long, previous: Long) {
        lastRedirectAt.compareAndSet(claimedAt, previous)
    }

    private enum class Route { OPEN, SWALLOW }

    /**
     * OPEN for a gesture set to Circle to Search, SWALLOW for the side hold's release and cancel,
     * null to leave the request to XiaoAi.
     */
    private fun route(intent: Intent): Route? = when (intent.getStringExtra(TRIGGER_TYPE)) {
        LONG_PRESS -> if (LspConfig.isEnabled(FeaturePolicy.CIRCLE_LONG_PRESS)) Route.OPEN else null
        DOUBLE_TAP -> if (LspConfig.isEnabled(FeaturePolicy.CIRCLE_DOUBLE_TAP)) Route.OPEN else null
        SIDE_HOLD -> when {
            !LspConfig.isEnabled(FeaturePolicy.CIRCLE_SIDE_HOLD) -> null
            intent.getStringExtra(FUNCTION_KEY).let { it == null || it == BALL_PRESS } -> Route.OPEN
            else -> Route.SWALLOW
        }
        else -> null
    }

    /**
     * A short tick as Circle to Search opens, like on Pixel. It follows the touch feedback setting
     * unless "always vibrate" is on; then it is sent as hardware feedback, which Android does not
     * silence with touch feedback.
     */
    internal fun shouldAttemptHaptic(context: android.content.Context?): Boolean =
        context != null && (!DeviceCapabilities.isTablet() || DeviceCapabilities.hasVibrator(context))

    /**
     * VibratorManager keeps the service it finds when it is created. The one cached in system_server's
     * application context can be older than that service, and then every vibration is dropped without
     * an error. A new context has no such cache, so the service is looked up again.
     */
    internal fun freshVibrator(context: android.content.Context): android.os.Vibrator? {
        val manager = context.createAttributionContext(null)
            .getSystemService(android.content.Context.VIBRATOR_MANAGER_SERVICE)
        return (manager as? android.os.VibratorManager)?.defaultVibrator
    }

    internal fun tick(context: android.content.Context?) {
        if (!shouldAttemptHaptic(context)) return
        val ctx = context ?: return
        val token = Binder.clearCallingIdentity()
        try {
            runCatching {
                val always = LspConfig.isEnabled(FeaturePolicy.CIRCLE_VIBRATE)
                if (!always && android.provider.Settings.System.getInt(ctx.contentResolver,
                        "haptic_feedback_enabled", 1) == 0) return
                val vibrator = freshVibrator(ctx) ?: return
                val effect = android.os.VibrationEffect.createPredefined(android.os.VibrationEffect.EFFECT_HEAVY_CLICK)
                if (always) vibrator.vibrate(effect, android.os.VibrationAttributes.createForUsage(android.os.VibrationAttributes.USAGE_HARDWARE_FEEDBACK))
                else vibrator.vibrate(effect)
            }.onFailure { log("Circle to Search haptic unavailable", it) }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    fun install(classLoader: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists(
            "com.xiaomi.voiceassistant.VoiceService",
            classLoader,
        ) ?: return
        val key = "xiaoai:nav-redirect:${cls.name}"
        if (!installedHooks.add(key)) return
        runCatching {
            XposedBridge.atomic {
                val targets = cls.declaredMethods.filter {
                    it.name == "onStartCommand" &&
                        !Modifier.isAbstract(it.modifiers) &&
                        it.returnType == Int::class.javaPrimitiveType &&
                        it.parameterTypes.size == 3 &&
                        it.parameterTypes[0] == Intent::class.java
                }
                check(targets.isNotEmpty()) { "VoiceService.onStartCommand was not found" }
                targets.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun beforeHookedMethod(param: MethodHookParam) {
                                if (!LspConfig.isAssistantNativeCircleEnabledXposed()) return
                                val intent = param.args.firstOrNull() as? Intent ?: return
                                if (intent.action != Intent.ACTION_ASSIST) return
                                // Only the gestures set to Circle to Search; XiaoAi keeps the rest.
                                val route = route(intent) ?: return
                                // The launcher can deliver the same press twice.
                                if (route == Route.SWALLOW) {
                                    param.result = START_NOT_STICKY
                                    return
                                }
                                val now = SystemClock.elapsedRealtime()
                                val previous = claimRedirectSlot(now)
                                if (previous == null) {
                                    param.result = START_NOT_STICKY
                                    return
                                }
                                if (triggerCircleToSearch()) {
                                    param.result = START_NOT_STICKY
                                    tick(param.thisObject as? android.content.Context)
                                } else {
                                    releaseRedirectSlot(now, previous)
                                }
                            }
                        },
                    )
                }
            }
            log("Hooked the HyperOS nav-handle XiaoAi route")
        }.onFailure {
            installedHooks.remove(key)
            log("Failed to hook the HyperOS nav-handle XiaoAi route", it)
        }
    }

    /**
     * system_server: answer the launcher's request before it reaches XiaoAi. HyperOS often stops
     * XiaoAi in the background, and starting its processes first made Circle to Search open about
     * half a second late. The XiaoAi hook above stays for any request that gets past this one.
     */
    fun hookSystem(classLoader: ClassLoader) {
        val key = "xiaoai:nav-redirect:system"
        if (!installedHooks.add(key)) return
        runCatching {
            val ams = XposedHelpers.findClass("com.android.server.am.ActivityManagerService", classLoader)
            val targets = ams.declaredMethods.filter { method ->
                method.name == "startService" &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.returnType == ComponentName::class.java &&
                    Intent::class.java in method.parameterTypes
            }
            check(targets.isNotEmpty()) { "ActivityManagerService.startService was not found" }
            XposedBridge.atomic {
                targets.forEach { method ->
                    val index = method.parameterTypes.indexOf(Intent::class.java)
                    XposedBridge.hookMethod(method, object : XC_MethodHook() {
                        override fun beforeHookedMethod(param: MethodHookParam) {
                            val intent = param.args.getOrNull(index) as? Intent ?: return
                            if (intent.action != Intent.ACTION_ASSIST || intent.component != VOICE_SERVICE) return
                            if (!LspConfig.isAssistantNativeCircleEnabledXposed()) return
                            if (!isTrustedGestureCaller()) return
                            // Only the launcher's gestures set to Circle to Search; XiaoAi keeps everything else.
                            val route = runCatching {
                                if (intent.getStringExtra(TRIGGER_FROM) in TRUSTED_TRIGGER_SOURCES) route(intent) else null
                            }.getOrNull() ?: return
                            // The launcher sends the same press twice.
                            if (route == Route.SWALLOW) {
                                param.result = VOICE_SERVICE
                                return
                            }
                            val now = SystemClock.elapsedRealtime()
                            val previous = claimRedirectSlot(now)
                            if (previous == null) {
                                param.result = VOICE_SERVICE
                                return
                            }
                            if (!triggerCircleToSearch()) {
                                releaseRedirectSlot(now, previous)
                                return
                            }
                            param.result = VOICE_SERVICE
                            tick(AssistantRuntime.findSystemContext())
                        }
                    })
                }
            }
            log("Nav-handle long press opens Circle to Search from the system, without waiting for XiaoAi")
        }.onFailure {
            installedHooks.remove(key)
            log("System nav-handle route unavailable; the XiaoAi route is kept", it)
        }
    }
}

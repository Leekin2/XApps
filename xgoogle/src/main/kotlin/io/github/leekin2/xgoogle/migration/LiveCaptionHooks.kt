package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.content.res.Resources
import android.os.Binder
import android.os.UserHandle
import io.github.leekin2.xgoogle.CaptionPackages
import io.github.leekin2.xgoogle.FeaturePolicy
import io.github.leekin2.xgoogle.migration.AssistantRuntime.installedHooks
import io.github.leekin2.xgoogle.migration.AssistantRuntime.log
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge as XposedBridge
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook as XC_MethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect as XposedHelpers
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/**
 * Enables the system captions service and SYSTEM_AUDIO_INTELLIGENCE default role holder on
 * HyperOS when the user opted in and ASI + PCS are staged as privileged system apps.
 * Always preserves non-empty stock ROM values and fails closed when packages are not ready.
 */
internal object LiveCaptionHooks {
    private const val RES_NAME = "config_defaultSystemCaptionsManagerService"
    private val checkingPackages = ThreadLocal<Boolean>()
    // Positive-only readiness cache per userId; negative/unknown states are never cached permanently.
    private val readyUsers = ConcurrentHashMap.newKeySet<Int>()

    private val captionsServiceConfigResId: Int by lazy {
        resolveCaptionsConfigResId()
    }

    internal fun resolveCaptionsConfigResId(): Int {
        val reflected = runCatching {
            Class.forName("com.android.internal.R\$string")
                .getField(RES_NAME)
                .getInt(null)
        }.getOrDefault(0)
        if (reflected != 0) return reflected
        return runCatching {
            Resources.getSystem().getIdentifier(RES_NAME, "string", "android")
        }.getOrDefault(0)
    }

    fun install(classLoader: ClassLoader) {
        val resId = captionsServiceConfigResId
        if (resId == 0) {
            log("LiveCaption: $RES_NAME resource id not found")
            return
        }
        hookDeviceHasConfigString(classLoader, resId)
        hookServiceNameResolver(classLoader, resId)
        hookSystemCaptionsPackageName(classLoader)
        hookRoleDefaultHolders(classLoader)
    }

    private fun hookDeviceHasConfigString(classLoader: ClassLoader, resId: Int) {
        val cls = XposedHelpers.findClassIfExists("com.android.server.SystemServer", classLoader)
        if (cls == null) {
            log("LiveCaption: SystemServer not found")
            return
        }
        val key = "live-caption:startup:${cls.name}"
        if (!installedHooks.add(key)) return
        val methods = cls.declaredMethods.filter { method ->
            method.name == "deviceHasConfigString" &&
                !Modifier.isAbstract(method.modifiers) &&
                method.returnType == Boolean::class.javaPrimitiveType &&
                method.parameterCount == 2 &&
                method.parameterTypes[0] == Context::class.java &&
                method.parameterTypes[1] == Int::class.javaPrimitiveType
        }
        if (methods.isEmpty()) {
            installedHooks.remove(key)
            log("LiveCaption: SystemServer#deviceHasConfigString(Context, int) not found")
            return
        }
        runCatching {
            XposedBridge.atomic {
                methods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.throwable != null) return
                                val original = param.result as? Boolean ?: return
                                if (original) return
                                val argResId = param.args.getOrNull(1) as? Int ?: return
                                if (argResId != resId || !isLiveCaptionEnabled()) return
                                val ctx = param.args.getOrNull(0) as? Context
                                if (resolveDeviceHasConfigString(false, argResId, resId, true, isReadyForUser(0, ctx))) {
                                    param.result = true
                                }
                            }
                        },
                    )
                }
            }
        }.onFailure {
            installedHooks.remove(key)
            log("LiveCaption: failed to hook SystemServer#deviceHasConfigString", it)
        }.onSuccess {
            deoptimizeCallers(cls, "startSystemCaptionsManagerService", "startOtherServices")
        }
    }

    /** ART can compile these short methods into their callers; interpreting the callers keeps the hooks reachable. */
    private fun deoptimizeCallers(owner: Class<*>?, vararg names: String) {
        owner?.declaredMethods
            ?.filter { it.name in names && !Modifier.isAbstract(it.modifiers) && !Modifier.isNative(it.modifiers) }
            ?.forEach { XposedBridge.deoptimize(it) }
    }

    private fun hookServiceNameResolver(classLoader: ClassLoader, resId: Int) {
        val cls = XposedHelpers.findClassIfExists(
            "com.android.server.infra.FrameworkResourcesServiceNameResolver",
            classLoader,
        )
        if (cls == null) {
            log("LiveCaption: FrameworkResourcesServiceNameResolver not found")
            return
        }
        val key = "live-caption:name-resolver:${cls.name}"
        if (!installedHooks.add(key)) return
        val resField = runCatching {
            XposedHelpers.findField(cls, "mStringResourceId").also {
                require(it.type == Int::class.javaPrimitiveType)
            }
        }.getOrNull()
        if (resField == null) {
            installedHooks.remove(key)
            log("LiveCaption: FrameworkResourcesServiceNameResolver#mStringResourceId not found")
            return
        }
        val methods = cls.declaredMethods.filter { method ->
            method.name == "readServiceName" &&
                !Modifier.isAbstract(method.modifiers) &&
                method.returnType == String::class.java &&
                method.parameterCount == 1 &&
                method.parameterTypes[0] == Int::class.javaPrimitiveType
        }
        if (methods.isEmpty()) {
            installedHooks.remove(key)
            log("LiveCaption: FrameworkResourcesServiceNameResolver#readServiceName(int) not found")
            return
        }
        runCatching {
            XposedBridge.atomic {
                methods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.throwable != null) return
                                val original = param.result as? String
                                if (!original.isNullOrBlank()) return
                                val instance = param.thisObject ?: return
                                val fieldResId = runCatching { resField.getInt(instance) }.getOrDefault(0)
                                if (fieldResId != resId || !isLiveCaptionEnabled()) return
                                val userId = param.args.getOrNull(0) as? Int ?: return
                                val resolved = resolveServiceName(
                                    original = original,
                                    fieldResId = fieldResId,
                                    targetResId = resId,
                                    enabled = true,
                                    ready = isReadyForUser(userId),
                                )
                                if (resolved != original) param.result = resolved
                            }
                        },
                    )
                }
            }
        }.onFailure {
            installedHooks.remove(key)
            log("LiveCaption: failed to hook FrameworkResourcesServiceNameResolver#readServiceName", it)
        }.onSuccess {
            val callers = arrayOf("getDefaultServiceName", "getDefaultServiceNameList", "getServiceName", "getServiceNameList")
            deoptimizeCallers(cls, *callers)
            deoptimizeCallers(cls.superclass, *callers)
        }
    }

    private fun hookSystemCaptionsPackageName(classLoader: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists("com.android.server.pm.IPackageManagerBase", classLoader)
            ?: XposedHelpers.findClassIfExists(
                "com.android.server.pm.IPackageManagerBase",
                ClassLoader.getSystemClassLoader(),
            )
        if (cls == null) {
            log("LiveCaption: IPackageManagerBase not found")
            return
        }
        val key = "live-caption:package-lookup:${cls.name}"
        if (!installedHooks.add(key)) return
        val methods = cls.declaredMethods.filter { method ->
            method.name == "getSystemCaptionsServicePackageName" &&
                !Modifier.isAbstract(method.modifiers) &&
                method.returnType == String::class.java &&
                method.parameterCount == 0
        }
        if (methods.isEmpty()) {
            installedHooks.remove(key)
            log("LiveCaption: IPackageManagerBase#getSystemCaptionsServicePackageName() not found")
            return
        }
        runCatching {
            XposedBridge.atomic {
                methods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.throwable != null) return
                                val original = param.result as? String
                                if (!original.isNullOrBlank()) return
                                if (!isLiveCaptionEnabled()) return
                                // Fast path when already confirmed ready; avoids PackageManager work under locks.
                                val ready = readyUsers.contains(0) || isReadyForUser(0)
                                val resolved = resolveCaptionsPackageName(original, true, ready)
                                if (resolved != original) param.result = resolved
                            }
                        },
                    )
                }
            }
        }.onFailure {
            installedHooks.remove(key)
            log("LiveCaption: failed to hook IPackageManagerBase#getSystemCaptionsServicePackageName", it)
        }
    }

    private fun hookRoleDefaultHolders(classLoader: ClassLoader) {
        val cls = XposedHelpers.findClassIfExists("com.android.role.controller.model.Role", classLoader)
        if (cls == null) {
            log("LiveCaption: Role not found")
            return
        }
        val key = "live-caption:role:${cls.name}"
        if (!installedHooks.add(key)) return
        val methods = cls.declaredMethods.filter { method ->
            method.name == "getDefaultHoldersAsUser" &&
                !Modifier.isAbstract(method.modifiers) &&
                List::class.java.isAssignableFrom(method.returnType) &&
                method.parameterCount == 2
        }
        if (methods.isEmpty()) {
            installedHooks.remove(key)
            log("LiveCaption: Role#getDefaultHoldersAsUser not found")
            return
        }
        runCatching {
            XposedBridge.atomic {
                methods.forEach { method ->
                    XposedBridge.hookMethod(
                        method,
                        object : XC_MethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.throwable != null) return
                                val current = param.result as? List<*> ?: return
                                if (current.isNotEmpty()) return
                                if (!isLiveCaptionEnabled()) return
                                val name = runCatching {
                                    XposedHelpers.callMethod(param.thisObject, "getName") as? String
                                }.getOrNull()
                                if (name != CaptionPackages.ROLE_SYSTEM_AUDIO_INTELLIGENCE) return
                                val argContext = param.args.firstOrNull { it is Context } as? Context
                                val userId = param.args.firstNotNullOfOrNull { arg ->
                                    if (arg is Context) null else AssistantRuntime.extractUserId(arg)
                                } ?: 0
                                val resolved = resolveDefaultHolders(
                                    current = current,
                                    roleName = name,
                                    enabled = true,
                                    ready = isReadyForUser(userId, argContext),
                                )
                                if (resolved !== current) param.result = resolved
                            }
                        },
                    )
                }
            }
        }.onFailure {
            installedHooks.remove(key)
            log("LiveCaption: failed to hook Role#getDefaultHoldersAsUser", it)
        }
    }

    internal fun resolveDeviceHasConfigString(
        original: Boolean,
        argResId: Int,
        targetResId: Int,
        enabled: Boolean,
        ready: Boolean,
    ): Boolean = if (original) true else targetResId != 0 && argResId == targetResId && enabled && ready

    internal fun resolveServiceName(
        original: String?,
        fieldResId: Int,
        targetResId: Int,
        enabled: Boolean,
        ready: Boolean,
    ): String? {
        if (!original.isNullOrBlank()) return original
        return if (targetResId != 0 && fieldResId == targetResId && enabled && ready) {
            CaptionPackages.CAPTIONS_SERVICE
        } else {
            original
        }
    }

    internal fun resolveCaptionsPackageName(
        original: String?,
        enabled: Boolean,
        ready: Boolean,
    ): String? {
        if (!original.isNullOrBlank()) return original
        return if (enabled && ready) CaptionPackages.ASI else original
    }

    internal fun resolveDefaultHolders(
        current: List<*>,
        roleName: String?,
        enabled: Boolean,
        ready: Boolean,
    ): List<*> {
        if (current.isNotEmpty()) return current
        return if (roleName == CaptionPackages.ROLE_SYSTEM_AUDIO_INTELLIGENCE && enabled && ready) {
            arrayListOf(CaptionPackages.ASI)
        } else {
            current
        }
    }

    private fun isLiveCaptionEnabled(): Boolean = LspConfig.isEnabled(FeaturePolicy.LIVE_CAPTION)

    private fun isReadyForUser(userId: Int, fallbackContext: Context? = null): Boolean =
        checkReadyWithCache(userId) {
            val token = Binder.clearCallingIdentity()
            try {
                val context = contextForUser(userId, fallbackContext) ?: return@checkReadyWithCache null
                CaptionPackages.ready(context)
            } finally {
                Binder.restoreCallingIdentity(token)
            }
        }

    internal fun checkReadyWithCache(userId: Int, check: () -> Boolean?): Boolean {
        if (userId < 0) return false
        if (readyUsers.contains(userId)) return true
        if (checkingPackages.get() == true) return false
        checkingPackages.set(true)
        return try {
            val ready = check() == true
            if (ready) readyUsers.add(userId)
            ready
        } catch (_: Throwable) {
            false
        } finally {
            checkingPackages.remove()
        }
    }

    internal fun resetForTest() {
        readyUsers.clear()
        checkingPackages.remove()
    }

    private fun contextForUser(userId: Int, fallbackContext: Context?): Context? {
        val base = fallbackContext ?: AssistantRuntime.findSystemContext() ?: return null
        if (userId == 0) return base
        return runCatching {
            val handle = UserHandle::class.java.getMethod("of", Int::class.javaPrimitiveType)
                .invoke(null, userId)
            Context::class.java.getMethod("createContextAsUser", UserHandle::class.java, Int::class.javaPrimitiveType)
                .invoke(base, handle, 0) as? Context
        }.getOrNull()
    }
}

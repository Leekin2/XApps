// Derived from MiToverG422/ONextBox, commit 1ce6ad3559c9c6ba33f8d8179b1ede55198961e2. GPL-3.0. See LICENSE and NOTICE.txt.
package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.os.Process
import android.os.SystemClock
import io.github.leekin2.xgoogle.migration.compat.ModernHookRegistry
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Google hotword permission-check compatibility, without persistent grants or package changes, excluding MANAGE_ASSISTANT_AUDIO. */
internal object OkGoogleHotwordCompatibilityHooker {
    private const val TAG = "AssistantBridge-OkGoogle"
    private const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"
    private const val PERMISSION_GRANTED = 0

    private val hotwordPermissions = setOf(
        "android.permission.MANAGE_VOICE_KEYPHRASES",
        "android.permission.MANAGE_SOUND_TRIGGER",
        "android.permission.CAPTURE_AUDIO_HOTWORD",
        "android.permission.MANAGE_HOTWORD_DETECTION",
    )

    private const val UID_CACHE_TTL_MS = 60_000L
    private const val MAX_UID_CACHE_SIZE = 512

    private val identityMethods = setOf("getApplicationInfo", "getPackageInfo")
    private val permissionCheckMethods = setOf("checkPermission", "checkUidPermission")

    private val permissionManagerClasses = listOf(
        "com.android.server.pm.permission.PermissionManagerService",
        "com.android.server.pm.permission.PermissionManagerServiceImpl",
        "com.android.server.pm.permission.PermissionManagerService\$PermissionCheckerService",
    )
    private data class UidEntry(val isGoogle: Boolean, val expiresAtMs: Long)
    private sealed interface PackageNameAccessor {
        fun read(value: Any): String?
        data object None : PackageNameAccessor { override fun read(value: Any): String? = null }
        class Getter(private val method: Method) : PackageNameAccessor {
            override fun read(value: Any): String? = runCatching { method.invoke(value) as? String }.getOrNull()
        }
        class DirectField(private val field: Field) : PackageNameAccessor {
            override fun read(value: Any): String? = runCatching { field.get(value) as? String }.getOrNull()
        }
    }
    private val installedClasses = ConcurrentHashMap.newKeySet<String>()
    private val googleUidCache = ConcurrentHashMap<Int, UidEntry>()
    private val packageNameAccessors = ConcurrentHashMap<Class<*>, PackageNameAccessor>()
    private val loggedFirstPackageBypass = AtomicBoolean(false)
    private val loggedFirstUidBypass = AtomicBoolean(false)
    private val loggedIdentityPresentation = AtomicBoolean(false)

    @Volatile
    private var systemContext: Context? = null

    /** Called in system_server. Installed unconditionally and checked live per hotword permission. */
    fun hookSystemServer(classLoader: ClassLoader?) {
        var installedChecks = 0
        permissionManagerClasses.forEach { className ->
            val targetClass = ModernReflect.findClassIfExists(className, classLoader) ?: return@forEach
            val classKey = "${targetClass.name}@${System.identityHashCode(targetClass.classLoader)}"
            if (!installedClasses.add(classKey)) return@forEach

            targetClass.declaredMethods
                .asSequence()
                .filter(::isPermissionCheckMethod)
                .forEach { method ->
                    if (installPermissionCheckHook(classKey, method)) installedChecks++
                }
        }

        if (installedChecks > 0) {
            HookLog.i(
                TAG,
                "Installed $installedChecks precise hotword permission checks; " +
                    "MANAGE_ASSISTANT_AUDIO remains blocked",
            )
        } else {
            HookLog.w(TAG, "No supported permission-manager check was found")
        }
    }

    /** Google-process view of its own FLAG_SYSTEM bit, without changing package-manager state. */
    fun hookGoogleApp(classLoader: ClassLoader?) {
        val packageManagerClass = ModernReflect.findClassIfExists(
            "android.app.ApplicationPackageManager",
            classLoader,
        ) ?: return
        val classKey = "${packageManagerClass.name}@${System.identityHashCode(packageManagerClass.classLoader)}"
        if (!installedClasses.add(classKey)) return

        var installedChecks = 0
        packageManagerClass.declaredMethods
            .asSequence()
            .filter { method ->
                method.name in identityMethods &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.firstOrNull() == String::class.java &&
                    (ApplicationInfo::class.java.isAssignableFrom(method.returnType) ||
                        PackageInfo::class.java.isAssignableFrom(method.returnType))
            }
            .forEach { method ->
                val key = "ok-google-identity:$classKey:${method.toGenericString()}"
                val installed = runCatching {
                    ModernHookRegistry.installCompat(
                        key = key,
                        executable = method,
                        callback = object : ModernMethodHook() {
                            override fun afterHookedMethod(param: MethodHookParam) {
                                if (param.args.firstOrNull() != GOOGLE_APP_PACKAGE) return
                                if (!isHotwordEnabled()) return
                                when (val result = param.result) {
                                    is ApplicationInfo -> result.flags = result.flags or ApplicationInfo.FLAG_SYSTEM
                                    is PackageInfo -> result.applicationInfo?.let { info ->
                                        info.flags = info.flags or ApplicationInfo.FLAG_SYSTEM
                                    }
                                    else -> return
                                }
                                if (loggedIdentityPresentation.compareAndSet(false, true)) {
                                    HookLog.i(TAG, "Presented system-app identity only to Google App self-check")
                                }
                            }
                        },
                    )
                }.onFailure {
                    HookLog.w(TAG, "Failed to install Google App identity compatibility", it)
                }.isSuccess
                if (installed) installedChecks++
            }

        if (installedChecks == 0) {
            HookLog.w(TAG, "Google App package-manager identity methods were not found")
        }
    }

    private fun isPermissionCheckMethod(method: Method): Boolean {
        if (Modifier.isAbstract(method.modifiers)) return false
        if (method.returnType != Int::class.javaPrimitiveType) return false
        if (method.name !in permissionCheckMethods) return false
        return method.parameterTypes.any { it == String::class.java }
    }

    private fun installPermissionCheckHook(classKey: String, method: Method): Boolean {
        val key = "ok-google-permission:$classKey:${method.toGenericString()}"
        val checkUid = method.name == "checkUidPermission"
        return runCatching {
            ModernHookRegistry.installInterceptor(
                key = key,
                executable = method,
                callback = { chain ->
                    val permission = try {
                        permissionToBypass(chain.args, chain.thisObject, checkUid)
                    } catch (error: Throwable) {
                        HookLog.w(TAG, "Hotword permission callback failed", error)
                        null
                    }
                    if (permission != null) PERMISSION_GRANTED else chain.proceed()
                },
            )
            true
        }.onFailure {
            HookLog.w(TAG, "Failed to hook ${method.declaringClass.name}#${method.name}", it)
        }.getOrDefault(false)
    }

    private fun permissionToBypass(args: List<Any?>, owner: Any?, checkUid: Boolean): String? {
        var permission: String? = null
        for (index in args.indices) {
            val argument = args[index]
            if (argument is String && argument in hotwordPermissions) {
                permission = argument
                break
            }
        }
        // Most system permission checks are unrelated; avoid copies and identity lookups.
        if (permission == null) return null
        if (!isHotwordEnabled()) return null
        rememberSystemContext(owner)
        for (index in args.indices) {
            val argument = args[index]
            if (argument == GOOGLE_APP_PACKAGE) {
                logFirstPackageBypass(permission)
                return permission
            }
        }
        for (index in args.indices) {
            val argument = args[index]
            if (argument != null && argument !is String && argument !is Int &&
                hasGooglePackageName(argument)) {
                logFirstPackageBypass(permission)
                return permission
            }
        }
        if (checkUid) {
            for (index in args.indices) {
                val argument = args[index]
                if (argument is Int && isGoogleUid(argument)) {
                    logFirstUidBypass(permission)
                    return permission
                }
            }
        }
        return null
    }

    private fun logFirstPackageBypass(permission: String) {
        if (loggedFirstPackageBypass.compareAndSet(false, true)) {
            HookLog.i(TAG, "Active: allowed verified Google hotword check $permission")
        }
    }

    private fun logFirstUidBypass(permission: String) {
        if (loggedFirstUidBypass.compareAndSet(false, true)) {
            HookLog.i(TAG, "Active: allowed verified Google hotword UID check $permission")
        }
    }

    private fun rememberSystemContext(owner: Any?) {
        if (systemContext != null || owner == null) return
        var current: Class<*>? = owner.javaClass
        while (current != null) {
            val context = runCatching {
                current.getDeclaredField("mContext").also { it.isAccessible = true }.get(owner)
            }.getOrNull() as? Context
            if (context != null) {
                systemContext = context.applicationContext ?: context
                return
            }
            current = current.superclass
        }
    }

    private fun isGoogleUid(uid: Int): Boolean {
        if (uid < Process.FIRST_APPLICATION_UID) return false
        val now = SystemClock.elapsedRealtime()
        googleUidCache[uid]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.isGoogle
        }
        // An unavailable boot-time context or unresolved package list must not be negatively cached.
        val context = systemContext ?: AssistantRuntime.findSystemContext() ?: return false
        val packages = runCatching { context.packageManager.getPackagesForUid(uid) }.getOrNull() ?: return false
        val matches = packages.contains(GOOGLE_APP_PACKAGE)
        if (googleUidCache.size >= MAX_UID_CACHE_SIZE) googleUidCache.clear()
        googleUidCache[uid] = UidEntry(matches, now + UID_CACHE_TTL_MS)
        return matches
    }

    private fun hasGooglePackageName(value: Any?): Boolean {
        if (value == null || value is String) return false
        val accessor = packageNameAccessors.computeIfAbsent(value.javaClass, ::resolvePackageNameAccessor)
        return accessor.read(value) == GOOGLE_APP_PACKAGE
    }

    private fun resolvePackageNameAccessor(cls: Class<*>): PackageNameAccessor {
        runCatching {
            cls.methods.firstOrNull { it.name == "getPackageName" && it.parameterCount == 0 }
        }.getOrNull()?.let { method ->
            runCatching { method.isAccessible = true }
            return PackageNameAccessor.Getter(method)
        }
        var current: Class<*>? = cls
        while (current != null) {
            runCatching { current.getDeclaredField("packageName") }.getOrNull()?.let { field ->
                if (field.type == String::class.java) {
                    runCatching { field.isAccessible = true }
                    return PackageNameAccessor.DirectField(field)
                }
            }
            current = current.superclass
        }
        return PackageNameAccessor.None
    }

    private fun isHotwordEnabled(): Boolean = runCatching {
        LspConfig.isOkGoogleHotwordCompatibilityEnabledXposed()
    }.getOrDefault(false)
}


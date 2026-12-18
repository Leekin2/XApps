// Derived from MiToverG422/ONextBox, commit 1ce6ad3559c9c6ba33f8d8179b1ede55198961e2. GPL-3.0. See LICENSE and NOTICE.txt.
package io.github.leekin2.xgoogle.migration

import android.content.Context
import android.content.pm.ApplicationInfo
import android.content.pm.PackageInfo
import android.content.pm.PackageManager
import android.os.Binder
import android.os.Process
import android.os.SystemClock
import io.github.leekin2.xgoogle.migration.compat.ModernHookRegistry
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Collections
import java.util.IdentityHashMap
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.atomic.AtomicBoolean

/** Google hotword permission-check compatibility, without persistent grants or package changes, excluding MANAGE_ASSISTANT_AUDIO. */
internal object OkGoogleHotwordCompatibilityHooker {
    private const val TAG = "AssistantBridge-OkGoogle"
    private const val GOOGLE_APP_PACKAGE = "com.google.android.googlequicksearchbox"
    private const val ATTRIBUTION_SOURCE_CLASS = "android.content.AttributionSource"
    private const val ATTRIBUTION_SOURCE_STATE_CLASS = "android.content.AttributionSourceState"
    private const val PERMISSION_GRANTED = 0
    private const val AUDIOSERVER_UID = 1041
    private const val FIRST_ISOLATED_APP_ID = 90_000
    private const val LAST_ISOLATED_APP_ID = 99_999
    private const val PER_USER_RANGE = 100_000
    private const val MAX_ATTRIBUTION_CHAIN_DEPTH = 16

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
        "com.android.server.pm.permission.PermissionManagerService\$PermissionManagerServiceInternalImpl",
        "com.android.server.pm.permission.PermissionManagerServiceImpl",
        "com.android.server.pm.permission.PermissionManagerService\$PermissionCheckerService",
        "com.android.server.permission.access.permission.PermissionService",
    )
    private data class UidEntry(val isGoogle: Boolean, val expiresAtMs: Long)
    private sealed interface PermissionCheckBinding {
        data class UidCheck(val permissionIndex: Int, val uidIndex: Int) : PermissionCheckBinding
        data class AttributionCheck(val permissionIndex: Int, val attributionIndex: Int) : PermissionCheckBinding
        data class PackageCheck(val firstStringIndex: Int, val secondStringIndex: Int, val userIdIndex: Int) : PermissionCheckBinding
    }
    private data class AttributionAccessors(
        val asStateMethod: Method?,
        val uidGetter: Method?,
        val uidField: Field?,
        val packageGetter: Method?,
        val packageField: Field?,
        val nextGetter: Method?,
        val nextField: Field?,
    ) {
        fun unwrap(value: Any): Any = asStateMethod?.let { method ->
            runCatching { method.invoke(value) }.getOrNull()
        } ?: value

        fun readUid(value: Any): Int? {
            uidGetter?.let { method ->
                (runCatching { method.invoke(value) }.getOrNull() as? Int)?.let { return it }
            }
            uidField?.let { field ->
                (runCatching { field.get(value) }.getOrNull() as? Int)?.let { return it }
            }
            return null
        }

        fun readPackageName(value: Any): String? {
            packageGetter?.let { method ->
                runCatching { method.invoke(value) as? String }.getOrNull()?.let { return it }
            }
            packageField?.let { field ->
                runCatching { field.get(value) as? String }.getOrNull()?.let { return it }
            }
            return null
        }

        fun readNext(value: Any): Any? {
            nextGetter?.let { method ->
                runCatching { method.invoke(value) }.getOrNull()?.let { return it }
            }
            nextField?.let { field ->
                runCatching { field.get(value) }.getOrNull()?.let { return it }
            }
            return null
        }
    }
    private val installedClasses = ConcurrentHashMap.newKeySet<String>()
    private val googleUidCache = ConcurrentHashMap<Int, UidEntry>()
    private val attributionAccessors = object : ClassValue<AttributionAccessors>() {
        override fun computeValue(type: Class<*>): AttributionAccessors = resolveAttributionAccessors(type)
    }
    private val getPackageUidAsUserMethod: Method? by lazy {
        runCatching {
            PackageManager::class.java.getMethod("getPackageUidAsUser", String::class.java, Int::class.javaPrimitiveType)
        }.getOrNull()
    }
    private val loggedFirstPackageBypass = AtomicBoolean(false)
    private val loggedFirstUidBypass = AtomicBoolean(false)
    private val loggedIdentityPresentation = AtomicBoolean(false)
    private val inPermissionLookup = ThreadLocal<Boolean>()

    @Volatile
    private var systemContext: Context? = null

    /** Called in system_server. Installed unconditionally and checked live per hotword permission. */
    fun hookSystemServer(classLoader: ClassLoader?) {
        var installedChecks = 0
        permissionManagerClasses.forEach { className ->
            val targetClass = ModernReflect.findClassIfExists(className, classLoader) ?: return@forEach
            val classKey = "${targetClass.name}@${System.identityHashCode(targetClass.classLoader)}"
            if (!installedClasses.add(classKey)) return@forEach

            var classInstalled = 0
            targetClass.declaredMethods
                .asSequence()
                .mapNotNull { method -> resolveBinding(method)?.let { binding -> method to binding } }
                .forEach { (method, binding) ->
                    if (installPermissionCheckHook(classKey, method, binding)) {
                        classInstalled++
                        installedChecks++
                    }
                }
            if (classInstalled == 0) installedClasses.remove(classKey)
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
                                if (param.throwable != null) return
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
            installedClasses.remove(classKey)
            HookLog.w(TAG, "Google App package-manager identity methods were not found")
        }
    }

    private fun resolveBinding(method: Method): PermissionCheckBinding? {
        if (Modifier.isAbstract(method.modifiers)) return null
        if (method.returnType != Int::class.javaPrimitiveType) return null
        if (method.name !in permissionCheckMethods) return null
        val params = method.parameterTypes

        // AttributionSource / AttributionSourceState checks (e.g. PermissionCheckerService.checkPermission).
        val attrIndex = params.indexOfFirst {
            it.name == ATTRIBUTION_SOURCE_STATE_CLASS || it.name == ATTRIBUTION_SOURCE_CLASS
        }
        if (attrIndex >= 0) {
            val permIndex = if (attrIndex > 0 && params[attrIndex - 1] == String::class.java) {
                attrIndex - 1
            } else {
                params.indexOfFirst { it == String::class.java }
            }
            if (permIndex < 0) return null
            return PermissionCheckBinding.AttributionCheck(permIndex, attrIndex)
        }

        if (method.name == "checkUidPermission") {
            return when {
                params.size >= 2 && params[0] == String::class.java && params[1] == Int::class.javaPrimitiveType ->
                    PermissionCheckBinding.UidCheck(permissionIndex = 0, uidIndex = 1)
                params.size >= 2 && params[0] == Int::class.javaPrimitiveType && params[1] == String::class.java ->
                    PermissionCheckBinding.UidCheck(permissionIndex = 1, uidIndex = 0)
                else -> null
            }
        }

        // checkPermission overloads:
        // - PermissionManagerService(Impl): (String packageName, String permissionName, [String deviceId,] int userId)
        // - Legacy/alternate overloads: (String permissionName, String packageName, ...) or (String perm, int pid, int uid)
        if (method.name == "checkPermission") {
            if (params.size >= 2 && params[0] == String::class.java && params[1] == String::class.java) {
                val userIdIndex = (2 until params.size).lastOrNull { params[it] == Int::class.javaPrimitiveType } ?: -1
                return PermissionCheckBinding.PackageCheck(
                    firstStringIndex = 0,
                    secondStringIndex = 1,
                    userIdIndex = userIdIndex,
                )
            }
            if (params.size == 3 &&
                params[0] == String::class.java &&
                params[1] == Int::class.javaPrimitiveType &&
                params[2] == Int::class.javaPrimitiveType
            ) {
                return PermissionCheckBinding.UidCheck(permissionIndex = 0, uidIndex = 2)
            }
        }
        return null
    }

    private fun installPermissionCheckHook(
        classKey: String,
        method: Method,
        binding: PermissionCheckBinding,
    ): Boolean {
        val key = "ok-google-permission:$classKey:${method.toGenericString()}"
        return runCatching {
            ModernHookRegistry.installInterceptor(
                key = key,
                executable = method,
                callback = { chain ->
                    val permission = try {
                        permissionToBypass(chain.args, chain.thisObject, binding)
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

    private fun permissionToBypass(
        args: List<Any?>,
        owner: Any?,
        binding: PermissionCheckBinding,
    ): String? {
        return when (binding) {
            is PermissionCheckBinding.UidCheck -> {
                val permission = args.getOrNull(binding.permissionIndex) as? String ?: return null
                // Most system permission checks are unrelated; avoid copies and identity lookups.
                if (permission !in hotwordPermissions) return null
                if (!isHotwordEnabled()) return null
                withLookupGuard {
                    rememberSystemContext(owner)
                    val uid = args.getOrNull(binding.uidIndex) as? Int ?: return@withLookupGuard null
                    if (!isGoogleUid(uid)) return@withLookupGuard null
                    logFirstUidBypass(permission)
                    permission
                }
            }
            is PermissionCheckBinding.AttributionCheck -> {
                val permission = args.getOrNull(binding.permissionIndex) as? String ?: return null
                if (permission !in hotwordPermissions) return null
                if (!isHotwordEnabled()) return null
                withLookupGuard {
                    rememberSystemContext(owner)
                    val attribution = args.getOrNull(binding.attributionIndex) ?: return@withLookupGuard null
                    if (!verifyAttributionChain(attribution)) return@withLookupGuard null
                    logFirstPackageBypass(permission)
                    permission
                }
            }
            is PermissionCheckBinding.PackageCheck -> {
                val first = args.getOrNull(binding.firstStringIndex) as? String ?: return null
                val second = args.getOrNull(binding.secondStringIndex) as? String ?: return null
                val permission = when {
                    first == GOOGLE_APP_PACKAGE && second in hotwordPermissions -> second
                    second == GOOGLE_APP_PACKAGE && first in hotwordPermissions -> first
                    else -> return null
                }
                if (!isHotwordEnabled()) return null
                withLookupGuard {
                    rememberSystemContext(owner)
                    val userId = if (binding.userIdIndex >= 0) args.getOrNull(binding.userIdIndex) as? Int else null
                    val resolvedUid = resolvePackageUid(GOOGLE_APP_PACKAGE, userId) ?: return@withLookupGuard null
                    if (!isGoogleUid(resolvedUid)) return@withLookupGuard null
                    logFirstPackageBypass(permission)
                    permission
                }
            }
        }
    }

    private inline fun <T> withLookupGuard(block: () -> T?): T? {
        if (inPermissionLookup.get() == true) return null
        inPermissionLookup.set(true)
        return try {
            block()
        } finally {
            inPermissionLookup.remove()
        }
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
        if (systemContext != null) return
        AssistantRuntime.systemContext?.let {
            systemContext = it.applicationContext ?: it
            return
        }
        if (owner == null) return
        AssistantRuntime.findContext(owner)?.let { context ->
            systemContext = context.applicationContext ?: context
        }
    }

    private fun isTrustedIntermediaryUid(uid: Int): Boolean {
        if (uid < 0) return false
        val appId = uid % PER_USER_RANGE
        return appId == Process.SYSTEM_UID || appId == Process.ROOT_UID || appId == AUDIOSERVER_UID
    }

    private fun isIsolatedUid(uid: Int): Boolean {
        if (uid < 0) return false
        val appId = uid % PER_USER_RANGE
        return appId in FIRST_ISOLATED_APP_ID..LAST_ISOLATED_APP_ID
    }

    private fun isGoogleUid(uid: Int): Boolean {
        if (uid < 0) return false
        val appId = uid % PER_USER_RANGE
        if (appId < Process.FIRST_APPLICATION_UID || appId > Process.LAST_APPLICATION_UID) return false
        val now = SystemClock.elapsedRealtime()
        googleUidCache[uid]?.let { entry ->
            if (now < entry.expiresAtMs) return entry.isGoogle
        }
        // An unavailable boot-time context or unresolved package list must not be negatively cached.
        val context = systemContext ?: AssistantRuntime.findSystemContext() ?: return false
        val token = Binder.clearCallingIdentity()
        val packages = try {
            runCatching { context.packageManager.getPackagesForUid(uid) }.getOrNull()
        } finally {
            Binder.restoreCallingIdentity(token)
        } ?: return false
        val matches = packages.contains(GOOGLE_APP_PACKAGE)
        if (googleUidCache.size >= MAX_UID_CACHE_SIZE) googleUidCache.clear()
        googleUidCache[uid] = UidEntry(matches, now + UID_CACHE_TTL_MS)
        return matches
    }

    private fun resolvePackageUid(packageName: String, userId: Int?): Int? {
        val context = systemContext ?: AssistantRuntime.findSystemContext() ?: return null
        val pm = context.packageManager
        val token = Binder.clearCallingIdentity()
        return try {
            if (userId != null && userId >= 0) {
                val asUser = runCatching {
                    getPackageUidAsUserMethod?.invoke(pm, packageName, userId) as? Int
                }.getOrNull()
                when {
                    asUser != null && asUser >= 0 -> asUser
                    userId == 0 -> runCatching { pm.getPackageUid(packageName, 0) }.getOrNull()
                    else -> null
                }
            } else {
                runCatching { pm.getPackageUid(packageName, 0) }.getOrNull()
            }
        } finally {
            Binder.restoreCallingIdentity(token)
        }
    }

    /**
     * Verifies an AttributionSource or AttributionSourceState chain: at least one link must be a
     * verified Google UID, and every link in the entire `next` chain must be either Google UID or
     * SYSTEM_UID / ROOT_UID (never an untrusted 3rd-party app).
     */
    private fun verifyAttributionChain(root: Any): Boolean {
        val queue = ArrayDeque<Any>()
        val visited = Collections.newSetFromMap(IdentityHashMap<Any, Boolean>())
        queue.addLast(root)
        var hasGoogle = false
        var steps = 0
        while (queue.isNotEmpty()) {
            if (++steps > MAX_ATTRIBUTION_CHAIN_DEPTH) return false
            val raw = queue.removeFirst()
            val rawAccessors = attributionAccessors.get(raw.javaClass)
            val node = rawAccessors.unwrap(raw)
            if (!visited.add(node)) return false
            val accessors = if (node === raw) {
                rawAccessors
            } else {
                attributionAccessors.get(node.javaClass)
            }
            val uid = accessors.readUid(node) ?: return false
            if (uid < 0) return false
            val pkg = accessors.readPackageName(node)
            when {
                isGoogleUid(uid) -> {
                    if (pkg != null && pkg != GOOGLE_APP_PACKAGE) return false
                    hasGoogle = true
                }
                isTrustedIntermediaryUid(uid) -> Unit
                isIsolatedUid(uid) && (pkg == null || pkg == GOOGLE_APP_PACKAGE) -> Unit
                else -> return false
            }
            when (val next = accessors.readNext(node)) {
                null -> Unit
                is Array<*> -> {
                    for (item in next) {
                        if (item != null) queue.addLast(item)
                    }
                }
                is Iterable<*> -> {
                    for (item in next) {
                        if (item != null) queue.addLast(item)
                    }
                }
                else -> queue.addLast(next)
            }
        }
        return hasGoogle
    }

    private fun resolveAttributionAccessors(cls: Class<*>): AttributionAccessors {
        val asState = runCatching {
            cls.methods.firstOrNull { it.name == "asState" && it.parameterCount == 0 }?.apply { isAccessible = true }
        }.getOrNull()
        val uidGetter = runCatching {
            cls.methods.firstOrNull {
                it.name == "getUid" && it.parameterCount == 0 && it.returnType == Int::class.javaPrimitiveType
            }?.apply { isAccessible = true }
        }.getOrNull()
        val uidField = findField(cls, "uid", Int::class.javaPrimitiveType)
        val pkgGetter = runCatching {
            cls.methods.firstOrNull {
                it.name == "getPackageName" && it.parameterCount == 0 && it.returnType == String::class.java
            }?.apply { isAccessible = true }
        }.getOrNull()
        val pkgField = findField(cls, "packageName", String::class.java)
        val nextGetter = runCatching {
            cls.methods.firstOrNull { it.name == "getNext" && it.parameterCount == 0 }?.apply { isAccessible = true }
        }.getOrNull()
        val nextField = findField(cls, "next", null)
        return AttributionAccessors(asState, uidGetter, uidField, pkgGetter, pkgField, nextGetter, nextField)
    }

    private fun findField(cls: Class<*>, name: String, expectedType: Class<*>?): Field? {
        var current: Class<*>? = cls
        while (current != null) {
            runCatching { current.getDeclaredField(name) }.getOrNull()?.let { field ->
                if (expectedType == null || field.type == expectedType) {
                    try { field.isAccessible = true } catch (_: Throwable) {}
                    return field
                }
            }
            current = current.superclass
        }
        return null
    }

    private fun isHotwordEnabled(): Boolean = runCatching {
        LspConfig.isOkGoogleHotwordCompatibilityEnabledXposed()
    }.getOrDefault(false)
}


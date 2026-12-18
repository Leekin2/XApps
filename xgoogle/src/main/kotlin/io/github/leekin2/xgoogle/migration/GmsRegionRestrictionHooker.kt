// Adapted from MiToverG422/ONextBox; GPL-3.0.
package io.github.leekin2.xgoogle.migration

import android.content.pm.FeatureInfo
import android.util.ArrayMap
import io.github.leekin2.xgoogle.migration.compat.ModernHookBridge
import io.github.leekin2.xgoogle.migration.compat.ModernHookRegistry
import io.github.leekin2.xgoogle.migration.compat.ModernMethodHook
import io.github.leekin2.xgoogle.migration.compat.ModernReflect
import java.lang.reflect.Array as ReflectArray
import java.lang.reflect.Constructor
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/** PackageManager view of CN-GMS feature declarations, without modifying system partitions. */
internal object GmsRegionRestrictionHooker {
    private const val TAG = "ONextBox-GmsRegion"
    private const val CLASS_SYSTEM_CONFIG = "com.android.server.SystemConfig"
    private const val CLASS_PACKAGE_MANAGER_SERVICE = "com.android.server.pm.PackageManagerService"
    private const val CLASS_IPACKAGE_MANAGER_IMPL =
        "com.android.server.pm.PackageManagerService\$IPackageManagerImpl"
    private const val CLASS_COMPUTER_ENGINE = "com.android.server.pm.ComputerEngine"
    private const val METHOD_HAS_SYSTEM_FEATURE = "hasSystemFeature"
    private const val METHOD_GET_SYSTEM_AVAILABLE_FEATURES = "getSystemAvailableFeatures"
    private const val METHOD_GET_AVAILABLE_FEATURES = "getAvailableFeatures"

    /** Exact feature names removed by unlock-cn-gms; do not broaden this list. */
    private val blockedFeatures = setOf(
        "cn.google.services",
        "com.google.android.feature.services_updater",
    )
    private val parceledListSliceGetList: Method? by lazy {
        runCatching { Class.forName("android.content.pm.ParceledListSlice").getMethod("getList") }.getOrNull()
    }
    private val parceledListSliceCtor: Constructor<*>? by lazy {
        runCatching { Class.forName("android.content.pm.ParceledListSlice").getConstructor(List::class.java) }.getOrNull()
    }

    fun hook(classLoader: ClassLoader?): Boolean {
        val enabledAtStart = runCatching {
            LspConfig.isGmsRegionRestrictionBypassEnabledXposed()
        }.getOrDefault(false)
        if (!enabledAtStart) return false

        var hookedMethods = 0
        hookedMethods += hookSystemConfig(classLoader)
        hookedMethods += hookPackageManager(classLoader)

        if (hookedMethods == 0) {
            HookLog.w(TAG, "No compatible PackageManager target found; CN-GMS bypass was not applied")
        } else {
            HookLog.i(TAG, "CN-GMS features masked through $hookedMethods system hook(s)")
        }
        return hookedMethods > 0
    }

    @Suppress("UNCHECKED_CAST")
    private fun hookSystemConfig(classLoader: ClassLoader?): Int {
        val targetClass = findClass(CLASS_SYSTEM_CONFIG, classLoader) ?: return 0
        return targetClass.declaredMethods
            .asSequence()
            .filter { method ->
                method.name == METHOD_GET_AVAILABLE_FEATURES && method.parameterCount == 0
            }
            .count { method ->
                ModernHookBridge.deoptimize(method)
                install(method) { param ->
                    if (param.throwable != null) return@install
                    // SystemConfig.mAvailableFeatures is a shared ArrayMap read concurrently across
                    // system_server threads. Return a filtered copy instead of mutating in place.
                    val map = param.result as? Map<Any?, Any?> ?: return@install
                    when {
                        map is ArrayMap<*, *> -> {
                            val snapshot = synchronized(map) {
                                if (blockedFeatures.none(map::containsKey)) return@install
                                ArrayMap<Any?, Any?>(map.size).also { copy ->
                                    for (i in 0 until map.size) {
                                        val key = map.keyAt(i)
                                        if (key !in blockedFeatures) {
                                            copy[key] = map.valueAt(i)
                                        }
                                    }
                                }
                            }
                            param.result = snapshot
                        }
                        method.returnType.isAssignableFrom(LinkedHashMap::class.java) -> {
                            val snapshot = synchronized(map) {
                                if (blockedFeatures.none(map::containsKey)) return@install
                                LinkedHashMap<Any?, Any?>(map.size).also { copy ->
                                    for ((key, value) in map) {
                                        if (key !in blockedFeatures) copy[key] = value
                                    }
                                }
                            }
                            param.result = snapshot
                        }
                        map is MutableMap<*, *> -> {
                            try {
                                synchronized(map) {
                                    if (blockedFeatures.none(map::containsKey)) return@install
                                    val mutable = map as MutableMap<Any?, Any?>
                                    blockedFeatures.forEach(mutable::remove)
                                }
                            } catch (_: Throwable) {}
                        }
                    }
                }
            }
    }

    private fun hookPackageManager(classLoader: ClassLoader?): Int {
        // Primary path (Android 14-17): PackageManagerService + IPackageManagerImpl.
        val primaryHooked = listOf(CLASS_PACKAGE_MANAGER_SERVICE, CLASS_IPACKAGE_MANAGER_IMPL)
            .sumOf { className -> hookFeatureClass(findClass(className, classLoader)) }
        // Optional legacy path (Android 14-16): ComputerEngine no longer declares feature query methods
        // on Android 17 (SDK 37), so skip quietly without errors when absent or empty.
        val computerHooked = hookFeatureClass(findClass(CLASS_COMPUTER_ENGINE, classLoader))
        return primaryHooked + computerHooked
    }

    private fun hookFeatureClass(targetClass: Class<*>?): Int {
        if (targetClass == null) return 0
        val hasFeatureMethods = findHasSystemFeatureMethods(targetClass)
        val availableMethods = findAvailableFeaturesMethods(targetClass)
        if (hasFeatureMethods.isEmpty() && availableMethods.isEmpty()) return 0
        return hookHasSystemFeature(hasFeatureMethods) + hookAvailableFeatures(availableMethods)
    }

    internal fun findHasSystemFeatureMethods(targetClass: Class<*>): List<Method> {
        val methods = runCatching { targetClass.declaredMethods }.getOrDefault(emptyArray())
        return methods.filter { method ->
            method.name == METHOD_HAS_SYSTEM_FEATURE &&
                !Modifier.isAbstract(method.modifiers) &&
                method.parameterTypes.firstOrNull() == String::class.java &&
                (method.returnType == Boolean::class.javaPrimitiveType ||
                    method.returnType == Boolean::class.javaObjectType)
        }
    }

    internal fun findAvailableFeaturesMethods(targetClass: Class<*>): List<Method> {
        val methods = runCatching { targetClass.declaredMethods }.getOrDefault(emptyArray())
        return methods.filter { method ->
            method.name == METHOD_GET_SYSTEM_AVAILABLE_FEATURES &&
                !Modifier.isAbstract(method.modifiers) &&
                method.parameterCount == 0
        }
    }

    private fun hookHasSystemFeature(methods: List<Method>): Int {
        return methods.count { method ->
            installBefore(method) { param ->
                val featureName = param.args.firstOrNull() as? String ?: return@installBefore
                if (featureName in blockedFeatures) {
                    param.result = false
                }
            }
        }
    }

    private fun hookAvailableFeatures(methods: List<Method>): Int {
        return methods.count { method ->
            install(method) { param ->
                if (param.throwable != null) return@install
                val original = param.result ?: return@install
                val filtered = filterFeatureResult(original)
                if (filtered !== original) param.result = filtered
            }
        }
    }

    private fun installBefore(method: Method, before: (ModernMethodHook.MethodHookParam) -> Unit): Boolean {
        val key = "gms-region:${method.declaringClass.name}:${method.toGenericString()}"
        return runCatching {
            ModernHookRegistry.installCompat(
                key = key,
                executable = method,
                callback = object : ModernMethodHook() {
                    override fun beforeHookedMethod(param: MethodHookParam) = before(param)
                },
            )
        }.isSuccess
    }

    private fun install(method: Method, after: (ModernMethodHook.MethodHookParam) -> Unit): Boolean {
        val key = "gms-region:${method.declaringClass.name}:${method.toGenericString()}"
        return runCatching {
            ModernHookRegistry.installCompat(
                key = key,
                executable = method,
                callback = object : ModernMethodHook() {
                    override fun afterHookedMethod(param: MethodHookParam) = after(param)
                },
            )
        }.isSuccess
    }

    internal fun filterFeatureResult(value: Any?): Any? {
        if (value == null) return null
        if (value is kotlin.Array<*>) {
            if (value.none(::isBlockedFeature)) return value
            val retained = value.filterNot(::isBlockedFeature)
            val componentType = value.javaClass.componentType ?: return value
            val copy = ReflectArray.newInstance(componentType, retained.size)
            retained.forEachIndexed { index, feature -> ReflectArray.set(copy, index, feature) }
            return copy
        }
        if (value is List<*>) {
            if (value.none(::isBlockedFeature)) return value
            return value.filterNot(::isBlockedFeature)
        }
        if (value.javaClass.name == "android.content.pm.ParceledListSlice") {
            val getList = parceledListSliceGetList ?: return value
            val ctor = parceledListSliceCtor ?: return value
            val list = runCatching { getList.invoke(value) as? List<*> }.getOrNull() ?: return value
            if (list.none(::isBlockedFeature)) return value
            val retained = list.filterNot(::isBlockedFeature)
            return runCatching { ctor.newInstance(retained) }.getOrDefault(value)
        }
        return value
    }

    private fun isBlockedFeature(value: Any?): Boolean =
        (value as? FeatureInfo)?.name in blockedFeatures

    private fun findClass(className: String, classLoader: ClassLoader?): Class<*>? {
        listOf(classLoader, null, ClassLoader.getSystemClassLoader())
            .distinct()
            .forEach { loader ->
                ModernReflect.findClassIfExists(className, loader)?.let { return it }
            }
        return null
    }
}


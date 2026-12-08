// Adapted from MiToverG422/ONextBox; GPL-3.0.
package io.github.leekin2.xgoogle.migration

import android.content.pm.FeatureInfo
import android.util.ArrayMap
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
                install(method) { param ->
                    // SystemConfig.mAvailableFeatures is a shared ArrayMap read concurrently across
                    // system_server threads. Return a filtered copy instead of mutating in place.
                    val map = param.result as? Map<Any?, Any?> ?: return@install
                    if (blockedFeatures.none(map::containsKey)) return@install
                    when {
                        map is ArrayMap<*, *> -> {
                            val filtered = ArrayMap<Any?, Any?>(map.size)
                            for (i in 0 until map.size) {
                                val key = map.keyAt(i)
                                if (key !in blockedFeatures) {
                                    filtered[key] = map.valueAt(i)
                                }
                            }
                            param.result = filtered
                        }
                        method.returnType.isAssignableFrom(LinkedHashMap::class.java) -> {
                            val filtered = LinkedHashMap<Any?, Any?>(map.size)
                            for ((key, value) in map) {
                                if (key !in blockedFeatures) filtered[key] = value
                            }
                            param.result = filtered
                        }
                        map is MutableMap<*, *> -> {
                            synchronized(map) {
                                val mutable = map as MutableMap<Any?, Any?>
                                blockedFeatures.forEach(mutable::remove)
                            }
                        }
                    }
                }
            }
    }

    private fun hookPackageManager(classLoader: ClassLoader?): Int {
        return listOf(CLASS_PACKAGE_MANAGER_SERVICE, CLASS_IPACKAGE_MANAGER_IMPL)
            .sumOf { className ->
                val targetClass = findClass(className, classLoader) ?: return@sumOf 0
                hookHasSystemFeature(targetClass) + hookAvailableFeatures(targetClass)
            }
    }

    private fun hookHasSystemFeature(targetClass: Class<*>): Int {
        return targetClass.declaredMethods
            .asSequence()
            .filter { method ->
                method.name == METHOD_HAS_SYSTEM_FEATURE &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterTypes.firstOrNull() == String::class.java &&
                    (method.returnType == Boolean::class.javaPrimitiveType ||
                        method.returnType == Boolean::class.javaObjectType)
            }
            .count { method ->
                installBefore(method) { param ->
                    val featureName = param.args.firstOrNull() as? String ?: return@installBefore
                    if (featureName in blockedFeatures) {
                        param.result = false
                    }
                }
            }
    }

    private fun hookAvailableFeatures(targetClass: Class<*>): Int {
        return targetClass.declaredMethods
            .asSequence()
            .filter { method ->
                method.name == METHOD_GET_SYSTEM_AVAILABLE_FEATURES &&
                    !Modifier.isAbstract(method.modifiers) &&
                    method.parameterCount == 0
            }
            .count { method ->
                install(method) { param ->
                    param.result = filterFeatureResult(param.result)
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

    private fun filterFeatureResult(value: Any?): Any? {
        if (value == null) return null
        if (value is kotlin.Array<*>) {
            if (value.none(::isBlockedFeature)) return value
            val retained = value.filterNot(::isBlockedFeature)
            val componentType = value.javaClass.componentType ?: return value
            val copy = ReflectArray.newInstance(componentType, retained.size)
            retained.forEachIndexed { index, feature -> ReflectArray.set(copy, index, feature) }
            return copy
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


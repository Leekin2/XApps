// Derived from MiToverG422/ONextBox, commit 1ce6ad3559c9c6ba33f8d8179b1ede55198961e2. GPL-3.0. See LICENSE and NOTICE.txt.
package io.github.leekin2.xgoogle.migration.compat

import io.github.libxposed.api.XposedInterface
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.concurrent.ConcurrentHashMap

/** Reflection helpers required by ONextBox hook targets, with no legacy API dependency. */
internal object ModernReflect {
    private val methodTableCache = object : ClassValue<Map<String, List<Method>>>() {
        override fun computeValue(type: Class<*>): Map<String, List<Method>> = buildMethodTable(type)
    }
    private val fieldCache = object : ClassValue<ConcurrentHashMap<String, Field>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Field> = ConcurrentHashMap()
    }

    fun findClassIfExists(name: String, classLoader: ClassLoader?): Class<*>? =
        runCatching { findClass(name, classLoader) }.getOrNull()

    fun findClass(name: String, classLoader: ClassLoader?): Class<*> =
        Class.forName(name, false, classLoader)

    fun getObjectField(target: Any, fieldName: String): Any? =
        findField(target.javaClass, fieldName).read(target)

    fun setObjectField(target: Any, fieldName: String, value: Any?) {
        findField(target.javaClass, fieldName).write(target, value)
    }

    fun getStaticIntField(targetClass: Class<*>, fieldName: String): Int =
        findField(targetClass, fieldName).read(null) as Int

    fun callMethod(target: Any?, methodName: String, vararg args: Any?): Any? {
        val receiver = requireNotNull(target) { "Receiver is null for $methodName" }
        val method = findBestMethod(receiver.javaClass, methodName, args, requireStatic = false)
        return method.invoke(receiver, *args)
    }

    fun callStaticMethod(targetClass: Class<*>, methodName: String, vararg args: Any?): Any? {
        val method = findBestMethod(targetClass, methodName, args, requireStatic = true)
        return method.invoke(null, *args)
    }

    fun findAndHookMethod(
        targetClass: Class<*>,
        methodName: String,
        vararg parameterTypesAndCallback: Any?,
    ): XposedInterface.HookHandle {
        val request = parseHookRequest(parameterTypesAndCallback, targetClass.classLoader)
        val method = findMethodExact(targetClass, methodName, request.parameterTypes)
        return ModernHookBridge.hookMethod(method, request.callback)
    }

    private data class HookRequest(
        val parameterTypes: Array<Class<*>>,
        val callback: ModernMethodHook,
    )

    private fun parseHookRequest(values: Array<out Any?>, loader: ClassLoader?): HookRequest {
        require(values.isNotEmpty()) { "Hook callback is missing" }
        val callback = values.last() as? ModernMethodHook
            ?: throw IllegalArgumentException("Last hook argument must be ModernMethodHook")
        val parameterTypes = values.dropLast(1).map { value ->
            when (value) {
                is Class<*> -> value
                is String -> findClass(value, loader)
                else -> throw IllegalArgumentException("Unsupported parameter type: $value")
            }
        }.toTypedArray()
        return HookRequest(parameterTypes, callback)
    }

    internal fun findMethodExact(
        targetClass: Class<*>,
        methodName: String,
        parameterTypes: Array<out Class<*>>,
    ): Method {
        var current: Class<*>? = targetClass
        while (current != null) {
            runCatching { current.getDeclaredMethod(methodName, *parameterTypes) }
                .getOrNull()
                ?.let { method ->
                    method.isAccessible = true
                    return method
                }
            current = current.superclass
        }
        throw NoSuchMethodException(
            "${targetClass.name}#$methodName(${parameterTypes.joinToString { it.name }})"
        )
    }

    private fun findBestMethod(
        targetClass: Class<*>,
        methodName: String,
        args: Array<out Any?>,
        requireStatic: Boolean,
    ): Method {
        val candidates = allMethods(targetClass)[methodName]
            ?: throw NoSuchMethodException(
                "${targetClass.name}#$methodName(${argumentTypes(args)})"
            )
        var best: Method? = null
        var bestScore = Int.MAX_VALUE
        for (candidate in candidates) {
            if (requireStatic && !Modifier.isStatic(candidate.modifiers)) continue
            val score = compatibilityScore(candidate.parameterTypes, args) ?: continue
            if (score < bestScore) {
                best = candidate
                bestScore = score
                if (score == 0) break
            }
        }
        return best ?: throw NoSuchMethodException(
            "${targetClass.name}#$methodName(${argumentTypes(args)})"
        )
    }

    private fun allMethods(targetClass: Class<*>): Map<String, List<Method>> =
        methodTableCache.get(targetClass)

    private fun buildMethodTable(targetClass: Class<*>): Map<String, List<Method>> {
        val methods = LinkedHashMap<String, Method>()
        val interfaces = LinkedHashSet<Class<*>>()
        var current: Class<*>? = targetClass
        while (current != null) {
            val declared = runCatching { current.declaredMethods }.getOrElse { emptyArray() }
            declared.forEach { method ->
                val key = method.name + method.parameterTypes.joinToString(prefix = "(") { it.name }
                if (!methods.containsKey(key)) {
                    try { method.isAccessible = true } catch (_: Throwable) {}
                    methods[key] = method
                }
            }
            runCatching { current.interfaces }.getOrNull()?.let { interfaces.addAll(it) }
            current = current.superclass
        }
        interfaces.forEach { intf ->
            val ifaceMethods = runCatching { intf.methods }.getOrElse { emptyArray() }
            ifaceMethods.forEach { method ->
                val key = method.name + method.parameterTypes.joinToString(prefix = "(") { it.name }
                if (!methods.containsKey(key)) {
                    try { method.isAccessible = true } catch (_: Throwable) {}
                    methods[key] = method
                }
            }
        }
        return methods.values.groupBy { it.name }
    }

    internal fun findField(targetClass: Class<*>, fieldName: String): Field {
        val perClass = fieldCache.get(targetClass)
        perClass[fieldName]?.let { return it }
        var current: Class<*>? = targetClass
        while (current != null) {
            runCatching { current.getDeclaredField(fieldName) }
                .getOrNull()
                ?.let { field ->
                    field.isAccessible = true
                    return perClass.putIfAbsent(fieldName, field) ?: field
                }
            current = current.superclass
        }
        throw NoSuchFieldException("${targetClass.name}#$fieldName")
    }

    private fun Field.read(receiver: Any?): Any? = get(receiver)

    private fun Field.write(receiver: Any?, value: Any?) {
        set(receiver, value)
    }

    private fun compatibilityScore(
        parameterTypes: Array<Class<*>>,
        args: Array<out Any?>,
    ): Int? {
        if (parameterTypes.size != args.size) return null
        var score = 0
        parameterTypes.forEachIndexed { index, parameterType ->
            val argument = args[index]
            if (argument == null) {
                if (parameterType.isPrimitive) return null
                score += 4
                return@forEachIndexed
            }
            val argumentClass = argument.javaClass
            val boxedParameter = parameterType.boxed()
            when {
                boxedParameter == argumentClass -> Unit
                boxedParameter.isAssignableFrom(argumentClass) -> score += inheritanceDistance(argumentClass, boxedParameter)
                else -> return null
            }
        }
        return score
    }

    private fun Class<*>.boxed(): Class<*> = when (this) {
        java.lang.Boolean.TYPE -> Boolean::class.javaObjectType
        java.lang.Byte.TYPE -> Byte::class.javaObjectType
        java.lang.Character.TYPE -> Char::class.javaObjectType
        java.lang.Short.TYPE -> Short::class.javaObjectType
        java.lang.Integer.TYPE -> Int::class.javaObjectType
        java.lang.Long.TYPE -> Long::class.javaObjectType
        java.lang.Float.TYPE -> Float::class.javaObjectType
        java.lang.Double.TYPE -> Double::class.javaObjectType
        java.lang.Void.TYPE -> java.lang.Void::class.java
        else -> this
    }

    private fun inheritanceDistance(child: Class<*>, parent: Class<*>): Int {
        if (parent.isInterface) return 1
        var distance = 0
        var current: Class<*>? = child
        while (current != null && current != parent) {
            distance++
            current = current.superclass
        }
        return distance
    }

    private fun argumentTypes(args: Array<out Any?>): String =
        args.joinToString { it?.javaClass?.name ?: "null" }
}


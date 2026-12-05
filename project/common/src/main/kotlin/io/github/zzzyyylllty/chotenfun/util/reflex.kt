package io.github.zzzyyylllty.chotenfun.util

import taboolib.common.ClassAppender
import taboolib.common.platform.function.severe
import taboolib.library.reflex.Reflex
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.lang.reflect.Modifier
import java.util.Optional
import java.util.concurrent.ConcurrentHashMap

val ref = Reflex
const val MC_PREFIX = "net.minecraft."
const val CB_PREFIX = "org.bukkit.craftbukkit."

// 反射缓存: 避免每次调用都做 getDeclaredMethod/getDeclaredField 查找
private val methodCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Method>>()
private val fieldByTypeCache = ConcurrentHashMap<Triple<Class<*>, Class<*>, Int>, Optional<Field>>()
private val fieldByNameCache = ConcurrentHashMap<Pair<Class<*>, String>, Optional<Field>>()

fun assembleMCClass(className: String): String {
    return MC_PREFIX + className
}

fun assembleCBClass(className: String): String {
    // 因为是paper 1.21.4+所以说不考虑v1_x_R_x
    return CB_PREFIX + className
}


val holderClass by lazy { getClazz("net.minecraft.core.Holder") }

fun unwrapValue(obj: Any): Any {
    if (obj is java.util.Optional<*>) {
        if (obj.isPresent) return unwrapValue(obj.get())
        throw IllegalArgumentException("Optional empty")
    }
    val holder = holderClass ?: return obj // 类查找失败时原样返回, 避免延迟 NPE
    if (holder.isInstance(obj)) {
        // 从缓存取已解析并已 setAccessible 的方法, 避免每次调用都反射查找
        val methodNameCandidates = listOf("get", "value")
        val getMethod = methodNameCandidates.asSequence()
            .mapNotNull { name ->
                val key = holder to name
                val cached = methodCache[key]
                if (cached != null) {
                    cached.orElse(null)
                } else {
                    val resolved = runCatching { holder.getDeclaredMethod(name) }.getOrNull()
                        ?.also { it.isAccessible = true }
                    methodCache[key] = Optional.ofNullable(resolved)
                    resolved
                }
            }
            .firstOrNull()

        if (getMethod != null) {
            return getMethod.invoke(obj)?.let { unwrapValue(it) } ?: obj
        } else {
            throw IllegalStateException("No suitable get method found on Holder class")
        }
    }
    return obj
}


private object ReflexClassLoaderHolder

fun getClazz(className: String): Class<*>? {
    return try {
        // 使用插件自身的 ClassLoader 确保能找到由 ClassAppender 注入的类
        Class.forName(className, true, ReflexClassLoaderHolder::class.java.classLoader)
    } catch (e: Throwable) {
        severe("GetClazz for $className failed. Stacktrace: $e")
        null
    }
}

fun getDeclaredField(clazz: Class<*>, type: Class<*>, index: Int): Field? {
    val key = Triple(clazz, type, index)
    val cached = fieldByTypeCache[key]
    if (cached != null) return cached.orElse(null)
    val resolved = clazz.declaredFields
        .filter { it.type == type }
        .getOrNull(index)
        ?.also { it.isAccessible = true }
    fieldByTypeCache[key] = Optional.ofNullable(resolved)
    return resolved
}

fun getDeclaredField(clazz: Class<*>, name: String): Field? {
    val key = clazz to name
    val cached = fieldByNameCache[key]
    if (cached != null) return cached.orElse(null)
    val resolved = runCatching {
        clazz.getDeclaredField(name).apply { isAccessible = true }
    }.getOrNull()
    fieldByNameCache[key] = Optional.ofNullable(resolved)
    return resolved
}

fun getStaticMethod(
    clazz: Class<*>,
    returnType: Class<*>,
    vararg parameterTypes: Class<*>,
): Method? {
    outer@ for (method in clazz.methods) {
        if (method.parameterCount != parameterTypes.size) continue
        if (!Modifier.isStatic(method.modifiers)) continue

        val types = method.parameterTypes
        for (i in types.indices) {
            if (types[i] != parameterTypes[i]) continue@outer
        }

        if (returnType.isAssignableFrom(method.returnType)) {
            method.isAccessible = true
            return method
        }
    }
    return null
}

// getMethod 缓存键: 类 + 返回类型名 + 索引 + 参数类型名列表
private val getMethodCache = ConcurrentHashMap<String, Optional<Method>>()

fun getMethod(
    clazz: Class<*>,
    returnType: Class<*>,
    index: Int,
    vararg parameterTypes: Class<*>,
): Method? {
    val cacheKey = "${clazz.name}|${returnType.name}|$index|${parameterTypes.joinToString(",") { it.name }}"
    val cached = getMethodCache[cacheKey]
    if (cached != null) return cached.orElse(null)
    val resolved = clazz.methods
        .filter { method ->
            method.parameterCount == parameterTypes.size &&
                    method.parameterTypes.contentEquals(parameterTypes) &&
                    returnType.isAssignableFrom(method.returnType)
        }
        .getOrNull(index)
        // 原实现不设 accessible; 这里放缓存时设一次, 但设置失败也不能影响查找结果
        ?.also { runCatching { it.isAccessible = true } }
    getMethodCache[cacheKey] = Optional.ofNullable(resolved)
    return resolved
}

fun isClassExistsSafety(path: String?): Boolean {
    return try {
        ClassAppender.isExists(path)
    } catch (ignored: ClassNotFoundException) {
        false
    } catch (ignored: NoClassDefFoundError) {
        false
    }
}
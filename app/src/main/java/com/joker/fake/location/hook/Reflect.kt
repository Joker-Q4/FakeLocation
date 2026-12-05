package com.joker.fake.location.hook

import java.lang.reflect.Field
import java.util.concurrent.ConcurrentHashMap

/** 反射 Field 缓存：Location.set / getExtras 这类高频 hook 不再重复遍历继承链 */
private val fieldCache = ConcurrentHashMap<String, Field>()

/** 确认不存在的字段（缓存未命中结果，避免反复抛 NoSuchFieldException） */
private val missingFields = ConcurrentHashMap.newKeySet<String>()

/**
 * 沿继承链查找字段（结果缓存，含「确认不存在」的负缓存）
 */
internal fun findField(clazz: Class<*>, name: String): Field? {
    val cacheKey = clazz.name + '#' + name
    fieldCache[cacheKey]?.let { return it }
    if (missingFields.contains(cacheKey)) {
        return null
    }
    var current: Class<*>? = clazz
    while (current != null) {
        try {
            val field = current.getDeclaredField(name).apply { isAccessible = true }
            fieldCache[cacheKey] = field
            return field
        } catch (_: NoSuchFieldException) {
            current = current.superclass
        }
    }
    missingFields.add(cacheKey)
    return null
}

/** 取字段值（int / Bundle / 任意对象通用） */
internal fun fieldValue(target: Any?, name: String): Any? = try {
    if (target == null) null else findField(target.javaClass, name)?.get(target)
} catch (_: Throwable) {
    null
}

/** 写字段值（int 会自动装箱，`Int`/`Boolean` 都能直接传） */
internal fun setField(target: Any?, name: String, value: Any?) {
    if (target == null) {
        return
    }
    findField(target.javaClass, name)?.set(target, value)
}

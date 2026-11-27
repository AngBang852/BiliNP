package com.bilipnp.app.core.util

import org.json.JSONArray
import org.json.JSONObject
import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 反射式 **JSON → protobuf(javalite) 构建桥**。
 *
 * 为什么需要它：7.4.0 的搜索/playurl 已经全部走 Moss/gRPC（protobuf），而用户自填的公共解析服务器
 * 说的是**旧版 REST + JSON**。上游 BiliRoaming 在那个 JSON 年代**不需要**这层转换（宿主自己就吃 JSON），
 * 所以它那套「逐字段 `Wf.X(builder, json.optString("title"))`」的写法在本包里无法照抄
 * —— 字段号/生成类名全变了。这里改成**按字段名对齐**：JSON 的 `link_type` → `setLinkType(...)`，
 * 由反射找同名 setter，**找不到就跳过**（未知字段无害，缺字段也不会崩）。
 *
 * 全部失败都吞掉：返回已成功写入的字段数，0 表示这条对象一个字段都没对上。
 */
internal object ProtoBridge {

    /** 一次转换里允许的最大嵌套深度，防恶意 JSON 递归炸栈。 */
    private const val MAX_DEPTH = 8

    /** `link_type` → `LinkType`；`uri` → `Uri`；`id` → `Id`；空串返回空串。 */
    fun camelize(key: String): String {
        if (key.isEmpty()) return ""
        val sb = StringBuilder(key.length)
        var upper = true
        for (ch in key) {
            when {
                ch == '_' || ch == '-' || ch == '.' -> upper = true
                upper -> {
                    sb.append(ch.uppercaseChar()); upper = false
                }
                else -> sb.append(ch)
            }
        }
        return sb.toString()
    }

    /** 元素类型能否当 protobuf 消息处理：有公开静态 `newBuilder()` 就算。 */
    fun isMessageClass(clazz: Class<*>): Boolean = findStatic(clazz, "newBuilder", 0) != null

    /** `newBuilder()` → 逐字段填 → `build()`。任一步失败返回 null。 */
    fun buildFromJson(builderClass: Class<*>, json: JSONObject?, depth: Int = 0): Any? {
        if (json == null || depth > MAX_DEPTH) return null
        val builder = runCatching {
            findStatic(builderClass, "newBuilder", 0)?.invoke(null)
        }.getOrNull() ?: return null
        fill(builder, json, depth)
        return runCatching { findMethod(builder.javaClass, "build", 0)?.invoke(builder) }.getOrNull()
    }

    /** 把 JSON 的每个键按名字写进 builder，返回成功写入的字段数。 */
    fun fill(builder: Any, json: JSONObject, depth: Int = 0): Int {
        if (depth > MAX_DEPTH) return 0
        var hits = 0
        val keys = json.keys()
        while (keys.hasNext()) {
            val key = keys.next()
            val camel = camelize(key)
            if (camel.isEmpty()) continue
            val value = json.opt(key) ?: continue
            if (value == JSONObject.NULL) continue
            if (applyValue(builder, camel, value, depth)) hits++
        }
        return hits
    }

    private fun applyValue(builder: Any, camel: String, value: Any, depth: Int): Boolean = when (value) {
        is JSONObject -> applyMessage(builder, camel, value, depth)
        is JSONArray -> applyArray(builder, camel, value, depth)
        is String -> applyScalar(builder, camel, value)
        is Boolean -> applyScalar(builder, camel, value)
        is Int -> applyScalar(builder, camel, value)
        is Long -> applyScalar(builder, camel, value)
        is Double -> applyScalar(builder, camel, value)
        else -> false
    }

    /** 单值：先找参数类型匹配的 setter，再退到枚举的 `setXxxValue(int)`。 */
    private fun applyScalar(builder: Any, camel: String, value: Any): Boolean {
        val setter = findSetter(builder.javaClass, "set$camel") { p ->
            when {
                value is String -> p == String::class.java
                value is Boolean -> p == Boolean::class.javaPrimitiveType || p == Boolean::class.java
                value is Int -> p == Int::class.javaPrimitiveType || p == Int::class.java ||
                    p == Long::class.javaPrimitiveType || p == Long::class.java ||
                    p == Float::class.javaPrimitiveType || p == Float::class.java ||
                    p == Double::class.javaPrimitiveType || p == Double::class.java ||
                    p == String::class.java || p.isEnum
                value is Long -> p == Long::class.javaPrimitiveType || p == Long::class.java ||
                    p == Int::class.javaPrimitiveType || p == String::class.java || p.isEnum
                value is Double -> p == Double::class.javaPrimitiveType || p == Double::class.java ||
                    p == Float::class.javaPrimitiveType || p == Float::class.java ||
                    p == Int::class.javaPrimitiveType || p == String::class.java
                else -> false
            }
        } ?: return false
        val coerced = coerce(value, setter.parameterTypes[0]) ?: return false
        return invoke(builder, setter, coerced)
    }

    /** 嵌套消息：`setXxx(MessageType)`，递归构建。 */
    private fun applyMessage(builder: Any, camel: String, json: JSONObject, depth: Int): Boolean {
        val setter = findSetter(builder.javaClass, "set$camel") { isMessageClass(it) } ?: return false
        val child = buildFromJson(setter.parameterTypes[0], json, depth + 1) ?: return false
        return invoke(builder, setter, child)
    }

    /** 数组：优先逐元素 `addXxx(ElementType)`，退到 `addAllXxx(Iterable)`。 */
    private fun applyArray(builder: Any, camel: String, array: JSONArray, depth: Int): Boolean {
        val single = findSetter(builder.javaClass, "add$camel") { p -> !p.isPrimitive || p == Int::class.javaPrimitiveType }
        if (single != null) {
            val elemType = single.parameterTypes[0]
            val out = ArrayList<Any?>(array.length())
            for (i in 0 until array.length()) {
                val raw = array.opt(i) ?: continue
                if (raw == JSONObject.NULL) continue
                when {
                    isMessageClass(elemType) && raw is JSONObject ->
                        buildFromJson(elemType, raw, depth + 1)?.let { out += it }
                    else -> coerce(raw, elemType)?.let { out += it }
                }
            }
            if (out.isEmpty()) return false
            var any = false
            for (item in out) if (invoke(builder, single, item)) any = true
            if (any) return true
        }
        val all = findSetter(builder.javaClass, "addAll$camel") { Iterable::class.java.isAssignableFrom(it) } ?: return false
        return invoke(builder, all, emptyList<Any>())
    }

    /** 数值/布尔/枚举的宽松转换：JSON 只给 Number/String，字段类型可能是别的。 */
    private fun coerce(value: Any, target: Class<*>): Any? = runCatching {
        when {
            target == String::class.java -> when (value) {
                is String -> value
                is Boolean, is Number -> value.toString()
                else -> null
            }
            target == Boolean::class.javaPrimitiveType || target == Boolean::class.java ->
                when (value) {
                    is Boolean -> value
                    is Number -> value.toInt() != 0
                    is String -> value == "1" || value.equals("true", true)
                    else -> null
                }
            target == Int::class.javaPrimitiveType || target == Int::class.java ->
                when (value) {
                    is Number -> value.toInt()
                    is String -> value.trim().toIntOrNull()
                    else -> null
                }
            target == Long::class.javaPrimitiveType || target == Long::class.java ->
                when (value) {
                    is Number -> value.toLong()
                    is String -> value.trim().toLongOrNull()
                    else -> null
                }
            target == Float::class.javaPrimitiveType || target == Float::class.java ->
                when (value) {
                    is Number -> value.toFloat()
                    is String -> value.trim().toFloatOrNull()
                    else -> null
                }
            target == Double::class.javaPrimitiveType || target == Double::class.java ->
                when (value) {
                    is Number -> value.toDouble()
                    is String -> value.trim().toDoubleOrNull()
                    else -> null
                }
            target.isEnum -> when (value) {
                is String -> target.enumConstants?.firstOrNull { (it as Enum<*>).name.equals(value, true) }
                is Number -> target.enumConstants?.getOrNull(value.toInt())
                else -> null
            }
            else -> null
        }
    }.getOrNull()

    private fun invoke(target: Any, method: Method, value: Any?): Boolean = runCatching {
        method.isAccessible = true
        method.invoke(target, value)
        true
    }.getOrDefault(false)

    private fun findSetter(clazz: Class<*>, name: String, accept: (Class<*>) -> Boolean): Method? {
        var cur: Class<*>? = clazz
        var guard = 0
        while (cur != null && guard++ < 12) {
            val hit = cur.declaredMethods.firstOrNull { m ->
                m.name == name && m.parameterCount == 1 && !Modifier.isStatic(m.modifiers) && accept(m.parameterTypes[0])
            }
            if (hit != null) return hit
            cur = cur.superclass
        }
        return null
    }

    private fun findMethod(clazz: Class<*>, name: String, paramCount: Int): Method? {
        var cur: Class<*>? = clazz
        var guard = 0
        while (cur != null && guard++ < 12) {
            val hit = cur.declaredMethods.firstOrNull { it.name == name && it.parameterCount == paramCount }
            if (hit != null) return hit
            cur = cur.superclass
        }
        return null
    }

    private fun findStatic(clazz: Class<*>, name: String, paramCount: Int): Method? {
        var cur: Class<*>? = clazz
        var guard = 0
        while (cur != null && guard++ < 12) {
            val hit = cur.declaredMethods.firstOrNull {
                it.name == name && it.parameterCount == paramCount && Modifier.isStatic(it.modifiers)
            }
            if (hit != null) return hit
            cur = cur.superclass
        }
        return null
    }
}

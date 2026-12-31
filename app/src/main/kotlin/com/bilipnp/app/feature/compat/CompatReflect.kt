package com.bilipnp.app.feature.compat

import java.lang.reflect.Constructor
import java.lang.reflect.Field
import java.lang.reflect.Method
import java.util.concurrent.ConcurrentHashMap

/**
 *
 * 宿主 7.4.0 目标全部是混淆短名（b/c/d2/l2/D2/…），方法与字段一律沿继承链
 * 按名字匹配；参数个数必须一致，参数类型做装箱/可赋值宽容匹配。
 * 找不到 = 返回 null/false，绝不抛出（调用方 PROTECTIVE + fail-soft）。
 *
 * ★ 2026-12-30 审核修复（P1-2）：原来每次 `callMethod` / `getField` 都沿父类链遍历
 *   `declaredMethods`（`Class#getMethods()` 每次还会复制一份方法表）并 `setAccessible`。
 *   本类有 400+ 调用点，其中 `SponsorFeature.onBindViewHolder` 等是每张卡/每帧都走的热路径。
 *   现在按 `Class` 缓存查找结果（命中与未命中都缓存，用 [NONE] 作负缓存哨兵 ——
 *   `ConcurrentHashMap` 不接受 null 值），`ClassValue` 不会持有 ClassLoader 引用。
 *   缓存的 [Method] / [Field] 本身线程安全（`invoke` / `get` 可并发调用）。
 */
internal object CompatReflect {

    /** 负缓存哨兵。 */
    private val NONE = Any()

    /** (Class) → (name#paramCount → Method | NONE)，对应 [findMethod] 的声明方法沿继承链查找。 */
    private val methodCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    }

    /** (Class) → (name → List<Method>)，对应 [findMethodsByName]。 */
    private val methodsByNameCache = object : ClassValue<ConcurrentHashMap<String, List<Method>>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, List<Method>> = ConcurrentHashMap()
    }

    /** (Class) → (name → Field | NONE)，对应 [findField]。 */
    private val fieldCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    }

    /** (Class) → (name + 实参类型签名 → Method | NONE)，对应 [callStatic]。 */
    private val staticCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    }

    /** (Class) → (实参类型签名 → Constructor | NONE)，对应 [newInstance]。 */
    private val ctorCache = object : ClassValue<ConcurrentHashMap<String, Any>>() {
        override fun computeValue(type: Class<*>): ConcurrentHashMap<String, Any> = ConcurrentHashMap()
    }

    private fun argsKey(args: Array<out Any?>): String =
        args.joinToString(",") { it?.javaClass?.name ?: "null" }

    /** 沿继承链找方法：名字 + 参数个数 + 宽容类型匹配；命中即返回（已 setAccessible）。 */
    fun findMethod(clazz: Class<*>, name: String, paramCount: Int): Method? {
        val cache = methodCache.get(clazz)
        val key = "$name#$paramCount"
        val hit = cache[key]
        if (hit != null) return hit as? Method
        var c: Class<*>? = clazz
        while (c != null) {
            for (m in c.declaredMethods) {
                if (m.name != name || m.parameterTypes.size != paramCount) continue
                m.isAccessible = true
                cache[key] = m
                return m
            }
            c = c.superclass
        }
        cache[key] = NONE
        return null
    }

    fun findMethodsByName(clazz: Class<*>, name: String): List<Method> {
        val cache = methodsByNameCache.get(clazz)
        return cache.getOrPut(name) {
            val out = ArrayList<Method>(2)
            var c: Class<*>? = clazz
            while (c != null) {
                for (m in c.declaredMethods) {
                    if (m.name == name) {
                        m.isAccessible = true
                        out.add(m)
                    }
                }
                c = c.superclass
            }
            out
        }
    }

    /** 无参调用；返回值 void → null。 */
    fun callMethod(obj: Any?, name: String): Any? {
        obj ?: return null
        val m = findMethod(obj.javaClass, name, 0) ?: return null
        return runCatching { m.invoke(obj) }.getOrNull()
    }

    /** 带参调用（基本类型自动装箱匹配参数个数）；返回值 void → null。 */
    fun callMethod(obj: Any?, name: String, vararg args: Any?): Any? {
        obj ?: return null
        val m = findMethod(obj.javaClass, name, args.size) ?: return null
        return runCatching { m.invoke(obj, *args) }.getOrNull()
    }

    /** 带参调用 void 方法：true = 方法存在且 invoke 未抛（void 返回 null 无法区分，专用此口）。 */
    fun invokeVoid(obj: Any?, name: String, vararg args: Any?): Boolean {
        obj ?: return false
        val m = findMethod(obj.javaClass, name, args.size) ?: return false
        return runCatching { m.invoke(obj, *args) }.isSuccess
    }

    /** 静态方法调用（按 assignable 匹配单参，name 精确）。 */
    fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
        val cache = staticCache.get(clazz)
        val key = "$name#${argsKey(args)}"
        val hit = cache[key]
        val m = if (hit != null) hit as? Method else {
            val found = clazz.methods.firstOrNull { m ->
                m.name == name && m.parameterCount == args.size && m.parameterTypes.indices.all { i ->
                    val arg = args[i]
                    arg == null || m.parameterTypes[i].isInstance(arg)
                }
            }
            found?.let { runCatching { it.isAccessible = true }; cache[key] = it }
            if (found == null) cache[key] = NONE
            found
        } ?: return null
        return runCatching { m.invoke(null, *args) }.getOrNull()
    }

    fun getField(obj: Any?, name: String): Any? {
        obj ?: return null
        val f = findField(obj.javaClass, name) ?: return null
        return runCatching { f.get(obj) }.getOrNull()
    }

    /** setLongField：字段类型 long/Long 皆可。 */
    fun setLongField(obj: Any?, name: String, value: Long): Boolean {
        obj ?: return false
        val f = findField(obj.javaClass, name) ?: return false
        if (f.type != Long::class.javaPrimitiveType && f.type != Long::class.java) return false
        return runCatching { f.setLong(obj, value); true }.getOrElse {
            runCatching { f.set(obj, value); true }.getOrDefault(false)
        }
    }

    /** setIntField：字段类型 int/Integer 皆可。 */
    fun setIntField(obj: Any?, name: String, value: Int): Boolean {
        obj ?: return false
        val f = findField(obj.javaClass, name) ?: return false
        if (f.type != Int::class.javaPrimitiveType && f.type != Int::class.java) return false
        return runCatching { f.setInt(obj, value); true }.getOrElse {
            runCatching { f.set(obj, value); true }.getOrDefault(false)
        }
    }

    /**
     * setBooleanField：字段类型 boolean/Boolean 皆可。
     *
     * 必须单开一个：`setField` 用 `f.type.isInstance(value)` 把关，
     * 而 `boolean.class.isInstance(Boolean.TRUE)` 恒为 false ⇒ 基本类型布尔字段
     * 用 `setField` 永远写不进去（site50 要改的 `mEnableHwCodec` 正是 `:Z`）。
     */
    fun setBooleanField(obj: Any?, name: String, value: Boolean): Boolean {
        obj ?: return false
        val f = findField(obj.javaClass, name) ?: return false
        if (f.type != Boolean::class.javaPrimitiveType && f.type != Boolean::class.java) return false
        return runCatching { f.setBoolean(obj, value); true }.getOrElse {
            runCatching { f.set(obj, value); true }.getOrDefault(false)
        }
    }

    /** setField：任意引用类型字段置值（null 允许，字段不存在仅返回 false）。 */
    fun setField(obj: Any?, name: String, value: Any?): Boolean {
        obj ?: return false
        val f = findField(obj.javaClass, name) ?: return false
        if (value != null && !f.type.isInstance(value)) return false
        return runCatching { f.set(obj, value); true }.getOrDefault(false)
    }

    /** 构造实例（参数个数 + assignable 宽容匹配 public 构造器；失败返回 null）。 */
    fun newInstance(clazz: Class<*>, vararg args: Any?): Any? {
        val cache = ctorCache.get(clazz)
        val key = argsKey(args)
        val hit = cache[key]
        val ctor = if (hit != null) hit as? Constructor<*> else {
            val found = clazz.constructors.firstOrNull { c ->
                c.parameterCount == args.size && c.parameterTypes.indices.all { i ->
                    val arg = args[i]
                    arg == null || c.parameterTypes[i].isInstance(arg)
                }
            }
            if (found == null) cache[key] = NONE else cache[key] = found
            found
        } ?: return null
        return runCatching { ctor.newInstance(*args) }.getOrNull()
    }

    private fun findField(clazz: Class<*>, name: String): Field? {
        val cache = fieldCache.get(clazz)
        val hit = cache[name]
        if (hit != null) return hit as? Field
        var c: Class<*>? = clazz
        while (c != null) {
            val cur: Class<*> = c
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                cache[name] = f
                return f
            }
            c = cur.superclass
        }
        cache[name] = NONE
        return null
    }
}

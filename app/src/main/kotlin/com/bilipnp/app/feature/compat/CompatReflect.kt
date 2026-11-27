package com.bilipnp.app.feature.compat

import java.lang.reflect.Field
import java.lang.reflect.Method

/**
 * bili-part-fix 移植共用反射工具。
 *
 * 宿主 7.4.0 目标全部是混淆短名（b/c/d2/l2/D2/…），方法与字段一律沿继承链
 * 按名字匹配；参数个数必须一致，参数类型做装箱/可赋值宽容匹配。
 * 找不到 = 返回 null/false，绝不抛出（调用方 PROTECTIVE + fail-soft）。
 */
internal object CompatReflect {

    /** 沿继承链找方法：名字 + 参数个数 + 宽容类型匹配；命中即返回（已 setAccessible）。 */
    fun findMethod(clazz: Class<*>, name: String, paramCount: Int): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            for (m in c.declaredMethods) {
                if (m.name != name || m.parameterTypes.size != paramCount) continue
                m.isAccessible = true
                return m
            }
            c = c.superclass
        }
        return null
    }

    /** 沿继承链收集同名全部方法（含各重载；上游 hookAllMethods 等价物）。 */
    fun findMethodsByName(clazz: Class<*>, name: String): List<Method> {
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
        return out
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

    /** 沿继承链读字段（名字匹配，任意类型）。 */
    /** 静态方法调用（按 assignable 匹配单参，name 精确）。 */
    fun callStatic(clazz: Class<*>, name: String, vararg args: Any?): Any? {
        val m = clazz.methods.firstOrNull { m ->
            m.name == name && m.parameterCount == args.size && m.parameterTypes.indices.all { i ->
                val arg = args[i]
                arg == null || m.parameterTypes[i].isInstance(arg)
            }
        } ?: return null
        m.isAccessible = true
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
        val ctor = clazz.constructors.firstOrNull { c ->
            c.parameterCount == args.size && c.parameterTypes.indices.all { i ->
                val arg = args[i]
                arg == null || c.parameterTypes[i].isInstance(arg)
            }
        } ?: return null
        return runCatching { ctor.newInstance(*args) }.getOrNull()
    }

    private fun findField(clazz: Class<*>, name: String): Field? {
        var c: Class<*>? = clazz
        while (c != null) {
            val cur: Class<*> = c
            val f = runCatching { cur.getDeclaredField(name) }.getOrNull()
            if (f != null) {
                f.isAccessible = true
                return f
            }
            c = cur.superclass
        }
        return null
    }
}

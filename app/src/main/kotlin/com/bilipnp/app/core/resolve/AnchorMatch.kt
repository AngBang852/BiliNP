package com.bilipnp.app.core.resolve

import java.lang.reflect.Method
import java.lang.reflect.Modifier

/**
 * 候选匹配（纯反射判定，不碰 Android，可 JVM 单测）。
 *
 * 设计原则：**只做「够用」的校验**，不追求把候选验到「语义正确」。
 * 语义正确只能靠真机 hook 后的行为验证；这里要回答的是
 * 「这个类/方法是不是那个形状」，避免把同名但签名不同的方法挂上去。
 */
object AnchorMatch {

    /**
     * 候选是否命中 [clazz]。
     *
     * - [AnchorCandidate.method] == null：类存在即命中（CLASS 型锚点）。
     * - 否则沿继承链找方法，逐项校验非 null 的约束。
     *
     * 找不到 / 校验失败返回 false，**不抛异常**（调用方在装钩路径上）。
     */
    fun matches(clazz: Class<*>, candidate: AnchorCandidate): Boolean {
        if (candidate.method == null) return true
        return methodFor(clazz, candidate) != null
    }

    /**
     * 命中时返回方法（CLASS 型候选没有方法，返回 null —— 用 [matches] 判命中）。
     *
     * 校验项：名字 + 参数个数（null = 不限）+ 参数类型（null = 不限）+
     * 返回类型（null = 不限）+ 静态性（null = 不限）。
     *
     * ⚠️ 同一个类里可能有**同参数个数**的多个重载（`a(Z,SplashSource)` /
     * `a(Z,Other)`），所以这里遍历全部同名方法逐个校验，而不是取第一个。
     */
    fun methodFor(clazz: Class<*>, candidate: AnchorCandidate): Method? {
        val name = candidate.method ?: return null
        return findMethod(clazz, name, candidate.paramCount) { m -> accepts(m, candidate) }
    }

    /** 方法是否满足候选的全部非 null 约束。 */
    fun accepts(m: Method, candidate: AnchorCandidate): Boolean {
        candidate.paramTypes?.let { want ->
            if (m.parameterCount != want.size) return false
            for (i in want.indices) {
                if (!sameParamType(m.parameterTypes[i], want[i])) return false
            }
        }
        if (candidate.returnType != null && !sameType(m.returnType, candidate.returnType)) return false
        if (candidate.isStatic != null && Modifier.isStatic(m.modifiers) != candidate.isStatic) return false
        return true
    }

    /**
     * 沿继承链找方法：名字精确 + 参数个数（null = 不限）+ 额外谓词。
     *
     * 与 `CompatReflect.findMethod` 的差别：这里**不**做参数类型宽容匹配 ——
     * 锚点只声明参数个数与（可选的）参数类型简单名，混淆后的参数类型本身就是
     * 短名（`a`/`b`），声明具体类型既不可读也容易错。语义正确性交给真机验证。
     */
    fun findMethod(
        clazz: Class<*>,
        name: String,
        paramCount: Int?,
        accept: (Method) -> Boolean = { true },
    ): Method? {
        var c: Class<*>? = clazz
        while (c != null) {
            val methods = runCatching { c.declaredMethods }.getOrDefault(emptyArray())
            for (m in methods) {
                if (m.name != name) continue
                if (paramCount != null && m.parameterCount != paramCount) continue
                if (!accept(m)) continue
                runCatching { m.isAccessible = true }
                return m
            }
            c = runCatching { c.superclass }.getOrNull()
        }
        return null
    }

    /**
     * 反射类型与声明名比对。
     *
     * 支持三种写法：
     * - Java 源码名：`boolean` / `int` / `java.util.List`
     * - 数组源码名：`byte[]` / `java.lang.String[]`
     * - JVM 二进制名：`[B` / `[Ljava.lang.String;`（手写 JSON 时更少用，但兼容）
     */
    fun sameType(actual: Class<*>, expected: String): Boolean {
        if (actual.name == expected) return true
        if (actual.isArray) {
            val component = actual.componentType ?: return false
            if (expected.endsWith("[]")) {
                return sameType(component, expected.removeSuffix("[]"))
            }
        }
        return false
    }

    /**
     * 参数类型比对：支持全名、简单名、数组、嵌套类（`Outer$Inner`）。
     *
     * 例：`tv.danmaku.bili.splash.ad.model.SplashSource` 可写成
     * `SplashSource`（以 `.SplashSource` 结尾即命中）；
     * `SplashData$ShowStrategy` 可写成 `ShowStrategy`（以 `$ShowStrategy` 结尾）。
     * 简单名匹配是**刻意放宽**的：混淆后的参数类型在锚点里写全名既不可读，
     * 也容易因包名迁移失效；同名重载的区分已经由「参数个数 + 简单名」覆盖。
     */
    fun sameParamType(actual: Class<*>, expected: String): Boolean {
        if (sameType(actual, expected)) return true
        val n = actual.name
        return n == expected || n.endsWith(".$expected") || n.endsWith("\$$expected")
    }
}

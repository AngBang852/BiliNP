package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import java.lang.reflect.InvocationHandler
import java.lang.reflect.InvocationTargetException
import java.lang.reflect.Method
import java.lang.reflect.Proxy
import java.util.regex.Pattern

/**
 * 批次5 site23：视频详情页显示为 AV 号（漫游 `enable_av`，I7 / C0446u7 case1 语义）。
 *
 * 上游三条腿：I7.a()（把 `BVCompat` 里 pattern 为 `av[1-9]\d*` 的 Pattern 字段换成
 * ANY 正则、布尔字段置 false）、I7.b()（钩 provider 槽 111/112 拿 SharedPreferences）、
 * C0308o0(10)+C0446u7 case1（把配置对象包成 Proxy，拦 `getConfig("bv.enable_bv")`
 * 返回 "0"/"1"）。
 *
 * 7.4.0 实测（classes2.dex）：
 * - `com.bilibili.droid.BVCompat` 静态字段
 *   `a = "1".equals(ConfigManager.config().get("bv.enable_bv", …))`；
 *   `c()` 返回 a；`a(av, bv)` = `!c() ? av : bv` —— 即 a==false 时详情页显示 AV 号。
 *   Pattern 字段 e/f=av-only、g/h=bv-only、i/j=ANY；私有静态 `b(BVCompat$b)` 选正则。
 * - `com.bilibili.lib.blconfig.ConfigManager`（静态 `config(): Contract<String>`、
 *   `getConfig(String,String)`）、`com.bilibili.lib.blconfig.Contract<T>`
 *   （`T get(String, T)` 等）均在位；`blconfig.internal.OverrideConfig` 在 7.4.0
 *   不存在（上游挂点不可用）。
 *
 * 本实现（宁漏勿误杀，任何环节缺失只影响该环节）：
 * 1. `ConfigManager.config()` after → 用 Proxy 包住真实 Contract，`get("bv.enable_bv", …)`
 *    一律返回 "0"（a==false → AV 模式）；
 * 2. `ConfigManager.getConfig(String,String)` after → 同键直接返回 "0"（旁路调用点）；
 * 3. `BVCompat.b(BVCompat$b)` after → 结果为 AV-only 正则时换成 ANY 正则，
 *    保住正文里 BV 号的识别（等价上游 I7.a 的 Pattern 替换，但不碰 final 字段）。
 */
internal object EnableAvFeature {
    private const val F = "roam"
    internal const val SITE = 23

    internal const val CONFIG_MANAGER = "com.bilibili.lib.blconfig.ConfigManager"
    internal const val CONTRACT = "com.bilibili.lib.blconfig.Contract"
    internal const val BV_COMPAT = "com.bilibili.droid.BVCompat"
    internal const val CONFIG_METHOD = "config"
    internal const val GET_CONFIG_METHOD = "getConfig"
    internal const val MATCH_PATTERN_METHOD = "b"
    internal const val ENABLE_BV_KEY = "bv.enable_bv"
    internal const val AV_MODE_VALUE = "0"
    internal const val AV_ONLY_PATTERN = "av[1-9]\\d*"
    internal const val ANY_PATTERN = "(av[1-9]\\d*)|(BV1[1-9A-NP-Za-km-z]{9})"

    @Volatile
    private var cachedDelegate: Any? = null

    @Volatile
    private var cachedProxy: Any? = null

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$CONFIG_MANAGER#$CONFIG_METHOD,$GET_CONFIG_METHOD+$BV_COMPAT#$MATCH_PATTERN_METHOD"
        if (!Prefs.bool(Prefs.K_ROAM_ENABLE_AV)) {
            HookRegistry.register(
                F, SITE, sig, resolved = true, armed = false,
                reason = "toggle off (roam.enable_av)",
            )
            return
        }
        val parts = ArrayList<String>(3)

        val cmCls = runCatching { cl.loadClass(CONFIG_MANAGER) }.getOrNull()
        if (cmCls != null) {
            val cfgMethod = CompatReflect.findMethod(cmCls, CONFIG_METHOD, 0)
            if (cfgMethod != null) {
                val ok = runCatching {
                    xp.hook(cfgMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("$F.$SITE.$CONFIG_METHOD")
                        .intercept { chain ->
                            val original = chain.proceed()
                            wrapContract(original, cl) ?: original
                        }
                }.isSuccess
                parts += "config=${if (ok) "hooked" else "fail"}"
            } else {
                parts += "config=miss"
            }
            val getMethod = CompatReflect.findMethod(cmCls, GET_CONFIG_METHOD, 2)
            if (getMethod != null) {
                val ok = runCatching {
                    xp.hook(getMethod)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("$F.$SITE.$GET_CONFIG_METHOD")
                        .intercept { chain ->
                            forcedConfigValue(chain.getArg(0) as? String, true) ?: chain.proceed()
                        }
                }.isSuccess
                parts += "getConfig=${if (ok) "hooked" else "fail"}"
            } else {
                parts += "getConfig=miss"
            }
        } else {
            parts += "ConfigManager=missing"
        }

        val bvCls = runCatching { cl.loadClass(BV_COMPAT) }.getOrNull()
        if (bvCls != null) {
            val m = CompatReflect.findMethod(bvCls, MATCH_PATTERN_METHOD, 1)
            if (m != null && Pattern::class.java.isAssignableFrom(m.returnType)) {
                val ok = runCatching {
                    xp.hook(m)
                        .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                        .setId("$F.$SITE.$MATCH_PATTERN_METHOD")
                        .intercept { chain ->
                            val result = chain.proceed() as? Pattern ?: return@intercept null
                            if (shouldWidenPattern(result.pattern(), true)) {
                                runCatching { Pattern.compile(ANY_PATTERN, result.flags()) }
                                    .getOrDefault(result)
                            } else {
                                result
                            }
                        }
                }.isSuccess
                parts += "pattern=${if (ok) "hooked" else "fail"}"
            } else {
                parts += "pattern=miss"
            }
        } else {
            parts += "BVCompat=missing"
        }

        val armed = parts.any { it.endsWith("=hooked") }
        HookRegistry.register(
            F, SITE, sig, resolved = true, armed = armed,
            reason = parts.joinToString("; ") + "; key=$ENABLE_BV_KEY->$AV_MODE_VALUE",
        )
        if (armed) Logger.i(F, "enable-av armed (${parts.joinToString(",")})")
    }

    /** 纯判定：命中 `bv.enable_bv` 且开关开 → 强制 AV 模式值；否则 null（放行原值）。 */
    internal fun forcedConfigValue(key: String?, enabled: Boolean): String? =
        if (enabled && key == ENABLE_BV_KEY) AV_MODE_VALUE else null

    /** 纯判定：是否要把 AV-only 正则放宽成 ANY（否则正文里的 BV 号会失去识别）。 */
    internal fun shouldWidenPattern(pattern: String?, enabled: Boolean): Boolean =
        enabled && pattern == AV_ONLY_PATTERN

    /**
     * 把 `ConfigManager.config()` 返回的真实 Contract 包成 Proxy：
     * 仅拦 `get("bv.enable_bv", …)`，其余方法原样转发（含 equals/hashCode/toString）。
     * 同一实例重复调用走缓存，避免热路径反复生成代理。
     */
    private fun wrapContract(original: Any?, cl: ClassLoader): Any? {
        original ?: return null
        if (cachedDelegate === original) return cachedProxy
        val contractCls = runCatching { cl.loadClass(CONTRACT) }.getOrNull() ?: return null
        if (!contractCls.isInstance(original)) return null
        val ifaces = collectInterfaces(original.javaClass)
        if (ifaces.isEmpty()) return null
        val handler = InvocationHandler { _, method, args ->
            if (method.name == "get" && forcedConfigValue(args?.firstOrNull() as? String, true) != null) {
                AV_MODE_VALUE
            } else {
                invokeDelegate(method, original, args)
            }
        }
        val loader = contractCls.classLoader ?: cl
        val proxy = runCatching {
            Proxy.newProxyInstance(loader, ifaces.toTypedArray(), handler)
        }.getOrNull() ?: return null
        cachedDelegate = original
        cachedProxy = proxy
        return proxy
    }

    /** 沿继承链收集接口（含父接口），Proxy 必须实现目标对象全部接口才能被原类型接收。 */
    private fun collectInterfaces(clazz: Class<*>): List<Class<*>> {
        val out = LinkedHashSet<Class<*>>()
        var c: Class<*>? = clazz
        while (c != null) {
            out.addAll(c.interfaces)
            c = c.superclass
        }
        for (i in out.toList()) out.addAll(i.interfaces)
        return out.toList()
    }

    private fun invokeDelegate(method: Method, target: Any, args: Array<out Any?>?): Any? =
        try {
            method.invoke(target, *(args ?: emptyArray()))
        } catch (e: InvocationTargetException) {
            throw e.targetException ?: e
        }
}

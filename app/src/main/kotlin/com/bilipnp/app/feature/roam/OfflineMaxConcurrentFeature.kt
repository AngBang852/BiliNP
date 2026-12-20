package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.Logger

/**
 * 「同时缓存数量」——覆盖离线下载的并发上限。
 *
 * ## 宿主实现（9.24 反编译实证）
 *
 * `video.biz.offline.base.infra.utils.a$a.f()` 返回 int：
 * ```java
 * Object obj = 1;                                  // 默认 1
 * String str = prefs.getString("c_max_concurrent"); // 客户端自己存的值
 * return str != null ? decode(str) : obj;
 * ```
 * 也就是说：**并发上限是纯客户端配置**，普通用户 1、大会员被客户端写入 3。
 * `OperationPool` 构造时 `this.b = a.C0193a.f()`，之后所有下载排队都按这个 `b`。
 *
 * ## 做法
 *
 * 只钩这个静态 getter：开关值 `N>0` 时返回 `max(原值, N)`，不改宿主 SharedPreferences、
 * 不动付费状态，也不影响「同时缓存数量」设置页本身的显示逻辑（那页写的是同一个 key）。
 * 关掉（`"0"`）立即恢复宿主原值，无需重启。
 */
internal object OfflineMaxConcurrentFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 222
    private const val SIG = "roam.offline.max_concurrent"
    private val CONFIG = "video.biz.offline.base.infra.utils.a" + '$' + "a"

    /** 上限兜底：再大也没有意义且更容易被服务端风控。 */
    private const val HARD_CAP = 5

    internal fun wanted(): Int =
        Prefs.string(Prefs.K_ROAM_OFFLINE_MAX_CONCURRENT, "0").trim().toIntOrNull() ?: 0

    internal fun install(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(CONFIG, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$CONFIG not found")
            return
        }
        val m = runCatching { cls.getDeclaredMethod("f") }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$CONFIG#f() not found")
            return
        }
        val armed = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val original = chain.proceed() as? Int ?: 1
                    val want = wanted()
                    if (want <= 0) return@intercept original
                    maxOf(original, want.coerceAtMost(HARD_CAP))
                }
            true
        }.getOrElse {
            Logger.w("roam", "offline max_concurrent hook failed: ${it.javaClass.simpleName}")
            false
        }
        HookRegistry.register(
            F, SITE, SIG, resolved = true, armed = armed,
            reason = if (armed) "offline max concurrent raised at config read time (0=off)"
            else "hook() rejected by framework",
        )
        Logger.i("roam", "offline_max_concurrent armed=$armed")
    }
}

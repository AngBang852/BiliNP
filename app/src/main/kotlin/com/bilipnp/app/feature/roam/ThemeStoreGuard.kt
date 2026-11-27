package com.bilipnp.app.feature.roam

import android.app.Activity
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **主题商店页面让路**（2026-11-09）。
 *
 * 用户报：「主题色页没有自定义颜色，原来的颜色不显示颜色」。
 *
 * 根因：主题商店页的调色板读的是**当前 Garb 的颜色字段**，而我们整份替换 Garb
 * （用的是下载来的第三方主题，颜色字段与官方不一致），于是那块调色板全变成空/同色。
 *
 * 做法：钩 `ThemeStoreActivity` 的 `onResume` / `onPause`，进页面时告诉
 * [GarbHookFeature] 「现在别接管」，让宿主用自己的 Garb；离开再恢复。
 * 这样主题商店恢复正常，其它页面仍然是我们的主题。
 */
internal object ThemeStoreGuard {

    private const val TAG = "roam"
    private const val F = "roam.theme_store"
    private const val SITE = 152
    private const val SIG = "roam.theme_store(ThemeStoreActivity lifecycle)"

    private const val ACT = "tv.danmaku.bili.ui.theme.ThemeStoreActivity"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val cls = runCatching { Class.forName(ACT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "class not found: $ACT")
            Logger.w(TAG, "theme_store: class missing")
            return
        }
        var armed = 0
        // ★ 2026-11-09：把 onCreate 也算进来 —— 顶栏颜色在 onCreate/首帧就取好了，
        //   只在 onResume 让路会晚一步，导致「主题颜色页顶栏还是被我们的主题染色」。
        for ((name, flag) in listOf(
            "onCreate" to true, "onResume" to true,
            "onPause" to false, "onDestroy" to false,
        )) {
            val m = if (name == "onCreate") {
                runCatching { cls.getDeclaredMethod(name, android.os.Bundle::class.java) }.getOrNull()
            } else {
                runCatching { cls.getDeclaredMethod(name) }.getOrNull()
            } ?: continue
            val ok = runCatching {
                xp.hook(m)
                    .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, SIG + "/" + name))
                    .intercept { chain ->
                        GarbHookFeature.setThemeStoreForeground(flag)
                        if (flag) {
                            // 页面进入：此时列表已建好，在这里补「自定义颜色」那一行最稳。
                            runCatching { ThemeStoreCustomColor.injectNow(chain.thisObject) }
                        }
                        chain.proceed()
                    }
            }.isSuccess
            if (ok) armed++
        }
        HookRegistry.register(
            F, SITE, SIG, true, armed > 0,
            if (armed > 0) "armed on $ACT ($armed methods)" else "no lifecycle method found",
        )
        Logger.i(TAG, "theme_store: armed=$armed")
    }
}

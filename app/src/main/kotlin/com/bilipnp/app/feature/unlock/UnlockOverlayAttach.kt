package com.bilipnp.app.feature.unlock

import android.os.Bundle
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * **把覆盖层接到播放页上**（2026-11-07）。
 *
 * ## 为什么必须有它
 *
 * 用户：「点其中一个线路没反应」。真机日志实证：
 *
 * ```
 * [unlock.overlay] play: no context, overlay not attached
 * [unlock.overlay] play: 覆盖层未挂载，线路已记录待 attach
 * ```
 *
 * 也就是说 [UnlockOverlayRegistry] 里那套「找 panel/c 容器 + attach」的实现**从来没被调用过**
 * —— 解析 tab 在详情页，覆盖层要挂在播放页的播放器容器上，而这条接线一直缺着。
 *
 * ## 接法（只读宿主视图树，不伪造对象）
 *
 * 两个播放页的 `onViewCreated` / `onResume` 的 **after**：
 *
 * | 页面 | 类 | 依据 |
 * |---|---|---|
 * | 番剧 / PGC | `com.bilibili.bangumi.ui.page.detail.playerV2.BangumiPlayerFragmentV2` | dex：`onViewCreated(View,Bundle)` idx 50072 |
 * | 普通视频 UGC | `tv.danmaku.bili.videopage.player.UgcPlayerFragment` | dex：`onViewCreated(View,Bundle)` idx 24371 |
 *
 * `view.post {}` 让宿主先完成这一轮布局（播放器容器 `panel/c` 是异步装配的），
 * 再由 [UnlockOverlayRegistry.attachFromFragmentView] 按类名在子树里找容器并挂上。
 * 幂等：已经挂着就 `bringToFront()`，不会重复建 WebView（重复建 = 两个 hls.js 抢同一条流）。
 */
internal object UnlockOverlayAttach {

    private const val TAG = "unlock.overlay"

    /**
     * 番剧 / PGC 播放页 Fragment（7.4.0）。
     *
     * ★ 9.18.0 状态（2026-11-10 dexsql 实测，dataset-1）：
     * `com.bilibili.bangumi.ui.page.detail.playerV2.BangumiPlayerFragmentV2` 精确查询 0 命中，
     * `playerV2` 包未见同义 Fragment；`onViewCreated` × `PlayerFragment` 全库搜索仅命中
     * live/ad/videospace/fasthybrid 四族，无 PGC 详情页候选。
     * **继任者未定位（待重定位）**——按模块纪律不猜名；9.18.0 上本钩将如实记 MISSED。
     */
    private const val PGC_PLAYER_FRAGMENT =
        "com.bilibili.bangumi.ui.page.detail.playerV2.BangumiPlayerFragmentV2"

    /**
     * 普通视频播放页 Fragment（7.4.0）。
     *
     * ★ 9.18.0 状态（2026-11-10 dexsql 实测）：`tv.danmaku.bili.videopage.*` 仅剩 34 类
     * （performance/watchlater/widget 公共件），`player` 子包整族消失；
     * 统一详情页 UnitedBizDetailsActivity 下的播放器形态待真机探针确认。
     * **继任者未定位（待重定位）**——按模块纪律不猜名；9.18.0 上本钩将如实记 MISSED。
     */
    private const val UGC_PLAYER_FRAGMENT = "tv.danmaku.bili.videopage.player.UgcPlayerFragment"

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val pgc = hookFragment(xp, cl, PGC_PLAYER_FRAGMENT, "onViewCreated")
        val pgcResume = hookFragment(xp, cl, PGC_PLAYER_FRAGMENT, "onResume")
        val ugc = hookFragment(xp, cl, UGC_PLAYER_FRAGMENT, "onViewCreated")
        val ugcResume = hookFragment(xp, cl, UGC_PLAYER_FRAGMENT, "onResume")
        val pgcConfig = hookFragment(xp, cl, PGC_PLAYER_FRAGMENT, "onConfigurationChanged")
        val ugcConfig = hookFragment(xp, cl, UGC_PLAYER_FRAGMENT, "onConfigurationChanged")
        // 2026-11-08 用户：「哔哩哔哩正在后台播放静音音频以保持运行状态」——
        // 覆盖层里的 WebView / ExoPlayer 在宿主退到后台后仍在放音，系统就把 App 标成
        // 「后台播放音频」。页面 onPause 时停掉我们自己的播放，onResume 再按原状态恢复。
        val pgcPause = hookFragment(xp, cl, PGC_PLAYER_FRAGMENT, "onPause")
        val ugcPause = hookFragment(xp, cl, UGC_PLAYER_FRAGMENT, "onPause")
        Logger.i(
            TAG,
            "overlay attach wired: pgc=$pgc/$pgcResume/$pgcPause ugc=$ugc/$ugcResume/$ugcPause " +
                "config=$pgcConfig/$ugcConfig",
        )
    }

    /**
     * hook 某个 Fragment 类的生命周期方法（after）。
     *
     * @param methodName `onViewCreated`（带 View 参数）或 `onResume`（无参）
     * @return true = 找到并挂上
     */
    private fun hookFragment(
        xp: XposedInterface,
        cl: ClassLoader,
        className: String,
        methodName: String,
    ): Boolean = runCatching {
        val cls = Class.forName(className, false, cl)
        val m = when (methodName) {
            "onViewCreated" -> cls.getDeclaredMethod("onViewCreated", View::class.java, Bundle::class.java)
            "onConfigurationChanged" -> cls.getDeclaredMethod(
                methodName, android.content.res.Configuration::class.java,
            )
            else -> cls.getDeclaredMethod(methodName)
        }
        xp.hook(m)
            .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
            .intercept { chain ->
                val out = chain.proceed()
                runCatching { tryAttach(chain.thisObject, methodName) }
                out
            }
        true
    }.onFailure {
        Logger.w(TAG, "attach hook $className#$methodName failed: " + it.javaClass.simpleName)
    }.getOrDefault(false)

    /** 拿到 Fragment 的 View，等宿主布局完成后再找容器挂覆盖层。 */
    private fun tryAttach(fragment: Any?, from: String) {
        // 2026-11-08：onPause 只做「暂停我们自己的播放」，不碰挂载/迁移逻辑。
        if (from == "onPause") {
            runCatching { UnlockOverlayRegistry.onHostPause() }
            return
        }
        val f = fragment ?: return
        val view = runCatching {
            f.javaClass.getMethod("getView").invoke(f) as? View
        }.getOrNull() ?: return
        view.post {
            runCatching {
                if (UnlockOverlayRegistry.isActiveOn(view)) {
                    // 同一播放页 resumed/config-change：只刷新位置，不重载视频。
                    UnlockOverlayRegistry.bindToPlayer(view)
                    runCatching { UnlockOverlayRegistry.onHostResume() }
                    return@runCatching
                }
                if (UnlockOverlayRegistry.isActive()) {
                    if (UnlockOverlayRegistry.current() != null) {
                        // 旋转造成的 Activity/Fragment 重建：迁移窗口但保留正在播的内容。
                        UnlockOverlayRegistry.rehost(view as ViewGroup, view.context)
                    } else {
                        // 全新番剧页面：旧线路不可带过去，重新等用户点线路。
                        UnlockOverlayRegistry.detach()
                    }
                }
                val host = UnlockOverlayRegistry.findPlayerContainer(view) ?: (view as? ViewGroup)
                val ok = if (host != null) {
                    UnlockOverlayRegistry.attach(host, view.context)
                    UnlockOverlayRegistry.bindToPlayer(host)
                    runCatching { UnlockOverlayRegistry.onHostResume() }
                    true
                } else false
                Logger.i(TAG, "attach from $from: $ok")
            }
        }
    }
}

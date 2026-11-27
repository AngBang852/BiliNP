package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.UposFeature
import com.bilipnp.app.feature.roam.UposPolicy
import com.bilipnp.app.feature.roam.UposSpeedTestAction
import com.bilipnp.app.ui.nativeui.UiNode

/**
 * 「解锁番剧限制 → UPOS 服务器」子页（2026-10-31 用户）。
 *
 * 用户两轮原话：
 * 1. 「UPOS 服务器应为一项点进去有各个服务器选项加一个顶部测速按钮
 *    一键对所有服务器测速并显示出来」；
 * 2. 「upos测速点了应该为下面的列表直接后面出速度而不是打开一个菜单，
 *    而且你这个是测的延迟应该还加上速度」。
 *
 * ⇒ 本页 = 顶部一行 **UPOS 服务器测速** + 下面每条官方线路一个圆点。
 * 点测速：**不弹窗**，跑完直接把 `延迟 · 速度` 拼到每个线路名后面（重绘本页）。
 */
internal object UposServerMenu {

    /** 父页那一行的摘要。 */
    internal fun summary(): String =
        UposPolicy.hostLabel(Prefs.string(Prefs.K_ROAM_UPOS_HOST))

    /** 子页本体：测速按钮 + 线路单选。 */
    internal fun body(ctx: Context): List<UiNode> = listOf(
        // ★ 2026-10-31 用户：「小字说明删了」⇒ 摘要留空，结果只体现在下面每行行尾。
        UiNode.Action(
            title = UposSpeedTestAction.TITLE_SPEED,
            key = "upos_speedtest",
            summary = "",
            run = { onSpeedTest(ctx) },
        ),
        radioNode(),
    )

    /**
     * 启动一轮测速；页面的 [UiNode.Action.run] 无法直接拿 `onChanged`，
     * 所以这里用 `UposRefresh` 这个极小的钩子回调让宿主重绘当前页。
     */
    private fun onSpeedTest(ctx: Context) {
        if (UposSpeedTestAction.isRunning()) {
            MenuKit.toast(ctx, UposSpeedTestAction.MSG_BUSY)
            return
        }
        MenuKit.toast(ctx, UposSpeedTestAction.MSG_TESTING)
        UposSpeedTestAction.testAsync {
            UposRefresh.hook?.invoke()
        }
    }

    /**
     * 线路单选节点。
     *
     * 选项 = 「不替换」+ 20 条官方线路；标签后面拼上缓存的 `延迟 · 速度`
     * （`ali（阿里）· 34ms · 8.2Mbps`）。没测过就不拼。
     */
    private fun radioNode(): UiNode {
        val speed = UposPolicy.decodeSpeedFull(Prefs.string(Prefs.K_ROAM_UPOS_SPEED_RESULT))
            .associateBy { it.first }
        val options = ArrayList<Pair<String, String>>()
        options.add("" to "不替换（用宿主原线路）")
        for (h in UposPolicy.HOSTS) {
            val r = speed[h.host]
            options.add(
                h.host to if (r != null) {
                    "${h.label} · ${UposSpeedTestAction.formatResult(r.second, r.third)}"
                } else {
                    h.label
                },
            )
        }
        return UiNode.Radio(
            // ★ 2026-10-31 用户：「upos服务器这个条目删了」——
            //   父页那一行已经叫「UPOS 服务器」，子页里再顶一个同名标题行是重复。
            //   title = "" ⇒ 渲染层不出标题行，直接就是 20 条圆点。
            title = "",
            key = Prefs.K_ROAM_UPOS_HOST,
            summary = "",
            options = options,
            read = { UposPolicy.parseHost(Prefs.string(Prefs.K_ROAM_UPOS_HOST)) },
            write = {
                Prefs.putLocal(Prefs.K_ROAM_UPOS_HOST, it)
                // 用户换了线路 ⇒ 复位熔断，给新域名一次机会（2026-11-01）
                UposFeature.resetTrip()
            },
        )
    }
}

/**
 * 页面重绘钩子。
 *
 * `UiNode.Action.run` 是无参 lambda，拿不到 `onChanged`；而测速是异步的，
 * 跑完必须让页面重绘才能把新结果贴到行尾。这里放一个静态钩子，
 * 由两端的渲染器在渲染前设置：
 * - 原生：`UiRenderer.render(..., onChanged = { NativeMenuView.refresh(...) })`
 * - WebUI：`MenuBridge` 渲染时设成「让页面重取 nodes」
 *
 * 没设置时（单测 / 未渲染）就是空操作 —— 所以必须有「进页面时现读缓存」兜底，
 * 也就是 [UposServerMenu.radioNode] 每次都从 Prefs 现读。
 */
internal object UposRefresh {
    @Volatile
    var hook: (() -> Unit)? = null
}

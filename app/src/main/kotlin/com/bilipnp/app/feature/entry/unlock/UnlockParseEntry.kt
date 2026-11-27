package com.bilipnp.app.feature.entry.unlock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「解析」入口的**极小开关层**（2026-11-06 安全重做）。
 *
 * 存在的唯一理由是让 `Module.kt` 里只多一行：
 *
 * ```kotlin
 * install("unlock.parse_tab") { UnlockParseEntry.installIfEnabled(this, cl) }
 * ```
 *
 * 放在 `FEATURE_ROAM` 的分支里、紧挨 `UnlockPlayInject` —— 两者本来就是同一组开关
 * （`unlock.on` 总闸 + `unlock.swap_play` 换源播放），关掉任意一个都不该出「解析」入口：
 * 用户明确关掉了换源，界面上却多出一个点不动的入口只会让人困惑。
 *
 * ## 2026-11-06 变更
 *
 * - 入口形态改为**详情页顶部 tab 条第三页（简介 / 评论 / 解析）**，实现见
 *   [UnlockParseTabEntry]（宿主原生页对 `premiere/c` + `PremiereFragment`，
 *   只往宿主根布局 addView 模块 View）。曾经的「底部按钮排插格」按用户要求删除；
 *   再上一版 hook `Fragment#onCreateView` 返回模块自建 View 的实现真机闪退、
 *   永久禁用 —— 为什么不能这么干（宿主生命周期假设 + 类身份问题）见
 *   [UnlockParseTabEntry] 文件头 §一。
 * - 不再要求独立开关 `unlock.parse_tab`：开关回归与换源播放一致。
 * - 判定与安装分离：
 *   - [enabled] 只读开关，不做任何 IO、不抛异常（菜单/诊断想复用也能直接调）；
 *   - [installIfEnabled] 关着时**登记「未装 + 原因」**而不是静默返回，
 *     否则真机报告里 `[roam] armed=x/y` 会看不出这个站点是被开关关掉的还是解析失败。
 *
 * ## 2026-11-06 番剧侧补齐
 *
 * 用户反馈「普通视频有，番剧反而没有，搞反了」——新增
 * [UnlockBangumiParseTabEntry]：番剧详情页 `BangumiDetailActivityV3` 的 tab 条走的是
 * 另一套控制器（`k0.q` + `view.j` FragmentPagerAdapter + `vm.g` 列表项），复用宿主
 * `OGVDetailPageWebFragment` 作占位页对，红线与普通视频版完全一致（不伪造宿主对象、
 * 不替换 onCreateView 返回值）。
 *
 * ## 2026-11-06 终版口径（用户原话：「还是普通视频有解析，但是普通视频不需要，
 * 番剧和影视都没有」）
 *
 * - **普通视频（UGC）侧停装**：[UnlockParseTabEntry.install] 调用已注释（下方
 *   installIfEnabled 里），代码保留备查/备恢复。理由：用户不要普通视频的解析 tab。
 * - **番剧 + 影视**都由 [UnlockBangumiParseTabEntry] 一份实现覆盖：dex 实证
 *   （dataset-12）电影/电视剧等 PGC 详情页与番剧共用 `BangumiDetailActivityV3`
 *   （路由 `bilibili://pgc/season/{season_id}` 族 → 生成器 `Bangumi#q0()` 返回该
 *   Activity），同一套 `k0.q` tab 机制，hook 天然覆盖。
 */
internal object UnlockParseEntry {

    /** 开关：与「启用换源播放」完全一致（`unlock.on` && `unlock.swap_play`）。 */
    fun enabled(): Boolean = runCatching {
        Prefs.bool(Prefs.K_UNLOCK_ON) && Prefs.bool(Prefs.K_UNLOCK_SWAP)
    }.getOrDefault(false)

    /**
     * 开着才装；关着或装失败都只留日志 + `HookRegistry` 条目，绝不向宿主抛异常。
     *
     * 两个入口彼此独立、各自隔离（任一 install 抛异常只影响自己那一侧）：
     * - [UnlockParseTabEntry] —— 普通视频详情页（`party/tab/b` 那条线）；
     * - [UnlockBangumiParseTabEntry] —— **番剧**详情页（`k0.q` + `view.j` + `vm.g`，
     *   见其文件头 §一；番剧是主要使用场景，2026-11-06 用户反馈补齐）。
     */
    fun installIfEnabled(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            UnlockBangumiParseTabEntry.skip("toggle off (unlock.on / unlock.swap_play)")
            return
        }
        // ── UGC 侧（UnlockParseTabEntry）**刻意不再安装**（2026-11-06 用户原话：
        // 「还是普通视频有解析，但是普通视频不需要，番剧和影视都没有」）：
        // 普通视频详情页不要「解析」tab，代码保留是为了番剧/影视侧复用其中
        // 已验证的宿主原生插页思路（premiere/c + PremiereFragment 页对），
        // 也方便日后用户反悔时一键恢复（把下面这行 runCatching 放开即可）。
        // runCatching { UnlockParseTabEntry.install(xp, cl) }
        //     .onFailure {
        //         Logger.e("unlock", "parse tab install failed", it)
        //         UnlockParseTabEntry.skip("install 异常：" + it.javaClass.simpleName)
        //     }
        runCatching { UnlockBangumiParseTabEntry.install(xp, cl) }
            .onFailure {
                Logger.e("unlock", "bangumi parse tab install failed", it)
                UnlockBangumiParseTabEntry.skip("install 异常：" + it.javaClass.simpleName)
            }
    }
}

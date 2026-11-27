package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit

/**
 * 「其他」页 —— 本模块专有，BiliRoamingX 没有对应页面。
 *
 * 历史（用户 m01185）：
 * 1. 「功能总闸（本模块额外项）」组（`master` / `feat.adblock` / `feat.roam` / `feat.compat`）
 *    已整组删除 —— 用户定案「这些开关根本不需要，要什么总阀」。
 *    这四个键仍留在 [Prefs] 里（内部依旧读），但**不再有任何 UI 入口**，默认值一律为开
 *    （`feat.roam` 的默认值本期从 false 改为 true，否则没有入口就永远打不开漫游功能），
 *    对用户而言等价于「没有总阀」。
 * 2. 「宿主异常兜底」组的四个 `compat.*` 开关按用户要求搬到各自对应的页面：
 *    「修复图文评论」「修复合集分P播放」「修复稍后再看」→ 视频详情页（[VideoMenu]）；
 *    「播放升级错误兜底」→ 播放器页（[PlayerMenu]）。
 */
internal object OtherMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "本模块额外项") {
            it(
                MenuKit.switchRow(
                    ctx, cl, Prefs.K_ROAM_SKIP_REWARD_AD, "跳过激励视频广告",
                    "自动跳过宿主各处的激励视频（看完才给奖励的那种）；上游没有这一项",
                ),
            )
        }
    }
}

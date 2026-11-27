package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.unlock.UnlockAction
import com.bilipnp.app.feature.unlock.UnlockSources

/**
 * 「解锁番剧」页（2026-11-05 重做，2026-11-06 按用户要求精简）。
 *
 * 用户 2026-11-06 原话：
 * 「源规则改名为解析线路，点进去为子页，显示每一条线路显示名称和地址可编辑可删除有添加输入框和保存按钮，
 *   内置源这个条目就不用了删掉，用内置播放器播放这个条目也删掉，说明和规则格式也删掉。」
 *
 * ⇒ 本页只保留：
 * - 解锁番剧（总开关）
 * - 启用换源播放（是否接管宿主 playView）
 * - 解析线路（点进去是子页：逐条线路的名称 + 地址，可改可删，可新增）
 * - 上次解析（诊断行）
 *
 * 「内置源 / 用内置播放器 / 说明 / 规则格式」四行已按用户要求删除。
 */
internal object UnlockMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        UnlockAction.attachToast { msg -> MenuKit.toast(ctx, msg) }
        MenuKit.section(screen, ctx, cl, "换源播放") {
            // 2026-11-08 用户：「解锁番剧开关名字改成解析入口」。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_UNLOCK_ON, "解析入口"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_UNLOCK_SWAP, "启用换源播放"))
            // ★ 2026-11-06 用户：「源规则改名为解析线路，点进去为子页」——
            //   原来这一行是 `UnlockAction.editSources`（弹 JSON 编辑框），
            //   现在与「UPOS 服务器」同构：一行入口 + 子页（[UnlockLinesMenu]），
            //   用户只填名称与接口地址，不再见 JSON。`UnlockAction.editSources` 因此不再被本行调用。
            it(
                MenuKit.nav(
                    ctx, cl,
                    "bilipnp_nav_unlock_lines",
                    "解析线路",
                    UnlockLinesMenu.summary(),
                    MenuKit.PAGE_UNLOCK_LINES,
                ),
            )
            // ★ 2026-11-06 用户：「不要菜单的备用入口」。
            //   原先这里在按钮排插格失败时放一行「解析当前视频」兜底，已被要求删除——
            //   入口只保留播放页那一格按钮，菜单不再多出任何行。
            // ★ 2026-11-08 用户：「上次解析这个现在就没必要显示了吧」⇒ 该诊断行删除。
            //   诊断信息仍在日志里（`unlock` tag），需要时看 logcat 即可。
        }
    }
}

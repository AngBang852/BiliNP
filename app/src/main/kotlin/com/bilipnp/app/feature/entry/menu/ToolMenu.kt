package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.CustomLinkAction
import com.bilipnp.app.feature.roam.CustomLinkPolicy
import com.bilipnp.app.feature.roam.DownloadThreadAction
import com.bilipnp.app.feature.roam.DownloadThreadPolicy
import com.bilipnp.app.feature.roam.UnlockAction
import com.bilipnp.app.feature.roam.VideoExportAction
import com.bilipnp.app.feature.roam.VideoExportPolicy

/**
 * 「工具」页 —— 对应 BiliRoamingX `biliroaming_setting_tool.xml`。
 *
 * 上游条目名与顺序照抄：
 * ```
 * 应用内打开链接 / 复制访问密钥 / 导出缓存视频
 * ```
 * 上游「复制访问密钥」复制的是当前账号 access_key —— 本模块对应的是解锁页那行的同一个
 * 访问密钥菜单（`UnlockAction.accessKeyMenu`），工具页再放一个入口，免得为了拿密钥还得
 * 翻回「解锁番剧限制」。
 *
 * 本模块额外项：「在外部浏览器打开链接」（上游没有，上游只做应用内 route）、
 * 「自定义同时缓存数」（上游没有，对应本模块的 `roam.custom_download_thread`）。
 */
internal object ToolMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-11-05 用户：「小字删掉…自定义同时缓存数开关删掉，点击进子页修改数量」
        //   本页所有 summary 一律留空；「自定义同时缓存数」从「开关 + 另一行去设置」合并成
        //   **一行可点**，点开就是原来的数字选择对话框。
        MenuKit.section(screen, ctx, cl, "工具") {
            it(
                PrefKit.infoRowClickable(
                    ctx, cl, "应用内打开链接", "",
                ) { CustomLinkAction.prompt(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            it(
                PrefKit.infoRowClickable(
                    ctx, cl, "复制访问密钥", "",
                ) { UnlockAction.accessKeyMenu(ctx) { msg -> MenuKit.toast(ctx, msg) } },
            )
            it(
                PrefKit.infoRowClickable(
                    ctx, cl, "导出缓存视频", "",
                ) { VideoExportAction.start(ctx) },
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_FORCE_BROWSER, "在外部浏览器打开链接"))
            it(
                PrefKit.infoRowClickable(
                    ctx, cl, "自定义同时缓存数",
                    DownloadThreadPolicy.label(
                        DownloadThreadPolicy.storedCount(
                            Prefs.int(Prefs.K_ROAM_DOWNLOAD_THREAD_COUNT, 0),
                        ),
                    ),
                ) { DownloadThreadAction.start(ctx) },
            )
        }
    }
}

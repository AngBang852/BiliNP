package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「杂项」页。
 *
 * 当前条目：关闭青少年模式弹窗 / 长按自由复制 / 链接可直接点击 /
 * 禁止App检查更新 / 净化开屏页面。
 *
 * 「主题」与「启动图」两组已迁到 [BeautyMenu]；「复制」组已合并为一个
 * 「长按自由复制」开关（`roam.comment_copy_enhance`）。
 * 已删除的功能菜单行与对应实现变更见提交记录与各 Feature KDoc。
 */
internal object MiscMenu {


    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        //   两段已整体迁移到 [BeautyMenu]，本页只剩「跨页面的零散开关」。
        // 2026-12-03 不再分「杂项 / 复制 / 更新」三张卡，合并成一张卡
        // （空标题 = 原生渲染器不画分组头）。
        MenuKit.section(screen, ctx, cl, "") {
            // 本页所有行的 summary 一律去掉，
            //   实现依据写在各自 Feature 的 KDoc 里（菜单只留条目名，不再挂解释）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_TEENAGERS_DIALOG, "关闭青少年模式弹窗"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_COMMENT_COPY_ENHANCE, "长按自由复制"))
            // ★ 2026-12-11 简介 / 评论 / 动态 / 空间简介里的灰色链接要能直接点开。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LINK_CLICKABLE, "链接可直接点击"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_BLOCK_UPDATE, "禁止App检查更新"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PURIFY_SPLASH, "净化开屏页面"))
            // 2026-12-20：离线缓存并发上限（从「视频详情页」迁来）。
            val cacheLabels = arrayOf<CharSequence>("不改（跟随宿主）", "1", "2", "3", "4", "5")
            val cacheValues = arrayOf<CharSequence>("0", "1", "2", "3", "4", "5")
            it(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_ROAM_OFFLINE_MAX_CONCURRENT,
                    "同时缓存数量（下限）",
                    cacheLabels, cacheValues,
                    read = { Prefs.string(Prefs.K_ROAM_OFFLINE_MAX_CONCURRENT, "0") },
                    bodyTitle = "",
                ) { picked -> Prefs.putLocal(Prefs.K_ROAM_OFFLINE_MAX_CONCURRENT, picked) },
            )
            // 2026-12-20：缓存视频导出（列表 + 导出方式 + 执行）。
            it(MenuKit.nav(ctx, cl, "cache_export", "缓存视频导出", "", MenuKit.PAGE_CACHE_EXPORT))
        }

        //   最后一项搬走后「始终启用功能」组只剩一行说明（不够「分组 ≥2 项」），
        //   整组下线：带主题的应用图标 / 按应用设定语言 / APP卸载时保留数据 三项
        // 早前已删除，图标/语言类结构项本模块改不了。
    }


}

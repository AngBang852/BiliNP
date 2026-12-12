package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs

/**
 * 「杂项」页 —— 对应 BiliRoamingX `biliroaming_setting_misc.xml`。
 *
 * 上游条目名与分组照抄（清单 `_scratch_brx/BiliRoamingX-菜单全清单.txt` 第 280–340 行）：
 * ```
 * 关闭青少年模式弹窗 / 隐藏关注按钮 / 文本折叠控制 / 按需下载组件库 / 原生音乐通知样式 /
 * 数量精确展示 / 自动领取卡券及经验 / 调整显示大小 / 显示AV号 / 允许三方APP访问私有存储 /
 * 禁用AVIF图像格式 / 禁止采集隐私信息 / 禁用打开非官方网页警告
 * [组] 主题   启用自制主题 / 导入自制主题配置
 * [组] 复制   长按自由复制
 * [组] 分享   去你大爷的小程序
 * [组] 启动图  替换启动Logo / 强制满屏启动图
 * [组] 更新   允许检查预构建包更新 / 净化开屏页面
 * [组] 始终启用功能  带主题的应用图标 / 开屏页背景色跟随深色模式 / 按应用设定语言 / APP卸载时保留数据
 * ```
 * 上游有、而 7.4.0 没有实现点的项，写成 `PrefKit.infoRow` 的**只读说明行**，小字直接写明实测证据（不再留可点的「还没实现」占位）。
 *
 * ★ 2026-11-05 用户定案删除 5 行（清单里保留对照，代码里已无入口）：
 * `隐藏关注按钮`、`调整显示大小`、`带主题的应用图标`、`按应用设定语言`、`APP卸载时保留数据`。
 * **键与实现全部保留**（`K_ROAM_HIDE_FOLLOW_BUTTON` / `K_ROAM_DISPLAY_SCALE` 及各自 Feature），
 * 要恢复只需把行加回本文件对应位置。
 *
 * ★ 2026-12-03 用户定案删除 8 项（菜单行、配置键、装钩、实现文件一并移除）：
 * `按需下载组件库`、`原生音乐通知样式`、`允许三方APP访问私有存储`、`禁止采集隐私信息`、
 * `禁用打开非官方网页警告`、`自动跳过激励广告`、`净化分享链接`、`去你大爷的小程序`。
 * 「分享」组随之整组下线；`roam.skip_reward_ad` 在「其他」页的同名入口也一并删除。
 *
 * ★ 2026-12-03 第二轮：删除 `自动领取卡券及经验` 与 `显示AV号`（键、实现、单测一并移除）；
 * 「去除长按复制」与「长按自由复制」合并为一个 `长按自由复制`（`roam.comment_copy_enhance`）。
 *
 * 行序规则：2026-12-03 用户定案不再分「杂项 / 复制 / 更新」三张卡，全部合并成一张卡，
 * 顺序 = 关闭青少年模式弹窗 → 长按自由复制 → 禁止App检查更新 → 净化开屏页面。
 * 本模块独有项（对话框背景模糊、复制三态说明、SplashPolicy 状态行等）挂在同类项正下方或本组末尾。
 *
 * 已归位：「启动图」组改成 替换启动Logo → 启动图图片 → 强制满屏启动图（与上游
 * custom_splash → custom_splash_logo → full_splash 一致，此前是倒序）；「开屏页背景色跟随深色模式」
 * 就是上游 `prefs_follow_dark`，属于「始终启用功能」组，已从启动图组移回。
 *
 * 已知缺口（上游有、本模块没有对应实现，不新增键以免出现僵尸开关）：`skin_json_pref`（主题 JSON 直填）、
 * `custom_update`（自定义更新源）、`prefs_themed_icon`（上游「始终启用功能」组的第二条图标项）。
 *
 * 「复制」组：2026-12-03 用户定案把「去除长按复制」与「长按自由复制」合并成**一个**
 * 「长按自由复制」开关（`roam.comment_copy_enhance`）：长按文本复制时吞掉原写入并弹出
 * 「自由复制内容」对话框，可自由选择正文。旧 `roam.comment_copy` / `roam.copy_comment`
 * 两个键随合并一并删除，不再保留静默拦截或复制后弹框的独立形态。
 */
internal object MiscMenu {


    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-11-05 用户：「把杂项里的主题和启动图功能移过来（到美化页）」
        //   两段已整体迁移到 [BeautyMenu]，本页只剩「跨页面的零散开关」。
        // 2026-12-03 用户：不再分「杂项 / 复制 / 更新」三张卡，合并成一张卡
        // （空标题 = 原生渲染器不画分组头）。
        MenuKit.section(screen, ctx, cl, "") {
            // ★ 2026-11-05 用户：「小字删掉，做功能实现」——本页所有行的 summary 一律去掉，
            //   实现依据写在各自 Feature 的 KDoc 里（菜单只留条目名，不再挂解释）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_TEENAGERS_DIALOG, "关闭青少年模式弹窗"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_COMMENT_COPY_ENHANCE, "长按自由复制"))
            // ★ 2026-12-11 用户：简介 / 评论 / 动态 / 空间简介里的灰色链接要能直接点开。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_LINK_CLICKABLE, "链接可直接点击"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_BLOCK_UPDATE, "禁止App检查更新"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PURIFY_SPLASH, "净化开屏页面"))
        }

        // ★ 2026-11-05 用户：「开屏页背景色跟随深色模式移到美化里」。
        //   最后一项搬走后「始终启用功能」组只剩一行说明（不够「分组 ≥2 项」），
        //   整组下线：带主题的应用图标 / 按应用设定语言 / APP卸载时保留数据 三项
        //   早前已按用户要求删除，图标/语言类结构项本模块改不了。
    }


}

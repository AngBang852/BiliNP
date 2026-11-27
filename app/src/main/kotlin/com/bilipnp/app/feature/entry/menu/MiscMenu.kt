package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.DisplayScalePolicy
import com.bilipnp.app.feature.roam.SplashAction
import com.bilipnp.app.feature.roam.SplashFeature
import com.bilipnp.app.feature.roam.SplashPolicy
import com.bilipnp.app.feature.roam.TextFoldFeature
import com.bilipnp.app.feature.roam.TextFoldPolicy
import com.bilipnp.app.feature.roam.ThemeColorAction
import com.bilipnp.app.feature.roam.ThemeColorFeature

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
 * 行序规则（用户 m00068）：主组 13 条照上游声明顺序，之后依次 `[组] 主题` → `[组] 复制` →
 * `[组] 分享` → `[组] 启动图` → `[组] 更新` → `[组] 始终启用功能`，组内同样照上游顺序；
 * 本模块独有项（对话框背景模糊、复制三态说明、SplashPolicy 状态行等）挂在同类项正下方或本组末尾。
 *
 * 已归位：「启动图」组改成 替换启动Logo → 启动图图片 → 强制满屏启动图（与上游
 * custom_splash → custom_splash_logo → full_splash 一致，此前是倒序）；「开屏页背景色跟随深色模式」
 * 就是上游 `prefs_follow_dark`，属于「始终启用功能」组，已从启动图组移回。
 *
 * 已知缺口（上游有、本模块没有对应实现，不新增键以免出现僵尸开关）：`skin_json_pref`（主题 JSON 直填）、
 * `custom_update`（自定义更新源）、`prefs_themed_icon`（上游「始终启用功能」组的第二条图标项）。
 *
 * 「复制」组：上游只有一个开关（`comment_copy_enhance`），其分组摘要说明「禁用长按评论/动态/
 * 视频简介复制到剪切板」是同一件事的两半。本模块把三个键（`roam.comment_copy` /
 * `roam.comment_copy_enhance` / `roam.copy_comment`）收敛成**一个四态循环行**，避免同一件事
 * 出现三行、彼此状态还能矛盾（评审 3.1 的 P0 项）。
 */
internal object MiscMenu {


    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        // ★ 2026-11-05 用户：「把杂项里的主题和启动图功能移过来（到美化页）」
        //   两段已整体迁移到 [BeautyMenu]，本页只剩「跨页面的零散开关」。
        MenuKit.section(screen, ctx, cl, "杂项") {
            // ★ 2026-11-05 用户：「小字删掉，做功能实现」——本页所有行的 summary 一律去掉，
            //   实现依据写在各自 Feature 的 KDoc 里（菜单只留条目名，不再挂解释）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_TEENAGERS_DIALOG, "关闭青少年模式弹窗"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ON_DEMAND_COMPONENTS, "按需下载组件库"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_MUSIC_NOTIFICATION, "原生音乐通知样式"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_AUTO_COUPON, "自动领取卡券及经验"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ENABLE_AV, "显示AV号"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_ALLOW_PRIVATE_STORAGE, "允许三方APP访问私有存储"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_DISALLOW_PRIVACY, "禁止采集隐私信息"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DISABLE_WEBVIEW_ALERT, "禁用打开非官方网页警告"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SKIP_REWARD_AD, "自动跳过激励广告"))
        }

        MenuKit.section(screen, ctx, cl, "复制") {
            // ★ 2026-11-05 用户：「你看漫游x怎么实现的？这两能是相斥的么？」
            //   ⇒ 不是互斥，是**依赖**。上游 `biliroaming_setting_misc.xml`：
            //     `comment_copy`（去除长按复制）= 把宿主的复制弹窗闷掉，目的是减少误触；
            //     `comment_copy_enhance`（长按自由复制）带 `android:dependency="comment_copy"`，
            //     表示「闷掉之后改弹一个自定义框让你自由选文本」——只在上一项打开时才成立。
            //   所以两个键各自独立保存，不做互斥联动。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_COMMENT_COPY, "去除长按复制"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_COMMENT_COPY_ENHANCE, "长按自由复制"))
        }

        MenuKit.section(screen, ctx, cl, "分享") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PURIFY_SHARE, "净化分享链接"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_MINI_PROGRAM, "去你大爷的小程序"))
        }

        MenuKit.section(screen, ctx, cl, "更新") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_BLOCK_UPDATE, "禁止App检查更新"))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_PURIFY_SPLASH, "净化开屏页面"))
        }

        // ★ 2026-11-05 用户：「开屏页背景色跟随深色模式移到美化里」。
        //   最后一项搬走后「始终启用功能」组只剩一行说明（不够「分组 ≥2 项」），
        //   整组下线：带主题的应用图标 / 按应用设定语言 / APP卸载时保留数据 三项
        //   早前已按用户要求删除，图标/语言类结构项本模块改不了。
    }


}

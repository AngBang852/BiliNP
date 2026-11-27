package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.entry.PrefKit
import com.bilipnp.app.feature.roam.BlockColorfulPolicy
import com.bilipnp.app.feature.roam.PlayLimitPolicy
import com.bilipnp.app.feature.roam.TextListAction

/**
 * 「视频详情页」页 —— 对应 BiliRoamingX `biliroaming_setting_customize_video_detail.xml`。
 *
 * 上游条目名与顺序照抄，但 ★ 2026-10-23 用户定案：**删掉重复/无效项**。
 *
 * ## 本轮删除（用户：「视频详情页有很多重复的项目看一下多的删掉」）
 *
 * | 条目 | 删除理由 |
 * | --- | --- |
 * | 替换竖版视频 | 用户明确要求删（7.4.0 找不到可靠触发点） |
 * | 隐藏竖屏按钮 | 用户明确要求删 |
 * | 竖屏模式视频过滤 | 同一竖屏专题，随上面两项一起清 |
 * | 竖屏模式按关键词过滤 | 同上 |
 * | 竖屏模式页面样式 | 同上；且本项早已标注「7.4.0 无法生效」（宿主不读该 pref 键） |
 * | 视频下方推荐列表（合并开关） | **功能重复**：它自称「等价于上三项的合并开关」，与「仅UP主投稿视频」+「移除所有内容」完全重叠 |
 * | 评论关键词过滤说明 | 纯说明行，没有可操作控件 |
 * | 移除充电专属视频 | 纯说明行（7.4.0 无判据），没有可操作控件 |
 *
 * ## 保留结构（4 组）
 *
 * ```
 * [视频详情页] 自动点赞 / 笔记图片长按预览保存 / 解除播放限制 / 移除视频浮窗 /
 *              屏蔽弹幕氛围反馈 / 屏蔽关注UP主引导 / 移除充电按钮 / 屏蔽直播预约横幅 /
 *              隐藏活动标签 / 不锁定屏幕旋转方向 / 时间点空降 / 恢复旧版弹幕设置面板 /
 *              移除推广 / 移除视频下方的分集列表 / 仅UP主投稿视频 / 移除所有内容 /
 *              按关键词过滤（视频下方推荐）/ 外部视频下载器 / 外部下载器包名
 * [评论]       屏蔽评论引导 / 屏蔽评论氛围反馈 / 屏蔽评论区 / 报告评论审查结果 /
 *              允许非会员用户上传GIF动图 / 屏蔽仅"@xxx"评论 / 屏蔽UP主带货评论 /
 *              评论关键词过滤 / 评论关键词按正则解释 / 按评论等级过滤 / 修复图文评论
 * [广告]       屏蔽番剧页面广告 / 屏蔽开通大会员提示 / 移除UP主大会员标识 / 移除UP主荣誉/认证标识
 * [其它]       禁止自动订阅合集 / 强制旧版收藏逻辑 / 屏蔽彩色弹幕 /
 *              伪装未处于多窗口模式 / 修复合集分P播放 / 修复稍后再看
 * ```
 */
internal object VideoMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        MenuKit.section(screen, ctx, cl, "视频详情页") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_AUTO_LIKE, "自动点赞", ""))
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_SAVE_IMAGE, "笔记图片长按预览保存", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_UNLOCK_PLAY_LIMIT, PlayLimitPolicy.TITLE, ""),
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RM_CMD_DMS, "移除视频浮窗", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_DM_FEEDBACK, "屏蔽弹幕氛围反馈", ""))
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_VIDEO_BLOCK_FAN_GUIDE, "屏蔽关注UP主引导", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_COMPAT_CHARGE_ENTRY, "移除充电按钮", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_LIVE_ORDER, "屏蔽直播预约横幅", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_VIDEO_HIDE_ACTIVITY_TAB, "隐藏活动标签", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_NOLOCK_ORIENTATION, "不锁定屏幕旋转方向", ""),
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_DM_TIME_AIRBORNE, "时间点空降", ""))
            // 2026-10-29 用户要求删除：「恢复旧版弹幕设置面板」——菜单行下线。
            // 底层键 K_ROAM_DM_OLD_PANEL 与消费点保留（默认关 = 零行为），需要时可经配置导入打开。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RELATE_PROMO, "移除推广", ""))
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RM_UGC_SEASON, "移除视频下方的分集列表", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_VIDEO_RELATE_ONLY_AV, "仅UP主投稿视频", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_VIDEO_RELATE_NOTHING, "移除所有内容", ""),
            )
            it(
                PrefKit.infoRow(ctx, cl, "按关键词过滤（视频下方推荐）", ""),
            )
            // 2026-10-29 用户要求删除：「外部视频下载器」与「外部下载器包名」两行下线。
            // 底层键仍然有效（K_ROAM_EXTERNAL_DOWNLOADER / _PKG），需要时可经配置导入打开。
        }

        MenuKit.section(screen, ctx, cl, "评论") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_COMMENT_GUIDE, "屏蔽评论引导", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_COMMENT_FEEDBACK, "屏蔽评论氛围反馈", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_BLOCK_COMMENT, "屏蔽评论区", ""))
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_COMMENT_CHECK, "报告评论审查结果", ""),
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_UNLOCK_GIF, "允许非会员用户上传GIF动图", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_COMMENT_ONLYAT, "屏蔽仅“@xxx”评论", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_COMMENT_GOODS, "屏蔽UP主带货评论", ""))
            it(
                PrefKit.infoRowClickable(ctx, cl, "评论关键词过滤", "") {
                    TextListAction.prompt(
                        ctx, Prefs.K_ADBLOCK_COMMENT_KEYWORDS, "评论关键词过滤",
                        "每行一个关键词；清空 = 不过滤",
                    ) { msg -> MenuKit.toast(ctx, msg) }
                },
            )
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_COMMENT_REGEX, "评论关键词按正则解释", ""))
            it(
                MenuKit.cycleRow(
                    ctx, cl, Prefs.K_ADBLOCK_COMMENT_LEVEL, "按评论等级过滤",
                    arrayOf<CharSequence>("不过滤", "等级 2", "等级 4", "等级 6", "等级 8"),
                    arrayOf<CharSequence>("0", "2", "4", "6", "8"),
                    Prefs.int(Prefs.K_ADBLOCK_COMMENT_LEVEL, 0).toString(),
                ) { Prefs.putLocal(Prefs.K_ADBLOCK_COMMENT_LEVEL, it) },
            )
            // 上游没有这一条：宿主异常兜底里唯一与「评论」同类的项，按用户 m00068 挂在本组末尾。
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_COMPAT_COMMENT_IMAGE, "修复图文评论", ""),
            )
        }

        MenuKit.section(screen, ctx, cl, "广告") {
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_BLOCK_BANGUMI_ADS, "屏蔽番剧页面广告", ""))
            // 2026-11-06 用户：「视频详情页加上屏蔽开通大会员提示的项目和开关」（无上游对应项，
            // hook 点取证与降级见 VipTipFeature 文件头：ViewReply#getVipActive 置空）。
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RM_VIP_TIP, "屏蔽开通大会员提示", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_RM_UP_VIP_LABEL, "移除UP主大会员标识", ""))
            it(MenuKit.switchRow(ctx, cl, Prefs.K_ADBLOCK_HONOR, "移除UP主荣誉/认证标识", ""))
        }

        MenuKit.section(screen, ctx, cl, "其它") {
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_NO_AUTO_SUBSCRIBE, "禁止自动订阅合集", ""),
            )
            // 2026-10-29 用户要求删除：「强制旧版收藏逻辑」与「伪装未处于多窗口模式」两行下线。
            // 底层键 K_ROAM_FORCE_OLD_FAV / K_ROAM_PLAYER_FAKE_MULTIWINDOW 与消费点保留。
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_ROAM_BLOCK_COLORFUL_DM, BlockColorfulPolicy.TITLE, ""),
            )
            // 上游 video_detail 到此为止；以下两条宿主异常兜底是上游没有的项，挂本组末尾。
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_COMPAT_UGC_SEASON_MULTIPART, "修复合集分P播放", ""),
            )
            it(
                MenuKit.switchRow(ctx, cl, Prefs.K_COMPAT_WATCH_LATER, "修复稍后再看", ""),
            )
        }
    }
}

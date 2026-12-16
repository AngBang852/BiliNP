package com.bilipnp.app.feature.sponsor

/**
 * 单个分类的处理方式。
 *
 * （`Settings.kt:26` 的 `CategoryMode`），原方案写成"9 个分类独立开关"
 * 属于语义退化（验收评审 BLOCKER-6）。
 *
 * 「完全重构」重构的是**结构**，不是**行为**：四态必须原样保留。
 */
enum class CategoryMode {
    /** 自动跳过。 */
    AUTO_SKIP,

    /** 不自动跳，在进度条上标注，用户点一下才跳。 */
    MANUAL_SKIP,

    /** 只在进度条上显示色块提示，不提供跳转。 */
    SHOW_OVERLAY,

    /** 完全忽略该分类，连标注都不画。 */
    DISABLED,
    ;

    companion object {
        fun fromName(name: String?, fallback: CategoryMode): CategoryMode =
            entries.firstOrNull { it.name == name } ?: fallback
    }
}

/**
 * `categorySummary()` + `Settings.kt:304-314` 的 `DEFAULT_CATEGORY_MODES`）。
 *
 * ★ 指出功能面没摸全）：
 *    padding/music_offtopic = AUTO_SKIP、filler = DISABLED。
 *
 * 因为用户看到的、以及 bsbsb.top 生态实际流通的就是这套。
 */
enum class SponsorCategory(
    val key: String,
    val label: String,
    val defaultMode: CategoryMode,
    /** 短标签：Toast/进度条标记等窄空间用（自拟，语义跟随 label）。 */
    val shortLabel: String,
) {
    // ★★ 2026-11-01 「设置里的分类名称按照浏览器的分类来啊，赞助/恰饭、无偿/自我推广、
    //   独家访问/抢先体验等这些」。
    //     `public/_locales/zh_CN/messages.json` 的 `category_*` 键，逐个核对过）。
    //   括号里是原自拟文案，留作对照：
    SPONSOR("sponsor", "赞助/恰饭", CategoryMode.AUTO_SKIP, "赞助"),
    // 原：付费推广、推荐和直接广告 / 赞助片段
    SELFPROMO("selfpromo", "无偿/自我推广", CategoryMode.MANUAL_SKIP, "自我推广"),
    // 原：捐赠、会员、周边或无偿推广
    INTERACTION("interaction", "三连/互动提醒", CategoryMode.MANUAL_SKIP, "三连提醒"),
    // 原：点赞、投币、关注等提醒 / 互动提醒
    INTRO("intro", "过场/开场动画", CategoryMode.MANUAL_SKIP, "开场动画"),
    // 原：没有实际内容的过场或开场动画 / 过场
    OUTRO("outro", "鸣谢/结束画面", CategoryMode.MANUAL_SKIP, "结束画面"),
    // 原：没有实际内容的致谢或片尾画面 / 片尾
    PREVIEW("preview", "回顾/概要", CategoryMode.SHOW_OVERLAY, "回顾"),
    // 原：回顾、概要或稍后内容的预告 / 预告
    FILLER("filler", "离题闲聊/玩笑", CategoryMode.DISABLED, "离题"),
    // 原：对理解主题非必需的离题内容 / 离题内容
    PADDING("padding", "填充内容/前黑/后黑", CategoryMode.AUTO_SKIP, "填充内容"),
    // 原：黑屏或与主体无关的填充画面 / 填充画面
    MUSIC_OFFTOPIC("music_offtopic", "音乐:非音乐部分", CategoryMode.AUTO_SKIP, "非音乐"),
    // 原：音乐视频中的非音乐部分

    // ---- ★ 2026-10-31 补三项（审计发现 9/12，用户批 1）----------------------
    //   两个都在，只是语义不同（padding=黑屏填充，poi_highlight=精彩时刻单点）。
    JUMPSCARE("jumpscare", "惊吓片段", CategoryMode.AUTO_SKIP, "惊吓"),
    POI_HIGHLIGHT("poi_highlight", "精彩时刻/重点", CategoryMode.MANUAL_SKIP, "精彩时刻"),
    EXCLUSIVE_ACCESS("exclusive_access", "独家访问/抢先体验", CategoryMode.SHOW_OVERLAY, "独家访问"),
    ;

    companion object {
        private val byKey = entries.associateBy { it.key }

        fun of(key: String): SponsorCategory? = byKey[key]
    }
}

package com.bilipnp.app.core.config

/**
 * 配置 schema（2026-12-31 审核修复 P2-2：从 Prefs.kt 整体搬出，KEY_WHITELIST + DEFAULTS + 值域/限流常量）。
 *
 * - [KEY_WHITELIST]：可写键白名单（弹窗/外部通道只能写这里面的键）；
 * - [DEFAULTS]：冷启动默认值表（BLOCKER-3：每个键必须有明确默认值）；
 * - 值域上限 / 写限流阈值。
 * [Prefs] 保留同名委托 / const 别名，调用方零改动。
 */
object PrefsSchema {

    val KEY_WHITELIST: Set<String> = setOf(
        PrefsKeys.K_MASTER, PrefsKeys.K_FEAT_ADBLOCK, PrefsKeys.K_FEAT_SPONSOR, PrefsKeys.K_FEAT_COMPAT,
        PrefsKeys.K_FEAT_ROAM, PrefsKeys.K_DECODER_MODE,
        PrefsKeys.K_SPONSOR_MIN_SECONDS, PrefsKeys.K_SPONSOR_SKIP_ON_SEEK, PrefsKeys.K_SPONSOR_NOTIFY_SKIPPED, 
        PrefsKeys.K_SPONSOR_NOTIFY_ERROR, PrefsKeys.K_SPONSOR_SKIP_BTN_DURATION,
        PrefsKeys.K_SPONSOR_PROGRESS_MARKERS,
        PrefsKeys.K_SPONSOR_PRIVATE_ID, PrefsKeys.K_SPONSOR_USERNAME,
        PrefsKeys.K_SPONSOR_STATS_COUNT, PrefsKeys.K_SPONSOR_STATS_SAVED_MS,
        PrefsKeys.K_SPONSOR_STATS_BY_CATEGORY, PrefsKeys.K_SPONSOR_CONTRIBUTION_CACHE,
        PrefsKeys.K_SPONSOR_TRACK_VIEW, PrefsKeys.K_SPONSOR_USER_INFO_CACHE, PrefsKeys.K_SPONSOR_MUTE,
        PrefsKeys.K_SPONSOR_DANMAKU_SKIP, PrefsKeys.K_SPONSOR_WHITELIST, PrefsKeys.K_SPONSOR_LOCK_CACHE,
        PrefsKeys.K_SPONSOR_THUMB_LABEL, PrefsKeys.K_SPONSOR_DEFAULT_CATEGORY,
        PrefsKeys.K_SPONSOR_SERVER_CUSTOM, PrefsKeys.K_SPONSOR_SERVER_OFF, PrefsKeys.K_SPONSOR_SERVER_ACTIVE,
        PrefsKeys.K_SPONSOR_SERVER_ON_CUSTOM,
        PrefsKeys.K_ADBLOCK_HONOR, PrefsKeys.K_ADBLOCK_LIVE_ORDER, PrefsKeys.K_ADBLOCK_RELATE_PROMO,
        PrefsKeys.K_ADBLOCK_VIDEO_RELATE_CLEAN, PrefsKeys.K_ADBLOCK_VIDEO_RESERVATION,
        PrefsKeys.K_ADBLOCK_COMMENT_ONLYAT, PrefsKeys.K_ADBLOCK_COMMENT_GOODS,
        PrefsKeys.K_ADBLOCK_COMMENT_FEEDBACK,
        PrefsKeys.K_ADBLOCK_DM_FEEDBACK,
        PrefsKeys.K_ADBLOCK_SEARCH_TYPES,
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_TRENDING, PrefsKeys.K_ADBLOCK_SEARCH_HIDE_DISCOVER,
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT, PrefsKeys.K_ADBLOCK_SEARCH_CLEAN,
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_FEEDBACK,
        PrefsKeys.K_ADBLOCK_BLOCK_BANGUMI_ADS,
        PrefsKeys.K_ADBLOCK_RM_VIP_TIP,
        PrefsKeys.K_HOME_RM_SEARCH_TEXT,
        PrefsKeys.K_ROAM_UNLOCK_GIF,
        PrefsKeys.K_ROAM_OFFLINE_MAX_CONCURRENT,
        PrefsKeys.K_OFFLINE_EXPORT_MODE, PrefsKeys.K_OFFLINE_EXPORT_PICKED,
        PrefsKeys.K_ADBLOCK_DISABLE_AVIF,
        PrefsKeys.K_ROAM_FORCE_OLD_FAV,
        PrefsKeys.K_ROAM_DISABLE_P2P_UPLOAD,
                PrefsKeys.K_ADBLOCK_COMMENT_GUIDE, PrefsKeys.K_ADBLOCK_WORD_SEARCH,
        PrefsKeys.K_ADBLOCK_PURIFY_GAME, PrefsKeys.K_ADBLOCK_PURIFY_REDDOT,
        PrefsKeys.K_ADBLOCK_RM_CMD_DMS, PrefsKeys.K_ADBLOCK_RM_UGC_SEASON,
    PrefsKeys.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, PrefsKeys.K_ADBLOCK_BLOCK_PAUSE_AD, PrefsKeys.K_ADBLOCK_BLOCK_VIDEO_MENTIONS,
        PrefsKeys.K_ADBLOCK_HOME_TABS,
        PrefsKeys.K_ADBLOCK_RM_UP_VIP_LABEL, PrefsKeys.K_ADBLOCK_RM_MY_VIP_BANNER, PrefsKeys.K_ADBLOCK_BLOCK_UPDATE,
        PrefsKeys.K_ADBLOCK_SPACE_KEYS,
        PrefsKeys.K_COMPAT_PLAYER_UNITE, PrefsKeys.K_COMPAT_CHARGE_ENTRY,
        PrefsKeys.K_ROAM_RELATE_MODE, PrefsKeys.K_ROAM_DYN_HIDE_UP_RECOMMEND, PrefsKeys.K_ROAM_DYN_HIDE_PROMO,
        PrefsKeys.K_ROAM_DYN_HIDE_FREQUENT_REDDOT, 
        PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_TOP, PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_TOPIC,
        PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_UP, PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_LIVE,
        PrefsKeys.K_ROAM_HOME_NO_AUTO_REFRESH, PrefsKeys.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE,
        PrefsKeys.K_ROAM_DM_TIME_AIRBORNE, PrefsKeys.K_ROAM_DM_OLD_PANEL, PrefsKeys.K_ROAM_DM_AI_SUBTITLE,
        PrefsKeys.K_ROAM_DM_REMEMBER_LOSSLESS, PrefsKeys.K_ROAM_DM_NO_AUTO_NEXT, PrefsKeys.K_ROAM_DM_NO_SEGMENTED,
        PrefsKeys.K_VIDEO_BLOCK_FAN_GUIDE, PrefsKeys.K_VIDEO_HIDE_ACTIVITY_TAB,
        PrefsKeys.K_ROAM_SPACE_IGNORE_BLACKLIST,
        PrefsKeys.K_ROAM_SPACE_HIDE_SHOP_ENTRY, PrefsKeys.K_ROAM_SPACE_HIDE_SHOP_TAB,
        PrefsKeys.K_ROAM_SPACE_HIDE_CHARGE_QA, PrefsKeys.K_ROAM_SPACE_HIDE_GUARD, PrefsKeys.K_ROAM_SPACE_HIDE_CHARGE_BUTTON, PrefsKeys.K_ROAM_SPACE_HIDE_RESERVATION,
        PrefsKeys.K_ROAM_COMMENT_CHECK, PrefsKeys.K_ROAM_LIVE_MAX_QN, PrefsKeys.K_ROAM_FIX_SPACE,
        PrefsKeys.K_ROAM_DRAWER_STYLE, PrefsKeys.K_ROAM_MINE_HIDE,
        PrefsKeys.K_ROAM_COMMENT_COPY_ENHANCE,
        PrefsKeys.K_ROAM_LINK_CLICKABLE,
        PrefsKeys.K_ROAM_SAVE_COVER,
        PrefsKeys.K_ROAM_HOME_BLOCK_SATISFACTION,
        PrefsKeys.K_ROAM_SAVE_IMAGE,
        PrefsKeys.K_ROAM_PLAYBACK_SPEED, PrefsKeys.K_ROAM_PLAYBACK_SPEED_VALUE, 
        PrefsKeys.K_ROAM_PLAYER_DEFAULT_SPEED, PrefsKeys.K_ROAM_PLAYER_LONG_PRESS_SPEED,
        PrefsKeys.K_ROAM_UPOS_STABLE_CDN, 
        PrefsKeys.K_ROAM_SPLASH_LOGO_URL, PrefsKeys.K_ROAM_SPLASH_IMAGE_URL, PrefsKeys.K_ROAM_SPLASH_FORCE_FULL, PrefsKeys.K_ROAM_SPLASH_DARK_BG,
    PrefsKeys.K_ROAM_SPLASH_LOGO_ON, PrefsKeys.K_ROAM_SPLASH_IMAGE_ON, PrefsKeys.K_ROAM_SPLASH_MOTION,
        PrefsKeys.K_ROAM_LIVE_FLOAT, 
        PrefsKeys.K_ROAM_LIVE_HIDE_INTERACT, PrefsKeys.K_ROAM_LIVE_HIDE_POPULARITY,
        PrefsKeys.K_ROAM_LIVE_HIDE_GIFT, PrefsKeys.K_ROAM_LIVE_HIDE_FANS_CLUB,
        PrefsKeys.K_ROAM_LIVE_HIDE_SHOPPING, PrefsKeys.K_ROAM_LIVE_HIDE_MORE, PrefsKeys.K_ROAM_LIVE_HIDE_FLOWER, PrefsKeys.K_ROAM_LIVE_HIDE_HELP_PLAY, PrefsKeys.K_ROAM_LIVE_HIDE_LINK_MIC, PrefsKeys.K_ROAM_LIVE_HIDE_RANK,
        PrefsKeys.K_ROAM_PURIFY_LIVE_POPUPS, PrefsKeys.K_ROAM_LIVE_PURIFY_TYPES,
        PrefsKeys.K_ROAM_REMOVE_LIVE_WATERMARK,
        PrefsKeys.K_ROAM_ADD_BANGUMI, PrefsKeys.K_ROAM_ADD_MOVIE, PrefsKeys.K_ROAM_ADD_KOREA,
        PrefsKeys.K_ROAM_BLOCK_TIPS,
        PrefsKeys.K_ROAM_HIDE_PLAYER_FOLLOW, PrefsKeys.K_ROAM_HIDE_PLAYER_RECOMMEND,
        PrefsKeys.K_ROAM_HIDE_PLAYER_SHOP,
        PrefsKeys.K_ROAM_MUSIC_ON,
        PrefsKeys.K_ROAM_MUSIC_LYRIC_SOURCE, PrefsKeys.K_ROAM_MUSIC_QUALITY,
        PrefsKeys.K_ROAM_MUSIC_SHOW_TITLE, PrefsKeys.K_ROAM_MUSIC_START_LYRICS, PrefsKeys.K_ROAM_MUSIC_DEFAULT_PAGE,
        PrefsKeys.K_ROAM_MUSIC_LYRIC_MODE, PrefsKeys.K_ROAM_MUSIC_DEFAULT_FAV_ID, PrefsKeys.K_ROAM_MUSIC_DEFAULT_FAV_NAME,
        PrefsKeys.K_ROAM_MUSIC_HIDDEN_FAV_IDS,
        PrefsKeys.K_ROAM_HIDE_BOTTOM_ENABLED,
        PrefsKeys.K_ROAM_HIDE_BOTTOM_ITEMS,
        PrefsKeys.K_ROAM_BOTTOM_ORDER,
        PrefsKeys.K_ROAM_BOTTOM_REPLACE,
        PrefsKeys.K_ROAM_BOTTOM_ADDED,
        PrefsKeys.K_ROAM_BOTTOM_RESTORED,
        PrefsKeys.K_ROAM_BOTTOM_PURIFY_REDDOT,
        PrefsKeys.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR,
        PrefsKeys.K_ROAM_BOTTOM_LIQUID_DOCK,
        PrefsKeys.K_ROAM_HIDE_TOP_TABS,
        PrefsKeys.K_ROAM_DRAWER,
        PrefsKeys.K_ROAM_HIDDEN,
        PrefsKeys.K_ROAM_CUSTOM_THEME_ENABLED,
        PrefsKeys.K_ROAM_CUSTOM_THEME,
        PrefsKeys.K_ROAM_THEME_JSON,
        PrefsKeys.K_ROAM_SKIN,
        PrefsKeys.K_ROAM_DISABLE_FESTIVAL_THEME,
        PrefsKeys.K_ROAM_IMMERSIVE_NAV,
    PrefsKeys.K_ROAM_PURIFY_SPLASH,
        PrefsKeys.K_MAINT_FORCE_RESCAN, PrefsKeys.K_MAINT_DEBUG, 
    )

    /**
     * 值域上限。
     *
     * ★ 2026-11-08 真机事故：原来 1000 字符 —— 而「自制主题」的皮肤 JSON 一份 3~30KB，
     *   `putLocal` 直接判定超界丢弃 ⇒ **主题从来没被真正保存过**（表现：导入后没效果、
     *   主题库永远是空的、下载完就"不见了"）。这里放宽到 256KB，足够装几十份装扮。
     *   仍然保留上限：防止误写入超大 blob 撑爆 SharedPreferences。
     */
    internal const val MAX_STRING_LEN = 256 * 1024
    internal const val MAX_STRSET_ITEMS = 64
    internal const val MAX_STRSET_ITEM_LEN = 200

    /** 写限流：30 次 / 5 秒。 */
    internal const val MAX_WRITES = 30
    internal const val WRITE_WINDOW_MS = 5000L

    /**
     * 冷启动默认值表（BLOCKER-3）。
     *
     * 约定：**功能类默认关**（用户没开过就不该有行为变化），
     * **联网类默认关**（涉第三方数据出站，§5.2 S1）。
     */
    internal val DEFAULTS: Map<String, Any> = mapOf(
        PrefsKeys.K_MASTER to true,
        PrefsKeys.K_FEAT_ADBLOCK to true,
        PrefsKeys.K_FEAT_SPONSOR to true,
        PrefsKeys.K_FEAT_COMPAT to true,
        // 漫游总闸：删掉「功能总闸」组后本键没有任何 UI 入口，
        // 故默认值由 false 改为 true —— 否则新装用户永远打不开漫游类功能（各 roam.* 子开关仍默认关）。
        PrefsKeys.K_FEAT_ROAM to true,
        // 统计默认 0；私有 ID/用户名默认空 = 未生成/未设置
        PrefsKeys.K_SPONSOR_MIN_SECONDS to 1,
        PrefsKeys.K_SPONSOR_SKIP_ON_SEEK to true,
        PrefsKeys.K_SPONSOR_NOTIFY_SKIPPED to true,
        PrefsKeys.K_SPONSOR_NOTIFY_ERROR to false,
        PrefsKeys.K_SPONSOR_SKIP_BTN_DURATION to "segment",
        PrefsKeys.K_SPONSOR_PROGRESS_MARKERS to true,
        PrefsKeys.K_SPONSOR_PRIVATE_ID to "",
        PrefsKeys.K_SPONSOR_USERNAME to "",
        PrefsKeys.K_SPONSOR_STATS_COUNT to 0L,
        PrefsKeys.K_SPONSOR_STATS_SAVED_MS to 0L,
        PrefsKeys.K_SPONSOR_STATS_BY_CATEGORY to "",
        PrefsKeys.K_SPONSOR_CONTRIBUTION_CACHE to "",
        PrefsKeys.K_SPONSOR_TRACK_VIEW to true,
        PrefsKeys.K_SPONSOR_MUTE to true,
        PrefsKeys.K_SPONSOR_DANMAKU_SKIP to false,
        PrefsKeys.K_SPONSOR_WHITELIST to "",
        PrefsKeys.K_SPONSOR_LOCK_CACHE to "",
        PrefsKeys.K_SPONSOR_THUMB_LABEL to false,
        PrefsKeys.K_SPONSOR_SERVER_CUSTOM to "",
        PrefsKeys.K_SPONSOR_SERVER_OFF to "",
        PrefsKeys.K_SPONSOR_SERVER_ACTIVE to "",
        PrefsKeys.K_SPONSOR_SERVER_ON_CUSTOM to true,
        PrefsKeys.K_SPONSOR_DEFAULT_CATEGORY to "sponsor",
        PrefsKeys.K_SPONSOR_USER_INFO_CACHE to "",
        // 去广告子项：跟随 feat.adblock（默认 true），单独关闭是用户主动行为
        PrefsKeys.K_ADBLOCK_HONOR to true,
        PrefsKeys.K_ADBLOCK_LIVE_ORDER to true,
        PrefsKeys.K_ADBLOCK_RELATE_PROMO to true,
        PrefsKeys.K_ADBLOCK_VIDEO_RELATE_CLEAN to false,
        PrefsKeys.K_ADBLOCK_VIDEO_RESERVATION to false,
        // 评论过滤：默认全关（装上即无行为变化，BLOCKER-3）
        PrefsKeys.K_ADBLOCK_COMMENT_ONLYAT to false,
        PrefsKeys.K_ADBLOCK_COMMENT_GOODS to false,
        PrefsKeys.K_ADBLOCK_COMMENT_FEEDBACK to false,
        PrefsKeys.K_ADBLOCK_DM_FEEDBACK to false,
        PrefsKeys.K_ROAM_ALSO_RELATE to false,
        // 过滤推荐内容：三道「开关 + 上限下限」的开关（区间本身是字符串键，不登记类型）
        "roam.home.types" to "",
        "roam.home.title" to "",
        "roam.home.reason" to "",
        "roam.home.up" to "",
        "roam.home.uids" to "",
        "roam.home.categories" to "",
        "roam.home.channels" to "",
        "roam.home.dur_filter" to false,
        "roam.home.dur_range" to "",
        "roam.home.play_filter" to false,
        "roam.home.play_range" to "",
        "roam.home.comment_filter" to false,
        "roam.home.comment_range" to "",
        "roam.home.like_filter" to false,
        "roam.home.like_range" to "",
        "roam.home.types_enabled" to true,
        "roam.home.kw_title_enabled" to true,
        "roam.home.kw_up_enabled" to true,
        "roam.home.kw_categories_enabled" to true,
        "roam.home.kw_channels_enabled" to true,
        "roam.home.title_regex" to false,
        "roam.home.reason_regex" to false,
        "roam.home.up_regex" to false,
        "roam.home.seen_rnames" to "",
        // 动态类型过滤：默认空 = 关（装上即无行为变化，BLOCKER-3）
        PrefsKeys.K_ROAM_DYN_HIDE_UP_RECOMMEND to false,
        PrefsKeys.K_ROAM_DYN_HIDE_PROMO to false,
        PrefsKeys.K_ROAM_DYN_HIDE_FREQUENT_REDDOT to false,
        // 热门净化三件套：默认空 = 关
        PrefsKeys.K_ROAM_HOT_ITEMS to "",
        // 搜索过滤：默认全关（装上即无行为变化，BLOCKER-3）
        PrefsKeys.K_ADBLOCK_SEARCH_TYPES to "",
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_TRENDING to false,
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_DISCOVER to false,
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT to false,
        PrefsKeys.K_ADBLOCK_SEARCH_CLEAN to false,
        PrefsKeys.K_ADBLOCK_SEARCH_HIDE_FEEDBACK to false,
        // 番剧页面广告 / 视频详情页大会员提示 / GIF 上传：默认关（装上即无行为变化，BLOCKER-3）
        PrefsKeys.K_ADBLOCK_BLOCK_BANGUMI_ADS to false,
        PrefsKeys.K_ADBLOCK_RM_VIP_TIP to false,
        PrefsKeys.K_HOME_RM_SEARCH_TEXT to false,
        PrefsKeys.K_ROAM_UNLOCK_GIF to false,
        PrefsKeys.K_ROAM_OFFLINE_MAX_CONCURRENT to "0",
        PrefsKeys.K_OFFLINE_EXPORT_MODE to "raw",
        PrefsKeys.K_OFFLINE_EXPORT_PICKED to "",
        PrefsKeys.K_ADBLOCK_DISABLE_AVIF to false,
        PrefsKeys.K_ROAM_FORCE_OLD_FAV to false,
        PrefsKeys.K_ROAM_DISABLE_P2P_UPLOAD to false,
        // 批1净化补全：默认全关（BLOCKER-3）
        PrefsKeys.K_ADBLOCK_COMMENT_GUIDE to false,
        PrefsKeys.K_ADBLOCK_WORD_SEARCH to false,
        PrefsKeys.K_ADBLOCK_PURIFY_GAME to false,
        PrefsKeys.K_ADBLOCK_PURIFY_REDDOT to false,
        PrefsKeys.K_ADBLOCK_HOME_TABS to "",
        PrefsKeys.K_ADBLOCK_RM_CMD_DMS to false,
    PrefsKeys.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER to false,
    PrefsKeys.K_ADBLOCK_BLOCK_PAUSE_AD to false,
    PrefsKeys.K_ADBLOCK_BLOCK_VIDEO_MENTIONS to false,
        PrefsKeys.K_ADBLOCK_RM_UGC_SEASON to false,
        PrefsKeys.K_ADBLOCK_RM_UP_VIP_LABEL to false,
        PrefsKeys.K_ADBLOCK_RM_MY_VIP_BANNER to false,
        PrefsKeys.K_ADBLOCK_BLOCK_UPDATE to false,
        PrefsKeys.K_ROAM_RELATE_MODE to "off",
        // 动态标签栏八项：默认全关（装上即无行为变化，BLOCKER-3）
        PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_TOP to false,
        PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_TOPIC to false,
        PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_UP to false,
        PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_LIVE to false,
        PrefsKeys.K_ROAM_HOME_NO_AUTO_REFRESH to false,
        PrefsKeys.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE to false,
        PrefsKeys.K_ROAM_DM_TIME_AIRBORNE to false,
        PrefsKeys.K_ROAM_DM_OLD_PANEL to false,
        PrefsKeys.K_ROAM_DM_AI_SUBTITLE to false,
        PrefsKeys.K_ROAM_DM_REMEMBER_LOSSLESS to false,
        PrefsKeys.K_ROAM_DM_NO_AUTO_NEXT to false,
        PrefsKeys.K_ROAM_DM_NO_SEGMENTED to false,
        PrefsKeys.K_VIDEO_BLOCK_FAN_GUIDE to false,
        PrefsKeys.K_VIDEO_HIDE_ACTIVITY_TAB to false,
        PrefsKeys.K_ROAM_SPACE_IGNORE_BLACKLIST to false,
        PrefsKeys.K_ROAM_SPACE_HIDE_SHOP_ENTRY to false,
        PrefsKeys.K_ROAM_SPACE_HIDE_SHOP_TAB to false,
        PrefsKeys.K_ROAM_SPACE_HIDE_CHARGE_QA to false,
        PrefsKeys.K_ROAM_SPACE_HIDE_GUARD to false,
        PrefsKeys.K_ROAM_SPACE_HIDE_CHARGE_BUTTON to false,
        PrefsKeys.K_ROAM_SPACE_HIDE_RESERVATION to false,
        PrefsKeys.K_ROAM_COMMENT_CHECK to false,
        PrefsKeys.K_ROAM_LIVE_MAX_QN to false,
        PrefsKeys.K_ROAM_FIX_SPACE to false,
        // 生成字幕：默认关（BLOCKER-3 —— 装上即无行为变化；原本这一行是灰字占位，没有键）
        PrefsKeys.K_ROAM_DANMAKU_WEIGHT to 0,
        PrefsKeys.K_ROAM_PLAYER_FAKE_MULTIWINDOW to false,
        PrefsKeys.K_ROAM_LIVE_DOUBLE_PAUSE to false,
        PrefsKeys.K_ROAM_LIVE_NO_SWITCH to false,
        PrefsKeys.K_ROAM_TEENAGERS_DIALOG to false,
        PrefsKeys.K_ROAM_DIALOG_BLUR to false,
        PrefsKeys.K_ROAM_DRAWER_STYLE to "off",
        PrefsKeys.K_ROAM_MINE_HIDE to "",
        // 批次7 复制治理：单开关「长按自由复制」，默认关（BLOCKER-3 —— 装上即无任何行为变化）
        PrefsKeys.K_ROAM_COMMENT_COPY_ENHANCE to false,
        // 链接可直接点击：默认关（装上即无任何行为变化）
        PrefsKeys.K_ROAM_LINK_CLICKABLE to false,
        // 长按封面保存封面：默认关
        PrefsKeys.K_ROAM_SAVE_COVER to false,
        // 移除视频满意度调查弹窗（退出播放回到首页卡片上的「您对该视频的内容满意吗？」）：默认关
        PrefsKeys.K_ROAM_HOME_BLOCK_SATISFACTION to false,
        // 批次7 · 自定义链接：动作行，存"上次输入的深链"，空 = 未设置
        // 批次7 E 区图片保存：开关，默认关（BLOCKER-3 —— 装上即无任何行为变化）
        PrefsKeys.K_ROAM_SAVE_IMAGE to false,
        // 批次7 E 区「自定义同时缓存数」：开关默认关（BLOCKER-3）；数值默认 1 = 宿主原值
        // 批次7 · 漫游开关注册表补齐：全部默认关（BLOCKER-3）
        PrefsKeys.K_ROAM_PLAYBACK_SPEED to false,
        // 批次8 ⚠️10：记住的倍速（raw-bits Long，0 = 未记录）+ 默认倍速（字符串档位，"0" = 不覆盖）
        PrefsKeys.K_ROAM_PLAYBACK_SPEED_VALUE to 0L,
        // 2026-12-26 审核修复：新倍速档位补入类型/默认值表，供 ConfigCommandFile/备份 schema 使用。
        PrefsKeys.K_ROAM_PLAYER_DEFAULT_SPEED to "0",
        PrefsKeys.K_ROAM_PLAYER_LONG_PRESS_SPEED to "0",
        PrefsKeys.K_ROAM_UPOS_STABLE_CDN to false,
        // 批次8 第八段：MISSED 复验后补做的 7 项（全部默认关 / 空，联网类不新增）
        PrefsKeys.K_ROAM_SPLASH_LOGO_URL to "",
        PrefsKeys.K_ROAM_SPLASH_IMAGE_URL to "",
        PrefsKeys.K_ROAM_SPLASH_LOGO_ON to false,
    PrefsKeys.K_ROAM_SPLASH_IMAGE_ON to false,
    PrefsKeys.K_ROAM_SPLASH_MOTION to false,
    PrefsKeys.K_ROAM_SPLASH_FORCE_FULL to false,
        PrefsKeys.K_ROAM_SPLASH_DARK_BG to false,
        PrefsKeys.K_ROAM_LIVE_FLOAT to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_INTERACT to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_POPULARITY to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_GIFT to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_FANS_CLUB to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_SHOPPING to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_MORE to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_FLOWER to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_HELP_PLAY to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_LINK_MIC to false,
        PrefsKeys.K_ROAM_LIVE_HIDE_RANK to false,
        PrefsKeys.K_ROAM_PURIFY_LIVE_POPUPS to false,
        PrefsKeys.K_ROAM_LIVE_PURIFY_TYPES to "",
        PrefsKeys.K_ROAM_REMOVE_LIVE_WATERMARK to false,
        // 批次8 · A 区（解锁/解析类）：开关一律默认关，服务器/密钥一律默认空（不内置任何第三方服务器）
        PrefsKeys.K_ROAM_ADD_BANGUMI to false,
        PrefsKeys.K_ROAM_ADD_MOVIE to false,
        PrefsKeys.K_ROAM_ADD_KOREA to false,
        PrefsKeys.K_ROAM_BLOCK_TIPS to false,
        PrefsKeys.K_ROAM_HIDE_PLAYER_FOLLOW to false,
        PrefsKeys.K_ROAM_HIDE_PLAYER_RECOMMEND to false,
        PrefsKeys.K_ROAM_HIDE_PLAYER_SHOP to false,
        PrefsKeys.K_ROAM_MUSIC_ON to false,
        PrefsKeys.K_ROAM_MUSIC_LYRIC_SOURCE to "auto",
        PrefsKeys.K_ROAM_MUSIC_QUALITY to 0,
        PrefsKeys.K_ROAM_MUSIC_SHOW_TITLE to true,
        PrefsKeys.K_ROAM_MUSIC_START_LYRICS to false,
        PrefsKeys.K_ROAM_MUSIC_DEFAULT_PAGE to 0,
        PrefsKeys.K_ROAM_MUSIC_LYRIC_MODE to 0,
        PrefsKeys.K_ROAM_MUSIC_DEFAULT_FAV_ID to 0L,
        PrefsKeys.K_ROAM_MUSIC_DEFAULT_FAV_NAME to "",
        PrefsKeys.K_ROAM_MUSIC_HIDDEN_FAV_IDS to "",
        PrefsKeys.K_DECODER_MODE to "auto",
        // 视频补帧（2026-12-09）：默认关、强度 35%（30% 太弱看不见，50% 在快速横摇镜头
        // 会出现明显双重曝光，35% 是「能看出平滑、又不出鬼影」的折中）、源帧率下限 20。
        PrefsKeys.K_ROAM_MEMC_ON to false,
        PrefsKeys.K_ROAM_MEMC_ALPHA to "35",
        PrefsKeys.K_ROAM_MEMC_FPS to "20",
        // 插帧方式：默认光流（-09 明确要升级到光流）
        PrefsKeys.K_ROAM_MEMC_MODE to "flow",
        // 视频超分：默认关、跟随屏幕分辨率
        PrefsKeys.K_ROAM_SR_ON to false,
        PrefsKeys.K_ROAM_SR_TARGET to "native",
        // 当前记住的会员档（0 = 没选；只在面板选档时写入，见 QualityFeature.remember）
        // 开启会员音频（杜比 / Hi-Res）：默认关（BLOCKER-3）
        PrefsKeys.K_ROAM_HIDE_BOTTOM_ENABLED to false,
        PrefsKeys.K_ROAM_HIDE_BOTTOM_ITEMS to "",
        PrefsKeys.K_ROAM_BOTTOM_ORDER to "",
        PrefsKeys.K_ROAM_BOTTOM_REPLACE to "",
        PrefsKeys.K_ROAM_BOTTOM_ADDED to "",
        PrefsKeys.K_ROAM_BOTTOM_RESTORED to false,
        PrefsKeys.K_ROAM_BOTTOM_PURIFY_REDDOT to false,
        PrefsKeys.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR to false,
        PrefsKeys.K_ROAM_BOTTOM_LIQUID_DOCK to false,
        PrefsKeys.K_ROAM_HIDE_TOP_TABS to "",
        // 移动我的页面到侧边栏：默认关
        PrefsKeys.K_ROAM_DRAWER to false,
        PrefsKeys.K_ROAM_HIDDEN to false,
        PrefsKeys.K_ROAM_CUSTOM_THEME_ENABLED to false,
        PrefsKeys.K_ROAM_CUSTOM_THEME to "",
    // 2026-11-10：装扮库 / 主题仓库的分页与缓存键（不在白名单里的键会被 putLocal 丢弃）
    "roam.skinlib_page" to 0,
    "roam.repo_page" to 0,
    "roam.repo_query" to "",
    "roam.skinlib_query" to "",
    "roam.repo_names" to "",
    "roam.repo_loading" to false,
    // 2026-11-10：自动拉列表失败过就不再自动重试（否则「拉→空→刷新→再拉」无限循环）
    "roam.repo_auto_failed" to false,
    // 2026-11-11：在线装扮目录 + 结构版本（版本升级时旧缓存整份作废，
    // 老缓存里混着 dlc_act 收藏集活动，点开全是「查不到」）
    "roam.skin_catalog" to "",
    "roam.skin_catalog_ver" to 0,
    // 2026-11-11：本地表情库（把装扮自带的整套表情存下来，按图片发送用）
    "roam.local_emotes" to "",
    // 2026-11-12：当前「已应用」的表情包名（面板里排在最前面）
    "roam.emoji_applied_pack" to "",
    // 2026-11-11：最近使用的本地表情（URL 换行分隔，面板「最近使用」页）
    "roam.local_emotes_recent" to "",
    // 2026-11-11：收藏集目录库（搜索词 / 页码 / 排序 / 上次刷新时间）
    "roam.dcard_query" to "",
    "roam.dcard_page" to 0,
    "roam.dcard_sort" to 0,
    "roam.dcard_index_at" to 0L,
    // 2026-11-11：本地装扮库的排序档位
    "roam.skinlib_sort" to 0,
    "roam.import_text" to "",
    "roam.detail_cache" to "",
    "roam.space_bg_url" to "",
    "roam.play_icon_url" to "",
    "roam.thumbup_url" to "",
    // 2026-11-12：本地空间头图（只本机生效：把 /x/v2/space 里的头图 URL 换成 file://）
    "roam.space_bg_local_on" to false,
    "roam.space_bg_local_file" to "",
    "roam.splash_images" to "",
    // 2026-11-12：当前启动图的名称 / 来源（页面「当前启动图」行显示）
    "roam.splash_cur_name" to "",
    "roam.splash_cur_source" to "",
    "roam.on.pendant" to false,
    "roam.on.space_bg" to false,
    "roam.on.comment_bg" to false,
    "roam.on.emoji" to false,
    "roam.on.thumbup" to false,
    "roam.on.play_icon" to false,
    "roam.on.loading" to false,
    "roam.on.card" to false,
    "roam.list.pendant" to "",
    "roam.list.space_bg" to "",
    "roam.list.comment_bg" to "",
    "roam.list.emoji" to "",
    "roam.list.card" to "",
    "roam.list.thumbup" to "",
    "roam.list.loading" to "",
    "roam.list.play_icon" to "",
    "roam.emoji_pack_url" to "",
        PrefsKeys.K_ROAM_THEME_JSON to "",
        PrefsKeys.K_ROAM_SKIN to false,
        PrefsKeys.K_ROAM_DISABLE_FESTIVAL_THEME to false,
        PrefsKeys.K_ROAM_IMMERSIVE_NAV to false,
    PrefsKeys.K_ROAM_PURIFY_SPLASH to false,
        // 项A：默认**不**追加 zh_converter=t2cn —— 该参数是未验证的服务端契约（审查 F5），
        // 而项目惯例是「联网类默认关」；关掉时补的轨只是换语言标签，正文仍是繁体。
        // 项B：字幕样式默认全关/零值（0 = 不覆盖宿主原值）
        // 逐项开关（2026-10-31）：默认全关 = 不覆盖宿主原值
        // 用户空间自定义键集：默认空 = 仅移除 adV2 广告位
        PrefsKeys.K_ADBLOCK_SPACE_KEYS to "",
        // 图文评论修复：默认关（BLOCKER-3，出站 API 请求类功能）
        PrefsKeys.K_COMPAT_PLAYER_UNITE to false,
        PrefsKeys.K_COMPAT_CHARGE_ENTRY to false,
        // 批次6 维护项：重扫标志默认 false
        PrefsKeys.K_MAINT_FORCE_RESCAN to false,
        // 调试模式总闸：默认关 = 只写 INFO/WARN/ERROR 基础日志；调试设施需手动打开。
        PrefsKeys.K_MAINT_DEBUG to false,
    )
}

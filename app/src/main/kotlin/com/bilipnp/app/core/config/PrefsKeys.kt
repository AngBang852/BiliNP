package com.bilipnp.app.core.config

/**
 * 配置键常量表（2026-12-31 审核修复 P2-2：从 Prefs.kt 整体搬出，190 个 `K_*` 常量 + 注释）。
 *
 * 只是键名与说明；读写逻辑仍在 [Prefs]。[Prefs] 里保留了同名的 `const val K_X = PrefsKeys.K_X`
 * 别名，调用方（`Prefs.K_XXX`）零改动。
 */
object PrefsKeys {

    // ---- key 白名单（技术方案 §4.1.4）----------------------------------------
    const val K_MASTER = "master"

    const val K_FEAT_ADBLOCK = "feat.adblock"

    const val K_FEAT_SPONSOR = "feat.sponsor"

    const val K_FEAT_COMPAT = "feat.compat"

    const val K_FEAT_ROAM = "feat.roam"

    /**
     * - K_SPONSOR_MIN_SECONDS：最短跳过时长（秒，Int；`activeBy` 过滤语义）；
     * - 通知类：已跳过 / 发现片段（系统 Toast，仅 feat.sponsor+sponsor.net 下才会发生）；
     * - K_SPONSOR_PRIVATE_ID：36 位私有 ID（提交/投票身份，空 = 未生成）；
     * - K_SPONSOR_USERNAME：公开用户名（setUsername API，空 = 未设置）；
     * - 统计类：本地跳过次数 / 累计节省毫秒（putLocal 记录，菜单只读展示）。
     */
    const val K_SPONSOR_MIN_SECONDS = "sponsor.min_seconds"

    const val K_SPONSOR_SKIP_ON_SEEK = "sponsor.skip_on_seek"

    const val K_SPONSOR_NOTIFY_SKIPPED = "sponsor.notify.skipped"

    const val K_SPONSOR_NOTIFY_ERROR = "sponsor.notify.error"

    /**
     * 「跳过」按钮的显示时长（2026-11-02 ）。
     *
     * 取值：`segment`（跟随片段时长，片段结束才消失）/ `5s` / `3s`。
     * 只影响**手动跳过按钮**在屏幕上停留多久，不影响跳转逻辑本身。
     */
    const val K_SPONSOR_SKIP_BTN_DURATION = "sponsor.skip_button.duration"

    const val K_SPONSOR_PROGRESS_MARKERS = "sponsor.ui.markers"

    const val K_SPONSOR_PRIVATE_ID = "sponsor.private_id"

    const val K_SPONSOR_USERNAME = "sponsor.username"

    const val K_SPONSOR_STATS_COUNT = "sponsor.stats.count"

    const val K_SPONSOR_STATS_SAVED_MS = "sponsor.stats.saved_ms"

    /**
     * 本地统计的**按分类分列**半边（`SponsorStats` 紧凑编码：`key=count:savedMs;…`）。
     *
     * 为什么不是 9 分类 × 2 键：白名单/默认值表会被撑成两倍，推送通道也要逐键写。
     * 单键 + 纯函数编解码等价，且 JVM 侧可穷举测。
     */
    const val K_SPONSOR_STATS_BY_CATEGORY = "sponsor.stats.by_category"

    /** 贡献数据（`getViewsForUser`/`getSavedTimeForUser`）的最近一次拉取结果，展示用缓存。 */
    const val K_SPONSOR_CONTRIBUTION_CACHE = "sponsor.contribution.cache"

    /**
     *
     * 打开后每次成功跳过都会 `POST /api/viewedVideoSponsorTime` 一次 ——
     * 服务端据此累加片段的 `views` 和用户的 `viewCount`。
     * 这是个**匿名计数**请求（只带片段 UUID，不带任何用户 ID），但毕竟还是出站，
     */
    const val K_SPONSOR_TRACK_VIEW = "sponsor.track_view"

    /**
     *
     * 服务端标注 `actionType == "mute"` 的片段**不跳过**，只把音量压到 0
     */
    const val K_SPONSOR_MUTE = "sponsor.mute"

    /**
     *
     * B 站观众在弹幕里刷「空降 03:20」「正片 05:12」这类时间点提示 ——
     * 打开后播放开始时自动跳到被提到最多的那个时间点（只跳一次）。
     *
     * 匹配「右滑5下」那类），它依赖播放器手势层，7.4.0 侧没有可靠锚点。
     */
    const val K_SPONSOR_DANMAKU_SKIP = "sponsor.danmaku_skip"

    /**
     *
     * 换行分隔的 mid（纯数字）。名单里的 UP 主，其视频**完全不做空降**。
     * 用 mid 不用名字：UP 主能改名，mid 不会变。
     */
    const val K_SPONSOR_WHITELIST = "sponsor.whitelist"

    /**
     * 片段**锁定分类**的最近一次查询结果缓存（`/api/lockCategories`，2026-11-01 第二批）。
     *
     * 存一行文本（「广告 已被服务端锁定：原因」）。**只展示，不改变行为** ——
     * 服务端不下发的片段客户端拿不到，绕过锁定既无意义也无技术可行性。
     */
    const val K_SPONSOR_LOCK_CACHE = "sponsor.lock.cache"

    /**
     * `fullVideoLabelsOnThumbnailsMode` 的最小版本）。
     *
     * 打开后，首页推荐流的卡片封面上会有一个分类角标（「赞助片段」「过场」…），
     * 这样用户在**点进去之前**就知道这条视频有没有可跳过的片段。
     *
     * 数据走轻量端点 `GET /api/videoLabels/<hash前4位>`（实测 82 字节/前缀块），
     * 本地按前缀缓存 1 小时。默认**关** —— 这是会联网的功能，得用户自己开。
     */
    const val K_SPONSOR_THUMB_LABEL = "sponsor.thumb_label"

    /**
     * **服务器连接**（2026-11-04，。
     *
     * 三个键：
     * - `sponsor.server.custom`：用户自定义的 API 根（空 = 不用），形如 `https://example.com`；
     * - `sponsor.server.off`：被**停用**的节点（换行分隔的 base），官方主站不可停用；
     * - `sponsor.server.active`：上次成功过的节点（下次优先用它，避免每次从坏节点等超时）。
     */
    const val K_SPONSOR_SERVER_CUSTOM = "sponsor.server.custom"

    const val K_SPONSOR_SERVER_OFF = "sponsor.server.off"

    const val K_SPONSOR_SERVER_ACTIVE = "sponsor.server.active"

    /**
     * **单个节点的启用开关**。
     *
     * 键 = `sponsor.server.on.<host[:port]>`；自定义那一格固定用 [K_SPONSOR_SERVER_ON_CUSTOM]
     * —— 否则用户改个地址开关状态就丢了。**未写过 = 启用**（见 `SponsorServer.isEnabled`）。
     */
    const val K_SPONSOR_SERVER_ON_PREFIX = "sponsor.server.on."

    /** 自定义地址那一格的固定开关键。 */
    const val K_SPONSOR_SERVER_ON_CUSTOM = "sponsor.server.on.custom"

    /**
     * **播放器底部按钮标记时用的默认分类**（2026-11-01）。
     *
     * 也就是标完再选）。本模块在手机上没地方做「标完再选」，所以直接取这个键的值，
     * 默认 `sponsor`（广告）—— 那是绝大多数人要标的。
     */
    const val K_SPONSOR_DEFAULT_CATEGORY = "sponsor.default_category"

    /**
     * 用户公开资料的缓存（`GET /api/userInfo` 的一行摘要，2026-10-31 补）。
     *
     * 比 [K_SPONSOR_CONTRIBUTION_CACHE] 多出声誉 / VIP / 警告数。
     * 存成一行文本而不是 JSON：菜单只展示，不需要结构化回读。
     */
    const val K_SPONSOR_USER_INFO_CACHE = "sponsor.user_info.cache"

    /**
     * 去广告子项（2026-10-13；锚点 classes12 实测）。
     * 默认开：跟随 feat.adblock 的默认语义；可单独关。
     */
    const val K_ADBLOCK_HONOR = "adblock.honor"

    const val K_ADBLOCK_LIVE_ORDER = "adblock.liveorder"

    const val K_ADBLOCK_RELATE_PROMO = "adblock.relatepromo"

    const val K_ADBLOCK_VIDEO_RELATE_CLEAN = "adblock.video.relate_clean"

    const val K_ADBLOCK_VIDEO_RESERVATION = "adblock.video.hide_reservation_banner"

    /**
     * 评论过滤（2026-10-13；锚点 classes13 实测：
     * ReplyMoss.mainList/dialogList/previewList + ReplyInfo.content.message）。
     * 过滤类默认关（BLOCKER-3：装上即无行为变化）。
     */
    const val K_ADBLOCK_COMMENT_ONLYAT = "adblock.comment.onlyat"     // 屏蔽只含@的评论

    /**
     *
     * 判据见 [com.bilipnp.app.feature.adblock.CommentFilter.isGoodsComment]。
     */
    const val K_ADBLOCK_COMMENT_GOODS = "adblock.comment.goods"

    /**
     * `ReplyMainList.kt:50`：`reply.qoe.type == 3` → `reply.clearQoe()`）。
     *
     * 拿不到就放行（fail-open）。
     */
    const val K_ADBLOCK_COMMENT_FEEDBACK = "adblock.comment.feedback"

    /**
     * `patches/okhttp/hooks/DmQoeShow.kt`：`/x/v2/dm/qoe/show` 直接返回 `show=false`）。
     */
    const val K_ADBLOCK_DM_FEEDBACK = "adblock.dm_feedback"

    /**
     *
     * 空集 = 不干预（这也是宿主默认：装了模块不会被乱删搜索结果）。
     * 合法取值与中文名见 `feature/adblock/SearchTypeFilter.kt` 的 `TYPES`；
     * 两条展开规则也在那里（由 `expand()` 实现）。
     */
    const val K_ADBLOCK_SEARCH_TYPES = "adblock.search.types"

    /** 「移除bilibili热搜榜单」（Boolean，默认 false）：清空搜索页 square 的 trending 区块。 */
    const val K_ADBLOCK_SEARCH_HIDE_TRENDING = "adblock.search.hide_trending"

    /** 「移除搜索发现」（Boolean，默认 false）：清空 square 的 recommend 区块与 guessRecommend feed。 */
    const val K_ADBLOCK_SEARCH_HIDE_DISCOVER = "adblock.search.hide_discover"

    /** 「移除搜索框内文字」（Boolean，默认 false）：清空系统预填的热搜文字/胶囊词。 */
    const val K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT = "adblock.search.hide_input_text"

    /** 「净化搜索结果」（Boolean，默认 false）：一键屏蔽搜索结果里的广告卡。 */
    const val K_ADBLOCK_SEARCH_CLEAN = "adblock.search.clean"

    /** 「移除反馈按钮」（Boolean，默认 false）：隐藏搜索页底部的「反馈」胶囊按钮。 */
    const val K_ADBLOCK_SEARCH_HIDE_FEEDBACK = "adblock.search.hide_feedback"

    /**
     *
     * `/pgc/activity/deliver/material/receive`（`receive-activity` 是该片段的子串，
     * 仅保留 `watch_count_down_cfg`。**不依赖宿主缺失的 `viewunite` 类族**。
     * 见 `feature/adblock/BangumiAdsFeature.kt`。
     */
    const val K_ADBLOCK_BLOCK_BANGUMI_ADS = "adblock.block_bangumi_ads"

    /**
     *
     * hook 点（dexsql 对 `phone-bili-base-20261026.apk` 取证，见 `feature/adblock/VipTipFeature.kt`
     * 文件头）：视频详情页大会员提示条的数据源是 `com.bapis.bilibili.app.view.v1.ViewReply`
     * `vip_active`(String) 字段（服务端下发；dex 与资源里都没有「开通大会员」文案字面量），
     * 经 `tv.danmaku.bili.videopage.data.view.helper.f#b()` 拷进 `BiliVideoDetail.vipActive`，
     * 再由 `tv.danmaku.bili.videopage.player.viewmodel.d#F(BiliVideoDetail)` 推进 LiveData 渲染。
     * 实现把 `ViewReply#getVipActive()` 的返回值置空 —— 提示条拿不到内容就不渲染。
     * 见 `feature/adblock/VipTipFeature.kt`。
     */
    const val K_ADBLOCK_RM_VIP_TIP = "adblock.rm_vip_tip"

    /**
     *
     * hook 点（dexsql 对 `phone-bili-base-20261026.apk` 取证，链路见
     * `feature/home/HomeSearchTextFeature.kt` 文件头）：首页顶部搜索胶囊的轮播文字
     * （热搜词/「大家都在搜」）由 `tv.danmaku.bili.ui.main2.basic.BaseMainFrameFragment#du(CharSequence)`
     * 写进 `tv.danmaku.bili.widget.SwitchTextView`（全 dex 唯一 setText 通道）。
     * 实现把 `du` 的入参替换为 `""` 后照常 proceed —— 搜索框、图标与点击跳转全部保留，只有文字为空。
     */
    const val K_HOME_RM_SEARCH_TEXT = "home.rm_search_text"

    /**
     *
     * （`/x/vip/vip_privilege/info` + `privilege_key=vip_pick_up_animated_image_in_reply`
     * → `data.allow=true` / `data.is_vip=true`）与 `patches/okhttp/hooks/ReplyAdd.kt`
     * （`/x/v2/reply/add` → `content.picture_scale=1.5`，每个 picture 去掉 `top_right_icon`
     * 并置 `play_gif_thumbnail=true`）。见 `feature/roam/GifReplyFeature.kt`。
     */
    const val K_ROAM_UNLOCK_GIF = "roam.unlock_gif"

    /**
     * 「同时缓存数量」：覆盖离线下载的并发上限。
     *
     * 宿主把上限存在自己的 SharedPreferences（key `c_max_concurrent`，默认 1；
     * 大会员由客户端/服务端下发到 3）。这里存字符串 `"0"`..`"5"`：
     * `0` = 不改（跟随宿主），`N` = 读取时至少返回 N（见 `OfflineMaxConcurrentFeature`）。
     */
    const val K_ROAM_OFFLINE_MAX_CONCURRENT = "roam.offline.max_concurrent"

    /** 缓存导出方式：`raw` = 原样导出分片；`mp4` = 合成单文件。 */
    const val K_OFFLINE_EXPORT_MODE = "roam.offline.export.mode"

    /** 缓存导出勾选项（换行分隔的缓存目录相对路径）。 */
    const val K_OFFLINE_EXPORT_PICKED = "roam.offline.export.picked"

    /**
     *
     */
    const val K_ADBLOCK_DISABLE_AVIF = "adblock.disable_avif"

    /**
     *
     * 恢复「点按弹选择文件夹」。
     */
    const val K_ROAM_FORCE_OLD_FAV = "roam.force_old_fav"

    /**
     *
     * 与 `AbHook(DisableP2PUpload, false, "ijkplayer.p2p_hot_push", "ijkplayer.p2p_upload")`
     */
    const val K_ROAM_DISABLE_P2P_UPLOAD = "roam.disable_p2p_upload"

    /**
     * 批1净化补全（2026-10-14）。
     * 锚点经签名级复核（见 HookRegistry 登记）。全部默认关（BLOCKER-3：装上即无行为变化）。
     */
    const val K_ADBLOCK_COMMENT_GUIDE = "adblock.comment_guide"       // 屏蔽评论引导（ViewReply LikeCustom/ReplyPreface）

    const val K_ADBLOCK_WORD_SEARCH = "adblock.word_search"           // 屏蔽评论关键词搜索行内链接（Content.internalGetUrls）

    const val K_ADBLOCK_PURIFY_GAME = "adblock.purify_game"           // 净化游戏中心（JSON钩 EventEntranceModel + 首页标签 top 游戏入口）

    const val K_ADBLOCK_HOME_TABS = "adblock.home.tabs"               // 隐藏首页底部标签（tabId 集，换行分隔；JSON钩 TabResponse.bottom）

    const val K_ADBLOCK_PURIFY_REDDOT = "adblock.purify_reddot"       // 净化我的页面红点（JSON钩 AccountMine redDot）

    const val K_ADBLOCK_RM_CMD_DMS = "adblock.rm_cmd_dms"             // 移除视频浮窗（ViewMoss.viewProgress clearDm+契约卡）

    const val K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER = "adblock.block_under_player_banner"

    const val K_ADBLOCK_BLOCK_PAUSE_AD = "adblock.block_pause_ad"

    const val K_ADBLOCK_BLOCK_VIDEO_MENTIONS = "adblock.block_video_mentions"

    const val K_ADBLOCK_RM_UGC_SEASON = "adblock.rm_ugc_season"       // 移除视频下方的分集列表（ViewReply clearUgcSeason）

    const val K_ADBLOCK_RM_UP_VIP_LABEL = "adblock.rm_up_vip_label"   // 移除UP大会员标识（OwnerExt.Vip.clearLabel）

    const val K_ADBLOCK_RM_MY_VIP_BANNER = "adblock.rm_my_vip_banner" // 移除我的大会员横幅（JSON钩 AccountMine vipSectionRight）

    const val K_ADBLOCK_BLOCK_UPDATE = "adblock.block_update"         // 禁止App检查更新（RuntimeHelper.add*Dialog）

    /**
     * 「净化用户空间」自定义字段名集：
     * 逗号/换行分隔的 BiliSpace JSON 字段名，命中即置 null；空 = 仅移除 adV2。
     */
    const val K_ADBLOCK_SPACE_KEYS = "adblock.space.keys"

    /**
     * 「移除视频下方所有内容」模式：
     * "off"=关 / "nothing"=清空全部推荐 / "only_av"=只保留普通视频（goto=av）。
     */
    const val K_ROAM_RELATE_MODE = "roam.relate.mode"

    /** 赞助片段分类的四态模式键前缀（验收 BLOCKER-6：不是 9 个布尔开关）。 */
    const val K_SPONSOR_MODE_PREFIX = "sponsor.mode."

    /** 漫游功能的逐开关键前缀。 */
    const val K_ROAM_PREFIX = "roam."

    /** 解码模式（auto / v3_hw / software）。 */
    const val K_COMPAT_PLAYER_UNITE = "compat.player_unite"

    const val K_COMPAT_CHARGE_ENTRY = "compat.charge_entry"

    const val K_DECODER_MODE = "decoder_mode"

    /**
     * 视频补帧（2026-12-09）—— 默认 **关**。
     *
     * 三个键都走 `roam.` 前缀，[isAllowedKey] 已按前缀放行，不必再进 [KEY_WHITELIST]；
     * 但**必须**在 [DEFAULTS] 里给默认值，否则 `Prefs.bool` / `Prefs.string` 的单参重载
     * 读不到（bool 恒 false、string 恒空），设置页会显示成「关 / 空档」。
     *
     * - [K_ROAM_MEMC_ON]：总开关（菜单「视频补帧」子页里那一行）；
     * - [K_ROAM_MEMC_ALPHA]：混合强度，字符串 `"0"` / `"25"` / `"35"` / `"50"`（百分比，
     *   存字符串是为了与菜单圆点行（[UiNode.Cycle]）的取值口径一致）；
     * - [K_ROAM_MEMC_FPS]：源帧率下限，字符串 `"0"` / `"20"` / `"24"` / `"30"`（0 = 不限制）；低于该值的片源
     *   视为「本来就该卡」的老片，不补（避免把 12fps 手绘动画补成诡异的 60fps）。
     *
     * ⚠️ 本功能的实现口径见 `feature/video/FxMemcPolicy.kt` 文件头：
     * 它是**宿主 IJK 滤镜链上的「重复一帧」混合**（`duplicateFrameReadyInGLThread`），
     * 不是光流插帧 —— 名字叫补帧，实际效果是「把 24/30fps 的抖动抹平」。
     */
    const val K_ROAM_MEMC_ON = "roam.memc.on"

    const val K_ROAM_MEMC_ALPHA = "roam.memc.alpha"

    const val K_ROAM_MEMC_FPS = "roam.memc.fps"

    /**
     * 插帧方式。
     *
     * - `flow`：光流双向 warp（默认；拖影最小，1/4 分辨率块匹配 + 全分辨率合成）
     * - `blend`：纯线性帧混合（最省 GPU；快速运动有重影，作为低功耗/兼容档保留）
     *
     * 两个都要在 [DEFAULTS] 里，见 [K_ROAM_MEMC_ON] 的注释。
     */
    const val K_ROAM_MEMC_MODE = "roam.memc.mode"

    /**
     * 视频超分（2026-12-09）。
     *
     * - [K_ROAM_SR_ON]：总开关；
     * - [K_ROAM_SR_TARGET]：目标分辨率档，字符串 `native` / `1080` / `1440` / `2160`
     *   （`native` = 跟随屏幕，默认）。
     *
     * ⚠️ 语义说明（实现见 `feature/video/SrPolicy.kt`）：这里的「目标分辨率」是
     * **超分 pass 的工作分辨率**，不是最终上屏分辨率 —— 上屏永远是屏幕尺寸。
     * 它的作用是决定「先放大到多大再降回来」的中间缓冲尺寸：越大 = 超采样越多、
     * 边缘越干净，GPU 成本按面积线性涨。
     *
     * 本机横屏面板 3088×1440，`2K`(2560) 与 `1080`(1920) 都低于面板长边，
     * 会被夹到面板尺寸（等于 `native`）；只有 `4K`(3840) 高于面板，才产生真实的超采样。
     */
    const val K_ROAM_SR_ON = "roam.sr.on"

    const val K_ROAM_SR_TARGET = "roam.sr.target"

    /**
     * 「同时应用于视频下方推荐」：
     * 开启后 home 过滤器的标题关键词规则同时作用于视频下方推荐列表
     * （`ViewReply.getRelatesList` / `RelatesFeedReply.getListList`）。
     * 属 `roam.` 前缀白名单，默认关。
     */
    const val K_ROAM_ALSO_RELATE = "roam.home.also_relate"

    /** 「移除 up主的推荐」：动态列表里的「推荐 up 主」卡片。 */
    const val K_ROAM_DYN_HIDE_UP_RECOMMEND = "roam.dyn.hide_up_recommend"

    /**
     * 「过滤购物推广动态」：动态正文/转发说明/视频标题命中购物链接、外卖券、口令等
     * 推广内容时整卡移除（判定见 [com.bilipnp.app.feature.roam.DynPromoPolicy]）。
     * 默认关。
     */
    const val K_ROAM_DYN_HIDE_PROMO = "roam.dyn.hide_promo"

    /**
     * 「去除最常访问红点」：动态页顶部「最常访问」里的 UP 主更新红点/更新角标。
     *
     * 数据源是 `DynAllReply.upList` 的 `UpListItem`（字段 `hasUpdate` / `updateIcon` /
     * `textBadge`）。开启后在读取侧把这些标记归零（见 `DynFrequentRedDotFeature`），
     * 不动列表本身，所以不会影响未读计数与进房逻辑。默认关。
     */
    const val K_ROAM_DYN_HIDE_FREQUENT_REDDOT = "roam.dyn.hide_frequent_reddot"

    /**
     * 「热门净化」三件套（2026-10-13）：
     * 逗号/换行分隔，可用值 `topbar`（热门顶栏）/ `topic`（热门话题）/
     * `follow`（热门推荐关注）。命中即从 `PopularMoss.list(PopularResultReq)`
     * itemsList 移除对应 Card$ItemCase 卡型。空串 = 功能关。
     */
    const val K_ROAM_HOT_ITEMS = "roam.hot.items"

    /**
     *
     * 钩点同本模块 `PopularMoss.list`（7.4.0 的 `PopularReply.items` 元素类型是
     * `com.bapis.bilibili.app.card.v1.Card`）：
     * - [K_ROAM_HOME_BLOCK_POPULAR_TOP] → `Card.hasPopularTopEntrance()`（顶部分类入口卡）；
     *   在本版本不存在，已由 `card/v1/Card` 全部 `has*` 方法实测确认）；
     * - [K_ROAM_HOME_BLOCK_POPULAR_UP] → `hasRcmdOneItem() && getRcmdOneItem().getBase().getCardGoto().startsWith("up_rcmd")`；
     * - [K_ROAM_HOME_BLOCK_POPULAR_LIVE] → `hasSmallCoverV5() && getSmallCoverV5().getBase().getCardGoto().startsWith("live")`。
     *
     *   把 `pegasus.api.modelv2.Config` 的 `autoRefreshTimeByActive` / `autoRefreshTimeByAppear` 写成 `-1L`。
     *   那两条 7.7.6+ 才存在，本版本不写、如实记录）。
     *
     * - [K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE] → fastjson 解析出
     *   `com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceConfig` 时整条返回 null
     */
    const val K_ROAM_HOME_BLOCK_POPULAR_TOP = "roam.home.block_popular_top_entrance"

    const val K_ROAM_HOME_BLOCK_POPULAR_TOPIC = "roam.home.block_popular_topic_list"

    const val K_ROAM_HOME_BLOCK_POPULAR_UP = "roam.home.block_popular_rcmd_up"

    const val K_ROAM_HOME_BLOCK_POPULAR_LIVE = "roam.home.block_popular_live"

    const val K_ROAM_HOME_NO_AUTO_REFRESH = "roam.home.disable_auto_refresh"

    const val K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE = "roam.home.block_recommend_guidance"

    const val K_ROAM_DM_TIME_AIRBORNE = "roam.dm.time_airborne"

    const val K_ROAM_DM_OLD_PANEL = "roam.dm.old_panel"

    const val K_ROAM_DM_AI_SUBTITLE = "roam.dm.auto_select_ai_subtitle"

    const val K_ROAM_DM_REMEMBER_LOSSLESS = "roam.dm.remember_lossless"

    const val K_ROAM_DM_NO_AUTO_NEXT = "roam.dm.disable_auto_next_play"

    const val K_ROAM_DM_NO_SEGMENTED = "roam.dm.disable_segmented_section"

    /**
     *   在 `/x/v2/view/like/triple` 的响应里把 `data.prompt` 置 false；7.4.0 dex 里有该 URL
     *   （`str "/x/v2/view/like/triple"` 1 hit），落到本模块的 okhttp 汇聚点改写 JSON。
     *   在番剧 season JSON 里 `data.remove("activity_tab")`；7.4.0 的 season 路径
     *   `patches\okhttp\hooks\Season.kt:10-11` 的同类判定）。
     *   独立布尔键，与既有的合并项 [K_ROAM_RELATE_MODE]（`AdFilter.normalizeRelateMode`）**并集生效**，
     *   优先级 nothing > only_av > mode，实装在 `feature\adblock\AdblockFeature.kt` 的 site1。
     *   7.4.0 的对应锚点是 `com.bilibili.video.story.api.StoryFeedResponse#getItems()` 与
     *   `com.bilibili.video.story.StoryDetail#getGoto()`（均在位）。
     */
    const val K_VIDEO_BLOCK_FAN_GUIDE = "roam.video.block_fan_guide"

    const val K_VIDEO_HIDE_ACTIVITY_TAB = "roam.video.hide_activity_tab"

    /**
     * 批次17 · 用户空间页（2026-10-17）：
     *
     * - [K_ROAM_SPACE_IGNORE_BLACKLIST]：「允许查看拉黑你的UP主空间」。
     *   `shouldHook = (FixSpace || SkinJson.isNotEmpty || IgnoreBlacklist) && url.contains("/x/v2/space?") && status.isOk`，
     *   黑名单分支 = `response.toJSONObject().apply { optJSONObject("data")?.remove("hidden_attribute") }.toString()`。
     *
     * 7.4.0 宿主实测（dxq.py，18 个 classes*.dex）：
     * - `str "/x/v2/space?"` → 0 hit，但 `str "/x/v2/space"` → 34 hit（classes14=29 / classes2=4 / classes9=1）
     *   ⇒ 7.4.0 的空间接口路径不再带 `?` 后缀判定，本模块改按**路径前缀** `/x/v2/space` 判定；
     * - `str "hidden_attribute"` → 1 hit（classes14.dex，仅字符串表条目）⇒ 该字段确实由宿主解析。
     *
     * 与「自定义空间皮肤」（`SkinJson` 换图）两个分支；前者需要 appkey/appsec 签名（本模块没有签名器，
     * 如实不做），后者属图片替换面（不在本批）。本键只覆盖「去 `data.hidden_attribute`」这一段。
     */
    const val K_ROAM_SPACE_IGNORE_BLACKLIST = "roam.space.ignore_blacklist"

    /** 2026-11-30：用户空间页 5 个入口移除开关。 */
    const val K_ROAM_SPACE_HIDE_SHOP_ENTRY = "roam.space.hide_shop_entry"

    const val K_ROAM_SPACE_HIDE_SHOP_TAB = "roam.space.hide_shop_tab"

    const val K_ROAM_SPACE_HIDE_CHARGE_QA = "roam.space.hide_charge_qa"

    const val K_ROAM_SPACE_HIDE_GUARD = "roam.space.hide_guard"

    const val K_ROAM_SPACE_HIDE_CHARGE_BUTTON = "roam.space.hide_charge_button"

    const val K_ROAM_SPACE_HIDE_RESERVATION = "roam.space.hide_reservation"

    /*
     * 批次20 · 视频详情页
     *
     *   `Utils.async(500)` 先查一次 `ReplyMoss#replyInfo(rpid)`：拿到 `ReplyInfoReply.getDefaultInstance()`
     *   且异常码不是 -404 时，再用 `detailList(oid, root=rpid, type=1)` 区分「被折叠」（异常码 12006 才是
     *   「被删除」）；随后 8s（带图 15s）复查一次，结果用 AlertDialog 弹出。
     *   7.4.0 锚点实测在位（classes13.dex）：`ReplyInfoReq.newBuilder()`、`ReplyInfoReply.getDefaultInstance()`、
     *   `DetailListReq.newBuilder()`（`setOid/setRoot/setType`）、`ReplyMoss#replyInfo/detailList`、
     *   `BusinessException#getCode`；发布请求走 okhttp `POST /x/v2/reply/add`（classes5/classes15 命中）。
     *   （那是作者侧的自律提醒，与本模块功能无关）；②结果用 Toast 呈现而不是 AlertDialog，避免在别人的
     *   Activity 上弹窗打断播放；③oid/message 从 `/x/v2/reply/add` 的表单请求体里取，取不到就只按 rpid
     *   判「有效 / 无效」，不再区分折叠与删除。
     */
    const val K_ROAM_COMMENT_CHECK = "roam.comment_check"

    /**
     *   取流 URL 的 `qn` 缺失/为 `0` 时重新签名并塞 `qn=10000`，响应侧按
     *   「`accept_qn` 条数降序 → 与请求 qn 差值升序 → `hevc` 末位」收敛到 1 条 codec。
     *
     * 7.4.0 实测（`_scratch/dxq.py`，classes4.dex）：宿主**自带**签名能力
     * `com.bilibili.nativelibrary.LibBili#signQuery(java.util.Map)`（公开静态，返回 `SignedQuery`，
     * patcher 从宿主抄过去的空桩，所以本模块改走反射宿主签名 —— **不携带 appkey/appsec**，
     * 也不要求用户在设置里填（见 `feature/roam/AppSigner.kt`）。
     *
     */
    const val K_ROAM_LIVE_MAX_QN = "roam.live.max_qn"

    /**
     * - K_ROAM_FIX_SPACE：「修复UP主空间」。
     *   `/x/v2/space` 响应 `code != 0`（被风控/隐私挡）时，改用公开账号卡
     *   `https://account.bilibili.com/api/member/getCardByMid?mid=<vmid>` 取 `card`，
     *   再拼一份最小可用空间 JSON 顶上。
     *
     * 7.4.0 实测：`/x/v2/space?` 整串 0 hit、`/x/v2/space` 34 hit、`hidden_attribute` 1 hit
     * （classes14.dex）⇒ 路径级判定可用。★该卡片接口**不需要签名**，所以本项不依赖 `AppSigner`。
     *
     * 半装说明：重建 JSON 只覆盖基础字段，`archive/season/…` 等板块只给 `count=0` 的空列表，
     * 动态流与投稿列表不填充（那需要额外接口）；`description`/`sign` 带「该页面由哔哩NP修复」标记。
     */
    const val K_ROAM_FIX_SPACE = "roam.fix_space"

    /**
     * 批次4 · 播放体验（2026-10-14）：
     * - K_ROAM_DANMAKU_WEIGHT：弹幕屏蔽等级（Int；保留 weight>=阈值，<=0=关；
     *   7.4.0 无 colorfulSrc → 渐变色弹幕不实现）；
     * - K_ROAM_PLAYER_FAKE_MULTIWINDOW：伪装非多窗口（isInMultiWindowMode→false）；
     * - K_ROAM_LIVE_DOUBLE_PAUSE：直播双击改 暂停/恢复（bridge 缺失回退点赞）；
     * - K_ROAM_LIVE_NO_SWITCH：禁止滑动切换直播间（onInterceptTouchEvent→false）。
     */
    const val K_ROAM_DANMAKU_WEIGHT = "roam.danmaku.weight"

    const val K_ROAM_PLAYER_FAKE_MULTIWINDOW = "roam.player.fake_multiwindow"

    /**
     *   `feature/roam/LongPressSpeedPolicy.kt`（已删除），`"0"` = 关闭）。
     *
     * （`speed == 2.0f || speed == 3.0f` 时返回 `Settings.LongPressPlaybackSpeed()`），
     * 由 patcher 改进宿主调用点；7.4.0 里没有可注入的字节码，所以本模块改走**运行期**
     * 两段式：①钩宿主 4 个长按手势 handler 的 `onLongPress(MotionEvent)` 打时间戳；
     * ②钩播放器核心 `tv.danmaku.biliplayerimpl.core.r0#b(F)`（改速入口，实测 `b(F)V` 公开），
     * 时间戳新鲜（≤ `LongPressSpeedPolicy.MARKER_TTL_MS`（已删除））且请求值恰好是 2x/3x 时换成用户设定值。
     *
     * 半装说明：判定依赖「长按后短时间内出现的 2x/3x 改速请求」这一时序特征，
     * 若宿主把长按改速走别的入口（不是 `r0#b(F)`），本项不会生效但也不会误伤（原样 proceed）。
     */
    const val K_ROAM_LIVE_DOUBLE_PAUSE = "roam.live.double_pause"

    const val K_ROAM_LIVE_NO_SWITCH = "roam.live.no_switch"

    /**
     * 批次5 · 界面美化（2026-10-14）：
     * - K_ROAM_TEENAGERS_DIALOG：关闭青少年模式弹窗（TeenagersModeDialogActivity
     *   onCreate 后 finish，锚点 c2 const-class 实测）；
     * - K_ROAM_DIALOG_BLUR：全局 Dialog 背景模糊（Dialog.onStart，Android 12+）。
     *
     * ★ 2026-12-03：原生音乐通知（music_notification）、净化分享（purify_share）、
     * 去你大爷的小程序（mini_program）三项已整项删除（键一并移除）。
     */
    const val K_ROAM_TEENAGERS_DIALOG = "roam.teenagers_dialog"

    const val K_ROAM_DIALOG_BLUR = "roam.dialog_blur"

    /**
     *   `drawer_style`（「开启改为列表，关闭改为按钮」）两键合一为三态：
     *   `off`=保持宿主原样 / `list`=列表样式（style=2）/ `button`=按钮样式（style=0）。
     *   实现点：fastjson 解析出 `AccountMine` 后改写 `sectionListV2` 每个 section
     *   （7.4.0 泛型实测 = `com.bilibili.lib.homepage.mine.MenuGroup`）的 `style` int
     */
    const val K_ROAM_DRAWER_STYLE = "roam.drawer.style"

    /**
     * - K_ROAM_MINE_HIDE：自定义「我的」页面 —— 按标题隐藏分区/项目/按钮/提示条。
     *   ③`button.text`（命中即 `button=null`）④`liveTip.id`（命中即 `liveTip=null`）。
     */
    const val K_ROAM_MINE_HIDE = "roam.mine.hide"

    /**
     * 批次7 · E 区复制治理（2026-10-15，2026-12-03 合并为单开关）。
     *
     * `comment_copy_enhance`（长按自由复制，吞掉后弹可选框）、`copy_comment`（复制后弹框）。
     * 合并为一个「长按自由复制」：长按文本复制时**吞掉原写入并弹「自由复制内容」框**。
     * 旧 `roam.comment_copy` / `roam.copy_comment` 已删除，只保留本键。
     *
     * 槽位表类名不一致）→ 等价重建为**框架级剪贴板汇聚点 + 调用栈分类**，
     * 详见 feature\roam\CopyGuardPolicy.kt 与 CopyGuardFeature.kt。
     */
    const val K_ROAM_COMMENT_COPY_ENHANCE = "roam.comment_copy_enhance"

    /**
     * 「链接可直接点击」。
     *
     * 宿主把视频简介 / 评论 / 动态 / 用户空间简介里的 URL 画成灰色纯文本（只能长按复制）；
     * 打开后由 `LinkClickableFeature` 补 `ClickableSpan`（View 面）与
     * `LinkAnnotation.Url`（Compose 面），点一下直接打开。
     *
     * 默认关：装上即无任何行为变化。
     */
    const val K_ROAM_LINK_CLICKABLE = "roam.link_clickable"

    /**
     * 「长按封面保存封面」。
     *
     * 首页长按卡片 → 更多菜单里多一颗「保存封面」，把当前封面写进系统「下载」目录。
     * 默认关。
     */
    const val K_ROAM_SAVE_COVER = "roam.save_cover"

    /**
     * 「移除视频满意度调查弹窗」（2026-12-29）。
     *
     * 开启后屏蔽退出视频播放回到首页时、偶尔出现在刚才那条视频卡片上的
     * 「您对该视频的内容满意吗？」满意度调查弹窗（满意 / 一般 / 不满意）。
     * 钩子见 `feature/roam/HomeSatisfactionFeature.kt`（story page 问卷服务 / 竖屏详情问卷组件 / 普通详情问卷服务）。
     * 默认关：装上即无任何行为变化。
     */
    const val K_ROAM_HOME_BLOCK_SATISFACTION = "roam.home.block_satisfaction_survey"

    /**
     *
     * 语义：在宿主**原生**图片查看器（`com.bilibili.lib.imageviewer.fragment.ImageFragment`）
     * 里长按图片 → 保存到相册，实现复用宿主自己的保存链路
     * （`ImageFragment.Os()` 含存储权限申请 / 降级 `ImageExtentionKt.A0(Context,String)`）。
     *
     * 7.4.0 该查看器的长按目前是**空操作**（`PinchImageView` 私有字段 `k` 为 null，
     * imageviewer 包内 0 个 `setOnLongClickListener` 调用点），所以接管不会顶掉任何宿主行为；
     * 动态/画集查看器自己占着长按弹图片菜单的场合一律放行（判定表见 `ImageSavePolicy`）。
     * 默认关（BLOCKER-3：装上即无行为变化）。
     */
    const val K_ROAM_SAVE_IMAGE = "roam.save_image"

    /**
     * 批次7 · 漫游开关注册表 ↔ 白名单一致性补齐（2026-10-15）。
     *
     * 背景：`RoamSettings.REGISTRY` 的 6 个开关此前**只存在于注册表**，键不在
     * [KEY_WHITELIST] 里 —— 后果是"设置页/推送通道写不进去"，且 `RoamFeature.toggleEnabled`
     * 只能读到默认值。`RoamSettingsTest.every toggle key is whitelisted in Prefs`
     * 这条新不变量把这个口子堵死（该用例正是先红后绿地把它暴露出来的）。
     */
    const val K_ROAM_PLAYBACK_SPEED = "roam.playback_speed"

    /**
     * 批次8 · ⚠️10「视频默认播放速度」应用半边的两个配套数据键（2026-10-15）。
     * - [K_ROAM_PLAYBACK_SPEED_VALUE]：记住的倍速，**Float 的 raw-bits Long**（0L = 未记录），
     *   由「记忆」半边（`RoamFeature.resolvePlaybackSpeedAsync`）写入。
     *   `"0"` = 不覆盖。
     */
    const val K_ROAM_PLAYBACK_SPEED_VALUE = "roam.playback_speed.value"

    /**
     * 2026-12-24 · 播放器页两个倍速档位（「默认倍速」「长按加速倍速」）。
     *
     * 都是字符串档位，与「清晰度 / 超分目标」同一形态：
     * - `"0"` 或空 = 关闭（不改宿主行为）
     * - 其它 = 倍速数值（`"1.25"` / `"2.0"` …）
     *
     * [K_ROAM_PLAYER_DEFAULT_SPEED]：进入播放器后的初始倍速；
     * [K_ROAM_PLAYER_LONG_PRESS_SPEED]：长按屏幕加速时的倍率（宿主默认 2x / 3x）。
     *
     * 运行期由 `feature/roam/PlaybackSpeedFeature` 生效：
     * - 默认倍速：钩 `PlaySpeedManagerImpl.<init>()`，把常驻倍速 StateFlow `a` 写成档位；
     * - 长按加速倍速：钩 `PlaySpeedManagerImpl#b(F, Continuation)`（retainTemporarySpeed）。
     * 见该类的判定规则与边界说明。
     */
    const val K_ROAM_PLAYER_DEFAULT_SPEED = "roam.player.speed_default"

    const val K_ROAM_PLAYER_LONG_PRESS_SPEED = "roam.player.speed_longpress"

    /**
     * 批次8 · C 区「UPOS / CDN」四项（2026-10-15 第八段）。
     *
     * 但**不做任何网络代理、不引入自建服务器**：改写全部发生在**本机**的 playurl 响应对象上。
     *
     *   并把 `bw=` 改写为 1280000。
     *   把备选里第一条「稳定线路」提为主线路（优先级 mirror > oss > bcache > pcdn），原主线路退到备选。
     *   ⇒ 本模块同样由本项驱动（见 `feature/adblock/AbConfigPolicy.KEY_P2P_DOWNLOAD`），
     *   线路层在 [com.bilipnp.app.feature.roam.UposFeature]，AB 层在 AbConfigFeature。
     */
    const val K_ROAM_UPOS_STABLE_CDN = "roam.upos_stable_cdn"

    /**
     * MISSED 复验后补做的 7 项（2026-10-15 批次8 第八段）。
     *
     *   7.4.0 对应 `Lcom/bilibili/bililive/tec/kvfactory/a;->y(String)String`（file 16，18 opcodes）
     *   取值，改写成旧版取值。
     *   7.4.0 对应 `Lcom/bapis/bilibili/community/service/dm/v1/DanmuPlayerConfig;->getPlayerDanmakuBlockcolorful()Z`
     *   （file 12，2 opcodes，实现类 file 12；接口 file 9）。
     *   7.4.0 对应 `Lcom/bapis/bilibili/app/distribution/setting/play/PlayConfig;->getLandscapeAutoStory()Lcom/bapis/bilibili/app/distribution/BoolValue;`
     *   （接口 file 9，实现 file 10，5 opcodes）。
     *   `splash_logo_url` / `splash_image_url`）。7.4.0 锚点 = `Ltv/danmaku/bili/ui/splash/brand/model/BrandSplash`
     *   `getLogoUrl()` / `getThumb()`（file 8，各 2 opcodes，public）。
     * - [K_ROAM_SPLASH_FORCE_FULL]：强制满屏启动图 —— 把 `BrandSplash#getMode()` 改成 `"full"`
     *   （`"full"` 是宿主真实取值，见 `BrandSplashHelper;->N` 与 `BaseBrandSplashFragment;->onViewCreated`）。
     * - [K_ROAM_SPLASH_DARK_BG]：启动屏背景适配深色 —— 钩 `BrandSplashHelper;->j(Context, BrandShowInfo)Bitmap`
     *   （file 6，26 opcodes，public），夜间模式下把启动图的透明区域填成深色（宿主把图与背景合成在同一个 Bitmap 里）。
     */
    const val K_ROAM_SPLASH_LOGO_URL = "roam.splash_logo_url"

    const val K_ROAM_SPLASH_IMAGE_URL = "roam.splash_image_url"

    /** 替换启动 Logo 的开关，与 URL 二者同时满足才生效）。 */
    const val K_ROAM_SPLASH_LOGO_ON = "roam.splash_logo_on"

    /** 替换启动图的开关（同上）。 */
    const val K_ROAM_SPLASH_IMAGE_ON = "roam.splash_image_on"

    /**
     * 当前启动图是**动图（mp4）**。
     *
     * 值语义：
     * - `false`（默认）= 启动图走 `splash/image.img` 静图，行为与历史版本完全一致；
     * - `true` = `splash/image.mp4` 才是真正的启动图，`image.img` 只是它的首帧
     *   （窗口背景 / 解码失败兜底 / 缩略图）。
     *
     * 只有 mp4 文件真的存在时才算生效（见 `SplashFeature.motionOn()`），
     * 否则一律回落到静图 —— 不让一个坏标记把启动页变成黑屏。
     */
    const val K_ROAM_SPLASH_MOTION = "roam.splash_image_motion"

    const val K_ROAM_SPLASH_FORCE_FULL = "roam.splash_force_full"

    const val K_ROAM_SPLASH_DARK_BG = "roam.splash_dark_background"

    /**
     * 「修复分区页」（2026-10-20）：
     * 把分区/频道页的接口地址改写到新版客户端那套。开关 + 两个可填地址（host / path），
     * 只对 URL 含 `/region/` 的请求生效，见 `RegionFixFeature`。
     */
    const val K_ROAM_LIVE_FLOAT = "roam.live_float"

    /** 「移除互动指令按钮」：底部互动玩法入口（`ll_interaction` / `rv_interaction`）。 */
    const val K_ROAM_LIVE_HIDE_INTERACT = "roam.live.hide_interact"

    /** 「移除人气票按钮」：`rank_count_popularity_entrance` / 底栏快捷送礼位（`fr_speedy_send_gift`）。 */
    const val K_ROAM_LIVE_HIDE_POPULARITY = "roam.live.hide_popularity"

    /** 「移除礼物按钮」：底部礼物入口（`live_send_gift` / `gift_icon` / `fr_speedy_send_gift`）。 */
    const val K_ROAM_LIVE_HIDE_GIFT = "roam.live.hide_gift"

    /** 「移除粉丝团按钮」：`live_bottom_fans_club_*`。 */
    const val K_ROAM_LIVE_HIDE_FANS_CLUB = "roam.live.hide_fans_club"

    /** 「移除购物车按钮」：`container_shop` / 购物活动标签。 */
    const val K_ROAM_LIVE_HIDE_SHOPPING = "roam.live.hide_shopping"

    /**
     * 「移除更多直播按钮」：顶部第二行的 `second-line-more-live-entry`（Lynx 卡片的
     * contentDescription）；旧候选 `live_more` / `live_more_icon` 保留。
     *
     * ⚠️ 不是 `more_entrance_layout` —— 那是底部输入框左侧的「更多」按钮。
     */
    const val K_ROAM_LIVE_HIDE_MORE = "roam.live.hide_more"

    /** 「移除小花花按钮」：`iv_opt_inline_live_flower`。 */
    const val K_ROAM_LIVE_HIDE_FLOWER = "roam.live.hide_flower"

    /** 「移除帮我玩按钮」：游戏直播间的「帮我玩」互动入口（`play_together` 系 + 文案兜底）。 */
    const val K_ROAM_LIVE_HIDE_HELP_PLAY = "roam.live.hide_help_play"

    /** 「移除连麦按钮」：连麦入口 / 连麦状态栏（`multi_link` / `blink` 系 + 文案兜底）。 */
    const val K_ROAM_LIVE_HIDE_LINK_MIC = "roam.live.hide_link_mic"

    /** 「移除排行榜按钮」：顶部第二行 Lynx 榜单入口（`ll_lynx_top_left_second_line`）+ 原生 `hot_rank_view` / `pop_rank_view`。 */
    const val K_ROAM_LIVE_HIDE_RANK = "roam.live.hide_rank"

    /**
     *
     * 本模块复用现有 fastjson 钩面（见 `feature/adblock/JsonHookFeature.kt` 的 `LIVE_ROOM_INFO` 分支）。
     *
     *   `roomInfo.newSwitchInfo["room-player-watermark"] = 0`。
     *   本模块暴露为**一个开关**，一次清空关注引导卡 / 心愿单卡 / 横幅 / 礼星挂件 / 连击信息
     */
    const val K_ROAM_PURIFY_LIVE_POPUPS = "roam.purify_live_popups"

    /**
     * 「净化直播间浮窗」的**勾选集合**。
     *
     * （[K_ROAM_PURIFY_LIVE_POPUPS]）。现在改回真正的多选，token 见
     * [com.bilipnp.app.feature.roam.LivePurifyPolicy]。
     *
     * ⚠ 旧 Bool 键**保留只读兼容**：它为 true 且新键为空时视为「全选」（老用户升级行为不变）。
     */
    const val K_ROAM_LIVE_PURIFY_TYPES = "roam.live_purify_types"

    const val K_ROAM_REMOVE_LIVE_WATERMARK = "roam.remove_live_watermark"

    /**
     * 批次8 第八段 · A 区「解除播放限制」（site55）。
     *
     * 语义：把 playurl 响应里 `PlayAbilityConf` 的四项子能力（后台播放 / 投屏 / 小窗 / 锁屏听视频）
     * `show_` 位置为 true。直接改宿主自己拿回来的那份响应，**不需要任何服务器**。
     */
    const val K_ROAM_ADD_BANGUMI = "roam.add_bangumi"

    const val K_ROAM_ADD_MOVIE = "roam.add_movie"

    const val K_ROAM_ADD_KOREA = "roam.add_korea"

    /** `AccountMine.liveTip` / `gameTips` 置 null（我的页活动条）。 */
    const val K_ROAM_BLOCK_TIPS = "roam.block_tips"

    /** 「移除关注UP主按钮」（Boolean，默认 false）：隐藏全屏播放器左上角的关注按钮与头像。 */
    const val K_ROAM_HIDE_PLAYER_FOLLOW = "roam.hide_player_follow"

    /** 「移除播放器内视频推荐列表」（Boolean，默认 false）：隐藏全屏播放器右下角滑出的推荐列表。 */
    const val K_ROAM_HIDE_PLAYER_RECOMMEND = "roam.hide_player_recommend"

    /**
     * 「移除视频购物按钮」（Boolean，默认 false，2027-01-02）：
     * 隐藏竖屏视频播放器底部「购物 | 视频同款 立即购买」胶囊
     * （`com.bilibili.video.story.action.widget.StoryDiversionEntryWidget`，id story_diversion_entry）。
     */
    const val K_ROAM_HIDE_PLAYER_SHOP = "roam.hide_player_shop"

    /**
     * 「音乐播放器」（Boolean，默认 false，2026-12-18）：
     * 模块菜单「播放器」页开关；启用后在 B 站「我的」页注入「音乐播放器」入口，
     * 点开进入全屏播放器（收藏夹当歌单 / 搜索 B 站音乐 / 歌词适配与逐字歌词）。
     */
    const val K_ROAM_MUSIC_ON = "roam.music.enabled"

    /** 音乐播放器 · 歌词源顺序（String，2026-12-18）：`auto` / `subtitle` / `netease` / `qq`。 */
    const val K_ROAM_MUSIC_LYRIC_SOURCE = "roam.music.lyric_source"

    /** 音乐播放器 · 音质偏好（Int）：0=自动最高，192 / 132 / 64 对应 DASH 音频档 id。 */
    const val K_ROAM_MUSIC_QUALITY = "roam.music.quality"

    /** 音乐播放器 · 播放页是否额外显示视频原标题（Boolean，默认 true）。 */
    const val K_ROAM_MUSIC_SHOW_TITLE = "roam.music.show_video_title"

    /** 音乐播放器 · 打开时是否直接显示歌词（Boolean，默认 false）。 */
    const val K_ROAM_MUSIC_START_LYRICS = "roam.music.start_lyrics"

    /** 音乐播放器 · 默认页（Int）：0 播放 / 1 队列 / 2 歌单 / 3 搜索。 */
    const val K_ROAM_MUSIC_DEFAULT_PAGE = "roam.music.default_page"

    /** 音乐播放器 · 歌词显示模式（Int，2026-12-19）：0=原文，1=译文，2=双语。 */
    const val K_ROAM_MUSIC_LYRIC_MODE = "roam.music.lyric_mode"

    /** 音乐播放器 · 默认收藏夹 id（Long，0=未设置）。 */
    const val K_ROAM_MUSIC_DEFAULT_FAV_ID = "roam.music.default_fav_id"

    /** 音乐播放器 · 默认收藏夹名字（String）。 */
    const val K_ROAM_MUSIC_DEFAULT_FAV_NAME = "roam.music.default_fav_name"

    /** 音乐播放器 · 歌单页隐藏的收藏夹 id 列表（String，换行分隔，2026-12-19）。 */
    const val K_ROAM_MUSIC_HIDDEN_FAV_IDS = "roam.music.hidden_fav_ids"

    /**
     * 批次8 · D 区「自定义底栏」（2026-10-15）：把首页底部导航里的项藏起来。
     *
     * 运行期在首页 tab 响应处理里按 `tabData.bottom` 每项的 `tabId` 过滤（`C0012ab.java:108-118`
     * + `C0078db.java:55-60`），**至少保留一项**（设置页文案约束）。
     *
     * 本模块落法（见 [com.bilipnp.app.feature.roam.BottomBarFeature]）：
     * 钩 7.4.0 同一处 `tv.danmaku.bili.ui.main2.resource.a#k(TabResponse)`，
     * 总是捕获底栏候选；- K_ROAM_HIDE_BOTTOM_ENABLED 为开关、
     * - K_ROAM_HIDE_BOTTOM_ITEMS 为换行分隔的 tabId/名称（默认空 = 不改动）。
     * 两个键分开是为了让「清空勾选」能真正恢复原样，而不是留下一个空集合。
     */
    const val K_ROAM_HIDE_BOTTOM_ENABLED = "roam.hide_bottom_enabled"

    const val K_ROAM_HIDE_BOTTOM_ITEMS = "roam.hide_bottom_items"

    /**
     * 底栏自定义顺序。
     *
     * 逗号分隔的 `tabId`；为空 = 保持宿主原顺序。未列出的项按原相对顺序排在后面。
     */
    const val K_ROAM_BOTTOM_ORDER = "roam.bottom.order"

    /** 底栏替换：`{tabId: {name, uri}}`（图标保留原槽位）。 */
    const val K_ROAM_BOTTOM_REPLACE = "roam.bottom.replace"

    /** 底栏追加：`[{tabId, name, uri, icon}]`。 */
    const val K_ROAM_BOTTOM_ADDED = "roam.bottom.added"

    /**
     * 「底栏恢复默认」一次性迁移标记（2026-12-12）。
     *
     * 用户曾把「我的」从底栏删掉，模块菜单入口（挂在「我的」页）随之进不去。
     * 首次运行新版本时把底栏配置整体清空一次，保证底栏回到宿主原样。
     */
    const val K_ROAM_BOTTOM_RESTORED = "roam.bottom.restored_v7"

    /**
     * 「底栏 → 净化红点」：
     * 底栏不再显示数字角标，主要影响「关注」按钮。
     *
     * 与「我的页净化红点」[K_ADBLOCK_PURIFY_REDDOT] 分开：那个管我的页项目红点，
     * 本键只清底栏 tab 的 `MainResourceManager$Tab.redDot`（关注流未读数等）。
     */
    const val K_ROAM_BOTTOM_PURIFY_REDDOT = "roam.bottom.purify_reddot"

    /**
     * 「底栏 → 隐藏关注直播头像」：
     * 关注按钮不再显示正在直播的 UP 头像。只剥 cover 显示，不影响角标和点击。
     */
    const val K_ROAM_BOTTOM_HIDE_LIVE_AVATAR = "roam.bottom.hide_live_avatar"

    const val K_ROAM_BOTTOM_LIQUID_DOCK = "roam.bottom.liquid_dock"

    /**
     * 「需要隐藏的顶部标签」（2026-10-17）。
     *
     * 可选值固定 7 项（直播 / 推荐 / 热门 / 番剧 / 影视 / 韩综 / 其它），值为
     * `live / promo / hottopic / bangumi / movie / korea / other_tabs`；
     * 运行期按 `tab.uri` 精确等值映射后从**顶部标签列表**里移除。
     *
     * 本模块落键 `roam.hide_top_tabs`（换行分隔的 value 串，见
     * [com.bilipnp.app.feature.roam.HomeTabPolicy]）；与之无关的旧键
     * [K_ADBLOCK_HOME_TABS] 仍按 `tabId` 处理**底栏**。
     */
    const val K_ROAM_HIDE_TOP_TABS = "roam.hide_top_tabs"

    /**
     *
     * 而是把 `tabData.bottom` 里 `uri` 以 `bilibili://user_center/mine` 开头的项**移除**，
     * 「我的」改由左侧抽屉/头像入口进入。默认关（关掉底栏「我的」是明显的行为变化）。
     * 落法见 [com.bilipnp.app.feature.roam.BottomBarPolicy#isMineEntry]。
     */
    const val K_ROAM_DRAWER = "roam.drawer"

    /**
     *
     * `removePreference(findPreference("hidden_group"))`（分组不可见），
     * 运行期则把 `hidden && 该项开关` 当作一堆功能的生效条件
     * （`He.java:379-384`、`C0012ab.java:115/119/277/406/416`、`R0.java:461/2492/2706` 等）。
     * [com.bilipnp.app.feature.roam.HiddenGatePolicy#GATED]。默认关。
     */
    const val K_ROAM_HIDDEN = "roam.hidden"

    /**
     * 批次8 · D 区「自定义主题色」（2026-10-15）：改写宿主主题取色器返回的颜色。
     *
     * `AccountMine.garbEntrance.uri` 设成 `activity://navigation/theme/`），
     * 本模块改成改宿主主题色表（`tv.danmaku.bili.ui.theme.a` 的四个取色器），
     * 见 [com.bilipnp.app.feature.roam.ThemeColorPolicy] 的刻意偏离 1/2。
     *
     * - K_ROAM_CUSTOM_THEME_ENABLED：总开关（默认关）
     * - K_ROAM_CUSTOM_THEME：颜色串 `#RRGGBB` / `#AARRGGBB`（默认空 = 跟随宿主）
     */
    const val K_ROAM_CUSTOM_THEME_ENABLED = "roam.custom_theme_enabled"

    const val K_ROAM_CUSTOM_THEME = "roam.custom_theme"

    const val K_ROAM_SKIN = "roam.skin"

    /** 收藏集列表排序档位（[com.bilipnp.app.feature.roam.CatalogSort]）。 */
    const val K_DCARD_SORT = "roam.dcard_sort"

    /** 本地装扮库排序档位。 */
    const val K_SKINLIB_SORT = "roam.skinlib_sort"

    const val K_ROAM_THEME_JSON = "roam.theme_json"

    /** 禁用节日主题（2026-11-05）：把宿主的节日主题判定全部压成 false。 */
    const val K_ROAM_DISABLE_FESTIVAL_THEME = "roam.disable_festival_theme"

    /**
     * 沉浸小白条（2027-01-01，美化页开关）：开启后宿主所有页面的手势导航条区域都沉浸——
     * 导航条透明 + 关闭系统对比度遮罩 + 内容布局延伸到导航条后面（见 ImmersiveNavFeature）。
     * 默认关。
     */
    const val K_ROAM_IMMERSIVE_NAV = "roam.immersive_nav"

    /** 净化开屏页面（2026-11-05）：单独控制启动开屏推广的去除，不再从属于去广告总闸。 */
    const val K_ROAM_PURIFY_SPLASH = "roam.purify_splash"

    /**
     * 批次6 · E 区维护项（2026-10-14）：
     * - K_MAINT_FORCE_RESCAN：**一次性**标志。用户在菜单点「清除 hook 缓存」时置 true，
     *   下次宿主冷启动在装钩**之前**被消费（清 [com.bilipnp.app.core.framework.HookRegistry]
     *   登记表 + 复位为 false），保证「清缓存 → 重启 → 重新扫描锚点」这条语义闭环。
     *   持久化是必须的：站点解析是**每进程一次性**的，同进程内无法重扫。
     * - K_MAINT_DEBUG：**调试模式**总闸（2026-12-16），默认关。见下方常量注释。
     */
    const val K_MAINT_FORCE_RESCAN = "maint.force_rescan"

    /**
     * 调试模式总闸（2026-12-16）。
     *
     * 一个开关管所有调试相关设施（见 [com.bilipnp.app.core.util.DebugMode]）：
     * - [com.bilipnp.app.core.util.Logger.d]（DEBUG 级别详细日志）；
     * - HookMeter 计量 + 窗口报表；ArtHookBridge 逐 hook 计时 + 周期报表；
     * - 各功能里原本 `if (BuildConfig.DEBUG)` 的诊断探针 / 转储；
     * - 启动时弹运行信息（原 K_MAINT_TOAST_RUN_INFO，已并入本开关，旧键删除）。
     *
     * **默认 false**：关掉只停调试设施，Logger.i/w/e 基础运行日志照常写。
     * 键名 `maint.debug`（旧的 `maint.log` 不再读取）。
     */
    const val K_MAINT_DEBUG = "maint.debug"
}

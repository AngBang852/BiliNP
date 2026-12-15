package com.bilipnp.app.core.config

import android.content.Context
import android.content.SharedPreferences
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.util.concurrent.atomic.AtomicInteger

/**
 * 配置存储（技术方案 §4.1）。
 *
 * ★ 权威来源（架构评审 A6 / 验收 BLOCKER-3 定案）：
 * **宿主侧 SharedPreferences 缓存 = 冷启动唯一权威源**。
 * 模块 App 只做**单向推送**（module-app → host），宿主**永不回写**模块 App。
 *
 * 为什么不能反过来：宿主与模块 App 签名不同，宿主**永远拿不到**本模块的
 * signature 级权限，因此"宿主→模块App"这条方向**无法用权限保护**（§4.1.3）。
 *
 * 验收要求（BLOCKER-3）：每个 key 必须有**明确默认值**，冷启动行为由默认值表
 * 决定，不能依赖"用户改过没有"。
 *
 * ## 已下线功能但保留的键（2026-12-13 清理结论）
 *
 * 这些键对应的功能已删除（菜单无入口、装钩代码已移入 `docs/回退/`），
 * 但键本身**保留**：备份协议按字符串键名导出/导入，删键会让旧备份里的值变成
 * 「未知键」；保留的成本只是一个默认值，收益是旧备份仍能完整往返。
 *
 * - 动态页过滤：`K_ROAM_DYN_TYPES_ENABLED` / `K_ROAM_DYN_TOPIC` / `K_ROAM_DYN_UP` /
 *   `K_ROAM_DYN_UID` / `K_ROAM_DYN_DUR_FILTER` / `K_ROAM_DYN_PLAY_FILTER` /
 *   `K_ROAM_DYN_LIKE_FILTER` / `K_ROAM_DYN_KW_*`（四项）
 * - 字幕样式/生成：`K_ROAM_SUBTITLE_STYLE_*`（十一项）/ `K_ROAM_SUBTITLE_GENERATE` /
 *   `K_ROAM_SUBTITLE_INJECT_T2CN` / `K_ROAM_SUBTITLE_SAVE`
 * - 播放手势：`K_ROAM_PLAYBACK_SPEED` / `K_ROAM_PINCH_RATIO`
 * - 会员音频：`K_ROAM_MEMBER_AUDIO`
 *
 * **新增功能时不要复用这些键名** —— 旧设备里可能残留 true/自定义值。
 */
object Prefs {

    const val MODULE_PACKAGE = "com.bilipnp.app"

    /** signature 级权限：只保护 module-app → host 这一个方向。 */
    const val PERM_SYNC = "$MODULE_PACKAGE.permission.PREFS_SYNC"

    const val ACTION_PREFS_UPDATE = "$MODULE_PACKAGE.action.PREFS_UPDATE"

    private const val SP_NAME = "bilipnp"
    private const val MODULE_PKG = "com.bilipnp.app"

    // ---- key 白名单（技术方案 §4.1.4）----------------------------------------
    const val K_MASTER = "master"
    const val K_FEAT_ADBLOCK = "feat.adblock"
    const val K_FEAT_QUALITY = "feat.quality"
    const val K_FEAT_SPONSOR = "feat.sponsor"
    const val K_FEAT_COMPAT = "feat.compat"
    const val K_FEAT_ROAM = "feat.roam"
    /**
     * ⚠️ **已废弃（2026-12-13 用户定案：「不联网本来也获取不到片段，开关多余了」）**。
     *
     * 键保留只为兼容：老配置里存过 `false` 的机器升级后不该报错，导入旧备份也不该被拒。
     * **没有任何代码再读它** —— 空降助手的网络能力恒为允许（见
     * `docs/2026-12-13_空降助手菜单重组.md`）。默认值仍是 `false`（历史值），但不起作用。
     */
    const val K_SPONSOR_NET = "sponsor.net"
    const val K_SPONSOR_SUBMIT = "sponsor.submit"

    /**
     * 空降助手批次3（2026-10-14，上游 上游 语义移植）：
     * - K_SPONSOR_MIN_SECONDS：最短跳过时长（秒，Int；`activeBy` 过滤语义）；
     * - 通知类：已跳过 / 发现片段（系统 Toast，仅 feat.sponsor+sponsor.net 下才会发生）；
     * - UI 类：标题标签 / 进度条标记（有片段才渲染，默认开 = 跟随上游）；
     * - K_SPONSOR_PRIVATE_ID：36 位私有 ID（提交/投票身份，空 = 未生成）；
     * - K_SPONSOR_USERNAME：公开用户名（setUsername API，空 = 未设置）；
     * - 统计类：本地跳过次数 / 累计节省毫秒（putLocal 记录，菜单只读展示）。
     */
    const val K_SPONSOR_MIN_SECONDS = "sponsor.min_seconds"
    const val K_SPONSOR_SKIP_ON_SEEK = "sponsor.skip_on_seek"
    const val K_SPONSOR_NOTIFY_SKIPPED = "sponsor.notify.skipped"
    const val K_SPONSOR_NOTIFY_FOUND = "sponsor.notify.found"
    const val K_SPONSOR_NOTIFY_ERROR = "sponsor.notify.error"

    /**
     * 「跳过」按钮的显示时长（2026-11-02 用户要求）。
     *
     * 取值：`segment`（跟随片段时长，片段结束才消失）/ `5s` / `3s`。
     * 只影响**手动跳过按钮**在屏幕上停留多久，不影响跳转逻辑本身。
     */
    const val K_SPONSOR_SKIP_BTN_DURATION = "sponsor.skip_button.duration"
    const val K_SPONSOR_TITLE_LABEL = "sponsor.ui.title_label"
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
     * **跳过上报**开关（2026-10-31 补，对应上游 `trackViewCount`）。
     *
     * 打开后每次成功跳过都会 `POST /api/viewedVideoSponsorTime` 一次 ——
     * 服务端据此累加片段的 `views` 和用户的 `viewCount`。
     * 这是个**匿名计数**请求（只带片段 UUID，不带任何用户 ID），但毕竟还是出站，
     * 所以给一个开关、默认**开**（与上游一致）。
     */
    const val K_SPONSOR_TRACK_VIEW = "sponsor.track_view"

    /**
     * **静音片段**开关（2026-10-31 补，对应上游 `muteSegments`）。
     *
     * 服务端标注 `actionType == "mute"` 的片段**不跳过**，只把音量压到 0
     * （画面里往往有重要信息，只是声音是广告）。默认**开**（与上游一致）。
     */
    const val K_SPONSOR_MUTE = "sponsor.mute"

    /**
     * **弹幕空降**开关（2026-11-01 第二批，对齐上游 `enableDanmakuSkip`）。
     *
     * B 站观众在弹幕里刷「空降 03:20」「正片 05:12」这类时间点提示 ——
     * 打开后播放开始时自动跳到被提到最多的那个时间点（只跳一次）。
     *
     * ⚠ 刻意偏离：不做上游的「偏移量弹幕」（`danmakuOffsetMatchingRegexPattern`
     * 匹配「右滑5下」那类），它依赖播放器手势层，7.4.0 侧没有可靠锚点。
     */
    const val K_SPONSOR_DANMAKU_SKIP = "sponsor.danmaku_skip"

    /**
     * **UP 主白名单**（2026-11-01 第二批，对齐上游 `whitelistedChannels`）。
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
     * **首页缩略图标签**开关（2026-11-01，对齐上游 `fullVideoSegments` +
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
     * **服务器连接**（2026-11-04，用户：「按浏览器插件加备用和自定义」）。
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
     * **单个节点的启用开关**（2026-11-04 用户：「备用地址/自定义地址改成开关启用停用」）。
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
     * 上游点「开始标记」用的是 `Config.config.defaultCategory`（默认 `chooseACategory`，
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
     * 去广告子项（哔哩漫游 B 类批1，2026-10-13；锚点 classes12 实测）。
     * 默认开：跟随 feat.adblock 的默认语义；可单独关。
     */
    const val K_ADBLOCK_HONOR = "adblock.honor"
    const val K_ADBLOCK_LIVE_ORDER = "adblock.liveorder"
    const val K_ADBLOCK_RELATE_PROMO = "adblock.relatepromo"
    const val K_ADBLOCK_VIDEO_RELATE_CLEAN = "adblock.video.relate_clean"
    const val K_ADBLOCK_VIDEO_RESERVATION = "adblock.video.hide_reservation_banner"

    /**
     * 评论过滤（哔哩漫游 B 类批1，2026-10-13；锚点 classes13 实测：
     * ReplyMoss.mainList/dialogList/previewList + ReplyInfo.content.message）。
     * 过滤类默认关（BLOCKER-3：装上即无行为变化）。
     */
    const val K_ADBLOCK_COMMENT_KEYWORDS = "adblock.comment.keywords" // \n 分隔，≤64 条
    const val K_ADBLOCK_COMMENT_REGEX = "adblock.comment.regex"       // 关键词按正则解释
    const val K_ADBLOCK_COMMENT_ONLYAT = "adblock.comment.onlyat"     // 屏蔽只含@的评论
    const val K_ADBLOCK_COMMENT_LEVEL = "adblock.comment.level"       // 数字字符串，"0"=关闭

    /**
     * 屏蔽UP主带货评论（2026-10-16，对齐 上游 `Settings.BlockCommentGoods` + `ReplyListBase.needRemove(goods)`）。
     *
     * 上游 `ReplyMainList.kt:69` / `ReplyDetailList.kt:31` 把该开关传进评论列表过滤。
     * 判据逐字照抄见 [com.bilipnp.app.feature.adblock.CommentFilter.isGoodsComment]。
     */
    const val K_ADBLOCK_COMMENT_GOODS = "adblock.comment.goods"

    /**
     * 屏蔽评论氛围反馈（2026-10-16，对齐 上游 `Settings.BlockCommentFeedback` +
     * `ReplyMainList.kt:50`：`reply.qoe.type == 3` → `reply.clearQoe()`）。
     *
     * 上游判定用的 `QoeType` 3 = 氛围反馈弹层；本模块只比对数值/枚举名，
     * 拿不到就放行（fail-open）。
     */
    const val K_ADBLOCK_COMMENT_FEEDBACK = "adblock.comment.feedback"

    /**
     * 屏蔽弹幕氛围反馈（2026-10-16，对齐上游 `Settings.BlockDmFeedback` +
     * `patches/okhttp/hooks/DmQoeShow.kt`：`/x/v2/dm/qoe/show` 直接返回 `show=false`）。
     */
    const val K_ADBLOCK_DM_FEEDBACK = "adblock.dm_feedback"

    /**
     * 「隐藏右上角热门活动图标」（漫游X `Settings.BlockTopActivity`）。
     *
     * 上游走 moss **响应处理器代理**（`MossResponseHandlerProxy`）：替换传给
     * `ResourceMoss#topActivity` 的 `MossResponseHandler` 实参，让 `onNext` 载荷
     * （`TopActivityReply`）到不了宿主。
     */
    const val K_ROAM_BLOCK_TOP_ACTIVITY = "roam.block_top_activity"

    /** 过滤搜索（按内容）：搜索结果 AvItem 标题关键词（\n 分隔，≤64 条）。 */
    const val K_ADBLOCK_SEARCH_KEYWORDS = "adblock.search.keywords"

    /**
     * 「按关键词净化搜索结果」的**开关**（2026-10-31 用户：与首页「按关键词过滤」同一形态
     * = 开关 + 逗号分隔输入框）。
     *
     * 默认 **true**：老用户已经填了关键词的，升级后不该被这个新开关静默关掉。
     */
    const val K_ADBLOCK_SEARCH_KEYWORDS_ON = "adblock.search.keywords_on"
    const val K_ADBLOCK_SEARCH_REGEX = "adblock.search.regex"

    /**
     * 按类型净化搜索结果的类型集合（上游 `Settings.FilterSearchType`，键 `filter_search_type`）。
     *
     * 空集 = 不干预（这也是宿主默认：装了模块不会被乱删搜索结果）。
     * 合法取值与中文名见 `feature/adblock/SearchTypeFilter.kt` 的 `TYPES`；
     * 上游的 `bangumi` → `ogv_pgc`/`bgm_media`/`pgc_media` 与 `ad` → `product`/`special_s`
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
     * 屏蔽番剧页面广告（上游 `Settings.BlockBangumiPageAds`，键 `block_bangumi_page_ads`）。
     *
     * 上游实现落在 **okhttp 侧**：`patches/okhttp/hooks/BangumiMaterial.kt` 拦
     * `/pgc/activity/deliver/material/receive`（`receive-activity` 是该片段的子串，
     * 一条 `contains` 覆盖上游 OR 的两个分支），把 `data` 换成 `{"container":[]}`、
     * 仅保留 `watch_count_down_cfg`。**不依赖宿主缺失的 `viewunite` 类族**。
     * 见 `feature/adblock/BangumiAdsFeature.kt`。
     */
    const val K_ADBLOCK_BLOCK_BANGUMI_ADS = "adblock.block_bangumi_ads"

    /**
     * 屏蔽视频详情页的「开通大会员」提示（无上游对应项，2026-11-06 用户提出）。
     *
     * hook 点（dexsql 对 `phone-bili-base-20261026.apk` 取证，见 `feature/adblock/VipTipFeature.kt`
     * 文件头）：视频详情页大会员提示条的数据源是 `com.bapis.bilibili.app.view.v1.ViewReply`
     * 的 `vip_active`(String) 字段（服务端下发；dex 与资源里都没有「开通大会员」文案字面量），
     * 经 `tv.danmaku.bili.videopage.data.view.helper.f#b()` 拷进 `BiliVideoDetail.vipActive`，
     * 再由 `tv.danmaku.bili.videopage.player.viewmodel.d#F(BiliVideoDetail)` 推进 LiveData 渲染。
     * 实现把 `ViewReply#getVipActive()` 的返回值置空 —— 提示条拿不到内容就不渲染。
     * 见 `feature/adblock/VipTipFeature.kt`。
     */
    const val K_ADBLOCK_RM_VIP_TIP = "adblock.rm_vip_tip"

    /**
     * 「移除首页搜索框内的文字」（无上游对应项，2026-11-06 用户提出）。
     *
     * hook 点（dexsql 对 `phone-bili-base-20261026.apk` 取证，链路见
     * `feature/home/HomeSearchTextFeature.kt` 文件头）：首页顶部搜索胶囊的轮播文字
     * （热搜词/「大家都在搜」）由 `tv.danmaku.bili.ui.main2.basic.BaseMainFrameFragment#du(CharSequence)`
     * 写进 `tv.danmaku.bili.widget.SwitchTextView`（全 dex 唯一 setText 通道）。
     * 实现把 `du` 的入参替换为 `""` 后照常 proceed —— 搜索框、图标与点击跳转全部保留，只有文字为空。
     */
    const val K_HOME_RM_SEARCH_TEXT = "home.rm_search_text"

    /**
     * 允许非会员上传 GIF 动图（上游 `Settings.UnlockGif`，键 `unlock_gif`）。
     *
     * 上游实现在 **okhttp 侧**两处：`patches/okhttp/hooks/VipPrivilegeInfo.kt`
     * （`/x/vip/vip_privilege/info` + `privilege_key=vip_pick_up_animated_image_in_reply`
     * → `data.allow=true` / `data.is_vip=true`）与 `patches/okhttp/hooks/ReplyAdd.kt`
     * （`/x/v2/reply/add` → `content.picture_scale=1.5`，每个 picture 去掉 `top_right_icon`
     * 并置 `play_gif_thumbnail=true`）。见 `feature/roam/GifReplyFeature.kt`。
     */
    const val K_ROAM_UNLOCK_GIF = "roam.unlock_gif"

    // ------------------------------------------------------------------
    // AB 配置面（上游 `patches/ConfigPatch.kt` 的 `AbHook(...)` 一族）
    //
    // 上游对 `getAb(key, defValue, origin)` 的改写：命中 abHooks 表且对应设置开启时，
    // 直接返回表里的定值，忽略 `origin`；不在表里则原样返回。
    //
    // 宿主锚点（7.4.0 实测，见 `_scratch/implof.py`）：
    //   `com.bilibili.lib.blconfig.ConfigManager.ab()`（static，返回 `Contract`）
    //   `com.bilibili.lib.blconfig.Contract.get(String,Object)Object`（接口方法）
    //   具体实现类 `com.bilibili.lib.blconfig.internal.y`（public `get`，code 0x3ec4a4）
    // 本模块在运行期由 `ConfigManager.ab()/config()` 的返回值**动态取到实现类**再挂，
    // 不硬编码混淆类名。见 `feature/adblock/AbConfigFeature.kt`。
    // ------------------------------------------------------------------

    /**
     * 禁用 AVIF 图像格式（上游 `Settings.DisableAvif`，键 `disable_avif`）。
     *
     * 上游 `AbHook(DisableAvif, true, "ff.image.avif_degrade", "ff_noavif_enable")`。
     */
    const val K_ADBLOCK_DISABLE_AVIF = "adblock.disable_avif"

    /**
     * 强制旧版收藏逻辑（上游 `Settings.ForceOldFav`，键 `old_fav`）。
     *
     * 上游 `AbHook(ForceOldFav, false, "ff_player_fav_new")`：关掉新版收藏面板，
     * 恢复「点按弹选择文件夹」。
     */
    const val K_ROAM_FORCE_OLD_FAV = "roam.force_old_fav"

    /**
     * 禁止直播及视频 P2P 上传（上游 `Settings.DisableP2PUpload`，键 `disable_p2p_upload`）。
     *
     * 上游三条：`AbHook(DisableP2PUpload, true, "ff_live_room_player_close_p2p")`
     * 与 `AbHook(DisableP2PUpload, false, "ijkplayer.p2p_hot_push", "ijkplayer.p2p_upload")`
     * —— 注意同一设置对应的目标值在 AB 与 ijk 两族里**相反**，本模块按上游逐键赋值。
     */
    const val K_ROAM_DISABLE_P2P_UPLOAD = "roam.disable_p2p_upload"

    /**
     * ~~添加频道中心（上游 `Settings.AddChannel`，键 `add_channel`）~~：
     * **2026-10-21 用户要求删除**。宿主 7.4.0 的频道页
     * （`com.bilibili.pegasus.channelv2.alllist.ChannelAllActivity`）打开后一律显示
     * 「页面加载失败，请重试」—— 与 `docs\交接文档-2026-10-21.md` §2.5 记录的
     * 「分区页加载失败（版本侧问题，LSPosed 停用模块后照样失败）」同源，
     * 入口插进去也点不开内容，整项下线（键、白名单、默认值、菜单行、单测一并移除）。
     */

    /**
     * 批1净化补全（2026-10-14；锚点：哔哩漫游 He.java / C0012ab.java / RuntimeHelper，
     * 7.4.0 签名级复核见 HookRegistry 登记）。全部默认关（BLOCKER-3：装上即无行为变化）。
     */
    const val K_ADBLOCK_BLOCK_COMMENT = "adblock.block_comment"       // 屏蔽视频评论区（ReplyMoss.mainList）
    const val K_ADBLOCK_COMMENT_GUIDE = "adblock.comment_guide"       // 屏蔽评论引导（ViewReply LikeCustom/ReplyPreface）
    const val K_ADBLOCK_WORD_SEARCH = "adblock.word_search"           // 屏蔽评论关键词搜索行内链接（Content.internalGetUrls）
    const val K_ADBLOCK_PURIFY_SPACE = "adblock.purify_space"         // 净化用户空间（JSON钩 BiliSpace）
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
     * 「净化用户空间」自定义字段名集（哔哩漫游 customize_space set 语义）：
     * 逗号/换行分隔的 BiliSpace JSON 字段名，命中即置 null；空 = 仅移除 adV2。
     */
    const val K_ADBLOCK_SPACE_KEYS = "adblock.space.keys"

    /**
     * 「移除视频下方所有内容」模式（哔哩漫游 remove_video_relate_{promote,only_av,nothing} 归一）：
     * "off"=关 / "nothing"=清空全部推荐 / "only_av"=只保留普通视频（goto=av）。
     */
    const val K_ROAM_RELATE_MODE = "roam.relate.mode"

    /** 赞助片段分类的四态模式键前缀（验收 BLOCKER-6：不是 9 个布尔开关）。 */
    const val K_SPONSOR_MODE_PREFIX = "sponsor.mode."

    /** 漫游 lite 的逐开关键前缀（D4：漫游留在 v1；法律红线四机制除外）。 */
    const val K_ROAM_PREFIX = "roam."

    /** 解码模式（auto / v3_hw / software，对齐上游 `bili_part_fix.xml` 契约）。 */
    const val K_COMPAT_COMMENT_IMAGE = "compat.comment_image"
    const val K_COMPAT_SMALL_STATION = "compat.small_station"
    const val K_COMPAT_UGC_SEASON_MULTIPART = "compat.ugc_season_multipart"
    const val K_COMPAT_WATCH_LATER = "compat.watch_later"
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
     * 插帧方式（2026-12-09 用户：「设置里加下拉菜单选项可以选择用什么方式插帧」）。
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
     * 「同时应用于视频下方推荐」（哔哩漫游 B 类批1）：
     * 开启后 home 过滤器的标题关键词规则同时作用于视频下方推荐列表
     * （`ViewReply.getRelatesList` / `RelatesFeedReply.getListList`）。
     * 属 `roam.` 前缀白名单，默认关。
     */
    const val K_ROAM_ALSO_RELATE = "roam.home.also_relate"

    /**
     * 「关注页」（原「动态页」）—— 2026-10-22 用户定案后**只剩两项功能**。
     *
     * - [K_ROAM_DYN_TYPES]：「按类型过滤」。**逗号/换行分隔的类型编号**（上游
     *   `arrays.xml#biliroaming_dynamic_type_values`）：1=转发 2=投稿视频 3=番剧电影
     *   4/14=付费内容 5=折叠 6=文字 7=图文 8=文章 9=音频 10=通用方形 11=通用竖形 12=直播
     *   13=播放列表 15=广告 16=小程序 17/21=订阅 18=直播推荐 19=横幅 20=合集 22=故事
     *   23=话题推荐 24=付费更新 25=话题集合 26=通知。判定 `DynamicItem.cardTypeValue ∈ 集合`
     *   ⇒ 从列表移除；名称表见 [com.bilipnp.app.feature.roam.DynFilterPolicy]。
     * - [K_ROAM_DYN_KEYWORDS]：「按关键词过滤」。`\n` 分隔 ≤64，命中动态正文
     *   （`moduleDesc.text`）或转发说明（`extend.origDescList[].origText`）即移除。
     * - [K_ROAM_DYN_REGEX]：关键词按正则解释（默认关，与其它关键词过滤同口径）。
     *
     * 落点：`DynamicMoss.dynAll` 与 `dynVideo` 两条回包（上游 `DynAll.kt` / `DynVideo.kt`）。
     * 其余动态类开关（屏蔽无权查看 / 跳转广告 / 直播预约 / 推广 / 动态视频 / 标签栏八项）
     * 已按用户要求**整块删除**（键、实现、单测一并下线）。
     */
    const val K_ROAM_DYN_TYPES = "roam.dyn.types"
    /** 「移除 up主的推荐」：动态列表里的「推荐 up 主」卡片。 */
    const val K_ROAM_DYN_HIDE_UP_RECOMMEND = "roam.dyn.hide_up_recommend"

    /**
     * 「热门净化」三件套（哔哩漫游 B 类批1，2026-10-13）：
     * 逗号/换行分隔，可用值 `topbar`（热门顶栏）/ `topic`（热门话题）/
     * `follow`（热门推荐关注）。命中即从 `PopularMoss.list(PopularResultReq)`
     * 的 itemsList 移除对应 Card$ItemCase 卡型。空串 = 功能关。
     */
    const val K_ROAM_HOT_ITEMS = "roam.hot.items"

    const val K_ROAM_DYN_KEYWORDS = "roam.dyn.keywords"
    const val K_ROAM_DYN_REGEX = "roam.dyn.regex"
    /** 按关键词过滤子页的另外三组（内容组复用 [K_ROAM_DYN_KEYWORDS]）。 */
    const val K_ROAM_DYN_UP = "roam.dyn.up"
    const val K_ROAM_DYN_UID = "roam.dyn.uid"
    const val K_ROAM_DYN_TOPIC = "roam.dyn.topic"

    /** 关键词四组各自的开关（2026-10-22 用户：子页 4 项都要有开关）。 */
    const val K_ROAM_DYN_KW_CONTENT_ENABLED = "roam.dyn.kw_content_enabled"
    const val K_ROAM_DYN_KW_UP_ENABLED = "roam.dyn.kw_up_enabled"
    const val K_ROAM_DYN_KW_UID_ENABLED = "roam.dyn.kw_uid_enabled"
    const val K_ROAM_DYN_KW_TOPIC_ENABLED = "roam.dyn.kw_topic_enabled"
    const val K_ROAM_DYN_TYPES_ENABLED = "roam.dyn.types_enabled"
    const val K_ROAM_DYN_DUR_FILTER = "roam.dyn.dur_filter"
    const val K_ROAM_DYN_DUR_RANGE = "roam.dyn.dur_range"
    const val K_ROAM_DYN_PLAY_FILTER = "roam.dyn.play_filter"
    const val K_ROAM_DYN_PLAY_RANGE = "roam.dyn.play_range"
    const val K_ROAM_DYN_COMMENT_FILTER = "roam.dyn.comment_filter"
    const val K_ROAM_DYN_COMMENT_RANGE = "roam.dyn.comment_range"
    const val K_ROAM_DYN_LIKE_FILTER = "roam.dyn.like_filter"
    const val K_ROAM_DYN_LIKE_RANGE = "roam.dyn.like_range"

    /**
     * 批次14 · 首页 JSON 面六项（上游 `patches/json/PegasusPatch.java` + `JSONPatch.java:203-205`，2026-10-17）：
     *
     * 热门四件 = 上游 `PegasusPatch#getToRemovePopularIndexes(List<Card>)`（`:1177`）的四条谓词，
     * 钩点同本模块 `PopularMoss.list`（7.4.0 的 `PopularReply.items` 元素类型是
     * `com.bapis.bilibili.app.card.v1.Card`）：
     * - [K_ROAM_HOME_BLOCK_POPULAR_TOP] → `Card.hasPopularTopEntrance()`（顶部分类入口卡）；
     * - [K_ROAM_HOME_BLOCK_POPULAR_TOPIC] → **7.4.0 是 `Card.hasHotTopic()`**（上游写的 `hasTopicList()`
     *   在本版本不存在，已由 `card/v1/Card` 全部 `has*` 方法实测确认）；
     * - [K_ROAM_HOME_BLOCK_POPULAR_UP] → `hasRcmdOneItem() && getRcmdOneItem().getBase().getCardGoto().startsWith("up_rcmd")`；
     * - [K_ROAM_HOME_BLOCK_POPULAR_LIVE] → `hasSmallCoverV5() && getSmallCoverV5().getBase().getCardGoto().startsWith("live")`。
     *
     * - [K_ROAM_HOME_NO_AUTO_REFRESH] → 上游 `shouldDisableAutoRefresh()` + `customPegasusConfig(Config)`：
     *   把 `pegasus.api.modelv2.Config` 的 `autoRefreshTimeByActive` / `autoRefreshTimeByAppear` 写成 `-1L`。
     *   **7.4.0 的 Config 只有这两个字段**（上游还写 `autoRefreshByBehavior` / `autoRefreshTimeByBehavior`，
     *   那两条 7.7.6+ 才存在，本版本不写、如实记录）。
     *
     * - [K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE] → fastjson 解析出
     *   `com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceConfig` 时整条返回 null
     *   （等价上游 `JSONPatch.java:203-205` 的 `return null`），复用同一个 fastjson 钩面。
     */
    const val K_ROAM_HOME_BLOCK_POPULAR_TOP = "roam.home.block_popular_top_entrance"

    const val K_ROAM_HOME_BLOCK_POPULAR_TOPIC = "roam.home.block_popular_topic_list"

    const val K_ROAM_HOME_BLOCK_POPULAR_UP = "roam.home.block_popular_rcmd_up"

    const val K_ROAM_HOME_BLOCK_POPULAR_LIVE = "roam.home.block_popular_live"

    const val K_ROAM_HOME_NO_AUTO_REFRESH = "roam.home.disable_auto_refresh"

    const val K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE = "roam.home.block_recommend_guidance"

    /**
     * 批次15 · 弹幕与播放器 protobuf 面（上游 `protobuf/hooks` 的 DmView / DmSegMobile /
     * PlayURLPlayConf / ViewContinuousPlay / ViewProgress，2026-10-17）：
     * - [K_ROAM_DM_TIME_AIRBORNE]：给含时间点的弹幕写 `airborne:<秒*1000>`，使其可空降。
     * - [K_ROAM_DM_OLD_PANEL]：回落旧版弹幕设置面板。上游改的是 kv 实验位
     *   `dm_config_panel_exp`，7.4.0 的 `DmViewReply` 没有 kv 字段 ⇒ 本模块改为清空
     *   `playerConfig.danmukuPlayerConfigPanel`，差异见 [DmPlayerPolicy]。
     * - [K_ROAM_DM_AI_SUBTITLE]：没有简中字幕时把 `ai-zh` 字幕升为 `zh-Hans` + CC。
     * - [K_ROAM_DM_REMEMBER_LOSSLESS]：记住无损音质开关状态（上游另有独立的
     *   LosslessEnabled 值，7.4.0 没有可读的本地记录点 ⇒ 本模块钉为「开启」，如实半装）。
     * - [K_ROAM_DM_NO_AUTO_NEXT]：清空 `ContinuousPlayReply.relates`，小窗不连播。
     * - [K_ROAM_DM_NO_SEGMENTED]：`ViewProgressReply.pointPermanent = false`。
     */

    const val K_ROAM_DM_TIME_AIRBORNE = "roam.dm.time_airborne"

    const val K_ROAM_DM_OLD_PANEL = "roam.dm.old_panel"

    const val K_ROAM_DM_AI_SUBTITLE = "roam.dm.auto_select_ai_subtitle"

    const val K_ROAM_DM_REMEMBER_LOSSLESS = "roam.dm.remember_lossless"

    const val K_ROAM_DM_NO_AUTO_NEXT = "roam.dm.disable_auto_next_play"

    const val K_ROAM_DM_NO_SEGMENTED = "roam.dm.disable_segmented_section"

    /**
     * 批次16 · 视频详情页剩余项（上游 上游，2026-10-17）：
     * - [K_VIDEO_BLOCK_FAN_GUIDE]：「屏蔽关注UP主引导」。上游 `patches\okhttp\hooks\ViewLikeTriple.kt`
     *   在 `/x/v2/view/like/triple` 的响应里把 `data.prompt` 置 false；7.4.0 dex 里有该 URL
     *   （`str "/x/v2/view/like/triple"` 1 hit），落到本模块的 okhttp 汇聚点改写 JSON。
     * - [K_VIDEO_HIDE_ACTIVITY_TAB]：「隐藏活动标签」。上游 `patches\okhttp\BangumiSeasonHook.kt:92`
     *   在番剧 season JSON 里 `data.remove("activity_tab")`；7.4.0 的 season 路径
     *   `/pgc/view/v2/app/season` 与 `/pgc/view/v2/app/fav/season` 均在（各 1 hit，出自上游
     *   `patches\okhttp\hooks\Season.kt:10-11` 的同类判定）。
     * - [K_VIDEO_RELATE_ONLY_AV] / [K_VIDEO_RELATE_NOTHING]：「仅UP主投稿视频」「移除所有内容」。
     *   上游 `Settings.RemoveRelateOnlyAv` / `RemoveRelateNothing`；本模块把这两个上游开关做成
     *   独立布尔键，与既有的合并项 [K_ROAM_RELATE_MODE]（`AdFilter.normalizeRelateMode`）**并集生效**，
     *   优先级 nothing > only_av > mode，实装在 `feature\adblock\AdblockFeature.kt` 的 site1。
     * - [K_VIDEO_STORY_TYPES]：「竖屏模式视频过滤」的类型清单（每行一个 goto 片段，空 = 不过滤）。
     *   上游 `PegasusPatch.filterStory` 读 `Settings.FilterStory` 后 `story.getGoto().contains(type)`；
     *   7.4.0 的对应锚点是 `com.bilibili.video.story.api.StoryFeedResponse#getItems()` 与
     *   `com.bilibili.video.story.StoryDetail#getGoto()`（均在位）。
     */
    const val K_VIDEO_BLOCK_FAN_GUIDE = "roam.video.block_fan_guide"

    const val K_VIDEO_HIDE_ACTIVITY_TAB = "roam.video.hide_activity_tab"

    const val K_VIDEO_RELATE_ONLY_AV = "roam.video.relate_only_av"

    const val K_VIDEO_RELATE_NOTHING = "roam.video.relate_nothing"

    const val K_VIDEO_STORY_TYPES = "roam.video.story_types"

    /**
     * 批次17 · 用户空间页（「哔哩漫游X 有、本模块原先只有占位行」的一项，2026-10-17）：
     *
     * - [K_ROAM_SPACE_IGNORE_BLACKLIST]：「允许查看拉黑你的UP主空间」。
     *   上游出处 `patches\okhttp\hooks\Space.kt`：
     *   `shouldHook = (FixSpace || SkinJson.isNotEmpty || IgnoreBlacklist) && url.contains("/x/v2/space?") && status.isOk`，
     *   黑名单分支 = `response.toJSONObject().apply { optJSONObject("data")?.remove("hidden_attribute") }.toString()`。
     *
     * 7.4.0 宿主实测（dxq.py，18 个 classes*.dex）：
     * - `str "/x/v2/space?"` → 0 hit，但 `str "/x/v2/space"` → 34 hit（classes14=29 / classes2=4 / classes9=1）
     *   ⇒ 7.4.0 的空间接口路径不再带 `?` 后缀判定，本模块改按**路径前缀** `/x/v2/space` 判定；
     * - `str "hidden_attribute"` → 1 hit（classes14.dex，仅字符串表条目）⇒ 该字段确实由宿主解析。
     *
     * 与上游的**刻意差异**：上游同一处钩子还含「修复UP主空间」（`!respOk` 时用签名 API 重取）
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

    /**
     * 批次18 · 默认清晰度三项 + 数量精确展示（2026-10-17）：
     *
     * - [K_ROAM_QN_HALF] / [K_ROAM_QN_FULL_WIFI] / [K_ROAM_QN_FULL_MOBILE]：上游
     *   `patches\VideoQualityPatch.java` 的 `halfScreenQuality()` / `fullScreenQuality()` /
     *   `mobileFullScreenQuality()`，生效处是 `getMatchedHalfScreenQuality()`（`"1"` = 跟随全屏）
     *   与 `@Keep getMatchedFullScreenQuality() = isWifiConnected() ? fullScreenQuality() : mobileFullScreenQuality()`。
     *   取值 = qn 字符串（`"0"` 关、`"1"` 跟随全屏（仅半屏项）、16/32/64/74/80/112/116/120 对应各档）。
     *
     * 7.4.0 宿主实测（dxq.py）：`PlayViewReq` 只有 `setQn/setFnval/setFourk/...`，**没有任何屏幕状态字段**
     * ⇒ 请求层无法区分半屏/全屏，上游那套「宿主在起播处按半屏/全屏分别取值」的编译期注入在本模块不成立。
     * 本模块的实现口径（如实半装）：**全屏档按当前网络生效，半屏档只作为「全屏档关闭时的默认」**，
     * 且只在请求 qn「低于目标档」时提升，用户本次会话在画质面板选过档（`QualityFeature` 的 desired）时不介入。
     * 另有宿主自身键 `player_default_qn_metered`（classes10.dex，1 hit）说明「移动网络默认清晰度」在宿主侧确实存在，
     * 但本模块不改宿主私有 SP，只走请求侧。
     *
     * - [K_ROAM_NUMBER_EXACT]：「数量精确展示」。上游 `patches\NumberFormatPatch.kt` 是
     *   `@Keep onMineBindAccountState(fragment, accountMine)` / `onSpaceBindAccountState(fragment, memberCard)`
     *   这类**宿主回调注入**，只覆盖「我的页」与「空间页」的账号数字（关注/粉丝/获赞）。
     *   本模块运行期无该回调落点，改钩宿主自己的格式化工具 `com.bilibili.base.util.NumberFormat`
     *   （classes16.dex）⇒ **覆盖面比上游宽**（所有走该工具的数量都变精确），如实记为半装。
     */
    const val K_ROAM_QN_HALF = "roam.qn.half_screen"
    const val K_ROAM_QN_FULL_WIFI = "roam.qn.full_screen_wifi"
    const val K_ROAM_QN_FULL_MOBILE = "roam.qn.full_screen_mobile"

    /**
     * 小窗清晰度（2026-10-30 用户：「下面再加一个小窗清晰度跟跟随全屏清晰度」）。
     *
     * 与前三项同一套取值（`0` 关 / `1` 跟随全屏 / 16…120）。
     * 7.4.0 的 `PlayViewReq` 同样拿不到「当前是小窗」的状态，所以它是**最低优先级的兜底**：
     * 全屏档与半屏档都没配时才用（见 `DefaultQnPolicy.resolve`），如实记为半装。
     */
    const val K_ROAM_QN_MINI = "roam.qn.mini_window"
    const val K_ROAM_NUMBER_EXACT = "roam.number.exact"

    /**
     * 批次19 · 详情页两项（2026-10-17）：
     * - [K_ROAM_NOLOCK_ORIENTATION]：「不锁定屏幕旋转方向」。上游 `PlayURLPlayViewUGC.kt:61-80` 是
     *   **运行期响应侧**逻辑（读 `reply.videoInfo.streamListList[].dashVideo.width/height` →
     *   竖屏写 `SCREEN_ORIENTATION_UNSPECIFIED`、横屏写 `BEHIND`），7.4.0 锚点实测在位
     *   （`PlayURLMoss#playView`、`PlayViewReply#getVideoInfo`、`Stream#hasDashVideo/getDashVideo`、
     *   `DashVideo#getWidth/getHeight`、`VideoDetailsActivity#onResume`）⇒ 可照搬。
     *   本模块把「取当前活动」换成钩详情页 `onResume` 记弱引用，并挂 `PlayURLMoss#playView`
     *   （番剧/UGC 共用入口），少了上游的 `Utils.isHd()` 前置。
     * - ~~`roam.add_podcast`（添加听视频）~~：**2026-10-21 用户要求删除**（7.4.0 CN 版自带听视频，
     *   插了也是重复；菜单行与实现一并移除，键名不再保留）。
     */
    const val K_ROAM_NOLOCK_ORIENTATION = "roam.nolock_orientation"

    /*
     * 批次20（哔哩漫游 lite · 视频详情页）
     *
     * - [K_ROAM_COMMENT_CHECK]：「报告评论审查结果」。上游 `utils/CommentChecker.kt`（123 行）在评论发出后
     *   `Utils.async(500)` 先查一次 `ReplyMoss#replyInfo(rpid)`：拿到 `ReplyInfoReply.getDefaultInstance()`
     *   且异常码不是 -404 时，再用 `detailList(oid, root=rpid, type=1)` 区分「被折叠」（异常码 12006 才是
     *   「被删除」）；随后 8s（带图 15s）复查一次，结果用 AlertDialog 弹出。
     *   7.4.0 锚点实测在位（classes13.dex）：`ReplyInfoReq.newBuilder()`、`ReplyInfoReply.getDefaultInstance()`、
     *   `DetailListReq.newBuilder()`（`setOid/setRoot/setType`）、`ReplyMoss#replyInfo/detailList`、
     *   `BusinessException#getCode`；发布请求走 okhttp `POST /x/v2/reply/add`（classes5/classes15 命中）。
     *   本模块的实现差异（半装）：①只做「发出后查一次 + 复查一次」的两段式，不搬上游的模块关键词拉黑提示
     *   （那是作者侧的自律提醒，与本模块功能无关）；②结果用 Toast 呈现而不是 AlertDialog，避免在别人的
     *   Activity 上弹窗打断播放；③oid/message 从 `/x/v2/reply/add` 的表单请求体里取，取不到就只按 rpid
     *   判「有效 / 无效」，不再区分折叠与删除。
     */
    const val K_ROAM_COMMENT_CHECK = "roam.comment_check"

    /**
     * - K_ROAM_LIVE_MAX_QN：「默认原画」（直播）。上游 `patches/okhttp/hooks/RoomPlayInfo.kt`：
     *   取流 URL 的 `qn` 缺失/为 `0` 时重新签名并塞 `qn=10000`，响应侧按
     *   「`accept_qn` 条数降序 → 与请求 qn 差值升序 → `hevc` 末位」收敛到 1 条 codec。
     *
     * 7.4.0 实测（`_scratch/dxq.py`，classes4.dex）：宿主**自带**签名能力
     * `com.bilibili.nativelibrary.LibBili#signQuery(java.util.Map)`（公开静态，返回 `SignedQuery`，
     * `toString()` 即已签名 query），另有 `LibBili#getAppKey()`。上游 `Utils.signQuery` 本身就是
     * patcher 从宿主抄过去的空桩，所以本模块改走反射宿主签名 —— **不携带 appkey/appsec**，
     * 也不要求用户在设置里填（见 `feature/roam/AppSigner.kt`）。
     *
     * 半装说明：只抬 qn 与收敛 codec，未做上游同文件的「优选 gotcha CDN」（那属 CDN 边缘待拍板项）。
     */
    const val K_ROAM_LIVE_MAX_QN = "roam.live.max_qn"

    /**
     * - K_ROAM_FIX_SPACE：「修复UP主空间」。上游 `patches/okhttp/hooks/Space.kt:41-47`：
     *   `/x/v2/space` 响应 `code != 0`（被风控/隐私挡）时，改用公开账号卡
     *   `https://account.bilibili.com/api/member/getCardByMid?mid=<vmid>`（上游 `BiliRoamingApi.kt:31`
     *   的 `BILI_CARD_URL`）取 `card`，再拼一份最小可用空间 JSON 顶上。
     *
     * 7.4.0 实测：`/x/v2/space?` 整串 0 hit、`/x/v2/space` 34 hit、`hidden_attribute` 1 hit
     * （classes14.dex）⇒ 路径级判定可用。★该卡片接口**不需要签名**，所以本项不依赖 `AppSigner`。
     *
     * 半装说明：重建 JSON 的字段集与上游一致，但 `archive/season/…` 等板块只给 `count=0` 的空列表，
     * 不搬上游的动态流与投稿列表（那需要额外接口）；`description`/`sign` 带「该页面由哔哩NP修复」标记。
     */
    const val K_ROAM_FIX_SPACE = "roam.fix_space"

    /**
     * 批次4 · 播放体验（哔哩漫游 C0161h6 case5/11/12/15 对应，2026-10-14）：
     * - K_ROAM_DANMAKU_WEIGHT：弹幕屏蔽等级（Int；保留 weight>=阈值，<=0=关；
     *   7.4.0 无 colorfulSrc → 渐变色弹幕不实现）；
     * - K_ROAM_PLAYER_NO_LONGPRESS：禁长按加速（GestureService 4 类 onLongPress 跳过）；
     * - K_ROAM_PLAYER_FAKE_MULTIWINDOW：伪装非多窗口（isInMultiWindowMode→false）；
     * - K_ROAM_LIVE_DOUBLE_PAUSE：直播双击改 暂停/恢复（bridge 缺失回退点赞）；
     * - K_ROAM_LIVE_NO_SWITCH：禁止滑动切换直播间（onInterceptTouchEvent→false）。
     */
    const val K_ROAM_DANMAKU_WEIGHT = "roam.danmaku.weight"
    const val K_ROAM_PLAYER_NO_LONGPRESS = "roam.player.no_longpress_speed"
    const val K_ROAM_PLAYER_FAKE_MULTIWINDOW = "roam.player.fake_multiwindow"

    /**
     * - K_ROAM_LONG_PRESS_SPEED：「长按播放速度」（批次23，String，取值见
     *   `feature/roam/LongPressSpeedPolicy.kt`（已删除），`"0"` = 关闭）。
     *
     * 上游 `patches/PlaybackSpeedPatch.kt` 是**编译期注入** `@Keep longPressSpeed(speed)`
     * （`speed == 2.0f || speed == 3.0f` 时返回 `Settings.LongPressPlaybackSpeed()`），
     * 由 patcher 改进宿主调用点；7.4.0 里没有可注入的字节码，所以本模块改走**运行期**
     * 两段式：①钩宿主 4 个长按手势 handler 的 `onLongPress(MotionEvent)` 打时间戳；
     * ②钩播放器核心 `tv.danmaku.biliplayerimpl.core.r0#b(F)`（改速入口，实测 `b(F)V` 公开），
     * 时间戳新鲜（≤ `LongPressSpeedPolicy.MARKER_TTL_MS`（已删除））且请求值恰好是 2x/3x 时换成用户设定值。
     *
     * 半装说明：判定依赖「长按后短时间内出现的 2x/3x 改速请求」这一时序特征，
     * 若宿主把长按改速走别的入口（不是 `r0#b(F)`），本项不会生效但也不会误伤（原样 proceed）。
     */
    const val K_ROAM_LONG_PRESS_SPEED = "roam.player.long_press_speed"
    const val K_ROAM_LIVE_DOUBLE_PAUSE = "roam.live.double_pause"
    const val K_ROAM_LIVE_NO_SWITCH = "roam.live.no_switch"

    /**
     * - K_ROAM_DISPLAY_SCALE：「调整显示大小」（批次24，String，`"1.0"` = 关闭）。
     *
     * 上游 `patches/DpiPatch.java` 是**编译期注入** `@Keep onCronSetDisplayDensity(float)`
     * （由 patcher 改宿主自己的密度设置入口），7.4.0 里没有可注入的字节码，且
     * `_scratch/dxq.py str "setDisplayDensity"` 只命中 classes2.dex 一条**字符串表条目**、
     * `owner` 找不到持有类 ⇒ 宿主侧没有运行期可钩的密度设置方法。
     *
     * 本模块改走**框架层**：钩 `android.content.res.Resources#getDisplayMetrics()`
     * （boot classpath，签名稳定），把返回的 `DisplayMetrics` 按比例缩放一次
     * （`density` / `scaledDensity` / `densityDpi`，原始值按实例记账，切换档位时从原始值重算）。
     *
     * 半装说明：只缩放 dp/pt/sp 的换算系数，**不重排已经 inflate 出来的视图**，
     * 也不动 px 级硬编码尺寸；已缓存的 `DisplayMetrics` 副本不受影响。
     */
    const val K_ROAM_DISPLAY_SCALE = "roam.display.scale"

    /**
     * - K_ROAM_SUBTITLE_TRANSLATE：「翻译服务提供商」（批次26，String，`"off"` = 关闭，`"google"` = 谷歌免密钥）。
     *
     * 上游 `patches/okhttp/hooks/Subtitle.kt` 在字幕下载响应上分四种转换：`t2cn`（繁转简，带字典）、
     * `en2cn`（英译中，走 `Settings.SubtitleTranslateServer()` 选的微软/谷歌翻译）、`s2cn`、
     * `import`（导入字幕）。本模块只搬 `en2cn` 这一段：钩 okhttp 上带 `zh_converter=en2cn` 的响应，
     * 把 `body[].content` 逐句翻译后写回。
     *
     * 与上游的差异（如实半装）：
     * - 只支持**谷歌免密钥**端点（`translate.googleapis.com/translate_a/single`）：微软端点要订阅密钥，
     *   上游那套 `api-edge.cognitive.microsofttranslator.com` 的取 token 流程本模块不做；
     * - 不搬 `ass→bcc` 转换，所以只对 **JSON(bcc)** 字幕体生效，`.ass` 原文不动；
     * - 不做繁简字典（`t2cn`）与导入字幕（`import`），那两项对应菜单里的「导入及保存字幕」。
     */
    const val K_ROAM_SUBTITLE_TRANSLATE = "roam.subtitle.translate"

    /**
     * 批次36 · 「生成字幕」总开关（Boolean，默认 false）。
     *
     * 上游 `biliroaming_setting_customize_player.xml` 的 `auto_generate_subtitle` 是**一个开关控两条管线**：
     * ① 繁中轨 → 生成简中轨（`SubtitleHook.kt:350-380`）；② 英文字幕 → 三方翻译成简中（`SubtitleHelper.translate`）。
     * 本模块此前把这一行写成 `MenuKit.todo(...)` 灰字占位（无键、点了只弹「未实现」），
     * 而两条管线其实都已落地：① = `SubtitleInjectFeature`（已删除），
     * ② = `SubtitleTranslateFeature`（已删除）。
     * 用户 m04282/m00001 要求「生成字幕加开关」⇒ 本键就是那两条管线的**生成侧**总闸。
     *
     * 语义边界（如实）：
     * - 打开它 = 允许本模块生成/翻译字幕轨（是否真的补轨仍要宿主确实下了繁中轨，见 site49 判定行）；
     * - 既有的「强制简中字幕」开关（[K_ROAM_SUBTITLE_FORCE_HANS]）**仍然独立有效**：
     *   site49 的装载条件是 `生成字幕 || 强制简中`（OR，不破坏老用户的既有配置）；
     * - 「翻译服务提供商」（[K_ROAM_SUBTITLE_TRANSLATE]）不吃本键，避免升级后用户原有的谷歌翻译静默失效。
     */
    const val K_ROAM_SUBTITLE_GENERATE = "roam.subtitle_generate"

    /**
     * 批次27 · 本地保存泰区视频播放进度（Boolean，默认 false）。
     *
     * 钩 `POST /x/v2/history/report` 的表单（`sid`/`epid`/`progress`），宿主上报成功后把进度写进
     * `roam.th.history.<sid>`（形如 `"<epId>|<progress>,<epId>|<progress>"`，按 epId 升序、上限 64 集）。
     *
     * ★ 半装边界：上游的回填侧全在 `BangumiPlayUrlHook` 的 `PlayViewUnite` 钩里，
     * 而 7.4.0 没有 `com.bapis.bilibili.app.viewunite.*` 整族 ⇒ **只记录、不回填**。
     * 记录键落在 `roam.` 命名空间内，因此会随「配置备份」一起导出/还原
     * （对应上游 `BackupHelper` 单独导出 `vhPrefs` 的那一段）。
     */
    const val K_ROAM_THAI_HISTORY = "roam.thai_history"

    /**
     * 批次28 · 禁止自动订阅合集（Boolean，默认 false）。
     *
     * 上游是编译期注入 `SettingsTransfer.shouldAutoSubscribe(original) = false`，
     * 7.4.0 无该静态调用（`str "shouldAutoSubscribe"` 0 hit）；本模块改在**请求侧**做：
     * 拦 `POST /x/v2/fav/video/add` 的请求体，把 `subscribe` 置 0。
     *
     * ★ 半装边界：只覆盖视频收藏这一条请求，合集页/追番等入口不拦。
     */
    const val K_ROAM_NO_AUTO_SUBSCRIBE = "roam.no_auto_subscribe"

    /**
     * 批次29 · 外部视频下载器（Boolean 开关 + String 包名，默认 false / 空）。
     *
     * 上游 `patches/CacheRedirectPatch.kt` 是给宿主菜单点击回调注入 `@Keep onMenuClick(...)`：
     * `menuView.tag.getItemId()` 命中 `VIDEO_DOWNLOAD` / `menu_download` 时，
     * 用 `VideoInfoHolder.currentVideoUrl()` 拉起外部下载器包名，并吞掉宿主自己的下载。
     *
     * 7.4.0 锚点（实测）：`tv.danmaku.bili.ui.video.videodetail.function.MenuFuncSegment`
     * 的 `r1(Ljava/lang/String;)V` 与 `r0()Ljava/util/ArrayList;` 都引用 `VIDEO_DOWNLOAD`，
     * 前者即「按菜单项 id 分发点击」的入口 ⇒ 钩它即可。播放地址由 `PlayURLMoss#playView`
     * 的 `dashVideo.baseUrl` 缓存（TTL 15 分钟）供点击时取用。
     *
     * ★ 半装边界：只拦菜单里的缓存/下载项；宿主播放页之外的入口（离线缓存列表等）不接管。
     */
    const val K_ROAM_EXTERNAL_DOWNLOADER = "roam.external_downloader"

    /** 外部下载器包名（String，默认空 = 未设置 ⇒ 点击时退回宿主自己的下载）。 */
    const val K_ROAM_EXTERNAL_DOWNLOADER_PKG = "roam.external_downloader.pkg"

    /**
     * 批次30 · 重定义双指缩放手势（Boolean，默认 false）。
     *
     * 上游 `patches/PlayerGestureDetectorPatch.kt` 是 patcher 注入 `onScale` / `onScaleBegin` /
     * `onScaleEnd` 三个 `@Keep` 回调，`onScaleEnd` 里按累计缩放把手势换算成
     * `AspectRatio.RATIO_CENTER_CROP`（放大）或 `RATIO_ADJUST_CONTENT`（缩小）再 `setAspectRatio`。
     *
     * 7.4.0 锚点（实测）：手势入口唯一 —— `tv.danmaku.biliplayerimpl.gesture.GestureService$e`
     * 的 `onScaleBegin(ScaleGestureDetector)` / `onScale(...)` / `onScaleEnd(...)`；写入方法是
     * `tv.danmaku.biliplayerv2.service.c0#setAspectRatio(AspectRatio)`（详情页播放器另有 `am(...)`）。
     * 手势类只持有 `GestureService`，拿不到播放器实例 ⇒ 另开捕获钩挂 `<player>#T0()`。
     *
     * ★ 半装边界：捕获不到播放器实例时不做任何事；不搬上游的手势提示 toast 与震动。
     */
    const val K_ROAM_PINCH_RATIO = "roam.player.pinch_ratio"

    /**
     * 批次31 · 导入及保存字幕（两个 Boolean，默认 false）。
     *
     * 上游 `patches/okhttp/hooks/Subtitle.kt` 的 `import` 分支：宿主请求
     * `…?zh_converter=import&import_index=N` 时，把 `Subtitle.importedSubtitles[N]` 原样返回；
     * 注入侧在 `patches/okhttp/hooks/DmView.kt:137-200`：`dmView` 响应的 `subtitle.subtitlesList`
     * 非空且 `cid == req.oid` 时，逐条 `addSubtitles(SubtitleItem)`，其中
     * `subtitleUrl = "https://interface.bilibili.com/serverdate.js?zh_converter=import&import_index=$N"`。
     *
     * 7.4.0 差异（如实写明）：本模块不搬上游的「字幕面板里加两个按钮」（那是宿主 UI 注入），
     * 改为**目录式**：用户把 `.bcc`/`.json`/`.srt` 放进
     * `/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/subtitles/`，菜单里点「扫描字幕目录」导入；
     * `.ass` 不转换（上游有 `ass2Bcc`，本模块不搬）。
     */
    const val K_ROAM_SUBTITLE_IMPORT = "roam.subtitle.import"

    /** 保存当前字幕：把我们观察到的字幕体（bcc/JSON）写到上面那个目录，文件名 `<cid>-<lan>.bcc`。 */
    const val K_ROAM_SUBTITLE_EXPORT = "roam.subtitle.export"

    /**
     * 批次5 · 界面美化（哔哩漫游 D 区首批，2026-10-14）：
     * - K_ROAM_TEENAGERS_DIALOG：关闭青少年模式弹窗（TeenagersModeDialogActivity
     *   onCreate 后 finish，锚点 c2 const-class 实测）；
     * - K_ROAM_DIALOG_BLUR：全局 Dialog 背景模糊（Dialog.onStart，Android 12+）。
     *
     * ★ 2026-12-03：原生音乐通知（music_notification）、净化分享（purify_share）、
     *   去你大爷的小程序（mini_program）三项已按用户要求整项删除（键一并移除）。
     */
    const val K_ROAM_TEENAGERS_DIALOG = "roam.teenagers_dialog"
    const val K_ROAM_DIALOG_BLUR = "roam.dialog_blur"

    /**
     * 隐藏关注按钮（漫游X `misc/other/patch/HideFollowButtonPatch`，菜单项「隐藏关注按钮」）。
     *
     * 上游是**三处 protobuf getter 常量改写**：`ReplyControl.getShowFollowBtn()`、
     * `ModuleAuthor.getShowFollow()`、`ModuleAuthorForward.getShowFollow()`。
     * LSPosed 侧改不了 const-string，但可以后置覆盖这三个 getter 的返回值 ——
     * 挂点与效果等价，见 [com.bilipnp.app.feature.roam.ProtoGateFeature]。
     * 三个宿主类在本地 7.4.0 dex 中已核验在位（classes13 / classes11 / classes11）。
     */
    const val K_ROAM_HIDE_FOLLOW_BUTTON = "roam.hide_follow_button"

    /**
     * 文本折叠控制（2026-10-16，对齐 上游 `TextFoldPatch` + `TextFoldFragment`）。
     *
     * 上游三个 IntSetting 的默认值 = 宿主默认值（`Constants.DEF_COMMENT_MAX_LINES = 6` /
     * `DEF_DYN_MAX_LINES = 4` / `DEF_DYN_LINES_TO_ALL = 10`）；值等于默认即「不介入」，
     * 与原值透传。真实覆盖逻辑见 [com.bilipnp.app.feature.roam.TextFoldPolicy]。
     */
    const val K_ROAM_TEXT_FOLD_COMMENT_MAX_LINES = "roam.text_fold.comment_max_lines"
    const val K_ROAM_TEXT_FOLD_DYN_MAX_LINES = "roam.text_fold.dyn_max_lines"
    const val K_ROAM_TEXT_FOLD_DYN_LINES_TO_ALL = "roam.text_fold.dyn_lines_to_all"

    /**
     * 复制 UID 时去掉「UID:」前缀（漫游X `misc/other/patch/UidCopyNoPrefixPatch` +
     * `fingerprints/UidCopyFingerprint`，菜单项「复制UID时去掉"UID:"前缀」）。
     *
     * 上游是字节码级改写：指纹锚点 strings = `"UID:%s"` + `"main.space-total.uid.0.click"`，
     * 在含 `UID:%s` 的 const-string 之后插分支，开关开启时改用 `"%s"`。
     * LSPosed 侧改不了 const-string，改为在**剪贴板汇聚点**
     * `android.content.ClipboardManager#setPrimaryClip` 上做等价后置改写：
     * 文本精确匹配 `^UID[:：]\s*\d+$` 时改写成纯数字再落剪贴板。
     * 只在整条文本就是 UID 时动手，绝不误伤正文里的「UID:」字样。
     */
    const val K_ROAM_UID_COPY_NO_PREFIX = "roam.uid_copy_no_prefix"

    /**
     * 批次5 二轮（哔哩漫游 D 区，C0352q0 case0 语义移植）：
     * - K_ROAM_AUTO_LIKE：进入视频页自动点赞（ViewMoss.view after → ReqUser.like==0
     *   且每视频一次 → decorView 点赞容器 callOnClick；数据面为 7.4.0 实测替代通道，
     *   上游 viewunite arcRefresh 7.4.0 无此串）。
     */
    const val K_ROAM_AUTO_LIKE = "roam.auto_like"

    /**
     *   上游 `disable_story_full`（C0161h6 case8）把 provider 列表
     *   `playerFullStoryWidget` 里每条 `(类, 方法)` 的返回值替换成 false。
     *   7.4.0 实测该列表 = `PlayerFullStoryWidget.y(PlayerFullStoryWidget)Z`
     *   （锚点串 `player.player.story-button.0.player`，classes10）。
     */

    /**
     * - K_ROAM_AVATAR_TO_MINE：点击首页头像跳转「我的」页面（上游 `disable_main_page_story`）。
     *   上游 He.java L2551 钩 `MultipleTusConfig.getTopLeft()`，在返回的 `TopLeft` 上清 5 个
     *   角标/背景字段并把 `getUrl/getUrlV2` 置为 `bilibili://root?tab_name=我的`、
     *   `getGoto` 置 "1"、`getGotoV2` 置 1。7.4.0 该类与全部目标方法实测在位（classes11）。
     */
    const val K_ROAM_AVATAR_TO_MINE = "roam.avatar_to_mine"

    /**
     * - K_ROAM_DRAWER_STYLE：修改「我的」页面样式。上游 `drawer_style_switch`（总闸）+
     *   `drawer_style`（「开启改为列表，关闭改为按钮」）两键合一为三态：
     *   `off`=保持宿主原样 / `list`=列表样式（style=2）/ `button`=按钮样式（style=0）。
     *   实现点：fastjson 解析出 `AccountMine` 后改写 `sectionListV2` 每个 section
     *   （7.4.0 泛型实测 = `com.bilibili.lib.homepage.mine.MenuGroup`）的 `style` int
     *   （上游 C0012ab L223-224 `setIntField(next,"style", drawer_style ? 2 : 0)`）。
     */
    const val K_ROAM_DRAWER_STYLE = "roam.drawer.style"

    /**
     * - K_ROAM_MINE_HIDE：自定义「我的」页面 —— 按标题隐藏分区/项目/按钮/提示条。
     *   值 = 标题集（换行或逗号分隔，最多 32 条），对应上游 `hided_drawer_items` StringSet：
     *   上游 C0012ab L132-248 用同一集合匹配 ①分区 `title`（命中即整块移除）②项目 `itemList[].title`
     *   ③`button.text`（命中即 `button=null`）④`liveTip.id`（命中即 `liveTip=null`）。
     *   上游的图形化编辑器（`customize_drawer`）未移植，改走推送通道写值（同 `adblock.home.tabs`）。
     */
    const val K_ROAM_MINE_HIDE = "roam.mine.hide"

    /**
     * 批次7 · E 区复制治理（2026-10-15，2026-12-03 合并为单开关）。
     *
     * 上游原本是三个键：`comment_copy`（去除长按复制，静默吞掉）、
     * `comment_copy_enhance`（长按自由复制，吞掉后弹可选框）、`copy_comment`（复制后弹框）。
     * 用户定案合并为一个「长按自由复制」：长按文本复制时**吞掉原写入并弹「自由复制内容」框**。
     * 旧 `roam.comment_copy` / `roam.copy_comment` 已删除，只保留本键。
     *
     * 7.4.0 上上游三条锚点全部不可用（`CommentMoreMenuItemHolder`/`comment3` 全 dex 0 命中、
     * 槽位表类名不一致）→ 等价重建为**框架级剪贴板汇聚点 + 调用栈分类**，
     * 详见 feature\roam\CopyGuardPolicy.kt 与 CopyGuardFeature.kt。
     */
    const val K_ROAM_COMMENT_COPY_ENHANCE = "roam.comment_copy_enhance"

    /**
     * 「链接可直接点击」（2026-12-11 用户）。
     *
     * 宿主把视频简介 / 评论 / 动态 / 用户空间简介里的 URL 画成灰色纯文本（只能长按复制）；
     * 打开后由 `LinkClickableFeature` 补 `ClickableSpan`（View 面）与
     * `LinkAnnotation.Url`（Compose 面），点一下直接打开。
     *
     * 默认关：装上即无任何行为变化。
     */
    const val K_ROAM_LINK_CLICKABLE = "roam.link_clickable"

    /**
     * 「长按封面保存封面」（2026-12-11 用户）。
     *
     * 首页长按卡片 → 更多菜单里多一颗「保存封面」，把当前封面写进系统「下载」目录。
     * 默认关。
     */
    const val K_ROAM_SAVE_COVER = "roam.save_cover"

    /**
     * 批次7 · E 区「在外部浏览器打开链接」（2026-10-15）。上游键 `force_browser`：
     * `Ih.java` L41 钩 `Instrumentation#execStartActivity`，`Q0` case11 把
     * 「目标是 `*MWebActivity` 且 host 非 B 站域（`.*bilibili\.com|.*b23\.tv` 全匹配）」的
     * Intent 换成 `ACTION_VIEW` → 交给系统浏览器。
     * 7.4.0 锚点成立（`tv.danmaku.bili.ui.webview.MWebActivity` 在位，类名未被混淆）。
     * 本模块额外加一条前置**仅 http/https 外置**（深链保持内部，理由见 LinkOpenPolicy 文件头）。
     */
    const val K_ROAM_FORCE_BROWSER = "roam.force_browser"

    /**
     * 批次7 · 「开启自定义链接」（上游 `custom_link`，2026-10-15）。
     *
     * 语义：存一条 `bilibili://` 深链并**立刻** `ACTION_VIEW` 打开（上游 `F5` case2：
     * `putString("custom_link", …)` 紧接着 `startActivity(new Intent(ACTION_VIEW, uri))`）。
     * 它是设置页的**动作行**，不是装钩功能 —— 上游全仓 `"custom_link"` 只有 4 处引用
     * （`Mg` L851 取项 / `F5` L64-65 写入+打开 / `D5` L22 复位），**无任何运行期读取点**
     * （核对记录见 `CustomLinkPolicy` 文件头）。本键存的是**上次输入**，用于回填输入框与展示当前值。
     */
    const val K_ROAM_CUSTOM_LINK = "roam.custom_link"

    /**
     * 批次7 E 区「图片长按保存」（上游键 `save_comment_image`，清单行 247）。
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
     * 批次7 E 区「自定义同时缓存数」（上游键 `custom_download_thread`，清单行 251）。
     *
     * 上游语义（`biliroaming\C0161h6.java` case 7 + `C0162h7.java` case 0 +
     * `DialogInterfaceOnClickListenerC0140g7.java`）：钩住宿主下载设置行的 `onClick`，
     * 用一个 **NumberPicker（1..64，不循环）** 取代宿主的固定选项，点 OK 后把选中的数字
     * 写回宿主那个行的 `TextView#setTag`，再走原方法让宿主自己落盘。
     *
     * 7.4.0 实况（smali 级实测）：数字**不在 UI 行里**、而在
     * `com.bilibili.videodownloader.utils.n`（classes6.dex，jadx 单类反编译已核对）：
     * - `public static int b()` = 读：非大会员（或取不到 prefs）**直接 return 1**，否则读
     *   BLKV prefs `"video_download_<mid>"` 的 `"task_count"`（默认 1）；
     * - `public static void d(int)` = 写：写静态字段 + 同一个 prefs 键。
     * 宿主下载设置页 `tv.danmaku.bili.ui.offline.DownloadingActivity`（classes9.dex）也只有
     * 1..3 三档，且 ≥2 用 `BiliAccountInfo.isEffectiveVip()` + `J9(I)Z` 卡「大会员专享」。
     *
     * 本模块实现：①拦 `n.b()` 让非会员也读到本键的值（并发数真正生效的入口）；
     * ②拦 `DownloadingActivity.J9(I)Z` 去掉宿主 UI 层的会员门槛；③自己的动作行弹
     * NumberPicker（1..64）并调宿主 `n.d(int)` 落盘。默认关（BLOCKER-3）。
     */
    const val K_ROAM_CUSTOM_DOWNLOAD_THREAD = "roam.custom_download_thread"

    /**
     * 批次7 [K_ROAM_CUSTOM_DOWNLOAD_THREAD] 的数值（1..64）。
     *
     * 值与宿主共用一把尺子：本键只存「用户想用的档位」，真正落盘仍由宿主 `n.d(int)`
     * 写进它自己的 `video_download_<mid>` prefs（`task_count`），避免出现"本模块以为改了、
     * 宿主不认"的两份状态。默认 1（= 宿主未开会员时的原值，装上即无行为变化）。
     */
    const val K_ROAM_DOWNLOAD_THREAD_COUNT = "roam.download_thread_count"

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
     * - [K_ROAM_PLAYBACK_SPEED_DEFAULT]：默认倍速，**字符串**（值域只放行
     *   String/Set/Boolean/Int/Long，浮点必须走字符串，参照 [K_ROAM_COVER_RATIO]）；
     *   `"0"` = 不覆盖。
     */
    const val K_ROAM_PLAYBACK_SPEED_VALUE = "roam.playback_speed.value"
    const val K_ROAM_PLAYBACK_SPEED_DEFAULT = "roam.playback_speed_default"

    /**
     * 批次8 · C 区「UPOS / CDN」四项（2026-10-15 第八段）。
     *
     * 等价于上游 上游 的 `upos_host`（UPOS 服务器设置）与 `prefer_stable_cdn`（加速 CDN 设置），
     * 但**不做任何网络代理、不引入自建服务器**：改写全部发生在**本机**的 playurl 响应对象上。
     *
     * - [K_ROAM_UPOS_HOST]：UPOS 主机名（空 = 不替换）。只换 authority，路径与查询串保持原样；
     *   与上游 `UposReplacer.replaceUpos` 一致，会尊重 URL 自带的 `xy_usource` 参数，
     *   并把 `bw=` 改写为 1280000。
     * - [K_ROAM_UPOS_APPLY_ALL]：把替换同时应用到番剧/影视（PGC playView）与漫画（playViewComic）。
     * - [K_ROAM_UPOS_STABLE_CDN]：上游 `prefer_stable_cdn` —— 当前线路是 pcdn/bcache/oss 时，
     *   把备选里第一条「稳定线路」提为主线路（优先级 mirror > oss > bcache > pcdn），原主线路退到备选。
     *   上游这个设置还有另一半：`AbHook(Settings.PreferStableCdn, false, "ijkplayer.p2p_download")`
     *   ⇒ 本模块同样由本项驱动（见 `feature/adblock/AbConfigPolicy.KEY_P2P_DOWNLOAD`），
     *   线路层在 [com.bilipnp.app.feature.roam.UposFeature]，AB 层在 AbConfigFeature。
     * - [K_ROAM_UPOS_SPEED_RESULT]：测速结果缓存（`host=ms;host=ms`），只用于菜单摘要，**不做自动切换**。
     */
    const val K_ROAM_UPOS_HOST = "roam.upos_host"
    const val K_ROAM_UPOS_APPLY_ALL = "roam.upos_apply_all"
    const val K_ROAM_UPOS_STABLE_CDN = "roam.upos_stable_cdn"
    const val K_ROAM_UPOS_SPEED_RESULT = "roam.upos_speed_result"

    /**
     * MISSED 复验后补做的 7 项（2026-10-15 批次8 第八段）。
     *
     * - [K_ROAM_REVERT_LIVE_ROOM_FEED]：恢复旧版直播间样式（上游 `live_new_room_setting`）。
     *   7.4.0 对应 `Lcom/bilibili/bililive/tec/kvfactory/a;->y(String)String`（file 16，18 opcodes）
     *   的取值，改写成旧版取值。
     * - [K_ROAM_BLOCK_COLORFUL_DM]：过滤渐变色弹幕（上游 `block_colorful_dm`）。
     *   7.4.0 对应 `Lcom/bapis/bilibili/community/service/dm/v1/DanmuPlayerConfig;->getPlayerDanmakuBlockcolorful()Z`
     *   （file 12，2 opcodes，实现类 file 12；接口 file 9）。
     *   7.4.0 对应 `Lcom/bapis/bilibili/app/distribution/setting/play/PlayConfig;->getLandscapeAutoStory()Lcom/bapis/bilibili/app/distribution/BoolValue;`
     *   （接口 file 9，实现 file 10，5 opcodes）。
     * - [K_ROAM_SPLASH_LOGO_URL] / [K_ROAM_SPLASH_IMAGE_URL]：替换启动 Logo / 启动图（上游
     *   `splash_logo_url` / `splash_image_url`）。7.4.0 锚点 = `Ltv/danmaku/bili/ui/splash/brand/model/BrandSplash`
     *   的 `getLogoUrl()` / `getThumb()`（file 8，各 2 opcodes，public）。
     * - [K_ROAM_SPLASH_FORCE_FULL]：强制满屏启动图 —— 把 `BrandSplash#getMode()` 改成 `"full"`
     *   （`"full"` 是宿主真实取值，见 `BrandSplashHelper;->N` 与 `BaseBrandSplashFragment;->onViewCreated`）。
     * - [K_ROAM_SPLASH_DARK_BG]：启动屏背景适配深色 —— 钩 `BrandSplashHelper;->j(Context, BrandShowInfo)Bitmap`
     *   （file 6，26 opcodes，public），夜间模式下把启动图的透明区域填成深色（宿主把图与背景合成在同一个 Bitmap 里）。
     */
    const val K_ROAM_REVERT_LIVE_ROOM_FEED = "roam.revert_live_room_feed"
    const val K_ROAM_BLOCK_COLORFUL_DM = "roam.block_colorful_dm"
    const val K_ROAM_SPLASH_LOGO_URL = "roam.splash_logo_url"
    const val K_ROAM_SPLASH_IMAGE_URL = "roam.splash_image_url"
    /** 替换启动 Logo 的开关（2026-11-05：用户要求「加开关」，与 URL 二者同时满足才生效）。 */
    const val K_ROAM_SPLASH_LOGO_ON = "roam.splash_logo_on"

    /** 替换启动图的开关（同上）。 */
    const val K_ROAM_SPLASH_IMAGE_ON = "roam.splash_image_on"

    /**
     * 当前启动图是**动图（mp4）**（2026-12-06 用户：「动图应用启动图后，启动时显示的是静图」）。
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
    const val K_ROAM_SUBTITLE_SAVE = "roam.subtitle_save"
    const val K_ROAM_HOME_FILTER = "roam.home_filter"

    /**
     * 「修复分区页」（2026-10-20，用户要求）：
     * 把分区/频道页的接口地址改写到新版客户端那套。开关 + 两个可填地址（host / path），
     * 只对 URL 含 `/region/` 的请求生效，见 `RegionFixFeature`。
     */
    const val K_ROAM_FIX_REGION = "roam.fix_region"
    const val K_ROAM_FIX_REGION_HOST = "roam.fix_region_host"
    const val K_ROAM_FIX_REGION_ROUTE = "roam.fix_region_route"
    const val K_ROAM_LIVE_FLOAT = "roam.live_float"
    const val K_ROAM_LIVE_QOE = "roam.live_qoe"

    // ---- 直播间按钮移除（2026-12-02） ----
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
     * 直播间 JSON 净化三键（2026-10-16，对齐 上游 `json/JSONPatch.java`）。
     *
     * 上游实现在 `JSONPatch.java:147/:152`（同一个 `BiliLiveRoomInfo` 分发分支内），
     * 本模块复用现有 fastjson 钩面（见 `feature/adblock/JsonHookFeature.kt` 的 `LIVE_ROOM_INFO` 分支）。
     *
     * - [K_ROAM_REMOVE_LIVE_WATERMARK]：上游 `remove_live_watermark`，
     *   `roomInfo.newSwitchInfo["room-player-watermark"] = 0`。
     * - [K_ROAM_PURIFY_LIVE_POPUPS]：上游 `purify_live_popups`。
     *   ⚠️ 刻意偏离：上游是多选集合（follow / wish / banner / giftStar / plusOne / reserve / gift / task / shoppingCard），
     *   本模块暴露为**一个开关**，一次清空关注引导卡 / 心愿单卡 / 横幅 / 礼星挂件 / 连击信息
     *   （即上游那几个"整块置 null"的维度）；需要更细粒度时再拆。
     */
    const val K_ROAM_PURIFY_LIVE_POPUPS = "roam.purify_live_popups"

    /**
     * 「净化直播间浮窗」的**勾选集合**（2026-10-31 用户：「有子页选项不应有开关」）。
     *
     * 上游 `purify_live_popups` 本来就是多选集合；上一版被合成了一个 Bool
     * （[K_ROAM_PURIFY_LIVE_POPUPS]）。现在改回真正的多选，token 见
     * [com.bilipnp.app.feature.roam.LivePurifyPolicy]。
     *
     * ⚠ 旧 Bool 键**保留只读兼容**：它为 true 且新键为空时视为「全选」（老用户升级行为不变）。
     */
    const val K_ROAM_LIVE_PURIFY_TYPES = "roam.live_purify_types"
    const val K_ROAM_REMOVE_LIVE_WATERMARK = "roam.remove_live_watermark"

    /**
     * 批次8 · A 区（解锁/解析类）设置键（2026-10-15，用户指定「A 区都做了」）。
     *
     * 键名**逐字沿用上游**（依据：
     * `逆向\哔哩哔哩\jadx-biliroaming\resources\res\xml\_0_resource_name_obfuscated_res_0x23090001.xml`
     * 的 `android:key` 值 —— `main_func`(L6) / `custom_server`(L10) / `allow_download`(L15) /
     * `fix_download`(L20) / `allow_mini_play`(L25) / `search_area_bangumi`(L365) /
     * `search_area_movie`(L370) / `customize_accessKey`(L375) / `force_th_comment`(L380) /
     * `copy_access_key`(L497)；以及 `biliroaming\C0264m0.java:368` 运行期真正读的四个服务器键
     * `hk_server` / `th_server` / `tw_server` / `cn_server`），只统一加 `roam.` 命名空间。
     *
     * 默认值一律「关 / 空」：
     * - 服务器与访问密钥**必须用户自己填**，本模块**不内置任何第三方解析服务器**；
     * - 空服务器 ⇒ 解锁链路整体不激活（对齐上游 `C0264m0.java:368-370` 的
     *   「未启用番剧解锁功能，请检查解析服务器设置」判定）。
     *
     * 说明：这 16 个键**不进** [com.bilipnp.app.feature.roam.RoamSettings.REGISTRY]
     * —— 那个注册表是「漫游总开关下的子开关」白名单（键序与 summary 串都被单测锁死）；
     * A 区沿用上游的**独立键 + 设置页分组**形态。
     */
    const val K_ROAM_MAIN_FUNC = "roam.main_func"
    const val K_ROAM_HK_SERVER = "roam.hk_server"
    const val K_ROAM_TH_SERVER = "roam.th_server"
    const val K_ROAM_TW_SERVER = "roam.tw_server"
    const val K_ROAM_CN_SERVER = "roam.cn_server"
    const val K_ROAM_ACCESS_KEY = "roam.customize_accessKey"
    const val K_ROAM_ALLOW_DOWNLOAD = "roam.allow_download"
    const val K_ROAM_FIX_DOWNLOAD = "roam.fix_download"
    const val K_ROAM_ALLOW_MINI_PLAY = "roam.allow_mini_play"

    /**
     * 批次8 第八段 · A 区「解除播放限制」（site55）。
     *
     * 语义：把 playurl 响应里 `PlayAbilityConf` 的四项子能力（后台播放 / 投屏 / 小窗 / 锁屏听视频）
     * 的 `show_` 位置为 true —— 上游该项改的是同一个响应里的 rights 位，只是它那份响应来自自建
     * 解析服务器，本模块直接改宿主自己拿回来的那份响应，**不需要任何服务器**。
     */
    const val K_ROAM_UNLOCK_PLAY_LIMIT = "roam.unlock_play_limit"
    const val K_ROAM_ADD_BANGUMI = "roam.add_bangumi"
    const val K_ROAM_ADD_MOVIE = "roam.add_movie"
    const val K_ROAM_ADD_KOREA = "roam.add_korea"
    /** 漫游 `Settings.AddArticleTab`：投稿子标签里补一个「专栏」。走 `JsonHookFeature` 的 BiliSpace 面。 */
    const val K_ROAM_ADD_ARTICLE_TAB = "roam.add_article_tab"
    /** 漫游 `Settings.BlockTips`：`AccountMine.liveTip` / `gameTips` 置 null（我的页活动条）。 */
    const val K_ROAM_BLOCK_TIPS = "roam.block_tips"
    const val K_ROAM_FORCE_TH_COMMENT = "roam.force_th_comment"

    /** 「移除关注UP主按钮」（Boolean，默认 false）：隐藏全屏播放器左上角的关注按钮与头像。 */
    const val K_ROAM_HIDE_PLAYER_FOLLOW = "roam.hide_player_follow"

    /** 「移除播放器内视频推荐列表」（Boolean，默认 false）：隐藏全屏播放器右下角滑出的推荐列表。 */
    const val K_ROAM_HIDE_PLAYER_RECOMMEND = "roam.hide_player_recommend"

    /**
     * 批次36 · 「无限试用会员画质」（Boolean，默认 false）= 上游 `trial_vip_quality`。
     *
     * ★ 2026-10-30 用户：「虽然没有大会员，但是开了无限试用会员画质也应该生效啊」。
     *   上游语义（`TrialQualityPatch.makeVipFree`）：在 **playurl 响应**上把 `needVip` 的 DASH 流
     *   标成 `vipFree=true`、`needVip=false`，并 `clearAb()`。本模块按同一语义实现，见
     *   `TrialVipPolicy`（保留）/`TrialVipFeature`（已删除）。
     */
    const val K_ROAM_TRIAL_VIP_QUALITY = "roam.trial_vip_quality"

    /**
     * 「无限试用会员画质」当前记住的会员档（Int，0 = 没选）。
     *
     * ★ 2026-10-30：按 上游 的路线，解析器侧要读「用户当前选的会员档」。
     *   上游 用内存静态字段；本模块跨进程/跨播放器实例更稳的做法是落一份到 SP
     *   （写入口仍然只有 `QualityFeature` 的面板选档记忆，见 `remember`）。
     */
    const val K_ROAM_TRIAL_VIP_DESIRED = "roam.trial_vip_desired"

    /**
     * 「开启会员音频（杜比）」（Boolean，默认 false）—— 与「开启会员画质」同一套思路，作用在音频侧。
     *
     * ★ 2026-10-30 用户：「杜比音效启用不了？……能不能和会员画质一样加个选项开关实现会员音频」。
     *
     * 实现只放开 playurl 响应的**能力位**：
     * `PlayArcConf.dolbyConf`（`ArcConf.setIsSupport(true)` + `setDisabled(false)`）与
     * `PlayAbilityConf.dolbyConf`（`CloudConf.setShow(true)`）。
     *
     * ⚠ 边界（如实）：杜比的 `DashItem` 没有 needVip/vipFree 字段（dexsql 实证），
     * 所以**不能**像视频那样「标记免费」；而且本模块**不伪造 URL** ——
     * 服务端没下发杜比音轨，这一项就只是让 UI 显示可选但点了没声。
     * 设备不支持杜比解码（原生 `enableDolbyHDR`）时同样播不了。
     * 见 `MemberAudioPolicy`（已删除）。
     */
    const val K_ROAM_MEMBER_AUDIO = "roam.member_audio"

    /**
     * 推荐封面比例（上游键 `pegasus_cover_ratio`，D 区界面美化类）。
     *
     * 存字符串浮点，取值与上游 `arrays.xml:183-192` 完全一致：
     * `0` = 跟随云控（默认，宿主原样应用）、`1.777778` = 16:9、`1.333333` = 4:3；
     * 本模块额外提供 `1.6`（宿主在配置缺失时的兜底比例）。
     *
     * 上游落法：`Pd.java:275-281` 把该值写进宿主 `Config.smallCoverWhRatio` 字段；
     * 本模块改钩 7.4.0 的"应用处" `PegasusConfigHandleKt.d(float)`（classes4.dex），
     * 见 [com.bilipnp.app.feature.roam.CoverRatioPolicy]。
     */
    const val K_ROAM_COVER_RATIO = "roam.cover_ratio"

    /**
     * 批次8 · D 区「自定义底栏」（2026-10-15）：把首页底部导航里的项藏起来。
     *
     * 上游语义：键 `customize_bottom_bar`，值是 StringSet `hided_bottom_items`；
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
     * 底栏自定义顺序（2026-12-12 用户：「增加可以对底栏项目排序」）。
     *
     * 逗号分隔的 `tabId`；为空 = 保持宿主原顺序。未列出的项按原相对顺序排在后面。
     */
    const val K_ROAM_BOTTOM_ORDER = "roam.bottom.order"

    /** 底栏替换：`{tabId: {name, uri}}`（图标保留原槽位）。 */
    const val K_ROAM_BOTTOM_REPLACE = "roam.bottom.replace"

    /** 底栏追加：`[{tabId, name, uri, icon}]`。 */
    const val K_ROAM_BOTTOM_ADDED = "roam.bottom.added"

    /** 「我的页」条目采集目录：`[{title, uri, icon}]`。 */
    const val K_ROAM_BOTTOM_CATALOG = "roam.bottom.mine_catalog"

    /**
     * 「底栏恢复默认」一次性迁移标记（2026-12-12）。
     *
     * 用户曾把「我的」从底栏删掉，模块菜单入口（挂在「我的」页）随之进不去。
     * 首次运行新版本时把底栏配置整体清空一次，保证底栏回到宿主原样。
     */
    const val K_ROAM_BOTTOM_RESTORED = "roam.bottom.restored_v7"

    /**
     * 「底栏 → 净化红点」（2026-11-30 用户需求）：
     * 底栏不再显示数字角标，主要影响「关注」按钮。
     *
     * 与「我的页净化红点」[K_ADBLOCK_PURIFY_REDDOT] 分开：那个管我的页项目红点，
     * 本键只清底栏 tab 的 `MainResourceManager$Tab.redDot`（关注流未读数等）。
     */
    const val K_ROAM_BOTTOM_PURIFY_REDDOT = "roam.bottom.purify_reddot"

    /**
     * 「底栏 → 隐藏关注直播头像」（2026-11-30 用户需求）：
     * 关注按钮不再显示正在直播的 UP 头像。只剥 cover 显示，不影响角标和点击。
     */
    const val K_ROAM_BOTTOM_HIDE_LIVE_AVATAR = "roam.bottom.hide_live_avatar"
    const val K_ROAM_BOTTOM_LIQUID_DOCK = "roam.bottom.liquid_dock"

    /**
     * 「需要隐藏的顶部标签」（2026-10-17）：上游键 `customize_home_tab` / 属性 `HidedHomeTab`。
     *
     * 上游是**固定 7 项多选**（`biliroaming_home_tab_entries`：直播 / 推荐 / 热门 / 番剧 /
     * 影视 / 韩综 / 其它），值域 `live / promo / hottopic / bangumi / movie / korea /
     * other_tabs`；运行期在 `JSONPatch.customizeHomeTab`（`:466-484`）里按 `tab.uri`
     * 精确等值映射后从**顶部标签列表**里移除。
     *
     * 本模块落键 `roam.hide_top_tabs`（换行分隔的 value 串，见
     * [com.bilipnp.app.feature.roam.HomeTabPolicy]）；与之无关的旧键
     * [K_ADBLOCK_HOME_TABS] 仍按 `tabId` 处理**底栏**（漫游老版 purify_home 语义）。
     */
    const val K_ROAM_HIDE_TOP_TABS = "roam.hide_top_tabs"

    /**
     * 批次8 · D 区「移动我的页面到侧边栏」（2026-10-15）：上游键 `drawer`。
     *
     * 上游语义（`C0012ab.java:115-117` + `Y0.java:20-33` case 2）：开的不是开关式的「挪动」，
     * 而是把 `tabData.bottom` 里 `uri` 以 `bilibili://user_center/mine` 开头的项**移除**，
     * 「我的」改由左侧抽屉/头像入口进入。默认关（关掉底栏「我的」是明显的行为变化）。
     * 落法见 [com.bilipnp.app.feature.roam.BottomBarPolicy#isMineEntry]。
     */
    const val K_ROAM_DRAWER = "roam.drawer"

    /**
     * 批次8 · D 区「启用隐藏功能」（2026-10-15）：上游键 `hidden`。
     *
     * 上游语义是**总闸**而不是批量写配置：`Mg.java:775` 用它在设置页
     * `removePreference(findPreference("hidden_group"))`（分组不可见），
     * 运行期则把 `hidden && 该项开关` 当作一堆功能的生效条件
     * （`He.java:379-384`、`C0012ab.java:115/119/277/406/416`、`R0.java:461/2492/2706` 等）。
     * 本模块只对**已移植且上游确实门控**的项联动，见
     * [com.bilipnp.app.feature.roam.HiddenGatePolicy#GATED]。默认关。
     */
    const val K_ROAM_HIDDEN = "roam.hidden"

    /**
     * 批次8 · D 区「自定义主题色」（2026-10-15）：改写宿主主题取色器返回的颜色。
     *
     * 上游语义是**换「我的」页的挂件入口**（`C0012ab.java:254-270` 把
     * `AccountMine.garbEntrance.uri` 设成 `activity://navigation/theme/`），
     * 但上游自己对 `f1() < 7480200` 是**置 null** 的，而 7.4.0 = 7040300 正落在该分支；
     * 本模块改成改宿主主题色表（`tv.danmaku.bili.ui.theme.a` 的四个取色器），
     * 见 [com.bilipnp.app.feature.roam.ThemeColorPolicy] 的刻意偏离 1/2。
     *
     * - K_ROAM_CUSTOM_THEME_ENABLED：总开关（默认关）
     * - K_ROAM_CUSTOM_THEME：颜色串 `#RRGGBB` / `#AARRGGBB`（默认空 = 跟随宿主）
     */
    const val K_ROAM_CUSTOM_THEME_ENABLED = "roam.custom_theme_enabled"
    const val K_ROAM_CUSTOM_THEME = "roam.custom_theme"


    /** 启用自制主题（上游 `skin` 开关）。 */
    const val K_ROAM_SKIN = "roam.skin"

    /** 收藏集列表排序档位（[com.bilipnp.app.feature.roam.CatalogSort]）。 */
    const val K_DCARD_SORT = "roam.dcard_sort"

    /** 本地装扮库排序档位。 */
    const val K_SKINLIB_SORT = "roam.skinlib_sort"

    /** 导入自制主题配置：整份皮肤 JSON 原文（上游 `skin_json`）。解析见 `ThemeImportPolicy`。 */
    const val K_ROAM_THEME_JSON = "roam.theme_json"

    /** 禁用节日主题（2026-11-05）：把宿主的节日主题判定全部压成 false。 */
    const val K_ROAM_DISABLE_FESTIVAL_THEME = "roam.disable_festival_theme"

    /** 净化开屏页面（2026-11-05）：单独控制启动开屏推广的去除，不再从属于去广告总闸。 */
    const val K_ROAM_PURIFY_SPLASH = "roam.purify_splash"

    /**
     * 批次8 · C 区字幕两项（2026-10-15；第六段落码后由「替代实现」升级为**真移植**）。
     *
     * 三个开关的语义（`SubtitleConfigPolicy`（已删除）文件头原有逐条上游取证）：
     * - `K_ROAM_SUBTITLE_FORCE_HANS`：上游 `auto_generate_subtitle`。**两个半边**：
     *   ① site46 把宿主 `danmaku_subtitle_lan_main` 的读取值换成 `zh-CN`（选轨）；
     *   ② site49 在 `DMMoss.dmView` 回包上伪造一条 `lan="zh-CN"` 的轨道（生成），
     *      轨道 URL 取原繁中轨并追加 `zh_converter=t2cn` 由服务端出简中。
     * - `K_ROAM_SUBTITLE_FORCE_MULTI` / `K_ROAM_SUBTITLE_LOCK_POSITION`：纯配置级
     *   （强制双语、锁字幕位置），7.4.0 宿主键 `danmaku_subtitle_{multi,drag}`。
     * 全部默认关。
     */
    const val K_ROAM_SUBTITLE_FORCE_HANS = "roam.subtitle_force_hans"
    const val K_ROAM_SUBTITLE_FORCE_MULTI = "roam.subtitle_force_multi"
    const val K_ROAM_SUBTITLE_LOCK_POSITION = "roam.subtitle_lock_position"

    /**
     * 项A 附带开关：伪造轨道时是否追加 `zh_converter=t2cn`（默认**关**）。
     *
     * 上游 `SubtitleHook.kt:352-354` 就是给繁中轨道 URL 追加这个查询参数，由 B 站字幕
     * 服务端做繁→简转换后返回简体正文 —— 本模块**不下载、不内置、不代理**任何转换字典，
     * 转换发生在服务端，符合项目「不引入网络代理」红线。
     *
     * ★ 默认关（批次8 第六段对抗审查 F5 改）：这个参数是**未验证的服务端契约**
     * （18 dex 里 `zh_converter` 零命中，只能靠真机验证），而项目惯例是「联网类默认关」。
     * 关掉时伪造轨与繁中轨正文一致（只改语言标签），用户想要真转换再自己打开。
     */
    const val K_ROAM_SUBTITLE_INJECT_T2CN = "roam.subtitle_inject_t2cn"

    /**
     * 批次8 · C 区「自定义字幕样式」（2026-10-15，**真移植**，上游 `custom_subtitle`）。
     *
     * 上游 上游 `SubtitlePatch.kt:26-94` 直接改字幕画布
     * `com.bilibili.cron.Canvas`（7.4.0 在 classes.dex，32 方法，已 dexsql 实证）：
     * `measureTextImpl` 换字号/描边/粗体/字体、`drawPath` 头短路去背景、
     * `drawText` 改写填充色与描边色。样式**不能**落宿主 SP（`subtitle_stroke_color` 等
     * 15 个上游键在 7.4.0 全 18 dex 零命中），故全部存本模块自己的 SP，见
     * [com.bilipnp.app.feature.roam.SubtitleStylePolicy]。
     *
     * 全部默认关/零值；`0` 一律表示「不覆盖宿主原值」。
     */
    const val K_ROAM_SUBTITLE_STYLE_ENABLED = "roam.subtitle_style_enabled"
    const val K_ROAM_SUBTITLE_STYLE_FONT_SIZE = "roam.subtitle_style_font_size"                 // sp
    const val K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND = "roam.subtitle_style_font_size_land"       // sp（横屏）
    const val K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH = "roam.subtitle_style_stroke_width"           // 浮点字符串
    const val K_ROAM_SUBTITLE_STYLE_BOLD = "roam.subtitle_style_bold"
    const val K_ROAM_SUBTITLE_STYLE_FILL_COLOR = "roam.subtitle_style_fill_color"               // #AARRGGBB
    const val K_ROAM_SUBTITLE_STYLE_STROKE_COLOR = "roam.subtitle_style_stroke_color"           // #AARRGGBB
    const val K_ROAM_SUBTITLE_STYLE_REMOVE_BG = "roam.subtitle_style_remove_bg"
    const val K_ROAM_SUBTITLE_STYLE_OFFSET_DP = "roam.subtitle_style_offset_dp"                 // dp

    /**
     * 自定义字幕样式的字体文件。**键名刻意不含 `path`/`dir`**：`isAllowedKey` 有一条
     * 「拒绝路径型键名」的既有不变量（防止配置键被当成任意文件读写原语），
     * 而本项的**值**确实是文件路径 —— 所以风险改由值域侧收敛
     * （`SubtitleStylePolicy.FONT_ROOTS` / `FONT_EXTENSIONS`：只认用户空间下的字体文件），
     * 键名侧照旧守规矩。空串 = 不覆盖字体。
     */
    const val K_ROAM_SUBTITLE_STYLE_TYPEFACE = "roam.subtitle_style_typeface"

    /**
     * 字幕样式的**逐项开关**（2026-10-31 用户要求）。
     *
     * 用户原话：「字幕字号竖屏和横屏修改改成拖动条选择吧、然后里面加个开关不要那个不覆盖选项，
     * 描边宽度也是一样……字幕偏移也是拖动条」。
     *
     * ⇒ 字号 / 描边宽度 / 偏移 三项改成「开关 + 拖动条」：**开关决定要不要覆盖**，
     * 拖动条只负责取值（不再有「不覆盖」档）。两项分开存的理由：关掉开关时
     * 拖动条的位置不丢，再打开还是上次那个值。
     *
     * 颜色两项同理（开关决定要不要覆盖，调色板/色盘只管取值）。
     */
    const val K_ROAM_SUBTITLE_STYLE_FONT_ON = "roam.subtitle_style_font_on"
    const val K_ROAM_SUBTITLE_STYLE_FONT_LAND_ON = "roam.subtitle_style_font_land_on"
    const val K_ROAM_SUBTITLE_STYLE_STROKE_ON = "roam.subtitle_style_stroke_on"
    const val K_ROAM_SUBTITLE_STYLE_OFFSET_ON = "roam.subtitle_style_offset_on"
    const val K_ROAM_SUBTITLE_STYLE_FILL_ON = "roam.subtitle_style_fill_on"
    const val K_ROAM_SUBTITLE_STYLE_STROKE_COLOR_ON = "roam.subtitle_style_stroke_color_on"

    /**
     * 字幕阴影效果（2026-10-31 用户：「加一个阴影效果选项」）。
     *
     * 走画笔 `setShadowLayer(radius, dx, dy, color)`；颜色固定黑色半透明
     * （字幕下方一点投影，白字在浅色画面上才看得清），半径用户可调。
     */
    const val K_ROAM_SUBTITLE_STYLE_SHADOW = "roam.subtitle_style_shadow"
    const val K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS = "roam.subtitle_style_shadow_radius"   // 浮点字符串

    /**
     * 批次6 · E 区维护项（2026-10-14）：
     * - K_MAINT_TOAST_RUN_INFO：宿主启动后弹一条运行信息提示（上游 `toast_running_info`
     *   语义：告诉用户模块确实加载了、当前启用了哪些功能）。默认关 —— 装上即有弹窗
     *   违反 BLOCKER-3；用户主动打开后才提示。
     * - K_MAINT_FORCE_RESCAN：**一次性**标志。用户在菜单点「清除 hook 缓存」时置 true，
     *   下次宿主冷启动在装钩**之前**被消费（清 [com.bilipnp.app.core.framework.HookRegistry]
     *   登记表 + 复位为 false），保证「清缓存 → 重启 → 重新扫描锚点」这条语义闭环。
     *   持久化是必须的：站点解析是**每进程一次性**的，同进程内无法重扫。
     */
    const val K_MAINT_TOAST_RUN_INFO = "maint.toast_run_info"
    const val K_MAINT_FORCE_RESCAN = "maint.force_rescan"

    /**
     * 用户 m00068：宿主冷启动后自动拉起模块菜单（本模块独有，上游没有对应项）。
     *
     * 为什么要有它：模块菜单长在宿主设置页里，而
     * `com.bilibili.app.preferences.BiliPreferencesActivity` 不 exported，用户想进菜单得
     * 自己找入口。早期只有 `files/bilipnp/autoopen` 标志文件（真机自测用）。
     *
     * **本键是唯一触发源**（用户 m00320 报告「还是自动跳」后修正）：标志文件一旦 touch 过
     * 就一直躺在 external files 里，会盖过开关让「明明关着也每次弹」，故
     * `Module.onHostReady` 现在只在 [Prefs.bool] 为 true 时拉起，并顺手删除遗留标志文件。
     *
     * 默认关：装上即弹窗属于打扰（与 [K_MAINT_TOAST_RUN_INFO] 同一取舍）。
     */
    const val K_MAINT_AUTO_OPEN_MENU = "maint.auto_open_menu"

    val KEY_WHITELIST: Set<String> = setOf(
        K_MASTER, K_FEAT_ADBLOCK, K_FEAT_QUALITY, K_FEAT_SPONSOR, K_FEAT_COMPAT,
        K_FEAT_ROAM, K_SPONSOR_NET, K_SPONSOR_SUBMIT, K_DECODER_MODE,
        K_SPONSOR_MIN_SECONDS, K_SPONSOR_SKIP_ON_SEEK, K_SPONSOR_NOTIFY_SKIPPED, K_SPONSOR_NOTIFY_FOUND,
        K_SPONSOR_NOTIFY_ERROR, K_SPONSOR_SKIP_BTN_DURATION,
        K_SPONSOR_TITLE_LABEL, K_SPONSOR_PROGRESS_MARKERS,
        K_SPONSOR_PRIVATE_ID, K_SPONSOR_USERNAME,
        K_SPONSOR_STATS_COUNT, K_SPONSOR_STATS_SAVED_MS,
        K_SPONSOR_STATS_BY_CATEGORY, K_SPONSOR_CONTRIBUTION_CACHE,
        K_SPONSOR_TRACK_VIEW, K_SPONSOR_USER_INFO_CACHE, K_SPONSOR_MUTE,
        K_SPONSOR_DANMAKU_SKIP, K_SPONSOR_WHITELIST, K_SPONSOR_LOCK_CACHE,
        K_SPONSOR_THUMB_LABEL, K_SPONSOR_DEFAULT_CATEGORY,
        K_SPONSOR_SERVER_CUSTOM, K_SPONSOR_SERVER_OFF, K_SPONSOR_SERVER_ACTIVE,
        K_SPONSOR_SERVER_ON_CUSTOM,
        K_ADBLOCK_HONOR, K_ADBLOCK_LIVE_ORDER, K_ADBLOCK_RELATE_PROMO,
        K_ADBLOCK_VIDEO_RELATE_CLEAN, K_ADBLOCK_VIDEO_RESERVATION,
        K_ADBLOCK_COMMENT_KEYWORDS, K_ADBLOCK_COMMENT_REGEX,
        K_ADBLOCK_COMMENT_ONLYAT, K_ADBLOCK_COMMENT_LEVEL, K_ADBLOCK_COMMENT_GOODS,
        K_ADBLOCK_COMMENT_FEEDBACK,
        K_ADBLOCK_DM_FEEDBACK,
        K_ROAM_BLOCK_TOP_ACTIVITY,
        K_ADBLOCK_SEARCH_KEYWORDS, K_ADBLOCK_SEARCH_KEYWORDS_ON, K_ADBLOCK_SEARCH_REGEX,
        K_ADBLOCK_SEARCH_TYPES,
        K_ADBLOCK_SEARCH_HIDE_TRENDING, K_ADBLOCK_SEARCH_HIDE_DISCOVER,
        K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT, K_ADBLOCK_SEARCH_CLEAN,
        K_ADBLOCK_SEARCH_HIDE_FEEDBACK,
        K_ADBLOCK_BLOCK_BANGUMI_ADS,
        K_ADBLOCK_RM_VIP_TIP,
        K_HOME_RM_SEARCH_TEXT,
        K_ROAM_UNLOCK_GIF,
        K_ADBLOCK_DISABLE_AVIF,
        K_ROAM_FORCE_OLD_FAV,
        K_ROAM_DISABLE_P2P_UPLOAD,
                K_ADBLOCK_BLOCK_COMMENT, K_ADBLOCK_COMMENT_GUIDE, K_ADBLOCK_WORD_SEARCH,
        K_ADBLOCK_PURIFY_SPACE, K_ADBLOCK_PURIFY_GAME, K_ADBLOCK_PURIFY_REDDOT,
        K_ADBLOCK_RM_CMD_DMS, K_ADBLOCK_RM_UGC_SEASON,
    K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER, K_ADBLOCK_BLOCK_PAUSE_AD, K_ADBLOCK_BLOCK_VIDEO_MENTIONS,
        K_ADBLOCK_HOME_TABS,
        K_ADBLOCK_RM_UP_VIP_LABEL, K_ADBLOCK_RM_MY_VIP_BANNER, K_ADBLOCK_BLOCK_UPDATE,
        K_ADBLOCK_SPACE_KEYS,
        K_COMPAT_COMMENT_IMAGE, K_COMPAT_SMALL_STATION, K_COMPAT_UGC_SEASON_MULTIPART,
        K_COMPAT_WATCH_LATER, K_COMPAT_PLAYER_UNITE, K_COMPAT_CHARGE_ENTRY,
        K_ROAM_RELATE_MODE, K_ROAM_DYN_TYPES, K_ROAM_DYN_HIDE_UP_RECOMMEND, K_ROAM_DYN_KEYWORDS, K_ROAM_DYN_REGEX,
        K_ROAM_DYN_TYPES_ENABLED, K_ROAM_DYN_UP, K_ROAM_DYN_UID, K_ROAM_DYN_TOPIC,
        K_ROAM_DYN_KW_CONTENT_ENABLED, K_ROAM_DYN_KW_UP_ENABLED,
        K_ROAM_DYN_KW_UID_ENABLED, K_ROAM_DYN_KW_TOPIC_ENABLED,
        K_ROAM_DYN_DUR_FILTER, K_ROAM_DYN_DUR_RANGE,
        K_ROAM_DYN_PLAY_FILTER, K_ROAM_DYN_PLAY_RANGE,
        K_ROAM_DYN_COMMENT_FILTER, K_ROAM_DYN_COMMENT_RANGE,
        K_ROAM_DYN_LIKE_FILTER, K_ROAM_DYN_LIKE_RANGE,

        K_ROAM_HOME_BLOCK_POPULAR_TOP, K_ROAM_HOME_BLOCK_POPULAR_TOPIC,
        K_ROAM_HOME_BLOCK_POPULAR_UP, K_ROAM_HOME_BLOCK_POPULAR_LIVE,
        K_ROAM_HOME_NO_AUTO_REFRESH, K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE,
        K_ROAM_DM_TIME_AIRBORNE, K_ROAM_DM_OLD_PANEL, K_ROAM_DM_AI_SUBTITLE,
        K_ROAM_DM_REMEMBER_LOSSLESS, K_ROAM_DM_NO_AUTO_NEXT, K_ROAM_DM_NO_SEGMENTED,
        K_VIDEO_BLOCK_FAN_GUIDE, K_VIDEO_HIDE_ACTIVITY_TAB,
        K_VIDEO_RELATE_ONLY_AV, K_VIDEO_RELATE_NOTHING, K_VIDEO_STORY_TYPES,
        K_ROAM_SPACE_IGNORE_BLACKLIST,
        K_ROAM_SPACE_HIDE_SHOP_ENTRY, K_ROAM_SPACE_HIDE_SHOP_TAB,
        K_ROAM_SPACE_HIDE_CHARGE_QA, K_ROAM_SPACE_HIDE_GUARD, K_ROAM_SPACE_HIDE_CHARGE_BUTTON, K_ROAM_SPACE_HIDE_RESERVATION,
        K_ROAM_QN_HALF, K_ROAM_QN_FULL_WIFI,
        K_ROAM_QN_FULL_MOBILE, K_ROAM_QN_MINI, K_ROAM_NUMBER_EXACT,
        K_ROAM_NOLOCK_ORIENTATION,
        K_ROAM_COMMENT_CHECK, K_ROAM_LIVE_MAX_QN, K_ROAM_FIX_SPACE,
        K_ROAM_LONG_PRESS_SPEED,
        K_ROAM_DISPLAY_SCALE,
        K_ROAM_SUBTITLE_TRANSLATE,
        K_ROAM_SUBTITLE_GENERATE,
        K_ROAM_THAI_HISTORY,
        K_ROAM_NO_AUTO_SUBSCRIBE,
        K_ROAM_EXTERNAL_DOWNLOADER, K_ROAM_EXTERNAL_DOWNLOADER_PKG,
        K_ROAM_PINCH_RATIO,
        K_ROAM_SUBTITLE_IMPORT, K_ROAM_SUBTITLE_EXPORT,
        K_ROAM_HIDE_FOLLOW_BUTTON,
        K_ROAM_TEXT_FOLD_COMMENT_MAX_LINES, K_ROAM_TEXT_FOLD_DYN_MAX_LINES, K_ROAM_TEXT_FOLD_DYN_LINES_TO_ALL,
        K_ROAM_UID_COPY_NO_PREFIX,
        K_ROAM_AVATAR_TO_MINE, K_ROAM_DRAWER_STYLE, K_ROAM_MINE_HIDE,
        K_ROAM_COMMENT_COPY_ENHANCE,
        K_ROAM_LINK_CLICKABLE,
        K_ROAM_SAVE_COVER,
        K_ROAM_FORCE_BROWSER, K_ROAM_CUSTOM_LINK, K_ROAM_SAVE_IMAGE,
        K_ROAM_CUSTOM_DOWNLOAD_THREAD, K_ROAM_DOWNLOAD_THREAD_COUNT,
        K_ROAM_PLAYBACK_SPEED, K_ROAM_PLAYBACK_SPEED_VALUE, K_ROAM_PLAYBACK_SPEED_DEFAULT,
        K_ROAM_UPOS_HOST, K_ROAM_UPOS_APPLY_ALL, K_ROAM_UPOS_STABLE_CDN, K_ROAM_UPOS_SPEED_RESULT,
        K_ROAM_REVERT_LIVE_ROOM_FEED, K_ROAM_BLOCK_COLORFUL_DM,
        K_ROAM_SPLASH_LOGO_URL, K_ROAM_SPLASH_IMAGE_URL, K_ROAM_SPLASH_FORCE_FULL, K_ROAM_SPLASH_DARK_BG,
    K_ROAM_SPLASH_LOGO_ON, K_ROAM_SPLASH_IMAGE_ON, K_ROAM_SPLASH_MOTION,
        K_ROAM_SUBTITLE_SAVE, K_ROAM_HOME_FILTER,
        K_ROAM_FIX_REGION, K_ROAM_FIX_REGION_HOST, K_ROAM_FIX_REGION_ROUTE,
        K_ROAM_LIVE_FLOAT, K_ROAM_LIVE_QOE,
        K_ROAM_LIVE_HIDE_INTERACT, K_ROAM_LIVE_HIDE_POPULARITY,
        K_ROAM_LIVE_HIDE_GIFT, K_ROAM_LIVE_HIDE_FANS_CLUB,
        K_ROAM_LIVE_HIDE_SHOPPING, K_ROAM_LIVE_HIDE_MORE, K_ROAM_LIVE_HIDE_FLOWER, K_ROAM_LIVE_HIDE_HELP_PLAY, K_ROAM_LIVE_HIDE_LINK_MIC, K_ROAM_LIVE_HIDE_RANK,
        K_ROAM_PURIFY_LIVE_POPUPS, K_ROAM_LIVE_PURIFY_TYPES,
        K_ROAM_REMOVE_LIVE_WATERMARK,
        K_ROAM_MAIN_FUNC, K_ROAM_HK_SERVER, K_ROAM_TH_SERVER, K_ROAM_TW_SERVER, K_ROAM_CN_SERVER,
        K_ROAM_ACCESS_KEY, K_ROAM_ALLOW_DOWNLOAD, K_ROAM_FIX_DOWNLOAD, K_ROAM_ALLOW_MINI_PLAY,
        K_ROAM_UNLOCK_PLAY_LIMIT,
        K_ROAM_ADD_BANGUMI, K_ROAM_ADD_MOVIE, K_ROAM_ADD_KOREA,
        K_ROAM_ADD_ARTICLE_TAB, K_ROAM_BLOCK_TIPS,
        K_ROAM_FORCE_TH_COMMENT, K_ROAM_TRIAL_VIP_QUALITY, K_ROAM_TRIAL_VIP_DESIRED,
        K_ROAM_HIDE_PLAYER_FOLLOW, K_ROAM_HIDE_PLAYER_RECOMMEND,
        K_ROAM_MEMBER_AUDIO,
        K_ROAM_COVER_RATIO,
        K_ROAM_HIDE_BOTTOM_ENABLED,
        K_ROAM_HIDE_BOTTOM_ITEMS,
        K_ROAM_BOTTOM_ORDER,
        K_ROAM_BOTTOM_REPLACE,
        K_ROAM_BOTTOM_ADDED,
        K_ROAM_BOTTOM_CATALOG,
        K_ROAM_BOTTOM_RESTORED,
        K_ROAM_BOTTOM_PURIFY_REDDOT,
        K_ROAM_BOTTOM_HIDE_LIVE_AVATAR,
        K_ROAM_BOTTOM_LIQUID_DOCK,
        K_ROAM_HIDE_TOP_TABS,
        K_ROAM_DRAWER,
        K_ROAM_HIDDEN,
        K_ROAM_CUSTOM_THEME_ENABLED,
        K_ROAM_CUSTOM_THEME,
        K_ROAM_THEME_JSON,
        K_ROAM_SKIN,
        K_ROAM_DISABLE_FESTIVAL_THEME,
    K_ROAM_PURIFY_SPLASH,
        K_ROAM_SUBTITLE_FORCE_HANS,
        K_ROAM_SUBTITLE_FORCE_MULTI,
        K_ROAM_SUBTITLE_LOCK_POSITION,
        K_ROAM_SUBTITLE_INJECT_T2CN,
        K_ROAM_SUBTITLE_STYLE_ENABLED,
        K_ROAM_SUBTITLE_STYLE_FONT_SIZE,
        K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND,
        K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH,
        K_ROAM_SUBTITLE_STYLE_BOLD,
        K_ROAM_SUBTITLE_STYLE_FILL_COLOR,
        K_ROAM_SUBTITLE_STYLE_STROKE_COLOR,
        K_ROAM_SUBTITLE_STYLE_REMOVE_BG,
        K_ROAM_SUBTITLE_STYLE_OFFSET_DP,
        K_ROAM_SUBTITLE_STYLE_TYPEFACE,
        K_ROAM_SUBTITLE_STYLE_FONT_ON,
        K_ROAM_SUBTITLE_STYLE_FONT_LAND_ON,
        K_ROAM_SUBTITLE_STYLE_STROKE_ON,
        K_ROAM_SUBTITLE_STYLE_OFFSET_ON,
        K_ROAM_SUBTITLE_STYLE_FILL_ON,
        K_ROAM_SUBTITLE_STYLE_STROKE_COLOR_ON,
        K_ROAM_SUBTITLE_STYLE_SHADOW,
        K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS,
        K_MAINT_TOAST_RUN_INFO, K_MAINT_FORCE_RESCAN, K_MAINT_AUTO_OPEN_MENU,
    )

    /**
     * 值域上限。
     *
     * ★ 2026-11-08 真机事故：原来 1000 字符 —— 而「自制主题」的皮肤 JSON 一份 3~30KB，
     *   `putLocal` 直接判定超界丢弃 ⇒ **主题从来没被真正保存过**（表现：导入后没效果、
     *   主题库永远是空的、下载完就"不见了"）。这里放宽到 256KB，足够装几十份装扮。
     *   仍然保留上限：防止误写入超大 blob 撑爆 SharedPreferences。
     */
    private const val MAX_STRING_LEN = 256 * 1024
    private const val MAX_STRSET_ITEMS = 64
    private const val MAX_STRSET_ITEM_LEN = 200

    /** 写限流：30 次 / 5 秒（沿用参考实现）。 */
    private const val MAX_WRITES = 30
    private const val WRITE_WINDOW_MS = 5000L

    /**
     * 冷启动默认值表（BLOCKER-3）。
     *
     * 约定：**功能类默认关**（用户没开过就不该有行为变化），
     * **联网类默认关**（涉第三方数据出站，§5.2 S1）。
     */
    private val DEFAULTS: Map<String, Any> = mapOf(
        K_MASTER to true,
        K_FEAT_ADBLOCK to true,
        K_FEAT_QUALITY to true,
        K_FEAT_SPONSOR to true,
        K_FEAT_COMPAT to true,
        // 漫游总闸：用户 m01185 删掉「功能总闸」组后本键没有任何 UI 入口，
        // 故默认值由 false 改为 true —— 否则新装用户永远打不开漫游类功能（各 roam.* 子开关仍默认关）。
        K_FEAT_ROAM to true,
        K_SPONSOR_NET to false,
        K_SPONSOR_SUBMIT to false,
        // 空降批次3：通知/UI 默认跟上游（仅在 sponsor.net 开启后才可能有可见变化）；
        // 统计默认 0；私有 ID/用户名默认空 = 未生成/未设置
        K_SPONSOR_MIN_SECONDS to 1,
        K_SPONSOR_SKIP_ON_SEEK to true,
        K_SPONSOR_NOTIFY_SKIPPED to true,
        K_SPONSOR_NOTIFY_FOUND to true,
        K_SPONSOR_NOTIFY_ERROR to false,
        K_SPONSOR_SKIP_BTN_DURATION to "segment",
        K_SPONSOR_TITLE_LABEL to true,
        K_SPONSOR_PROGRESS_MARKERS to true,
        K_SPONSOR_PRIVATE_ID to "",
        K_SPONSOR_USERNAME to "",
        K_SPONSOR_STATS_COUNT to 0L,
        K_SPONSOR_STATS_SAVED_MS to 0L,
        K_SPONSOR_STATS_BY_CATEGORY to "",
        K_SPONSOR_CONTRIBUTION_CACHE to "",
        K_SPONSOR_TRACK_VIEW to true,
        K_SPONSOR_MUTE to true,
        K_SPONSOR_DANMAKU_SKIP to false,
        K_SPONSOR_WHITELIST to "",
        K_SPONSOR_LOCK_CACHE to "",
        K_SPONSOR_THUMB_LABEL to false,
        K_SPONSOR_SERVER_CUSTOM to "",
        K_SPONSOR_SERVER_OFF to "",
        K_SPONSOR_SERVER_ACTIVE to "",
        K_SPONSOR_SERVER_ON_CUSTOM to true,
        K_SPONSOR_DEFAULT_CATEGORY to "sponsor",
        K_SPONSOR_USER_INFO_CACHE to "",
        // 去广告子项：跟随 feat.adblock（默认 true），单独关闭是用户主动行为
        K_ADBLOCK_HONOR to true,
        K_ADBLOCK_LIVE_ORDER to true,
        K_ADBLOCK_RELATE_PROMO to true,
        K_ADBLOCK_VIDEO_RELATE_CLEAN to false,
        K_ADBLOCK_VIDEO_RESERVATION to false,
        // 评论过滤：默认全关（装上即无行为变化，BLOCKER-3）
        K_ADBLOCK_COMMENT_KEYWORDS to "",
        K_ADBLOCK_COMMENT_REGEX to false,
        K_ADBLOCK_COMMENT_ONLYAT to false,
        K_ADBLOCK_COMMENT_LEVEL to "0",
        K_ADBLOCK_COMMENT_GOODS to false,
        K_ADBLOCK_COMMENT_FEEDBACK to false,
        K_ADBLOCK_DM_FEEDBACK to false,
        K_ROAM_BLOCK_TOP_ACTIVITY to false,
        // 视频下方推荐联动：默认关（同上游 checkbox 语义）
        K_ROAM_ALSO_RELATE to false,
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
        K_ROAM_DYN_TYPES to "",
        K_ROAM_DYN_HIDE_UP_RECOMMEND to false,
        K_ROAM_DYN_TYPES_ENABLED to true,
        K_ROAM_DYN_UP to "", K_ROAM_DYN_UID to "", K_ROAM_DYN_TOPIC to "",
        K_ROAM_DYN_KW_CONTENT_ENABLED to true, K_ROAM_DYN_KW_UP_ENABLED to true,
        K_ROAM_DYN_KW_UID_ENABLED to true, K_ROAM_DYN_KW_TOPIC_ENABLED to true,
        K_ROAM_DYN_DUR_FILTER to false, K_ROAM_DYN_DUR_RANGE to "",
        K_ROAM_DYN_PLAY_FILTER to false, K_ROAM_DYN_PLAY_RANGE to "",
        K_ROAM_DYN_COMMENT_FILTER to false, K_ROAM_DYN_COMMENT_RANGE to "",
        K_ROAM_DYN_LIKE_FILTER to false, K_ROAM_DYN_LIKE_RANGE to "",
        // 热门净化三件套：默认空 = 关
        K_ROAM_HOT_ITEMS to "",
        // 搜索过滤：默认全关（装上即无行为变化，BLOCKER-3）
        K_ADBLOCK_SEARCH_KEYWORDS to "",
        K_ADBLOCK_SEARCH_KEYWORDS_ON to true,
        K_ADBLOCK_SEARCH_REGEX to false,
        K_ADBLOCK_SEARCH_TYPES to "",
        K_ADBLOCK_SEARCH_HIDE_TRENDING to false,
        K_ADBLOCK_SEARCH_HIDE_DISCOVER to false,
        K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT to false,
        K_ADBLOCK_SEARCH_CLEAN to false,
        K_ADBLOCK_SEARCH_HIDE_FEEDBACK to false,
        // 番剧页面广告 / 视频详情页大会员提示 / GIF 上传：默认关（装上即无行为变化，BLOCKER-3）
        K_ADBLOCK_BLOCK_BANGUMI_ADS to false,
        K_ADBLOCK_RM_VIP_TIP to false,
        K_HOME_RM_SEARCH_TEXT to false,
        K_ROAM_UNLOCK_GIF to false,
        K_ADBLOCK_DISABLE_AVIF to false,
        K_ROAM_FORCE_OLD_FAV to false,
        K_ROAM_DISABLE_P2P_UPLOAD to false,
        // 批1净化补全：默认全关（BLOCKER-3）
        K_ADBLOCK_BLOCK_COMMENT to false,
        K_ADBLOCK_COMMENT_GUIDE to false,
        K_ADBLOCK_WORD_SEARCH to false,
        K_ADBLOCK_PURIFY_SPACE to false,
        K_ADBLOCK_PURIFY_GAME to false,
        K_ADBLOCK_PURIFY_REDDOT to false,
        K_ADBLOCK_HOME_TABS to "",
        K_ADBLOCK_RM_CMD_DMS to false,
    K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER to false,
    K_ADBLOCK_BLOCK_PAUSE_AD to false,
    K_ADBLOCK_BLOCK_VIDEO_MENTIONS to false,
        K_ADBLOCK_RM_UGC_SEASON to false,
        K_ADBLOCK_RM_UP_VIP_LABEL to false,
        K_ADBLOCK_RM_MY_VIP_BANNER to false,
        K_ADBLOCK_BLOCK_UPDATE to false,
        K_ROAM_RELATE_MODE to "off",
        K_ROAM_DYN_KEYWORDS to "",
        K_ROAM_DYN_REGEX to false,





        // 动态标签栏八项：默认全关（装上即无行为变化，BLOCKER-3）








        K_ROAM_HOME_BLOCK_POPULAR_TOP to false,
        K_ROAM_HOME_BLOCK_POPULAR_TOPIC to false,
        K_ROAM_HOME_BLOCK_POPULAR_UP to false,
        K_ROAM_HOME_BLOCK_POPULAR_LIVE to false,
        K_ROAM_HOME_NO_AUTO_REFRESH to false,
        K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE to false,
        K_ROAM_DM_TIME_AIRBORNE to false,
        K_ROAM_DM_OLD_PANEL to false,
        K_ROAM_DM_AI_SUBTITLE to false,
        K_ROAM_DM_REMEMBER_LOSSLESS to false,
        K_ROAM_DM_NO_AUTO_NEXT to false,
        K_ROAM_DM_NO_SEGMENTED to false,
        K_VIDEO_BLOCK_FAN_GUIDE to false,
        K_VIDEO_HIDE_ACTIVITY_TAB to false,
        K_VIDEO_RELATE_ONLY_AV to false,
        K_VIDEO_RELATE_NOTHING to false,
        K_VIDEO_STORY_TYPES to "",
        K_ROAM_SPACE_IGNORE_BLACKLIST to false,
        K_ROAM_SPACE_HIDE_SHOP_ENTRY to false,
        K_ROAM_SPACE_HIDE_SHOP_TAB to false,
        K_ROAM_SPACE_HIDE_CHARGE_QA to false,
        K_ROAM_SPACE_HIDE_GUARD to false,
        K_ROAM_SPACE_HIDE_CHARGE_BUTTON to false,
        K_ROAM_SPACE_HIDE_RESERVATION to false,
        K_ROAM_QN_HALF to "0",
        K_ROAM_QN_FULL_WIFI to "0",
        K_ROAM_QN_FULL_MOBILE to "0",
        K_ROAM_QN_MINI to "0",
        K_ROAM_NUMBER_EXACT to false,
        K_ROAM_NOLOCK_ORIENTATION to false,
        K_ROAM_COMMENT_CHECK to false,
        K_ROAM_LIVE_MAX_QN to false,
        K_ROAM_FIX_SPACE to false,
        K_ROAM_LONG_PRESS_SPEED to "0",
        K_ROAM_DISPLAY_SCALE to "1.0",
        K_ROAM_SUBTITLE_TRANSLATE to "off",
        // 生成字幕：默认关（BLOCKER-3 —— 装上即无行为变化；原本这一行是灰字占位，没有键）
        K_ROAM_SUBTITLE_GENERATE to false,
        K_ROAM_THAI_HISTORY to false,
        K_ROAM_NO_AUTO_SUBSCRIBE to false,
        K_ROAM_EXTERNAL_DOWNLOADER to false,
        K_ROAM_EXTERNAL_DOWNLOADER_PKG to "",
        K_ROAM_PINCH_RATIO to false,
        K_ROAM_SUBTITLE_IMPORT to false,
        K_ROAM_SUBTITLE_EXPORT to false,
        K_ROAM_DANMAKU_WEIGHT to 0,
        K_ROAM_PLAYER_NO_LONGPRESS to false,
        K_ROAM_PLAYER_FAKE_MULTIWINDOW to false,
        K_ROAM_LIVE_DOUBLE_PAUSE to false,
        K_ROAM_LIVE_NO_SWITCH to false,
        K_ROAM_TEENAGERS_DIALOG to false,
        K_ROAM_DIALOG_BLUR to false,
        K_ROAM_AUTO_LIKE to false,

        K_ROAM_HIDE_FOLLOW_BUTTON to false,
        K_ROAM_TEXT_FOLD_COMMENT_MAX_LINES to 6,
        K_ROAM_TEXT_FOLD_DYN_MAX_LINES to 4,
        K_ROAM_TEXT_FOLD_DYN_LINES_TO_ALL to 10,
        K_ROAM_UID_COPY_NO_PREFIX to false,
        K_ROAM_AVATAR_TO_MINE to false,
        K_ROAM_DRAWER_STYLE to "off",
        K_ROAM_MINE_HIDE to "",
        // 批次7 复制治理：单开关「长按自由复制」，默认关（BLOCKER-3 —— 装上即无任何行为变化）
        K_ROAM_COMMENT_COPY_ENHANCE to false,
        // 链接可直接点击：默认关（装上即无任何行为变化）
        K_ROAM_LINK_CLICKABLE to false,
        // 长按封面保存封面：默认关
        K_ROAM_SAVE_COVER to false,
        K_ROAM_FORCE_BROWSER to false,
        // 批次7 · 自定义链接：动作行，存"上次输入的深链"，空 = 未设置
        K_ROAM_CUSTOM_LINK to "",
        // 批次7 E 区图片保存：开关，默认关（BLOCKER-3 —— 装上即无任何行为变化）
        K_ROAM_SAVE_IMAGE to false,
        // 批次7 E 区「自定义同时缓存数」：开关默认关（BLOCKER-3）；数值默认 1 = 宿主原值
        K_ROAM_CUSTOM_DOWNLOAD_THREAD to false,
        K_ROAM_DOWNLOAD_THREAD_COUNT to 1,
        // 批次7 · 漫游开关注册表补齐：全部默认关（BLOCKER-3）
        K_ROAM_PLAYBACK_SPEED to false,
        // 批次8 ⚠️10：记住的倍速（raw-bits Long，0 = 未记录）+ 默认倍速（字符串档位，"0" = 不覆盖）
        K_ROAM_PLAYBACK_SPEED_VALUE to 0L,
        K_ROAM_PLAYBACK_SPEED_DEFAULT to "0",
        K_ROAM_UPOS_HOST to "",
        K_ROAM_UPOS_APPLY_ALL to false,
        K_ROAM_UPOS_STABLE_CDN to false,
        K_ROAM_UPOS_SPEED_RESULT to "",
        // 批次8 第八段：MISSED 复验后补做的 7 项（全部默认关 / 空，联网类不新增）
        K_ROAM_REVERT_LIVE_ROOM_FEED to false,
        K_ROAM_BLOCK_COLORFUL_DM to false,

        K_ROAM_SPLASH_LOGO_URL to "",
        K_ROAM_SPLASH_IMAGE_URL to "",
        K_ROAM_SPLASH_LOGO_ON to false,
    K_ROAM_SPLASH_IMAGE_ON to false,
    K_ROAM_SPLASH_MOTION to false,
    K_ROAM_SPLASH_FORCE_FULL to false,
        K_ROAM_SPLASH_DARK_BG to false,
        K_ROAM_SUBTITLE_SAVE to false,
        K_ROAM_HOME_FILTER to false,
        K_ROAM_FIX_REGION to false,
        K_ROAM_FIX_REGION_HOST to "",
        K_ROAM_FIX_REGION_ROUTE to "",
        K_ROAM_LIVE_FLOAT to false,
        K_ROAM_LIVE_QOE to false,
        K_ROAM_LIVE_HIDE_INTERACT to false,
        K_ROAM_LIVE_HIDE_POPULARITY to false,
        K_ROAM_LIVE_HIDE_GIFT to false,
        K_ROAM_LIVE_HIDE_FANS_CLUB to false,
        K_ROAM_LIVE_HIDE_SHOPPING to false,
        K_ROAM_LIVE_HIDE_MORE to false,
        K_ROAM_LIVE_HIDE_FLOWER to false,
        K_ROAM_LIVE_HIDE_HELP_PLAY to false,
        K_ROAM_LIVE_HIDE_LINK_MIC to false,
        K_ROAM_LIVE_HIDE_RANK to false,
        // 直播间 JSON 净化三键（上游 JSONPatch：watermark / blockInfo / 卡片类浮窗），默认关
        K_ROAM_PURIFY_LIVE_POPUPS to false,
        K_ROAM_LIVE_PURIFY_TYPES to "",
        K_ROAM_REMOVE_LIVE_WATERMARK to false,
        // 批次8 · A 区（解锁/解析类）：开关一律默认关，服务器/密钥一律默认空（不内置任何第三方服务器）
        K_ROAM_MAIN_FUNC to false,
        K_ROAM_HK_SERVER to "",
        K_ROAM_TH_SERVER to "",
        K_ROAM_TW_SERVER to "",
        K_ROAM_CN_SERVER to "",
        K_ROAM_ACCESS_KEY to "",
        K_ROAM_ALLOW_DOWNLOAD to false,
        K_ROAM_FIX_DOWNLOAD to false,
        K_ROAM_ALLOW_MINI_PLAY to false,
        K_ROAM_UNLOCK_PLAY_LIMIT to false,
        K_ROAM_ADD_BANGUMI to false,
        K_ROAM_ADD_MOVIE to false,
        K_ROAM_ADD_KOREA to false,
        K_ROAM_ADD_ARTICLE_TAB to false,
        K_ROAM_BLOCK_TIPS to false,
        K_ROAM_FORCE_TH_COMMENT to false,
        K_ROAM_HIDE_PLAYER_FOLLOW to false,
        K_ROAM_HIDE_PLAYER_RECOMMEND to false,
        K_DECODER_MODE to "auto",
        // 视频补帧（2026-12-09）：默认关、强度 35%（30% 太弱看不见，50% 在快速横摇镜头
        // 会出现明显双重曝光，35% 是「能看出平滑、又不出鬼影」的折中）、源帧率下限 20。
        K_ROAM_MEMC_ON to false,
        K_ROAM_MEMC_ALPHA to "35",
        K_ROAM_MEMC_FPS to "20",
        // 插帧方式：默认光流（用户 2026-12-09 明确要升级到光流）
        K_ROAM_MEMC_MODE to "flow",
        // 视频超分：默认关、跟随屏幕分辨率
        K_ROAM_SR_ON to false,
        K_ROAM_SR_TARGET to "native",
        // 无限试用会员画质（上游 trial_vip_quality）：默认关（BLOCKER-3）
        K_ROAM_TRIAL_VIP_QUALITY to false,
        // 当前记住的会员档（0 = 没选；只在面板选档时写入，见 QualityFeature.remember）
        K_ROAM_TRIAL_VIP_DESIRED to 0,
        // 开启会员音频（杜比 / Hi-Res）：默认关（BLOCKER-3）
        K_ROAM_MEMBER_AUDIO to false,
        // 推荐封面比例：字符串浮点，"0" = 跟随云控（与上游 defaultValue="0" 一致）
        K_ROAM_COVER_RATIO to "0",
        K_ROAM_HIDE_BOTTOM_ENABLED to false,
        K_ROAM_HIDE_BOTTOM_ITEMS to "",
        K_ROAM_BOTTOM_ORDER to "",
        K_ROAM_BOTTOM_REPLACE to "",
        K_ROAM_BOTTOM_ADDED to "",
        K_ROAM_BOTTOM_CATALOG to "",
        K_ROAM_BOTTOM_RESTORED to false,
        K_ROAM_BOTTOM_PURIFY_REDDOT to false,
        K_ROAM_BOTTOM_HIDE_LIVE_AVATAR to false,
        K_ROAM_BOTTOM_LIQUID_DOCK to false,
        K_ROAM_HIDE_TOP_TABS to "",
        // 移动我的页面到侧边栏：默认关
        K_ROAM_DRAWER to false,
        K_ROAM_HIDDEN to false,
        K_ROAM_CUSTOM_THEME_ENABLED to false,
        K_ROAM_CUSTOM_THEME to "",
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
        K_ROAM_THEME_JSON to "",
        K_ROAM_SKIN to false,
        K_ROAM_DISABLE_FESTIVAL_THEME to false,
    K_ROAM_PURIFY_SPLASH to false,
        K_ROAM_SUBTITLE_FORCE_HANS to false,
        K_ROAM_SUBTITLE_FORCE_MULTI to false,
        K_ROAM_SUBTITLE_LOCK_POSITION to false,
        // 项A：默认**不**追加 zh_converter=t2cn —— 该参数是未验证的服务端契约（审查 F5），
        // 而项目惯例是「联网类默认关」；关掉时补的轨只是换语言标签，正文仍是繁体。
        K_ROAM_SUBTITLE_INJECT_T2CN to false,
        // 项B：字幕样式默认全关/零值（0 = 不覆盖宿主原值）
        K_ROAM_SUBTITLE_STYLE_ENABLED to false,
        K_ROAM_SUBTITLE_STYLE_FONT_SIZE to 0,
        K_ROAM_SUBTITLE_STYLE_FONT_SIZE_LAND to 0,
        K_ROAM_SUBTITLE_STYLE_STROKE_WIDTH to "0",
        K_ROAM_SUBTITLE_STYLE_BOLD to false,
        K_ROAM_SUBTITLE_STYLE_FILL_COLOR to "",
        K_ROAM_SUBTITLE_STYLE_STROKE_COLOR to "",
        K_ROAM_SUBTITLE_STYLE_REMOVE_BG to false,
        K_ROAM_SUBTITLE_STYLE_OFFSET_DP to 0,
        K_ROAM_SUBTITLE_STYLE_TYPEFACE to "",
        // 逐项开关（2026-10-31）：默认全关 = 不覆盖宿主原值
        K_ROAM_SUBTITLE_STYLE_FONT_ON to false,
        K_ROAM_SUBTITLE_STYLE_FONT_LAND_ON to false,
        K_ROAM_SUBTITLE_STYLE_STROKE_ON to false,
        K_ROAM_SUBTITLE_STYLE_OFFSET_ON to false,
        K_ROAM_SUBTITLE_STYLE_FILL_ON to false,
        K_ROAM_SUBTITLE_STYLE_STROKE_COLOR_ON to false,
        K_ROAM_SUBTITLE_STYLE_SHADOW to false,
        K_ROAM_SUBTITLE_STYLE_SHADOW_RADIUS to "2",
        // 用户空间自定义键集：默认空 = 仅移除 adV2 广告位
        K_ADBLOCK_SPACE_KEYS to "",
        // 图文评论修复：默认关（BLOCKER-3，出站 API 请求类功能）
        K_COMPAT_COMMENT_IMAGE to false,
        K_COMPAT_SMALL_STATION to false,
        K_COMPAT_UGC_SEASON_MULTIPART to false,
        K_COMPAT_WATCH_LATER to false,
        K_COMPAT_PLAYER_UNITE to false,
        K_COMPAT_CHARGE_ENTRY to false,
        // 批次6 维护项：提示默认关（装上即有弹窗违反 BLOCKER-3）；重扫标志默认 false
        K_MAINT_TOAST_RUN_INFO to false,
        K_MAINT_FORCE_RESCAN to false,
        K_MAINT_AUTO_OPEN_MENU to false,
    )

    @Volatile
    private var sp: SharedPreferences? = null

    /**
     * ~~libxposed 远端配置（模块 App 的 `bilipnp` SP）~~
     *
     * ★ 2026-12-12 审核 P2-1：`remote` 字段与 `attachRemote()` **已删除**。
     *
     * 历史：2026-12-12 曾判断「宿主菜单开关不生效」的总根因是宿主进程里
     * `createPackageContext(MODULE_PKG)` 失败（包可见性）⇒ 回落到宿主自己的
     * `bilipnp.xml`，于是想用 `IHookBridge#getRemotePreferences` 直连模块 SP。
     *
     * 但实测 remote 优先会把宿主原有配置（空间头图 / 挂件 / 底栏 …）全部读成空
     * ⇒ 现有功能失效，当天已回退成「模块 Context 优先、失败回落宿主」（见 [init]）。
     * 回退后 `attachRemote` 全仓零调用，`remote` 只写不读 —— 留着只会让下一个人
     * 照着注释把它接回 [init]，重演那次事故。**不要再接回来。**
     */

    /** Only the in-process module settings store. SAF portability additionally checks the declared key/type. */
    internal fun checkedBackupStore(): SharedPreferences = checkNotNull(sp) { "Module preferences not initialized" }
    internal fun declaredBackupSwitch(key: String) = DEFAULTS[key] is Boolean && isAllowedKey(key)

    private val writeCount = AtomicInteger(0)
    private var windowStart = 0L

    fun init(ctx: Context) {
        // ★ 2026-12-12 回退：remote 优先会导致宿主原有配置（空间头图/挂件/底栏等）
        //   全部读不到 ⇒ 现有功能失效。恢复"模块 Context 优先、失败回落宿主"的老逻辑。
        // ★★★ 2026-11-16 22:35 **十几个小时「改了没效果」的终极根因**：
        //   这里直接用传入的 ctx 取 SharedPreferences —— 而模块代码在两个进程里都会跑：
        //   · 注入宿主时 ctx = 宿主 → 配置写进**宿主**的 `shared_prefs/bilipnp.xml`
        //   · 模块菜单打开时 ctx = 模块 → 读的是**模块**的 `shared_prefs/bilipnp.xml`
        //   两份文件互不相干 ⇒ 应用写 A、菜单读 B，永远对不上。
        //   实测证据：模块的 bilipnp.xml 修改时间停在 2026-11-11 05:43，
        //   而最近所有写入（roam.list.comment_bg 等）全都没出现在里面。
        //   修法：统一用**模块自己的 Context**，两个进程读写同一份文件。
        // 2026-12-15 共存版修复：补丁/改名宿主进程里 createPackageContext(MODULE_PKG) 可能「成功」
        //   （如 tv.danmaku.bil2 实测成功，而 tv.danmaku.bili 失败）→ 会选到模块 App 的 SP：
        //   宿主 uid 写不了模块的数据目录，菜单读到的又是空模块 SP ⇒ 设置不生效、重启恢复原状。
        //   只要运行在注入宿主进程（RuntimeEnv.active：patch/zygisk），一律用宿主自己的 SP。
        val target = if (com.bilipnp.app.zygisk.RuntimeEnv.active) ctx else runCatching {
            ctx.createPackageContext(MODULE_PKG, 0)
        }.getOrNull() ?: ctx
        val opened = target.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        sp = opened
        appContext = target.applicationContext ?: target
        // ★ 2026-12-14 真机取证：打印「到底读到哪个 SP、有多少键」。
        //   之前所有「配置不生效」的判断都缺这一条，只能靠猜。
        runCatching {
            val keys = opened.all.size
            val from = if (target === ctx) "host" else "module"
            com.bilipnp.app.core.util.Logger.i(
                "config", "prefs init from=$from pkg=${target.packageName} keys=$keys " +
                    "zygisk=${com.bilipnp.app.zygisk.RuntimeEnv.active}",
            )
            if (com.bilipnp.app.BuildConfig.DEBUG) {
                com.bilipnp.app.core.util.Logger.i(
                    "config", "prefs keys=" + opened.all.keys.sorted().joinToString(","),
                )
            }
        }
        // ★ 2026-12-14 事故恢复：Zygisk 模式的早期版本用 `editor.clear()` 导入配置，
        //   把宿主 SP 里用户已有的开关清掉了（真机实测从 50+ 键掉到 10 键）。
        //   这里做一次性自愈：键数过少且存在配置备份 JSON 时，从备份恢复。
        if (com.bilipnp.app.zygisk.RuntimeEnv.active) {
            restoreFromBackupIfSparse(target, opened)
        }
        // ★ 2026-12-14 Zygisk 模式：宿主进程拿不到模块 Context（包可见性），
        //   上面的 createPackageContext 会失败并回落到宿主自己的 SP ⇒ 读到的全是默认值，
        //   表现为「配置没生效」。native 在 pre 阶段（root）已经把模块的 prefs XML
        //   读进内存，这里把它灌进宿主 SP，行为与 LSPosed 模式一致。
        // ★ 2026-12-14 真机定案：**不要**从模块 SP 导入功能开关。
        //   功能开关的权威存储一直是宿主进程自己的 SharedPreferences（putLocal 的注释：
        //   「宿主进程内的 SP 就是冷启动权威源」），LSPosed 模式也写这里。
        //   模块 App 的 bilipnp.xml 实测只有 5 个键（repo 名/私钥/card 开关），
        //   从这里导入既没用，早期版本的 clear() 还会把宿主的 50+ 个键清掉。
        // 23:00 诊断：确认到底用哪个 Context 取 SP（写文件，绕开日志脱敏）
        // 2026-12-12 审核 P1-1：仅在 debug 包落盘，发布包不写 /sdcard。
        if (com.bilipnp.app.BuildConfig.DEBUG) runCatching {
            val pd = target.getExternalFilesDir("probe")
            if (pd != null) {
                java.io.File(pd, "prefs.txt").appendText(
                    "init in=" + ctx.packageName + " -> sp in=" + target.packageName +
                        " file=" + target.filesDir?.absolutePath + "\n",
                )
            }
        }
    }

    /**
     * Zygisk 模式的自愈：宿主 SP 被清空过（键数 < [SPARSE_THRESHOLD]）时，
     * 从外部私有目录里的 `bilipnp-config.json` 恢复一次。
     *
     * 只在 Zygisk 模式跑（LSPosed 模式读的是模块 SP，不存在这个问题），
     * 且恢复后写一个标记键，避免把用户后来主动删掉的配置又灌回来。
     */
    private fun restoreFromBackupIfSparse(ctx: Context, target: SharedPreferences) {
        if (target.all.size >= SPARSE_THRESHOLD) return
        if (target.getBoolean(K_RESTORED_MARK, false)) return
        val file = runCatching {
            java.io.File(ctx.getExternalFilesDir(null), "bilipnp/bilipnp-config.json")
        }.getOrNull()
        if (file == null || !file.isFile) return
        val parsed = runCatching {
            com.bilipnp.app.core.config.ConfigBackup.parse(file.readText())
        }.getOrNull() ?: return
        if (!parsed.ok || parsed.values.isEmpty()) return
        val editor = target.edit()
        var written = 0
        for ((key, value) in parsed.values) {
            if (!isAllowedKey(key) && key !in DEFAULTS) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> continue
            }
            written++
        }
        editor.putBoolean(K_RESTORED_MARK, true)
        editor.commit()
        com.bilipnp.app.core.util.Logger.i(
            "config", "zygisk: restored $written prefs from backup (host sp was sparse)",
        )
    }

    private const val SPARSE_THRESHOLD = 20
    private const val K_RESTORED_MARK = "maint.zygisk_restored"

    /**
     * Zygisk 模式专用：把模块 App 的 prefs 灌进宿主 SP。
     *
     * 背景（2026-12-14 真机）：Zygisk 注入时模块代码跑在宿主进程里，`createPackageContext`
     * 因包可见性失败 ⇒ [init] 回落到宿主自己的 SP ⇒ 用户设置全部读不到，功能「没生效」。
     * native 侧在 pre 阶段（zygote/root）经 root companion 读走模块的
     * `shared_prefs/bilipnp.xml` 字节，这里解析后写入宿主 SP。
     * LSPosed 模式下 [com.bilipnp.app.zygisk.RuntimeEnv.active] 为 false，这段完全不执行。
     */
    private fun importZygiskPrefs(target: SharedPreferences) {
        if (!com.bilipnp.app.zygisk.RuntimeEnv.active) return
        val xml = com.bilipnp.app.zygisk.ZygiskEntry.modulePrefsXml() ?: return
        if (xml.isEmpty()) return
        val parsed = runCatching { parsePrefsXml(xml) }.getOrElse {
            com.bilipnp.app.core.util.Logger.w("config", "zygisk prefs parse failed: ${it.javaClass.simpleName}: ${it.message}")
            return
        }
        if (parsed.isEmpty()) {
            com.bilipnp.app.core.util.Logger.w("config", "zygisk: parsed 0 prefs, keep host sp as-is")
            return
        }
        applyImportedPrefs(target, parsed)
        com.bilipnp.app.core.util.Logger.i("config", "zygisk: imported ${parsed.size} prefs into host sp")
    }

    /** 写入导入结果。**不清空**：宿主自己与 ConfigReceiver 写入的值要保留。 */
    private fun applyImportedPrefs(target: SharedPreferences, parsed: Map<String, Any>) {
        val editor = target.edit()
        var written = 0
        for ((key, value) in parsed) {
            // 只写本模块声明过的键，防止把宿主的同名键（若有）覆盖掉。
            if (!isAllowedKey(key) && key !in DEFAULTS) continue
            when (value) {
                is String -> editor.putString(key, value)
                is Int -> editor.putInt(key, value)
                is Long -> editor.putLong(key, value)
                is Float -> editor.putFloat(key, value)
                is Boolean -> editor.putBoolean(key, value)
                else -> continue
            }
            written++
        }
        editor.commit()
        // ★ 2026-12-14：导入同样算一次配置变更 —— 让按 generation 缓存的读方失效，
        //   否则「Zygisk 模式下导入的开关」对已经算过一遍的功能不可见。
        if (written > 0) bumpGeneration()
        if (written == 0) {
            com.bilipnp.app.core.util.Logger.w("config", "zygisk: no key passed the whitelist")
        }
    }

    /**
     * 解析 Android SharedPreferences XML。
     *
     * ★ 2026-12-14 真机事故（65 个开关只进来 5 个）：只遍历一层 `START_TAG` 用
     * `parser.nextText()` 会把 `<set>` 与嵌套结构读丢，而且布尔键在读文本后指针
     * 已经跳到下一个标签。改成**按标签名分派 + 只对 string 读文本**。
     */
    private fun parsePrefsXml(xml: ByteArray): Map<String, Any> {
        val out = LinkedHashMap<String, Any>()
        val parser = android.util.Xml.newPullParser()
        parser.setInput(java.io.ByteArrayInputStream(xml), "utf-8")
        var event = parser.eventType
        while (event != org.xmlpull.v1.XmlPullParser.END_DOCUMENT) {
            if (event == org.xmlpull.v1.XmlPullParser.START_TAG) {
                val name = parser.getAttributeValue(null, "name")
                val raw = parser.getAttributeValue(null, "value")
                when (parser.name) {
                    "string" -> if (name != null) out[name] = parser.nextText()
                    "int" -> if (name != null) raw?.toIntOrNull()?.let { out[name] = it }
                    "long" -> if (name != null) raw?.toLongOrNull()?.let { out[name] = it }
                    "float" -> if (name != null) raw?.toFloatOrNull()?.let { out[name] = it }
                    "boolean" -> if (name != null) out[name] = raw == "true"
                    // 本模块约定集合类键存 String（见 tokenSet 注释）；set 忽略即可。
                    else -> Unit
                }
            }
            event = parser.next()
        }
        return out
    }

    /**
     * 宿主 Application Context（`init` 时留存）。
     *
     * 用途：解锁番剧的 TS 拼流缓存目录（`cacheDir/unlock-ts`）需要 Context；
     * 之前只在需要处通过 `ActivityThread` 反推，容易拿到 null。
     */
    @Volatile
    var appContext: Context? = null
        private set

    fun bool(key: String, default: Boolean = (DEFAULTS[key] as? Boolean ?: false)): Boolean =
        runCatching { sp?.getBoolean(key, default) ?: default }.getOrDefault(default)

    /**
     * 键是否**显式存在**（包括显式写成 false）。
     *
     * ★ 2026-11-23：`isOn()` 需要这个 —— 用户把「评论背景」开关关掉时，
     *   本地键 `roam.local.comment_bg.on=false` 存在，但历史键 `roam.on.comment_bg` 仍是 true。
     *   如果只按 OR 判断，就永远恢复不了原背景。
     */
    fun contains(key: String): Boolean =
        runCatching { sp?.contains(key) == true }.getOrDefault(false)

    fun string(key: String, default: String = ""): String =
        runCatching { sp?.getString(key, default) ?: default }.getOrDefault(default)

    fun int(key: String, default: Int = Int.MIN_VALUE): Int {
        val fallback = DEFAULTS[key] as? Int ?: default
        return runCatching { sp?.getInt(key, fallback) ?: fallback }.getOrDefault(fallback)
    }

    fun long(key: String, default: Long = Long.MIN_VALUE): Long {
        val fallback = DEFAULTS[key] as? Long ?: default
        return runCatching { sp?.getLong(key, fallback) ?: fallback }.getOrDefault(fallback)
    }

    /**
     * 「多选集合」键读取 —— 如 [K_ADBLOCK_SEARCH_TYPES]。
     *
     * ★ 为什么不是 `SharedPreferences.getStringSet`：本模块的**存储约定**是
     * 「上游 StringSet 键一律存成换行/逗号分隔的 String」（见 [K_ROAM_HIDE_BOTTOM_ITEMS]、
     * [K_ROAM_MINE_HIDE]、`TextListAction`、`BottomBarPolicy` 的 KDoc）。
     * 2026-10-16 审查发现：`Set<String>` 值能过 [withinDomain]，却被 [write] 的
     * `when (value)` 落进 `else -> return false` —— 即 `putLocal(key, setOf(...))`
     * **静默失败**，用户勾选的类型永远存不进去、功能永远开不起来。
     * 结论：集合类键**必须**走 String 存储，不要引入新的存储类型。
     *
     * 分隔符与 [K_ROAM_MINE_HIDE] 的既有解析口径一致：换行或逗号。
     */
    fun tokenSet(key: String): Set<String> = parseTokens(string(key))

    /**
     * 「多选集合」键写入 —— 与 [tokenSet] 配对，落 String。
     *
     * 只收 token（trim 后非空、长度 ≤ [MAX_STRSET_ITEM_LEN]），条数上限 [MAX_STRSET_ITEMS]。
     * 回退到 [putLocal]（宿主菜单内点击，不限流），因此返回值直接反映写入是否成功。
     */
    fun putTokenSet(key: String, tokens: Set<String>): Boolean {
        val clean = tokens.asSequence()
            .map { it.trim() }
            .filter { it.isNotEmpty() && it.length <= MAX_STRSET_ITEM_LEN }
            .distinct()
            .take(MAX_STRSET_ITEMS)
            .toList()
        return putLocal(key, clean.joinToString("\n"))
    }

    /** 换行/逗号分隔 → token 集合（缺省、空串、全分隔符都得到空集）。 */
    internal fun parseTokens(raw: String?): Set<String> {
        if (raw.isNullOrEmpty()) return emptySet()
        val out = LinkedHashSet<String>()
        for (part in raw.split('\n', ',')) {
            val t = part.trim()
            if (t.isNotEmpty()) out += t
        }
        return out
    }

    /**
     * 分类四态读取（验收 BLOCKER-6）。
     * 键 = `sponsor.mode.<分类key>`；未配置时回落到该分类的**上游默认值**
     * （只有 sponsor 默认 AUTO_SKIP，其余 DISABLED —— 避免"装了就被乱跳"）。
     */
    fun sponsorMode(catKey: String, defaultModeName: String): String =
        string(K_SPONSOR_MODE_PREFIX + catKey, defaultModeName)

    /**
     * 应用一条来自模块 App 的推送。
     *
     * 三道闸：key 白名单 → 值域上限 → 写限流。任一不过则**拒绝并留证**。
     */
    fun applyRemote(key: String, value: Any?): Boolean {
        if (!isAllowedKey(key)) {
            Logger.w("config", "drop unknown key")
            return false
        }
        if (!checkRate()) {
            Logger.w("config", "drop rate-limited")
            return false
        }
        return write(key, value)
    }

    /**
     * 本地写入 —— 宿主内「哔哩NP」模块菜单专用（用户定案：修改项只在本菜单）。
     *
     * 与 [applyRemote] 的唯一区别是**不做写限流**：限流是为了挡第三方伪造广播，
     * 而这里的调用方是宿主进程里用户自己的点击。key 白名单与值域检查照旧。
     *
     * 注意方向：本方法写的是**宿主进程内的** SharedPreferences，而它就是
     * 冷启动权威源（§4.1.3），因此菜单改完即生效，不需要任何回推通道。
     */
    fun putLocal(key: String, value: Any?): Boolean {
        if (!isAllowedKey(key)) {
            Logger.w("config", "local drop unknown key")
            return false
        }
        return write(key, value)
    }

    // ---- 批次6 · 配置备份/还原（导出 / 导入 / 恢复默认）------------------------

    /** 批量导入结果：成功条数 + 被拒 key（拒绝原因见日志）。 */
    data class BatchResult(val applied: Int, val rejected: List<String>)

    /**
     * 当前**已修改**的配置快照（只含显式写过的键，不含默认值）。
     *
     * 为什么导出"已修改项"而不是"全表"：
     * 1. 默认值表是**代码里的常量**，随版本变化；导出全表会把旧版本默认值固化进备份，
     *    升级后导入等于把新默认值回退成旧默认值 —— 这是隐蔽的行为回退。
     * 2. 只导出用户真正改过的项，导入就是"恢复用户意图"，语义最干净。
     *
     * 返回值的**类型是真实存储类型**（`sp.all` 原样），所以 Long 键导出的就是 Long。
     */
    fun snapshot(): Map<String, Any?> {
        val all = runCatching { sp?.all }.getOrNull().orEmpty()
        val out = LinkedHashMap<String, Any?>()
        for (k in all.keys.sorted()) {
            if (!isAllowedKey(k)) continue
            val v = all[k] ?: continue
            if (!withinDomain(v)) continue
            out[k] = v
        }
        return out
    }

    /**
     * 批量写入（导入配置用）。一次 edit/apply，不逐键提交。
     *
     * 与 [putLocal] 的差别：这里每键仍过「白名单 → 类型归一 → 值域」三闸，
     * 但**失败不中断** —— 备份文件可能来自旧版本，含本版本已删除的键；
     * 一条不合法不该让整次还原失败。被拒的键全部回报给调用方。
     */
    fun applyBatch(values: Map<String, Any?>): BatchResult {
        val e = runCatching { sp?.edit() }.getOrNull()
            ?: return BatchResult(0, values.keys.toList())
        var applied = 0
        val rejected = ArrayList<String>()
        for ((k, raw) in values) {
            if (!isAllowedKey(k)) {
                rejected += k
                continue
            }
            val v = coerce(k, raw)
            if (v == null || !withinDomain(v)) {
                rejected += k
                continue
            }
            if (v is Boolean) e.putBoolean(k, v)
            else if (v is String) e.putString(k, v)
            else if (v is Int) e.putInt(k, v)
            else if (v is Long) e.putLong(k, v)
            else {
                rejected += k
                continue
            }
            applied++
        }
        if (applied > 0) {
            runCatching { e.apply() }
            // ★ 2026-12-14：批量写入同样要让 generation 失效 —— 否则 GarbHookFeature
            //   / HomeFilterConfig 这类「按 generation 做零分配快路径」的缓存会读到旧值。
            bumpGeneration()
        }
        Logger.i("config", "batch applied=$applied rejected=${rejected.size}")
        return BatchResult(applied, rejected)
    }

    /**
     * 从**文本**写入一个键：按 [DEFAULTS] 的类型解析（Boolean/Int/Long/String），再走 [putLocal]。
     *
     * 用于无 UI 的命令文件通道（[ConfigCommandFile]）：`roam.home_filter=true` 这种一行式写法。
     * 不在默认值表里的键按字符串处理（与 [coerce] 的前缀键口径一致）。
     *
     * @return false = 键不在白名单、或文本与该键默认类型不符（例如给 Boolean 键写 `yes?`）
     */
    fun putLocalFromText(key: String, text: String): Boolean {
        val raw: Any? = when (DEFAULTS[key]) {
            is Boolean -> when (text.trim().lowercase()) {
                "true", "1", "on", "yes" -> true
                "false", "0", "off", "no" -> false
                else -> null
            }
            is Int -> text.trim().toIntOrNull()
            is Long -> text.trim().toLongOrNull()
            else -> text
        }
        if (raw == null) return false
        return putLocal(key, raw)
    }

    /**
     * 删除**单个**键（= 该键回落代码默认值）。只接受白名单里的键。
     *
     * 与 [resetAll] 的区别：resetAll 是「恢复默认配置」整份抹掉，本方法是**定点**回落 ——
     * 用于「用户只想清掉某一项」的场景（例如底栏隐藏列表），不牵连其它已配置项。
     */
    fun remove(key: String): Boolean {
        if (!isAllowedKey(key)) {
            Logger.w("config", "remove rejected (not whitelisted)")
            return false
        }
        return runCatching {
            val e = sp?.edit() ?: return false
            e.remove(key)
            e.apply()
            Logger.i("config", "removed key=${key}")
            true
        }.getOrDefault(false)
    }

    /**
     * 恢复默认 = 删除全部**已修改**的键（默认值表在代码里，删掉即回落）。
     *
     * @return 实际删除的键数
     */
    fun resetAll(): Int {
        val all = runCatching { sp?.all }.getOrNull().orEmpty()
        val targets = all.keys.filter { isAllowedKey(it) }
        if (targets.isEmpty()) return 0
        val e = runCatching { sp?.edit() }.getOrNull() ?: return 0
        for (k in targets) e.remove(k)
        runCatching { e.apply() }
        Logger.i("config", "reset removed=${targets.size}")
        return targets.size
    }

    /**
     * 按**默认值表的类型**把外部值归一（导入时必做）。
     *
     * 为什么必须归一：SharedPreferences 的 getXxx 与 putXxx 类型不匹配会抛
     * ClassCastException。JSON 里的整数一律解析成 Double/Int/Long 不确定，
     * 若把 Long 键（如 `sponsor.stats.count`）写成 Int，之后 `long()` 读它就炸。
     * 前缀键（`sponsor.mode.*` / `roam.*`）不在默认值表里，退回"四类标量原样"。
     */
    internal fun coerce(key: String, value: Any?): Any? {
        val d = DEFAULTS[key]
        return when (d) {
            is Boolean -> value as? Boolean
            is Int -> (value as? Number)?.toInt()
            is Long -> (value as? Number)?.toLong()
            is String -> value as? String
            else -> when (value) {
                is Boolean, is String, is Int, is Long -> value
                is Number -> null
                else -> null
            }
        }
    }

    /** key 白名单 + 拒绝路径型键（防止被当成任意文件读写）。 */
    internal fun isAllowedKey(key: String): Boolean {
        if (key !in KEY_WHITELIST &&
            !key.startsWith(K_SPONSOR_SERVER_ON_PREFIX) &&
            !key.startsWith(K_SPONSOR_MODE_PREFIX) &&
            !key.startsWith(K_ROAM_PREFIX)
        ) return false
        return !key.contains("path", ignoreCase = true) && !key.contains("dir", ignoreCase = true)
    }

    /**
     * 配置代次：每次写入 +1。
     *
     * ★ 2026-12-14 性能：`HomeFilterConfig.read()` / `compileRegexes()` 原来**每次调用**都
     *   重读 20+ 个 SharedPreferences 键并重新编译正则 —— 热点统计实测
     *   `PegasusResponse#getItems` 单次调用我们自己就花 **13ms**（141 次 = 2 秒）。
     *   调用方（首页过滤）是每帧/每页都会进的路径，必须缓存。
     *   这里给一个单调递增的版本号，缓存方用它判失效；写入路径统一走 [write]。
     */
    @Volatile
    var generation: Long = 0L
        private set

    fun bumpGeneration() {
        generation++
    }

    private fun write(key: String, value: Any?): Boolean {
        if (!withinDomain(value)) {
            Logger.w("config", "drop out-of-domain value")
            return false
        }
        return runCatching {
            val e = sp?.edit() ?: return false
            when (value) {
                is Boolean -> e.putBoolean(key, value)
                is String -> e.putString(key, value)
                is Int -> e.putInt(key, value)
                is Long -> e.putLong(key, value)
                else -> return false
            }
            // 写入成功：让缓存方（HomeFilterConfig 等）失效
            e.apply()
            bumpGeneration()
            Logger.i("config", "applied key=${key}")
            true
        }.getOrDefault(false)
    }

    internal fun withinDomain(value: Any?): Boolean = when (value) {
        null -> false
        is String -> value.length <= MAX_STRING_LEN
        // ★ 注意：这一支**不等于「支持 Set 存储」**。[write] / [applyBatch] / [coerce]
        // 只认 Boolean/String/Int/Long，Set 走到那里会被静默丢弃（2026-10-16 审查踩过）。
        // 集合类键请用 [putTokenSet] 存 String。保留此支仅为挡下越界的 Set 输入。
        is Set<*> -> value.size <= MAX_STRSET_ITEMS &&
            value.all { it is String && it.length <= MAX_STRSET_ITEM_LEN }
        is Boolean, is Int, is Long -> true
        else -> false
    }

    @Synchronized
    private fun checkRate(): Boolean {
        val now = System.currentTimeMillis()
        if (now - windowStart > WRITE_WINDOW_MS) {
            windowStart = now
            writeCount.set(0)
        }
        return writeCount.incrementAndGet() <= MAX_WRITES
    }
}

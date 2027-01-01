package com.bilipnp.app.core.config

// size-ok: 配置存储（键/模式/序列化/读写实现）—— 2026-12-31 已拆出 PrefsKeys/PrefsSchema，剩余按主题不再硬拆

import android.content.Context
import android.content.SharedPreferences
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.util.concurrent.atomic.AtomicInteger

/**
 * 配置存储（技术方案 §4.1）。
 *
 * ★ 权威来源（架构评审 A6 / 验收 BLOCKER-3 结论）：
 * **宿主侧 SharedPreferences 缓存 = 冷启动唯一权威源**。
 * 模块 App 只做**单向推送**（module-app → host），宿主**永不回写**模块 App。
 *
 * 为什么不能反过来：宿主与模块 App 签名不同，宿主**永远拿不到**本模块的
 * signature 级权限，因此"宿主→模块App"这条方向**无法用权限保护**（§4.1.3）。
 *
 * 验收要求（BLOCKER-3）：每个 key 必须有**明确默认值**，冷启动行为由默认值表
 * 决定，不能依赖"用户改过没有"。
 *
 */
object Prefs {

    const val MODULE_PACKAGE = "com.bilipnp.app"

    /** signature 级权限：只保护 module-app → host 这一个方向。 */
    const val PERM_SYNC = "$MODULE_PACKAGE.permission.PREFS_SYNC"

    const val ACTION_PREFS_UPDATE = "$MODULE_PACKAGE.action.PREFS_UPDATE"

    private const val SP_NAME = "bilipnp"
    private const val MODULE_PKG = "com.bilipnp.app"

    const val K_MASTER = PrefsKeys.K_MASTER
    const val K_FEAT_ADBLOCK = PrefsKeys.K_FEAT_ADBLOCK
    const val K_FEAT_SPONSOR = PrefsKeys.K_FEAT_SPONSOR
    const val K_FEAT_COMPAT = PrefsKeys.K_FEAT_COMPAT
    const val K_FEAT_ROAM = PrefsKeys.K_FEAT_ROAM
    /**
     * ⚠️ **已废弃**。
     *
     * 键保留只为兼容：老配置里存过 `false` 的机器升级后不该报错，导入旧备份也不该被拒。
     * **没有任何代码再读它** —— 空降助手的网络能力恒为允许（见
     * `docs/2026-12-13_空降助手菜单重组.md`）。默认值仍是 `false`（历史值），但不起作用。
     */

    const val K_SPONSOR_MIN_SECONDS = PrefsKeys.K_SPONSOR_MIN_SECONDS
    const val K_SPONSOR_SKIP_ON_SEEK = PrefsKeys.K_SPONSOR_SKIP_ON_SEEK
    const val K_SPONSOR_NOTIFY_SKIPPED = PrefsKeys.K_SPONSOR_NOTIFY_SKIPPED
    const val K_SPONSOR_NOTIFY_ERROR = PrefsKeys.K_SPONSOR_NOTIFY_ERROR

    const val K_SPONSOR_SKIP_BTN_DURATION = PrefsKeys.K_SPONSOR_SKIP_BTN_DURATION
    const val K_SPONSOR_PROGRESS_MARKERS = PrefsKeys.K_SPONSOR_PROGRESS_MARKERS
    const val K_SPONSOR_PRIVATE_ID = PrefsKeys.K_SPONSOR_PRIVATE_ID
    const val K_SPONSOR_USERNAME = PrefsKeys.K_SPONSOR_USERNAME
    const val K_SPONSOR_STATS_COUNT = PrefsKeys.K_SPONSOR_STATS_COUNT
    const val K_SPONSOR_STATS_SAVED_MS = PrefsKeys.K_SPONSOR_STATS_SAVED_MS

    const val K_SPONSOR_STATS_BY_CATEGORY = PrefsKeys.K_SPONSOR_STATS_BY_CATEGORY

    const val K_SPONSOR_CONTRIBUTION_CACHE = PrefsKeys.K_SPONSOR_CONTRIBUTION_CACHE

    const val K_SPONSOR_TRACK_VIEW = PrefsKeys.K_SPONSOR_TRACK_VIEW

    const val K_SPONSOR_MUTE = PrefsKeys.K_SPONSOR_MUTE

    const val K_SPONSOR_DANMAKU_SKIP = PrefsKeys.K_SPONSOR_DANMAKU_SKIP

    const val K_SPONSOR_WHITELIST = PrefsKeys.K_SPONSOR_WHITELIST

    const val K_SPONSOR_LOCK_CACHE = PrefsKeys.K_SPONSOR_LOCK_CACHE

    const val K_SPONSOR_THUMB_LABEL = PrefsKeys.K_SPONSOR_THUMB_LABEL

    const val K_SPONSOR_SERVER_CUSTOM = PrefsKeys.K_SPONSOR_SERVER_CUSTOM
    const val K_SPONSOR_SERVER_OFF = PrefsKeys.K_SPONSOR_SERVER_OFF
    const val K_SPONSOR_SERVER_ACTIVE = PrefsKeys.K_SPONSOR_SERVER_ACTIVE

    const val K_SPONSOR_SERVER_ON_PREFIX = PrefsKeys.K_SPONSOR_SERVER_ON_PREFIX

    const val K_SPONSOR_SERVER_ON_CUSTOM = PrefsKeys.K_SPONSOR_SERVER_ON_CUSTOM

    const val K_SPONSOR_DEFAULT_CATEGORY = PrefsKeys.K_SPONSOR_DEFAULT_CATEGORY

    const val K_SPONSOR_USER_INFO_CACHE = PrefsKeys.K_SPONSOR_USER_INFO_CACHE

    const val K_ADBLOCK_HONOR = PrefsKeys.K_ADBLOCK_HONOR
    const val K_ADBLOCK_LIVE_ORDER = PrefsKeys.K_ADBLOCK_LIVE_ORDER
    const val K_ADBLOCK_RELATE_PROMO = PrefsKeys.K_ADBLOCK_RELATE_PROMO
    const val K_ADBLOCK_VIDEO_RELATE_CLEAN = PrefsKeys.K_ADBLOCK_VIDEO_RELATE_CLEAN
    const val K_ADBLOCK_VIDEO_RESERVATION = PrefsKeys.K_ADBLOCK_VIDEO_RESERVATION

    const val K_ADBLOCK_COMMENT_ONLYAT = PrefsKeys.K_ADBLOCK_COMMENT_ONLYAT

    const val K_ADBLOCK_COMMENT_GOODS = PrefsKeys.K_ADBLOCK_COMMENT_GOODS

    const val K_ADBLOCK_COMMENT_FEEDBACK = PrefsKeys.K_ADBLOCK_COMMENT_FEEDBACK

    const val K_ADBLOCK_DM_FEEDBACK = PrefsKeys.K_ADBLOCK_DM_FEEDBACK

    /**
     * 「隐藏右上角热门活动图标」。
     *
     * `ResourceMoss#topActivity` 的 `MossResponseHandler` 实参，让 `onNext` 载荷
     * （`TopActivityReply`）到不了宿主。
     */

    /** 过滤搜索（按内容）：搜索结果 AvItem 标题关键词（\n 分隔，≤64 条）。 */

    /**
     * 「按关键词净化搜索结果」的**开关**（2026-10-31 与首页「按关键词过滤」同一形态
     * = 开关 + 逗号分隔输入框）。
     *
     * 默认 **true**：老用户已经填了关键词的，升级后不该被这个新开关静默关掉。
     */

    const val K_ADBLOCK_SEARCH_TYPES = PrefsKeys.K_ADBLOCK_SEARCH_TYPES

    const val K_ADBLOCK_SEARCH_HIDE_TRENDING = PrefsKeys.K_ADBLOCK_SEARCH_HIDE_TRENDING

    const val K_ADBLOCK_SEARCH_HIDE_DISCOVER = PrefsKeys.K_ADBLOCK_SEARCH_HIDE_DISCOVER

    const val K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT = PrefsKeys.K_ADBLOCK_SEARCH_HIDE_INPUT_TEXT

    const val K_ADBLOCK_SEARCH_CLEAN = PrefsKeys.K_ADBLOCK_SEARCH_CLEAN

    const val K_ADBLOCK_SEARCH_HIDE_FEEDBACK = PrefsKeys.K_ADBLOCK_SEARCH_HIDE_FEEDBACK

    const val K_ADBLOCK_BLOCK_BANGUMI_ADS = PrefsKeys.K_ADBLOCK_BLOCK_BANGUMI_ADS

    const val K_ADBLOCK_RM_VIP_TIP = PrefsKeys.K_ADBLOCK_RM_VIP_TIP

    const val K_HOME_RM_SEARCH_TEXT = PrefsKeys.K_HOME_RM_SEARCH_TEXT

    const val K_ROAM_UNLOCK_GIF = PrefsKeys.K_ROAM_UNLOCK_GIF

    const val K_ROAM_OFFLINE_MAX_CONCURRENT = PrefsKeys.K_ROAM_OFFLINE_MAX_CONCURRENT

    const val K_OFFLINE_EXPORT_MODE = PrefsKeys.K_OFFLINE_EXPORT_MODE

    const val K_OFFLINE_EXPORT_PICKED = PrefsKeys.K_OFFLINE_EXPORT_PICKED

    // ------------------------------------------------------------------
    //
    // 直接返回表里的定值，忽略 `origin`；不在表里则原样返回。
    //
    // 宿主锚点（7.4.0 实测，见 `_scratch/implof.py`）：
    //   `com.bilibili.lib.blconfig.ConfigManager.ab()`（static，返回 `Contract`）
    //   `com.bilibili.lib.blconfig.Contract.get(String,Object)Object`（接口方法）
    //   具体实现类 `com.bilibili.lib.blconfig.internal.y`（public `get`，code 0x3ec4a4）
    // 本模块在运行期由 `ConfigManager.ab()/config()` 的返回值**动态取到实现类**再挂，
    // 不硬编码混淆类名。见 `feature/adblock/AbConfigFeature.kt`。
    // ------------------------------------------------------------------

    const val K_ADBLOCK_DISABLE_AVIF = PrefsKeys.K_ADBLOCK_DISABLE_AVIF

    const val K_ROAM_FORCE_OLD_FAV = PrefsKeys.K_ROAM_FORCE_OLD_FAV

    const val K_ROAM_DISABLE_P2P_UPLOAD = PrefsKeys.K_ROAM_DISABLE_P2P_UPLOAD

    /**
     * **2026-10-21 删除**。宿主 7.4.0 的频道页
     * （`com.bilibili.pegasus.channelv2.alllist.ChannelAllActivity`）打开后一律显示
     * 「页面加载失败，请重试」—— 与 `docs\交接文档-2026-10-21.md` §2.5 记录的
     * 「分区页加载失败（版本侧问题，LSPosed 停用模块后照样失败）」同源，
     * 入口插进去也点不开内容，整项下线（键、白名单、默认值、菜单行、单测一并移除）。
     */

    const val K_ADBLOCK_COMMENT_GUIDE = PrefsKeys.K_ADBLOCK_COMMENT_GUIDE
    const val K_ADBLOCK_WORD_SEARCH = PrefsKeys.K_ADBLOCK_WORD_SEARCH
    const val K_ADBLOCK_PURIFY_GAME = PrefsKeys.K_ADBLOCK_PURIFY_GAME
    const val K_ADBLOCK_HOME_TABS = PrefsKeys.K_ADBLOCK_HOME_TABS
    const val K_ADBLOCK_PURIFY_REDDOT = PrefsKeys.K_ADBLOCK_PURIFY_REDDOT
    const val K_ADBLOCK_RM_CMD_DMS = PrefsKeys.K_ADBLOCK_RM_CMD_DMS
    const val K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER = PrefsKeys.K_ADBLOCK_BLOCK_UNDER_PLAYER_BANNER
    const val K_ADBLOCK_BLOCK_PAUSE_AD = PrefsKeys.K_ADBLOCK_BLOCK_PAUSE_AD
    const val K_ADBLOCK_BLOCK_VIDEO_MENTIONS = PrefsKeys.K_ADBLOCK_BLOCK_VIDEO_MENTIONS
    const val K_ADBLOCK_RM_UGC_SEASON = PrefsKeys.K_ADBLOCK_RM_UGC_SEASON
    const val K_ADBLOCK_RM_UP_VIP_LABEL = PrefsKeys.K_ADBLOCK_RM_UP_VIP_LABEL
    const val K_ADBLOCK_RM_MY_VIP_BANNER = PrefsKeys.K_ADBLOCK_RM_MY_VIP_BANNER
    const val K_ADBLOCK_BLOCK_UPDATE = PrefsKeys.K_ADBLOCK_BLOCK_UPDATE

    const val K_ADBLOCK_SPACE_KEYS = PrefsKeys.K_ADBLOCK_SPACE_KEYS

    const val K_ROAM_RELATE_MODE = PrefsKeys.K_ROAM_RELATE_MODE

    const val K_SPONSOR_MODE_PREFIX = PrefsKeys.K_SPONSOR_MODE_PREFIX

    const val K_ROAM_PREFIX = PrefsKeys.K_ROAM_PREFIX

    const val K_COMPAT_PLAYER_UNITE = PrefsKeys.K_COMPAT_PLAYER_UNITE
    const val K_COMPAT_CHARGE_ENTRY = PrefsKeys.K_COMPAT_CHARGE_ENTRY
    const val K_DECODER_MODE = PrefsKeys.K_DECODER_MODE

    const val K_ROAM_MEMC_ON = PrefsKeys.K_ROAM_MEMC_ON
    const val K_ROAM_MEMC_ALPHA = PrefsKeys.K_ROAM_MEMC_ALPHA
    const val K_ROAM_MEMC_FPS = PrefsKeys.K_ROAM_MEMC_FPS

    const val K_ROAM_MEMC_MODE = PrefsKeys.K_ROAM_MEMC_MODE

    const val K_ROAM_SR_ON = PrefsKeys.K_ROAM_SR_ON
    const val K_ROAM_SR_TARGET = PrefsKeys.K_ROAM_SR_TARGET

    const val K_ROAM_ALSO_RELATE = PrefsKeys.K_ROAM_ALSO_RELATE

    /**
     * 「关注页」（原「动态页」）—— 2026-10-22 后**只剩两项功能**。
     *
     *   1=转发 2=投稿视频 3=番剧电影
     *   4/14=付费内容 5=折叠 6=文字 7=图文 8=文章 9=音频 10=通用方形 11=通用竖形 12=直播
     *   13=播放列表 15=广告 16=小程序 17/21=订阅 18=直播推荐 19=横幅 20=合集 22=故事
     *   23=话题推荐 24=付费更新 25=话题集合 26=通知。判定 `DynamicItem.cardTypeValue ∈ 集合`
     *   ⇒ 从列表移除；名称表见 [com.bilipnp.app.feature.roam.DynFilterPolicy]。
     *   （`moduleDesc.text`）或转发说明（`extend.origDescList[].origText`）即移除。
     *
     * 其余动态类开关（屏蔽无权查看 / 跳转广告 / 直播预约 / 推广 / 动态视频 / 标签栏八项）
     * 已**整块删除**（键、实现、单测一并下线）。
     */
    const val K_ROAM_DYN_HIDE_UP_RECOMMEND = PrefsKeys.K_ROAM_DYN_HIDE_UP_RECOMMEND

    const val K_ROAM_DYN_HIDE_PROMO = PrefsKeys.K_ROAM_DYN_HIDE_PROMO

    const val K_ROAM_DYN_HIDE_FREQUENT_REDDOT = PrefsKeys.K_ROAM_DYN_HIDE_FREQUENT_REDDOT

    const val K_ROAM_HOT_ITEMS = PrefsKeys.K_ROAM_HOT_ITEMS


    /** 关键词四组各自的开关（2026-10-22 子页 4 项都要有开关）。 */

    const val K_ROAM_HOME_BLOCK_POPULAR_TOP = PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_TOP

    const val K_ROAM_HOME_BLOCK_POPULAR_TOPIC = PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_TOPIC

    const val K_ROAM_HOME_BLOCK_POPULAR_UP = PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_UP

    const val K_ROAM_HOME_BLOCK_POPULAR_LIVE = PrefsKeys.K_ROAM_HOME_BLOCK_POPULAR_LIVE

    const val K_ROAM_HOME_NO_AUTO_REFRESH = PrefsKeys.K_ROAM_HOME_NO_AUTO_REFRESH

    const val K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE = PrefsKeys.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE

    /**
     * PlayURLPlayConf / ViewContinuousPlay / ViewProgress，2026-10-17）：
     * - [K_ROAM_DM_TIME_AIRBORNE]：给含时间点的弹幕写 `airborne:<秒*1000>`，使其可空降。
     *   `dm_config_panel_exp`，7.4.0 的 `DmViewReply` 没有 kv 字段 ⇒ 本模块改为清空
     *   `playerConfig.danmukuPlayerConfigPanel`，差异见 [DmPlayerPolicy]。
     * - [K_ROAM_DM_AI_SUBTITLE]：没有简中字幕时把 `ai-zh` 字幕升为 `zh-Hans` + CC。
     *   LosslessEnabled 值，7.4.0 没有可读的本地记录点 ⇒ 本模块钉为「开启」，如实半装）。
     * - [K_ROAM_DM_NO_AUTO_NEXT]：清空 `ContinuousPlayReply.relates`，小窗不连播。
     * - [K_ROAM_DM_NO_SEGMENTED]：`ViewProgressReply.pointPermanent = false`。
     */

    const val K_ROAM_DM_TIME_AIRBORNE = PrefsKeys.K_ROAM_DM_TIME_AIRBORNE

    const val K_ROAM_DM_OLD_PANEL = PrefsKeys.K_ROAM_DM_OLD_PANEL

    const val K_ROAM_DM_AI_SUBTITLE = PrefsKeys.K_ROAM_DM_AI_SUBTITLE

    const val K_ROAM_DM_REMEMBER_LOSSLESS = PrefsKeys.K_ROAM_DM_REMEMBER_LOSSLESS

    const val K_ROAM_DM_NO_AUTO_NEXT = PrefsKeys.K_ROAM_DM_NO_AUTO_NEXT

    const val K_ROAM_DM_NO_SEGMENTED = PrefsKeys.K_ROAM_DM_NO_SEGMENTED

    const val K_VIDEO_BLOCK_FAN_GUIDE = PrefsKeys.K_VIDEO_BLOCK_FAN_GUIDE

    const val K_VIDEO_HIDE_ACTIVITY_TAB = PrefsKeys.K_VIDEO_HIDE_ACTIVITY_TAB




    const val K_ROAM_SPACE_IGNORE_BLACKLIST = PrefsKeys.K_ROAM_SPACE_IGNORE_BLACKLIST

    const val K_ROAM_SPACE_HIDE_SHOP_ENTRY = PrefsKeys.K_ROAM_SPACE_HIDE_SHOP_ENTRY
    const val K_ROAM_SPACE_HIDE_SHOP_TAB = PrefsKeys.K_ROAM_SPACE_HIDE_SHOP_TAB
    const val K_ROAM_SPACE_HIDE_CHARGE_QA = PrefsKeys.K_ROAM_SPACE_HIDE_CHARGE_QA
    const val K_ROAM_SPACE_HIDE_GUARD = PrefsKeys.K_ROAM_SPACE_HIDE_GUARD
    const val K_ROAM_SPACE_HIDE_CHARGE_BUTTON = PrefsKeys.K_ROAM_SPACE_HIDE_CHARGE_BUTTON
    const val K_ROAM_SPACE_HIDE_RESERVATION = PrefsKeys.K_ROAM_SPACE_HIDE_RESERVATION

    /**
     * 批次18 · 默认清晰度三项 + 数量精确展示（2026-10-17）：
     *
     *   `patches\VideoQualityPatch.java` 的 `halfScreenQuality()` / `fullScreenQuality()` /
     *   `mobileFullScreenQuality()`，生效处是 `getMatchedHalfScreenQuality()`（`"1"` = 跟随全屏）
     *   与 `@Keep getMatchedFullScreenQuality() = isWifiConnected() ? fullScreenQuality() : mobileFullScreenQuality()`。
     *   取值 = qn 字符串（`"0"` 关、`"1"` 跟随全屏（仅半屏项）、16/32/64/74/80/112/116/120 对应各档）。
     *
     * 7.4.0 宿主实测（dxq.py）：`PlayViewReq` 只有 `setQn/setFnval/setFourk/...`，**没有任何屏幕状态字段**
     * 本模块的实现口径（如实半装）：**全屏档按当前网络生效，半屏档只作为「全屏档关闭时的默认」**，
     * 且只在请求 qn「低于目标档」时提升，用户本次会话在画质面板选过档（`QualityFeature` 的 desired）时不介入。
     * 另有宿主自身键 `player_default_qn_metered`（classes10.dex，1 hit）说明「移动网络默认清晰度」在宿主侧确实存在，
     * 但本模块不改宿主私有 SP，只走请求侧。
     *
     *   `@Keep onMineBindAccountState(fragment, accountMine)` / `onSpaceBindAccountState(fragment, memberCard)`
     *   这类**宿主回调注入**，只覆盖「我的页」与「空间页」的账号数字（关注/粉丝/获赞）。
     *   本模块运行期无该回调落点，改钩宿主自己的格式化工具 `com.bilibili.base.util.NumberFormat`
     */

    /**
     * 小窗清晰度。
     *
     * 与前三项同一套取值（`0` 关 / `1` 跟随全屏 / 16…120）。
     * 7.4.0 的 `PlayViewReq` 同样拿不到「当前是小窗」的状态，所以它是**最低优先级的兜底**：
     * 全屏档与半屏档都没配时才用（见 `DefaultQnPolicy.resolve`），如实记为半装。
     */

    /**
     * 批次19 · 详情页两项（2026-10-17）：
     *   **运行期响应侧**逻辑（读 `reply.videoInfo.streamListList[].dashVideo.width/height` →
     *   竖屏写 `SCREEN_ORIENTATION_UNSPECIFIED`、横屏写 `BEHIND`），7.4.0 锚点实测在位
     *   （`PlayURLMoss#playView`、`PlayViewReply#getVideoInfo`、`Stream#hasDashVideo/getDashVideo`、
     *   `DashVideo#getWidth/getHeight`、`VideoDetailsActivity#onResume`）⇒ 可沿用。
     *   本模块把「取当前活动」换成钩详情页 `onResume` 记弱引用，并挂 `PlayURLMoss#playView`
     * ~~`roam.add_podcast`（添加听视频）~~：**2026-10-21 删除**（7.4.0 CN 版自带听视频，
     *   插了也是重复；菜单行与实现一并移除，键名不再保留）。
     */

    const val K_ROAM_COMMENT_CHECK = PrefsKeys.K_ROAM_COMMENT_CHECK

    const val K_ROAM_LIVE_MAX_QN = PrefsKeys.K_ROAM_LIVE_MAX_QN

    const val K_ROAM_FIX_SPACE = PrefsKeys.K_ROAM_FIX_SPACE

    const val K_ROAM_DANMAKU_WEIGHT = PrefsKeys.K_ROAM_DANMAKU_WEIGHT
    const val K_ROAM_PLAYER_FAKE_MULTIWINDOW = PrefsKeys.K_ROAM_PLAYER_FAKE_MULTIWINDOW

    const val K_ROAM_LIVE_DOUBLE_PAUSE = PrefsKeys.K_ROAM_LIVE_DOUBLE_PAUSE
    const val K_ROAM_LIVE_NO_SWITCH = PrefsKeys.K_ROAM_LIVE_NO_SWITCH

    /**
     *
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

    /**
     *
     * `en2cn`（英译中，走 `Settings.SubtitleTranslateServer()` 选的微软/谷歌翻译）、`s2cn`、
     * `import`（导入字幕）。本模块只搬 `en2cn` 这一段：钩 okhttp 上带 `zh_converter=en2cn` 的响应，
     * 把 `body[].content` 逐句翻译后写回。
     *
     * - 只支持**谷歌免密钥**端点（`translate.googleapis.com/translate_a/single`）：微软端点要订阅密钥，
     * - 不搬 `ass→bcc` 转换，所以只对 **JSON(bcc)** 字幕体生效，`.ass` 原文不动；
     * - 不做繁简字典（`t2cn`）与导入字幕（`import`），那两项对应菜单里的「导入及保存字幕」。
     */

    /**
     * 批次36 · 「生成字幕」总开关（Boolean，默认 false）。
     *
     * 「生成字幕」开关控制两条管线：
     * ① 繁中轨 → 生成简中轨；② 英文字幕 → 三方翻译成简中。
     * 本模块此前把这一行写成 `MenuKit.todo(...)` 灰字占位（无键、点了只弹「未实现」），
     * 而两条管线其实都已落地：① = `SubtitleInjectFeature`（已删除），
     * ② = `SubtitleTranslateFeature`（已删除）。
     * ⇒ 本键就是那两条管线的**生成侧**总闸。
     *
     * 语义边界（如实）：
     * - 打开它 = 允许本模块生成/翻译字幕轨（是否真的补轨仍要宿主确实下了繁中轨，见 site49 判定行）；
     *   site49 的装载条件是 `生成字幕 || 强制简中`（OR，不破坏老用户的既有配置）；
     */

    /**
     * 批次27 · 本地保存泰区视频播放进度（Boolean，默认 false）。
     *
     * 钩 `POST /x/v2/history/report` 的表单（`sid`/`epid`/`progress`），宿主上报成功后把进度写进
     * `roam.th.history.<sid>`（形如 `"<epId>|<progress>,<epId>|<progress>"`，按 epId 升序、上限 64 集）。
     *
     * 而 7.4.0 没有 `com.bapis.bilibili.app.viewunite.*` 整族 ⇒ **只记录、不回填**。
     * 记录键落在 `roam.` 命名空间内，因此会随「配置备份」一起导出/还原
     */

    /**
     * 批次28 · 禁止自动订阅合集（Boolean，默认 false）。
     *
     * 7.4.0 无该静态调用（`str "shouldAutoSubscribe"` 0 hit）；本模块改在**请求侧**做：
     * 拦 `POST /x/v2/fav/video/add` 的请求体，把 `subscribe` 置 0。
     *
     * ★ 半装边界：只覆盖视频收藏这一条请求，合集页/追番等入口不拦。
     */

    /**
     * 批次29 · 外部视频下载器（Boolean 开关 + String 包名，默认 false / 空）。
     *
     * `menuView.tag.getItemId()` 命中 `VIDEO_DOWNLOAD` / `menu_download` 时，
     * 用 `VideoInfoHolder.currentVideoUrl()` 拉起外部下载器包名，并吞掉宿主自己的下载。
     *
     * 7.4.0 锚点（实测）：`tv.danmaku.bili.ui.video.videodetail.function.MenuFuncSegment`
     * `r1(Ljava/lang/String;)V` 与 `r0()Ljava/util/ArrayList;` 都引用 `VIDEO_DOWNLOAD`，
     * 前者即「按菜单项 id 分发点击」的入口 ⇒ 钩它即可。播放地址由 `PlayURLMoss#playView`
     * `dashVideo.baseUrl` 缓存（TTL 15 分钟）供点击时取用。
     *
     * ★ 半装边界：只拦菜单里的缓存/下载项；宿主播放页之外的入口（离线缓存列表等）不接管。
     */

    /** 外部下载器包名（String，默认空 = 未设置 ⇒ 点击时退回宿主自己的下载）。 */

    /**
     * 批次30 · 重定义双指缩放手势（Boolean，默认 false）。
     *
     * `onScaleEnd` 三个 `@Keep` 回调，`onScaleEnd` 里按累计缩放把手势换算成
     * `AspectRatio.RATIO_CENTER_CROP`（放大）或 `RATIO_ADJUST_CONTENT`（缩小）再 `setAspectRatio`。
     *
     * 7.4.0 锚点（实测）：手势入口唯一 —— `tv.danmaku.biliplayerimpl.gesture.GestureService$e`
     * `onScaleBegin(ScaleGestureDetector)` / `onScale(...)` / `onScaleEnd(...)`；写入方法是
     * `tv.danmaku.biliplayerv2.service.c0#setAspectRatio(AspectRatio)`（详情页播放器另有 `am(...)`）。
     * 手势类只持有 `GestureService`，拿不到播放器实例 ⇒ 另开捕获钩挂 `<player>#T0()`。
     *
     */

    /**
     * 批次31 · 导入及保存字幕（两个 Boolean，默认 false）。
     *
     * `…?zh_converter=import&import_index=N` 时，把 `Subtitle.importedSubtitles[N]` 原样返回；
     * 注入侧在 `patches/okhttp/hooks/DmView.kt:137-200`：`dmView` 响应的 `subtitle.subtitlesList`
     * 非空且 `cid == req.oid` 时，逐条 `addSubtitles(SubtitleItem)`，其中
     * `subtitleUrl = "https://interface.bilibili.com/serverdate.js?zh_converter=import&import_index=$N"`。
     *
     * 改为**目录式**：用户把 `.bcc`/`.json`/`.srt` 放进
     * `/sdcard/Android/data/tv.danmaku.bili/files/bilipnp/subtitles/`，菜单里点「扫描字幕目录」导入；
     */

    /** 保存当前字幕：把我们观察到的字幕体（bcc/JSON）写到上面那个目录，文件名 `<cid>-<lan>.bcc`。 */

    const val K_ROAM_TEENAGERS_DIALOG = PrefsKeys.K_ROAM_TEENAGERS_DIALOG
    const val K_ROAM_DIALOG_BLUR = PrefsKeys.K_ROAM_DIALOG_BLUR

    /**
     * 隐藏关注按钮（菜单项「隐藏关注按钮」）。
     *
     * `ModuleAuthor.getShowFollow()`、`ModuleAuthorForward.getShowFollow()`。
     * LSPosed 侧改不了 const-string，但可以后置覆盖这三个 getter 的返回值 ——
     * 挂点与效果等价，见 [com.bilipnp.app.feature.roam.ProtoGateFeature]。
     * 三个宿主类在本地 7.4.0 dex 中已核验在位（classes13 / classes11 / classes11）。
     */

    /**
     *
     * `DEF_DYN_MAX_LINES = 4` / `DEF_DYN_LINES_TO_ALL = 10`）；值等于默认即「不介入」，
     * 与原值透传。真实覆盖逻辑见 [com.bilipnp.app.feature.roam.TextFoldPolicy]。
     */

    /**
     * 复制 UID 时去掉「UID:」前缀（菜单项「复制UID时去掉"UID:"前缀」）。
     *
     * 实现方式：在剪贴板汇聚点做后置改写，把 `"UID:%s"` 归一为 `"%s"`。
     * 落点为 `android.content.ClipboardManager#setPrimaryClip`：
     * 文本精确匹配 `^UID[:：]\s*\d+$` 时改写成纯数字再落剪贴板。
     * 只在整条文本就是 UID 时动手，绝不误伤正文里的「UID:」字样。
     */

    /**
     * 批次5 二轮：
     *   且每视频一次 → decorView 点赞容器 callOnClick；数据面为 7.4.0 实测替代通道，
     */

    /**
     *   `playerFullStoryWidget` 里每条 `(类, 方法)` 的返回值替换成 false。
     *   7.4.0 实测该列表 = `PlayerFullStoryWidget.y(PlayerFullStoryWidget)Z`
     *   （锚点串 `player.player.story-button.0.player`，classes10）。
     */

    /**
     *   角标/背景字段并把 `getUrl/getUrlV2` 置为 `bilibili://root?tab_name=我的`、
     *   `getGoto` 置 "1"、`getGotoV2` 置 1。7.4.0 该类与全部目标方法实测在位（classes11）。
     */

    const val K_ROAM_DRAWER_STYLE = PrefsKeys.K_ROAM_DRAWER_STYLE

    const val K_ROAM_MINE_HIDE = PrefsKeys.K_ROAM_MINE_HIDE

    const val K_ROAM_COMMENT_COPY_ENHANCE = PrefsKeys.K_ROAM_COMMENT_COPY_ENHANCE

    const val K_ROAM_LINK_CLICKABLE = PrefsKeys.K_ROAM_LINK_CLICKABLE

    const val K_ROAM_SAVE_COVER = PrefsKeys.K_ROAM_SAVE_COVER

    const val K_ROAM_HOME_BLOCK_SATISFACTION = PrefsKeys.K_ROAM_HOME_BLOCK_SATISFACTION

    /**
     * `Ih.java` L41 钩 `Instrumentation#execStartActivity`，`Q0` case11 把
     * 「目标是 `*MWebActivity` 且 host 非 B 站域（`.*bilibili\.com|.*b23\.tv` 全匹配）」的
     * Intent 换成 `ACTION_VIEW` → 交给系统浏览器。
     * 7.4.0 锚点成立（`tv.danmaku.bili.ui.webview.MWebActivity` 在位，类名未被混淆）。
     * 本模块额外加一条前置**仅 http/https 外置**（深链保持内部，理由见 LinkOpenPolicy 文件头）。
     */

    /**
     *
     * `putString("custom_link", …)` 紧接着 `startActivity(new Intent(ACTION_VIEW, uri))`）。
     * （`Mg` L851 取项 / `F5` L64-65 写入+打开 / `D5` L22 复位），**无任何运行期读取点**
     * （核对记录见 `CustomLinkPolicy` 文件头）。本键存的是**上次输入**，用于回填输入框与展示当前值。
     */

    const val K_ROAM_SAVE_IMAGE = PrefsKeys.K_ROAM_SAVE_IMAGE

    /**
     * 批次7 E 区「自定义同时缓存数」。
     *
     * 实现方式：钩住宿主下载设置行的 `onClick`，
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

    /**
     *
     * 值与宿主共用一把尺子：本键只存「用户想用的档位」，真正落盘仍由宿主 `n.d(int)`
     * 写进它自己的 `video_download_<mid>` prefs（`task_count`），避免出现"本模块以为改了、
     * 宿主不认"的两份状态。默认 1（= 宿主未开会员时的原值，装上即无行为变化）。
     */

    const val K_ROAM_PLAYBACK_SPEED = PrefsKeys.K_ROAM_PLAYBACK_SPEED

    const val K_ROAM_PLAYBACK_SPEED_VALUE = PrefsKeys.K_ROAM_PLAYBACK_SPEED_VALUE

    const val K_ROAM_PLAYER_DEFAULT_SPEED = PrefsKeys.K_ROAM_PLAYER_DEFAULT_SPEED
    const val K_ROAM_PLAYER_LONG_PRESS_SPEED = PrefsKeys.K_ROAM_PLAYER_LONG_PRESS_SPEED
    // 注：原想用 roam.player.default_speed / long_press_speed，真机发现宿主 SP 里
    //   还留着已删除的旧 LongPressSpeedPolicy 的同名键（3.0 / 0.5），会直接串值。
    //   所以另起两个干净的新键名（都不存在，默认落回 "0" = 关闭）。

    const val K_ROAM_UPOS_STABLE_CDN = PrefsKeys.K_ROAM_UPOS_STABLE_CDN

    const val K_ROAM_SPLASH_LOGO_URL = PrefsKeys.K_ROAM_SPLASH_LOGO_URL
    const val K_ROAM_SPLASH_IMAGE_URL = PrefsKeys.K_ROAM_SPLASH_IMAGE_URL
    const val K_ROAM_SPLASH_LOGO_ON = PrefsKeys.K_ROAM_SPLASH_LOGO_ON

    const val K_ROAM_SPLASH_IMAGE_ON = PrefsKeys.K_ROAM_SPLASH_IMAGE_ON

    const val K_ROAM_SPLASH_MOTION = PrefsKeys.K_ROAM_SPLASH_MOTION

    const val K_ROAM_SPLASH_FORCE_FULL = PrefsKeys.K_ROAM_SPLASH_FORCE_FULL
    const val K_ROAM_SPLASH_DARK_BG = PrefsKeys.K_ROAM_SPLASH_DARK_BG

    const val K_ROAM_LIVE_FLOAT = PrefsKeys.K_ROAM_LIVE_FLOAT

    // ---- 直播间按钮移除（2026-12-02） ----
    const val K_ROAM_LIVE_HIDE_INTERACT = PrefsKeys.K_ROAM_LIVE_HIDE_INTERACT
    const val K_ROAM_LIVE_HIDE_POPULARITY = PrefsKeys.K_ROAM_LIVE_HIDE_POPULARITY
    const val K_ROAM_LIVE_HIDE_GIFT = PrefsKeys.K_ROAM_LIVE_HIDE_GIFT
    const val K_ROAM_LIVE_HIDE_FANS_CLUB = PrefsKeys.K_ROAM_LIVE_HIDE_FANS_CLUB
    const val K_ROAM_LIVE_HIDE_SHOPPING = PrefsKeys.K_ROAM_LIVE_HIDE_SHOPPING
    const val K_ROAM_LIVE_HIDE_MORE = PrefsKeys.K_ROAM_LIVE_HIDE_MORE
    const val K_ROAM_LIVE_HIDE_FLOWER = PrefsKeys.K_ROAM_LIVE_HIDE_FLOWER
    const val K_ROAM_LIVE_HIDE_HELP_PLAY = PrefsKeys.K_ROAM_LIVE_HIDE_HELP_PLAY
    const val K_ROAM_LIVE_HIDE_LINK_MIC = PrefsKeys.K_ROAM_LIVE_HIDE_LINK_MIC
    const val K_ROAM_LIVE_HIDE_RANK = PrefsKeys.K_ROAM_LIVE_HIDE_RANK

    const val K_ROAM_PURIFY_LIVE_POPUPS = PrefsKeys.K_ROAM_PURIFY_LIVE_POPUPS

    const val K_ROAM_LIVE_PURIFY_TYPES = PrefsKeys.K_ROAM_LIVE_PURIFY_TYPES
    const val K_ROAM_REMOVE_LIVE_WATERMARK = PrefsKeys.K_ROAM_REMOVE_LIVE_WATERMARK

    /**
     * 批次8 · A 区（解锁/解析类）设置键（2026-10-15）。
     *
     * 键名统一使用 `roam.` 命名空间。
     *
     * 默认值一律「关 / 空」：
     * - 服务器与访问密钥**必须用户自己填**，本模块**不内置任何第三方解析服务器**；
     * - 空服务器 ⇒ 解锁链路整体不激活（
     *   「未启用番剧解锁功能，请检查解析服务器设置」判定）。
     *
     * 说明：这 16 个键**不进** [com.bilipnp.app.feature.roam.RoamSettings.REGISTRY]
     * —— 那个注册表是「漫游总开关下的子开关」白名单（键序与 summary 串都被单测锁死）；
     * A 区使用**独立键 + 设置页分组**形态。
     */

    const val K_ROAM_ADD_BANGUMI = PrefsKeys.K_ROAM_ADD_BANGUMI
    const val K_ROAM_ADD_MOVIE = PrefsKeys.K_ROAM_ADD_MOVIE
    const val K_ROAM_ADD_KOREA = PrefsKeys.K_ROAM_ADD_KOREA
    /** 投稿子标签里补一个「专栏」。走 `JsonHookFeature` 的 BiliSpace 面。 */
    const val K_ROAM_BLOCK_TIPS = PrefsKeys.K_ROAM_BLOCK_TIPS

    const val K_ROAM_HIDE_PLAYER_FOLLOW = PrefsKeys.K_ROAM_HIDE_PLAYER_FOLLOW

    const val K_ROAM_HIDE_PLAYER_RECOMMEND = PrefsKeys.K_ROAM_HIDE_PLAYER_RECOMMEND

    const val K_ROAM_HIDE_PLAYER_SHOP = PrefsKeys.K_ROAM_HIDE_PLAYER_SHOP

    const val K_ROAM_MUSIC_ON = PrefsKeys.K_ROAM_MUSIC_ON

    const val K_ROAM_MUSIC_LYRIC_SOURCE = PrefsKeys.K_ROAM_MUSIC_LYRIC_SOURCE

    const val K_ROAM_MUSIC_QUALITY = PrefsKeys.K_ROAM_MUSIC_QUALITY

    const val K_ROAM_MUSIC_SHOW_TITLE = PrefsKeys.K_ROAM_MUSIC_SHOW_TITLE

    const val K_ROAM_MUSIC_START_LYRICS = PrefsKeys.K_ROAM_MUSIC_START_LYRICS

    const val K_ROAM_MUSIC_DEFAULT_PAGE = PrefsKeys.K_ROAM_MUSIC_DEFAULT_PAGE

    const val K_ROAM_MUSIC_LYRIC_MODE = PrefsKeys.K_ROAM_MUSIC_LYRIC_MODE

    const val K_ROAM_MUSIC_DEFAULT_FAV_ID = PrefsKeys.K_ROAM_MUSIC_DEFAULT_FAV_ID

    const val K_ROAM_MUSIC_DEFAULT_FAV_NAME = PrefsKeys.K_ROAM_MUSIC_DEFAULT_FAV_NAME

    const val K_ROAM_MUSIC_HIDDEN_FAV_IDS = PrefsKeys.K_ROAM_MUSIC_HIDDEN_FAV_IDS

    /**
     *
     *   标成 `vipFree=true`、`needVip=false`，并 `clearAb()`。本模块按同一语义实现，见
     *   `TrialVipPolicy`（保留）/`TrialVipFeature`（已删除）。
     */

    /**
     * 「无限试用会员画质」当前记住的会员档（Int，0 = 没选）。
     *
     *   （写入口仍然只有 `QualityFeature` 的面板选档记忆，见 `remember`）。
     */

    /**
     * 「开启会员音频（杜比）」（Boolean，默认 false）—— 与「开启会员画质」同一套思路，作用在音频侧。
     *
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

    /**
     *
     * `0` = 跟随云控（默认，宿主原样应用）、`1.777778` = 16:9、`1.333333` = 4:3；
     * 本模块额外提供 `1.6`（宿主在配置缺失时的兜底比例）。
     *
     * 本模块改钩 7.4.0 的"应用处" `PegasusConfigHandleKt.d(float)`（classes4.dex），
     * 见 [com.bilipnp.app.feature.roam.CoverRatioPolicy]。
     */

    const val K_ROAM_HIDE_BOTTOM_ENABLED = PrefsKeys.K_ROAM_HIDE_BOTTOM_ENABLED
    const val K_ROAM_HIDE_BOTTOM_ITEMS = PrefsKeys.K_ROAM_HIDE_BOTTOM_ITEMS

    const val K_ROAM_BOTTOM_ORDER = PrefsKeys.K_ROAM_BOTTOM_ORDER

    const val K_ROAM_BOTTOM_REPLACE = PrefsKeys.K_ROAM_BOTTOM_REPLACE

    const val K_ROAM_BOTTOM_ADDED = PrefsKeys.K_ROAM_BOTTOM_ADDED

    /** 「我的页」条目采集目录：`[{title, uri, icon}]`。 */

    const val K_ROAM_BOTTOM_RESTORED = PrefsKeys.K_ROAM_BOTTOM_RESTORED

    const val K_ROAM_BOTTOM_PURIFY_REDDOT = PrefsKeys.K_ROAM_BOTTOM_PURIFY_REDDOT

    const val K_ROAM_BOTTOM_HIDE_LIVE_AVATAR = PrefsKeys.K_ROAM_BOTTOM_HIDE_LIVE_AVATAR
    const val K_ROAM_BOTTOM_LIQUID_DOCK = PrefsKeys.K_ROAM_BOTTOM_LIQUID_DOCK

    const val K_ROAM_HIDE_TOP_TABS = PrefsKeys.K_ROAM_HIDE_TOP_TABS

    const val K_ROAM_DRAWER = PrefsKeys.K_ROAM_DRAWER

    const val K_ROAM_HIDDEN = PrefsKeys.K_ROAM_HIDDEN

    const val K_ROAM_CUSTOM_THEME_ENABLED = PrefsKeys.K_ROAM_CUSTOM_THEME_ENABLED
    const val K_ROAM_CUSTOM_THEME = PrefsKeys.K_ROAM_CUSTOM_THEME


    const val K_ROAM_SKIN = PrefsKeys.K_ROAM_SKIN

    const val K_DCARD_SORT = PrefsKeys.K_DCARD_SORT

    const val K_SKINLIB_SORT = PrefsKeys.K_SKINLIB_SORT

    const val K_ROAM_THEME_JSON = PrefsKeys.K_ROAM_THEME_JSON

    const val K_ROAM_DISABLE_FESTIVAL_THEME = PrefsKeys.K_ROAM_DISABLE_FESTIVAL_THEME

    const val K_ROAM_IMMERSIVE_NAV = PrefsKeys.K_ROAM_IMMERSIVE_NAV

    const val K_ROAM_PURIFY_SPLASH = PrefsKeys.K_ROAM_PURIFY_SPLASH

    /**
     * 批次8 · C 区字幕两项（2026-10-15；第六段完成后升级为**完整实现**）。
     *
     *   ① site46 把宿主 `danmaku_subtitle_lan_main` 的读取值换成 `zh-CN`（选轨）；
     *   ② site49 在 `DMMoss.dmView` 回包上伪造一条 `lan="zh-CN"` 的轨道（生成），
     *      轨道 URL 取原繁中轨并追加 `zh_converter=t2cn` 由服务端出简中。
     *   （强制双语、锁字幕位置），7.4.0 宿主键 `danmaku_subtitle_{multi,drag}`。
     * 全部默认关。
     */

    /**
     * 项A 附带开关：伪造轨道时是否追加 `zh_converter=t2cn`（默认**关**）。
     *
     * 服务端做繁→简转换后返回简体正文 —— 本模块**不下载、不内置、不代理**任何转换字典，
     * 转换发生在服务端，符合项目「不引入网络代理」红线。
     *
     * ★ 默认关（批次8 第六段对抗审查 F5 改）：这个参数是**未验证的服务端契约**
     * （18 dex 里 `zh_converter` 零命中，只能靠真机验证），而项目惯例是「联网类默认关」。
     * 关掉时伪造轨与繁中轨正文一致（只改语言标签），用户想要真转换再自己打开。
     */

    /**
     *
     * `com.bilibili.cron.Canvas`（7.4.0 在 classes.dex，32 方法，已 dexsql 实证）：
     * `measureTextImpl` 换字号/描边/粗体/字体、`drawPath` 头短路去背景、
     * `drawText` 改写填充色与描边色。样式**不能**落宿主 SP（`subtitle_stroke_color` 等
     * [com.bilipnp.app.feature.roam.SubtitleStylePolicy]。
     *
     * 全部默认关/零值；`0` 一律表示「不覆盖宿主原值」。
     */

    /**
     * 自定义字幕样式的字体文件。**键名刻意不含 `path`/`dir`**：`isAllowedKey` 有一条
     * 「拒绝路径型键名」的既有不变量（防止配置键被当成任意文件读写原语），
     * 而本项的**值**确实是文件路径 —— 所以风险改由值域侧收敛
     * （`SubtitleStylePolicy.FONT_ROOTS` / `FONT_EXTENSIONS`：只认用户空间下的字体文件），
     * 键名侧照旧守规矩。空串 = 不覆盖字体。
     */

    /**
     * 字幕样式的**逐项开关**（2026-10-31 ）。
     *
     * 「字幕字号竖屏和横屏修改改成拖动条选择吧、然后里面加个开关不要那个不覆盖选项，
     * 描边宽度也是一样……字幕偏移也是拖动条」。
     *
     * ⇒ 字号 / 描边宽度 / 偏移 三项改成「开关 + 拖动条」：**开关决定要不要覆盖**，
     * 拖动条只负责取值（不再有「不覆盖」档）。两项分开存的理由：关掉开关时
     * 拖动条的位置不丢，再打开还是上次那个值。
     *
     * 颜色两项同理（开关决定要不要覆盖，调色板/色盘只管取值）。
     */

    /**
     * 字幕阴影效果。
     *
     * 走画笔 `setShadowLayer(radius, dx, dy, color)`；颜色固定黑色半透明
     * （字幕下方一点投影，白字在浅色画面上才看得清），半径用户可调。
     */

    const val K_MAINT_FORCE_RESCAN = PrefsKeys.K_MAINT_FORCE_RESCAN

    const val K_MAINT_DEBUG = PrefsKeys.K_MAINT_DEBUG

    /**
     *
     * 为什么要有它：模块菜单长在宿主设置页里，而
     * `com.bilibili.app.preferences.BiliPreferencesActivity` 不 exported，用户想进菜单得
     * 自己找入口。早期只有 `files/bilipnp/autoopen` 标志文件（真机自测用）。
     *
     * **本键是唯一触发源**（报告「还是自动跳」后修正）：标志文件一旦 touch 过
     * 就一直躺在 external files 里，会盖过开关让「明明关着也每次弹」，故
     * `Module.onHostReady` 现在只在 [Prefs.bool] 为 true 时拉起，并顺手删除遗留标志文件。
     *
     * 默认关：装上即弹窗属于打扰（与调试模式开关同一取舍）。
     */

    // 2026-12-31 P2-2：表本体搬到 PrefsSchema.kt；这里保留**真字段**（不是 getter 委托）——
    // 多个单测用 `Prefs::class.java.getDeclaredField("DEFAULTS")` 反射读默认值表，getter 委托没有同名字段会失败。
    val KEY_WHITELIST: Set<String> = PrefsSchema.KEY_WHITELIST

    private val DEFAULTS: Map<String, Any> = PrefsSchema.DEFAULTS

    // 2026-12-31 P2-2：schema 表搬到 PrefsSchema.kt，以下为同名 const 别名。
    private const val MAX_STRING_LEN = PrefsSchema.MAX_STRING_LEN
    private const val MAX_STRSET_ITEMS = PrefsSchema.MAX_STRSET_ITEMS
    private const val MAX_STRSET_ITEM_LEN = PrefsSchema.MAX_STRSET_ITEM_LEN
    private const val MAX_WRITES = PrefsSchema.MAX_WRITES
    private const val WRITE_WINDOW_MS = PrefsSchema.WRITE_WINDOW_MS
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
    /** 重启杀进程前把尚在队列里的 apply() 写盘同步刷完（commit 会等待先前排队的写盘完成）。 */
    internal fun flushForRestart(): Boolean =
        runCatching { sp?.edit()?.commit() ?: true }
            .onFailure { Logger.w("config", "flushForRestart failed: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
    private val writeCount = AtomicInteger(0)
    private var windowStart = 0L
    @Synchronized
    fun init(ctx: Context) {
        // 权威存储 = 当前进程自己包名下的 bilipnp.xml（在宿主进程里就是宿主的 SP，见文件内
        // 「功能开关的权威存储一直是宿主进程自己的 SharedPreferences，LSPosed 模式也写这里」的约定）。
        // ★ 2026-12-25 LSPosed「重启后配置全部恢复默认」修复：
        //   旧代码在 !RuntimeEnv.active（LSPosed）时仍尝试 createPackageContext(MODULE_PKG)，
        //   一旦包可见性放行（LSPosed 2.x 对作用域应用放开模块可见性）就会选到模块 App 的 SP。
        //   而 /data/data/<模块包名> 权限为 0700、属主是模块 uid，宿主 uid 根本读不了也写不了
        //   其中的 shared_prefs：本进程内 apply() 只改内存 map（看起来生效），重启后磁盘读回空表
        //   ⇒ 全部配置变默认。与 2026-12-15 共存版（tv.danmaku.bil2）修过的现象完全同源，
        //   只是当时只 gate 了 RuntimeEnv.active，漏掉了 LSPosed 分支。
        //   修法：任何进程都用自己的 local SP（宿主进程 = 宿主 SP；模块 App 进程 = 模块 SP），
        //   且整个进程只初始化一次（BottomBarFeature.ensureGate 等处会重复调用，不再重绑覆盖）。
        if (sp != null) {
            if (appContext == null) appContext = ctx.applicationContext ?: ctx
            return
        }
        val target = ctx.applicationContext ?: ctx
        val opened = target.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE)
        sp = opened
        // appContext 始终是当前宿主/模块进程自身的 Application Context：
        // space/splash 等文件目录、PackageManager、BiliAccounts 都必须指向被注入的宿主。
        appContext = target
        // 2026-12-16：调试模式总闸 —— 必须在下面的 prefs keys 转储 / probe 文件等
        // 原本 BuildConfig.DEBUG 的探针之前同步，探针改由 DebugMode.on 控制。
        syncDebugSwitch()
        // ★ 2026-12-14 真机取证：打印「到底读到哪个 SP、有多少键」。
        //   之前所有「配置不生效」的判断都缺这一条，只能靠猜。
        runCatching {
            val keys = opened.all.size
            val from = if (target.packageName == MODULE_PKG) "module" else "host"
            com.bilipnp.app.core.util.Logger.i(
                "config", "prefs init from=$from pkg=${target.packageName} keys=$keys " +
                    "zygisk=${com.bilipnp.app.zygisk.RuntimeEnv.active}",
            )
            if (com.bilipnp.app.core.util.DebugMode.on) {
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
        // ★ 2026-12-14 真机结论：**不要**从模块 SP 导入功能开关。
        //   功能开关的权威存储一直是宿主进程自己的 SharedPreferences（putLocal 的注释：
        //   「宿主进程内的 SP 就是冷启动权威源」），LSPosed 模式也写这里。
        //   模块 App 的 bilipnp.xml 实测只有 5 个键（repo 名/私钥/card 开关），
        //   从这里导入既没用，早期版本的 clear() 还会把宿主的 50+ 个键清掉。
        // 23:00 诊断：确认到底用哪个 Context 取 SP（写文件，绕开日志脱敏）
        // 2026-12-12 审核 P1-1：仅在调试模式下落盘（原 BuildConfig.DEBUG），发布包不写 /sdcard。
        if (com.bilipnp.app.core.util.DebugMode.on) runCatching {
            val pd = target.getExternalFilesDir("probe")
            if (pd != null) {
                java.io.File(pd, "prefs.txt").appendText(
                    "init in=" + ctx.packageName + " -> sp in=" + target.packageName +
                        " file=" + target.filesDir?.absolutePath + "\n",
                )
            }
        }
        // restoreFromBackupIfSparse 可能刚把维护键写进 SP —— 末尾再同步一次。
        syncDebugSwitch()
    }

    /**
     * 把 [K_MAINT_DEBUG] 同步到调试模式总闸（见 [com.bilipnp.app.core.util.DebugMode]）。
     *
     * 一处开关，管全部调试设施：
     * - DebugMode.on（Logger.d 和各功能里的诊断探针看它）；
     * - HookMeter 计量 + 周期报表；
     * - ArtHookBridge 逐 hook 计时 + 周期报表。
     *
     * 读写分离：写路径在每次配置变更后调用（见 [write] / [applyBatch] /
     * [applyImportedPrefs] / [remove] / [resetAll]），init 也会补一次。
     * 未初始化（sp == null）时保持默认 false（关）。
     */
    private fun syncDebugSwitch() {
        val on = runCatching { sp?.getBoolean(K_MAINT_DEBUG, false) ?: false }.getOrDefault(false)
        com.bilipnp.app.core.util.DebugMode.set(on)
        runCatching { com.bilipnp.app.core.hook.HookMeter.setEnabled(on) }
        runCatching { com.bilipnp.app.zygisk.ArtHookBridge.setProfiling(on) }
        if (on) {
            runCatching { com.bilipnp.app.core.hook.HookMeter.startPeriodicReport() }
            runCatching { com.bilipnp.app.zygisk.ArtHookBridge.startPeriodicReport() }
        }
    }

    /**
     * 轻量读取「调试模式」开关（**不初始化 Prefs**）。
     *
     * 给门 3 被拒的子进程用（`:download` / `:pushservice` 等）：它们在 `Prefs.init`
     * 之前就 return、不注册 ConfigReceiver，但调试模式总闸应同样生效。
     * 直接读宿主 SP 的 [K_MAINT_DEBUG]，默认 false（与 [DEFAULTS] 一致）。
     * 只读一次：子进程常驻期间开关变化不追踪，直到子进程下次启动。
     */
    fun readDebugModeDirect(ctx: Context): Boolean = runCatching {
        ctx.getSharedPreferences(SP_NAME, Context.MODE_PRIVATE).getBoolean(K_MAINT_DEBUG, false)
    }.getOrDefault(false)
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
        if (written > 0) {
            bumpGeneration()
            syncDebugSwitch()
        }
        if (written == 0) {
            com.bilipnp.app.core.util.Logger.w("config", "zygisk: no key passed the whitelist")
        }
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
     * 本地写入 —— 宿主内「哔哩NP」模块菜单专用（修改项只在本菜单）。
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
            // 2026-12-30 审核修复（P2-1）：apply 失败原来被静默吞掉（runCatching 裸调），
            // 用户看到「导入成功」但实际没写进去。这里补一行失败日志（只记异常类名）。
            runCatching { e.apply() }
                .onFailure { Logger.w("config", "batch apply failed: ${it.javaClass.simpleName}") }
            // ★ 2026-12-14：批量写入同样要让 generation 失效 —— 否则 GarbHookFeature
            //   / HomeFilterConfig 这类「按 generation 做零分配快路径」的缓存会读到旧值。
            bumpGeneration()
            syncDebugSwitch()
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
            bumpGeneration()
            if (key == K_MAINT_DEBUG) syncDebugSwitch()
            Logger.i("config", "removed key=${key}")
            true
        }
            // 2026-12-30 审核修复（P2-1）：删除失败原来静默返回 false，这里补失败日志。
            .onFailure { Logger.w("config", "remove failed key=$key: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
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
        // 2026-12-30 审核修复（P2-1）：apply 失败原来静默按 false 处理，这里补失败日志。
        val applied = runCatching { e.apply() }
            .onFailure { Logger.w("config", "reset apply failed: ${it.javaClass.simpleName}") }
            .isSuccess
        if (applied) bumpGeneration()
        syncDebugSwitch()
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
    private val generationCounter = java.util.concurrent.atomic.AtomicLong(0L)

    /** 配置代次只读视图（缓存方按它判失效）。 */
    val generation: Long get() = generationCounter.get()

    /**
     * ★ 2026-12-21：原 `@Volatile var generation` + `generation++` 是读-改-写，UI 点击、
     *   广播 onReceive、后台 feature 写入并发时会丢自增 ⇒ 缓存方看不到变化、继续用旧值。
     *   改为 AtomicLong.incrementAndGet()。
     */
    fun bumpGeneration() {
        generationCounter.incrementAndGet()
    }
    private fun write(key: String, value: Any?): Boolean {
        if (!withinDomain(value)) {
            Logger.w("config", "drop out-of-domain value")
            return false
        }
        // 日志开关先落值再写日志：关的时候最后一行「applied」不应该再冒出来。
        val ok = runCatching {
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
            true
        }
            // 2026-12-30 审核修复（P2-1）：写入异常原来静默返回 false（连日志都没有），
            // 用户点开关「没反应」时日志页什么都看不到。这里补一行失败日志（只记异常类名）。
            .onFailure { Logger.w("config", "write failed key=$key: ${it.javaClass.simpleName}") }
            .getOrDefault(false)
        if (ok) {
            if (key == K_MAINT_DEBUG) syncDebugSwitch()
            Logger.i("config", "applied key=${key}")
        }
        return ok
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
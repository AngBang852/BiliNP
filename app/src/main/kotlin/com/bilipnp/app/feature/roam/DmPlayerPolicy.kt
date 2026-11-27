package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次15 · 弹幕与播放器 protobuf 面（上游 `patches/protobuf/hooks` 的 DmView / DmSegMobile /
 * PlayURLPlayConf / ViewContinuousPlay / ViewProgress，2026-10-17）。
 *
 * ### 为什么当初记成「上游只有开关没有实现点」
 *
 * 评审第四轮 §7.3 拿 `OldDmPanel` / `TimeAirborne` / `AutoSelectAISubtitle` /
 * `RememberLosslessSetting` / `DisableAutoNextPlay` / `DisableSegmentedSection` 这些
 * **不带前缀**的属性名去全仓 grep，零命中 ⇒ 被判「做不了」。实际上游属性名带前缀、且实现点
 * 都在 `patches/protobuf/hooks/` 下的 `MossHook` 子类里（`DmView.kt:58`、
 * `DmSegMobile.kt:38`、`PlayURLPlayConf.kt:22`、`ViewContinuousPlay.kt:22`、
 * `ViewProgress.kt:49`）。批次13 已推翻同类误判，这里再补六条。
 *
 * ### 与上游的差异（如实写明）
 *
 * 1. **恢复旧版弹幕设置面板**：上游改的是 `DmViewReply.kv` 里的实验位
 *    `dm_config_panel_exp=false`。7.4.0 的 `DmViewReply` **没有 kv 字段**（dxq 实测无
 *    `getKv`/`setKv`），宿主字符串表里也没有 `dm_config_panel_exp` ⇒ 本模块改为清空
 *    `DmViewReply.playerConfig.danmukuPlayerConfigPanel`（`clearDanmukuPlayerConfigPanel()`），
 *    即「不下发新版面板配置」。这是**另一种手法**，效果要真机确认。
 * 2. **记住无损设置开关状态**：上游同时有「记住」与「值」（`LosslessEnabled`）两个设置，
 *    「值」由用户在漫游设置里挑。本模块菜单里只有「记住」一项，且 7.4.0 没有可读的本地
 *    记录点 ⇒ 钉为「开启无损」（`confValue.switchVal = true`），属**半装**。
 * 3. **自动选择AI中文字幕**：上游在 `addSubtitles()` 里连带做「AI 翻译字幕合成」与
 *    「泰区字幕」两件事，本模块只搬「把 `ai-zh` 升为 `zh-Hans` + `SubtitleType.CC`」这一段，
 *    前置的字幕合成仍由宿主/其他 site 负责。
 *
 * ### 7.4.0 锚点实测（dxq.py，classes12/13.dex）
 *
 * - `DMMoss.dmView(DmViewReq)DmViewReply`、`DMMoss.dmSegMobile(DmSegMobileReq)DmSegMobileReply`
 * - `DmSegMobileReply.getElemsList()List`、`DanmakuElem.getAction()/setAction(String)/getContent()`
 * - `DmViewReply.getSubtitle()VideoSubtitle`、`VideoSubtitle.getSubtitlesList()List`、
 *   `SubtitleItem.getLan()/setLan(String)/setType(SubtitleType)`；`SubtitleType` 有 `CC`
 * - `PlayURLMoss.playConf(PlayConfReq)PlayConfReply`、
 *   `PlayConfReply.getPlayConf()PlayAbilityConf`（**不是 PlayConf**）、
 *   `PlayAbilityConf.getLossLessConf()CloudConf`、`CloudConf.getConfValue()ConfValue`、
 *   `ConfValue.setSwitchVal(Z)`
 * - `ViewMoss.continuousPlay(ContinuousPlayReq)ContinuousPlayReply` + `clearRelates()`；
 *   `ViewMoss.viewProgress(ViewProgressReq)ViewProgressReply` + `setPointPermanent(Z)`
 */
internal object DmPlayerPolicy {

    const val SITE_TIME_AIRBORNE = 67
    const val SITE_AI_SUBTITLE = 68
    const val SITE_LOSSLESS = 69
    const val SITE_AUTO_NEXT = 70
    const val SITE_SEGMENTED = 71
    const val SITE_OLD_PANEL = 72

    const val SIG_TIME_AIRBORNE = "roam.dm_time_airborne(DMMoss.dmSegMobile)"
    const val SIG_AI_SUBTITLE = "roam.dm_ai_subtitle(DMMoss.dmView)"
    const val SIG_OLD_PANEL = "roam.dm_old_panel(DMMoss.dmView)"
    const val SIG_LOSSLESS = "roam.dm_remember_lossless(PlayURLMoss.playConf)"
    const val SIG_AUTO_NEXT = "roam.dm_no_auto_next(ViewMoss.continuousPlay)"
    const val SIG_SEGMENTED = "roam.dm_no_segmented(ViewMoss.viewProgress)"

    const val DM_MOSS = "com.bapis.bilibili.community.service.dm.v1.DMMoss"
    const val DM_VIEW_METHOD = "dmView"
    const val DM_SEG_METHOD = "dmSegMobile"
    const val ELEMS_LIST = "getElemsList"
    const val ELEM_GET_ACTION = "getAction"
    const val ELEM_SET_ACTION = "setAction"
    const val ELEM_GET_CONTENT = "getContent"
    const val AIRBORNE_PREFIX = "airborne:"

    const val DM_GET_PLAYER_CONFIG = "getPlayerConfig"
    const val DM_CLEAR_PANEL = "clearDanmukuPlayerConfigPanel"
    const val DM_GET_SUBTITLE = "getSubtitle"
    const val SUBTITLE_LIST = "getSubtitlesList"
    const val SUB_GET_LAN = "getLan"
    const val SUB_SET_LAN = "setLan"
    const val SUB_SET_TYPE = "setType"
    const val SUB_TYPE_CLASS = "com.bapis.bilibili.community.service.dm.v1.SubtitleType"
    const val SUB_TYPE_CC = "CC"
    const val LAN_AI_ZH = "ai-zh"
    const val LAN_HANS = "zh-Hans"
    const val LAN_CN = "zh-CN"

    const val PLAYURL_MOSS = "com.bapis.bilibili.app.playurl.v1.PlayURLMoss"
    const val PLAY_CONF_METHOD = "playConf"
    const val PLAY_CONF_GET = "getPlayConf"
    const val LOSS_LESS_CONF = "getLossLessConf"
    const val CONF_VALUE = "getConfValue"
    const val SET_SWITCH_VAL = "setSwitchVal"

    const val VIEW_MOSS = "com.bapis.bilibili.app.view.v1.ViewMoss"
    const val CONTINUOUS_PLAY_METHOD = "continuousPlay"
    const val CLEAR_RELATES = "clearRelates"
    const val VIEW_PROGRESS_METHOD = "viewProgress"
    const val SET_POINT_PERMANENT = "setPointPermanent"

    /** 六键清单，供单测做「白名单 + 默认值 + 不重复」的结构性守卫。 */
    internal val KEYS = listOf(
        Prefs.K_ROAM_DM_TIME_AIRBORNE,
        Prefs.K_ROAM_DM_OLD_PANEL,
        Prefs.K_ROAM_DM_AI_SUBTITLE,
        Prefs.K_ROAM_DM_REMEMBER_LOSSLESS,
        Prefs.K_ROAM_DM_NO_AUTO_NEXT,
        Prefs.K_ROAM_DM_NO_SEGMENTED,
    )

    /** 上游 `DmSegMobile.kt:22` 的正则，逐字照搬（时:分:秒，冒号兼容全角）。 */
    private val timePointRegex =
        Regex("""(?:(?<hours>\d{1,4})[:：])?(?<minutes>\d{1,2})[:：](?<seconds>\d{1,2})""")

    /**
     * 上游 `DmSegMobile.kt:43-50`：已有 `airborne:` 前缀不动；命中时间点则写
     * `airborne:<总秒数*1000>`。返回 null = 不写。
     */
    internal fun airborneAction(content: String?, currentAction: String?): String? {
        if (currentAction?.startsWith(AIRBORNE_PREFIX) == true) return null
        val text = content ?: return null
        val match = timePointRegex.find(text) ?: return null
        val minutes = match.groups["minutes"]?.value?.toIntOrNull() ?: return null
        val seconds = match.groups["seconds"]?.value?.toIntOrNull() ?: return null
        val hours = match.groups["hours"]?.value?.ifEmpty { "0" }?.toIntOrNull() ?: 0
        return "$AIRBORNE_PREFIX${(seconds + minutes * 60 + hours * 3600) * 1000L}"
    }

    /** 上游 `DmView.kt:165-171`：没有简中（zh-Hans / zh-CN）且存在 `ai-zh` 时才升级。 */
    internal fun shouldPromoteAiSubtitle(langs: List<String>): Boolean =
        langs.none { it == LAN_HANS || it == LAN_CN } && langs.any { it == LAN_AI_ZH }

    /** 上游 `ViewProgress.kt:49-50`：`reply.pointPermanent = false`。null = 不动。 */
    internal fun pointPermanentValue(enabled: Boolean): Boolean? = if (enabled) false else null

    /** 上游 `PlayURLPlayConf.kt:22-23`：把无损开关钉住。null = 不动。 */
    internal fun losslessSwitchValue(enabled: Boolean): Boolean? = if (enabled) true else null

    internal fun describe(timeAirborne: Boolean, oldPanel: Boolean, aiSubtitle: Boolean,
                          lossless: Boolean, noAutoNext: Boolean, noSegmented: Boolean): String {
        val on = buildList {
            if (timeAirborne) add("airborne")
            if (oldPanel) add("old_panel")
            if (aiSubtitle) add("ai_subtitle")
            if (lossless) add("lossless")
            if (noAutoNext) add("no_auto_next")
            if (noSegmented) add("no_segmented")
        }
        return if (on.isEmpty()) "off" else on.joinToString("+")
    }

    /** 单测守护：版本结论必须留在代码里，避免以后又被「不带前缀 grep」推翻一次。 */
    internal fun versionNote(): String =
        "7.4.0: DmViewReply 无 kv(改清 danmukuPlayerConfigPanel) / " +
            "PlayConfReply.getPlayConf() 是 PlayAbilityConf / SubtitleType 有 CC / " +
            "ViewProgressReply.setPointPermanent(Z) / ContinuousPlayReply.clearRelates()"
}

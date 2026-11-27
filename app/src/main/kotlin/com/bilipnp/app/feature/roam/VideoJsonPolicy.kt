package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONObject

/**
 * 批次16「视频详情页」两个 okhttp JSON 改写项的纯逻辑：
 * 「屏蔽关注UP主引导」与「隐藏活动标签」。
 *
 * 上游出处（`_scratch_brx\brx_src\integrations\app\src\main\java\app\revanced\bilibili\patches\`）：
 * - 屏蔽关注UP主引导 —— `okhttp\hooks\ViewLikeTriple.kt`（17 行）：
 *   `shouldHook = Settings.BlockFanGuide() && url.contains("/x/v2/view/like/triple") && status.isOk`；
 *   `hook` = `response.toJSONObject().apply { optJSONObject("data")?.put("prompt", false) }.toString()`。
 * - 隐藏活动标签 —— `okhttp\BangumiSeasonHook.kt:92`：`if (Settings.BlockActivityTab()) data.remove("activity_tab")`，
 *   而该 JSON 的路径判定同族实现在 `okhttp\hooks\Season.kt:10-11`：
 *   `url.contains("/pgc/view/v2/app/season") || url.contains("/pgc/view/v2/app/fav/season")`。
 *
 * 7.4.0 宿主实测（dxq.py，18 个 classes*.dex）：
 * - `str "/x/v2/view/like/triple"` → 1 hit（classes15.dex 族）；
 * - `str "/pgc/view/v2/app/season"` → 1 hit（classes18.dex）；
 * - 两者都在本模块既有 okhttp 汇聚点（[com.bilipnp.app.feature.compat.PlayerUniteFix.OKHTTP_INTERCEPTOR]）
 *   的可见范围内，因此用与 [com.bilipnp.app.feature.adblock.BangumiAdsPage] 相同的手法实现。
 *
 * 与上游的**刻意差异**：上游用整条 URL 的 `contains`，本模块用 `encodedPath` 的 `contains`
 * （路径级子串，query 里的同名字符串不会误伤）。
 */
internal object VideoJsonPolicy {

    /** 「点赞/投币/收藏」接口路径（上游逐字）。 */
    internal const val PATH_LIKE_TRIPLE = "/x/v2/view/like/triple"

    /** 番剧 season 接口路径（上游 `Season.kt` 逐字）。 */
    internal const val PATH_SEASON = "/pgc/view/v2/app/season"

    /** 番剧收藏 season 接口路径（上游 `Season.kt` 逐字）。 */
    internal const val PATH_SEASON_FAV = "/pgc/view/v2/app/fav/season"

    internal const val FIELD_DATA = "data"
    internal const val FIELD_PROMPT = "prompt"
    internal const val FIELD_ACTIVITY_TAB = "activity_tab"

    /** 本策略涉及的两个开关（供单测守护白名单与默认值）。 */
    internal val KEYS = listOf(
        Prefs.K_VIDEO_BLOCK_FAN_GUIDE,
        Prefs.K_VIDEO_HIDE_ACTIVITY_TAB,
    )

    internal fun isLikeTriple(path: String?): Boolean =
        path != null && path.contains(PATH_LIKE_TRIPLE)

    internal fun isSeason(path: String?): Boolean =
        path != null && (path.contains(PATH_SEASON) || path.contains(PATH_SEASON_FAV))

    /**
     * `data.prompt = false`；不需要改动（没有 `data`、本来就是 `false`、`data` 不是对象）返回 null。
     *
     * 上游不考虑这些边界（直接 put），本模块返回 null 让调用方保留原文——语义等价，
     * 但避免对无关响应做无谓重建。
     */
    internal fun rewriteLikeTriple(body: String?): String? = runCatching {
        val json = JSONObject(body ?: return null)
        val data = json.optJSONObject(FIELD_DATA) ?: return null
        if (!data.has(FIELD_PROMPT)) return null
        if (data.optBoolean(FIELD_PROMPT, false) == false) return null
        data.put(FIELD_PROMPT, false)
        json.toString()
    }.getOrNull()

    /** `data` 去掉 `activity_tab`；本来没有该键或没有 `data` 时返回 null。 */
    internal fun rewriteSeason(body: String?): String? = runCatching {
        val json = JSONObject(body ?: return null)
        val data = json.optJSONObject(FIELD_DATA) ?: return null
        if (!data.has(FIELD_ACTIVITY_TAB)) return null
        data.remove(FIELD_ACTIVITY_TAB)
        json.toString()
    }.getOrNull()

    /** 状态行里的一句话描述。 */
    internal fun describe(fanGuide: Boolean, activityTab: Boolean): String = when {
        fanGuide && activityTab -> "like/triple + season"
        fanGuide -> "like/triple"
        activityTab -> "season"
        else -> "off"
    }

    /**
     * 版本说明（单测守护：这里的宿主事实必须与 dxq 取证一致，改代码时不许静默漂移）。
     */
    internal fun versionNote(): String =
        "7.4.0: $PATH_LIKE_TRIPLE 与 $PATH_SEASON 均在宿主 dex 中；" +
            "改写点是 fastjson-free 的 okhttp ResponseBody 重建（与 BangumiAdsPage 同手法）"
}

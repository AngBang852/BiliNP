package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import org.json.JSONObject

/**
 * 从 **epId 反查番剧名与集号**（2026-11-05）。
 *
 * ## 为什么需要它
 *
 * 注入点在 `PlayURLMoss#playView(PlayViewReq)`，而 `PlayViewReq` 里只有 `epId` / `cid`，
 * **没有标题**（`ViewInfo` 也没有）。换源搜索必须要有「番剧名 + 第几集」，所以在同一进程里
 * 用一次公开接口补上：`/pgc/view/web/season?ep_id=...`，这是 B 站自己的公开数据接口，
 * 不需要登录态，也不需要带 Cookie。
 *
 * 结果按 epId 缓存（一集只查一次），失败下次重试。
 */
internal object UnlockSeasonApi {

    private const val TAG = "unlock.season"
    private const val TTL_MS = 30L * 60L * 1000L
    private const val MAX_ENTRIES = 64

    internal data class EpInfo(
        val seasonTitle: String,
        val episodeIndex: Int,
        val episodeTitle: String,
        val at: Long,
        /** 本集所属季的 season_id（season 接口返回；0 = 接口没给，无法做按季校验）。 */
        val seasonId: Long = 0L,
        /**
         * 季类型名（`season_type_name`，如「电影 / 电视剧 / 番剧 / 综艺 / 纪录片」）。
         *
         * 2026-11-08：影视页里电影和电视剧混在一起，电影没有集号 —— 靠这个字段区分，
         * 而不是靠「有没有 epId」。
         */
        val typeName: String = "",
        /** 本季总集数（接口 `episodes` 条数；≤1 视为单集作品，如电影）。 */
        val episodeCount: Int = 0,
        /**
         * 2026-11-08：这一季的「选集」其实是**版本选择**（原版 / 中文版 / 国语 / 粤语 …），
         * 不是集数。电影页常见，不能当成「第1集」。
         */
        val versionOnly: Boolean = false,
    ) {
        /** 搜索关键词：番剧名（源站一般只按番剧名搜，集号本地匹配）。 */
        val keyword: String get() = seasonTitle
    }

    private val cache = object : LinkedHashMap<Long, EpInfo>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<Long, EpInfo>?): Boolean =
            size > MAX_ENTRIES
    }

    /** 取缓存的（不联网），给注入路径做「快速判断能不能换」用。 */
    fun cached(epId: Long): EpInfo? = synchronized(cache) {
        val e = cache[epId] ?: return@synchronized null
        if (System.currentTimeMillis() - e.at > TTL_MS) null else e
    }

    /**
     * 取「某一季」最近一次缓存的集信息（不联网，2026-11-06 为解析页新增）。
     *
     * 解析页拿当前详情页的 season_id 来这里对账：只有 season_id 对得上，才承认
     * 「这条缓存就是当前页在播的番剧」，防止拿上一部剧的名字去搜（对不上 bug 的根源）。
     * 缓存按访问序排列，倒着扫第一条命中 = 最近播过的那集。
     * 这里**不判 TTL**：季名/集号是恒定标识数据；要新数据拿这里的 epId 再走 [fetch]。
     */
    fun latestForSeason(seasonId: Long): EpInfo? {
        if (seasonId <= 0L) return null
        synchronized(cache) {
            for (e in cache.values.reversed()) {
                if (e.seasonId == seasonId) return e
            }
        }
        return null
    }

    /** 查一次（有缓存直接返回）。失败返回 null，不抛。 */
    fun fetch(epId: Long): EpInfo? {
        cached(epId)?.let { return it }
        if (epId <= 0) return null
        val url = "https://api.bilibili.com/pgc/view/web/season?ep_id=$epId"
        val resp = UnlockClient.getJson(UnlockRequest(url), "", "")
        val root = resp.json
        if (root == null) {
            Logger.d(TAG, "season fetch failed: ${resp.error}")
            return null
        }
        val result = root.optJSONObject("result") ?: return null
        val seasonId = result.optLong("season_id", 0L)
        val seasonTitle = result.optString("season_title", "")
            .ifBlank { result.optString("title", "") }
            .trim()
        if (seasonTitle.isEmpty()) return null
        val eps = result.optJSONArray("episodes")
        var index = 0
        var epTitle = ""
        var versionHits = 0
        var numberedHits = 0
        val VERSION_WORDS = arrayOf("原版", "中文版", "英文版", "国语", "粤语", "日语", "普通话")
        if (eps != null) {
            for (i in 0 until eps.length()) {
                val ep = eps.optJSONObject(i) ?: continue
                val t = ep.optString("long_title", "").ifBlank { ep.optString("title", "") }
                if (VERSION_WORDS.any { t.contains(it) }) versionHits++
                if (Regex("""第?\s*\d+\s*[集期话話]""").containsMatchIn(t)) numberedHits++
                if (ep.optLong("ep_id", -1L) != epId) continue
                index = ep.optString("title", "").toIntOrNull()
                    ?: Regex("""(\d+)""").find(ep.optString("title", ""))
                        ?.groupValues?.getOrNull(1)?.toIntOrNull()
                    ?: (i + 1)
                epTitle = t
            }
        }
        // 全集都是「原版/中文版/国语…」这种版本名 ⇒ 这是版本选择，不是集数。
        val versionOnly = versionHits >= 2 && numberedHits == 0
        val info = EpInfo(
            seasonTitle, index, epTitle, System.currentTimeMillis(), seasonId,
            typeName = result.optString("season_type_name", "")
                .ifBlank { result.optString("type_name", "") }
                .trim(),
            episodeCount = eps?.length() ?: 0,
            versionOnly = versionOnly,
        )
        synchronized(cache) { cache[epId] = info }
        Logger.i(TAG, "ep=$epId season=$seasonId ${seasonTitle} 第${index}集")
        return info
    }
}

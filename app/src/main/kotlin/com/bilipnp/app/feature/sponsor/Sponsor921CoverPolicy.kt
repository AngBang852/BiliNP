package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.BvConverter
import org.json.JSONObject

/** Only the two verified archives are accepted; unrelated nested videos are ignored. */
internal object Sponsor921CoverPolicy {
    private val paths = setOf("/x/v2/space", "/x/v2/space/archive/cursor", "/x/space/wbi/arc/search", "/x/space/arc/search")

    fun isSpacePath(path: String): Boolean = path in paths

    fun isSpaceHost(host: String?): Boolean = host == "api.bilibili.com" || host == "app.bilibili.com" || host == "space.bilibili.com"

    private val coverFile = Regex("/bfs/archive/([0-9a-f]{32,64})[.]")
    fun coverKey(url: String): String = coverFile.find(url)?.groupValues?.get(1).orEmpty()

    fun spaceCards(data: JSONObject): List<HomeFeedLabels.FeedCard> {
        val items = data.optJSONObject("archive")?.optJSONArray("item")
            ?: data.optJSONObject("list")?.optJSONArray("vlist")
            ?: data.optJSONArray("item") ?: return emptyList()
        val out = ArrayList<HomeFeedLabels.FeedCard>()
        for (i in 0 until minOf(items.length(), 100)) {
            val item = items.optJSONObject(i) ?: continue
            val title = item.optString("title").trim()
            val bvid = item.optString("bvid").takeIf(BvConverter::looksLikeBvid) ?: continue
            if (title.isNotEmpty()) out += HomeFeedLabels.FeedCard(bvid, title, coverKey(item.optString("cover")))
        }
        return out.distinct()
    }
}

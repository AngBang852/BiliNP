package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * **收藏集（典藏卡）抓取**（2026-11-11）。
 *
 * 接口来自 `h5/mall/digital-card` 的前端包 `digital-card-next`：
 * ```
 * GET /x/garb/v2/mall/home/recommend/list                      活动列表
 * GET /x/vas/dlc_act/lottery/detail/v2?act_id=<a>&lottery_id=<l> 卡面列表
 * ```
 * 解析规则见 [DigitalCardPolicy]；本对象只负责发请求（免登录、GET）。
 */
internal object DigitalCard {

    private const val TAG = "roam"
    private const val HOST = "https://api.bilibili.com"
    private const val TIMEOUT_MS = 15000

    private fun ua(conn: HttpURLConnection) {
        conn.connectTimeout = TIMEOUT_MS
        conn.readTimeout = TIMEOUT_MS
        conn.setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
        conn.setRequestProperty("Referer", "https://www.bilibili.com/")
    }

    private fun get(path: String): JSONObject? = runCatching {
        val conn = (URL(HOST + path).openConnection() as HttpURLConnection).apply {
            ua(this)
            // 2026-12-05：卡面动图的 animation_video_urls 在登录态下才可能给出
            // 已签名的 http 地址（未登录实测全是 null，只剩 upos:// 裸协议）。
            // 宿主进程里能拿到 B 站自己的 WebView Cookie，带上试一次；拿不到就照旧。
            val cookie = runCatching {
                android.webkit.CookieManager.getInstance().getCookie(HOST)
            }.getOrNull()
            if (!cookie.isNullOrBlank()) setRequestProperty("Cookie", cookie)
        }
        try {
            if (conn.responseCode !in 200..299) return null
            val body = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
            val obj = runCatching { JSONObject(body) }.getOrNull()
            if (obj == null || obj.optInt("code", -1) != 0) {
                Logger.w(TAG, "dcard $path code=${obj?.optInt("code", -1) ?: -1}")
                return null
            }
            obj
        } finally {
            conn.disconnect()
        }
    }.getOrNull()

    /**
     * 收藏集活动**一页结果**（游标分页）。
     *
     * @param items 本批活动
     * @param nextOffset 下一页游标（响应里的 `offset_info`）；空 = 没有更多了
     */
    data class ActsPage(
        val items: List<DigitalCardPolicy.Act>,
        val nextPage: Int,
        val nextOffset: String,
        val hasMore: Boolean,
    )

    /**
     * 收藏集活动（**pn + 游标双参数分页，全量**）。
     *
     * ★ 2026-11-11 用户：「收藏集不可能只有 20 个吧？」
     *   三处坑（都实测过）：
     *   1. `mall/home/recommend/list` 只有 20 条且 `has_more=0`（那是「推荐」位）；
     *   2. 分区接口只改 `pn` → 第 2 页之后开始**重复**（pn=2 与 pn=3 同一批 id）；
     *   3. 只带 `offset_info` 不推进 `pn` → 游标原地不动（`next` 恒等于传入值）。
     *   ⇒ **`pn` 与 `offset_info` 必须一起走**：pn 每页 +1，offset 用响应给的下一个。
     *
     * @param pages 这一次连拉几页
     * @param startPage 起始页码（1 起）
     * @param startOffset 起始游标（空 = 第一页）
     */
    fun acts(pages: Int = 5, startPage: Int = 1, startOffset: String = ""): ActsPage {
        val out = LinkedHashMap<Long, DigitalCardPolicy.Act>()
        var offset = startOffset
        var pn = startPage
        var hasMore = true
        var done = 0
        while (done < pages && hasMore) {
            done++
            val q = "/x/garb/v2/mall/partition/item/list?part_id=6&group_id=0&sort_type=0" +
                "&pn=$pn&ps=20&offset_info=" + URLEncoder.encode(offset, "UTF-8") +
                "&user_info=" + URLEncoder.encode("{}", "UTF-8")
            val obj = get(q) ?: break
            val data = obj.optJSONObject("data") ?: break
            val arr = data.optJSONArray("list") ?: break
            if (arr.length() == 0) break
            for (i in 0 until arr.length()) {
                val act = DigitalCardPolicy.actOf(arr.optJSONObject(i)) ?: continue
                out[act.actId] = act
            }
            val next = data.optString("offset_info")
            hasMore = data.optInt("has_more", 0) != 0
            pn++
            if (next.isBlank() || next == offset) break
            offset = next
            if (!hasMore) break
        }
        Logger.i(TAG, "dcard acts pages=$done got=${out.size} pn=$pn next=$offset more=$hasMore")
        return ActsPage(out.values.toList(), pn, offset, hasMore)
    }

    /**
     * 某个活动下的全部卡面（2026-12-05 改用 `lottery_home_detail`）。
     *
     * 旧实现走 `lottery/detail/v2`，`animation_video_urls` 恒为 `null`，
     * 动图只能拿到 `upos://` 裸协议（直链 403）。
     * 新接口 `lottery_home_detail` 的 `item_list[].card_info.video_list`
     * 是**服务端签好**的 mp4 地址，匿名可调、可直接播放。
     *
     * 拿不到（接口变更 / 老活动）时退回 `lottery/detail/v2`，至少还有静态卡面。
     */
    fun cards(act: DigitalCardPolicy.Act): List<DigitalCardPolicy.Card> {
        val name = act.name
        val videos = homeVideos(act)
        if (videos.isNotEmpty()) {
            val out = videos.map { v ->
                DigitalCardPolicy.Card(
                    name = v.name,
                    image = v.image,
                    scarcity = v.scarcity,
                    actName = name,
                    animation = v.playable,
                    firstFrame = v.image,
                    isVideo = true,
                )
            }
            Logger.i(TAG, "dcard act=" + act.actId + " homeVideos=" + out.size + " signed=" + out.count { it.animation.isNotBlank() })
            return out
        }
        val q = "?act_id=" + act.actId + "&lottery_id=" + act.lotteryId +
            "&user_info=" + URLEncoder.encode("{}", "UTF-8")
        val obj = get("/x/vas/dlc_act/lottery/detail/v2" + q) ?: return emptyList()
        val data = obj.optJSONObject("data")
        val list = DigitalCardPolicy.cardsOf(data, DigitalCardPolicy.actNameOf(data).ifBlank { name })
        Logger.i(TAG, "dcard act=" + act.actId + " fallback cards=" + list.size)
        return list
    }

    /**
     * `GET /x/vas/dlc_act/lottery_home_detail?act_id=&lottery_id=`
     *
     * 签名视频地址的来源。匿名可调（`mid=0&platform=html5`），`act_id` 必填。
     */
    fun homeVideos(act: DigitalCardPolicy.Act): List<DigitalCardPolicy.VideoCard> {
        if (act.actId <= 0L) return emptyList()
        val q = "?act_id=" + act.actId + "&lottery_id=" + act.lotteryId
        val obj = get("/x/vas/dlc_act/lottery_home_detail" + q) ?: return emptyList()
        val list = DigitalCardPolicy.videoCardsOf(obj.optJSONObject("data"))
        Logger.i(TAG, "dcard home_detail act=" + act.actId + " videos=" + list.size)
        return list
    }
}
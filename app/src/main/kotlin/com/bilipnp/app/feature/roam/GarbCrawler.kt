package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL

/**
 * 官方装扮抓取（2026-11-08 用户：「按爬装扮方向吧，这个肯定是能爬取的」）。
 *
 * 实测（免登录可用）：
 * ```
 * GET https://api.bilibili.com/x/garb/v2/mall/suit/detail?item_id=33346
 * → {"code":0,"data":{"item_id":33346,"name":"…","properties":{…}}}
 * ```
 * 这份响应就是主题仓库里那些 `个性装扮.json` 的来源，经
 * [ThemeLibrary.normalize] 包成 `{"user_equip": …}` 即可被宿主皮肤解析器吃。
 *
 * 列表/搜索类接口（`mall/item/list`、`v2/mall/suit/list`、`v2/mall/home`）本机实测全部不可用，
 * 所以入口是「按 item_id / 装扮链接抓」，支持一次贴多个。
 */
internal object GarbCrawler {

    private const val TAG = "roam.garb"
    private const val API = "https://api.bilibili.com/x/garb/v2/mall/suit/detail?item_id="
    private const val TIMEOUT_MS = 12000

    /** 从一段文本里抽 item_id：支持裸数字、`item_id=123`、`/detail/123`。 */
    fun extractIds(text: String): List<Long> {
        val out = LinkedHashSet<Long>()
        for (m in Regex("""item_id=(\d{2,12})""").findAll(text)) {
            m.groupValues[1].toLongOrNull()?.let { out.add(it) }
        }
        for (m in Regex("""/detail/(\d{2,12})""").findAll(text)) {
            m.groupValues[1].toLongOrNull()?.let { out.add(it) }
        }
        if (out.isEmpty()) {
            for (m in Regex("""\b(\d{2,12})\b""").findAll(text)) {
                m.groupValues[1].toLongOrNull()?.let { out.add(it) }
            }
        }
        return out.toList()
    }

    /** 抓一份装扮 JSON（失败返回 null，失败原因写进日志）。 */
    fun fetch(itemId: Long): String? = runCatching {
        val t0 = System.currentTimeMillis()
        val c = (URL(API + itemId).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
            setRequestProperty("Referer", "https://www.bilibili.com/")
            setRequestProperty("Accept", "application/json, text/plain, */*")
            setRequestProperty("Accept-Encoding", "identity")
        }
        val code = c.responseCode
        if (code !in 200..299) {
            // 2026-12-04 用户「很多都加载不出来」：以前这里静默 return null，
            // 日志里只剩 ok=false，看不出是 403 还是 412。把状态码打出来。
            Logger.w(TAG, "garb http=$code id=$itemId cost=" + (System.currentTimeMillis() - t0) + "ms")
            c.disconnect()
            return null
        }
        val body = ThemeRepo.decodeSmart(c.inputStream.use { it.readBytes() })
        c.disconnect()
        val obj = runCatching { org.json.JSONObject(body) }.getOrNull()
        if (obj == null || obj.optInt("code", -1) != 0) {
            Logger.w(TAG, "garb fetch code=" + (obj?.optInt("code", -1) ?: -1) +
                " msg=" + (obj?.optString("message") ?: "not-json") +
                " len=" + body.length + " head=" + body.take(60).replace('\n', ' '))
            return null
        }
        if (obj.optJSONObject("data") == null) {
            Logger.w(TAG, "garb no-data id=$itemId keys=" + obj.keys().asSequence().joinToString(","))
            return null
        }
        Logger.i(TAG, "garb ok id=$itemId len=${body.length} cost=" + (System.currentTimeMillis() - t0) + "ms")
        body
    }.onFailure {
        Logger.w(TAG, "garb exception id=$itemId " + it.javaClass.simpleName + ": " + it.message)
    }.getOrNull()

    /**
     * 批量抓取并入库。
     *
     * @return 成功的主题名（按抓取顺序）
     */
    fun crawl(ids: List<Long>, limit: Int = 20): List<String> {
        val names = ArrayList<String>()
        for (id in ids.take(limit)) {
            val body = fetch(id) ?: continue
            val name = ThemeLibrary.save(body, "item_$id") ?: continue
            names.add(name)
        }
        Logger.i(TAG, "garb crawled=" + names.size + "/" + ids.size)
        return names
    }

    /**
     * **在线抓取任意 item_id 并直接应用**（2026-11-09）。
     *
     * 这是「不知道的新皮肤」的解法：详情接口免登录，只要知道/猜到 item_id 就能拿，
     * 且响应里 `suit_items.skin[0].properties.package_url` 是完整主题 zip。
     * 不需要 skin.db 快照，也不需要 root。
     *
     * @return 给人看的结果
     */
    fun applyOnline(ctx: android.content.Context, itemId: Long): String {
        val body = fetch(itemId) ?: return "抓取失败：item_id=$itemId 不存在或接口不可达"
        val obj = runCatching { org.json.JSONObject(body) }.getOrNull()
            ?: return "抓取失败：响应不是 JSON"
        val data = obj.optJSONObject("data") ?: return "抓取失败：响应没有 data"
        val name = data.optString("name", "").ifEmpty { "item_$itemId" }
        val skin = data.optJSONObject("suit_items")
            ?.optJSONArray("skin")
            ?.optJSONObject(0)
        val props = skin?.optJSONObject("properties") ?: data.optJSONObject("properties")
        if (props == null) return "「$name」没有资源数据（可能是表情/卡片类，不是主题装扮）"
        Logger.i(TAG, "online: id=$itemId nameLen=" + name.length +
            " hasPkg=" + props.has("package_url"))
        // 先入库（这样「我的主题」里能看到），再应用
        ThemeLibrary.save(body, name)
        return ThemeApplyFeature.applyFromProps(ctx, itemId, name, props) { }
    }

    /**
     * 抓详情（供配套资源下载 / 存相册用）。返回完整 `data`。
     */
    fun fetchDetail(itemId: Long): org.json.JSONObject? {
        val body = fetch(itemId) ?: return null
        return runCatching { org.json.JSONObject(body).optJSONObject("data") }.getOrNull()
    }
}

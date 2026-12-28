package com.bilipnp.app.feature.music

import com.bilipnp.app.core.util.Logger
import android.webkit.CookieManager
import com.bilipnp.app.core.util.HttpText
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.net.HttpURLConnection
import java.net.URL

/**
 * B 站音乐接口（阻塞调用，必须在工作线程执行）。
 *
 * 链路全部走宿主进程内的 `CookieManager` 读 `.bilibili.com` cookie（2026-12-12 探针已验证），
 * 请求头带 `Referer: https://www.bilibili.com/` 与桌面 UA（音频流防盗链要求）。
 * 不打印 cookie / 音频 URL。
 */
internal object BiliMusicApi {

    private const val TAG = "BiliNP-Music"
    private const val API = "https://api.bilibili.com"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 13; Pixel 7) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Mobile Safari/537.36"
    // platform=pc 的 DASH 播放地址：CDN 只放行桌面 Chrome UA（移动 UA 403，2026-12-18 真机 curl 实测）
    private const val DESKTOP_UA =
        "Mozilla/5.0 (Windows NT 10.0; Win64; x64) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120.0.0.0 Safari/537.36"

    @Volatile
    private var appCtx: android.content.Context? = null

    fun init(ctx: android.content.Context) {
        if (appCtx == null) appCtx = ctx.applicationContext
    }

    /**
     * 宿主账号 Cookie（2026-12-18）：
     * `BiliAccounts.get(ctx).getAccountCookie()` 返回 `CookieInfo{cookies:[{name,value}]}`，
     * 这是 B 站 App 自己的登录态（WebView CookieManager 在部分机型/版本为空）。
     * 只拼 `name=value`，不打印内容。
     */
    private fun hostCookie(): String? = runCatching {
        val ctx = appCtx ?: return@runCatching null
        val cls = Class.forName("com.bilibili.lib.accounts.BiliAccounts", false, ctx.classLoader)
        val inst = cls.getMethod("get", android.content.Context::class.java).invoke(null, ctx)
            ?: return@runCatching null
        val info = cls.getMethod("getAccountCookie").invoke(inst) ?: return@runCatching null
        val list = info.javaClass.getField("cookies").get(info) as? List<*> ?: return@runCatching null
        val sb = StringBuilder()
        for (o in list) {
            if (o == null) continue
            val name = o.javaClass.getField("name").get(o) as? String ?: continue
            val value = o.javaClass.getField("value").get(o) as? String ?: continue
            if (name.isBlank()) continue
            if (sb.isNotEmpty()) sb.append("; ")
            sb.append(name).append('=').append(value)
        }
        sb.toString().ifBlank { null }
    }.getOrNull()

    /**
     * 合并两处 Cookie（按名字去重）：
     * - WebView CookieManager：buvid3 / b_nut / _uuid 等设备指纹（CDN 校验 URL 里的 buvid 参数会用到）；
     * - 宿主账号 Cookie：SESSDATA / bili_jct / DedeUserID 等登录态。
     * 只返回拼接串，不打印内容。
     */
    private fun mergedCookie(): String? {
        val map = LinkedHashMap<String, String>()
        fun add(str: String?) {
            if (str.isNullOrBlank()) return
            for (part in str.split(';')) {
                val p = part.trim()
                val i = p.indexOf('=')
                if (i <= 0) continue
                map[p.substring(0, i).trim()] = p.substring(i + 1).trim()
            }
        }
        add(runCatching { CookieManager.getInstance().getCookie("https://www.bilibili.com") }.getOrNull())
        add(hostCookie())
        return if (map.isEmpty()) null else map.entries.joinToString("; ") { "${it.key}=${it.value}" }
    }

    fun cookieNames(): List<String> =
        mergedCookie()?.split(';')?.map { it.trim().substringBefore('=') }?.filter { it.isNotBlank() } ?: emptyList()

    /**
     * 媒体流请求头（2026-12-18 真机实测）：
     * 播放地址是 platform=pc 的签名 URL，CDN 要求 **桌面 Chrome UA + Referer**，且**不带 Cookie**
     * （带宿主 Cookie 会 403）；移动端 UA / 自定义 UA 也会 403。
     */
    fun mediaHeaders(bvid: String): Map<String, String> = mapOf(
        "User-Agent" to DESKTOP_UA,
        "Referer" to "https://www.bilibili.com/",
    )

    fun headers(): Map<String, String> {
        val h = HashMap<String, String>()
        h["User-Agent"] = UA
        h["Referer"] = "https://www.bilibili.com/"
        h["Origin"] = "https://www.bilibili.com"
        mergedCookie()?.let { h["Cookie"] = it }
        return h
    }

    fun getText(url: String, extra: Map<String, String> = emptyMap()): String? {
        val h = HashMap<String, String>()
        // 只有 B 站自有域名才带账号 Cookie / Origin；按 host 精确判断，避免 URL 查询串伪造
        if (isBiliOwnedHost(url)) {
            h.putAll(headers())
        } else {
            h["User-Agent"] = UA
        }
        h.putAll(extra)
        return HttpText.getText(url, h, connectTimeoutMs = 8_000, readTimeoutMs = 12_000)
    }

    fun nav(): NavInfo? {
        val txt = getText("$API/x/web-interface/nav") ?: return null
        val n = BiliJson.parseNav(txt)
        Logger.d("music", "nav login=${n?.isLogin} mid=${n?.mid} len=${txt.length} cookieLen=${headers()["Cookie"]?.length ?: 0}")
        return n
    }

    fun favFolders(mid: Long): List<FavFolder> {
        val txt = getText("$API/x/v3/fav/folder/created/list-all?up_mid=$mid") ?: return emptyList()
        return BiliJson.parseFavFolders(txt)
    }

    /** 返回（本页曲目, 是否还有下一页）。 */
    fun favResources(mediaId: Long, page: Int, ps: Int = 20): Pair<List<MusicTrack>, Boolean> {
        val txt = getText(
            "$API/x/v3/fav/resource/list?media_id=$mediaId&pn=$page&ps=$ps&platform=web",
        ) ?: return emptyList<MusicTrack>() to false
        return BiliJson.parseFavResources(txt)
    }

    fun search(keyword: String, page: Int = 1, musicOnly: Boolean = false): List<MusicTrack> {
        val nav = nav() ?: return emptyList()
        val mixin = Wbi.mixinKey(nav.imgKey, nav.subKey)
        val params = LinkedHashMap<String, String>()
        params["search_type"] = "video"
        params["keyword"] = keyword
        params["page"] = page.toString()
        params["page_size"] = "20"
        if (musicOnly) params["tids"] = "3"
        val q = Wbi.sign(params, mixin)
        val txt = getText("$API/x/web-interface/wbi/search/type?$q") ?: return emptyList()
        return BiliJson.parseSearch(txt)
    }

    fun view(bvid: String): MusicTrack? {
        val txt = getText("$API/x/web-interface/view?bvid=$bvid") ?: return null
        return BiliJson.parseView(txt)
    }

    fun playUrl(bvid: String, cid: Long): PlayUrlResult? {
        val nav = nav() ?: return null
        val mixin = Wbi.mixinKey(nav.imgKey, nav.subKey)
        val params = LinkedHashMap<String, String>()
        params["bvid"] = bvid
        params["cid"] = cid.toString()
        params["fnval"] = "16"
        params["fnver"] = "0"
        params["fourk"] = "1"
        val q = Wbi.sign(params, mixin)
        val txt = getText("$API/x/player/wbi/playurl?$q") ?: return null
        return BiliJson.parsePlayUrl(txt)
    }

    /**
     * 字幕地址列表（2026-12-19 修复）：老接口 `x/player/v2` 与 **WBI 版 `x/player/wbi/v2`** 都查，合并去重。
     * 9.x 的新版 AI 字幕（TTML）只在 wbi 版里返回；老接口即使返回了旧字幕，也要继续查 WBI。
     */
    fun subtitleUrls(bvid: String, cid: Long): List<String> {
        val out = LinkedHashSet<String>()
        getText("$API/x/player/v2?bvid=$bvid&cid=$cid")?.let {
            val list = BiliJson.parseSubtitleEntries(it)
            Logger.d("music", "subtitle list v2 count ${list.size} langs ${list.joinToString("/") { p -> p.first }}")
            out.addAll(list.map { p -> p.second })
        }
        val nav = nav()
        if (nav != null) {
            val mixin = Wbi.mixinKey(nav.imgKey, nav.subKey)
            val params = LinkedHashMap<String, String>()
            params["bvid"] = bvid
            params["cid"] = cid.toString()
            val q = Wbi.sign(params, mixin)
            getText("$API/x/player/wbi/v2?$q")?.let {
                val list = BiliJson.parseSubtitleEntries(it)
                Logger.d("music", "subtitle list wbi count ${list.size} langs ${list.joinToString("/") { p -> p.first }}")
                out.addAll(list.map { p -> p.second })
            }
        }
        if (out.isEmpty()) Logger.d("music", "subtitle none bvid=$bvid cid=$cid")
        return out.toList()
    }

    fun subtitleJson(url: String): String? = getText(url)

    // ---------------------------------------------------------------- 收藏夹写操作（2026-12-19）

    private fun csrf(): String = runCatching {
        mergedCookie()?.split(';')?.map { it.trim() }
            ?.firstOrNull { it.startsWith("bili_jct=") }?.substringAfter('=').orEmpty()
    }.getOrDefault("")

    /**
     * 收藏夹「收藏/取消收藏」的通用接口（web 收藏弹窗用的就是它）：
     * `POST /x/v3/fav/resource/deal` + `rid`(aid) / `type=2` / `add_media_ids` / `del_media_ids` / `csrf`。
     * 比 batch/add、batch/del 更稳，两个操作走同一个口。
     */
    private fun favDeal(aid: Long, addIds: List<Long>, delIds: List<Long>): Pair<Boolean, String> {
        if (aid <= 0L) return false to "缺少 aid"
        val csrf = csrf()
        if (csrf.isBlank()) return false to "缺少 bili_jct，请在宿主重新登录"
        val txt = HttpText.postForm(
            "$API/x/v3/fav/resource/deal?csrf=$csrf&platform=web",
            mapOf(
                "rid" to aid.toString(),
                "type" to "2",
                "add_media_ids" to addIds.joinToString(","),
                "del_media_ids" to delIds.joinToString(","),
                "platform" to "web",
                "csrf" to csrf,
            ),
            headers() + mapOf("Referer" to "https://www.bilibili.com/video/av$aid"),
            connectTimeoutMs = 8_000,
            readTimeoutMs = 12_000,
        ) ?: return false to "网络请求失败"
        val root = runCatching { JSONObject(txt) }.getOrNull() ?: return false to "返回解析失败"
        val code = root.optInt("code", -1)
        val msg = root.optString("message").ifBlank { root.optString("msg") }
        Logger.d("music", "favDeal aid=$aid add=$addIds del=$delIds code=$code msg=$msg csrfLen=${csrf.length}")
        return (code == 0) to if (code == 0) "成功" else "code=$code ${msg.take(40)}"
    }

    /**
     * 把视频加入收藏夹；[folderId] 为目标收藏夹 id。
     *
     * 2026-12-19：加/删都失败过一次，先试 web 收藏弹窗的 `fav/resource/deal`，失败再退回
     * `batch/add`；csrf 同时放 query 与 body，Referer 指向该收藏夹/视频页，`resources` 用 `aid:2`；
     * 服务端 `code/message` 原样带回界面（-101 未登录 / -111 csrf 失效 / 11010 重复收藏）。
     */
    fun favAdd(folderId: Long, aids: List<Long>): Pair<Boolean, String> {
        if (folderId <= 0L) return false to "收藏夹 id 无效"
        if (aids.isEmpty()) return false to "没有可加入的稿件"
        // ① web 收藏弹窗接口
        aids.firstOrNull()?.let { aid ->
            val (ok, msg) = favDeal(aid, listOf(folderId), emptyList())
            if (ok) return true to "已加入"
            Logger.d("music", "favAdd deal failed($msg), fallback batch/add")
        }
        val csrf = csrf()
        if (csrf.isBlank()) return false to "缺少 bili_jct，请在宿主重新登录"
        val txt = HttpText.postForm(
            "$API/x/v3/fav/resource/batch/add?csrf=$csrf&platform=web",
            mapOf(
                "resources" to aids.joinToString(",") { "$it:2" },
                "platform" to "web",
                "csrf" to csrf,
            ),
            headers() + mapOf("Referer" to "https://www.bilibili.com/medialist/detail/ml$folderId"),
            connectTimeoutMs = 8_000,
            readTimeoutMs = 12_000,
        ) ?: return false to "网络请求失败"
        val root = runCatching { JSONObject(txt) }.getOrNull() ?: return false to "返回解析失败"
        val code = root.optInt("code", -1)
        val msg = root.optString("message").ifBlank { root.optString("msg") }
        Logger.d("music", "favAdd folder=$folderId n=${aids.size} code=$code msg=$msg csrfLen=${csrf.length}")
        return (code == 0) to if (code == 0) "已加入" else "失败 code=$code ${msg.take(40)}"
    }

    /** 从收藏夹移除视频。返回 (成功, 说明) —— 失败时把 code/message 带到界面上。 */
    fun favDel(folderId: Long, aids: List<Long>): Pair<Boolean, String> {
        if (folderId <= 0L) return false to "收藏夹 id 无效"
        if (aids.isEmpty()) return false to "这条没有稿件 id"
        // ① web 收藏弹窗接口（del_media_ids）
        aids.firstOrNull()?.let { aid ->
            val (ok, msg) = favDeal(aid, emptyList(), listOf(folderId))
            if (ok) return true to "已移除"
            Logger.d("music", "favDel deal failed($msg), fallback batch/del")
        }
        val csrf = csrf()
        if (csrf.isBlank()) return false to "缺少 bili_jct（未登录？）"
        val txt = HttpText.postForm(
            "$API/x/v3/fav/resource/batch/del?csrf=$csrf&platform=web",
            mapOf(
                "resources" to aids.joinToString(",") { "$it:2" },
                "media_id" to folderId.toString(),
                "platform" to "web",
                "csrf" to csrf,
            ),
            headers() + mapOf("Referer" to "https://www.bilibili.com/medialist/detail/ml$folderId"),
            connectTimeoutMs = 8_000,
            readTimeoutMs = 12_000,
        ) ?: return false to "网络请求失败"
        val root = runCatching { JSONObject(txt) }.getOrNull() ?: return false to "返回解析失败"
        val code = root.optInt("code", -1)
        val msg = root.optString("message").ifBlank { root.optString("msg") }
        Logger.d("music", "favDel folder=$folderId n=${aids.size} code=$code msg=$msg")
        return (code == 0) to if (code == 0) "已移除" else "失败 code=$code ${msg.take(40)}"
    }

    /** 拉封面/图片字节（上限 3MB）。 */
    fun fetchBytes(url: String, maxBytes: Int = 3 * 1024 * 1024): ByteArray? = runCatching {
        val u = URL(url)
        if (u.protocol != "http" && u.protocol != "https") return@runCatching null
        val conn = (u.openConnection() as HttpURLConnection).apply {
            connectTimeout = 8_000
            readTimeout = 12_000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        try {
            if (conn.responseCode != HttpURLConnection.HTTP_OK) return@runCatching null
            conn.inputStream.use { input ->
                val out = ByteArrayOutputStream()
                val buf = ByteArray(8192)
                while (true) {
                    val n = input.read(buf)
                    if (n < 0) break
                    out.write(buf, 0, n)
                    if (out.size() > maxBytes) return@runCatching null
                }
                out.toByteArray()
            }
        } finally {
            conn.disconnect()
        }
    }.onFailure { Logger.d("music", "fetchBytes failed ${it.javaClass.simpleName}") }.getOrNull()
}

/** JSON 解析（纯逻辑，JVM 单测守护）。 */
internal object BiliJson {

    private fun normalizeUrl(raw: String): String = when {
        raw.startsWith("//") -> "https:$raw"
        raw.startsWith("http://") -> "https://" + raw.removePrefix("http://")
        else -> raw
    }

    fun parseNav(json: String): NavInfo? = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching null
        val data = root.optJSONObject("data") ?: return@runCatching null
        val wbi = data.optJSONObject("wbi_img")
        val img = Wbi.keyFromUrl(wbi?.optString("img_url").orEmpty())
        val sub = Wbi.keyFromUrl(wbi?.optString("sub_url").orEmpty())
        NavInfo(
            // B 站 /x/web-interface/nav 的 isLogin 是布尔值（true/false），兼容旧数字写法
            isLogin = data.optBoolean("isLogin", false) || data.optInt("isLogin", 0) == 1,
            mid = data.optLong("mid", 0L),
            uname = data.optString("uname", ""),
            imgKey = img,
            subKey = sub,
        )
    }.getOrNull()

    fun parseFavFolders(json: String): List<FavFolder> = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching emptyList<FavFolder>()
        val arr = root.optJSONObject("data")?.optJSONArray("list") ?: return@runCatching emptyList<FavFolder>()
        val out = ArrayList<FavFolder>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            out.add(FavFolder(o.optLong("id"), o.optString("title"), o.optInt("media_count")))
        }
        out
    }.getOrDefault(emptyList())

    fun parseFavResources(json: String): Pair<List<MusicTrack>, Boolean> = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching emptyList<MusicTrack>() to false
        val data = root.optJSONObject("data") ?: return@runCatching emptyList<MusicTrack>() to false
        val arr = data.optJSONArray("medias") ?: return@runCatching emptyList<MusicTrack>() to false
        val out = ArrayList<MusicTrack>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            // 失效稿件（attr != 0）跳过
            if (o.optInt("attr", 0) != 0) continue
            val bvid = o.optString("bvid")
            if (bvid.isBlank()) continue
            out.add(
                MusicTrack(
                    bvid = bvid,
                    title = o.optString("title"),
                    artist = o.optJSONObject("upper")?.optString("name").orEmpty(),
                    cover = normalizeUrl(o.optString("cover")),
                    durationMs = o.optLong("duration", 0L) * 1000L,
                    aid = o.optLong("id", 0L),
                ),
            )
        }
        out to data.optBoolean("has_more", false)
    }.getOrDefault(emptyList<MusicTrack>() to false)

    fun parseSearch(json: String): List<MusicTrack> = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching emptyList<MusicTrack>()
        val arr = root.optJSONObject("data")?.optJSONArray("result") ?: return@runCatching emptyList<MusicTrack>()
        val out = ArrayList<MusicTrack>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val bvid = o.optString("bvid")
            if (bvid.isBlank()) continue
            out.add(
                MusicTrack(
                    bvid = bvid,
                    // 搜索结果标题带 <em class="keyword"> 高亮标签，这里就剥掉，别让它流到界面
                    title = TitleClean.clean(o.optString("title")),
                    artist = o.optString("author"),
                    cover = normalizeUrl(o.optString("pic")),
                    durationMs = parseDuration(o.optString("duration")),
                    aid = o.optLong("aid", 0L),
                ),
            )
        }
        out
    }.getOrDefault(emptyList())

    fun parseView(json: String): MusicTrack? = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching null
        val d = root.optJSONObject("data") ?: return@runCatching null
        val pages = d.optJSONArray("pages")
        val cid = d.optLong("cid", pages?.optJSONObject(0)?.optLong("cid", 0L) ?: 0L)
        MusicTrack(
            bvid = d.optString("bvid"),
            cid = cid,
            title = d.optString("title"),
            artist = d.optJSONObject("owner")?.optString("name").orEmpty(),
            cover = normalizeUrl(d.optString("pic")),
            durationMs = d.optLong("duration", 0L) * 1000L,
            aid = d.optLong("aid", 0L),
            desc = d.optString("desc"),
        )
    }.getOrNull()

    fun parsePlayUrl(json: String): PlayUrlResult? = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching null
        val d = root.optJSONObject("data") ?: return@runCatching null
        val dash = d.optJSONObject("dash") ?: return@runCatching null
        val arr = dash.optJSONArray("audio") ?: return@runCatching null
        val streams = ArrayList<AudioStream>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val url = normalizeUrl(o.optString("baseUrl").ifBlank { o.optString("base_url") })
            if (url.isBlank()) continue
            val backups = ArrayList<String>()
            val arr2 = o.optJSONArray("backupUrl") ?: o.optJSONArray("backup_url")
            if (arr2 != null) {
                for (j in 0 until arr2.length()) {
                    val b = normalizeUrl(arr2.optString(j))
                    if (b.isNotBlank() && b != url) backups.add(b)
                }
            }
            streams.add(AudioStream(url, o.optLong("bandwidth", 0L), o.optInt("id", 0), backups))
        }
        if (streams.isEmpty()) return@runCatching null
        PlayUrlResult(streams, dash.optLong("duration", 0L) * 1000L)
    }.getOrNull()

    /** 字幕列表（带语言说明，2026-12-28：诊断「B 站字幕拿错」用）：Pair(lanDoc, url)。 */
    fun parseSubtitleEntries(json: String): List<Pair<String, String>> = runCatching {
        val root = JSONObject(json)
        if (root.optInt("code", -1) != 0) return@runCatching emptyList<Pair<String, String>>()
        val arr = root.optJSONObject("data")?.optJSONObject("subtitle")
            ?.optJSONArray("subtitles") ?: return@runCatching emptyList<Pair<String, String>>()
        val out = ArrayList<Pair<String, String>>()
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            val u = normalizeUrl(o.optString("subtitle_url"))
            if (u.isNotBlank()) {
                out.add((o.optString("lan_doc").ifBlank { o.optString("lan") }) to u)
            }
        }
        out
    }.getOrDefault(emptyList())

    fun parseSubtitleUrls(json: String): List<String> = parseSubtitleEntries(json).map { it.second }

    /** "03:45" / "1:02:03" / "225"（秒）→ 毫秒。 */
    fun parseDuration(raw: String): Long {
        val s = raw.trim()
        if (s.isEmpty()) return 0L
        val parts = s.split(':')
        return when (parts.size) {
            1 -> (parts[0].toDoubleOrNull() ?: 0.0).toLong() * 1000L
            2 -> ((parts[0].toLongOrNull() ?: 0L) * 60L + (parts[1].toLongOrNull() ?: 0L)) * 1000L
            3 -> (((parts[0].toLongOrNull() ?: 0L) * 3600L) +
                ((parts[1].toLongOrNull() ?: 0L) * 60L) +
                (parts[2].toLongOrNull() ?: 0L)) * 1000L
            else -> 0L
        }
    }
}

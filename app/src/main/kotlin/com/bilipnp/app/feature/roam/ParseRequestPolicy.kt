package com.bilipnp.app.feature.roam

import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 批次8 · A 区剩余两项（「开启其它地区番剧/影剧搜索」）的**请求契约**（纯逻辑，可 JVM 单测）。
 *
 * ## 上游判据（逐行取证）
 * - 开关判定：`biliroaming\R0.java:2679`（`search_area_bangumi || search_area_movie` 才装钩）、
 *   `:2688/:2691` 钩 `searchAll` / `searchByType`。
 * - 区域映射表：`biliroaming\R0.java:30` 的 `q` 静态表（`type` int → `I0(area, label, 上游type串, kind)`）：
 *   `931→cn(陆影) / 364364→hk(港影) / 889464→tw(台影) / 114→th(泰) / 514→cn(陆) / 1919→hk(港) / 810→tw(台)`；
 *   kind `movie` 用上游 type 串 `"8"`，`bangumi` 用 `"7"`。
 * - URL 契约：`biliroaming\C0331p1.java:53-67`（`c(map, area, type)`）——
 *   th ⇒ `https://{th_server}/intl/gateway/v2/app/search/type` + 原参数 + `type` + `appkey=7d089525d3611b1c`
 *   + `build=1001310` + `mobi_app=bstar_a` + `platform=android` + `s_locale=zh_SG` + `c_locale=zh_SG`
 *   + `sim_code=52004` + `lang=hans`；
 *   其它区 ⇒ `https://{area}_server/x/v2/search/type` + 原参数 + `type` + `build=6400000` + `area={area}`。
 * - 响应改写：`:58/:63` 之后 `AbstractC0019ai.q0(body, "bstar://bangumi/season/", "https://bangumi.bilibili.com/anime/")`
 *   —— 把泰区返回的 `bstar://` 链接换成宿主认识的 https 链接（本模块保留这步，见 [rewriteLinks]）。
 * - 投递方式：`biliroaming\M0.java` case 8（`setResult(null)` + 自己起线程）、`N0.java:401-402`
 *   （`onNext(parseFrom(bytes))` + `onCompleted()`）—— 即**跳过宿主请求、由模块把结果喂给回调**。
 *
 * ## 7.4.0 落地口径（dexsql dataset-2 实证）
 * - 唯一调用方是 `SearchMossKtxKt;->suspendSearchByType/suspendSearchAll`，它调的是
 *   `SearchMoss;->searchByType(SearchByTypeRequest, MossResponseHandler)V`（void + 回调，11 opcodes）
 *   ⇒ 本模块钩**这个 void 变体**，不钩返回值变体（返回值变体在本包里没有调用方）。
 * - 响应 protobuf：`SearchByTypeResponse`（`$Builder` 有 `setPages(I)`/`setKeyword(String)`/
 *   `setTrackid(String)`/`addItems(Item)`）、`SearchAllResponse`；item 类型 `…search.v1.Item`。
 * - 分页：`Pagination` 只有 `getNext()String` / `getPageSize()I`，**没有页码** ⇒ 页码固定 `1`。
 */
internal object ParseRequestPolicy {

    const val SITE = 57

    const val SIG_SEARCH_BY_TYPE = "roam.search_area(SearchMoss.searchByType)"
    const val SIG_SEARCH_ALL = "roam.search_area(SearchMoss.searchAll)"
    val ALL_SIGS = arrayOf(SIG_SEARCH_BY_TYPE, SIG_SEARCH_ALL)

    const val TITLE = "其它地区搜索"
    const val SUMMARY = "按区把搜索请求改发到该区的解析服务器，结果由模块直接喂给宿主回调"

    const val KIND_BANGUMI = "bangumi"
    const val KIND_MOVIE = "movie"

    const val SEARCH_PATH_TH = "/intl/gateway/v2/app/search/type"
    const val SEARCH_PATH_DEFAULT = "/x/v2/search/type"

    const val TH_APPKEY = "7d089525d3611b1c"
    const val TH_BUILD = "1001310"
    const val TH_MOBI_APP = "bstar_a"
    const val TH_PLATFORM = "android"
    const val TH_S_LOCALE = "zh_SG"
    const val TH_C_LOCALE = "zh_SG"
    const val TH_SIM_CODE = "52004"
    const val TH_LANG = "hans"
    const val DEFAULT_BUILD = "6400000"

    const val DEFAULT_PN = "1"
    const val DEFAULT_PS = "20"

    /** 上游 `bstar://` 链接前缀与宿主认识的替换前缀（`C0331p1.java:58`）。 */
    const val BSTAR_PREFIX = "bstar://bangumi/season/"
    const val BSTAR_REPLACEMENT = "https://bangumi.bilibili.com/anime/"

    const val MAX_QUERY_LEN = 2_000

    /** 一个可搜索区域：`type` int → 区域码 + 人类标签 + 番剧/影剧分类。 */
    data class AreaType(val area: String, val label: String, val kind: String)

    /** 逐字抄自上游 `R0.java:30` 的 `q` 表。 */
    val TYPE_MAP: Map<Int, AreaType> = mapOf(
        931 to AreaType("cn", "陆(影)", KIND_MOVIE),
        364364 to AreaType("hk", "港(影)", KIND_MOVIE),
        889464 to AreaType("tw", "台(影)", KIND_MOVIE),
        114 to AreaType("th", "泰", KIND_BANGUMI),
        514 to AreaType("cn", "陆", KIND_BANGUMI),
        1919 to AreaType("hk", "港", KIND_BANGUMI),
        810 to AreaType("tw", "台", KIND_BANGUMI),
    )

    // ---- playurl：A 区「解锁番剧限制」/「解除版权番剧下载限速」的运行期半边 ----

    /** 泰区走 intl 网关，其它区走 pgc 老接口（`C0331p1.java:413-446`）。 */
    const val PLAYURL_PATH_TH = "/intl/gateway/v2/ogv/playurl"
    const val PLAYURL_PATH_DEFAULT = "/pgc/player/api/playurl"

    const val PARAM_AREA = "area"
    const val PARAM_ACCESS_KEY = "access_key"

    /** 从请求对象上最多抓多少个参数（防某个 builder 反射出几百个 getter）。 */
    const val MAX_PARAMS = 40

    /** `epId` → `ep_id`（[ProtoBridge.camelize] 的反函数）。 */
    fun snakeOf(name: String): String {
        if (name.isEmpty()) return ""
        val sb = StringBuilder(name.length + 4)
        for ((i, ch) in name.withIndex()) {
            if (ch.isUpperCase()) {
                if (i > 0) sb.append('_')
                sb.append(ch.lowercaseChar())
            } else {
                sb.append(ch)
            }
        }
        return sb.toString()
    }

    /**
     * 从请求对象上抓「零参 getter → snake_case 参数名」。
     *
     * 跳过派生 getter（`getXxxBytes` / `getXxxValue` / `getXxxList` / `getDefaultInstance`）与
     * 默认值（`0` / `false` / 空串）——上游是把请求参数原样转发给服务器的，缺省值不带也不影响。
     * 枚举 getter（返回类型既不是 String/Int/Long/Boolean）一律跳过。
     */
    fun paramsOf(request: Any?, maxParams: Int = MAX_PARAMS): List<Pair<String, String>> {
        request ?: return emptyList()
        val methods = runCatching {
            request.javaClass.methods.filter { m ->
                m.parameterCount == 0 && m.name.startsWith("get") && m.name.length > 3 &&
                    !m.name.endsWith("Bytes") && !m.name.endsWith("Value") && !m.name.endsWith("List") &&
                    m.name != "getDefaultInstance" && m.name != "getClass"
            }
        }.getOrDefault(emptyList())

        val out = ArrayList<Pair<String, String>>()
        for (m in methods) {
            if (out.size >= maxParams) break
            val key = snakeOf(m.name.removePrefix("get"))
            if (key.isEmpty() || key == "default_instance" || key == "class") continue
            val value = runCatching { m.invoke(request) }.getOrNull() ?: continue
            val text = when (value) {
                is Boolean -> if (value) "1" else continue
                is Int -> if (value == 0) continue else value.toString()
                is Long -> if (value == 0L) continue else value.toString()
                is String -> if (value.isEmpty()) continue else value
                else -> continue
            }
            out += key to text
        }
        return out
    }

    /**
     * 按区拼 playurl URL：`{server}{path}?{请求参数}&area={area}&access_key={key}`。
     *
     * `area` 决定路径与附加参数（泰区额外带 `appkey/build/mobi_app/platform`），
     * `access_key` 为空时不带（宿主自己会带 Cookie，但解析服务器只认参数）。
     */
    fun playUrl(
        server: String?,
        area: String,
        accessKey: String?,
        params: List<Pair<String, String>>,
    ): String? {
        val base = baseOf(server) ?: return null
        val path = if (area == "th") PLAYURL_PATH_TH else PLAYURL_PATH_DEFAULT
        val extras = ArrayList<Pair<String, String>>()
        extras += PARAM_AREA to area
        if (!accessKey.isNullOrEmpty()) extras += PARAM_ACCESS_KEY to accessKey
        if (area == "th") {
            extras += "appkey" to TH_APPKEY
            extras += "build" to TH_BUILD
            extras += "mobi_app" to TH_MOBI_APP
            extras += "platform" to TH_PLATFORM
        }
        val query = queryOf(params, extras) ?: return null
        return "$base$path?$query"
    }

    /**
     * 这次 playurl 请求要不要改发服务器。
     *
     * - 「解锁番剧限制」开着 ⇒ 一律接管（服务器会返回解锁后的地址）。
     * - 「解除版权番剧下载限速」开着**且这次请求是下载请求**（`PlayViewReq.getDownload()`）⇒ 接管。
     * - 两者都关、或该区没填服务器 ⇒ 不动（宿主请求原样发出）。
     */
    fun shouldRoute(
        mainFunc: Boolean,
        fixDownload: Boolean,
        isDownload: Boolean,
        server: String?,
    ): Boolean {
        if (!mainFunc && !(fixDownload && isDownload)) return false
        return baseOf(server) != null
    }

    /**
     * 老 REST playurl JSON（`data.dash.video[]` / `data.dash.audio[]`）→ 7.4.0 protobuf 的字段名形态
     * （`video_info.stream_list[].dash_video` + `video_info.dash_audio[]`）。
     *
     * 为什么需要：用户填的公共解析服务器大多说的是**老 REST** 形态，而 7.4.0 的宿主只吃
     * `PlayViewReply` protobuf。上游 BiliRoaming 在 JSON 年代有逐字段的生成代码（`Wf/Zf` 之类），
     * 字段号与类名在本包全变了，所以这里只做**结构搬移**，字段名对齐交给 [ProtoBridge] 反射。
     *
     * - 已经是新形态（含 `video_info`）⇒ 原样返回。
     * - 没有 `dash.video` 可用项 ⇒ 返回 null（调用方回退宿主结果，不猜）。
     */
    fun adaptPlayUrlJson(data: JSONObject?): JSONObject? {
        data ?: return null
        if (data.has("video_info")) return data
        val dash = data.optJSONObject("dash") ?: return null
        val videos = dash.optJSONArray("video") ?: return null
        if (videos.length() == 0) return null

        val streamList = JSONArray()
        for (i in 0 until videos.length()) {
            val video = videos.optJSONObject(i) ?: continue
            val dashVideo = mediaJson(video) ?: continue
            val stream = JSONObject()
            stream.put("dash_video", dashVideo)
            video.optJSONObject("dash_video")?.let { nested ->
                nested.optString("base_url").takeIf { it.isNotEmpty() }?.let { dashVideo.put("base_url", it) }
            }
            streamList.put(stream)
        }
        if (streamList.length() == 0) return null

        val videoInfo = JSONObject()
        videoInfo.put("stream_list", streamList)
        dash.optJSONArray("audio")?.let { audio ->
            val list = JSONArray()
            for (i in 0 until audio.length()) {
                val item = audio.optJSONObject(i) ?: continue
                mediaJson(item)?.let { list.put(it) }
            }
            if (list.length() > 0) videoInfo.put("dash_audio", list)
        }
        dash.optLong("duration").takeIf { it > 0L }?.let { videoInfo.put("duration", it) }
        if (dash.has("minBufferTime")) videoInfo.put("min_buffer_time", dash.optDouble("minBufferTime"))

        val out = JSONObject()
        out.put("video_info", videoInfo)
        return out
    }

    /** 一条媒体项：`baseUrl`/`backupUrl`（老 REST 的驼峰或下划线都认）+ 码率/编码/宽高/帧率。 */
    private fun mediaJson(item: JSONObject): JSONObject? {
        val base = item.optString("baseUrl").ifEmpty { item.optString("base_url") }
        if (base.isEmpty()) return null
        val out = JSONObject()
        out.put("base_url", base)
        val backups = item.optJSONArray("backupUrl") ?: item.optJSONArray("backup_url")
        if (backups != null && backups.length() > 0) out.put("backup_url", backups)
        copyLong(item, out, "bandwidth")
        copyLong(item, out, "codecid")
        copyLong(item, out, "id")
        copyLong(item, out, "width")
        copyLong(item, out, "height")
        copyString(item, out, "frameRate", "frame_rate")
        copyString(item, out, "mimeType", "mime_type")
        copyString(item, out, "codecs")
        return out
    }

    private fun copyLong(from: JSONObject, to: JSONObject, key: String) {
        if (from.has(key)) to.put(key, from.optLong(key))
    }

    private fun copyString(from: JSONObject, to: JSONObject, key: String, target: String = key) {
        val value = from.optString(key)
        if (value.isNotEmpty()) to.put(target, value)
    }

    fun areaTypeOf(type: Int): AreaType? = TYPE_MAP[type]

    /** 该 kind 是否被用户开关覆盖（番剧走 `search_area_bangumi`，影剧走 `search_area_movie`）。 */
    fun kindEnabled(kind: String?, bangumiOn: Boolean, movieOn: Boolean): Boolean = when (kind) {
        KIND_BANGUMI -> bangumiOn
        KIND_MOVIE -> movieOn
        else -> false
    }

    /**
     * 是否接管这次搜索：类型认识 + 对应开关开 + 该区填了服务器。
     * `hidden` 与上游一致作为前置条件（`R0.java:2656/2679`）。
     */
    fun shouldHandle(
        type: Int,
        bangumiOn: Boolean,
        movieOn: Boolean,
        hiddenOn: Boolean,
        server: String?,
    ): Boolean {
        val at = areaTypeOf(type) ?: return false
        if (!hiddenOn) return false
        if (!kindEnabled(at.kind, bangumiOn, movieOn)) return false
        return baseOf(server) != null
    }

    /**
     * 服务器规范化：接受 `https://host`、`http://host`、`host`、`host:port`，
     * 只保留 authority（丢掉 scheme/path/query/fragment）；空或含空白/非法字符返回 null。
     */
    fun baseOf(raw: String?): String? {
        val trimmed = raw?.trim().orEmpty()
        if (trimmed.isEmpty()) return null
        if (trimmed.any { it.isWhitespace() }) return null
        var rest = trimmed
        val schemeEnd = rest.indexOf("://")
        var scheme = "https"
        if (schemeEnd > 0) {
            scheme = rest.substring(0, schemeEnd).lowercase()
            if (scheme != "http" && scheme != "https") return null
            rest = rest.substring(schemeEnd + 3)
        }
        val cut = rest.indexOfFirst { it == '/' || it == '?' || it == '#' }
        if (cut >= 0) rest = rest.substring(0, cut)
        if (rest.isEmpty()) return null
        if (rest.any { it == ' ' || it == '@' || it == '\\' }) return null
        val host = rest.substringBefore(':')
        if (host.isEmpty() || !host.contains('.')) return null
        return "$scheme://$rest"
    }

    /** 按区、按分类拼搜索 URL；服务器为空或参数不合法返回 null。 */
    fun searchUrl(
        server: String?,
        area: String,
        upstreamType: String,
        params: List<Pair<String, String>>,
    ): String? {
        val base = baseOf(server) ?: return null
        val path = if (area == "th") SEARCH_PATH_TH else SEARCH_PATH_DEFAULT
        val extras = ArrayList<Pair<String, String>>()
        extras += "type" to upstreamType
        if (area == "th") {
            extras += "appkey" to TH_APPKEY
            extras += "build" to TH_BUILD
            extras += "mobi_app" to TH_MOBI_APP
            extras += "platform" to TH_PLATFORM
            extras += "s_locale" to TH_S_LOCALE
            extras += "c_locale" to TH_C_LOCALE
            extras += "sim_code" to TH_SIM_CODE
            extras += "lang" to TH_LANG
        } else {
            extras += "build" to DEFAULT_BUILD
            extras += "area" to area
        }
        val query = queryOf(params, extras) ?: return null
        return "$base$path?$query"
    }

    /** 原参数在前、附加参数在后，同名以附加参数为准（与上游 `Tj.z(map, 附加…)` 同序）。 */
    fun queryOf(
        params: List<Pair<String, String>>,
        extras: List<Pair<String, String>>,
    ): String? {
        val merged = LinkedHashMap<String, String>()
        for ((k, v) in params) if (k.isNotEmpty() && v.isNotEmpty()) merged[k] = v
        for ((k, v) in extras) if (k.isNotEmpty()) merged[k] = v
        if (merged.isEmpty()) return null
        val sb = StringBuilder()
        for ((k, v) in merged) {
            if (sb.isNotEmpty()) sb.append('&')
            sb.append(encode(k)).append('=').append(encode(v))
        }
        if (sb.length > MAX_QUERY_LEN) return null
        return sb.toString()
    }

    /** 上游 `type` 串：番剧 `"7"`、影剧 `"8"`（`R0.java:30` 的第三个字段）。 */
    fun upstreamTypeOf(kind: String?): String? = when (kind) {
        KIND_BANGUMI -> "7"
        KIND_MOVIE -> "8"
        else -> null
    }

    /**
     * 把泰区返回的 `bstar://bangumi/season/{id}` 换成宿主认识的
     * `https://bangumi.bilibili.com/anime/{id}`（`C0331p1.java:58`）。
     */
    fun rewriteLinks(body: String?): String? {
        body ?: return null
        if (!body.contains(BSTAR_PREFIX)) return body
        return body.replace(BSTAR_PREFIX, BSTAR_REPLACEMENT)
    }

    /** `page` 一律 1（7.4.0 的 `Pagination` 没有页码），`ps` 取请求里的页大小，缺失回落 20。 */
    fun pnOf(): String = DEFAULT_PN

    fun psOf(requestPageSize: Int?): String {
        val v = requestPageSize ?: return DEFAULT_PS
        return if (v in 1..100) v.toString() else DEFAULT_PS
    }

    fun describe(bangumiOn: Boolean, movieOn: Boolean, hiddenOn: Boolean, servers: Map<String, String?>): String {
        val kinds = ArrayList<String>()
        if (bangumiOn) kinds += "番剧"
        if (movieOn) kinds += "影剧"
        if (kinds.isEmpty()) return "未开启"
        if (!hiddenOn) return "已开（${kinds.joinToString("/")}），但「启用隐藏功能」关着 ⇒ 不生效"
        val areas = TYPE_MAP.values
            .filter { kindEnabled(it.kind, bangumiOn, movieOn) }
            .map { it.area }
            .distinct()
            .filter { !baseOf(servers[it]).isNullOrEmpty() }
        return if (areas.isEmpty()) {
            "已开（${kinds.joinToString("/")}），但没有可用的解析服务器"
        } else {
            "已开（${kinds.joinToString("/")}）· 可用区：${areas.joinToString("/")}"
        }
    }

    private fun encode(value: String): String =
        runCatching { URLEncoder.encode(value, "UTF-8") }.getOrDefault(value)
}

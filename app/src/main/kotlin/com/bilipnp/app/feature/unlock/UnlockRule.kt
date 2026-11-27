package com.bilipnp.app.feature.unlock

import org.json.JSONArray
import org.json.JSONObject

/**
 * 换源播放的**规则模型**（2026-11-05 重做「解锁番剧」，按 AnimeFlow 的规则格式来）。
 *
 * ## 为什么用这套格式
 *
 * 上一版是「用户填一个自建反代服务器，把 api.bilibili.com 的请求整体改写过去」—— 那套依赖
 * 有人真的在跑反代，用户手上没有就等于永远不生效。这一版改成**按标题去第三方源搜片**，
 * 规则用 JSON 描述，既能内置、也能远程更新、还能让用户自己加。
 *
 * 规则格式对齐 `openAnimeFlow/animeFlow-assets` 的 `plugins 目录里的 json`：
 * ```json
 * {
 *   "api": "2",                       // 1 = 纯 XPath（本版不支持，跳过）；2 = API 模式
 *   "name": "girigiri愛動漫",
 *   "baseUrl": "https://ani.girigirilove.com",
 *   "searchMode": "api", "chapterMode": "api",
 *   "searchApiConfig": {
 *     "request": { "method": "GET", "url": ".../api.php/Vod/get_list",
 *                  "query": { "vod_name": "{keyword}", "offset": "0", "limit": "24" } },
 *     "listPath": "$.info.rows[*]", "namePath": "$.vod_name", "sourcePath": "$.vod_id"
 *   },
 *   "chapterApiConfig": {
 *     "request": { "method": "GET", "url": ".../api.php/Vod/get_detail",
 *                  "query": { "vod_id": "{source}" } },
 *     "format": "delimited",
 *     "roadNamesPath": "$.info.vod_play_from",
 *     "roadEpisodesPath": "$.info.vod_play_url",
 *     "roadSeparator": "$$$", "episodeSeparator": "#", "fieldSeparator": "$"
 *   }
 * }
 * ```
 * 这套 JSON 同时兼容我们之前看的 6457 脚本（MacCMS 的 `ac=list` / `ac=detail`）——
 * 只要把 `request.url` 换成 `api.php/provide/vod/`、`query` 换成 `ac=list&wd={keyword}` 即可。
 */
internal data class UnlockRule(
    val name: String,
    val version: String,
    /** 规则 API 级别：1=XPath（本版跳过）、2=API 模式。 */
    val api: Int,
    val baseUrl: String,
    val search: UnlockRequest,
    val searchListPath: String,
    val searchNamePath: String,
    val searchSourcePath: String,
    val detail: UnlockRequest,
    val roadNamesPath: String,
    val roadEpisodesPath: String,
    val roadSeparator: String,
    val episodeSeparator: String,
    val fieldSeparator: String,
    /**
     * 这条规则是不是从**简化格式**（`{"name":…,"base":…}`，见 [UnlockRuleParser.macCmsRule]）来的。
     *
     * 为什么要区分（2026-11-06「解析线路」子页）：
     * 简化格式是「用户看得见的那份完整线路清单」——子页把整张表一次性写回去，
     * 所以它必须**整体替换**内置表（用户删掉的线路要真的不再用）。
     * 而老的全量 JSON（带 `searchApiConfig`）是「用户自己加几条」的增量语义，
     * 仍按「内置 + 用户」合并，不改变历史行为。
     */
    val fromLine: Boolean = false,

    /**
     * 这条线路支持的分类（2026-11-08）：逗号分隔的 `anime,movie,tv,variety` 子集。
     *
     * 空串 = 未标注 = **全部分类都支持**（保持旧行为，不影响已有内置表）。
     * 搜索时按当前内容类型过滤，避免拿番剧去问只收电影的站。
     */
    val types: String = "",
) {
    /** 只有 API 模式且四个必要字段齐全才可用。 */
    val usable: Boolean
        get() = api >= 2 &&
            search.url.isNotBlank() && searchListPath.isNotBlank() &&
            searchNamePath.isNotBlank() && searchSourcePath.isNotBlank() &&
            detail.url.isNotBlank() && roadEpisodesPath.isNotBlank()
}

/** 一次 HTTP 请求的描述（URL 模板 + 查询参数模板，`{keyword}` / `{source}` 占位）。 */
internal data class UnlockRequest(
    val url: String,
    val method: String = "GET",
    val query: Map<String, String> = emptyMap(),
    val headers: Map<String, String> = emptyMap(),
) {
    /** 把占位符换成实际值（query 值里也替换）。 */
    fun expand(keyword: String, source: String): Pair<String, Map<String, String>> {
        fun sub(s: String) = s.replace("{keyword}", keyword).replace("{source}", source)
        return sub(url) to query.mapValues { sub(it.value) }
    }
}

internal object UnlockRuleParser {

    /** 解析单条规则；不合法返回 null（调用方决定是否上报原因）。 */
    fun parse(obj: JSONObject): UnlockRule? {
        val name = obj.optString("name", "").trim().ifEmpty { return null }
        val api = obj.optString("api", "1").toIntOrNull() ?: 1
        val s = obj.optJSONObject("searchApiConfig")
        val c = obj.optJSONObject("chapterApiConfig")
        val version = obj.optString("version", "0")
        // ★ 2026-11-06「解析线路」子页：一条线路只让用户填「名称 + 接口地址」，
        //   所以简化格式 `{"name":"乐子","base":"https://x/api.php/provide/vod/"}` 必须能直接用。
        //   判定条件：没有 searchApiConfig，但有 base（兼容写成 baseUrl），且不是 XPath 老规则。
        //   这种对象按 MacCMS 的 `ac=list` / `ac=detail` 约定补全成一条完整规则，
        //   结构照抄 [com.bilipnp.app.feature.unlock.UnlockSources] 里的内置条目。
        if (s == null) {
            val base = obj.optString("base", "").trim()
                .ifEmpty { obj.optString("baseUrl", "").trim() }
            // 判定要收紧一点：`api=1` 是 XPath 老规则（本版不支持），它的 `baseUrl` 只是站点根，
            // 不能当成 MacCMS 接口补全 —— 否则会把「明确不可用」的规则变成可用（UnlockMatchTest 抓过）。
            // 只有「写了 base」或「明确 api>=2 却没给 searchApiConfig」才走补全。
            if (base.isNotEmpty() && (obj.has("base") || api >= 2)) {
                return macCmsRule(name, version, base, obj.optString("types", ""))
            }
        }
        val search = parseRequest(s?.optJSONObject("request"))
        val detail = parseRequest(c?.optJSONObject("request"))
        return UnlockRule(
            name = name,
            version = version,
            api = api,
            baseUrl = obj.optString("baseUrl", ""),
            search = search,
            searchListPath = s?.optString("listPath", "").orEmpty(),
            searchNamePath = s?.optString("namePath", "").orEmpty(),
            searchSourcePath = s?.optString("sourcePath", "").orEmpty(),
            detail = detail,
            roadNamesPath = c?.optString("roadNamesPath", "").orEmpty(),
            roadEpisodesPath = c?.optString("roadEpisodesPath", "").orEmpty(),
            roadSeparator = c?.optString("roadSeparator", "$$$").orEmpty().ifEmpty { "$$$" },
            episodeSeparator = c?.optString("episodeSeparator", "#").orEmpty().ifEmpty { "#" },
            fieldSeparator = c?.optString("fieldSeparator", "$").orEmpty().ifEmpty { "$" },
            types = obj.optString("types", ""),
        )
    }

    /**
     * 「名称 + 接口地址」→ 一条 MacCMS 规则（2026-11-06）。
     *
     * 字段取值全部照抄内置条目（`UnlockSources.BUILTIN_JSON` 的第一条）：
     * 搜索 `?ac=list&wd={keyword}`、详情 `?ac=detail&ids={source}`、
     * 列表 `$.list[*]`、片名 `$.vod_name`、id `$.vod_id`、
     * 播放地址 `$.list[0].vod_play_url`，分隔符 `$$$` / `#` / `$`。
     *
     * 这样用户只填一个地址就能用，不必懂 JSONPath；`fromLine = true` 表示它来自
     * 「解析线路」子页的完整清单（语义见 [UnlockRule.fromLine]）。
     */
    fun macCmsRule(name: String, version: String, base: String, types: String = ""): UnlockRule {
        val url = normalizeApiUrl(base)
        return UnlockRule(
            name = name.trim(),
            version = version,
            api = 2,
            baseUrl = base.trim(),
            search = UnlockRequest(
                url = url,
                method = "GET",
                query = linkedMapOf("ac" to "list", "wd" to "{keyword}"),
            ),
            searchListPath = "\$.list[*]",
            searchNamePath = "\$.vod_name",
            searchSourcePath = "\$.vod_id",
            detail = UnlockRequest(
                url = url,
                method = "GET",
                query = linkedMapOf("ac" to "detail", "ids" to "{source}"),
            ),
            roadNamesPath = "\$.list[0].vod_play_from",
            roadEpisodesPath = "\$.list[0].vod_play_url",
            roadSeparator = "$$$",
            episodeSeparator = "#",
            fieldSeparator = "\$",
            fromLine = true,
            types = types.trim(),
        )
    }

    /**
     * 把用户填的接口地址收敛成可直接请求的 MacCMS 基址。
     *
     * 三种常见填法都要能用：
     * - 完整接口 `https://x/api.php/provide/vod/`（原样保留）；
     * - 只填站点 `https://x` 或 `https://x/`（补 `/api.php/provide/vod/`）；
     * - 只填域名 `x.com`（补 `https://` 协议头）。
     *
     * 判据用 `provide/vod`：MacCMS 各家前缀不一样（`api.php` / `inc/apijson.php` / 无前缀），
     * 只有这一段是共同的，所以「已包含 provide/vod」= 用户填的是完整接口。
     */
    fun normalizeApiUrl(raw: String): String {
        var s = raw.trim()
        if (s.isEmpty()) return ""
        if (!s.startsWith("http://", true) && !s.startsWith("https://", true)) s = "https://$s"
        if (!s.endsWith("/")) s = "$s/"
        if (!s.contains("provide/vod")) s = s + "api.php/provide/vod/"
        return s
    }

    private fun parseRequest(o: JSONObject?): UnlockRequest {
        if (o == null) return UnlockRequest("")
        val q = LinkedHashMap<String, String>()
        o.optJSONObject("query")?.let { qo ->
            for (k in qo.keys()) q[k] = qo.optString(k, "")
        }
        val h = LinkedHashMap<String, String>()
        o.optJSONObject("headers")?.let { ho ->
            for (k in ho.keys()) h[k] = ho.optString(k, "")
        }
        return UnlockRequest(
            url = o.optString("url", ""),
            method = o.optString("method", "GET"),
            query = q,
            headers = h,
        )
    }

    /** 解析一段 JSON 数组（规则清单）。非数组或单对象都容错。 */
    fun parseList(text: String?): List<UnlockRule> {
        val raw = text?.trim().orEmpty()
        if (raw.isEmpty()) return emptyList()
        val arr = runCatching { JSONArray(raw) }.getOrNull()
            ?: runCatching { JSONArray().put(JSONObject(raw)) }.getOrNull()
            ?: return emptyList()
        val out = ArrayList<UnlockRule>(arr.length())
        for (i in 0 until arr.length()) {
            val o = arr.optJSONObject(i) ?: continue
            parse(o)?.let { out += it }
        }
        return out
    }
}

/**
 * 极简 JSONPath：只支持本规则用到的两种形态。
 * - `$.a.b[*]`  → 取数组
 * - `$.a.b`     → 取标量/对象
 *
 * 不支持过滤器、递归下降 —— 规则里也没用过。
 */
internal object TinyJsonPath {

    fun pickArray(root: Any?, path: String): List<Any?> = pick(root, path, asArray = true)

    fun pickValue(root: Any?, path: String): Any? = pick(root, path, asArray = false).firstOrNull()

    private fun pick(root: Any?, path: String, asArray: Boolean): List<Any?> {
        if (root == null) return emptyList()
        val clean = path.trim().removePrefix("$").removePrefix(".")
        if (clean.isEmpty()) return listOf(root)
        var cur: Any? = root
        for (rawSeg in clean.split('.')) {
            val seg = rawSeg.trim()
            if (seg.isEmpty()) continue
            // 支持三种写法：`list`、`list[0]`、`list[*]`
            val idxStart = seg.indexOf('[')
            val name = if (idxStart >= 0) seg.substring(0, idxStart) else seg
            val idxText = if (idxStart >= 0) seg.substring(idxStart + 1, seg.length - 1) else ""
            if (name.isNotEmpty()) {
                cur = when (val c = cur) {
                    is JSONObject -> c.opt(name)
                    is JSONArray -> c.opt(name.toIntOrNull() ?: 0)
                    else -> null
                } ?: return emptyList()
            }
            when {
                idxText == "*" -> {
                    val a = cur as? JSONArray ?: return if (asArray) listOf(cur) else emptyList()
                    return (0 until a.length()).map { a.opt(it) }
                }
                idxText.isNotEmpty() -> {
                    val i = idxText.toIntOrNull() ?: 0
                    cur = when (val c = cur) {
                        is JSONArray -> c.opt(i)
                        is JSONObject -> c.opt(idxText)
                        else -> null
                    } ?: return emptyList()
                }
            }
        }
        return listOf(cur)
    }
}

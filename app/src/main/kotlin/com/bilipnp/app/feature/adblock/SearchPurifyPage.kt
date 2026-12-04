package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject

/**
 * 搜索页两个独立开关的纯逻辑（2026-12-02 用户重排）：
 *
 * - 「移除bilibili热搜榜单」→ 清空 `/x/v2/search/square` 里 `type=="trending"` 区块的 `list`；
 * - 「移除搜索发现」→ 清空 `type=="recommend"` 区块的 `list`，并把
 *   `/x/v2/search/recommend`（猜你想搜）的 `data.list` 置空。
 *
 * 旧的「净化搜索页面」三选一（默认关键词 / 热搜 / 发现）已删除：不再动
 * `/x/v2/search/defaultwords`，也不再去掉 `recommend_reason` 小字。
 */
internal object SearchPurifyPage {

    internal const val PATH_RECOMMEND = "/x/v2/search/recommend"
    internal const val PATH_SQUARE = "/x/v2/search/square"

    enum class Action { NONE, RECOMMEND, SQUARE }

    /** 这条路径要执行哪一种净化。 */
    fun actionFor(path: String?, hideTrending: Boolean, hideDiscover: Boolean): Action {
        if (path == null || (!hideTrending && !hideDiscover)) return Action.NONE
        return when (path) {
            PATH_RECOMMEND -> if (hideDiscover) Action.RECOMMEND else Action.NONE
            PATH_SQUARE -> Action.SQUARE
            else -> Action.NONE
        }
    }

    /**
     * 改写响应体；**返回 null 表示「本次不动」**（调用方据此决定是否重建响应）。
     */
    fun rewriteBody(
        body: String?,
        path: String?,
        hideTrending: Boolean,
        hideDiscover: Boolean,
    ): String? = runCatching {
        val text = body ?: return null
        if (text.isEmpty()) return null
        when (actionFor(path, hideTrending, hideDiscover)) {
            Action.NONE -> return null

            Action.RECOMMEND -> JSONObject(text).apply {
                optJSONObject("data")?.put("list", JSONArray())
            }.toString()

            Action.SQUARE -> JSONObject(text).apply {
                optJSONArray("data")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val el = arr.optJSONObject(i) ?: continue
                        val type = el.optString("type")
                        val clear = (type == "trending" && hideTrending) ||
                            (type == "recommend" && hideDiscover)
                        if (clear) el.optJSONObject("data")?.put("list", JSONArray())
                    }
                }
            }.toString()
        }
    }.getOrNull()
}

/**
 * 两个开关的装钩层（okhttp 汇聚点，site 45）。
 *
 * 与 [SearchPurifyHost] 的分工：这里兜 okhttp/JSON 路径；Host 兜宿主数据面
 * （`x/v2/search/square` 解析器与 `SearchReferral#getList`）。
 */
internal object SearchPurifyPageFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE = 45

    private const val SIG = "adblock.search.hide_blocks(moss okhttp intercept json rewrite)"

    private const val OKHTTP_RESPONSE_BODY = "okhttp3.ResponseBody"

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            (Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_TRENDING) ||
                Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_DISCOVER))

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, "两个搜索净化开关都关或总闸关闭（未装钩）")
            return
        }
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        com.bilipnp.app.feature.compat.MossOkHttpBridge.add("adblock.search.hide_blocks") { result ->
            runCatching { rewrite(result, bodyCls) }.getOrNull()
        }
        val armed = com.bilipnp.app.feature.compat.MossOkHttpBridge.install(xp, cl)
        register(
            true, armed,
            if (armed) {
                "armed on OkHttpWrapper#get -> " +
                    "${SearchPurifyPage.PATH_RECOMMEND} / ${SearchPurifyPage.PATH_SQUARE}"
            } else {
                "OkHttpWrapper#get not found on host"
            },
        )
    }

    /**
     * 命中则**重建**响应；不需要动则返回 null（调用方下发原响应，body 未被碰过）。
     */
    private fun rewrite(original: Any, responseBodyCls: Class<*>?): Any? = runCatching {
        val bodyClass = responseBodyCls ?: return null
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        val path = CompatReflect.callMethod(url, "encodedPath") as? String
        val hideTrending = Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_TRENDING)
        val hideDiscover = Prefs.bool(Prefs.K_ADBLOCK_SEARCH_HIDE_DISCOVER)
        val action = SearchPurifyPage.actionFor(path, hideTrending, hideDiscover)
        if (action == SearchPurifyPage.Action.NONE) return null
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        // ★ 2026-12-04：留原始字节 —— 见 rebuild 的注释（重建失败不能下发空 body）。
        val rawBytes = CompatReflect.callMethod(body, "bytes") as? ByteArray
        val text = rawBytes?.toString(Charsets.UTF_8)
            ?: (CompatReflect.callMethod(body, "string") as? String)
            ?: return null
        // ---- 到这里 body 已被消费，后面必须重建 -------------------------------------
        val newText = SearchPurifyPage.rewriteBody(text, path, hideTrending, hideDiscover) ?: text
        val rebuilt = rebuild(original, bodyClass, mediaType, newText)
            ?: rawBytes?.let { rebuild(original, bodyClass, mediaType, it) }
            ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("adblock", "search hide blocks: rewrote body of $path (${newText.length} chars)")
        rebuilt
    }.getOrNull()

    /**
     * `newBuilder().body(ResponseBody.create(mediaType, payload)).removeHeader("Content-Length").build()`。
     *
     * ★ 2026-12-04：① 补 `removeHeader("Content-Encoding")`（原来漏了，`bytes()`/`string()`
     *   已解压，保留 gzip 头会让宿主对明文再解压一次）；② `payload` 收 `Any`，
     *   `String` 与 `ByteArray` 命中不同的 `create` 重载。
     */
    private fun rebuild(original: Any, bodyClass: Class<*>, mediaType: Any?, payload: Any): Any? {
        val replacement = CompatReflect.callStatic(bodyClass, "create", mediaType, payload) ?: return null
        val builder = CompatReflect.callMethod(original, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement)
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length")
        CompatReflect.callMethod(builder, "removeHeader", "Content-Encoding")
        return CompatReflect.callMethod(builder, "build")
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}

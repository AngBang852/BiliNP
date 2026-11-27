package com.bilipnp.app.feature.adblock

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.PlayerUniteFix
import io.github.libxposed.api.XposedInterface
import org.json.JSONArray
import org.json.JSONObject

/**
 * 菜单项「净化搜索页面」（上游 `Settings.PurifySearchTypes`，键 `purify_search_types`）的纯逻辑。
 *
 * 上游取值表（`_scratch_brx\biliroaming_setting_purify_search_types.xml` +
 * `host_arrays.xml` 的 `biliroaming_purify_search_type_entries/_values`）：
 * ```
 * 默认关键词 → words · 热搜 → trending · 发现 → recommend
 * ```
 *
 * 上游实现分散在 **4 个文件**（都在 `integrations\...\patches\` 下）：
 * | 文件 | 判据 | 行为 |
 * |---|---|---|
 * | `okhttp\hooks\SearchDefaultWords.kt` | `/x/v2/search/defaultwords` + 200 + `contains("words")` | `data = null` |
 * | `protobuf\hooks\SearchDefaultWords.kt` | `DefaultWordsReq` + `contains("words")` | `STOP_EXECUTION`（整包不返回） |
 * | `okhttp\hooks\SearchRecommend.kt` | `/x/v2/search/recommend` + 200 + **集合非空** | `contains("recommend")` → `data.list = []`；**总是**去掉每条元素的 `recommend_reason` |
 * | `okhttp\hooks\SearchSquare.kt` | `/x/v2/search/square` + 200 + **集合非空** | 每个 data 元素：`type=="trending"` 且勾了 trending → 清 `data.list`；`type=="recommend"` 且勾了 recommend → 清 `data.list`；`type=="recommend"` **总是**去掉元素里的 `recommend_reason` |
 *
 * ★ 两条容易看漏的语义：
 * 1. `SearchRecommend` / `SearchSquare` 的**门是「集合非空」**，不是「勾了对应项」——
 *    只要勾了任意一项，`recommend_reason` 就会被抹掉。
 * 2. `SearchSquare` 里 `trending` / `recommend` 是**数据里元素的 type 字段**，
 *    与 `purify_search_types` 的取值同名但含义不同（一个是响应里的区块类型，一个是用户勾选）。
 *
 * 判定方式**刻意偏离**上游：上游用 `url.contains(片段)`，本模块用 `encodedPath == 全路径`
 * （与 [DmFeedbackFeature] 同一条纪律，更严，避免被同形路径误伤）。
 *
 * 本对象只做纯计算与 JSON 改写，便于单测（见 `SearchPurifyPageTest`）。
 */
internal object SearchPurifyPage {

    internal const val TOKEN_WORDS = "words"
    internal const val TOKEN_TRENDING = "trending"
    internal const val TOKEN_RECOMMEND = "recommend"

    /** 3 组「中文名 → 取值」，顺序与上游数组一致。 */
    val TYPES: List<Pair<String, String>> = listOf(
        "默认关键词" to TOKEN_WORDS,
        "热搜" to TOKEN_TRENDING,
        "发现" to TOKEN_RECOMMEND,
    )

    internal const val PATH_DEFAULT_WORDS = "/x/v2/search/defaultwords"
    internal const val PATH_RECOMMEND = "/x/v2/search/recommend"
    internal const val PATH_SQUARE = "/x/v2/search/square"

    /** 这条路径要执行哪一种净化。 */
    enum class Action { NONE, DEFAULT_WORDS, RECOMMEND, SQUARE }

    /**
     * 纯函数：这条路径要做哪种净化（抽出来便于单测）。
     *
     * 与上游一致的两点：`defaultwords` 需要**勾了 `words`** 才动；另两条只要**集合非空**就动。
     */
    fun actionFor(path: String?, types: Set<String>): Action {
        if (path == null || types.isEmpty()) return Action.NONE
        return when (path) {
            PATH_DEFAULT_WORDS -> if (types.contains(TOKEN_WORDS)) Action.DEFAULT_WORDS else Action.NONE
            PATH_RECOMMEND -> Action.RECOMMEND
            PATH_SQUARE -> Action.SQUARE
            else -> Action.NONE
        }
    }

    /** 取值 → 中文名。 */
    fun labelOf(token: String): String =
        TYPES.firstOrNull { it.second == token }?.first ?: token

    /** 人类可读的当前配置摘要。 */
    fun summary(types: Set<String>): String =
        if (types.isEmpty()) "未选择（不干预搜索页）"
        else types.joinToString("、") { labelOf(it) }

    /**
     * 改写响应体；**返回 null 表示「本次不动」**（调用方据此决定是否重建响应）。
     *
     * 逐条对齐上表；任何 JSON 异常都由调用方兜住（这里只做 `runCatching` 返回 null）。
     */
    fun rewriteBody(body: String?, path: String?, types: Set<String>): String? = runCatching {
        val text = body ?: return null
        if (text.isEmpty()) return null
        when (actionFor(path, types)) {
            Action.NONE -> return null

            Action.DEFAULT_WORDS -> JSONObject(text).apply {
                put("data", JSONObject.NULL)
            }.toString()

            Action.RECOMMEND -> JSONObject(text).apply {
                optJSONObject("data")?.let { data ->
                    if (types.contains(TOKEN_RECOMMEND)) data.put("list", JSONArray())
                    data.optJSONArray("list")?.let { list ->
                        for (i in 0 until list.length()) {
                            list.optJSONObject(i)?.remove("recommend_reason")
                        }
                    }
                }
            }.toString()

            Action.SQUARE -> JSONObject(text).apply {
                optJSONArray("data")?.let { arr ->
                    for (i in 0 until arr.length()) {
                        val el = arr.optJSONObject(i) ?: continue
                        val type = el.optString("type")
                        val blockList = (type == "trending" && types.contains(TOKEN_TRENDING)) ||
                            (type == "recommend" && types.contains(TOKEN_RECOMMEND))
                        if (blockList) el.optJSONObject("data")?.put("list", JSONArray())
                        if (type == "recommend") {
                            el.optJSONObject("data")?.optJSONArray("list")?.let { list ->
                                for (j in 0 until list.length()) {
                                    list.optJSONObject(j)?.remove("recommend_reason")
                                }
                            }
                        }
                    }
                }
            }.toString()
        }
    }.getOrNull()
}

/**
 * 「净化搜索页面」的装钩层。
 *
 * LSPosed 侧挂在 [PlayerUniteFix.OKHTTP_INTERCEPTOR]（`com.bilibili.lib.moss.util.a#intercept`），
 * 与 [DmFeedbackFeature] 同一个汇聚点、**不同 id**（site 45），HookRegistry 不判重。
 *
 * 与 [DmFeedbackFeature] 的关键差别：那边是**换固定体**（不用读原体），这边是**改写原体**，
 * 必须先把原体读出来。因此这里把顺序写死：
 * 1. `actionFor` 判断**不需要动的路径，一眼不看 body**（零开销、零风险）；
 * 2. 只有确实要动时才 `body.string()`（会消费原流）；
 * 3. 一旦消费过，**必定重建响应**（哪怕改写结果与原文一样）—— 否则会把「已读空的 body」
 *    原样下发给宿主，那是比不净化更糟的故障。
 */
internal object SearchPurifyPageFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE = 45

    private const val SIG = "adblock.search.purify_types(moss okhttp intercept json rewrite)"

    private const val OKHTTP_RESPONSE_BODY = "okhttp3.ResponseBody"

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES).isNotEmpty()

    internal fun summary(): String =
        "净化搜索页面：" + SearchPurifyPage.summary(Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES))

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, "adblock.search.purify_types 为空或总闸关闭（未装钩）")
            return
        }
        // 9.20.0：旧 moss interceptor 包整体消失，改走 OkHttpWrapper#get() 共享汇聚点。
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        com.bilipnp.app.feature.compat.MossOkHttpBridge.add("adblock.search.purify_types") { result ->
            runCatching { rewrite(result, bodyCls) }.getOrNull()
        }
        val armed = com.bilipnp.app.feature.compat.MossOkHttpBridge.install(xp, cl)
        register(
            true, armed,
            if (armed) {
                "armed on OkHttpWrapper#get -> " +
                    "${SearchPurifyPage.PATH_DEFAULT_WORDS} / ${SearchPurifyPage.PATH_RECOMMEND} / ${SearchPurifyPage.PATH_SQUARE}"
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
        val types = Prefs.tokenSet(Prefs.K_ADBLOCK_SEARCH_PURIFY_TYPES)
        val action = SearchPurifyPage.actionFor(path, types)
        if (action == SearchPurifyPage.Action.NONE) return null
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        val text = CompatReflect.callMethod(body, "string") as? String ?: return null
        // ---- 到这里 body 已被消费，后面必须重建 -------------------------------------
        val newText = SearchPurifyPage.rewriteBody(text, path, types) ?: text
        val rebuilt = rebuild(original, bodyClass, mediaType, newText) ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("adblock", "search purify page: rewrote body of $path (${newText.length} chars)")
        rebuilt
    }.getOrNull()

    /** `newBuilder().body(ResponseBody.create(mediaType, text)).removeHeader("Content-Length").build()`。 */
    private fun rebuild(original: Any, bodyClass: Class<*>, mediaType: Any?, text: String): Any? {
        val replacement = CompatReflect.callStatic(bodyClass, "create", mediaType, text) ?: return null
        val builder = CompatReflect.callMethod(original, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement)
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length")
        return CompatReflect.callMethod(builder, "build")
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}

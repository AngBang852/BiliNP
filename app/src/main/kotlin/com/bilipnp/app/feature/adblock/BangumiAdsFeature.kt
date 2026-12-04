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
 * 菜单项「屏蔽番剧页面广告」（上游 `Settings.BlockBangumiPageAds`，键 `block_bangumi_page_ads`）的纯逻辑。
 *
 * 上游实现**只有 okhttp 一处**：`_scratch_brx\brx_src\integrations\app\src\main\java\
 * app\revanced\bilibili\patches\okhttp\hooks\BangumiMaterial.kt`（35 行）：
 * ```
 * shouldHook = BlockBangumiPageAds() &&
 *     (url.contains("/pgc/activity/deliver/material/receive") ||
 *      url.contains("/pgc/activity/deliver/material/receive-activity")) && status.isOk
 * hook: code == 0 时 data := {"container": []}，若原响应里有 data.watch_count_down_cfg 则一并保留
 * ```
 *
 * ★ 两条要点：
 * 1. `"/pgc/activity/deliver/material/receive-activity".contains("…/material/receive")` 为真
 *    ⇒ **一条 `contains` 即可覆盖上游 OR 的两个分支**，不必逐个列。
 * 2. `code != 0` 时上游原样返回 ⇒ 本对象返回 null（调用方下发原响应）。
 *
 * 判定方式**刻意偏离**上游：上游用 `url.contains(片段)`，本模块用 `encodedPath.contains(片段)`
 * ——这是**路径级**子串（上游是**整条 URL 含 query** 子串）。上游那句 OR 里的两个片段都只出现在
 * 路径上，所以收窄到路径既等价、又不会被 query 里恰好出现的同名字符串误伤。
 *
 * 本对象只做纯计算与 JSON 改写，便于单测（见 `BangumiAdsPageTest`）。
 */
internal object BangumiAdsPage {

    /** 上游两条 OR 片段的公共前缀（`receive-activity` 包含它）。 */
    internal const val PATH_FRAGMENT = "/pgc/activity/deliver/material/receive"

    /** 需要保留的倒计时配置字段（上游逐字）。 */
    internal const val WATCH_COUNT_DOWN_CFG = "watch_count_down_cfg"

    internal fun isTarget(path: String?): Boolean =
        path != null && path.contains(PATH_FRAGMENT)

    /**
     * 命中且 `code == 0` 则**重建**响应体；不需要动则返回 null。
     *
     * 输出与上游逐字对齐：`{"code":0,"message":"success","data":{"container":[…保留的 cfg…]}}`。
     */
    internal fun rewriteBody(body: String?): String? = runCatching {
        val json = JSONObject(body ?: return null)
        if (json.optInt("code", -1) != 0) return null
        val newData = JSONObject().apply { put("container", JSONArray()) }
        json.optJSONObject("data")
            ?.optJSONObject(WATCH_COUNT_DOWN_CFG)
            ?.let { newData.put(WATCH_COUNT_DOWN_CFG, it) }
        JSONObject().apply {
            put("code", 0)
            put("message", "success")
            put("data", newData)
        }.toString()
    }.getOrNull()
}

/**
 * 装钩层：挂在 [PlayerUniteFix.OKHTTP_INTERCEPTOR]（`com.bilibili.lib.moss.util.a#intercept`），
 * 与 [DmFeedbackFeature] / [SearchPurifyPageFeature] 同一个汇聚点、**不同 id**（site 46），
 * HookRegistry 不判重。
 *
 * 顺序纪律与 [SearchPurifyPageFeature] 一致：
 * 1. 先判路径 —— 不需要动就 `return null`，**一眼不看 body**（零开销、零风险）；
 * 2. 只有确实要动时才 `body.string()`（会消费原流）；
 * 3. 一旦消费过必定重建响应，绝不把读空的 body 下发给宿主。
 */
internal object BangumiAdsFeature {

    private const val F = HookRegistry.FEATURE_ADBLOCK

    private const val SITE = 46

    private const val SIG = "adblock.block_bangumi_ads(moss okhttp intercept json rewrite)"

    private const val OKHTTP_RESPONSE_BODY = "okhttp3.ResponseBody"

    internal fun enabled(): Boolean =
        Prefs.bool(Prefs.K_MASTER) &&
            Prefs.bool(Prefs.K_FEAT_ADBLOCK) &&
            Prefs.bool(Prefs.K_ADBLOCK_BLOCK_BANGUMI_ADS)

    internal fun summary(): String = "清空番剧页面活动投放（保留倒计时配置）"

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        if (!enabled()) {
            register(false, false, "adblock.block_bangumi_ads=false 或总闸关闭（未装钩）")
            return
        }
        // 9.20.0：旧 moss interceptor 包整体消失，改走 OkHttpWrapper#get() 共享汇聚点。
        val bodyCls = runCatching { Class.forName(OKHTTP_RESPONSE_BODY, false, cl) }.getOrNull()
        com.bilipnp.app.feature.compat.MossOkHttpBridge.add("adblock.block_bangumi_ads") { result ->
            runCatching { rewrite(result, bodyCls) }.getOrNull()
        }
        val armed = com.bilipnp.app.feature.compat.MossOkHttpBridge.install(xp, cl)
        register(
            true, armed,
            if (armed) {
                "armed on OkHttpWrapper#get -> ${BangumiAdsPage.PATH_FRAGMENT}*"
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
        if (!BangumiAdsPage.isTarget(path)) return null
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
        val newText = BangumiAdsPage.rewriteBody(text) ?: text
        val rebuilt = rebuild(original, bodyClass, mediaType, newText)
            ?: rawBytes?.let { rebuild(original, bodyClass, mediaType, it) }
            ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        Logger.i("adblock", "bangumi ads: cleared material of $path")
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

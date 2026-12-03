package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.MossOkHttpBridge
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import kotlin.math.abs

/**
 * 「默认原画」（直播）装钩层（批次21）。
 *
 * 两条动作挂在同一个宿主钩面上（`com.bilibili.lib.moss.util.a#intercept`）：
 * 1. **请求侧**：取流 URL 的 `qn` 缺失/为 `0` 时，用宿主自己的签名能力重新签一份带 `qn=10000` 的 query；
 * 2. **响应侧**：`code == 0` 时对每条 `format.codec` 只留「最优」那一条。
 *
 * 签名来源见 [AppSigner]（反射宿主 `LibBili#signQuery`），本模块**不携带任何 appkey/appsec**。
 * 签名失败 ⇒ 该次请求原样放行（不递未签名 URL）；整项装钩失败 ⇒ 记 MISSED 并写明原因。
 */
internal object LiveRoomQnFeature {

    private const val F = HookRegistry.FEATURE_ROAM

    private const val TAG = "live qn"

    /** 最近一次签名失败的原因（只用于状态行，便于真机核验时一眼看出是「签名不通」还是「开关没开」）。 */
    @Volatile
    private var signNote: String = ""

    /** 诊断用：记录见过的 /xlive/ 请求路径（一次性打日志，确认 9.21 的实际接口）。 */
    private val qnSeen = java.util.concurrent.ConcurrentHashMap.newKeySet<String>()

    internal fun enabled(): Boolean = RoamFeature.enabled() && Prefs.bool(LiveRoomQnPolicy.KEY)

    internal fun install(xp: XposedInterface, cl: ClassLoader) {
        val on = true // 常装钩；开关在 transformUrl/rewrite 里现查，改菜单免重启
        var outcome = OkHttpJsonRewrite.armTransform(
            xp = xp,
            cl = cl,
            feature = F,
            site = LiveRoomQnPolicy.SITE,
            sig = LiveRoomQnPolicy.SIG,
            on = on,
            path = LiveRoomQnPolicy.API_PATH,
            tag = TAG,
            isTargetUrl = { LiveRoomQnPolicy.isRoomPlayInfo(it) },
            transformUrl = { url -> resign(cl, url) },
            rewrite = { url, text -> filterBestCodec(url, text) },
        )
        // 9.21：旧 moss interceptor 消失（site111 MISSED），改走 RuntimeHelper#getOkhttpWrapper 的桥，
        // 在请求侧把 `getRoomPlayInfo` 的 qn 重签成 10000（2026-12-03 默认原画未生效的根因）。
        if (!outcome.armed && enabled()) {
            val bridge = runCatching { MossOkHttpBridge.install(xp, cl) }.getOrDefault(false)
            if (bridge) {
                MossOkHttpBridge.addRequest("live_qn") { request ->
                    val url = com.bilipnp.app.feature.compat.CompatReflect
                        .callMethod(request, "url")?.toString()
                    if (url != null && url.contains("/xlive/") && qnSeen.add(url.substringBefore('?'))) {
                        Logger.i("roam", "$TAG: xlive url=${url.substringBefore('?').takeLast(90)}")
                    }
                    if (url == null || !LiveRoomQnPolicy.isRoomPlayInfo(url)) return@addRequest null
                    val newUrl = resign(cl, url) ?: return@addRequest null
                    Logger.i("roam", "$TAG: request qn raised via moss bridge")
                    val builder = com.bilipnp.app.feature.compat.CompatReflect.callMethod(request, "newBuilder")
                    val withUrl = com.bilipnp.app.feature.compat.CompatReflect.callMethod(builder, "url", newUrl)
                    com.bilipnp.app.feature.compat.CompatReflect.callMethod(withUrl, "build")
                }
                MossOkHttpBridge.add("live_qn_codec") { response ->
                    OkHttpJsonRewrite.rewriteResponseWithUrl(
                        response, cl,
                        { url -> LiveRoomQnPolicy.isRoomPlayInfo(url) },
                        { url, text -> filterBestCodec(url, text) },
                        TAG,
                    )
                }
                outcome = OkHttpJsonRewrite.Outcome(
                    resolved = true,
                    armed = true,
                    reason = "armed on moss RuntimeHelper#getOkhttpWrapper -> ${LiveRoomQnPolicy.API_PATH} resign qn=10000",
                )
            }
        }
        val ok = HookRegistry.register(
            F,
            LiveRoomQnPolicy.SITE,
            LiveRoomQnPolicy.SIG,
            outcome.resolved,
            outcome.armed,
            if (outcome.armed) {
                "${outcome.reason}；签名=${AppSigner.appKey(cl)?.let { "appkey 可见" } ?: "appkey 不可见（走 LibBili#signQuery）"}"
            } else {
                "${outcome.reason}；签名失败记录=${signNote.ifEmpty { "none" }}"
            },
        )
        val state = when {
            !ok -> "DUP"
            outcome.armed -> "ARMED"
            else -> "MISSED"
        }
        Logger.i(
            "roam",
            "live_qn batch21: ${LiveRoomQnPolicy.SITE}=$state  " +
                "[site111 ${LiveRoomQnPolicy.API_PATH} resign qn=${LiveRoomQnPolicy.TARGET_QN} + best codec]" +
                if (signNote.isEmpty()) "" else "  signNote=$signNote",
        )
        Logger.i("roam", HookRegistry.report())
    }

    /** 重新签名：只在 `qn` 缺失/为 0 时动手；返回 null 表示「不动这条请求」。 */
    private fun resign(cl: ClassLoader, url: String): String? {
        if (!enabled()) return null
        val rawQuery = LiveRoomQnPolicy.queryOf(url)
        val currentQn = LiveRoomQnPolicy.paramOrNull(rawQuery, LiveRoomQnPolicy.PARAM_QN)
        if (!LiveRoomQnPolicy.needsRaise(currentQn)) return null
        val params = LiveRoomQnPolicy.resignParams(rawQuery)
        val signed = AppSigner.sign(cl, params)
        val query = signed.query
        if (query == null) {
            signNote = signed.reason
            Logger.w("roam", "$TAG: sign failed: ${signed.reason}")
            return null
        }
        signNote = ""
        return LiveRoomQnPolicy.signedUrl(url, query)
    }

    /**
     * 响应侧：每条 `format.codec` 只留最优一条。
     *
     * 结构固定为 `data.playurl_info.playurl.stream[].format[].codec[]`（与上游同一路径）。
     * 任何一层缺失 ⇒ 返回 null（不改写），绝不把宿主 JSON 写坏。
     */
    private fun filterBestCodec(url: String?, text: String?): String? {
        if (!enabled()) return null
        val raw = text ?: return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if (root.optInt("code") != 0) return null
        val requestQn = LiveRoomQnPolicy
            .paramOrNull(LiveRoomQnPolicy.queryOf(url ?: ""), LiveRoomQnPolicy.PARAM_QN)
            ?.toIntOrNull() ?: return null
        val streams = root.optJSONObject("data")
            ?.optJSONObject("playurl_info")
            ?.optJSONObject("playurl")
            ?.optJSONArray("stream") ?: return null
        var changed = 0
        for (i in 0 until streams.length()) {
            val formats = streams.optJSONObject(i)?.optJSONArray("format") ?: continue
            for (j in 0 until formats.length()) {
                val codecs = formats.optJSONObject(j)?.optJSONArray("codec") ?: continue
                if (codecs.length() <= 1) continue
                val counts = ArrayList<Int>(codecs.length())
                val deltas = ArrayList<Int>(codecs.length())
                val names = ArrayList<String>(codecs.length())
                for (k in 0 until codecs.length()) {
                    val codec = codecs.optJSONObject(k) ?: continue
                    counts.add(codec.optJSONArray("accept_qn")?.length() ?: 0)
                    deltas.add(abs(requestQn - codec.optInt("current_qn")))
                    names.add(codec.optString("codec_name"))
                }
                val best = LiveRoomQnPolicy.bestCodecIndex(counts, deltas, names)
                if (best < 0 || best >= codecs.length()) continue
                for (k in codecs.length() - 1 downTo 0) {
                    if (k != best) codecs.remove(k)
                }
                changed++
            }
        }
        if (changed == 0) return null
        Logger.i("roam", "$TAG: codec collapsed in $changed format(s), requestQn=$requestQn")
        return runCatching { root.toString() }.getOrNull()
    }
}

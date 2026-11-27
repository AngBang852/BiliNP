package com.bilipnp.app.feature.compat

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.io.ByteArrayOutputStream
import java.nio.charset.StandardCharsets

/**
 * 批次2 site6「稍后再看」（上游 bili-part-fix WatchLaterFix 语义移植）。
 *
 * 现象①：稍后再看列表里 UGC 合集项 uri=`bilibili://music/playlist/playpage/...`
 * 点进无法播放（旧版点击路由不认 music playpage 目的地）→ 改写为
 * `bilibili://video/<aid>`。
 * 现象②：嵌套 Page.cid 在模型里是 int，长视频 cid 越界溢出 → 播放实际读顶层
 * WatchLaterItem.cid(long)；把越界 cid 从 page 挪到顶层 item.cid。
 *
 * 锚面：BiliCall.n（网络解析）与 BiliCall.m（磁盘缓存）签名同形
 * `(Lokhttp3/Response;)Lretrofit2/Response;`，n 网络失败回退 getFromCache()/m()，
 * 双钩覆盖全部解析路径。before 中 peek 响应体→纯 JSON 修复→替换入参。
 *
 * 锚点（7.4.0 dump 实测 2026-10-14）：com.bilibili.okretro.call.BiliCall
 * （classes4，dex4_dump:124682），n=dex4:325、m=dex4:667。
 */
internal object WatchLaterFix {

    private const val F = HookRegistry.FEATURE_COMPAT
    private const val SITE = 6

    internal const val BILI_CALL = "com.bilibili.okretro.call.BiliCall"
    internal const val HOST = "api.bilibili.com"
    internal const val TOVIEW_PATH = "/x/v2/history/toview"
    internal const val UGC_PLAYLIST_PREFIX = "bilibili://music/playlist/playpage/"
    internal val PARSE_METHODS = arrayOf("n", "m")
    private const val MAX_BODY_BYTES = 2L * 1024 * 1024

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val sig = "$BILI_CALL#{n,m}(okhttp3.Response)"
        if (!Prefs.bool(Prefs.K_COMPAT_WATCH_LATER)) {
            HookRegistry.register(F, SITE, sig, resolved = true, armed = false,
                reason = "disabled by user (compat.watch_later=false)")
            return
        }
        val responseCls = runCatching { Class.forName("okhttp3.Response", false, cl) }.getOrNull()
        val biliCall = runCatching { Class.forName(BILI_CALL, false, cl) }.getOrNull()
        if (responseCls == null || biliCall == null) {
            HookRegistry.register(F, SITE, sig, resolved = false, armed = false,
                reason = "okhttp3.Response or BiliCall not found in host")
            return
        }
        var hooks = 0
        for (name in PARSE_METHODS) {
            val m = CompatReflect.findMethod(biliCall, name, 1)
            if (m == null || m.parameterTypes[0] != responseCls) continue
            val method = name
            runCatching {
                val id = HookRegistry.makeId(F, SITE, "$BILI_CALL#$method")
                xp.hook(m).setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE).setId(id)
                    .intercept { chain ->
                        val original = chain.args.getOrNull(0)
                        val updated = if (original != null) repairArg(original, responseCls) else null
                        if (updated != null) chain.proceed(arrayOf(updated)) else chain.proceed()
                    }
                hooks++
            }
        }
        HookRegistry.register(
            F, SITE, sig, resolved = true,
            armed = hooks > 0,
            reason = "parse hooks hooked=$hooks/2 (n=network, m=cache)",
        )
        Logger.i("compat", "watch-later fix armed=${hooks > 0} hooks=$hooks")
    }

    // ---- 纯逻辑（JVM 单测守护） -------------------------------------------------------

    /**
     * toview 响应体修复：UGC 播放列表 uri 改写 + 越界 page.cid 上移。
     * 返回 null = 无需/无法修复（保持原响应）。
     */
    internal fun repairResponse(raw: String): String? {
        val envelope = JSONObject(raw)
        if (envelope.optInt("code", -1) != 0) return null
        val data = envelope.optJSONObject("data")
        val list = data?.optJSONArray("list") ?: return null
        var changed = false
        for (i in 0 until list.length()) {
            val item = list.optJSONObject(i) ?: continue
            val uri = item.optString("uri", "")
            val aid = item.optLong("aid", 0)
            if (aid > 0 && isUgcPlaylistRoute(uri)) {
                // 旧版点击处理器经 item.uri 进 VideoRouter，music playpage 目的地
                // 加载不了 UGC 合集；card_type 在 7040300 模型里不存在，不作门槛。
                item.put("uri", "bilibili://video/$aid")
                changed = true
            }
            val page = item.optJSONObject("page") ?: continue
            val cid = page.optLong("cid", 0)
            if (cid <= Int.MAX_VALUE) continue
            // 嵌套 Page.cid 是 int 会溢出；播放用顶层 WatchLaterItem.cid(long)。
            // 保持身份精确：不截断、不丢条目。
            val itemCid = item.optLong("cid", 0)
            if (itemCid == 0L) item.put("cid", cid)
            page.remove("cid")
            changed = true
        }
        return if (changed) envelope.toString() else null
    }

    /** UGC 播放列表路由判定：music playpage 前缀 + page_type=2 查询参数（顺序/编码不敏感）。 */
    internal fun isUgcPlaylistRoute(uri: String?): Boolean {
        if (uri == null || !uri.startsWith(UGC_PLAYLIST_PREFIX)) return false
        val queryStart = uri.indexOf('?')
        if (queryStart < 0) return false
        val end = uri.indexOf('#', queryStart)
        val query = if (end < 0) uri.substring(queryStart + 1)
        else uri.substring(queryStart + 1, end)
        for (pair in query.split("&")) {
            if (pair.isEmpty()) continue
            val eq = pair.indexOf('=')
            val key = if (eq < 0) pair else pair.substring(0, eq)
            if ("page_type" != urlDecode(key)) continue
            return "2" == urlDecode(if (eq < 0) "" else pair.substring(eq + 1))
        }
        return false
    }

    private fun urlDecode(value: String): String {
        if (!value.contains('%') && !value.contains('+')) return value
        val out = StringBuilder(value.length)
        val bytes = ByteArrayOutputStream()
        var i = 0
        while (i < value.length) {
            val c = value[i]
            when {
                c == '+' -> {
                    flushBytes(bytes, out)
                    out.append(' ')
                }

                c == '%' && i + 2 < value.length &&
                    Character.digit(value[i + 1], 16) >= 0 &&
                    Character.digit(value[i + 2], 16) >= 0 -> {
                    bytes.write((Character.digit(value[i + 1], 16) shl 4) +
                        Character.digit(value[i + 2], 16))
                    i += 2
                }

                else -> {
                    flushBytes(bytes, out)
                    out.append(c)
                }
            }
            i++
        }
        flushBytes(bytes, out)
        return out.toString()
    }

    private fun flushBytes(bytes: ByteArrayOutputStream, out: StringBuilder) {
        if (bytes.size() == 0) return
        out.append(String(bytes.toByteArray(), StandardCharsets.UTF_8))
        bytes.reset()
    }

    // ---- 运行期 ----------------------------------------------------------------------

    /** before 动作：条件命中→peek→修复→构造替换 Response。返回 null=放行原响应。 */
    private fun repairArg(original: Any, responseBodyCls: Class<*>): Any? = runCatching {
        val request = CompatReflect.callMethod(original, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        if (HOST != CompatReflect.callMethod(url, "host")) return null
        if (TOVIEW_PATH != CompatReflect.callMethod(url, "encodedPath")) return null
        if ("GET" != CompatReflect.callMethod(request, "method")) return null
        val code = CompatReflect.callMethod(original, "code") as? Int ?: return null
        if (code != 200) return null
        // peek 不消费原流；所有失败路径原响应照常下发。
        val peek = CompatReflect.callMethod(original, "peekBody", MAX_BODY_BYTES + 1L)
            ?: return null
        val raw: String
        try {
            val len = CompatReflect.callMethod(peek, "contentLength") as? Long ?: return null
            if (len > MAX_BODY_BYTES) return null
            raw = CompatReflect.callMethod(peek, "string") as? String ?: return null
        } finally {
            runCatching { CompatReflect.callMethod(peek, "close") }
        }
        val repaired = repairResponse(raw) ?: return null
        val body = CompatReflect.callMethod(original, "body") ?: return null
        val mediaType = CompatReflect.callMethod(body, "contentType")
        val replacement =
            CompatReflect.callStatic(responseBodyCls, "create", mediaType, repaired)
                ?: return null
        val builder = CompatReflect.callMethod(original, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement)
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length")
        val updated = CompatReflect.callMethod(builder, "build") ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        updated
    }.getOrNull()
}

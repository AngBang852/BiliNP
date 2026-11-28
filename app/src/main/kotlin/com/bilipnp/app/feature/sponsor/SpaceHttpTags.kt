package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.PlayerUniteFix
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** 投稿列表只用已就绪的标签补角标；冷缓存走现有异步队列，不延迟宿主回包。 */
internal object SpaceHttpTags {
    private const val F = HookRegistry.FEATURE_SPONSOR
    private const val SITE = 6
    private const val MAX_BODY_BYTES = 512L * 1024
    private val bvidPattern = Regex("BV[1-9A-HJ-NP-Za-km-z]{10}")
    private val responseProbe = AtomicInteger()

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val armed = runCatching {
            val cls = Class.forName(PlayerUniteFix.OKHTTP_INTERCEPTOR, false, cl)
            val method = CompatReflect.findMethod(cls, "intercept", 1)
                ?: return@runCatching false
            val bodyClass = Class.forName("okhttp3.ResponseBody", false, cl)
            xp.hook(method)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "sponsor.space_http_tags"))
                .intercept { chain ->
                    val response = chain.proceed() ?: return@intercept null
                    if (!HomeFeedLabels.enabled()) return@intercept response
                    runCatching { rewriteResponse(response, bodyClass) }.getOrNull() ?: response
                }
            true
        }.getOrDefault(false)
        Logger.i("sponsor", "space http tags armed=$armed")
    }

    private fun rewriteResponse(response: Any, bodyClass: Class<*>): Any? {
        val request = CompatReflect.callMethod(response, "request") ?: return null
        val url = CompatReflect.callMethod(request, "url") ?: return null
        val path = CompatReflect.callMethod(url, "encodedPath") as? String ?: return null
        if (path != "/x/space/wbi/arc/search" && path != "/x/space/arc/search") return null
        if (CompatReflect.callMethod(request, "method") != "GET") return null
        if (CompatReflect.callMethod(response, "code") != 200) return null

        // Peek 只读有上限的副本。未改、超限或重建失败时，原响应仍可直接下发。
        val body = CompatReflect.callMethod(response, "body") ?: return null
        val knownLength = CompatReflect.callMethod(body, "contentLength") as? Long
        if (knownLength != null && knownLength > MAX_BODY_BYTES) return null
        val peek = CompatReflect.callMethod(response, "peekBody", MAX_BODY_BYTES + 1L) ?: return null
        val text = try {
            val length = CompatReflect.callMethod(peek, "contentLength") as? Long ?: return null
            if (length !in 1L..MAX_BODY_BYTES) return null
            CompatReflect.callMethod(peek, "string") as? String ?: return null
        } finally {
            runCatching { CompatReflect.callMethod(peek, "close") }
        }
        val root = JSONObject(text)
        val videos = root.optJSONObject("data")?.optJSONObject("list")?.optJSONArray("vlist") ?: return null
        var matched = 0
        var changed = 0
        for (i in 0 until videos.length()) {
            val item = videos.optJSONObject(i) ?: continue
            val bvid = item.optString("bvid")
            if (!bvidPattern.matches(bvid)) continue
            matched++
            val title = item.optString("title")
            if (title.isNotBlank()) HomeFeedLabels.rememberTitle(title, bvid)
            val category = VideoLabelCache.labelOf(bvid) {} ?: continue
            val label = SponsorCategory.of(category)?.label ?: continue
            if (item.optString("cover_left_text") != label) {
                item.put("cover_left_text", label)
                changed++
            }
        }
        if (responseProbe.getAndIncrement() < 6) {
            Logger.i("sponsor", "space http tags path=$path cards=$matched changed=$changed")
        }
        if (changed == 0) return null

        val mediaType = CompatReflect.callMethod(body, "contentType")
        val replacement = CompatReflect.callStatic(bodyClass, "create", mediaType, root.toString()) ?: return null
        val builder = CompatReflect.callMethod(response, "newBuilder") ?: return null
        CompatReflect.callMethod(builder, "body", replacement) ?: return null
        CompatReflect.callMethod(builder, "removeHeader", "Content-Length") ?: return null
        val rebuilt = CompatReflect.callMethod(builder, "build") ?: return null
        runCatching { CompatReflect.callMethod(body, "close") }
        return rebuilt
    }
}

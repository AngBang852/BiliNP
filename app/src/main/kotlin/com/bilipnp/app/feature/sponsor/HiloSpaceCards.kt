package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import io.github.libxposed.api.XposedInterface
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicInteger

/** 从 Hilo 投稿回包预热标签缓存；不改写 HTTP 响应，也不接管网页请求。 */
internal object HiloSpaceCards {
    private const val CLS = "com.bilibili.common.hilowebview.http.HiloHttpService\$fetchOnce\$3\$b"
    private const val F = HookRegistry.FEATURE_SPONSOR
    private const val SITE = 7
    private const val MAX_BODY_BYTES = 512L * 1024
    private val bvidPattern = Regex("BV[1-9A-HJ-NP-Za-km-z]{10}")
    private val responseProbe = AtomicInteger()

    fun install(xp: XposedInterface, cl: ClassLoader) {
        val ok = runCatching {
            val cls = Class.forName(CLS, false, cl)
            val m = cls.declaredMethods.firstOrNull {
                it.name == "onResponse" && it.parameterCount == 2 &&
                    it.parameterTypes[1].name == "retrofit2.Response"
            } ?: return@runCatching false
            m.isAccessible = true
            xp.hook(m)
                .setExceptionMode(XposedInterface.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, "hilo.space.cards"))
                .intercept { chain ->
                    if (HomeFeedLabels.enabled()) runCatching { take(chain.getArg(1)) }
                    chain.proceed()
                }
            true
        }.getOrDefault(false)
        Logger.i("sponsor", "hilo space cards armed=$ok")
    }

    private fun take(response: Any?) {
        response ?: return
        val raw = CompatReflect.callMethod(response, "raw") ?: return
        val request = CompatReflect.callMethod(raw, "request") ?: return
        val url = CompatReflect.callMethod(request, "url") ?: return
        if (CompatReflect.callMethod(url, "host") != "api.bilibili.com") return
        val path = CompatReflect.callMethod(url, "encodedPath") as? String ?: return
        if (path != "/x/space/wbi/arc/search" && path != "/x/space/arc/search") return
        if (CompatReflect.callMethod(request, "method") != "GET") return
        if (CompatReflect.callMethod(raw, "code") != 200) return

        // Retrofit 的 raw 只保留请求/状态；正文在 Response.body()，读取其 Okio 预览副本。
        val body = CompatReflect.callMethod(response, "body") ?: return
        val knownLength = CompatReflect.callMethod(body, "contentLength") as? Long
        if (knownLength != null && (knownLength == 0L || knownLength > MAX_BODY_BYTES)) return
        val source = CompatReflect.callMethod(body, "source") ?: return
        val peek = CompatReflect.callMethod(source, "peek") ?: return
        val text = try {
            // false 表示在有界窗口内读到 EOF；true 表示正文过大，保留原响应。
            if (CompatReflect.callMethod(peek, "request", MAX_BODY_BYTES + 1L) != false) return
            CompatReflect.callMethod(peek, "readUtf8") as? String ?: return
        } finally {
            runCatching { CompatReflect.callMethod(peek, "close") }
        }
        val videos = JSONObject(text).optJSONObject("data")?.optJSONObject("list")
            ?.optJSONArray("vlist") ?: return
        var matched = 0
        for (i in 0 until videos.length()) {
            val item = videos.optJSONObject(i) ?: continue
            val bvid = item.optString("bvid")
            if (!bvidPattern.matches(bvid)) continue
            val title = item.optString("title")
            if (title.isNotBlank()) HomeFeedLabels.rememberTitle(title, bvid)
            VideoLabelCache.labelOf(bvid) {}
            matched++
        }
        if (responseProbe.getAndIncrement() < 6) {
            Logger.i("sponsor", "hilo space cards path=$path cards=$matched")
        }
    }
}

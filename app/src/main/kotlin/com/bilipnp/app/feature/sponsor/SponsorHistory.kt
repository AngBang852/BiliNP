package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.hook.IHookBridge
import com.bilipnp.app.core.util.BvConverter
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.compat.CompatReflect
import com.bilipnp.app.feature.compat.MossOkHttpBridge
import com.bilipnp.app.feature.roam.OkHttpJsonRewrite
import org.json.JSONObject
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * 历史记录页（9.26：`kntr.common.compose.launcher.VertexActivity`，整屏 Compose）的封面标签数据面。
 *
 * 数据源：宿主 gRPC `KHistoryMoss.cursorV2(KHistoryItemsReq) → KCursorV2Reply`（protobuf）。
 * 钩回调 `KHistoryMoss$cursorV2$$inlined$suspendCall$default$1#onNext(KCursorV2Reply)`，
 * 从 reply.a / reply.e（List<item>）取 (title, oid→bvid) 写入标题缓存。
 */
internal object SponsorHistory {

    private const val F = HookRegistry.FEATURE_SPONSOR
    private const val SITE = 13
    private const val SIG = "sponsor.history_feed_observer"
    private val guard = AtomicBoolean()
    private val probe = AtomicInteger()
    private val replyProbe = AtomicInteger()
    private val dumped = AtomicBoolean()

    internal fun install(xp: IHookBridge, cl: ClassLoader): Boolean {
        if (!guard.compareAndSet(false, true)) return true
        return runCatching {
            val ok = MossOkHttpBridge.install(xp, cl)
            if (ok) {
                MossOkHttpBridge.add("sponsor.history") { response ->
                    OkHttpJsonRewrite.rewriteResponse(
                        response, cl,
                        { p -> p != null && p.contains("history", ignoreCase = true) },
                        { text -> onHistoryJson(text); null },
                        "sponsor history",
                    )
                }
            }
            HookRegistry.register(F, SITE, SIG, true, true, "observe KHistoryMoss.cursorV2 reply")
            Logger.i("sponsor", "history observer armed=true")
            // protobuf 主线：KHistoryMoss.cursorV2 的回调 onNext 拿到 KCursorV2Reply
            val cb = Class.forName(
                "com.bapis.bilibili.app.interfaces.v1.KHistoryMoss\$cursorV2\$\$inlined\$suspendCall\$default\$1",
                false, cl,
            )
            val onNext = cb.declaredMethods.firstOrNull { it.name == "onNext" && it.parameterCount == 1 }
            if (onNext != null) {
                onNext.isAccessible = true
                xp.hook(onNext)
                    .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                    .setId(HookRegistry.makeId(F, SITE, "history.cursorV2.onNext"))
                    .intercept { chain ->
                        val r = chain.proceed()
                        runCatching { takeReply(chain.getArg(0)) }
                        r
                    }
                Logger.i("sponsor", "history moss cursorV2 hook armed=true")
            } else {
                Logger.w("sponsor", "history moss cursorV2 onNext not found")
            }
            SponsorHistoryView.install()
            true
        }.getOrElse {
            Logger.w("sponsor", "history observer install failed: ${it.javaClass.simpleName}")
            false
        }
    }

    /** KCursorV2Reply → 两个 List<item> 字段（a / e）→ (title, oid→bvid)。 */
    private fun takeReply(reply: Any?) {
        reply ?: return
        val items = ArrayList<Any>(32)
        for (fn in listOf("a", "e")) {
            val v = runCatching {
                reply.javaClass.getDeclaredField(fn).apply { isAccessible = true }.get(reply)
            }.getOrNull()
            if (v is List<*>) for (x in v) if (x != null) items.add(x)
        }
        if (replyProbe.getAndIncrement() < 4) {
            Logger.i("sponsor", "history reply items=${items.size} cls=${reply.javaClass.simpleName}")
        }
        if (items.isEmpty() || !HomeFeedLabels.enabled()) return
        var n = 0
        for (it in items) {
            val title = runCatching { it.javaClass.getMethod("getTitle").invoke(it) as? String }
                .getOrNull()?.trim().orEmpty()
            val oid = runCatching { it.javaClass.getMethod("getOid").invoke(it) as? Long }
                .getOrNull() ?: 0L
            if (title.length < 2 || oid <= 0L) continue
            val bvid = runCatching { BvConverter.toBvid(oid) }.getOrNull().orEmpty()
            if (bvid.isNotEmpty()) {
                HomeFeedLabels.rememberTitle(title, bvid)
                n++
            }
        }
        if (n > 0) {
            Logger.i("sponsor", "history items n=$n")
            SponsorFeature.scheduleRescan()
        }
    }

    /** okretro 渠道旁听：响应 URL 路径含 history 才读 body。 */
    internal fun observeResponse(response: Any) {
        runCatching {
            val request = CompatReflect.callMethod(response, "request") ?: return
            val url = CompatReflect.callMethod(request, "url") ?: return
            val path = CompatReflect.callMethod(url, "encodedPath") as? String ?: return
            if (!path.contains("history")) return
            if (CompatReflect.callMethod(response, "code") != 200) return
            val limit = 512L * 1024
            val peek = CompatReflect.callMethod(response, "peekBody", limit + 1) ?: return
            val text = try {
                CompatReflect.callMethod(peek, "string") as? String
            } finally { runCatching { CompatReflect.callMethod(peek, "close") } }
            if (probe.getAndIncrement() < 8) Logger.i("sponsor", "history resp seen path=$path len=${text?.length ?: 0}")
            onHistoryJson(text)
        }.onFailure { Logger.d("sponsor", "history resp: ${it.javaClass.simpleName}") }
    }

    private fun onHistoryJson(text: String?) {
        text ?: return
        runCatching {
            if (dumped.compareAndSet(false, true)) {
                runCatching { java.io.File(Logger.currentDir, "history_dbg.txt").writeText(text.take(400000)) }
            }
            if (!HomeFeedLabels.enabled()) return
            val root = JSONObject(text)
            val data = root.optJSONObject("data") ?: root
            val list = data.optJSONArray("list") ?: data.optJSONArray("item") ?: return
            var n = 0
            for (i in 0 until minOf(list.length(), 100)) {
                val item = list.optJSONObject(i) ?: continue
                val h = item.optJSONObject("history") ?: item
                val bvid = (h.optString("bvid").ifEmpty { item.optString("bvid") })
                    .takeIf(BvConverter::looksLikeBvid) ?: continue
                val title = item.optString("title").ifEmpty { h.optString("title") }.trim()
                if (title.isNotEmpty()) { HomeFeedLabels.rememberTitle(title, bvid); n++ }
            }
            if (n > 0) {
                Logger.i("sponsor", "history cards=$n")
                SponsorFeature.scheduleRescan()
            }
        }.onFailure { Logger.d("sponsor", "history json: ${it.javaClass.simpleName}") }
    }
}

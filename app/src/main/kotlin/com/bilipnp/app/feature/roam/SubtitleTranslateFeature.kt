package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.HttpText
import com.bilipnp.app.core.util.Logger
import io.github.libxposed.api.XposedInterface

/**
 * 「翻译服务提供商」（批次26，site 116）。
 *
 * 钩 okhttp 上带 `zh_converter=en2cn` 的字幕响应，把 `body[].content` 逐行翻成中文写回；
 * 走的是既有 [OkHttpJsonRewrite] 的 URL 判定 + 响应体改写通道（与 site 100/101/105 同一条链）。
 *
 * 纪律：
 * - 只在 `en2cn` **且「生成字幕」总闸与服务商都打开**时装钩；`t2cn`/`s2cn`/`import` 一律不动；
 * - 翻译失败就原样返回（`null` = 不改写），绝不把空字幕塞给播放器；
 * - 请求在宿主的 okhttp 工作线程里同步发，超时用 [HttpText] 的默认值，避免拖死播放。
 */
internal object SubtitleTranslateFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val TAG = "subtitle_translate"
    private const val GATE_OFF = "master/roam feature off"

    private val statuses = linkedMapOf<Int, String>()

    @Volatile
    private var note: String = ""

    /**
     * 是否装钩：总闸 × 服务商。
     *
     * ★ 2026-10-30 用户 m00001：「生成字幕加开关」。
     *   上游 `auto_generate_subtitle` 一个开关控两条管线，英译中（本条）是其中第二条
     *   ⇒ 现在它也吃「生成字幕」这个生成侧总闸：**总闸关 = 不装钩**，
     *   服务商选了也不翻（菜单摘要里写明了这一点，避免「选了谷歌却没反应」）。
     */
    fun enabled(): Boolean =
        RoamFeature.enabled() &&
            Prefs.bool(Prefs.K_ROAM_SUBTITLE_GENERATE) &&
            SubtitleTranslatePolicy.isOn()

    fun install(xp: XposedInterface, cl: ClassLoader) {
        statuses.clear()
        if (!enabled()) {
            val reason = when {
                !RoamFeature.enabled() -> GATE_OFF
                !Prefs.bool(Prefs.K_ROAM_SUBTITLE_GENERATE) -> "「生成字幕」总闸关闭，未装钩"
                else -> "服务商为关闭（用站内翻译），未装钩"
            }
            register(resolved = true, armed = false, reason = reason)
            logLine()
            return
        }
        val outcome = OkHttpJsonRewrite.armTransform(
            xp = xp,
            cl = cl,
            feature = F,
            site = SubtitleTranslatePolicy.SITE,
            sig = SubtitleTranslatePolicy.SIG,
            on = true,
            path = "zh_converter=en2cn",
            tag = TAG,
            isTargetUrl = { url ->
                url != null &&
                    SubtitleTranslatePolicy.isSubtitleUrl(LiveRoomQnPolicy.pathOf(url), LiveRoomQnPolicy.queryOf(url)) &&
                    SubtitleTranslatePolicy.needsTranslate(LiveRoomQnPolicy.queryOf(url))
            },
            transformUrl = { null },
            rewrite = { _, text -> translate(text) },
        )
        statuses[SubtitleTranslatePolicy.SITE] = when {
            !outcome.resolved -> "MISSED"
            outcome.armed -> "ARMED"
            else -> "MISSED"
        }
        note = outcome.reason
        logLine()
    }

    private fun logLine() {
        Logger.i(
            "roam",
            "subtitle_translate batch26: 116=${statuses[SubtitleTranslatePolicy.SITE] ?: "MISSED"}" +
                "  [site116 zh_converter=en2cn -> ${SubtitleTranslatePolicy.server()}] server=${SubtitleTranslatePolicy.server()}",
        )
        if (note.isNotEmpty()) Logger.i("roam", "$TAG: $note")
        Logger.i("roam", HookRegistry.report())
    }

    /** 逐批翻译；任何一批失败就整条放弃（保留原字幕），避免出现半英半中的字幕。 */
    private fun translate(text: String?): String? {
        val lines = SubtitleTranslatePolicy.texts(text)
        if (lines.isEmpty()) return null
        val translated = ArrayList<String>(lines.size)
        for (chunk in lines.chunked(SubtitleTranslatePolicy.MAX_BATCH_LINES)) {
            val parts = translateChunk(chunk) ?: run {
                Logger.w("roam", "$TAG: 一批 ${chunk.size} 行翻译失败，保留原文")
                return null
            }
            translated.addAll(parts)
        }
        return SubtitleTranslatePolicy.applyTranslation(text, translated)
    }

    private fun translateChunk(chunk: List<String>): List<String>? {
        // 2026-10-31：按用户选的服务商分发 —— 微软走 JWT + JSON POST，谷歌走免密钥 GET。
        if (SubtitleTranslatePolicy.isMicrosoft()) return translateChunkMicrosoft(chunk)
        val body = HttpText.getText(SubtitleTranslatePolicy.translateUrl(SubtitleTranslatePolicy.batchText(chunk)))
        val joined = SubtitleTranslatePolicy.parseGoogle(body)
        SubtitleTranslatePolicy.splitBatch(joined, chunk.size)?.let { return it }
        // 整批对不上时逐行兜底（字幕体一般几十行，代价可控）
        if (chunk.size == 1) return joined?.let { listOf(it) }
        val out = ArrayList<String>(chunk.size)
        for (line in chunk) {
            val one = HttpText.getText(SubtitleTranslatePolicy.translateUrl(line))
            val t = SubtitleTranslatePolicy.parseGoogle(one)
            if (t.isNullOrEmpty()) return null
            out.add(t)
        }
        return out
    }

    /**
     * 微软翻译：先取 edge 的临时 token（免密钥），再用 Bearer 调 cognitive API。
     *
     * token 缓存 10 分钟（上游 `MicrosoftTranslator.Token` 同口径）；取不到就整批放弃，
     * 保留英文字幕 —— 绝不把半翻译的内容写回去。
     */
    private fun translateChunkMicrosoft(chunk: List<String>): List<String>? {
        val token = microsoftToken() ?: run {
            Logger.w("roam", "$TAG: 微软翻译取 token 失败，保留原文")
            return null
        }
        val body = HttpText.postJson(
            SubtitleTranslatePolicy.MICROSOFT_URL,
            SubtitleTranslatePolicy.microsoftBody(chunk),
            headers = mapOf("Authorization" to "Bearer $token"),
        )
        val joined = SubtitleTranslatePolicy.parseMicrosoft(body)
        SubtitleTranslatePolicy.splitBatch(joined, chunk.size)?.let { return it }
        return null
    }

    /** 微软翻译的临时 token（内存缓存，过期即重取）。 */
    @Volatile
    private var msToken: String? = null

    @Volatile
    private var msTokenAt: Long = 0L

    private fun microsoftToken(): String? {
        val now = System.currentTimeMillis()
        msToken?.let { if (now - msTokenAt < MS_TOKEN_TTL_MS) return it }
        val token = HttpText.getText(SubtitleTranslatePolicy.MICROSOFT_AUTH_URL)?.trim()
        if (token.isNullOrEmpty() || !token.contains('.')) return null
        msToken = token
        msTokenAt = now
        return token
    }

    /** token 缓存时长（上游为 10 分钟，这里取一半保守值）。 */
    private const val MS_TOKEN_TTL_MS = 5 * 60 * 1000L

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        val ok = HookRegistry.register(
            F,
            SubtitleTranslatePolicy.SITE,
            SubtitleTranslatePolicy.SIG,
            resolved = resolved,
            armed = armed,
            reason = reason,
        )
        statuses[SubtitleTranslatePolicy.SITE] = when {
            !ok -> "DUP"
            armed -> "ARMED"
            else -> "MISSED"
        }
        note = reason
    }
}

package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import org.json.JSONArray
import org.json.JSONObject
import java.net.URLEncoder

/**
 * 「翻译服务提供商」的纯逻辑（批次26）。
 *
 * 上游 `patches/okhttp/hooks/Subtitle.kt`：字幕下载响应按 `zh_converter` 分四种处理，
 * `en2cn` 时调 `SubtitleHelper.translate`，内部按 `Settings.SubtitleTranslateServer()` 选
 * `MicrosoftTranslator` / `GoogleTranslator`。本模块只搬 `en2cn` 这一段，且只支持谷歌免密钥端点。
 *
 * 字幕体形状（bcc）：`{"font_size":…,"body":[{"from":1.2,"to":3.4,"location":2,"content":"…"},…]}`。
 */
internal object SubtitleTranslatePolicy {

    const val SITE = 116
    const val SIG = "roam.subtitle_translate(okhttp zh_converter=en2cn -> google)"

    const val KEY = Prefs.K_ROAM_SUBTITLE_TRANSLATE

    const val OFF = "off"
    const val GOOGLE = "google"
    const val MICROSOFT = "microsoft"

    /**
     * 服务商档位（2026-10-31 用户：「翻译服务商里面和漫游x一样内置微软和谷歌」）。
     *
     * 顺序与上游 `subtitle_translate_server` 的 entries 一致：微软在前（上游默认值就是 `microsoft`），
     * 谷歌在后。默认仍是「关闭」，避免装上就被联网（BLOCKER-3）。
     */
    val CHOICES: Array<CharSequence> = arrayOf(OFF, MICROSOFT, GOOGLE)
    val CHOICE_LABELS: Array<CharSequence> = arrayOf(
        "关闭（用站内翻译）", "微软翻译（免密钥）", "谷歌翻译（免密钥）",
    )

    const val GOOGLE_URL = "https://translate.googleapis.com/translate_a/single"
    const val PARAM_CLIENT = "client=gtx"
    const val PARAM_SL = "sl=en"
    const val PARAM_TL = "tl=zh-CN"
    const val PARAM_DT = "dt=t"
    const val PARAM_Q = "q"

    /**
     * 微软翻译（与上游 `MicrosoftTranslator` 同款，均为**免密钥**端点）：
     * 先取 edge 的临时 bearer token，再调 cognitive API。
     */
    const val MICROSOFT_AUTH_URL = "https://edge.microsoft.com/translate/auth"
    const val MICROSOFT_URL =
        "https://api.cognitive.microsofttranslator.com/translate?api-version=3.0&to=zh-CHS"

    fun isMicrosoft(server: String = server()): Boolean = server == MICROSOFT


    const val QUERY_CONVERTER = "zh_converter"
    const val CONVERTER_EN2CN = "en2cn"
    const val PATH_ASS = ".ass"

    /** 一批最多送几行：谷歌免密钥端点对单次 q 长度敏感，20 行是个保守值。 */
    const val MAX_BATCH_LINES = 20

    fun server(): String = Prefs.string(KEY, OFF).trim().lowercase()

    fun isOn(): Boolean = server() != OFF

    /** 是不是字幕请求：`.ass` 原文，或带 `zh_converter` 的转换请求（上游同判据）。 */
    fun isSubtitleUrl(path: String?, query: String?): Boolean {
        val p = path.orEmpty()
        val q = query.orEmpty()
        return p.endsWith(PATH_ASS) || q.contains(QUERY_CONVERTER + "=")
    }

    /** 只有 `en2cn` 走本模块翻译（`t2cn`/`s2cn`/`import` 是另外三种转换）。 */
    fun needsTranslate(query: String?): Boolean {
        val q = query.orEmpty()
        return q.contains("$QUERY_CONVERTER=$CONVERTER_EN2CN")
    }

    /** 谷歌端点的 URL（`sl=en&tl=zh-CN&dt=t&client=gtx`，免密钥）。 */
    fun translateUrl(text: String): String {
        val q = URLEncoder.encode(text, "UTF-8")
        return "$GOOGLE_URL?$PARAM_CLIENT&$PARAM_SL&$PARAM_TL&$PARAM_DT&$PARAM_Q=$q"
    }

    /**
     * 解析谷歌返回：`[[["译文","原文",null,null,10],…],null,"en",…]`，把首层数组里每段的第 0 项拼起来。
     */
    fun parseGoogle(body: String?): String? {
        val raw = body?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            val segs = JSONArray(raw).optJSONArray(0) ?: return null
            val sb = StringBuilder()
            for (i in 0 until segs.length()) {
                val seg = segs.optJSONArray(i) ?: continue
                sb.append(seg.optString(0))
            }
            sb.toString().takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    // ---- 微软翻译（2026-10-31 新增） -------------------------------------------

    /**
     * 微软端点的请求体：`[{"Text":"a"},{"Text":"b"}]`（与上游 `MicrosoftTranslator` 同形）。
     */
    fun microsoftBody(lines: List<String>): String {
        val arr = JSONArray()
        for (line in lines) arr.put(JSONObject().put("Text", line))
        return arr.toString()
    }

    /**
     * 解析微软返回：`[{"translations":[{"text":"译文","to":"zh-CHS"}]},…]`，
     * 顺序与请求一一对应。
     */
    fun parseMicrosoft(body: String?): String? {
        val raw = body?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching {
            val arr = JSONArray(raw)
            val out = ArrayList<String>(arr.length())
            for (i in 0 until arr.length()) {
                val item = arr.optJSONObject(i) ?: continue
                val t = item.optJSONArray("translations")?.optJSONObject(0)?.optString("text").orEmpty()
                out.add(t)
            }
            out.joinToString("\n").takeIf { it.isNotEmpty() }
        }.getOrNull()
    }

    /** 字幕体里的待翻文本（按行序）。 */
    fun texts(subtitleJson: String?): List<String> {
        val body = body(subtitleJson) ?: return emptyList()
        val out = ArrayList<String>(body.length())
        for (i in 0 until body.length()) {
            val item = body.optJSONObject(i) ?: continue
            out.add(item.optString("content"))
        }
        return out
    }

    /**
     * 把译文按行写回字幕体；行数对不上（翻译服务把多行合成一段之类）就返回 null，调用方保留原文。
     */
    fun applyTranslation(subtitleJson: String?, translated: List<String>): String? {
        val raw = subtitleJson ?: return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        val body = root.optJSONArray("body") ?: return null
        if (body.length() != translated.size) return null
        for (i in 0 until body.length()) {
            val item = body.optJSONObject(i) ?: continue
            val text = translated[i]
            if (text.isNotEmpty()) item.put("content", text)
        }
        return root.toString()
    }

    /** 多行合成一次请求：用 `\n` 连接。 */
    fun batchText(lines: List<String>): String = lines.joinToString("\n")

    /**
     * 按行拆译文：行数必须严格对上，否则整批放弃（宁可保留英文，也不要把句子拼错位）。
     */
    fun splitBatch(translated: String?, expected: Int): List<String>? {
        val raw = translated ?: return null
        if (expected <= 0) return null
        val parts = raw.split("\n").map { it.trim() }
        if (parts.size != expected) return null
        if (parts.any { it.isEmpty() }) return null
        return parts
    }

    fun describe(enabled: Boolean): String = when {
        !enabled -> "off"
        else -> "en2cn via ${server()}"
    }

    fun versionNote(): String =
        "上游支持微软/谷歌两家（均为免密钥端点）并有 ass→bcc 转换与繁简字典；" +
            "本模块同样只做这两家、只处理 JSON(bcc) 字幕体、行数对不上就保留原文" +
            "（见 Subtitle.kt / SubtitleHelper.kt / Translator.kt）。"

    val KEYS: List<String> = listOf(KEY)

    private fun body(subtitleJson: String?): JSONArray? {
        val raw = subtitleJson?.trim().orEmpty()
        if (raw.isEmpty()) return null
        return runCatching { JSONObject(raw).optJSONArray("body") }.getOrNull()
    }
}

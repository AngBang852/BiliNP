package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次31 · 导入及保存字幕。
 *
 * ## 实现语义
 * 供料侧：宿主请求 `…?zh_converter=import&import_index=N` 时，`Subtitle.kt:72-75` 直接返回
 *   `importedSubtitles.second[N]`（整段字幕体）；
 * 注入侧：`DmView.kt:137-200` 在 `dmView` 响应的 `subtitle.subtitlesList` 非空且
 *   `cid == req.oid` 时，逐条 `addSubtitles(SubtitleItem(lan=zh-Hans, lanDoc="漫游导入$n",
 *   type=CC, id=114514+n, subtitleUrl=…?zh_converter=import&import_index=n))`；
 * 文件侧：`SubtitleImportSavePatch` 在字幕面板里加「导入 / 保存」两个按钮，走 SAF 选文件。
 *
 * ## 7.4.0 差异（如实写明）
 * 本模块**不注入字幕面板按钮**（那属于宿主 UI 注入），改「目录式」：
 * `…/files/bilipnp/subtitles/` 下的 `.bcc` / `.json` / `.srt` 由菜单里的「扫描字幕目录」导入；
 * `.ass` 不转换（有 `ass2Bcc`，本模块不搬）。
 */
internal object SubtitleImportPolicy {

    const val SITE_SERVE = 125
    const val SITE_INJECT = 126
    const val SITE_OBSERVE = 127

    const val SIG_SERVE = "roam.subtitle_import(okhttp zh_converter=import serve)"
    const val SIG_INJECT = "roam.subtitle_import(DMMoss.dmView addSubtitleItem)"
    const val SIG_OBSERVE = "roam.subtitle_import(okhttp subtitle body save)"

    const val KEY_IMPORT = Prefs.K_ROAM_SUBTITLE_IMPORT
    const val KEY_EXPORT = Prefs.K_ROAM_SUBTITLE_EXPORT
    val KEYS: List<String> = listOf(KEY_IMPORT, KEY_EXPORT)

    /** 宿主按这个 query 来要「导入字幕」的正文。 */
    const val IMPORT_FLAG = "zh_converter=import"
    const val IMPORT_INDEX_PARAM = "import_index"
    const val IMPORT_HOST_URL = "https://interface.bilibili.com/serverdate.js"

    const val LAN_DOC_PREFIX = "漫游导入"
    const val IMPORT_ID_BASE = 114514L
    const val MAX_IMPORTED = 16

    /** 导入正文存在 `roam.subtitle.imported.<n>`（`roam.` 前缀天然过 `Prefs.isAllowedKey`）。 */
    const val ITEM_KEY_PREFIX = "roam.subtitle.imported."

    const val DIR_NAME = "subtitles"
    val FILE_EXTENSIONS: List<String> = listOf("bcc", "json", "srt")

    const val LAN_HANS = "zh-Hans"
    const val SUB_TYPE_CLASS = "com.bapis.bilibili.community.service.dm.v1.SubtitleType"
    const val SUB_TYPE_CC = "CC"
    const val SUB_ITEM_CLASS = "com.bapis.bilibili.community.service.dm.v1.SubtitleItem"

    fun isImportRequest(url: String?): Boolean = url != null && url.contains(IMPORT_FLAG)

    /** 从请求 URL 里取 `import_index`；取不到返回 null（此时不替换正文）。 */
    fun importIndexOf(url: String?): Int? {
        if (url == null) return null
        val raw = url.substringAfter("$IMPORT_INDEX_PARAM=", "").substringBefore('&')
        return raw.toIntOrNull()?.takeIf { it >= 0 }
    }

    fun importUrl(index: Int): String = "$IMPORT_HOST_URL?$IMPORT_FLAG&$IMPORT_INDEX_PARAM=$index"

    fun lanDocOf(index: Int): String = "$LAN_DOC_PREFIX${index + 1}"

    fun itemIdOf(index: Int): Long = IMPORT_ID_BASE + index

    fun itemKey(index: Int): String = "$ITEM_KEY_PREFIX$index"

    /** 扫描出的第 index 个文件对应哪个 prefs 键；超过上限的丢弃。 */
    fun acceptsIndex(index: Int): Boolean = index in 0 until MAX_IMPORTED

    fun isSupportedFileName(name: String): Boolean {
        val lower = name.lowercase()
        return FILE_EXTENSIONS.any { lower.endsWith(".$it") }
    }

    /** 判断这段是不是 bcc/JSON 字幕体（导入文件的直通形态）。 */
    fun looksLikeBcc(text: String?): Boolean {
        val t = text?.trimStart() ?: return false
        return t.startsWith("{") && t.contains("\"body\"")
    }

    /** 保存侧：哪些响应算「字幕体」（拿来落盘用）。 */
    fun isSubtitleBody(url: String?): Boolean {
        if (url == null) return false
        val path = LiveRoomQnPolicy.pathOf(url).lowercase()
        if (path.endsWith(".bcc")) return true
        return path.contains("/subtitle/") || path.contains("aisubtitle")
    }

    /**
     * SRT → bcc 的最小转换（有 `SubtitleHelper.ass2Bcc`，本模块只做 SRT）。
     * 解析失败返回 null（调用方跳过该文件，不抛）。
     */
    fun srtToBcc(text: String?): String? {
        val raw = text?.replace("\r\n", "\n")?.replace('\r', '\n') ?: return null
        if (!raw.contains("-->")) return null
        val body = StringBuilder()
        var count = 0
        for (block in raw.split("\n\n")) {
            val lines = block.lines().map { it.trim() }.filter { it.isNotEmpty() }
            val timeLine = lines.firstOrNull { it.contains("-->") } ?: continue
            val (fromRaw, toRaw) = timeLine.split("-->").let {
                if (it.size < 2) return@let null else it[0].trim() to it[1].trim()
            } ?: continue
            val from = secondsOf(fromRaw) ?: continue
            val to = secondsOf(toRaw) ?: continue
            val content = lines.dropWhile { it != timeLine }.drop(1).joinToString("\\n")
                .replace("\"", "\\\"")
            if (content.isEmpty()) continue
            if (count > 0) body.append(',')
            body.append("{\"from\":").append(trimSeconds(from))
                .append(",\"to\":").append(trimSeconds(to))
                .append(",\"location\":2,\"content\":\"").append(content).append("\"}")
            count++
        }
        if (count == 0) return null
        return "{\"font_size\":1.0,\"font_color\":\"#FFFFFF\",\"background_alpha\":0.5," +
            "\"background_color\":\"#9C27B0\",\"Stroke\":\"none\",\"body\":[$body]}"
    }

    /** `00:00:01,500` / `00:00:01.500` / `0:01` → 秒（毫秒段必须参与，`1,500` = 1.5 秒）。 */
    private fun secondsOf(raw: String): Double? {
        val normalized = raw.trim().replace(',', '.')
        val clock = normalized.substringBefore('.')
        val frac = normalized.substringAfter('.', "")
        val parts = clock.split(':')
        if (parts.isEmpty() || parts.any { it.toDoubleOrNull() == null }) return null
        var seconds = 0.0
        for (p in parts) seconds = seconds * 60 + (p.toDoubleOrNull() ?: return null)
        if (frac.isNotEmpty()) {
            val fraction = frac.toDoubleOrNull() ?: return null
            seconds += fraction / Math.pow(10.0, frac.length.toDouble())
        }
        return seconds
    }

    private fun trimSeconds(value: Double): String {
        val rounded = Math.round(value * 1000.0) / 1000.0
        return if (rounded == Math.floor(rounded)) rounded.toLong().toString() else rounded.toString()
    }

    fun describe(importOn: Boolean, exportOn: Boolean): String {
        if (!importOn && !exportOn) return "off"
        val parts = ArrayList<String>(2)
        if (importOn) parts.add("import<=$MAX_IMPORTED files")
        if (exportOn) parts.add("save observed bodies")
        return parts.joinToString(" + ")
    }

    fun versionNote(): String =
            "7.4.0 使用「目录式导入」(${FILE_EXTENSIONS.joinToString("/")})，只做 SRT→bcc，" +
            "半装：不注入字幕面板按钮、不转 .ass、不带 t2cn/s2cn 词典"
}

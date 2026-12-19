package com.bilipnp.app.feature.music

import org.json.JSONObject
import org.w3c.dom.CharacterData
import org.w3c.dom.Document
import org.w3c.dom.Element
import org.w3c.dom.Node
import org.xml.sax.InputSource
import java.io.StringReader
import javax.xml.parsers.DocumentBuilderFactory

/**
 * 歌词解析（纯逻辑，JVM 单测守护）。
 *
 * 统一输出 [LyricDoc]：每行有起止时间，[LyricLine.words] 非空即逐字歌词。
 * 支持：
 * - LRC：`[mm:ss.xx]text`（一行多时间标签、`[offset:]`）
 * - 网易云 YRC：`[行起点,行时长](词起点,词时长,0)词…`
 * - QQ QRC：`[行起点,行时长]词(词起点,词时长)…`
 * - B 站字幕 JSON：`{body:[{from,to,content}]}`（from/to 单位秒）
 */
internal object LyricParser {

    private val LRC_TIME = Regex("\\[(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?]")
    private val LRC_OFFSET = Regex("\\[offset:\\s*([+-]?\\d+)]", RegexOption.IGNORE_CASE)
    private val BLOCK_LINE = Regex("^\\[(\\d+),(\\d+)](.*)$")
    private val YRC_WORD = Regex("\\((\\d+),(\\d+),\\d+\\)([^(]*)")
    private val QRC_WORD = Regex("([^(]*)\\((\\d+),(\\d+)\\)")
    private val KRC_WORD = Regex("<(\\d+),(\\d+),\\d+>([^<]*)")
    private val A2_WORD = Regex("<(\\d{1,3}):(\\d{1,2})(?:[.:](\\d{1,3}))?>([^<]*)")
    private val META_LINE = Regex("^\\[[a-zA-Z]+:.*]$")

    fun parseLrc(text: String, source: String = "LRC"): LyricDoc {
        val offset = LRC_OFFSET.find(text)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
        val raw = ArrayList<Pair<Long, String>>()
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || META_LINE.matches(t)) continue
            val times = LRC_TIME.findAll(t).toList()
            if (times.isEmpty()) continue
            val body = t.substring(times.last().range.last + 1).trim()
            if (body.isEmpty()) continue
            for (m in times) {
                val min = m.groupValues[1].toLongOrNull() ?: 0L
                val sec = m.groupValues[2].toLongOrNull() ?: 0L
                val fracRaw = m.groupValues[3]
                val frac = when (fracRaw.length) {
                    0 -> 0L
                    1 -> fracRaw.toLong() * 100L
                    2 -> fracRaw.toLong() * 10L
                    else -> fracRaw.take(3).toLong()
                }
                val ms = ((min * 60L + sec) * 1000L + frac - offset).coerceAtLeast(0L)
                raw.add(ms to body)
            }
        }
        raw.sortBy { it.first }
        val lines = ArrayList<LyricLine>(raw.size)
        for (i in raw.indices) {
            val start = raw[i].first
            val body = raw[i].second
            val next = raw.getOrNull(i + 1)?.first
            val end = if (next != null && next > start) next else start + 500L
            lines.add(LyricLine(start, end, body))
        }
        return LyricDoc(source, lines, offset)
    }

    fun parseYrc(text: String, source: String = "网易云"): LyricDoc {
        val lines = ArrayList<LyricLine>()
        for (line in text.lineSequence()) {
            val m = BLOCK_LINE.matchEntire(line.trim()) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = m.groupValues[2].toLongOrNull() ?: 0L
            val rest = m.groupValues[3]
            val words = ArrayList<LyricWord>()
            for (w in YRC_WORD.findAll(rest)) {
                val ws = w.groupValues[1].toLongOrNull() ?: continue
                val wd = w.groupValues[2].toLongOrNull() ?: 0L
                val text0 = w.groupValues[3]
                if (text0.isEmpty()) continue
                val start = if (ws < lineStart && lineStart > 0L) lineStart + ws else ws
                words.add(LyricWord(start, start + wd.coerceAtLeast(10L), text0))
            }
            val plain = if (words.isNotEmpty()) words.joinToString("") { it.text } else rest
            if (plain.isBlank()) continue
            lines.add(LyricLine(lineStart, lineStart + lineDur.coerceAtLeast(500L), plain, words))
        }
        lines.sortBy { it.startMs }
        return LyricDoc(source, lines)
    }

    fun parseQrc(text: String, source: String = "QQ音乐"): LyricDoc {
        val lines = ArrayList<LyricLine>()
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || META_LINE.matches(t)) continue
            val m = BLOCK_LINE.matchEntire(t) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = m.groupValues[2].toLongOrNull() ?: 0L
            val rest = m.groupValues[3]
            val words = ArrayList<LyricWord>()
            for (w in QRC_WORD.findAll(rest)) {
                val text0 = w.groupValues[1]
                if (text0.isEmpty()) continue
                val ws = w.groupValues[2].toLongOrNull() ?: continue
                val wd = w.groupValues[3].toLongOrNull() ?: 0L
                val start = if (lineStart > 0L && ws < lineStart) lineStart + ws else ws
                words.add(LyricWord(start, start + wd.coerceAtLeast(10L), text0))
            }
            val plain = if (words.isNotEmpty()) words.joinToString("") { it.text } else rest
            if (plain.isBlank()) continue
            lines.add(LyricLine(lineStart, lineStart + lineDur.coerceAtLeast(500L), plain, words))
        }
        lines.sortBy { it.startMs }
        return LyricDoc(source, lines)
    }

    /** 酷狗 KRC（明文）：`[行起点,行时长]<词偏移,词时长,0>词…`（偏移相对行首）。 */
    fun parseKrc(text: String, source: String = "酷狗"): LyricDoc {
        val lines = ArrayList<LyricLine>()
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || META_LINE.matches(t)) continue
            val m = BLOCK_LINE.matchEntire(t) ?: continue
            val lineStart = m.groupValues[1].toLongOrNull() ?: continue
            val lineDur = m.groupValues[2].toLongOrNull() ?: 0L
            val rest = m.groupValues[3]
            val words = ArrayList<LyricWord>()
            for (w in KRC_WORD.findAll(rest)) {
                val off = w.groupValues[1].toLongOrNull() ?: continue
                val dur = w.groupValues[2].toLongOrNull() ?: 0L
                val text0 = w.groupValues[3]
                if (text0.isEmpty()) continue
                val start = lineStart + off
                words.add(LyricWord(start, start + dur.coerceAtLeast(10L), text0))
            }
            val plain = if (words.isNotEmpty()) words.joinToString("") { it.text } else rest
            if (plain.isBlank()) continue
            lines.add(LyricLine(lineStart, lineStart + lineDur.coerceAtLeast(500L), plain, words))
        }
        lines.sortBy { it.startMs }
        return LyricDoc(source, lines)
    }

    /**
     * 增强 LRC / A2（逐字 LRC）：`[mm:ss.xx]<mm:ss.xx>词<mm:ss.xx>词…`
     * 也兼容整句只有行时间、部分词带时间戳的写法。
     */
    fun parseA2(text: String, source: String = "逐字LRC"): LyricDoc {
        val lines = ArrayList<LyricLine>()
        for (line in text.lineSequence()) {
            val t = line.trim()
            if (t.isEmpty() || META_LINE.matches(t)) continue
            val times = LRC_TIME.findAll(t).toList()
            if (times.isEmpty()) continue
            val lineStart = timeMs(times.first().groupValues[1], times.first().groupValues[2], times.first().groupValues[3])
            val body = t.substring(times.last().range.last + 1)
            val words = ArrayList<LyricWord>()
            val ms = A2_WORD.findAll(body).toList()
            if (ms.isEmpty()) continue
            for ((i, m) in ms.withIndex()) {
                val ws = timeMs(m.groupValues[1], m.groupValues[2], m.groupValues[3])
                val text0 = m.groupValues[4]
                if (text0.isEmpty()) continue
                val next = ms.getOrNull(i + 1)?.let { timeMs(it.groupValues[1], it.groupValues[2], it.groupValues[3]) }
                val end = if (next != null && next > ws) next else ws + 300L
                words.add(LyricWord(ws, end, text0))
            }
            if (words.isEmpty()) continue
            val lineEnd = words.last().endMs.coerceAtLeast(lineStart + 500L)
            lines.add(LyricLine(lineStart, lineEnd, words.joinToString("") { it.text }, words))
        }
        lines.sortBy { it.startMs }
        return LyricDoc(source, lines)
    }

    private fun timeMs(min: String, sec: String, fracRaw: String): Long {
        val frac = when (fracRaw.length) {
            0 -> 0L
            1 -> fracRaw.toLong() * 100L
            2 -> fracRaw.toLong() * 10L
            else -> fracRaw.take(3).toLong()
        }
        return ((min.toLongOrNull() ?: 0L) * 60L + (sec.toLongOrNull() ?: 0L)) * 1000L + frac
    }

    /** 自动识别 KRC / YRC / QRC / TTML / A2 / LRC。 */
    fun parseAuto(text: String, source: String): LyricDoc {
        if (text.contains("<tt", ignoreCase = true) || text.contains("<p ", ignoreCase = true)) {
            val ttml = parseTtml(text, source)
            if (ttml.lines.isNotEmpty()) return ttml
        }
        val blocks = text.lineSequence().map { it.trim() }.filter { BLOCK_LINE.matches(it) }.toList()
        if (blocks.isNotEmpty()) {
            if (blocks.any { KRC_WORD.containsMatchIn(it) }) return parseKrc(text, source)
            val yrc = blocks.count { YRC_WORD.containsMatchIn(it) }
            val qrc = blocks.count { !YRC_WORD.containsMatchIn(it) && QRC_WORD.containsMatchIn(it) }
            if (yrc >= qrc) return parseYrc(text, source) else return parseQrc(text, source)
        }
        if (A2_WORD.containsMatchIn(text)) return parseA2(text, source)
        return parseLrc(text, source)
    }

    /** B 站视频字幕 JSON → LyricDoc（时间单位：秒 → 毫秒）。 */
    fun fromSubtitleJson(json: String, source: String = "B站字幕"): LyricDoc {
        val lines = ArrayList<LyricLine>()
        val arr = runCatching { JSONObject(json).optJSONArray("body") }.getOrNull()
        if (arr != null) {
            for (i in 0 until arr.length()) {
                val o = arr.optJSONObject(i) ?: continue
                val from = (o.optDouble("from", 0.0) * 1000.0).toLong()
                val to = (o.optDouble("to", 0.0) * 1000.0).toLong()
                val content = o.optString("content").replace("\n", " ").trim()
                if (content.isEmpty()) continue
                lines.add(LyricLine(from, if (to > from) to else from + 1000L, content))
            }
        }
        lines.sortBy { it.startMs }
        return LyricDoc(source, lines)
    }

    // ---------------------------------------------------------------- TTML

    private val TTML_P = Regex("<p\\b([^>]*)>(.*?)</p>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val TTML_BEGIN = Regex("begin\\s*=\\s*\"([^\"]+)\"")
    private val TTML_END = Regex("end\\s*=\\s*\"([^\"]+)\"")
    private val TTML_SPAN = Regex("<span\\b([^>]*)>(.*?)</span>", setOf(RegexOption.DOT_MATCHES_ALL, RegexOption.IGNORE_CASE))
    private val TTML_ROLE = Regex("ttm:role\\s*=\\s*\"([^\"]+)\"|\brole\\s*=\\s*\"([^\"]+)\"")
    private val TTML_ATTR_BEGIN = Regex("begin\\s*=\\s*\"([^\"]+)\"")

    /**
     * TTML 歌词（B 站 / QQ 音乐 / Apple Music / AMLL 通用）。
     *
     * 用 DOM 解析而不是正则拍平：保留 `<span>` 之间的文本节点空格，支持嵌套 span
     * 与 `ttm:role="x-bg"`（背景人声单独成行）。XML 解析失败时退回旧正则解析器。
     */
    fun parseTtml(text: String, source: String = "TTML"): LyricDoc {
        val doc = parseTtmlDom(text)
        if (doc == null) return parseTtmlRegex(text, source)
        return parseTtmlDocument(doc, source)
    }

    private fun parseTtmlDom(text: String): Document? = runCatching {
        val factory = DocumentBuilderFactory.newInstance()
        factory.isNamespaceAware = true
        factory.isExpandEntityReferences = false
        runCatching { factory.setFeature("http://apache.org/xml/features/disallow-doctype-decl", true) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-general-entities", false) }
        runCatching { factory.setFeature("http://xml.org/sax/features/external-parameter-entities", false) }
        var safe = text
            .replace("&nbsp;", " ")
            .replace(Regex("&(?!#\\d+;|#x[0-9A-Fa-f]+;|[A-Za-z][A-Za-z0-9]+;)"), "&amp;")
        // 有的 TTML 用了 ttm:/itunes:/amll: 前缀却没声明命名空间，补上后继续走 DOM
        val extraNs = buildString {
            if (safe.contains("ttm:") && !safe.contains("xmlns:ttm=")) {
                append(" xmlns:ttm=\"http://www.w3.org/ns/ttml#metadata\"")
            }
            if (safe.contains("itunes:") && !safe.contains("xmlns:itunes=")) {
                append(" xmlns:itunes=\"http://music.apple.com/lyric-ttml-internal\"")
            }
            if (safe.contains("amll:") && !safe.contains("xmlns:amll=")) {
                append(" xmlns:amll=\"http://www.example.com/ns/amll\"")
            }
        }
        if (extraNs.isNotEmpty()) {
            safe = safe.replaceFirst(Regex("<tt(?=[\\s>])"), "<tt$extraNs")
        }
        val builder = factory.newDocumentBuilder()
        builder.setErrorHandler(object : org.xml.sax.ErrorHandler {
            override fun warning(e: org.xml.sax.SAXParseException) = Unit
            override fun error(e: org.xml.sax.SAXParseException) { throw e }
            override fun fatalError(e: org.xml.sax.SAXParseException) { throw e }
        })
        builder.parse(InputSource(StringReader(safe)))
    }.getOrNull()

    private fun parseTtmlDocument(doc: Document, source: String): LyricDoc {
        val main = ArrayList<LyricLine>()
        val trans = ArrayList<LyricLine>()
        val roman = ArrayList<LyricLine>()
        val nodes = doc.getElementsByTagNameNS("*", "p").let {
            if (it.length > 0) it else doc.getElementsByTagName("p")
        }
        for (i in 0 until nodes.length) {
            val p = nodes.item(i) as? Element ?: continue
            val beginMs = ttmlTime(ttmlAttr(p, "begin")) ?: continue
            val endAttr = ttmlTime(ttmlAttr(p, "end"))
            val durAttr = ttmlTime(ttmlAttr(p, "dur"))
            val endMs = endAttr ?: durAttr?.let { beginMs + it } ?: (beginMs + 3000L)
            val lineEnd = endMs.coerceAtLeast(beginMs + 200L)

            if (!hasTtmlSpan(p)) {
                val parts = plainTtmlParts(p)
                val mainText = parts.getOrElse(0) { "" }.trim()
                val transText = parts.getOrElse(1) { "" }.trim()
                if (mainText.isBlank() && transText.isBlank()) continue
                val line = LyricLine(beginMs, lineEnd, mainText.ifBlank { transText })
                main.add(line)
                if (transText.isNotBlank()) trans.add(LyricLine(beginMs, lineEnd, transText))
                continue
            }

            val c = TtmlCollector(beginMs, lineEnd)
            var child = p.firstChild
            while (child != null) {
                collectTtml(child, c, null, c.main, true)
                child = child.nextSibling
            }
            val mainText = c.main.text.toString().trim()
            val transText = normalizeTtmlText(c.trans.toString()).trim()
            val romanText = normalizeTtmlText(c.roman.toString()).trim()
            if (mainText.isNotBlank() || transText.isNotBlank()) {
                val words = buildTtmlWords(c.main.words, lineEnd)
                val line = LyricLine(
                    beginMs, lineEnd, mainText.ifBlank { transText },
                    if (words.size > 1) words else emptyList(),
                )
                main.add(line)
                if (transText.isNotBlank()) trans.add(LyricLine(beginMs, lineEnd, transText))
                if (romanText.isNotBlank()) roman.add(LyricLine(beginMs, lineEnd, romanText))
            }
            main.addAll(c.extra)
        }
        main.sortBy { it.startMs }
        trans.sortBy { it.startMs }
        roman.sortBy { it.startMs }
        return LyricDoc(source, main, 0L, "", "", "", trans, roman)
    }

    private class TtmlWord(val startMs: Long, val endMs: Long?, val text: StringBuilder = StringBuilder())

    private class TtmlPart {
        val text = StringBuilder()
        val words = ArrayList<TtmlWord>()
        val leading = StringBuilder()
    }

    private class TtmlCollector(val beginMs: Long, val endMs: Long) {
        val main = TtmlPart()
        val trans = StringBuilder()
        val roman = StringBuilder()
        val extra = ArrayList<LyricLine>()
    }

    private fun collectTtml(
        node: Node,
        c: TtmlCollector,
        currentWord: TtmlWord?,
        part: TtmlPart,
        allowBg: Boolean,
    ) {
        when (node.nodeType) {
            Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                val s = normalizeTtmlText((node as? CharacterData)?.data.orEmpty())
                if (s.isNotEmpty()) appendTtmlText(part, currentWord, s)
            }
            Node.ELEMENT_NODE -> {
                val el = node as Element
                val name = ttmlLocalName(el)
                if (name == "br") {
                    appendTtmlText(part, currentWord, " ")
                    return
                }
                if (name != "span") {
                    var child = el.firstChild
                    while (child != null) {
                        collectTtml(child, c, currentWord, part, allowBg)
                        child = child.nextSibling
                    }
                    return
                }
                val role = ttmlAttr(el, "role").lowercase()
                when {
                    role.contains("metadata") -> Unit
                    role.contains("translation") -> {
                        c.trans.append(normalizeTtmlText(el.textContent.orEmpty()))
                    }
                    role.contains("roman") -> {
                        c.roman.append(normalizeTtmlText(el.textContent.orEmpty()))
                    }
                    allowBg && isBackgroundRole(role) -> {
                        val bg = TtmlPart()
                        val bgBegin = ttmlTime(ttmlAttr(el, "begin")) ?: c.beginMs
                        val bgEnd = ttmlTime(ttmlAttr(el, "end")) ?: c.endMs
                        var child = el.firstChild
                        while (child != null) {
                            collectTtml(child, c, null, bg, false)
                            child = child.nextSibling
                        }
                        val bgText = bg.text.toString().trim()
                        if (bgText.isNotBlank()) {
                            val words = buildTtmlWords(bg.words, bgEnd)
                            c.extra.add(
                                LyricLine(
                                    bgBegin, bgEnd.coerceAtLeast(bgBegin + 200L), bgText,
                                    if (words.size > 1) words else emptyList(),
                                ),
                            )
                        }
                    }
                    else -> {
                        val wb = ttmlTime(ttmlAttr(el, "begin"))
                        val we = ttmlTime(ttmlAttr(el, "end"))
                        val word = if (wb != null) {
                            TtmlWord(wb, we).also { w ->
                                if (part.leading.isNotEmpty()) {
                                    w.text.append(part.leading)
                                    part.leading.setLength(0)
                                }
                                part.words.add(w)
                            }
                        } else currentWord
                        var child = el.firstChild
                        while (child != null) {
                            collectTtml(child, c, word, part, allowBg)
                            child = child.nextSibling
                        }
                    }
                }
            }
        }
    }

    private fun appendTtmlText(part: TtmlPart, word: TtmlWord?, s: String) {
        if (s.isEmpty()) return
        part.text.append(s)
        when {
            word != null -> word.text.append(s)
            else -> {
                val prev = part.words.lastOrNull { it.text.isNotEmpty() }
                if (prev != null) prev.text.append(s) else part.leading.append(s)
            }
        }
    }

    private fun buildTtmlWords(words: List<TtmlWord>, fallbackEnd: Long): List<LyricWord> {
        val nonEmpty = words.filter { it.text.isNotEmpty() }
        if (nonEmpty.isEmpty()) return emptyList()
        val texts = nonEmpty.map { it.text.toString() }.toMutableList()
        val first = texts.indexOfFirst { it.isNotBlank() }
        val last = texts.indexOfLast { it.isNotBlank() }
        if (first >= 0) texts[first] = texts[first].trimStart()
        if (last >= 0) texts[last] = texts[last].trimEnd()
        val out = ArrayList<LyricWord>()
        for (i in nonEmpty.indices) {
            val text = texts[i]
            if (text.isEmpty()) continue
            val w = nonEmpty[i]
            val nextStart = nonEmpty.getOrNull(i + 1)?.startMs
            var end = w.endMs ?: nextStart ?: fallbackEnd
            if (nextStart != null && end > nextStart) end = nextStart
            end = end.coerceAtLeast(w.startMs)
            out.add(LyricWord(w.startMs, end, text))
        }
        return out
    }

    private fun hasTtmlSpan(p: Element): Boolean =
        p.getElementsByTagNameNS("*", "span").length > 0 || p.getElementsByTagName("span").length > 0

    private fun plainTtmlParts(p: Element): List<String> {
        val parts = ArrayList<StringBuilder>()
        parts.add(StringBuilder())
        fun walk(n: Node) {
            when (n.nodeType) {
                Node.TEXT_NODE, Node.CDATA_SECTION_NODE -> {
                    parts.last().append((n as? CharacterData)?.data.orEmpty())
                }
                Node.ELEMENT_NODE -> {
                    val el = n as Element
                    if (ttmlLocalName(el) == "br") {
                        parts.add(StringBuilder())
                    } else {
                        var ch = el.firstChild
                        while (ch != null) { walk(ch); ch = ch.nextSibling }
                    }
                }
            }
        }
        var ch = p.firstChild
        while (ch != null) { walk(ch); ch = ch.nextSibling }
        return parts.map { normalizeTtmlText(it.toString()) }
    }

    private fun normalizeTtmlText(raw: String): String {
        if (raw.isEmpty()) return ""
        if (raw.all { it.isWhitespace() }) {
            return if (raw.indexOf('\n') >= 0 || raw.indexOf('\r') >= 0) "" else " "
        }
        return raw.replace(Regex("\\s+"), " ")
    }

    private fun ttmlAttr(el: Element, name: String): String {
        val direct = el.getAttribute(name)
        if (direct.isNotEmpty()) return direct
        val attrs = el.attributes ?: return ""
        for (i in 0 until attrs.length) {
            val a = attrs.item(i) ?: continue
            val local = a.localName ?: a.nodeName.substringAfter(':')
            if (local.equals(name, true)) return a.nodeValue.orEmpty()
        }
        return ""
    }

    private fun ttmlLocalName(el: Element): String =
        (el.localName ?: el.nodeName.substringAfter(':')).lowercase()

    private fun isBackgroundRole(role: String): Boolean =
        role == "x-bg" || role == "bg" || role.endsWith("-bg")

    /** XML 不合法时的兜底：旧正则版，逻辑保持原样。 */
    private fun parseTtmlRegex(text: String, source: String): LyricDoc {
        val main = ArrayList<LyricLine>()
        val trans = ArrayList<LyricLine>()
        val roman = ArrayList<LyricLine>()
        for (m in TTML_P.findAll(text)) {
            val attrs = m.groupValues[1]
            val body = m.groupValues[2]
            val beginMs = ttmlTime(TTML_BEGIN.find(attrs)?.groupValues?.get(1)) ?: continue
            val endMs = ttmlTime(TTML_END.find(attrs)?.groupValues?.get(1)) ?: (beginMs + 3000L)
            var textMain = ""
            var textTrans = ""
            var textRoman = ""
            val words = ArrayList<LyricWord>()
            val spans = TTML_SPAN.findAll(body).toList()
            if (spans.isEmpty()) {
                // 整段纯文本：<br/> 前是原文，后是译文
                val parts = body.split(Regex("<br\\s*/?>", RegexOption.IGNORE_CASE))
                textMain = cleanXml(parts.getOrElse(0) { "" })
                if (parts.size > 1) textTrans = cleanXml(parts[1])
            } else {
                for (s in spans) {
                    val sAttr = s.groupValues[1]
                    val sText = cleanXml(s.groupValues[2])
                    val role = TTML_ROLE.find(sAttr)?.let { it.groupValues[1].ifBlank { it.groupValues[2] } }.orEmpty()
                    when {
                        role.contains("translation", true) -> textTrans += sText
                        role.contains("roman", true) -> textRoman += sText
                        role.contains("metadata", true) -> Unit
                        else -> {
                            textMain += sText
                            val wb = ttmlTime(TTML_ATTR_BEGIN.find(sAttr)?.groupValues?.get(1))
                            if (wb != null) {
                                val prev = words.lastOrNull()
                                if (prev != null) {
                                    words[words.size - 1] = prev.copy(endMs = wb)
                                }
                                words.add(LyricWord(wb, wb + 200L, sText))
                            }
                        }
                    }
                }
                if (words.isNotEmpty()) {
                    words[words.size - 1] = words.last().copy(endMs = endMs)
                }
            }
            if (textMain.isBlank() && textTrans.isBlank()) continue
            val line = LyricLine(
                beginMs, endMs.coerceAtLeast(beginMs + 200L), textMain.ifBlank { textTrans },
                if (words.size > 1) words else emptyList(),
            )
            main.add(line)
            if (textTrans.isNotBlank()) {
                trans.add(LyricLine(beginMs, line.endMs, textTrans))
            }
            if (textRoman.isNotBlank()) {
                roman.add(LyricLine(beginMs, line.endMs, textRoman))
            }
        }
        main.sortBy { it.startMs }
        trans.sortBy { it.startMs }
        roman.sortBy { it.startMs }
        return LyricDoc(source, main, 0L, "", "", "", trans, roman)
    }

    private fun cleanXml(s: String): String =
        s.replace(Regex("<[^>]+>"), "").replace("&amp;", "&").replace("&lt;", "<")
            .replace("&gt;", ">").replace("&quot;", "\"").replace("&apos;", "'")
            .replace("&#39;", "'").replace("&nbsp;", " ").trim()

    /** TTML 时间：`00:00:12.345` / `12.345s` / `12345ms` / `12345`。 */
    internal fun ttmlTime(raw: String?): Long? {
        val s = raw?.trim().orEmpty()
        if (s.isEmpty()) return null
        if (s.endsWith("ms")) return s.removeSuffix("ms").trim().toDoubleOrNull()?.toLong()
        if (s.endsWith("s")) return (s.removeSuffix("s").trim().toDoubleOrNull()?.times(1000))?.toLong()
        val parts = s.split(':')
        return when (parts.size) {
            3 -> {
                val h = parts[0].toDoubleOrNull() ?: return null
                val m = parts[1].toDoubleOrNull() ?: return null
                val sec = parts[2].toDoubleOrNull() ?: return null
                ((h * 3600 + m * 60 + sec) * 1000).toLong()
            }
            2 -> {
                val m = parts[0].toDoubleOrNull() ?: return null
                val sec = parts[1].toDoubleOrNull() ?: return null
                ((m * 60 + sec) * 1000).toLong()
            }
            else -> s.toDoubleOrNull()?.toLong()
        }
    }
}

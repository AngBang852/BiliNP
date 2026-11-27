package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL
import java.net.URLEncoder

/**
 * 主题仓库（2026-11-08）：`github.com/Rovniced/bilibili-skin` 里抓下来的官方个性装扮存档。
 *
 * 每个主题目录里至少有一份 `个性装扮.json`（B 站装扮接口原样返回），
 * 这份 JSON 正是「导入自制主题」接受的格式。
 *
 * 两件事：列目录、按名字下载 JSON。
 * 注意：仓库里**部分文件是 GBK 编码**（实测 `个性装扮.json`），必须用 [decodeSmart] 解码，
 * 否则装扮名会显示成乱码。
 */
internal object ThemeRepo {

    private const val TAG = "roam.theme_repo"
    private const val REPO_PAGE = "https://github.com/Rovniced/bilibili-skin"
    private const val RAW_BASE = "https://raw.githubusercontent.com/Rovniced/bilibili-skin/main/"
    private const val TIMEOUT_MS = 15000

    private val SKIP = setOf("assets", "docs", "img", "images", "script", "scripts", "tools")
    private val DIR_RE = Regex(""""path":"([^"]{2,80})","contentType":"directory"""")

    @Volatile
    private var cache: List<String>? = null

    /** 列出主题名（已排序，失败返回空表）。 */
    fun list(): List<String> {
        cache?.let { return it }
        val html = fetch(REPO_PAGE) ?: return emptyList()
        val names = LinkedHashSet<String>()
        for (m in DIR_RE.findAll(html)) {
            val p = m.groupValues[1]
            if (p.contains('/')) continue
            if (p.startsWith(".")) continue
            if (p.lowercase() in SKIP) continue
            names.add(p)
        }
        val out = names.sorted()
        cache = out
        Logger.i(TAG, "repo themes=" + out.size)
        return out
    }

    /**
     * 下载某个主题的 JSON。
     *
     * 目录里可能叫 `个性装扮.json` / `个性装扮-套装.json` / `<主题名>.json` / `原始.json`，
     * 按「越完整越优先」的顺序试，第一个能解析成 JSON 的就返回。
     */
    fun fetchTheme(name: String): String? {
        val dir = URLEncoder.encode(name, "UTF-8").replace("+", "%20")
        val candidates = listOf(
            "个性装扮-套装.json",
            "个性装扮.json",
            "$name.json",
            "原始.json",
        )
        for ((idx, file) in candidates.withIndex()) {
            val url = RAW_BASE + dir + "/" + URLEncoder.encode(file, "UTF-8").replace("+", "%20")
            val body = fetch(url) ?: continue
            if (body.isBlank()) continue
            if (runCatching { org.json.JSONObject(body) }.isFailure) continue
            Logger.i(TAG, "theme fetched len=" + body.length + " idx=" + idx)
            return body
        }
        Logger.w(TAG, "theme fetch failed nameLen=" + name.length)
        return null
    }

    private fun fetch(url: String): String? = runCatching {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
        }
        if (c.responseCode !in 200..299) {
            c.disconnect()
            return null
        }
        val bytes = c.inputStream.use { it.readBytes() }
        c.disconnect()
        decodeSmart(bytes)
    }.getOrNull()

    /** 先按 UTF-8 解，出现替换符就按 GBK 重解（仓库里混着两种编码）。 */
    internal fun decodeSmart(bytes: ByteArray): String {
        val utf8 = String(bytes, Charsets.UTF_8)
        if (!utf8.contains('\uFFFD')) return utf8
        return runCatching { String(bytes, charset("GBK")) }.getOrDefault(utf8)
    }
}

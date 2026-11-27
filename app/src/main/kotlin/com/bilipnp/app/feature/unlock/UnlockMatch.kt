package com.bilipnp.app.feature.unlock

/**
 * 换源播放的**纯匹配逻辑**（2026-11-05）。
 *
 * 全部是纯函数，单测直接覆盖 —— 因为「搜到的是不是同一部番 / 是不是同一集」这两个判断
 * 决定了会不会播错片，比网络与注入都更需要被锁死。
 *
 * 规则口径参考两个真实实现：
 * - 6457 脚本：`normalizeName` + `nameSimilarityFrom`（0.9 直接收工 / 0.3 才认）+ `matchEpisodeEnhanced`；
 * - AnimeFlow：按 `vod_name` 相似度选源，再按集号在 `vod_play_url` 里定位。
 */
internal object UnlockMatch {

    /** 相似度阈值：>= 这个值才认为搜到的是同一部番。 */
    internal const val ACCEPT_SIMILARITY = 0.55f

    /** 高于这个值直接收工，不再问其它源。 */
    internal const val EARLY_EXIT_SIMILARITY = 0.92f

    /** 名称归一化：去括号/书名号、去空白与常见标点、去掉「第N集」「国语版」这类尾巴。 */
    fun normalize(name: String?): String {
        var s = name?.trim().orEmpty()
        if (s.isEmpty()) return ""
        // 去掉结尾的「第N集/话/期」「第N季」「国语版/日语版/中字」等
        s = TRAILING_EP.replace(s, "")
        s = QUALIFIER.replace(s, "")
        // 去掉各种括号及其内容（全角/半角/书名号/方括号）
        s = BRACKETED.replace(s, "")
        // 去掉标点与空白
        s = PUNCT.replace(s, "")
        return s.lowercase()
    }

    /**
     * 名称相似度：归一化后取 **二元组 Dice 系数**。
     *
     * 为什么不用编辑距离：中文标题动辄十几字，编辑距离对「多了两个字」过于敏感；
     * 二元组重合度对「第2季」「新篇」这种后缀变化更宽容。
     */
    fun similarity(a: String?, b: String?): Float {
        val x = normalize(a)
        val y = normalize(b)
        if (x.isEmpty() || y.isEmpty()) return 0f
        if (x == y) return 1f
        if (x.length < 2 || y.length < 2) return if (x.contains(y) || y.contains(x)) 0.5f else 0f
        val grams = HashMap<String, Int>()
        for (i in 0 until x.length - 1) {
            val g = x.substring(i, i + 2)
            grams[g] = (grams[g] ?: 0) + 1
        }
        var hit = 0
        for (i in 0 until y.length - 1) {
            val g = y.substring(i, i + 2)
            val c = grams[g] ?: 0
            if (c > 0) {
                hit++
                grams[g] = c - 1
            }
        }
        val total = (x.length - 1) + (y.length - 1)
        return if (total <= 0) 0f else 2f * hit / total
    }

    /** 从一段标题里抽集号（「第3集」「03」「EP12」都认），抽不到返回 null。 */
    fun episodeOf(text: String?): Int? {
        val s = text?.trim().orEmpty()
        if (s.isEmpty()) return null
        for (re in EP_PATTERNS) {
            val m = re.find(s) ?: continue
            val n = m.groupValues.lastOrNull { it.isNotEmpty() }?.toIntOrNull() ?: continue
            if (n in 1..9999) return n
        }
        return null
    }

    /** 判断某个剧集名是不是目标集（先比数字，再比包含关系且前后不是数字）。 */
    fun isEpisode(name: String?, target: Int): Boolean {
        val n = episodeOf(name) ?: return false
        return n == target
    }

    /**
     * 从一条 `vod_play_url` 串里取出目标集的播放地址。
     *
     * ## MacCMS 串的两种排布（2026-11-05 实测，改了取法）
     *
     * ```
     * 第01集$url#第02集$url$$$liangzi$$$lzm3u8      ← 实测形态：剧集在第一段，$$$ 后是**线路名**
     * 第01集$url#第02集$url$$$第01集$url2#…         ← 老站点形态：$$$ 后是另一条线路的剧集
     * ```
     * 上一版照搬 6457 脚本的 `split('$$$').pop()`，在第一种形态里拿到的是线路名 `lzm3u8`，
     * 于是「按第 N 个兜底」全错、名字匹配也匹配不到 ⇒ 解析出错的 URL ⇒ 播放器卡死。
     *
     * 现在：**优先选含「名字$地址」结构的第一段**，逐段尝试直到取到目标集。
     */
    fun pickEpisodeUrl(
        playUrl: String?,
        target: Int,
        roadSeparator: String = "$$$",
        episodeSeparator: String = "#",
        fieldSeparator: String = "$",
    ): String? {
        val raw = playUrl?.trim().orEmpty()
        if (raw.isEmpty()) return null
        val roads = splitRoads(raw, roadSeparator)
            .sortedByDescending { it.contains(fieldSeparator) }
        for (road in roads) {
            val eps = road.split(episodeSeparator).map { it.trim() }.filter { it.isNotEmpty() }
            if (eps.isEmpty()) continue
            // ① 名字里能解析出集号且相等
            for (e in eps) {
                val nm = e.substringBefore(fieldSeparator)
                if (isEpisode(nm, target)) urlOf(e, fieldSeparator)?.let { return it }
            }
            // ② 退化成「第 N 个」（不少源不写集号，只按顺序排）
            if (target in 1..eps.size) {
                urlOf(eps[target - 1], fieldSeparator)?.let { return it }
            }
        }
        return null
    }

    private fun urlOf(entry: String, fieldSeparator: String): String? {
        val parts = entry.split(fieldSeparator).map { it.trim() }
        return parts.drop(1).firstOrNull { it.startsWith("http") }
            ?: parts.firstOrNull { it.startsWith("http") }
    }

    /** 按线路分隔符切段（去掉空段）。 */
    private fun splitRoads(raw: String, roadSeparator: String): List<String> {
        if (roadSeparator.isEmpty()) return listOf(raw)
        return raw.split(roadSeparator).map { it.trim() }.filter { it.isNotEmpty() }
    }

    // ---- 预编译正则（hot path 上不重复编译） ----
    private val TRAILING_EP = Regex(
        """(第\s*\d+\s*[集话期回]|EP\s*\d+|更新至\s*\d+\s*[集话])""",
        RegexOption.IGNORE_CASE,
    )

    private val QUALIFIER = Regex(
        """((国语|日语|粤语|中文|中字|繁体|简体|无修|未删减|高清|超清|蓝光|4K|1080P|720P|TV)版?|完整版)""",
        RegexOption.IGNORE_CASE,
    )

    private val BRACKETED = Regex("""[【\[（(〔《<][^】\]）)〕》>]*[】\]）)〕》>]""")

    private val PUNCT = Regex("""[\s\-_·:：,，.。!！?？/\\|~—'"“”‘’]""")

    private val EP_PATTERNS = listOf(
        Regex("""第\s*(\d{1,4})\s*[集话期回]"""),
        Regex("""EP\s*(\d{1,4})""", RegexOption.IGNORE_CASE),
        Regex("""(?:^|[^\d])(\d{1,4})(?:$|[^\d])"""),
    )
}

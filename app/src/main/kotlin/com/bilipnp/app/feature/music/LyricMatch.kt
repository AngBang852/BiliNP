package com.bilipnp.app.feature.music

/**
 * 歌词匹配打分（纯逻辑，JVM 单测守护）。
 *
 * B 站视频标题与音乐平台曲名的差异很大：
 * - 标题常带「官方MV / 4K / 无损 / 中英 / 滚动歌词 / 完整版」等噪声；
 * - 「歌名 | 歌手」用竖线拼接；
 * - UP 主往往不是原唱（搬运号），所以歌手只能作为加分项，不能作为硬条件。
 *
 * 打分 = 标题相似（0~60）+ 歌手（-5~30）+ 时长（-20~12），低于阈值宁可不出歌词。
 */
internal object LyricMatch {

    private val PUNCT = Regex("[\\p{Punct}\\s·・、，。！？（）【】《》「」“”‘’—–]+")
    private val LATIN = Regex("[A-Za-z][A-Za-z0-9'’\\- ]{3,}")

    /** 归一化：去标点空白并转小写。 */
    fun key(s: String): String = PUNCT.replace(s.lowercase(), "")

    /** 候选查询串（按优先级）：清洗标题 → 拉丁片段 → 标题去掉 UP 主名 → 交换「A - B」顺序。 */
    fun queries(title: String, artist: String): List<String> {
        val cleaned = TitleClean.clean(title)
        val out = LinkedHashSet<String>()
        val a = artist.trim()
        val withArtist = if (a.isNotBlank() && !cleaned.contains(a, true)) "$cleaned $a" else cleaned
        out.add(withArtist)
        LATIN.findAll(cleaned).map { it.value.trim() }.filter { it.length >= 4 }
            .maxByOrNull { it.length }?.let { out.add(it) }
        if (a.isNotBlank()) {
            val noArtist = cleaned.replace(a, " ").replace(Regex("\\s+"), " ").trim()
            if (noArtist.isNotEmpty()) out.add(noArtist)
        }
        // 「歌手 - 歌名」反着写的标题：交换两段再搜一遍
        val parts = Regex("\\s*[-—–|｜]\\s*").split(cleaned).map { it.trim() }.filter { it.isNotBlank() }
        if (parts.size == 2) {
            out.add("${parts[1]} ${parts[0]}")
            out.add(parts[1])
        }
        return out.filter { it.isNotBlank() }
    }

    /**
     * 时长硬门槛（2026-12-19）：两边都有时长时，差超过 `max(10s, 15%)` 直接判不匹配。
     * B 站视频常带几秒片头片尾，所以留 10s 余量；但 23 分钟的教程和 4 分钟的歌绝不放行。
     */
    fun durationCompatible(qDurationMs: Long, cDurationMs: Long): Boolean {
        if (qDurationMs <= 0L || cDurationMs <= 0L) return true
        val diff = kotlin.math.abs(qDurationMs - cDurationMs)
        val tol = maxOf(10_000L, (qDurationMs * 0.15).toLong())
        return diff <= tol
    }

    /**
     * 打分。
     * @param qTitle B 站标题（或标题推断出的歌名）；@param qArtist 标题推断的歌手，推断不出时是 UP 主；
     * @param qDurationMs 视频时长（可 0）
     */
    fun score(
        qTitle: String,
        qArtist: String,
        qDurationMs: Long,
        cTitle: String,
        cArtists: List<String>,
        cDurationMs: Long,
    ): Int {
        if (!durationCompatible(qDurationMs, cDurationMs)) return 0
        val t = key(TitleClean.clean(qTitle))
        val c = key(cTitle)
        if (t.isEmpty() || c.isEmpty()) return 0
        val titleScore = when {
            t == c -> 60
            // 候选曲名整串出现在 B 站标题里（「周杰伦 晴天 官方MV」⊃「晴天」）：强证据
            t.contains(c) -> 34 + minOf(10, c.length * 2)
            // 标题整串出现在候选里（标题更短、更像片段）
            c.contains(t) ->
                (45f * minOf(t.length, c.length) / maxOf(t.length, c.length)).toInt().coerceAtLeast(20)
            else -> (30f * lcs(t, c) / maxOf(t.length, c.length)).toInt()
        }
        var s = titleScore
        val a = key(qArtist)
        val cand = cArtists.map { key(it) }.filter { it.isNotEmpty() }
        // 平台歌手名出现在 B 站标题里（「周杰伦 晴天」⊃「周杰伦」）比对比 UP 主更可靠
        if (cand.any { it.length >= 2 && t.contains(it) }) s += 15
        if (a.isNotEmpty() && cand.isNotEmpty()) {
            s += when {
                cand.any { it == a } -> 30
                cand.any { it.contains(a) || a.contains(it) } -> 20
                else -> -5
            }
        }
        if (qDurationMs > 0L && cDurationMs > 0L) {
            val d = kotlin.math.abs(qDurationMs - cDurationMs)
            s += when {
                d <= 3_000L -> 12
                d <= 8_000L -> 6
                d > 30_000L -> -20
                else -> 0
            }
        }
        return s
    }

    /** 接受阈值：低于这个分数的候选宁可不返回。 */
    const val THRESHOLD = 42

    /** 最长公共子串长度（标题差异大时兜底相似度）。 */
    internal fun lcs(a: String, b: String): Int {
        if (a.isEmpty() || b.isEmpty()) return 0
        var best = 0
        var prev = IntArray(b.length + 1)
        var cur = IntArray(b.length + 1)
        for (i in 1..a.length) {
            for (j in 1..b.length) {
                cur[j] = if (a[i - 1] == b[j - 1]) prev[j - 1] + 1 else 0
                if (cur[j] > best) best = cur[j]
            }
            val t = prev; prev = cur; cur = t
            cur.fill(0)
        }
        return best
    }
}

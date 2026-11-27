package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import org.json.JSONObject
import java.util.concurrent.Callable
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 换源解析的**编排层**（2026-11-05）：标题 + 集号 → 各源并发搜 → 选出最好的一条 m3u8。
 *
 * 流程与两个参考实现一致：
 * ```
 * for each rule (并发):
 *    searchApiConfig  → 候选列表
 *    名称相似度打分，取最高
 *    不够像（< 0.55）就跳过这个源
 *    chapterApiConfig → vod_play_url
 *    按集号在一串 "线路$$$第N集$url#..." 里定位
 *    拿到 m3u8 → 与其它源的结果比「相似度 + 延迟」
 * ```
 * 最高分 ≥ 0.92 时**提前收工**（6457 脚本的 `EARLY_EXIT_SIMILARITY`），不白等死站。
 */
internal object UnlockResolver {

    private const val TAG = "unlock.resolve"
    private const val MAX_RULES = 8
    private const val CONCURRENCY = 8
    private const val TOTAL_TIMEOUT_MS = 45000L

    internal data class Hit(
        val url: String,
        val ruleName: String,
        /** 源站主域，作为拉流时的 Referer（CDN 普遍校验）。 */
        val referer: String,
        val similarity: Float,
        val episode: Int,
        val latencyMs: Long,
    )

    private val pool = Executors.newFixedThreadPool(CONCURRENCY) { r ->
        Thread(r, "bilipnp-unlock-resolve").apply { isDaemon = true }
    }

    /** 解析结果缓存：`番剧名|集号` → Hit，20 分钟。同一集重播不再等几十秒。 */
    private const val CACHE_TTL_MS = 20L * 60L * 1000L
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<Hit, Long>>()

    private fun cacheKey(title: String, ep: Int) = title.trim() + "|" + ep

    /** 已缓存的结果（不联网）。 */
    fun cached(title: String, ep: Int): Hit? {
        val e = cache[cacheKey(title, ep)] ?: return null
        return if (System.currentTimeMillis() - e.second > CACHE_TTL_MS) null else e.first
    }

    /** 主入口。找不到返回 null，并在菜单那行留下每个阶段的结论。 */
    fun resolve(seasonTitle: String, episode: Int): Hit? {
        val keyword = seasonTitle.trim()
        if (keyword.isEmpty()) return null
        cached(keyword, episode)?.let {
            UnlockSources.saveLastResult("③ 缓存命中 ${it.ruleName}（相似度 ${"%.2f".format(it.similarity)}）第${it.episode}集")
            return it
        }
        val rules = UnlockSources.rules().take(MAX_RULES)
        if (rules.isEmpty()) {
            Logger.w(TAG, "no usable rule")
            UnlockSources.saveLastResult("✗ 没有可用源规则（内置清单解析为空）")
            return null
        }
        val started = System.currentTimeMillis()
        val futures = rules.map { rule ->
            pool.submit(Callable { runCatching { query(rule, keyword, episode) }.getOrNull() })
        }
        val hits = ArrayList<Hit>()
        var early = false
        for (f in futures) {
            val remain = TOTAL_TIMEOUT_MS - (System.currentTimeMillis() - started)
            val hit = runCatching { f.get(remain.coerceAtLeast(200L), TimeUnit.MILLISECONDS) }.getOrNull()
            if (hit == null) continue
            hits.add(hit)
            // 只有「高相似度 + 链路已验证可播」才敢提前收工，否则继续等其它源
            if (hit.similarity >= UnlockMatch.EARLY_EXIT_SIMILARITY &&
                UnlockProbe.verifyPlayable(hit.url, hit.referer)
            ) {
                early = true
                break
            }
        }
        futures.forEach { runCatching { it.cancel(true) } }

        // ★ 2026-11-06：**逐个源验证「真能拉到第一个分片/可播」再采用**。
        //   之前只要相似度够就直接用，于是 13 个源里挑中一个「列表能解析、分片却 404」的
        //   坏源，整条链路就死在那里。现在按 HLS 优先 + 相似度排序，逐个试到能播为止。
        var best: Hit? = null
        for (h in hits.sortedWith { a, b -> if (better(a, b)) -1 else 1 }) {
            if (UnlockProbe.verifyPlayable(h.url, h.referer)) {
                best = h
                break
            }
            Logger.i(TAG, "skip unplayable: ${h.ruleName}")
        }
        if (best == null && early) best = null
        if (best == null && hits.isNotEmpty()) {
            // 全都没通过验证：退回相似度最高的那个（至少让用户看到诊断行）
            best = hits.maxWithOrNull { a, b -> if (better(a, b)) 1 else -1 }
        }
        val cost = System.currentTimeMillis() - started
        val found = best
        if (found != null) {
            cache[cacheKey(keyword, episode)] = found to System.currentTimeMillis()
        }
        if (found == null) {
            UnlockSources.saveLastResult(
                "✗ 没搜到可用源（${rules.size} 个源全失败 / ${cost}ms）",
            )
            Logger.i(TAG, "miss: $keyword 第${episode}集, ${rules.size} rules, ${cost}ms")
        } else {
            UnlockSources.saveLastResult(
                "命中：${found.ruleName} / 相似度 ${"%.2f".format(found.similarity)} / 第${found.episode}集 / ${cost}ms",
            )
            Logger.i(TAG, "hit: ${found.ruleName} sim=${found.similarity} ep=${found.episode} ${cost}ms")
        }
        return found
    }

    /**
     * 命中排名：**先看是不是 HLS，再看相似度，最后看延迟**。
     *
     * 为什么 HLS 优先（2026-11-06）：宿主 ijk 从来没编 HLS demuxer，所以 HLS 源我们要自己
     * 拼成连续 TS 再喂；而 mp4 直链能否播取决于 `moov` 是否前置、编码是否 H.264。
     * 实测采集站的 mp4 大量是非 faststart / HEVC，命中它们成功率远低于 m3u8 —— 所以
     * 只要有 m3u8 的命中，就优先它。
     */
    private fun isHls(h: Hit): Boolean = h.url.lowercase().contains("m3u8")

    private fun better(a: Hit, b: Hit): Boolean {
        val ha = isHls(a)
        val hb = isHls(b)
        if (ha != hb) return ha
        if (a.similarity != b.similarity) return a.similarity > b.similarity
        return a.latencyMs < b.latencyMs
    }

    /**
     * 单源探测（给「线路列表」用）：只查这一个源，返回命中或 null。
     *
     * 与 [resolve] 的区别：不排序、不验证、不缓存，调用方自己决定怎么展示。
     */
    fun probe(rule: UnlockRule, keyword: String, episode: Int): Hit? =
        runCatching { query(rule, keyword, episode) }.getOrNull()

    /** 单个源的一次完整查询。 */
    private fun query(rule: UnlockRule, keyword: String, episode: Int): Hit? {
        val searchResp = UnlockClient.getJson(rule.search, keyword, "")
        val root = searchResp.json ?: return null
        val items = TinyJsonPath.pickArray(root, rule.searchListPath)
        if (items.isEmpty()) return null

        var bestItem: JSONObject? = null
        var bestScore = 0f
        for (it in items) {
            val obj = it as? JSONObject ?: continue
            val nm = TinyJsonPath.pickValue(obj, rule.searchNamePath)?.toString().orEmpty()
            val score = UnlockMatch.similarity(keyword, nm)
            if (score > bestScore) {
                bestScore = score
                bestItem = obj
            }
        }
        val item = bestItem ?: return null
        if (bestScore < UnlockMatch.ACCEPT_SIMILARITY) return null

        val source = TinyJsonPath.pickValue(item, rule.searchSourcePath)?.toString().orEmpty()
        if (source.isEmpty()) return null

        val detailResp = UnlockClient.getJson(rule.detail, keyword, source)
        val detailRoot = detailResp.json ?: return null
        val playUrl = TinyJsonPath.pickValue(detailRoot, rule.roadEpisodesPath)?.toString().orEmpty()
        if (playUrl.isEmpty()) return null

        val url = UnlockMatch.pickEpisodeUrl(
            playUrl = playUrl,
            target = episode,
            roadSeparator = rule.roadSeparator,
            episodeSeparator = rule.episodeSeparator,
            fieldSeparator = rule.fieldSeparator,
        ) ?: return null

        val referer = rule.baseUrl.ifBlank { url.substringBefore("/", url) }
        // 直链 mp4 若是非 faststart（moov 在文件尾部），播放器要整段下载才能出画面 ⇒ 跳过这个源
        if (!UnlockProbe.isDirectPlayable(url, referer)) return null

        return Hit(
            url = url,
            ruleName = rule.name,
            referer = referer,
            similarity = bestScore,
            episode = episode,
            latencyMs = searchResp.latencyMs + detailResp.latencyMs,
        )
    }
}

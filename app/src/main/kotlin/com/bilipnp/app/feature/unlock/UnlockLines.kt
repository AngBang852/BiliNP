package com.bilipnp.app.feature.unlock

import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Callable
import java.util.concurrent.ExecutorCompletionService
import java.util.concurrent.Executors
import java.util.concurrent.TimeUnit

/**
 * 「线路列表」（2026-11-06 首版，2026-11-07 重写性能与清晰度）。
 *
 * 用户要的交互：播放页点「解析」→ 看到**这个番剧有哪些线路**、每条标好清晰度 →
 * 点一条就用我们自己的播放器接管画面。
 *
 * ## 2026-11-07 修的三件事（用户反馈：搜索慢 / 清晰度有的不显示）
 *
 * 1. **慢**：旧实现是「16 个源并发 probe → 再**串行** describe（每条 1~2 次 HTTP，
 *    单次 12~15s 超时）」—— 实测一轮 71 秒。现在 describe 跟着 probe 在同一个
 *    Callable 里跑（并行），并用 [ExecutorCompletionService] 按**完成顺序**取结果：
 *    谁先探到谁先出现在列表里（[search] 的 `onLine` 回调），整轮还加了总预算
 *    [TOTAL_BUDGET_MS]，到点就用已有结果，绝不让一条死站拖住整页。
 * 2. **清晰度缺失**：旧实现只在 master 里找**第一个**带 RESOLUTION 的变体，
 *    没有就退成 `1234k` / `未知`。现在解析 master 里**全部**变体取最高分辨率，
 *    只有带宽时按码率估档（带 `~` 标记是估算），并把变体内容里的真实高度也纳入。
 * 3. **重复请求**：旧实现先 `UnlockShareResolver.unwrap`（一次 fetch）再 `fetch` 列表，
 *    同一地址拉两遍。现在只拉一次，按内容判断「分享页 / master / 媒体列表」。
 */
internal object UnlockLines {

    private const val TAG = "unlock.lines"

    /**
     * 单次 HTTP 超时。
     *
     * 2026-11-07：从 12s 收到 6s（列表要能先出来）；但用户反馈「线路这么多未知清晰度」——
     * 采集站 CDN 普遍 8~12s 才回首字节，6s 直接把清晰度探测打成「未知」。
     * 现在取 10s：多数源能在预算内探到，整轮仍有 [TOTAL_BUDGET_MS] 兜底。
     */
    private const val TIMEOUT_MS = 10000

    /** 整轮搜索预算：到点就用已有结果（剩下的任务取消）。 */
    private const val TOTAL_BUDGET_MS = 20000L

    /** 并发度：源数量上限 16，8 线程足够，再多只是互相抢带宽。 */
    private const val CONCURRENCY = 8

    /** 一条可选线路。 */
    internal data class Line(
        val ruleName: String,
        val url: String,
        val referer: String?,
        /** `1080P` / `720P~`（估算）/ `638k` / `未知`。 */
        val quality: String,
        /** 列表里的总时长（秒，0 = 未知），用于界面展示。 */
        val seconds: Int,
        /** 视频高度（0 = 未知），用于按清晰度排序（用户要求优选高清）。 */
        val height: Int = 0,
    ) {
        /** 菜单/弹窗里显示的一行文案。 */
        fun label(): String = ruleName + "  ·  " + quality + if (seconds > 0) "  ·  " + fmt(seconds) else ""

        private fun fmt(s: Int): String {
            val m = s / 60
            val r = s % 60
            return m.toString() + ":" + (if (r < 10) "0$r" else "$r")
        }
    }

    private val pool = Executors.newFixedThreadPool(CONCURRENCY) { r ->
        Thread(r, "unlock-lines").apply { isDaemon = true }
    }

    /**
     * 搜索结果缓存（2026-11-07 用户：「去简介、评论其他地方回来又要重新获取线路」）。
     *
     * key = `番剧名|集号`。切 tab 回来时 `UnlockParsePage.create()` 会重建 View 并重新
     * 走一遍 [search]，没有缓存就要再等十几秒；命中缓存则**立刻**逐条回放（不发任何请求）。
     */
    private const val CACHE_TTL_MS = 10L * 60L * 1000L
    private val cache = java.util.concurrent.ConcurrentHashMap<String, Pair<List<Line>, Long>>()

    /** 低于这个高度的线路不展示（用户：「低于 720p 的完全没必要显示出来」）。 */
    private const val MIN_HEIGHT = 720

    /** 一次搜索最多并发多少个站（内置表已 30+，全上都发会拖垮总预算）。 */
    private const val MAX_RULES = 32

    /** 冷却后至少保留多少个站参与搜索（避免全被冷却后搜不到）。 */
    private const val MIN_ALIVE = 8

    /** 连续失败几次进入冷却 / 冷却时长（30 分钟）。 */
    private const val FAIL_LIMIT = 3
    private const val COOL_MS = 30L * 60L * 1000L

    /** 站点健康度：name → [连续失败次数, 冷却截止时间(ms)]。 */
    private val health = java.util.concurrent.ConcurrentHashMap<String, LongArray>()

    private fun isCooling(name: String): Boolean {
        val h = health[name] ?: return false
        return h[1] > System.currentTimeMillis()
    }

    @Synchronized
    private fun recordHealth(name: String, ok: Boolean) {
        val h = health.getOrPut(name) { longArrayOf(0L, 0L) }
        if (ok) {
            h[0] = 0L
            h[1] = 0L
        } else {
            h[0] = h[0] + 1
            if (h[0] >= FAIL_LIMIT) {
                h[1] = System.currentTimeMillis() + COOL_MS
                h[0] = 0L
                Logger.i(TAG, "station cooling nameLen=" + name.length)
            }
        }
    }

    /** 作废缓存（换集/换剧时由调用方按 key 精确失效，这里给整体失效留个口子）。 */
    fun invalidate(keyword: String? = null, episode: Int = 0) {
        if (keyword == null) cache.clear() else cache.remove(cacheKey(keyword, episode))
    }

    private fun cacheKey(keyword: String, episode: Int) =
        UnlockKeyword.normalize(keyword) + "|" + episode

    /**
     * 只读缓存：这一集之前已经搜到过就直接返回，不发任何请求。
     *
     * 2026-11-08：用户在「解析」页已经看到线路列表后再点覆盖层的「线路」按钮，
     * 不应再提示「正在搜索线路…」重搜一遍 —— 已知就在手边。
     */
    fun peek(keyword: String, episode: Int): List<Line>? {
        val entry = cache[cacheKey(keyword, episode)] ?: return null
        if (System.currentTimeMillis() - entry.second >= CACHE_TTL_MS) return null
        return entry.first.takeIf { it.isNotEmpty() }
    }

    /**
     * 搜索所有线路。**阻塞调用**，必须放子线程。
     *
     * @param keyword 番剧名
     * @param episode 集号
     * @param onLine 每探到一条就回调一次（**后台线程**，调用方自己 post 主线程）。
     *   用于「先到先显示」：不必等最慢的源，用户几秒内就能看到能点的线路。
     */
    fun search(
        keyword: String,
        episode: Int,
        type: String? = null,
        onLine: ((Line) -> Unit)? = null,
    ): List<Line> {
        // 2026-11-08：搜索词归一化（去括号/地区尾巴、繁转简），否则采集站按字面匹配必然搜不到。
        val kw = UnlockKeyword.normalize(keyword)
        val key = cacheKey(kw, episode)
        cache[key]?.let { (lines, at) ->
            if (System.currentTimeMillis() - at < CACHE_TTL_MS) {
                Logger.i(TAG, "lines cached=" + lines.size)
                lines.forEach { runCatching { onLine?.invoke(it) } }
                return lines
            }
            cache.remove(key)
        }
        // 2026-11-08：按内容类型过滤（番剧 / 影视 / 综艺），未标注的线路一律参与；
        // 同时把上限从 16 提到 32 —— 之前只搜前 16 条，后面的站等于没加。
        val all = UnlockSources.rulesFor(type).take(MAX_RULES)
        // 失效冷却：连续失败 3 次的站 30 分钟内不再参与（真机实测一半以上的站是死的）。
        val alive = all.filter { !isCooling(it.name) }
        val rules = if (alive.size >= MIN_ALIVE) alive else all
        Logger.i(
            TAG,
            "rules=" + rules.size + "/" + all.size + " type=" + (type ?: "-") +
                " kwLen=" + keyword.length,
        )
        if (rules.isEmpty()) return emptyList()
        val started = System.currentTimeMillis()
        val completion = ExecutorCompletionService<Line>(pool)
        repeat(rules.size) { i ->
            val rule = rules[i]
            completion.submit(Callable {
                val hit = runCatching { UnlockResolver.probe(rule, keyword, episode) }.getOrNull()
                if (hit == null) {
                    recordHealth(rule.name, false)
                    return@Callable null
                }
                recordHealth(rule.name, true)
                val meta = describe(hit.url, hit.referer)
                Line(hit.ruleName, hit.url, hit.referer, meta.quality, meta.seconds, meta.height)
            })
        }

        val out = ArrayList<Line>()
        val unknownQuality = ArrayList<Line>()
        var left = rules.size
        while (left > 0) {
            val remain = TOTAL_BUDGET_MS - (System.currentTimeMillis() - started)
            if (remain <= 0) {
                Logger.w(TAG, "budget exhausted, ${out.size} line(s) so far")
                break
            }
            val f = runCatching { completion.poll(remain, TimeUnit.MILLISECONDS) }.getOrNull() ?: break
            left--
            val line = runCatching { f.get() }.getOrNull() ?: continue
            // 用户：「低于 720p 的完全没必要显示出来」，且「清晰度基本上还是显示未知」。
            // 规则改成三层：
            //   ① 已知 <720P → 丢弃；
            //   ② 已知 ≥720P → 收录；
            //   ③ 探测不到（未知）→ 先单独存着；**只有一条高清都没探到时**才拿前 3 条兜底，
            //      避免整页清一色「未知」。
            if (line.height in 1 until MIN_HEIGHT) {
                Logger.i(TAG, "skip low h=" + line.height + " nameLen=" + line.ruleName.length)
                continue
            }
            if (line.height == 0) {
                unknownQuality.add(line)
                continue
            }
            out.add(line)
            // 诊断用（ASCII，不被日志脱敏）：每条线路的清晰度判定结果
            Logger.i(
                TAG,
                "line q=" + line.quality + " h=" + line.height + " s=" + line.seconds +
                    " nameLen=" + line.ruleName.length,
            )
            runCatching { onLine?.invoke(line) }
        }
        Logger.i(TAG, "lines=" + out.size + " cost=" + (System.currentTimeMillis() - started) + "ms")
        // 用户要求：优选清晰度高的。高度优先，其次时长（正片通常更长）
        val sorted = out.sortedWith(compareByDescending<Line> { it.height }.thenByDescending { it.seconds })
        // 2026-11-08：探不到高度的站（直链 mp4 / 非 master 的单码率 m3u8）以前只要有一条高清就全被丢掉，
        // 而这些站往往是最快的（iqiyi / 鲸鱼 / 金鹰 / 红牛 / 愛動漫）。现在补在末尾，最多 3 条。
        val extras = unknownQuality
            .distinctBy { it.ruleName }
            .take(6)
            .filter { l -> sorted.none { it.ruleName == l.ruleName } }
        if (sorted.isEmpty() && extras.isEmpty()) return emptyList()
        val merged = (sorted + extras).toMutableList()
        if (merged.isNotEmpty()) cache[key] = merged to System.currentTimeMillis()
        return merged
    }

    // ------------------------------------------------------------------ 清晰度

    /** 一次描述的结果。 */
    private data class Meta(val quality: String, val seconds: Int, val height: Int)

    /** master 里的一条变体：地址 + 分辨率高度（0 = 未知）+ 带宽（0 = 未知）。 */
    private class Variant(val uri: String, val height: Int, val bandwidth: Long)

    /**
     * 拉一次播放列表，推出 (清晰度标签, 时长秒, 高度)。
     *
     * 只发一次请求：先按内容判断是分享页还是 m3u8；是 master 再拉**最高码率**那条变体
     * 拿时长（`#EXTINF` 之和）。
     */
    private fun describe(url: String, referer: String?): Meta {
        // 2026-11-08：直链视频文件（愛動漫实测是单集 165MB 的 .mp4）不抓内容，
        // 否则描述阶段就会把整部片子下载下来。
        val path = url.substringBefore('?').substringBefore('#').lowercase()
        if (path.endsWith(".mp4") || path.endsWith(".m4v") || path.endsWith(".mkv") ||
            path.endsWith(".flv") || path.endsWith(".webm")
        ) {
            return Meta("直链", 0, 0)
        }
        val first = fetch(url, referer)
        var real = url
        var body = first
        if (first != null && !first.trimStart().startsWith("#EXTM3U")) {
            // 分享页（HTML 里带 main=...）：解出真正的 m3u8 再拉一次
            UnlockShareResolver.unwrap(url, referer)?.let {
                real = it
                body = fetch(it, referer)
            }
        }
        val text = body?.takeIf { it.trimStart().startsWith("#EXTM3U") } ?: return Meta("直链", 0, 0)

        var mediaText = text
        var mediaBase = real
        var masterHeight = 0
        var masterBandwidth = 0L
        if (text.contains("#EXT-X-STREAM-INF")) {
            val variants = variantsOf(text, real)
            val best = variants.maxWithOrNull(compareBy<Variant> { it.height }.thenBy { it.bandwidth })
            if (best != null) {
                masterHeight = best.height
                masterBandwidth = best.bandwidth
                fetch(best.uri, referer)?.let {
                    mediaText = it
                    mediaBase = best.uri
                }
            }
        }
        mediaBase = mediaBase // 保留：后续如需绝对化分片路径可用

        val seconds = mediaText.lineSequence()
            .filter { it.trim().startsWith("#EXTINF:") }
            .mapNotNull { it.trim().removePrefix("#EXTINF:").substringBefore(',').toDoubleOrNull() }
            .sum().toInt()

        // 媒体列表里也可能带 RESOLUTION（少见），以它为准
        val inline = Regex("""RESOLUTION=(\d+)x(\d+)""").find(mediaText)
        val inlineHeight = inline?.groupValues?.get(2)?.toIntOrNull() ?: 0
        val height = if (inlineHeight > 0) inlineHeight else masterHeight

        val quality = when {
            height >= 1000 -> "1080P"
            height >= 700 -> "720P"
            height >= 500 -> "540P"
            height >= 300 -> "360P"
            height > 0 -> height.toString() + "P"
            // 没有分辨率只有码率：按常见档位估算，带 `~` 明确「估的」
            masterBandwidth >= 4_000_000L -> "1080P~"
            masterBandwidth >= 2_000_000L -> "720P~"
            masterBandwidth >= 1_000_000L -> "540P~"
            masterBandwidth > 0L -> (masterBandwidth / 1000).toString() + "k"
            else -> "未知"
        }
        return Meta(quality, seconds, height)
    }

    /** 解析 master 里的**全部**变体（不是只取第一条）。 */
    private fun variantsOf(text: String, base: String): List<Variant> {
        val out = ArrayList<Variant>()
        var pending: String? = null
        for (raw in text.lineSequence()) {
            val line = raw.trim()
            if (line.isEmpty()) continue
            if (line.startsWith("#EXT-X-STREAM-INF")) {
                pending = line
                continue
            }
            if (line.startsWith("#")) continue
            val tag = pending ?: continue
            pending = null
            val h = Regex("""RESOLUTION=\d+x(\d+)""").find(tag)?.groupValues?.get(1)?.toIntOrNull() ?: 0
            val bw = Regex("""BANDWIDTH=(\d+)""").find(tag)?.groupValues?.get(1)?.toLongOrNull() ?: 0L
            out.add(Variant(absolutize(line, base), h, bw))
        }
        return out
    }

    private fun absolutize(raw: String, base: String): String {
        if (raw.startsWith("http://") || raw.startsWith("https://")) return raw
        val scheme = base.substringBefore("://", "https")
        val origin = scheme + "://" + base.substringAfter("://", "").substringBefore('/')
        return when {
            raw.startsWith("//") -> "$scheme:$raw"
            raw.startsWith("/") -> origin + raw
            else -> base.substringBeforeLast('/', base) + "/" + raw
        }
    }

    /**
     * 抓播放地址的前 48KB 文本（只判断是不是 m3u8 / 读 master 头）。
     *
     * 2026-11-08：之前用 `readText()` 读全文 —— 遇到 girigiri 那种**直链 mp4**（实测单集约
     * 165MB）会把整部片子读下来，8 秒超时前直接拖死线程。现在：
     * 二进制 content-type 直接不读；文本也只读前 48KB。
     */
    private fun fetch(url: String, referer: String?): String? = runCatching {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            instanceFollowRedirects = true
            setRequestProperty(
                "User-Agent",
                "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 " +
                    "(KHTML, like Gecko) Chrome/120 Mobile Safari/537.36",
            )
            if (!referer.isNullOrBlank()) setRequestProperty("Referer", referer)
        }
        val ct = runCatching { c.contentType.orEmpty() }.getOrDefault("")
        if (ct.startsWith("video/") || ct.startsWith("image/") ||
            ct.startsWith("application/octet-stream")
        ) {
            c.disconnect()
            return@runCatching ""
        }
        val sb = StringBuilder()
        c.inputStream.bufferedReader().use { reader ->
            val buf = CharArray(4096)
            var total = 0
            while (total < MAX_HEAD_BYTES) {
                val n = reader.read(buf)
                if (n <= 0) break
                sb.append(buf, 0, n)
                total += n
            }
        }
        c.disconnect()
        sb.toString().ifBlank { null }
    }.getOrNull()

    /** describe 只关心 m3u8 头，最多读这么多字符。 */
    private const val MAX_HEAD_BYTES = 48 * 1024
}

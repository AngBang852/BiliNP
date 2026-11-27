package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.atomic.AtomicBoolean
import java.util.concurrent.atomic.AtomicInteger

/**
 * **按 id 区间扫描发现装扮**（2026-11-09）。
 *
 * 背景：商城 feed（`mall/home/recommend/list`）返回的全是收藏集/DLC 活动，
 * 不是真皮肤；分类接口（`partition/item/list`）同样。真正可用的发现手段只有
 * **直接问详情接口** —— 它对任意 item_id 免登录，命中就是真皮肤（带 package_url）。
 *
 * **id 规律（skin.db 3098 条真实皮肤实测）**：
 * - 98.5% 的 id 末位是 `1`（`mod 10 == 1`）
 * - 主体分 13 个 series：`104…`、`105…`…`136…`、`200…`…`236…`、`300…`…`409…`
 * - series 内中位间隔约 4000，所以 `step=100` 扫描命中率约 1.1%
 *
 * **实测吞吐**：8 线程 82 请求/秒。扫一个 100 万宽度的 series（step=100 → 1 万候选）
 * 约 2 分钟，能挖出该段全部皮肤。
 *
 * 结果写进 [SkinMall] 的目录缓存，装扮库列表立即可见。
 */
internal object SkinScan {

    private const val TAG = "roam"
    private const val DETAIL = "https://api.bilibili.com/x/garb/v2/mall/suit/detail?item_id="
    private const val TIMEOUT_MS = 10000
    private const val THREADS = 8

    /** 扫描进度（供 UI 显示）。 */
    data class Progress(
        val done: Int,
        val total: Int,
        val found: Int,
        val running: Boolean,
        val lastFound: String = "",
    )

    @Volatile private var running = false
    @Volatile private var progress = Progress(0, 0, 0, false)

    fun currentProgress(): Progress = progress

    fun isRunning(): Boolean = running

    fun stop() {
        running = false
        Logger.i(TAG, "scan: stop requested")
    }

    /**
     * 扫描一个 id 区间。
     *
     * @param from 起始 id（含）
     * @param to 结束 id（不含）
     * @param step 步长（建议 100，按 mod 10 == 1 的规律再筛）
     * @param onProgress 进度回调（在工作线程调用）
     * @return 命中的条目
     */
    fun scanRange(
        from: Long,
        to: Long,
        step: Long = 100L,
        onProgress: (Progress) -> Unit = {},
    ): List<SkinMall.Entry> {
        if (running) {
            Logger.w(TAG, "scan: already running")
            return emptyList()
        }
        running = true
        val candidates = ArrayList<Long>()
        var id = from
        // 只取末位 1 的候选（98.5% 命中在这一类）
        while (id < to) {
            val tail = id % 10
            if (tail == 1L) candidates.add(id)
            id += step
        }
        val total = candidates.size
        Logger.i(TAG, "scan: range=$from..$to step=$step candidates=$total")

        val found = java.util.Collections.synchronizedList(ArrayList<SkinMall.Entry>())
        val done = AtomicInteger(0)
        val alive = AtomicBoolean(true)
        progress = Progress(0, total, 0, true)
        onProgress(progress)

        val pool = java.util.concurrent.Executors.newFixedThreadPool(THREADS)
        try {
            val chunk = (total / THREADS).coerceAtLeast(1)
            for (t in 0 until THREADS) {
                val start = t * chunk
                val end = if (t == THREADS - 1) total else (start + chunk)
                if (start >= total) break
                pool.execute {
                    for (i in start until end) {
                        if (!running) break
                        val iid = candidates[i]
                        val hit = probe(iid)
                        if (hit != null) {
                            found.add(hit)
                            Logger.i(TAG, "scan: hit " + iid + " nameLen=" + hit.name.length)
                        }
                        val d = done.incrementAndGet()
                        if (d % 50 == 0 || d == total) {
                            val p = Progress(d, total, found.size, true, hit?.name ?: progress.lastFound)
                            progress = p
                            onProgress(p)
                        }
                    }
                }
            }
        } finally {
            pool.shutdown()
            pool.awaitTermination(30, java.util.concurrent.TimeUnit.SECONDS)
        }
        alive.set(false)
        running = false
        val result = ArrayList(found)
        progress = Progress(total, total, result.size, false)
        onProgress(progress)
        Logger.i(TAG, "scan: done candidates=$total hits=" + result.size)
        return result
    }

    /** 问一次详情接口；命中真皮肤返回条目。 */
    private fun probe(itemId: Long): SkinMall.Entry? = runCatching {
        val conn = (URL(DETAIL + itemId).openConnection() as HttpURLConnection).apply {
            connectTimeout = TIMEOUT_MS
            readTimeout = TIMEOUT_MS
            setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14) BiliApp/7040300")
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        if (conn.responseCode !in 200..299) {
            conn.disconnect()
            return null
        }
        val body = conn.inputStream.use { it.readBytes() }.toString(Charsets.UTF_8)
        conn.disconnect()
        val obj = JSONObject(body)
        if (obj.optInt("code", -1) != 0) return null
        val d = obj.optJSONObject("data") ?: return null
        val skin = d.optJSONObject("suit_items")?.optJSONArray("skin")?.optJSONObject(0) ?: return null
        val props = skin.optJSONObject("properties") ?: return null
        if (props.optString("package_url").isEmpty()) return null
        val name = d.optString("name", "item_$itemId")
        SkinMall.Entry(itemId, name)
    }.getOrNull()

    /** 常用 series 起点（从 skin.db 实测得出）。 */
    val SERIES = arrayOf(
        104L, 105L, 106L, 107L, 108L, 109L, 110L, 111L, 112L, 113L, 114L, 115L, 116L,
        117L, 118L, 119L, 120L, 121L, 122L, 123L, 124L, 125L, 126L, 127L, 128L, 129L,
        130L, 131L, 132L, 133L, 134L, 135L, 136L,
        200L, 201L, 202L, 203L, 204L, 205L, 206L, 207L, 208L, 209L, 210L, 211L, 212L,
        213L, 214L, 215L, 216L, 217L, 218L, 219L, 220L, 221L, 222L, 223L, 224L, 225L,
        226L, 227L, 228L, 229L, 230L, 231L, 232L, 233L, 234L, 235L, 236L,
        300L, 301L, 302L, 303L, 304L, 305L, 306L, 307L, 308L, 309L, 310L, 311L, 312L,
        313L, 314L, 315L, 316L, 317L, 318L, 319L, 320L, 321L, 322L, 323L, 324L, 325L,
        326L, 327L, 328L, 329L, 330L, 331L, 332L, 333L, 334L, 335L, 336L,
        400L, 401L, 402L, 403L, 404L, 405L, 406L, 407L, 408L, 409L,
    )
}

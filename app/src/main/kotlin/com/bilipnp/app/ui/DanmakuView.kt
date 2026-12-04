package com.bilipnp.app.ui

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.os.Handler
import android.os.Looper
import android.util.AttributeSet
import android.util.Log
import android.view.View
import org.json.JSONObject
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.CopyOnWriteArrayList

/**
 * **B 站弹幕**（2026-11-07）。
 *
 * 独立播放器（`UnlockPlayerActivity`）之前没有弹幕 —— 这是用户明确提过的缺口。
 *
 * ## 数据来源
 *
 * 1. `epId → cid`：`https://api.bilibili.com/pgc/view/web/season?ep_id=<epId>`
 *    （返回的 `result.episodes[]` 里找 `id == epId` 的那条，取 `cid`）
 * 2. 弹幕列表：`https://api.bilibili.com/x/v1/dm/list.so?oid=<cid>`（XML）
 *    `<d p="time,mode,size,color,ts,pool,uid,rowid">正文</d>`
 *
 * ## 渲染
 *
 * [DanmakuView] 用 Canvas 画滚动弹幕：按 `time` 排序，到点从右往左飘。
 * 轨道分配用最简策略（8 条轨道，取最早空出来的），不做碰撞检测 —— 够用且不卡。
 */
object DanmakuFetcher {

    private const val TAG = "unlock.danmaku"
    private const val UA =
        "Mozilla/5.0 (Linux; Android 14) AppleWebKit/537.36 (KHTML, like Gecko) Chrome/120 Mobile Safari/537.36"

    data class Item(val timeMs: Long, val color: Int, val text: String)

    /** epId → cid（拿不到返回 0）。 */
    fun cidOf(epId: Long): Long = runCatching {
        val body = get("https://api.bilibili.com/pgc/view/web/season?ep_id=" + epId) ?: return 0L
        val arr = JSONObject(body).optJSONObject("result")?.optJSONArray("episodes") ?: return 0L
        for (i in 0 until arr.length()) {
            val e = arr.optJSONObject(i) ?: continue
            if (e.optLong("id") == epId) return e.optLong("cid")
        }
        0L
    }.onFailure { Log.w(TAG, "cid failed " + it.javaClass.simpleName) }.getOrDefault(0L)

    /** 拉弹幕列表（按时间排序）。 */
    fun fetch(cid: Long): List<Item> = runCatching {
        // ★ 2026-11-07：B 站弹幕接口已换成 protobuf 分段
        //   `/x/v2/dm/web/seg.so?type=1&oid=<cid>&segment_index=<n>`（每段约 6 分钟）。
        //   老的 `comment.bilibili.com/<cid>.xml` 返回二进制，XML 解析拿不到内容。
        //   这里手写 protobuf 解析（DmSegMobileReply.elems[]），不引入 protobuf 依赖。
        val out = ArrayList<Item>()
        var index = 1
        var emptyStreak = 0
        while (index <= 20) {                      // 最多 2 小时
            val bytes = getBytes(
                "https://api.bilibili.com/x/v2/dm/web/seg.so?type=1&oid=" + cid +
                    "&segment_index=" + index,
            ) ?: break
            // ★★ 2026-12-04 修（审核 P1-67）：原来是
            //   `if (bytes.isEmpty()) break` + `if (items.isEmpty()) break` ——
            //   视频中段某 6 分钟没人发弹幕，**后面所有分段就都不拉了**，
            //   表现为「后半段弹幕整片消失」。
            //   现在只有「HTTP 失败」（bytes == null）才终止；单个空段继续往下一段走，
            //   连续两段空才判定已经到底（既不错过中段空档，也不对 10 分钟的视频空打 18 次请求）。
            val items = if (bytes.isEmpty()) emptyList() else parseSeg(bytes)
            if (items.isEmpty()) {
                if (++emptyStreak >= 2) break
                index++
                continue
            }
            emptyStreak = 0
            out.addAll(items)
            index++
        }
        out.sortBy { it.timeMs }
        android.util.Log.i("unlock.danmaku", "danmaku n=" + out.size + " cid=" + cid)
        out
    }.onFailure { android.util.Log.w("unlock.danmaku", "fetch failed " + it.javaClass.simpleName) }
        .getOrDefault(emptyList())

    // ---------------------------------------------------------------- protobuf

    /** `DmSegMobileReply { repeated DanmakuElem elems = 1 }` */
    private fun parseSeg(bytes: ByteArray): List<Item> {
        val out = ArrayList<Item>()
        var i = 0
        while (i < bytes.size) {
            val (tag, ni) = varint(bytes, i) ?: break
            i = ni
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            if (field == 1 && wire == 2) {
                val (len, ni2) = varint(bytes, i) ?: break
                i = ni2
                val end = (i + len.toInt()).coerceAtMost(bytes.size)
                parseElem(bytes, i, end)?.let { out.add(it) }
                i = end
            } else {
                i = skip(bytes, i, wire)
            }
        }
        return out
    }

    /** `DanmakuElem { progress=2(ms) mode=3 color=5 content=7 }` */
    private fun parseElem(b: ByteArray, from: Int, to: Int): Item? {
        var i = from
        var progress = -1
        var mode = 1
        var color = 0xFFFFFF
        var content: String? = null
        while (i < to) {
            val (tag, ni) = varint(b, i) ?: break
            i = ni
            val field = (tag ushr 3).toInt()
            val wire = (tag and 7L).toInt()
            i = when {
                field == 2 && wire == 0 -> {
                    val (v, n) = varint(b, i) ?: return null
                    progress = v.toInt()
                    n
                }
                field == 3 && wire == 0 -> {
                    val (v, n) = varint(b, i) ?: return null
                    mode = v.toInt()
                    n
                }
                field == 5 && wire == 0 -> {
                    val (v, n) = varint(b, i) ?: return null
                    color = v.toInt()
                    n
                }
                field == 7 && wire == 2 -> {
                    val (len, n) = varint(b, i) ?: return null
                    val end = (n + len.toInt()).coerceAtMost(to)
                    content = String(b, n, end - n, Charsets.UTF_8)
                    end
                }
                else -> skip(b, i, wire)
            }
        }
        val text = content?.trim().orEmpty()
        if (progress < 0 || text.isEmpty() || mode != 1) return null   // 只要滚动弹幕
        return Item(progress.toLong(), color or 0xFF000000.toInt(), text)
    }

    private fun varint(b: ByteArray, start: Int): Pair<Long, Int>? {
        var result = 0L
        var shift = 0
        var i = start
        while (i < b.size && shift < 64) {
            val x = b[i].toInt() and 0xFF
            result = result or ((x and 0x7F).toLong() shl shift)
            i++
            if (x and 0x80 == 0) return result to i
            shift += 7
        }
        return null
    }

    private fun skip(b: ByteArray, start: Int, wire: Int): Int {
        return when (wire) {
            0 -> varint(b, start)?.second ?: b.size
            1 -> (start + 8).coerceAtMost(b.size)
            2 -> {
                val v = varint(b, start) ?: return b.size
                (v.second + v.first.toInt()).coerceAtMost(b.size)
            }
            5 -> (start + 4).coerceAtMost(b.size)
            else -> b.size
        }
    }

    private fun getBytes(url: String): ByteArray? = runCatching {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 12000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Referer", "https://www.bilibili.com/")
        }
        val bytes = c.inputStream.use { it.readBytes() }
        c.disconnect()
        bytes
    }.onFailure {
        android.util.Log.w("unlock.danmaku", "seg failed " + it.javaClass.simpleName)
    }.getOrNull()

    private fun get(url: String): String? = runCatching {
        val c = (URL(url).openConnection() as HttpURLConnection).apply {
            connectTimeout = 8000
            readTimeout = 10000
            setRequestProperty("User-Agent", UA)
            setRequestProperty("Referer", "https://www.bilibili.com/")
            // 要求不压缩：comment.bilibili.com 会返回 gzip 且不带 Content-Encoding，
            // 依赖 header 判断解压会失效，直接要 identity 最稳。
            setRequestProperty("Accept-Encoding", "identity")
            instanceFollowRedirects = true
        }
        // comment.bilibili.com 返回 gzip（实测响应体是二进制乱码），必须显式解压
        val enc = c.contentEncoding
        val raw = c.inputStream
        val input = if (enc != null && enc.contains("gzip", true)) {
            java.util.zip.GZIPInputStream(raw)
        } else {
            raw
        }
        val s = input.bufferedReader().use { it.readText() }
        c.disconnect()
        s
    }.getOrNull()
}

/** 滚动弹幕层：Canvas 绘制，只占画面上半屏，轨道按「最空的一条」分配。 */
class DanmakuView @JvmOverloads constructor(
    ctx: Context,
    attrs: AttributeSet? = null,
) : View(ctx, attrs) {

    private val items = CopyOnWriteArrayList<DanmakuFetcher.Item>()
    private val paint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textSize = 34f
        alpha = 220          // B 站弹幕默认略带透明，不压画面
        setShadowLayer(3f, 1f, 1f, 0x99000000.toInt())
    }
    private val active = ArrayList<Active>()

    private data class Active(
        val item: DanmakuFetcher.Item,
        val lane: Int,
        var x: Float,
        val width: Float,
    )

    private var startAt = 0L
    private var playing = true
    private var pausedAt = 0L
    private var lastFrame = 0L
    private var cursor = 0          // items 里下一条待入场下标
    private val handler = Handler(Looper.getMainLooper())

    private val tick = object : Runnable {
        override fun run() {
            if (playing) step()
            invalidate()
            handler.postDelayed(this, 16L)
        }
    }

    init {
        setLayerType(LAYER_TYPE_HARDWARE, null)
    }

    fun setData(list: List<DanmakuFetcher.Item>) {
        items.clear()
        items.addAll(list)
        active.clear()
        cursor = 0
        startAt = System.currentTimeMillis()
        lastFrame = startAt
        handler.removeCallbacks(tick)
        handler.post(tick)
    }

    /** 跟随播放进度（暂停时弹幕也暂停）。 */
    fun setPlaying(p: Boolean) {
        if (playing == p) return
        if (!p) {
            pausedAt = System.currentTimeMillis()
        } else if (pausedAt > 0L) {
            startAt += System.currentTimeMillis() - pausedAt
            pausedAt = 0L
            lastFrame = System.currentTimeMillis()
        }
        playing = p
    }

    /** 跳到某个播放位置（seek 后重新对齐弹幕时间轴）。 */
    fun seekTo(posMs: Long) {
        startAt = System.currentTimeMillis() - posMs
        active.clear()
        lastFrame = System.currentTimeMillis()
        // 二分定位游标：只补 [pos, pos+1s] 之后的弹幕，不重放整段
        var lo = 0
        var hi = items.size
        while (lo < hi) {
            val mid = (lo + hi) / 2
            if (items[mid].timeMs < posMs) lo = mid + 1 else hi = mid
        }
        cursor = lo
    }

    override fun onDetachedFromWindow() {
        handler.removeCallbacks(tick)
        super.onDetachedFromWindow()
    }

    private fun step() {
        val now = System.currentTimeMillis()
        val dt = (now - lastFrame).coerceIn(0L, 100L)
        lastFrame = now
        val elapsed = now - startAt

        // 只取「已到点」的弹幕；最多提前 300ms 入场，避免一帧涌入一排。
        while (cursor < items.size && items[cursor].timeMs <= elapsed + 300L) {
            val item = items[cursor]
            cursor++
            if (elapsed - item.timeMs < 2500L) spawn(item)
        }

        val speed = width.coerceAtLeast(1) / 8000f    // 8 秒横穿一屏
        val it = active.iterator()
        while (it.hasNext()) {
            val a = it.next()
            a.x -= speed * dt
            if (a.x + a.width < 0) it.remove()
        }
    }

    /** 该轨道最右侧弹幕的右边缘（没有则 -1）。 */
    private fun laneRightEdge(lane: Int): Float {
        var best = -1f
        for (a in active) {
            if (a.lane != lane) continue
            val right = a.x + a.width
            if (right > best) best = right
        }
        return best
    }

    private fun spawn(item: DanmakuFetcher.Item) {
        paint.textSize = textSizeForLanes()
        val w = paint.measureText(item.text)
        val gap = width * 0.06f
        // 选「最空」的轨道：右边缘最小且已让出安全间距，弹幕才会散开而不是叠成一排。
        var pick = -1
        var bestEdge = Float.MAX_VALUE
        for (i in 0 until LANE_COUNT) {
            val edge = laneRightEdge(i)
            val free = edge < 0f || edge < width - gap
            if (!free) continue
            if (edge < bestEdge) {
                bestEdge = edge
                pick = i
            }
        }
        if (pick < 0) return
        active.add(Active(item, pick, width.toFloat() + 20f, w))
    }

    private fun textSizeForLanes(): Float {
        val h = height.coerceAtLeast(1).toFloat()
        return (h * 0.045f).coerceIn(24f, 46f)
    }

    override fun onDraw(canvas: Canvas) {
        super.onDraw(canvas)
        // 只用上半屏：轨道区域 = 画面高度的 52%
        val area = height * 0.52f
        val laneH = area / LANE_COUNT
        for (a in active) {
            paint.color = a.item.color
            canvas.drawText(a.item.text, a.x, laneH * a.lane + laneH * 0.85f, paint)
        }
    }

    companion object {
        private const val LANE_COUNT = 6
    }
}

package com.bilipnp.app.feature.sponsor

import com.bilipnp.app.core.util.Logger
import org.json.JSONArray
import org.json.JSONObject
import kotlin.math.abs
import kotlin.math.roundToLong

/**
 * 片段的行为类型（上游 `src/types.ts` 的 `ActionType`）。
 *
 * ★ 2026-10-31 补：此前 `parseOne` 只认 `"skip"`，其余三种**整条丢弃** ——
 * 结果是「服务端标了这段要静音，我们照常外放广告」。现在保留下来，
 * 由 [SkipController] 按类型给不同决策。
 */
enum class ActionType(val wire: String) {
    /** 跳过（seek 到 endMs）。 */
    SKIP("skip"),

    /** **静音**（画面不动，只把音量压到 0，出片段恢复）。上游默认开 `muteSegments`。 */
    MUTE("mute"),

    /** 整片标签（整段视频都是某分类）——不 seek，只在 UI 上标注。 */
    FULL("full"),

    /** 精彩时刻（start == end，只能「跳到那个点」）。 */
    POI("poi"),
    ;

    companion object {
        /** 未知类型按 [SKIP] 处理：服务端将来加新类型时至少不会整条丢。 */
        fun of(raw: String?): ActionType = entries.firstOrNull { it.wire == raw } ?: SKIP
    }
}

/**
 * 一个片段（已归一化为毫秒）。
 *
 * ★ 名字保留 `SkipSegment`（全仓引用太多），但它现在也承载 `mute` / `full` / `poi` ——
 * 「能不能跳过」看 [action] 而不是看类名。
 */
data class SkipSegment(
    val startMs: Long,
    val endMs: Long,
    val category: String,
    val uuid: String,
    val locked: Boolean,
    /** 行为类型；默认 [ActionType.SKIP] 让既有构造点与单测不受影响。 */
    val action: ActionType = ActionType.SKIP,
) {
    val durationMs: Long get() = endMs - startMs

    /** 是否是可跳转区间（`poi` 起止相同，不算区间）。 */
    val isRange: Boolean get() = endMs > startMs
}

/**
 * 第三方接口响应的解析与**边界收敛**。
 *
 * 接口契约（已按官方 API 文档核对，2026-10-13；见 `技术方案.md` §5.2.1）：
 *
 * ```
 * GET https://bsbsb.top/api/skipSegments/{sha256(BVID) 前 4 位}
 *   -> [ { videoID, segments: [ { segment: [start, end], cid, UUID, category,
 *                                 actionType, locked, votes, videoDuration } ] } ]
 * ```
 *
 * **`segment` 的单位是「秒」且是浮点**，不是毫秒 —— 这是最容易搞错的一点。
 *
 * 本解析器刻意**不信任**远端数据：所有长度/数量/取值域都在这里收敛，
 * 因为响应来自第三方且社区可提交（对应安全评审 B8）。
 * 未收敛时 `endMs` 可被 `optDouble * 1000` 饱和成 `Int.MAX_VALUE`，
 * 表现为"视频一开头就跳到结尾"。
 */
object SegmentParser {

    /** 单个视频最多接受的片段数，防止构造超长数组拖垮 UI 线程。 */
    const val MAX_SEGMENTS = 64

    /** 单片段最长时长（1 小时），超出视为脏数据。 */
    const val MAX_SEGMENT_MS = 60L * 60L * 1000L

    /**
     * `videoDuration`（提交时的视频总长）与当前总长的容差。
     * 官方文档明确给出 ±2s；超出即判定片段已过期（视频被重新上传/剪辑）。
     */
    const val DURATION_TOLERANCE_MS = 2_000L

    /**
     * 解析接口响应。
     *
     * @param json 响应体；`null` / 空 / 非数组 / 非法 JSON 一律返回空列表（**不抛异常**）
     * @param bvid 当前视频 BVID，用于过滤哈希前缀命中的其它视频
     * @param cid  当前分 P 的 cid；<= 0 表示不做分 P 过滤
     * @param durationMs 当前视频总时长（来自 `PlayViewReply.getVideoInfo().getTimelength()`）；
     *                   <= 0 表示未知，此时不做时长收敛
     */
    fun parse(json: String?, bvid: String, cid: Long, durationMs: Long): List<SkipSegment> {
        if (json.isNullOrBlank()) return emptyList()
        val root = try {
            JSONArray(json)
        } catch (_: Throwable) {
            // 404 返回空体、5xx 返回 HTML、被劫持返回任意内容 —— 全部落到这里，
            // 语义就是"没有可用片段"，不是错误。
            return emptyList()
        }

        val out = ArrayList<SkipSegment>()
        for (v in 0 until root.length()) {
            if (out.size >= MAX_SEGMENTS) break
            val video = root.optJSONObject(v) ?: continue
            if (video.optString("videoID") != bvid) continue   // 哈希前缀会命中多个视频
            val segs = video.optJSONArray("segments") ?: continue
            for (s in 0 until segs.length()) {
                if (out.size >= MAX_SEGMENTS) break
                parseOne(segs.optJSONObject(s), cid, durationMs)?.let { out += it }
            }
        }
        return out
    }

    private fun parseOne(o: JSONObject?, cid: Long, durationMs: Long): SkipSegment? {
        if (o == null) return null

        // ★ 2026-11-01：加丢弃原因诊断。用户报「网页有片段、手机上没标记」，
        //   而服务端确实有数据（BV1rCxe6wEN9 有 1 段 sponsor [729.78,847.848]），
        //   说明是**我们把它丢掉了**。下面每个 return null 都留一行原因。
        fun drop(why: String): SkipSegment? {
            Logger.d(
                "sponsor",
                "parse drop[$why] cid=$cid dur=$durationMs " +
                    "segCid=${o.optString("cid", "?")} seg=${o.optString("segment", "?")} " +
                    "vd=${o.optString("videoDuration", "?")} cat=${o.optString("category", "?")} " +
                    "act=${o.optString("actionType", "?")}",
            )
            return null
        }

        // ★ 2026-10-31：从「只认 skip」改成「四种都收，按类型分流」。
        //   官方文档说「不建议设置 actionType」= 服务端会返回全部类型，客户端必须自己分流；
        //   但**分流 ≠ 丢弃** —— 丢弃等于「有标注却什么都不做」（用户照样听到广告）。
        val action = ActionType.of(o.optString("actionType", "skip"))

        val range = o.optJSONArray("segment") ?: return drop("no-segment-array")
        if (range.length() < 2) return drop("segment-too-short")
        val startSec = range.optDouble(0, -1.0)
        val endSec = range.optDouble(1, -1.0)
        if (startSec.isNaN() || endSec.isNaN()) return drop("nan")
        if (startSec < 0.0) return drop("negative-start")

        // `poi`（精彩时刻）允许 start == end（跳到那个时间点）。
        if (action == ActionType.POI) {
            if (endSec < startSec) return drop("poi-end-before-start")
        } else {
            if (endSec <= startSec) return drop("end-not-after-start")
        }

        // 秒 -> 毫秒。这里只做**有限性**判断，不再限制绝对位置。
        //
        // ★ 2026-12-04 修：原实现是
        //   `if (endSec > MAX_SEGMENT_MS / 1000.0 + 1.0) return drop("end-beyond-max")`，
        //   把片段的**绝对位置**限制在 1 小时（MAX_SEGMENT_MS = 60min）以内。
        //   于是 1 小时以上的长视频（直播回放、课程、合集）里**所有**片段——哪怕只有 10 秒——
        //   都会被整条丢弃，表现为「网页有片段、手机上没标记」。
        //   上限的本意是**单片段时长**（见下面 164 行的 `endMs - startMs > MAX_SEGMENT_MS`），
        //   位置合法性交给 171-174 的 `durationMs` 收敛。
        if (!startSec.isFinite() || !endSec.isFinite()) return drop("non-finite")
        val startMs = (startSec * 1000.0).roundToLong()
        var endMs = (endSec * 1000.0).roundToLong()
        if (startMs < 0L) return drop("start-ms-negative")
        if (action != ActionType.POI && endMs <= startMs) return drop("ms-not-increasing")
        if (endMs - startMs > MAX_SEGMENT_MS) return drop("segment-too-long")

        // 分 P 过滤：只有两边都给出有效 cid 且不一致时才丢弃。
        val segCid = o.optLong("cid", 0L)
        if (cid > 0L && segCid > 0L && segCid != cid) return drop("cid-mismatch")

        // 时长收敛：把 endMs 夹进 [startMs, durationMs]。
        if (durationMs > 0L) {
            if (startMs >= durationMs) return drop("start-beyond-duration")
            if (endMs > durationMs) endMs = durationMs
            if (action != ActionType.POI && endMs <= startMs) return drop("clamped-empty")

            // 过期判定：提交时的总长与当前总长差太多 ⇒ 片段不再可信。
            //
            // ★★ 2026-11-01 修（用户：「网页有片段、手机上没标记」，实例 BV1rCxe6wEN9）：
            //   原来用**固定 ±2 秒**（官方文档口径）。但手机播放器报的
            //   `PlayViewReply.videoInfo.timelength` 与网页端并不总是逐毫秒一致
            //   （片头/片尾统计口径、分 P 时长取整都会差几秒），
            //   长视频（1700+ 秒）上 2 秒容差等于 0.1% —— 太紧，正常片段会被误判成过期。
            //
            //   现在取 `max(2 秒, 总长的 0.5%)`：1700 秒的视频给到 8.7 秒，
            //   仍然能挡住「视频被重新剪辑过」的情况，又不会因为几秒的统计差异误杀。
            val submittedSec = o.optDouble("videoDuration", 0.0)
            if (submittedSec > 0.0 && !submittedSec.isNaN()) {
                val submittedMs = (submittedSec * 1000.0).roundToLong()
                val tolerance = maxOf(DURATION_TOLERANCE_MS, (durationMs / 200L))
                if (abs(submittedMs - durationMs) > tolerance) {
                    return drop("stale-duration(diff=${abs(submittedMs - durationMs)} tol=$tolerance)")
                }
            }
        }

        val category = o.optString("category", "")
        if (category.isEmpty()) return drop("no-category")

        return SkipSegment(
            startMs = startMs,
            endMs = endMs,
            category = category,
            uuid = o.optString("UUID", ""),
            locked = o.optBoolean("locked", false),
            action = action,
        )
    }
}

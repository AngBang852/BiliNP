package com.bilipnp.app.feature.roam

/**
 * 「上限 / 下限」区间过滤的**纯文本解析与判定**（2026-10-19 用户定案）。
 *
 * 用户原话：「再加按时长过滤、按播放量过滤、按评论数过滤，都加开关，文字下面就是输入框上限和下限，
 * 比如 1-500」。
 *
 * 支持的写法（数字只吃 0-9，允许中间有空格）：
 *
 * | 写法 | 含义 |
 * | --- | --- |
 * | `1-500` | 1 ≤ x ≤ 500 |
 * | `10-`   | x ≥ 10 |
 * | `-500`  | x ≤ 500 |
 * | `500`   | x ≥ 500（单值当下限，与「10-」同义，便于只填一个数时表达"少于多少就不要"） |
 *
 * 解析不出（空 / 全是符号 / 上下限颠倒）= 未配置（返回 null），调用方按"不过滤"处理。
 * 判定口径：**命中范围外 → 过滤**；数值读不出来（-1 / 0）→ **不过滤**（宁漏勿误杀）。
 */
object HomeRangeFilter {

    /** 闭区间；任一端为 null 表示该端不限。 */
    data class Range(val min: Long? = null, val max: Long? = null) {
        fun contains(v: Long): Boolean {
            if (min != null && v < min) return false
            if (max != null && v > max) return false
            return true
        }
    }

    private fun digits(s: String): Long? = s.trim().toLongOrNull()

    /** 解析区间文本；非法/空/颠倒返回 null（= 不配置）。 */
    fun parse(spec: String?): Range? {
        val text = spec?.trim().orEmpty()
        if (text.isEmpty()) return null
        val dash = text.indexOfAny(charArrayOf('-', '~', '～', '—'))
        if (dash < 0) {
            val v = digits(text) ?: return null
            return Range(min = v, max = null)
        }
        val left = text.substring(0, dash).trim()
        val right = text.substring(dash + 1).trim()
        val min = if (left.isEmpty()) null else digits(left) ?: return null
        val max = if (right.isEmpty()) null else digits(right) ?: return null
        if (min == null && max == null) return null
        if (min != null && max != null && min > max) return null
        return Range(min, max)
    }

    /** 值是否落在区间内；区间为 null（未配置）时一律 true。 */
    fun keep(value: Long?, range: Range?): Boolean {
        if (range == null) return true
        if (value == null || value < 0L) return true // 读不出数值：不参与判定
        return range.contains(value)
    }

    /** 菜单摘要用的一行字；未配置时给空串。 */
    fun summary(spec: String?): String {
        val r = parse(spec) ?: return ""
        val min = r.min?.toString() ?: "不限"
        val max = r.max?.toString() ?: "不限"
        return "范围：$min ~ $max"
    }

    /** 日志用（只记两端，不记其它内容）。 */
    fun describe(spec: String?): String {
        val r = parse(spec) ?: return "range=off"
        return "range=${r.min ?: "-"}..${r.max ?: "-"}"
    }
}

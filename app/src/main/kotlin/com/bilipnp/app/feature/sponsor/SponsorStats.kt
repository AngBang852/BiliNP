package com.bilipnp.app.feature.sponsor

/**
 * 本地统计的**按分类来源分列**半边（上游 `BiliSponsorSkip/LocalSkipStats.kt` 语义）。
 *
 * 上游 `LocalSkipStats` 是按**来源进程**分列（`generation`/`count`/`saved_ms` 三键一组）；
 * 7.4.0 侧本模块只用单进程，因此改为按**分类**分列 —— 这是「本地统计」清单行里
 * 明确写着的缺口（「按分类来源分列未做」）。
 *
 * 为什么只用一个键：9 分类 × 2 个计数器 = 18 个键，会让 `Prefs.KEY_WHITELIST`
 * 与默认值表双份膨胀；而且推送通道写值也要逐键写。改成**单键紧凑编码**后，
 * 编码/解码是纯函数，JVM 侧可穷举测。
 *
 * 编码：`key=count:savedMs` 以 `;` 连接，如 `sponsor=3:45000;intro=1:12000`。
 * 约定：
 * - 计数与时长都是**饱和加法**（同 [SponsorFeature] 的总量口径）；
 * - 解码时非法段一律丢弃（不抛异常）—— 键里存的东西可能被推送通道写脏；
 * - 条目数上限 [MAX_ENTRIES]，超限时保留**已有**条目（不因新分类挤掉老数据）；
 * - key 会做白名单化字符过滤（[sanitizeKey]），防止 `;`/`:`/`=` 破坏编码。
 */
internal object SponsorStats {

    const val ENTRY_SEP = ";"
    const val FIELD_SEP = ":"
    const val KV_SEP = "="

    /**
     * 分类全集只有 9 个（[SponsorCategory]），16 = 9 + 7 冗余 —— 服务端可能出现新版
     * 分类 key。**容量耗尽时丢的是优先级最低的条目**（见 [PRIORITY]），不是最新写入的条目
     * （对抗审查 F3：早期实现按插入序 `take`，未知分类占满槽位后真实分类会被永久饿死）。
     */
    const val MAX_ENTRIES = 16

    /**
     * 编码串长度预算：`Prefs.MAX_STRING_LEN` 是 1000，且超长会**整键拒绝写入**
     * （对抗审查 F2 的分叉风险）。这里留 100 字符余量，宁可少记一个分类也不让整键丢。
     */
    const val MAX_ENCODED_LEN = 900

    const val MAX_KEY_LEN = 24

    /**
     * 淘汰顺序（越靠前越优先保留）：
     * 1. 已知分类（[SponsorCategory.of] 命中）优先于服务端未知分类；
     * 2. 同层按累计时长降序，再按次数降序；
     * 3. 最后按 key 升序，保证结果**全序**（同一份输入编码两次得到同一串，可测）。
     */
    private val PRIORITY: Comparator<Map.Entry<String, Entry>> =
        compareByDescending<Map.Entry<String, Entry>> { SponsorCategory.of(it.key) != null }
            .thenByDescending { it.value.savedMs }
            .thenByDescending { it.value.count }
            .thenBy { it.key }

    /** 单分类的累计值。 */
    data class Entry(val count: Long, val savedMs: Long)

    fun encode(entries: Map<String, Entry>): String {
        val ordered = entries.entries
            .filter { it.key.isNotEmpty() }
            .sortedWith(PRIORITY)
            .take(MAX_ENTRIES)
        val kept = ArrayList<String>(ordered.size)
        var len = 0
        for ((k, v) in ordered) {
            val seg = "$k$KV_SEP${v.count}$FIELD_SEP${v.savedMs}"
            val extra = if (kept.isEmpty()) seg.length else seg.length + ENTRY_SEP.length
            if (len + extra > MAX_ENCODED_LEN) continue
            kept += seg
            len += extra
        }
        return kept.joinToString(ENTRY_SEP)
    }

    fun decode(raw: String?): Map<String, Entry> {
        val text = raw?.trim().orEmpty()
        if (text.isEmpty()) return emptyMap()
        val out = LinkedHashMap<String, Entry>()
        for (part in text.split(ENTRY_SEP)) {
            if (out.size >= MAX_ENTRIES) break
            val eq = part.indexOf(KV_SEP)
            if (eq <= 0) continue
            val key = part.substring(0, eq)
            val rest = part.substring(eq + 1)
            val colon = rest.indexOf(FIELD_SEP)
            if (colon < 0) continue
            val count = rest.substring(0, colon).toLongOrNull() ?: continue
            val saved = rest.substring(colon + 1).toLongOrNull() ?: continue
            if (count < 0L || saved < 0L) continue
            val clean = sanitizeKey(key)
            if (clean.isEmpty()) continue
            val prev = out[clean]
            out[clean] = if (prev == null) Entry(count, saved) else Entry(
                saturate(prev.count, count),
                saturate(prev.savedMs, saved),
            )
        }
        return out
    }

    /** 累加一次跳过：[category] 的计数 +1、时长 +[savedMs]，返回新的编码串。 */
    fun add(raw: String?, category: String, savedMs: Long): String {
        if (savedMs <= 0L) return raw?.trim().orEmpty()
        val key = sanitizeKey(category)
        if (key.isEmpty()) return raw?.trim().orEmpty()
        val map = LinkedHashMap(decode(raw))
        val prev = map[key] ?: Entry(0L, 0L)
        map[key] = Entry(saturate(prev.count, 1L), saturate(prev.savedMs, savedMs))
        return encode(map)
    }

    /** 全部分类的合计（等价于总量键，用于交叉校验）。 */
    fun total(raw: String?): Entry {
        var count = 0L
        var saved = 0L
        for (v in decode(raw).values) {
            count = saturate(count, v.count)
            saved = saturate(saved, v.savedMs)
        }
        return Entry(count, saved)
    }

    /**
     * 展示文本：每行一个分类；已知分类用中文短标签，未知分类原样打印 key。
     * 空的编码串返回空串（调用方自己决定「暂无数据」文案）。
     */
    fun format(raw: String?): String {
        val map = decode(raw)
        if (map.isEmpty()) return ""
        return map.entries.sortedByDescending { it.value.savedMs }
            .joinToString("\n") { (k, v) ->
                val label = SponsorCategory.of(k)?.shortLabel ?: k
                "$label：${v.count} 次 / ${seconds(v.savedMs)} 秒"
            }
    }

    /** 毫秒 → 秒（向下取整，最小 0）。 */
    internal fun seconds(ms: Long): Long = (ms / 1000L).coerceAtLeast(0L)

    internal fun sanitizeKey(raw: String?): String = raw
        ?.trim()
        .orEmpty()
        .filter { it.isLetterOrDigit() || it == '_' || it == '-' }
        .take(MAX_KEY_LEN)

    private fun saturate(a: Long, b: Long): Long =
        if (a > Long.MAX_VALUE - b) Long.MAX_VALUE else a + b
}

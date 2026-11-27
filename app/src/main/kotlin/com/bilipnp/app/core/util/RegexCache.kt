package com.bilipnp.app.core.util

/**
 * 用户关键词正则的**编译缓存**（2026-11-08 审核修复 L-2）。
 *
 * ## 为什么需要
 *
 * `CommentFilter.matchesKeyword` 的调用形态是「每条评论 × 每个关键词」：
 * 旧实现在最内层 `runCatching { Regex(kw) }.getOrNull()` —— 一条 20 条评论的列表、
 * 10 个关键词，等于每次过滤新建 200 个 `Pattern`。评论列表在宿主回调里刷新得很频繁，
 * 这份编译开销纯属白烧。
 *
 * ## 为什么是 LRU 而不是"每次变更重建一次"
 *
 * 关键词集来自 `Prefs`（`adblock.comment.keywords`），改动时机不确定，而调用方
 * 拿到的只是 `Set<String>`，没有"这一批属于同一次配置"的线索。缓存住**pattern → Regex**
 * 这一层最省事：配置改了自然会 miss，旧 pattern 被 LRU 挤掉。
 *
 * ## 线程安全
 *
 * `Regex`/`Pattern` 本身可被多线程并发匹配（每次匹配各自建 `Matcher`），
 * 这里只保护缓存表本身。
 *
 * 非法表达式缓存成 `null`：用户手写正则写错是常态，不缓存会让每一轮都重新解析并再抛一次。
 */
internal object RegexCache {

    /** 缓存上限：关键词集通常是个位数到几十条，64 足够覆盖且不会无限长。 */
    private const val MAX_ENTRIES = 64

    private val cache = object : LinkedHashMap<String, Regex?>(16, 0.75f, true) {
        override fun removeEldestEntry(eldest: MutableMap.MutableEntry<String, Regex?>?): Boolean =
            size > MAX_ENTRIES
    }

    /** 编译（带缓存）；非法表达式返回 null，绝不抛。 */
    fun compile(pattern: String): Regex? = synchronized(cache) {
        if (cache.containsKey(pattern)) return@synchronized cache[pattern]
        val re = runCatching { Regex(pattern) }.getOrNull()
        cache[pattern] = re
        re
    }

    /** 当前缓存条数（诊断用；也用于测试 LRU 上界）。 */
    fun size(): Int = synchronized(cache) { cache.size }

    /** 清空缓存（配置整份重置时可用；测试也用它保证起点确定）。 */
    fun clear() {
        synchronized(cache) { cache.clear() }
    }
}

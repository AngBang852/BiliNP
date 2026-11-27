package com.bilipnp.app.feature.unlock

/**
 * 搜索关键词归一化（2026-11-08 用户要求）。
 *
 * 用户原话：「资源搜索时能不能去掉名称里的括号和括号里的仅限什么地区，
 * 有些搜索字是繁体这会影响搜索准确性么？」
 *
 * 会。采集站的 `wd=` 是**字面匹配**，所以：
 * - `牧神记（仅限港澳台地区）` 会把括号和地区说明一起丢给站方 → 命中率接近 0；
 * - 繁体 `葬送的芙莉蓮` 在只收简体标题的站里搜不到。
 *
 * 这里做三件事：
 * 1. 去掉成对括号及其内容（中英文括号、书名号、方括号都算）；
 * 2. 去掉「仅限…地区」「…地区限定」这类地区尾巴；
 * 3. 繁体转简体（走系统 ICU 的 `Traditional-Simplified`，不自己维护字表）。
 */
internal object UnlockKeyword {

    /** 成对括号及其中内容（最多 24 字，避免误吃整句）。 */
    private val BRACKETS = Regex("""[（(【\[「『《][^）)】\]」』》]{0,24}[）)】\]」』》]""")

    /** 地区尾巴：`仅限港澳台地区` / `港澳台地区` / `限中国大陆`。 */
    private val REGION = Regex("""[（(]?\s*(仅限|限|仅供)?\s*[\u4e00-\u9fa5]{0,8}\s*地区\s*(限定|专享)?\s*[）)]?""")

    /** 分隔符统一成空格。 */
    private val SEPARATORS = Regex("""[·・:：\-—_|/\\,，。.、]+""")

    private val SPACES = Regex("""\s{2,}""")

    /** 归一化；结果为空时回退原文，避免把关键词清空。 */
    fun normalize(raw: String): String {
        val src = raw.trim()
        if (src.isEmpty()) return src
        var s = BRACKETS.replace(src, " ")
        s = REGION.replace(s, " ")
        s = SEPARATORS.replace(s, " ")
        s = SPACES.replace(s, " ").trim()
        s = toSimplified(s).trim()
        return s.ifEmpty { src }
    }

    /** 繁体 → 简体（系统 ICU，API 24+；失败原样返回）。 */
    fun toSimplified(s: String): String = runCatching {
        android.icu.text.Transliterator.getInstance("Traditional-Simplified").transliterate(s)
    }.getOrDefault(s)
}

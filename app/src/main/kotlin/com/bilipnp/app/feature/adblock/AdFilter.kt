package com.bilipnp.app.feature.adblock

/**
 * 去广告的**判定谓词** —— 纯逻辑，无 Android 依赖，可完整 JVM 单测。
 *
 * 语义独立重写自 bili-hook（BiliHook.java:678-728），判定面保持一致：
 * 误杀一张正常卡片比漏掉一条广告更伤 —— 推荐流里少一张广告用户无感，
 * 推荐流里丢一条正常视频用户立刻卸载。
 */
object AdFilter {

    /**
     * Pegasus（首页推荐流）卡片的 `card_type` 是否为广告位。
     *
     * 形态：`ad`（2 字符）/ `ad_*` 前缀 / 任意位置的 `_ad_`。
     * 全部**忽略大小写**，且不会误伤 `advert` 这类只以 "ad" 开头的普通词。
     */
    fun isPegasusAdCardType(cardType: String): Boolean {
        val length = cardType.length
        if (length == 2) return cardType.equals("ad", ignoreCase = true)
        if (length >= 3 && cardType.regionMatches(0, "ad_", 0, 3, ignoreCase = true)) return true
        var index = 0
        while (index <= length - 4) {
            if (cardType.regionMatches(index, "_ad_", 0, 4, ignoreCase = true)) return true
            index++
        }
        return false
    }

    /**
     * fastjson 的"真值"：Boolean 真 / 数字 1 / 字符串 "1"、"true"（忽略大小写）。
     * 其余（null、0、"0"、"yes"…）一律不是真。
     */
    fun isFastJsonTrue(value: Any?): Boolean = when (value) {
        is Boolean -> value
        is Number -> value.toInt() == 1
        is String -> value == "1" || value.equals("true", ignoreCase = true)
        else -> false
    }

    /**
     * 原始 JSON 卡片是否为广告：`is_ad` 真值 / 存在 `ad_info` 对象 / `card_type` 命中广告形态。
     */
    fun isPegasusRawJsonAd(values: Map<*, *>): Boolean {
        if (isFastJsonTrue(values["is_ad"])) return true
        if (values["ad_info"] is Map<*, *>) return true
        val cardType = values["card_type"]?.toString()
        if (cardType != null && isPegasusAdCardType(cardType)) return true
        if (cardType != null && cardType.equals("cm", ignoreCase = true)) return true
        // 2026-11-08 用户：「首页过滤推荐内容没过滤掉，还有带广告标识的游戏信息流卡片」——
        // 这类卡的广告标记不在 card_type，而在 card_goto（如 `ad_game` / `ad_web_s`）。
        // 只认 `ad` / `ad_*` / `*_ad*` 形态，`game` 这种正常 goto 不会被误杀。
        val cardGoto = values["card_goto"]?.toString()
        if (cardGoto != null && isPegasusAdCardType(cardGoto)) return true
        val goto = values["goto"]?.toString()
        if (goto != null && isPegasusAdCardType(goto)) return true
        return false
    }

    /**
     * brpc 卡片的 `ItemCase` 枚举名是否为广告位：`AD_*` / `*_AD` / 含 `_AD_`。
     */
    fun isAdCaseName(name: String): Boolean =
        name.startsWith("AD_") || name.endsWith("_AD") || name.contains("_AD_")

    /** protobuf 卡片类型枚举名是否为 CM（内容广告）。 */
    fun isCmName(name: String?): Boolean = name == "CM"

    /**
     * Relate.goto 是否为「相关推广」卡片（哔哩漫游 B 类批1，2026-10-13）。
     *
     * 上游语义：移除视频下方的相关推广 = 游戏 / 课程 / 会员购 / 创作推广。
     * `Relate.getGoto()` 在 7.4.0 classes12 实测存在（proto3 非空字符串）。
     * 已知形态：`game`（游戏）/ `course`（课程）/ `cheese`（课程旧形态）/
     * `mall`（会员购）。**未知 goto 一律保留**（宁可漏放，不可误杀）——
     * `av` 等正常卡片绝不能进来。
     */
    fun isPromoGoto(goto: String?): Boolean = when (goto) {
        "game", "course", "cheese", "mall" -> true
        else -> false
    }

    /**
     * 「移除视频下方所有内容」模式归一（批1，2026-10-14）。
     * 合法值：`off`（关）/ `nothing`（清空全部推荐）/ `only_av`（只保留普通视频）。
     * 任何未知/空值一律回落 `off`（宁可漏放，不可误杀）。
     */
    fun normalizeRelateMode(mode: String?): String = when (mode?.trim()?.lowercase()) {
        "nothing", "only_av" -> mode.trim().lowercase()
        else -> "off"
    }
}

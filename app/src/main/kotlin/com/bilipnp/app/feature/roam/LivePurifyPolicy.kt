package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「净化直播间浮窗」的勾选集合（2026-10-31）。
 *
 * 用户：「净化直播间浮窗有子页选项不应有开关」——上游 `purify_live_popups` 本来就是
 * **多选集合**（follow / wish / banner / giftStar / plusOne / reserve / gift / task / shoppingCard），
 * 本模块之前为了省事合成过一个 Bool（`roam.purify_live_popups`）。现在改回真正的多选。
 *
 * ## 只保留 7.4.0 上真有落点的 5 项
 *
 * 见 `JsonHookFeature.purifyLivePopups`：只有这 5 个字段在 7.4.0 的 `BiliLiveRoomInfo` 里存在。
 * 上游另外 4 项（plusOne / reserve / gift / task / shoppingCard）在本版本 dex 里没有对应字段，
 * **不放进菜单**（放进去就是空勾选框）。
 */
internal object LivePurifyPolicy {

    internal const val TITLE = "净化直播间浮窗"

    /** 新键：逗号分隔的 token 集合。 */
    internal const val KEY = Prefs.K_ROAM_LIVE_PURIFY_TYPES

    internal const val TOKEN_FOLLOW = "follow"
    internal const val TOKEN_WISHLIST = "wishlist"
    internal const val TOKEN_BANNER = "banner"
    internal const val TOKEN_GIFT_STAR = "gift_star"
    internal const val TOKEN_COMBO = "combo"

    // 2026-12-02 新版浮窗（9.21 实证）：礼物星球 / 活动卡片（右上角+右下角合并）/ 红包
    internal const val TOKEN_GIFT_PLANET = "gift_planet"
    internal const val TOKEN_ACTIVITY_CARD = "activity_card"
    internal const val TOKEN_RED_PACKET = "red_packet"
    /** 商品卡片（直播间浮窗里的带货卡片）。 */
    internal const val TOKEN_GOODS_CARD = "goods_card"

    /** 中文名 → token（顺序即子页显示顺序）。 */
    internal val TYPES: List<Pair<String, String>> = listOf(
        "关注引导卡" to TOKEN_FOLLOW,
        "心愿单卡" to TOKEN_WISHLIST,
        "横幅" to TOKEN_BANNER,
        "连击信息" to TOKEN_COMBO,
        "礼物星球" to TOKEN_GIFT_PLANET,
        "活动卡片" to TOKEN_ACTIVITY_CARD,
        "红包" to TOKEN_RED_PACKET,
        "商品卡片" to TOKEN_GOODS_CARD,
    )

    /** 全部 token（「全选」用）。 */
    internal val ALL: Set<String> = TYPES.map { it.second }.toSet()

    fun labelOf(token: String): String =
        TYPES.firstOrNull { it.second == token }?.first ?: token

    /** 入口行摘要：勾了几项 / 具体哪几项。 */
    fun summary(picked: Set<String>): String = when {
        picked.isEmpty() -> "未选择"
        picked.size == TYPES.size -> "全部（${TYPES.size} 项）"
        else -> picked.joinToString("、") { labelOf(it) }
    }

    /**
     * 当前生效的勾选集合。
     *
     * 兼容旧键：`roam.purify_live_popups`（Bool，曾经是一个开关）为 true 时视为「全选」，
     * 这样老用户升级后行为不变。**旧键只读不写**，一旦用户在子页里勾过就只看新键。
     */
    fun current(): Set<String> {
        val picked = Prefs.tokenSet(KEY)
        if (picked.isNotEmpty()) return picked.filter { it in ALL }.toSet()
        return if (Prefs.bool(Prefs.K_ROAM_PURIFY_LIVE_POPUPS, false)) ALL else emptySet()
    }

    /** 某个维度是否要清掉。 */
    fun wants(picked: Set<String>, token: String): Boolean = token in picked
}

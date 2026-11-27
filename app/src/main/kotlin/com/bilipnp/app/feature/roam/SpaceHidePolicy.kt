package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 「需要屏蔽的元素」候选表（2026-10-31：用户要求改成子页勾选）。
 *
 * 候选取自上游 `arrays.xml` 的 `biliroaming_space_entries` / `biliroaming_space_values`
 * （25 项，逐字对齐，**不要凭感觉改名**：`values` 是 `BiliSpace` 的字段名，
 * `JsonHookFeature.purifySpace` 直接 `setField(space, key, null)`）。
 *
 * 存储沿用旧键 [Prefs.K_ADBLOCK_SPACE_KEYS]（换行分隔）——
 * 消费点 `purifySpace` 已经按 `,`/`，`/`\n`/`、` 切分，不需要改一行。
 */
internal object SpaceHidePolicy {

    internal const val KEY = Prefs.K_ADBLOCK_SPACE_KEYS

    /** 中文名 → `BiliSpace` 字段名（顺序 = 上游数组顺序）。 */
    internal val TYPES: List<Pair<String, String>> = listOf(
        "分页：主页" to "tab.home",
        "分页：动态" to "tab.dynamic",
        "分页：投稿" to "tab.contribute",
        "分页：商品" to "tab.shop",
        "分页：追番" to "tab.bangumi",
        "分页：课堂" to "tab.cheese",
        "直播" to "liveEntry",
        "充电" to "chargeResult",
        "大航海" to "guard",
        "推广橱窗" to "adV2",
        "视频" to "archiveVideo",
        "专栏" to "article",
        "音频" to "audio",
        "最近追番" to "season",
        "最近投币" to "coinVideo",
        "最近点赞" to "recommendVideo",
        "最近追漫" to "followComicList",
        "玩的游戏" to "spaceGame",
        "课堂" to "cheeseVideo",
        "粉丝装扮" to "fansDress",
        "收藏夹" to "favoriteBox",
        "comic list" to "comicList",
        "ugc season list" to "ugcSeasonList",
        "数字藏品展现" to "contractResource",
        "NFT头像" to "nftShowModule",
    )

    internal val ALL: Set<String> = TYPES.map { it.second }.toSet()

    /** 当前勾选的字段名集合（兼容旧的逗号/换行混写）。 */
    fun current(): Set<String> =
        Prefs.string(KEY).split(',', '，', '\n', '、')
            .map { it.trim() }
            .filter { it.isNotEmpty() && it in ALL }
            .toSet()

    /** 写回（换行分隔，与 `purifySpace` 的切分口径一致）。 */
    fun save(picked: Collection<String>): Boolean =
        Prefs.putLocal(KEY, picked.filter { it in ALL }.joinToString("\n"))

    fun labelOf(token: String): String =
        TYPES.firstOrNull { it.second == token }?.first ?: token

    /** 入口行摘要。 */
    fun summary(raw: String?): String {
        val picked = raw.orEmpty().split(',', '，', '\n', '、')
            .map { it.trim() }.filter { it.isNotEmpty() }
        return when {
            picked.isEmpty() -> "未选择"
            picked.size >= TYPES.size -> "全部（${TYPES.size} 项）"
            else -> "已选 ${picked.size} 项"
        }
    }
}

package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次14 · 首页「热门四件 + 禁止自动刷新 + 屏蔽个性化推荐指引」的纯逻辑层（2026-10-17）。
 *
 * 上游归属（运行期 Xposed 侧 `patches/json/`）：
 * - 热门四件：`PegasusPatch.java:1177 getToRemovePopularIndexes(List<Card>)` → `:1053 filterPopular(PopularReply)`
 *   （逐卡判谓词、按索引**倒序** `reply.removeItems(i)`）；
 * - 禁止自动刷新：`PegasusPatch.java:748 shouldDisableAutoRefresh()` + `:761 customPegasusConfig(Config)`
 *   → `autoRefreshTimeByActive = -1L`、`autoRefreshTimeByAppear = -1L`（上游还写
 *   `autoRefreshTimeByBehavior` / `autoRefreshByBehavior`，那两条 `Versions.ge7_76_0()` 才有）；
 * - 屏蔽个性化推荐指引：`JSONPatch.java:203-205` → `data instanceof RecommendModeGuidanceConfig`
 *   且开关开启时 `return null`。
 *
 * 7.4.0 锚点实测（`_scratch/dxq.py`，逐条写在这里防下一个人重走）：
 * - `com.bapis.bilibili.app.show.popular.v1.PopularReply`（classes12.dex）：`getItemsList()` / `removeItems(int)`；
 *   **元素类型是 `com.bapis.bilibili.app.card.v1.Card`**（classes11.dex），不是 `popular.v1.Card`
 *   —— 上游签名里的 `Card` 在本版本指 `card/v1`。
 * - `card/v1/Card` 的 `has*` 方法全集里**有** `hasPopularTopEntrance()` / `hasHotTopic()` /
 *   `hasRcmdOneItem()` / `hasSmallCoverV5()` / `hasSmallCoverV5Ad()`；**没有 `hasTopicList()`**
 *   —— 「移除热门话题列表」在 7.4.0 要改写成 `hasHotTopic()`（等价语义：热门话题卡）。
 * - `card/v1/Base#getCardGoto()Ljava/lang/String;` 在位（两条 goto 前缀判据的基础）。
 * - `com.bilibili.pegasus.api.modelv2.Config`（classes4.dex）字段表里只有
 *   `autoRefreshTimeByActive J` / `autoRefreshTimeByAppear J` 两条刷新时间字段。
 * - `com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceConfig`（classes15.dex）在位。
 */
internal object HomeFilterPolicy {

    /** 站点号 64/65/66：`roam` 下 59..63 已被批次13（动态标签栏）占用。 */
    internal const val SITE_POPULAR = 64
    internal const val SITE_AUTO_REFRESH = 65
    internal const val SITE_GUIDANCE = 66

    internal const val SIG_POPULAR = "roam.home_popular_filter(PopularMoss.list)"
    internal const val SIG_AUTO_REFRESH = "roam.home_no_auto_refresh(BaseTMApiParser.d)"
    internal const val SIG_GUIDANCE = "roam.home_block_recommend_guidance(fastjson)"

    internal const val POPULAR_MOSS = "com.bapis.bilibili.app.show.popular.v1.PopularMoss"
    internal const val POPULAR_PKG = "com.bapis.bilibili.app.show.popular.v1"
    internal const val POPULAR_REPLY = "$POPULAR_PKG.PopularReply"
    internal const val POPULAR_REQ = "$POPULAR_PKG.PopularResultReq"
    internal const val POPULAR_LIST_METHOD = "list"
    internal const val REPLY_GET_ITEMS = "getItemsList"
    internal const val REPLY_REMOVE_ITEM = "removeItems"

    internal const val PARSER_CLASS = "com.bilibili.pegasus.api.BaseTMApiParser"
    internal const val PARSER_METHOD = "d"
    internal const val CONFIG_CLASS = "com.bilibili.pegasus.api.modelv2.Config"
    internal const val JSON_CONFIG_KEY = "config"
    internal const val FIELD_REFRESH_ACTIVE = "autoRefreshTimeByActive"
    internal const val FIELD_REFRESH_APPEAR = "autoRefreshTimeByAppear"

    /** 上游写 `-1L`（毫秒）表示「不自动刷新」。 */
    internal const val REFRESH_DISABLED = -1L

    internal const val GUIDANCE_CLASS =
        "com.bilibili.app.comm.list.widget.recommend.RecommendModeGuidanceConfig"

    /** 热门卡的 `base.cardGoto` 前缀（上游逐字：`up_rcmd` / `live`）。 */
    internal const val GOTO_UP_RCMD = "up_rcmd"
    internal const val GOTO_LIVE = "live"

    /** 命中原因（写进日志，便于真机核对是哪一条谓词杀的）。 */
    internal const val WHY_TOP = "top_entrance"
    internal const val WHY_TOPIC = "hot_topic"
    internal const val WHY_UP = "up_rcmd"
    internal const val WHY_LIVE = "live"

    /** 四个开关的取值快照。 */
    internal data class PopularFilter(
        val blockTopEntrance: Boolean,
        val blockTopicList: Boolean,
        val blockRcmdUp: Boolean,
        val blockLive: Boolean,
    ) {
        val any: Boolean get() = blockTopEntrance || blockTopicList || blockRcmdUp || blockLive
    }

    /** 宿主 Card 的可观测事实：反射读一次后交给纯函数判定，便于单测。 */
    internal data class CardFacts(
        val hasTopEntrance: Boolean,
        val hasHotTopic: Boolean,
        val rcmdGoto: String?,
        val smallCoverGoto: String?,
    )

    /** 本批六项的完整清单（site 64 的热门四件 + site 65 自动刷新 + site 66 推荐指引）。 */
    internal val KEYS = listOf(
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_TOP,
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_TOPIC,
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_UP,
        Prefs.K_ROAM_HOME_BLOCK_POPULAR_LIVE,
        Prefs.K_ROAM_HOME_NO_AUTO_REFRESH,
        Prefs.K_ROAM_HOME_BLOCK_RECOMMEND_GUIDANCE,
    )

    internal fun filterOf(
        top: Boolean = Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_POPULAR_TOP, false),
        topic: Boolean = Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_POPULAR_TOPIC, false),
        up: Boolean = Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_POPULAR_UP, false),
        live: Boolean = Prefs.bool(Prefs.K_ROAM_HOME_BLOCK_POPULAR_LIVE, false),
    ): PopularFilter = PopularFilter(top, topic, up, live)

    internal fun isRcmdUp(goto: String?): Boolean = goto?.startsWith(GOTO_UP_RCMD) == true

    internal fun isLive(goto: String?): Boolean = goto?.startsWith(GOTO_LIVE) == true

    /**
     * 上游四条谓词的**同序**判定（顺序照抄 `PegasusPatch.java:1227-1249`：
     * 顶部分类 → 热门话题 → 推荐 UP → 推荐直播），返回命中原因，未命中返回 null。
     */
    internal fun blockReason(facts: CardFacts, filter: PopularFilter): String? = when {
        filter.blockTopEntrance && facts.hasTopEntrance -> WHY_TOP
        filter.blockTopicList && facts.hasHotTopic -> WHY_TOPIC
        filter.blockRcmdUp && isRcmdUp(facts.rcmdGoto) -> WHY_UP
        filter.blockLive && isLive(facts.smallCoverGoto) -> WHY_LIVE
        else -> null
    }


    /** 待删索引，**倒序**（宿主 `removeItems(int)` 按下标删，正序会错位）。 */
    internal fun indexesToRemove(cards: List<CardFacts>, filter: PopularFilter): List<Int> =
        cards.indices.filter { blockReason(cards[it], filter) != null }.reversed()

    /** 开关开启时返回要写入的刷新时间值，关闭返回 null（调用方据此决定是否写）。 */
    internal fun disabledRefreshValue(enabled: Boolean): Long? = if (enabled) REFRESH_DISABLED else null

    /**
     * fastjson 面是否要「整条丢成 null」（上游 `JSONPatch.java:204` 的 `return null`）。
     * 只对 `RecommendModeGuidanceConfig` 且开关开启时成立；其余类一律放行。
     */
    internal fun shouldDropGuidance(className: String?, enabled: Boolean): Boolean =
        enabled && className == GUIDANCE_CLASS

    internal fun describe(filter: PopularFilter): String = buildList {
        if (filter.blockTopEntrance) add("top")
        if (filter.blockTopicList) add("topic")
        if (filter.blockRcmdUp) add("up")
        if (filter.blockLive) add("live")
    }.let { if (it.isEmpty()) "off" else it.joinToString("+") }

    /** KDoc/日志用：把 7.4.0 与上游的差异一句话说清。 */
    internal fun versionNote(): String =
        "7.4.0: Card.hasTopicList 不存在→用 hasHotTopic；Config 只有 autoRefreshTimeByActive/ByAppear 两条"
}

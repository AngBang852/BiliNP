package com.bilipnp.app.feature.roam

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.feature.roam.HomeCardFilter.CardFacts
import com.bilipnp.app.feature.roam.HomeCardFilter.CompiledRegexes
import com.bilipnp.app.feature.roam.HomeCardFilter.Config
import org.json.JSONObject

/**
 * home_filter 的配置读取与**宿主卡 JSON 字段映射**。
 *
 * 字段名全部核验自上游 `PegasusPatch.java` JSONObject 变体（逐字面）：
 * `title` / `rcmd_reason` / `cover_left_text_1` / `player_args`→`duration` /
 * `args`→`up_id`·`up_name`·`rname`·`tname`；
 * `card_goto` / `card_type` / `goto` 为上游 JSONPatch 的 pegasus 卡标准键。
 *
 * 配置存于模块侧 SP（`roam.home.*`，均在 K_ROAM_PREFIX 白名单内，可被推送通道更新）。
 * 所有键缺省 = 关：没有配置任何关键词/阈值时过滤器**零动作**。
 */
object HomeFilterConfig {

    // ★ 这 13 个键全部落在 `Prefs.K_ROAM_PREFIX`（"roam."）白名单内，所以 `putLocal` 放行；
    //   它们**不在** `Prefs.DEFAULTS` 里，因此读侧一律按「缺省 = 关」处理（[isConfigured]）。
    //   可见性从 private 提到 internal：菜单（`ModuleMenu`）要拿这些键建编辑行 —— 之前这 13 个键
    //   在 UI 上**完全没有入口**，用户只能靠导入配置文件才能用上首页过滤（评审 P1「反向缺口」）。
    internal const val KEY_TYPES = "roam.home.types"

    /** 按类型过滤的开关（默认开：配了类型就生效；关掉 = 保留选择但不参与过滤）。 */
    internal const val KEY_TYPES_ENABLED = "roam.home.types_enabled"

    // ★ 2026-10-19 用户定案：把「低播放 / 短时长 / 长时长」三个单阈值换成**开关 + 上限/下限区间**
    //   （按时长 / 按播放量 / 按评论数）。旧键 `roam.home.low_play` / `short_dur` / `long_dur`
    //   不再被读取 —— 菜单里没有入口的键留着生效只会让人困惑，代码里也没有它们的位置。
    internal const val KEY_DUR_FILTER = "roam.home.dur_filter"
    internal const val KEY_DUR_RANGE = "roam.home.dur_range"
    internal const val KEY_PLAY_FILTER = "roam.home.play_filter"
    internal const val KEY_PLAY_RANGE = "roam.home.play_range"
    internal const val KEY_COMMENT_FILTER = "roam.home.comment_filter"
    internal const val KEY_COMMENT_RANGE = "roam.home.comment_range"
    internal const val KEY_LIKE_FILTER = "roam.home.like_filter"
    internal const val KEY_LIKE_RANGE = "roam.home.like_range"
    internal const val KEY_TITLE = "roam.home.title"
    internal const val KEY_TITLE_REGEX = "roam.home.title_regex"
    internal const val KEY_REASON = "roam.home.reason"
    internal const val KEY_REASON_REGEX = "roam.home.reason_regex"
    internal const val KEY_UP = "roam.home.up"
    internal const val KEY_UP_REGEX = "roam.home.up_regex"
    internal const val KEY_UIDS = "roam.home.uids"
    internal const val KEY_CATEGORIES = "roam.home.categories"

    /** 运行期见过的分区名（`args.rname`）——分区勾选列表的数据源，随首页刷新自动累积。 */
    internal const val KEY_SEEN_RNAMES = "roam.home.seen_rnames"
    internal const val KEY_CHANNELS = "roam.home.channels"

    /**
     * 关键词四组各自的开关（2026-10-22 用户：与关注页一致，四行都要有开关）。
     * 默认开 = 配了就生效；关掉 = 保留内容但不参与过滤。
     */
    internal const val KEY_KW_TITLE_ENABLED = "roam.home.kw_title_enabled"
    internal const val KEY_KW_UP_ENABLED = "roam.home.kw_up_enabled"
    internal const val KEY_KW_CATEGORIES_ENABLED = "roam.home.kw_categories_enabled"
    internal const val KEY_KW_CHANNELS_ENABLED = "roam.home.kw_channels_enabled"

    /** 逗号/顿号/换行分隔的字符串集。 */
    private fun split(sp: android.content.SharedPreferences, key: String): Set<String> =
        runCatching {
            stringOf(sp, key)
                ?.split(',', '，', '\n', '、')
                ?.map { it.trim() }
                ?.filter { it.isNotEmpty() }
                ?.toSet()
        }.getOrNull() ?: emptySet()

    /**
     * 旧配置可能把布尔存成 String（手工导入 / 旧版本 putLocalFromText 的类型推断），
     * `SharedPreferences.getBoolean` 会抛 ClassCastException 把整条首页过滤打挂。
     * 这里做容错读取：Boolean 原样，String "true/false" 归一，其它回落默认值。
     */
    private fun boolOf(sp: android.content.SharedPreferences, key: String, default: Boolean): Boolean =
        runCatching { sp.getBoolean(key, default) }.getOrElse {
            when (val raw = runCatching { sp.all[key] }.getOrNull()) {
                is Boolean -> raw
                is String -> raw.equals("true", ignoreCase = true)
                is Number -> raw.toInt() != 0
                else -> default
            }
        }

    /** 字符串读取容错：非 String 存值转成文本（旧导入可能把数字写成 Int/Long）。 */
    private fun stringOf(sp: android.content.SharedPreferences, key: String): String? =
        runCatching { sp.getString(key, null) }.getOrElse {
            runCatching { sp.all[key]?.toString() }.getOrNull()
        }

    /**
     * 缓存：配置代次 + 解析结果 + 编译后的正则。
     *
     * ★ 2026-12-14 性能修复（真机热点统计）：`PegasusResponse#getItems` 单次调用
     *   我们自己就要花 **13ms**（90 次 = 1.2 秒），`PegasusResponseWrapper#getItems`
     *   15ms（51 次 = 0.77 秒）—— 全是这里每次重读 20+ 个 SP 键 + 重编正则造成的。
     *   首页过滤是每页/每帧都会进的路径，必须按 [Prefs.generation] 缓存。
     */
    internal class Cached(
        val generation: Long,
        val config: Config,
        val regexes: CompiledRegexes,
    )

    @Volatile
    private var cached: Cached? = null

    /** 取当前配置与正则（同一快照，保证两者一致）。 */
    internal fun readCached(ctx: Context): Cached {
        val gen = Prefs.generation
        cached?.let { if (it.generation == gen) return it }
        val config = read(ctx)
        val fresh = Cached(gen, config, compileRegexes(config))
        cached = fresh
        return fresh
    }

    fun read(ctx: Context): Config {
        // ★★ 2026-12-04 修（首页过滤「从未生效」的第一根因）：
        //   原来这里是 `ctx.getSharedPreferences("bilipnp", …)`，而当调用方传进来的是
        //   **宿主 Application Context**（`RoamFeature.install(xp, cl, appContext)` /
        //   `HomeFeedConvertFeature`）时，读到的是**宿主进程**的 `shared_prefs/bilipnp.xml`；
        //   菜单写入走 `Prefs`，而 `Prefs.init` 已经改成统一用**模块自己的 Context**
        //   （见 `Prefs.init` 的 `createPackageContext(MODULE_PKG)`）⇒ 两份文件互不相干。
        //   结果：菜单里勾了「广告」，`isConfigured()` 仍恒为 false，整条首页过滤零动作，
        //   而且日志里只会看到「configured=false」，看起来像"用户没配"。
        //
        //   现在优先走 `Prefs`（与写入同一份 SP）；`Prefs` 尚未初始化时（极端早调用）才落回原路径。
        val sp = runCatching { Prefs.checkedBackupStore() }.getOrNull()
            ?: ctx.getSharedPreferences("bilipnp", Context.MODE_PRIVATE)
        return Config(
            // 存储的是上游 16 个 value（勾选=隐藏）；这里展开成宿主卡 token（`ad`/`pgc`…），
            // 老配置里直接写的 token 原样保留 —— 展开表见 [HomeRecommendTypePolicy.TOKENS]。
            // ★ 2026-11-29 用户：菜单里勾选类型就该过滤，不能再被隐藏的
            //   `types_enabled` 旧键拦住（该键没有 UI 入口，之前测试残留 false 导致
            //   用户明明勾了「广告」却完全不过滤）。勾选即启用；旧键只保留兼容，不参与判定。
            filterTypes = HomeRecommendTypePolicy.expand(
                HomeRecommendTypePolicy.parse(stringOf(sp, KEY_TYPES)),
            ),
            // 三道区间过滤：开关关 = null = 不过滤（开关在菜单里，紧挨着就是上限/下限输入行）。
            durationRange = if (boolOf(sp, KEY_DUR_FILTER, false)) {
                HomeRangeFilter.parse(stringOf(sp, KEY_DUR_RANGE))
            } else {
                null
            },
            playRange = if (boolOf(sp, KEY_PLAY_FILTER, false)) {
                HomeRangeFilter.parse(stringOf(sp, KEY_PLAY_RANGE))
            } else {
                null
            },
            commentRange = if (boolOf(sp, KEY_COMMENT_FILTER, false)) {
                HomeRangeFilter.parse(stringOf(sp, KEY_COMMENT_RANGE))
            } else {
                null
            },
            likeRange = if (boolOf(sp, KEY_LIKE_FILTER, false)) {
                HomeRangeFilter.parse(stringOf(sp, KEY_LIKE_RANGE))
            } else {
                null
            },
            titleKeywords = if (boolOf(sp, KEY_KW_TITLE_ENABLED, true)) split(sp, KEY_TITLE) else emptySet(),
            titleRegex = boolOf(sp, KEY_TITLE_REGEX, false),
            reasonKeywords = split(sp, KEY_REASON),
            reasonRegex = boolOf(sp, KEY_REASON_REGEX, false),
            upNames = if (boolOf(sp, KEY_KW_UP_ENABLED, true)) split(sp, KEY_UP) else emptySet(),
            upRegex = boolOf(sp, KEY_UP_REGEX, false),
            uids = split(sp, KEY_UIDS).mapNotNull { it.toLongOrNull() }.toSet(),
            categories = if (boolOf(sp, KEY_KW_CATEGORIES_ENABLED, true)) {
                split(sp, KEY_CATEGORIES)
            } else {
                emptySet()
            },
            channels = if (boolOf(sp, KEY_KW_CHANNELS_ENABLED, true)) split(sp, KEY_CHANNELS) else emptySet(),
        )
    }

    /** 两个正则模式开关任一开启，或普通模式有关键词时才有编译动作。 */
    fun compileRegexes(config: Config): CompiledRegexes = CompiledRegexes(
        title = HomeCardFilter.compile(config.titleKeywords, config.titleRegex),
        reason = HomeCardFilter.compile(config.reasonKeywords, config.reasonRegex),
        up = HomeCardFilter.compile(config.upNames, config.upRegex),
    )

    /** 是否配置了任何过滤条件（全空 = 过滤器零动作）。 */
    fun isConfigured(config: Config): Boolean =
        config.filterTypes.isNotEmpty() ||
            config.durationRange != null || config.playRange != null ||
            config.commentRange != null || config.likeRange != null ||
            config.titleKeywords.isNotEmpty() || config.reasonKeywords.isNotEmpty() ||
            config.upNames.isNotEmpty() || config.uids.isNotEmpty() ||
            config.categories.isNotEmpty() || config.channels.isNotEmpty()

    /** 从 pegasus 卡 JSON 抽取中立事实（键名核验见类注释）。 */
    fun factsFromJson(item: JSONObject): CardFacts {
        val args = item.optJSONObject("args")
        val playerArgs = item.optJSONObject("player_args")
        return CardFacts(
            cardGoto = item.optString("card_goto").ifEmpty { null },
            cardType = item.optString("card_type").ifEmpty { null },
            goTo = item.optString("goto").ifEmpty { null },
            title = item.optString("title").ifEmpty { null },
            reason = item.optString("rcmd_reason").ifEmpty { null },
            upName = args?.optString("up_name")?.ifEmpty { null },
            uid = args?.optLong("up_id") ?: 0L,
            coverLeftText = item.optString("cover_left_text_1").ifEmpty { null },
            coverRightText = item.optString("cover_right_text_1").ifEmpty { null },
            durationSec = playerArgs?.optInt("duration") ?: 0,
            likeCount = extractLikeCount(item),
            category = args?.optString("rname")?.ifEmpty { null },
            channel = args?.optString("tname")?.ifEmpty { null },
        )
    }

    /**
     * 从卡片 JSON 里取点赞数（2026-10-22 用户新增「按点赞数过滤」）。
     *
     * 宿主 `BasicIndexItem` 没有直接的点赞字段，但卡片 JSON 里带 `three_point_v4.like_button.count`
     * （`LikeButtonItem.count`，classes4 实测）。兼容三种形态：
     * ① `three_point_v4.like_button.count`；② `three_point` 数组里 type 含 like 的项；③ 平的 `like` 键。
     * 取不到返回 -1 —— 判定侧对负数一律「不参与」（宁漏勿误杀）。
     */
    fun extractLikeCount(item: JSONObject): Long {
        runCatching {
            val c = item.optJSONObject("three_point_v4")
                ?.optJSONObject("like_button")?.optLong("count", 0L) ?: 0L
            if (c > 0) return c
        }
        runCatching {
            val arr = item.optJSONArray("three_point") ?: return@runCatching
            for (k in 0 until arr.length()) {
                val o = arr.optJSONObject(k) ?: continue
                if (o.optString("type").contains("like", true)) {
                    val c = o.optLong("count", 0L)
                    if (c > 0) return c
                }
            }
        }
        runCatching {
            val c = item.optLong("like", 0L)
            if (c > 0) return c
        }
        return -1L
    }
}

package com.bilipnp.app.feature.roam

import com.bilipnp.app.core.config.Prefs

/**
 * 批次16「竖屏模式视频过滤」的纯逻辑（菜单标题上游 `filter_story`）。
 *
 * 上游实现：`patches\json\PegasusPatch.java:1339 filterStory(StoryFeedResponse)`——
 * `Set<String> filterTypes = Settings.FilterStory.get()`，逐条
 * `items.removeIf { isTypeMatchedStory(story, filterTypes) || … }`，其中
 * `isTypeMatchedStory` 逐字：
 * ```
 * if (filterTypes.isEmpty()) return false;
 * String aGoto = story.getGoto();
 * if (TextUtils.isEmpty(aGoto)) return false;
 * for (String type : filterTypes) if (aGoto.contains(type)) return true;
 * return false;
 * ```
 * ⇒ **按 `StoryDetail.goto` 的子串命中过滤**，类型集合为空 = 不过滤。
 *
 * 7.4.0 锚点实测（dxq.py，classes6.dex）：
 * - `Lcom/bilibili/video/story/api/StoryFeedResponse;`：`getItems()Ljava/util/List;`（0x11 public）、
 *   `getData()…$Data;`；`…$Data;`：`getItems()Ljava/util/List;`、`setItems(Ljava/util/List;)V`；
 * - `Lcom/bilibili/video/story/StoryDetail;`：`getGoto()Ljava/lang/String;`、`getTitle()`、
 *   `getOwner()`、`getAid()J`。
 * ⇒ 上游用的 `com.bilibili.pegasus.api.modelv2.StoryFeedResponse` 在 7.4.0 **不存在**（0 hit），
 * 但宿主自有的 `com.bilibili.video.story.api.StoryFeedResponse` 结构等价可用（同样有 items + goto）。
 *
 * 与上游的差异（如实写明）：
 * - 上游还联动「首页过滤」的播放量/时长/UP/uid/标题关键词（`HomeFilterApplyToStory`），
 *   本模块只搬「按类型过滤」这一段，其余维度沿用「首页 → 过滤推荐内容」的既有实现（视频下方）
 *   ——故菜单小字标注为按类型过滤，不假装全量。
 * - 上游菜单是类型多选，本模块用「每行一个类型片段」的文本清单（与模块内其他文本清单一致）。
 */
internal object StoryFilterPolicy {

    internal const val SITE = 104
    internal const val SIG_ITEMS = "roam.story_filter(StoryFeedResponse.getItems)"
    internal const val SIG_DATA_ITEMS = "roam.story_filter(StoryFeedResponse\$Data.getItems)"

    internal const val HOST_CLASS = "com.bilibili.video.story.api.StoryFeedResponse"
    internal const val HOST_DATA_CLASS = "com.bilibili.video.story.api.StoryFeedResponse\$Data"
    internal const val DETAIL_CLASS = "com.bilibili.video.story.StoryDetail"

    internal const val METHOD_ITEMS = "getItems"
    internal const val DETAIL_GET_GOTO = "getGoto"

    /** 类型清单的配置键。 */
    internal val KEYS = listOf(Prefs.K_VIDEO_STORY_TYPES)

    /** 分隔符与「首页过滤关键词」同族：换行/半角逗号/全角逗号/顿号/分号。 */
    private val SPLITTERS = charArrayOf('\n', ',', '，', '、', ';', '；')

    internal fun parseTypes(raw: String?): List<String> =
        (raw ?: "")
            .split(*SPLITTERS)
            .map { it.trim() }
            .filter { it.isNotEmpty() }
            .distinct()

    internal fun types(): List<String> = parseTypes(Prefs.string(Prefs.K_VIDEO_STORY_TYPES))

    /** 上游逐字：goto 为空不命中；`goto.contains(type)` 命中即过滤。 */
    internal fun isBlocked(goto: String?, types: List<String>): Boolean {
        if (goto == null || goto.isEmpty()) return false
        return types.any { goto.contains(it) }
    }

    internal fun describe(types: List<String>): String =
        if (types.isEmpty()) "off" else "types=" + types.joinToString("|")

    /**
     * 版本说明（单测守护）：宿主事实必须与 dxq 取证一致。
     */
    internal fun versionNote(): String =
        "7.4.0: $HOST_CLASS#$METHOD_ITEMS 与 $DETAIL_CLASS#$DETAIL_GET_GOTO 在位；" +
            "上游的 com.bilibili.pegasus.api.modelv2.StoryFeedResponse 在本版本不存在"
}

package com.bilipnp.app.core.update

import org.json.JSONObject
import java.time.LocalDate

/**
 * 公告清单的**纯逻辑**：解析、校验、过期过滤（2026-12-17）。
 *
 * ## 清单格式（`update/announcement.json`，三个仓库同路径）
 *
 * ```json
 * {
 *   "schema": 1,
 *   "items": [
 *     {
 *       "id": "20261220-01",
 *       "title": "公告标题",
 *       "content": "正文，可换行",
 *       "level": "info",
 *       "publishedAt": "2026-12-20",
 *       "expiresAt": "2026-12-31"
 *     }
 *   ]
 * }
 * ```
 *
 * 作者发公告 = 在 `items` 里加一条（`id` 唯一）、推三个仓库；客户端下一次检查就拉到。
 * 没有公告时 `items` 留空数组即可。
 *
 * ## 校验口径（与 `UpdateFeed` 同一套「宁可少显示，不显示错的」）
 *
 * - `schema` 必须恰好 1，类型必须是 JSON 整数；
 * - `id` / `title` / `content` 任一为空 → 跳过该条（缺 id 无法做「已读」去重）；
 * - 同 id 只保留第一条；
 * - `expiresAt`（YYYY-MM-DD）早于今天 → 过滤掉；
 * - `level` 只认 `important`，其余一律 `info`；
 * - 单条文本截断（标题 60 / 正文 1500），最多 10 条。
 *
 * `today` 作为参数传入（默认取系统日期），方便单测固定日期。
 */
internal object AnnouncementFeed {

    const val SCHEMA = 1
    const val MAX_ITEMS = 10
    const val MAX_ID_CHARS = 64
    const val MAX_TITLE_CHARS = 60
    const val MAX_CONTENT_CHARS = 1500
    const val MAX_DATE_CHARS = 20

    const val LEVEL_INFO = "info"
    const val LEVEL_IMPORTANT = "important"

    data class Item(
        val id: String,
        val title: String,
        val content: String,
        val level: String,
        val publishedAt: String,
        val expiresAt: String,
    )

    /**
     * 解析一份公告清单。
     *
     * @return null = 不是有效清单（格式/schema 不对）；空列表 = 有效清单但没有公告
     */
    fun parse(raw: String?, today: String = LocalDate.now().toString()): List<Item>? {
        if (raw.isNullOrBlank() || raw.length > 64 * 1024) return null
        val root = runCatching { JSONObject(raw) }.getOrNull() ?: return null
        if ((root.opt("schema") as? Int) != SCHEMA) return null
        val arr = root.optJSONArray("items") ?: return emptyList()
        val out = mutableListOf<Item>()
        val seen = mutableSetOf<String>()
        for (i in 0 until minOf(arr.length(), MAX_ITEMS)) {
            val o = arr.optJSONObject(i) ?: continue
            val id = o.optString("id").trim().take(MAX_ID_CHARS)
            val title = o.optString("title").trim().take(MAX_TITLE_CHARS)
            val content = o.optString("content").trim().take(MAX_CONTENT_CHARS)
            if (id.isEmpty() || title.isEmpty() || content.isEmpty()) continue
            if (!seen.add(id)) continue
            val expiresAt = o.optString("expiresAt").trim().take(MAX_DATE_CHARS)
            if (expiresAt.isNotEmpty() && expiresAt < today) continue
            val level = if (o.optString("level").trim().lowercase() == LEVEL_IMPORTANT) LEVEL_IMPORTANT else LEVEL_INFO
            out += Item(
                id = id,
                title = title,
                content = content,
                level = level,
                publishedAt = o.optString("publishedAt").trim().take(MAX_DATE_CHARS),
                expiresAt = expiresAt,
            )
        }
        return out
    }

    /** 本地日期推进后，缓存里的公告是否已过期（界面读取缓存时用）。 */
    fun isExpired(item: Item, today: String = LocalDate.now().toString()): Boolean =
        item.expiresAt.isNotEmpty() && item.expiresAt < today
}
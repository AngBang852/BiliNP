package com.bilipnp.app.feature.roam

import org.json.JSONObject

/**
 * 已下载视频的「元数据解析层」（只依赖 `org.json`，JVM 可单测）。
 *
 *  `Xj.java` 的构造器把这件事做在对话框里：
 * 两级遍历下载根目录 → 读每个二级目录的 [VideoExportPolicy.ENTRY_FILE] → 解析出
 * `page_data.part`（分P名）、`ep.index_title`（番剧集名）、`title`（视频标题）等，
 * 凑成一个列表项（`Uj`）。这里只保留**展示所需**的那几个字段，解析失败就返回 null
 * （当前实现是 catch 住异常并打一条日志，然后跳过这一项）。
 *
 * `entry.json` 是宿主自己的下载元数据格式，7.4.0 仍在用（classes6/classes9.dex
 * 里都能扫到该文件名字符串与 "download directory %s is empty" 一类日志）。
 */
internal data class ExportEntry(
    /** 目标文件夹名（一级目录名， `file4.getParentFile().getName()`）。 */
    val folderName: String,

    /** 标题（`title`，缺失时回落分P名/目录名）。 */
    val title: String,

    /** 分P名或番剧集名（`page_data.part` / `ep.index_title` / `ep.index`）。 */
    val part: String?,
)

internal object VideoExportCatalog {

    /** 解析一个二级目录的 `entry.json`；拿不到有效内容返回 null（调用方跳过该项）。 */
    internal fun parseEntry(json: String?, folderName: String): ExportEntry? {
        val folder = VideoExportPolicy.sanitizeFolderName(folderName)
        if (json.isNullOrBlank()) return null
        val root = runCatching { JSONObject(json) }.getOrNull() ?: return null

        val pageData = root.optJSONObject("page_data")
        val ep = root.optJSONObject("ep")

        val pagePart = pageData?.optString("part")?.trim()?.takeIf { it.isNotEmpty() }
        val epTitle = ep?.let { e ->
            e.optString("index_title").trim().takeIf { it.isNotEmpty() }
                ?: e.optString("index").trim().takeIf { it.isNotEmpty() }
        }
        val part = pagePart ?: epTitle

        val rawTitle = root.optString("title").trim()
        val title = rawTitle.takeIf { it.isNotEmpty() } ?: part ?: folder

        // 标题与分P重复时不再重复显示（很多人下载的单P视频两者一模一样）。
        val shownPart = part?.takeIf { it != title }
        return ExportEntry(folderName = folder, title = title, part = shownPart)
    }

    /** 对话框里的列表项文案（当前实现是纯标题列表，这里补上序号与分P，并做长度收敛）。 */
    internal fun label(index: Int, entry: ExportEntry): String {
        val head = "$index. ${entry.title}"
        val withPart = entry.part?.let { "$head · $it" } ?: head
        return if (withPart.length <= VideoExportPolicy.MAX_LABEL) {
            withPart
        } else {
            withPart.take(VideoExportPolicy.MAX_LABEL - 1) + "…"
        }
    }

    /** 日志用描述：只记目录名与"有没有分P"，不记标题正文。 */
    internal fun describe(entry: ExportEntry): String =
        "folder=${entry.folderName} hasPart=${entry.part != null} titleLen=${entry.title.length}"
}

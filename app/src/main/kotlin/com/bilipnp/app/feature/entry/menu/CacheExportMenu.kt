package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.offline.CacheExport

/**
 * 「杂项 → 缓存视频导出」页。
 *
 * 列表来自 [CacheExport.scan]（扫宿主 `download/` 目录），勾选后按所选方式导出到
 * `Download/BiliNP/`。导出方式两种：
 * - **原样导出**：分片 + 字幕 + 弹幕 + 封面整目录拷出（无损，播放器可播分片）；
 * - **合成单文件 MP4**：`MediaExtractor` + `MediaMuxer` 重封装，失败自动回落原样导出。
 */
internal object CacheExportMenu {

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        val items = runCatching { CacheExport.scan(ctx) }.getOrDefault(emptyList())
        // ★ 勾选列表的「值」就是显示文案本身（宿主 CheckList 只回传文案），
        //   所以这里用 `序号. 标题（大小）` 生成**唯一**标签，导出时按标签反查条目。
        val labelOf: Map<String, CacheExport.Item> = items.mapIndexed { index, item ->
            val mb = item.sizeBytes / 1024 / 1024
            val label = "${index + 1}. ${item.title.take(48)}（${mb}MB）"
            label to item
        }.toMap()
        MenuKit.section(screen, ctx, cl, "") { sink ->
            sink(
                MenuKit.radioSubRow(
                    ctx, cl, Prefs.K_OFFLINE_EXPORT_MODE,
                    "导出方式",
                    arrayOf<CharSequence>(
                        "原样导出（分片+字幕+弹幕）",
                        "合成单文件 MP4",
                    ),
                    arrayOf<CharSequence>("raw", "mp4"),
                    read = { Prefs.string(Prefs.K_OFFLINE_EXPORT_MODE, CacheExport.Mode.RAW.value) },
                    bodyTitle = "",
                ) { picked -> Prefs.putLocal(Prefs.K_OFFLINE_EXPORT_MODE, picked) },
            )

            if (items.isEmpty()) {
                sink(
                    MenuKit.actionRow(
                        ctx, cl, "cache_export_empty",
                        "没有已完成的缓存",
                        "先在 B 站里缓存视频，再回来导出",
                    ) { MenuKit.toast(ctx, "缓存目录为空：${CacheExport.root(ctx).absolutePath}") },
                )
            }

            sink(
                MenuKit.checkListBody(
                    MenuKit.PAGE_CACHE_EXPORT,
                    items = {
                        val picked = pickedLabels()
                        labelOf.keys.map { label -> label to (label in picked) }
                    },
                    emptyText = "没有已完成的缓存",
                    onSave = { picked ->
                        Prefs.putLocal(Prefs.K_OFFLINE_EXPORT_PICKED, picked.joinToString("\n"))
                    },
                ),
            )

            sink(
                com.bilipnp.app.ui.nativeui.UiNode.Buttons(
                    title = "",
                    key = "cache_export_run",
                    summary = "已选 ${pickedLabels().count { it in labelOf }} 项",
                    items = listOf(
                        com.bilipnp.app.ui.nativeui.UiNode.Buttons.Item(label = "导出选中项") {
                            runExport(ctx, labelOf)
                        },
                    ),
                ),
            )
        }
    }

    /** 勾选保存的是列表文案（见 [fill] 里的 labelOf 映射）。 */
    private fun pickedLabels(): Set<String> =
        Prefs.string(Prefs.K_OFFLINE_EXPORT_PICKED, "")
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun runExport(ctx: Context, labelOf: Map<String, CacheExport.Item>) {
        val picked = pickedLabels()
        val targets = labelOf.filterKeys { it in picked }.values.toList()
        if (targets.isEmpty()) {
            MenuKit.toast(ctx, "先在列表里勾选要导出的视频")
            return
        }
        val mode = CacheExport.Mode.of(Prefs.string(Prefs.K_OFFLINE_EXPORT_MODE, "raw"))
        MenuKit.toast(ctx, "开始导出 ${targets.size} 项…")
        Thread {
            var ok = 0
            var failed = 0
            for (item in targets) {
                val result = CacheExport.export(ctx, item, mode)
                Logger.i("offline", "export ${item.id}: $result")
                if (result.startsWith("导出失败")) failed++ else ok++
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                MenuKit.toast(ctx, "导出完成：成功 $ok，失败 $failed（Download/BiliNP）")
            }
        }.start()
    }
}

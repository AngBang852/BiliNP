package com.bilipnp.app.feature.entry.menu

import android.content.Context
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.feature.offline.CacheExport
import com.bilipnp.app.ui.nativeui.UiNode
import java.util.concurrent.atomic.AtomicBoolean

/**
 * 「杂项 → 缓存视频导出」页。
 *
 * 列表来自 [CacheExport.scan]（扫宿主 `download/` 目录），勾选后按所选方式导出到
 * `Download/BiliNP/`。导出方式两种：
 * - **原样导出**：分片 + 字幕 + 弹幕 + 封面按原目录结构拷出（无损，播放器可播分片）；
 * - **合成单文件 MP4**：`MediaExtractor` + `MediaMuxer` 重封装，失败自动回落原样导出。
 *
 * 列表在后台扫描并缓存 10s；勾选项持久化的是 [CacheExport.Item.id]（`avid/c_xxx` 相对路径），
 * 不是显示文案，因此重新扫描后顺序/大小变化也不会错位。
 */
internal object CacheExportMenu {

    /** 异步扫描/导出完成后让 ShellView 重绘当前页（由 ShellView 绑定/解绑）。 */
    @Volatile var hook: (() -> Unit)? = null

    private const val SCAN_TTL_MS = 10_000L

    @Volatile private var cachedRootKey = ""
    @Volatile private var cachedItems: List<CacheExport.Item> = emptyList()
    @Volatile private var scannedAt = 0L
    @Volatile private var scanning = false
    private val exporting = AtomicBoolean(false)

    private fun rootKey(ctx: Context): String =
        runCatching { CacheExport.root(ctx).absolutePath }.getOrDefault("")

    /** 走 10s 内存缓存 + 后台扫描，避免每次重绘都在主线程扫目录/解析 JSON。 */
    private fun itemsFor(ctx: Context): List<CacheExport.Item> {
        val key = rootKey(ctx)
        val now = android.os.SystemClock.elapsedRealtime()
        if (key == cachedRootKey && now - scannedAt < SCAN_TTL_MS) return cachedItems
        if (key != cachedRootKey) {
            cachedRootKey = key
            cachedItems = emptyList()
            scannedAt = 0L
        }
        startScan(ctx)
        return cachedItems
    }

    private fun startScan(ctx: Context) {
        if (scanning) return
        scanning = true
        Thread({
            val list = runCatching { CacheExport.scan(ctx) }.getOrDefault(emptyList())
            cachedItems = list
            scannedAt = android.os.SystemClock.elapsedRealtime()
            scanning = false
            runCatching { hook?.invoke() }
        }, "bilipnp-cache-export-scan").apply { isDaemon = true }.start()
    }

    private fun invalidateScan() {
        scannedAt = 0L
        cachedItems = emptyList()
        cachedRootKey = ""
    }

    fun fill(screen: Any, ctx: Context, cl: ClassLoader) {
        val items = itemsFor(ctx)
        val scanningNow = scanning
        // 勾选列表的「值」是显示文案（宿主 CheckList 只回传文案），
        // 所以这里用 `序号. 标题（大小）` 生成**唯一**标签，导出时按标签反查条目；
        // 真正持久化的是 Item.id，见 [pickedIds] / onSave。
        val labelOf: Map<String, CacheExport.Item> = items.mapIndexed { index, item ->
            val mb = item.sizeBytes / 1024 / 1024
            val label = "${index + 1}. ${item.displayName.take(48)}（${mb}MB）"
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
                if (scanningNow) {
                    sink(UiNode.Note("正在扫描缓存…", key = "cache_export_scanning", inCard = true))
                } else {
                    sink(
                        MenuKit.actionRow(
                            ctx, cl, "cache_export_empty",
                            "没有已完成的缓存",
                            "先在 B 站里缓存视频，再回来导出",
                        ) { MenuKit.toast(ctx, "缓存目录为空：${CacheExport.root(ctx).absolutePath}") },
                    )
                }
            }

            if (items.isNotEmpty()) {
                sink(
                    MenuKit.checkListBody(
                        MenuKit.PAGE_CACHE_EXPORT,
                        items = {
                            val picked = pickedIds()
                            labelOf.keys.map { label -> label to (labelOf.getValue(label).id in picked) }
                        },
                        emptyText = "没有已完成的缓存",
                        onSave = { labels ->
                            val ids = labels.mapNotNull { label -> labelOf[label]?.id }.distinct()
                            Prefs.putLocal(Prefs.K_OFFLINE_EXPORT_PICKED, ids.joinToString("\n"))
                        },
                    ),
                )
            }

            val pickedCount = labelOf.values.count { it.id in pickedIds() }
            sink(
                UiNode.Buttons(
                    title = "",
                    key = "cache_export_run",
                    summary = if (exporting.get()) "正在导出…" else "已选 $pickedCount 项",
                    items = listOf(
                        UiNode.Buttons.Item(label = "刷新列表") {
                            invalidateScan()
                        },
                        UiNode.Buttons.Item(label = "导出选中项") {
                            runExport(ctx, labelOf)
                        },
                    ),
                ),
            )
        }
    }

    /** 勾选项持久化的是 Item.id（avid/c_xxx 相对路径），不是列表文案。 */
    private fun pickedIds(): Set<String> =
        Prefs.string(Prefs.K_OFFLINE_EXPORT_PICKED, "")
            .lineSequence().map { it.trim() }.filter { it.isNotEmpty() }.toSet()

    private fun runExport(ctx: Context, labelOf: Map<String, CacheExport.Item>) {
        val picked = pickedIds()
        val targets = labelOf.values.filter { it.id in picked }.distinctBy { it.id }
        if (targets.isEmpty()) {
            MenuKit.toast(ctx, "先在列表里勾选要导出的视频")
            return
        }
        if (!exporting.compareAndSet(false, true)) {
            MenuKit.toast(ctx, "正在导出，请稍等…")
            return
        }
        val mode = CacheExport.Mode.of(Prefs.string(Prefs.K_OFFLINE_EXPORT_MODE, "raw"))
        MenuKit.toast(ctx, "开始导出 ${targets.size} 项…")
        Thread({
            var ok = 0
            var failed = 0
            try {
                for (item in targets) {
                    val result = CacheExport.export(ctx, item, mode)
                    Logger.i("offline", "export ${item.id}: $result")
                    if (result.startsWith("导出失败")) failed++ else ok++
                }
            } finally {
                exporting.set(false)
            }
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                MenuKit.toast(ctx, "导出完成：成功 $ok，失败 $failed（Download/BiliNP）")
            }
            runCatching { hook?.invoke() }
        }, "bilipnp-cache-export").apply { isDaemon = true }.start()
    }
}

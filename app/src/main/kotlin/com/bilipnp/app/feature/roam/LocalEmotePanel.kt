package com.bilipnp.app.feature.roam

import android.annotation.SuppressLint
import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.util.LruCache
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.HorizontalScrollView
import android.widget.ImageView
import android.widget.LinearLayout
import android.widget.PopupWindow
import android.widget.ScrollView
import android.widget.TextView
import com.bilipnp.app.core.util.Logger
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.Executors

/**
 * **本地表情悬浮面板**（2026-11-11 用户：
 * 「本地表情入口改成长按官方的表情按钮弹出悬浮面板（输入框旁边和里边，就评论区和私信
 *   两个地方用得到），面板和官方面板类似下面一排为设置（进去显示加入表情列表的各个表情，
 *   可以选择移除和排序）、最近使用的表情、各个表情包缩略图，上面为点设置、最近使用的表情、
 *   各个表情的显示面板。」）。
 *
 * 结构完全照官方面板来：
 * ```
 * ┌──────────────────────────────┐
 * │  上面：当前 tab 的内容面板      │  ← 设置 / 最近使用 / 某个表情包
 * ├──────────────────────────────┤
 * │  下面：一排 tab                │  ← [设置][最近][包1][包2]…
 * └──────────────────────────────┘
 * ```
 *
 * - **设置**：列出「本地表情库」里的每条表情，可以**上移 / 下移 / 移除**；
 * - **最近使用**：点过的表情（最多 [LocalEmotes] 的 MAX_RECENT 条）；
 * - **表情包**：按 `pack`（装扮名）分组，每组一页缩略图。
 *
 * 点某个表情 = 存进相册 + 记入「最近使用」（宿主输入框发的是图片，不是表情包 id，
 * 所以这条路绕开了服务端「是否拥有该表情包」的校验）。
 */
internal object LocalEmotePanel {

    private const val TAG = "roam"

    /** 内容区高度（dp）。 */
    private const val CONTENT_DP = 232
    /** 底部 tab 条高度（dp）。 */
    private const val TABS_DP = 56
    /**
     * 网格列数与格子宽度（2026-11-12 用户：「一行可以放 7 个，按实际屏宽决定」，
     * 之后又提「显示的大小太小了点」）。
     *
     * 现在按 **62dp 最小格宽** 算列数：411dp 可用宽 → 391/62 = 6.3 → **6 列**，
     * 每格约 65dp（图本身 57dp）。之前用 48dp 算出 8 列，每格只剩 49dp、图 37dp，确实太小。
     */
    private fun gridMetrics(ctx: Context): Pair<Int, Int> {
        val dm = ctx.resources.displayMetrics
        val usable = (dm.widthPixels / dm.density) - 20f   // 面板 6×2 + 网格 4×2
        val columns = (usable / MIN_CELL_DP).toInt().coerceIn(4, 9)
        val cellDp = usable / columns
        return columns.toInt() to (cellDp * dm.density + 0.5f).toInt()
    }

    /** 单格最小宽度（dp）—— 太小图就看不清。 */
    private const val MIN_CELL_DP = 62f
    /** 格子边长（dp）。 */
    private const val CELL_DP = 56

    private var popup: PopupWindow? = null

    /** 在 [anchor] 下方弹出面板。已在显示就先收起来（再长按 = 关闭）。 */
    fun toggle(anchor: View) {
        if (popup?.isShowing == true) {
            dismiss()
            return
        }
        show(anchor)
    }

    fun dismiss() {
        runCatching { popup?.dismiss() }
        popup = null
    }

    private fun show(anchor: View) {
        val ctx = anchor.context ?: return
        // 2026-11-11 用户：「就算又没表情包，面板要依然能弹出显示！」
        //   ⇒ 空库也照常弹面板，只是内容区给一句引导，不再用 toast 挡掉。
        val root = buildRoot(ctx)
        val win = PopupWindow(
            root,
            ViewGroup.LayoutParams.MATCH_PARENT,
            ViewGroup.LayoutParams.WRAP_CONTENT,
            true,
        ).apply {
            isOutsideTouchable = true
            setBackgroundDrawable(null)
            elevation = dp(ctx, 12).toFloat()
        }
        popup = win
        render(ctx, root)
        // 贴底弹出（盖住键盘上沿 / 输入框上方），不挡输入框本身
        runCatching {
            win.showAtLocation(anchor, Gravity.BOTTOM, 0, 0)
        }.onFailure {
            Logger.w(TAG, "emote panel show failed: ${it.javaClass.simpleName}")
            return
        }
        win.setOnDismissListener { popup = null }
    }

    // ---- 骨架 ---------------------------------------------------------------

    private class Holder(
        val content: FrameLayout,
        val tabs: LinearLayout,
    )

    private fun buildRoot(ctx: Context): View {
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        val bg = GradientDrawable().apply {
            setColor(0xF21C1C1E.toInt())
            cornerRadius = dp(ctx, 18).toFloat()
        }
        column.background = bg
        column.setPadding(dp(ctx, 6), dp(ctx, 8), dp(ctx, 6), dp(ctx, 6))

        val content = FrameLayout(ctx).apply {
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, CONTENT_DP),
            )
        }
        val tabScroll = HorizontalScrollView(ctx).apply {
            isHorizontalScrollBarEnabled = false
            layoutParams = LinearLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, dp(ctx, TABS_DP),
            )
        }
        val tabs = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
        }
        tabScroll.addView(tabs)
        column.addView(content)
        column.addView(tabScroll)
        column.tag = Holder(content, tabs)
        return column
    }

    /** 当前选中的 tab：`"settings"` / `"recent"` / `"pack:<名字>"`。 */
    private var selected: String = "recent"

    private fun render(ctx: Context, root: View) {
        val holder = root.tag as? Holder ?: return
        val applied = com.bilipnp.app.core.config.Prefs
            .string("roam.emoji_applied_pack").trim()
        val packs0 = LocalEmotes.packs()
        // 2026-11-12：「应用」过的那套排到第一个（用户点应用就是为了用它）
        val packs = if (applied.isBlank()) packs0 else {
            val hit = packs0.firstOrNull { it.first == applied }
            if (hit == null) packs0 else listOf(hit) + packs0.filterNot { it.first == applied }
        }
        // 选中的包已经不在了 → 回落到「最近使用」
        if (selected.startsWith("pack:") && packs.none { it.first == selected.removePrefix("pack:") }) {
            selected = "recent"
        }
        renderTabs(ctx, holder.tabs, packs)
        renderContent(ctx, holder.content, packs)
    }

    private fun renderTabs(
        ctx: Context,
        tabs: LinearLayout,
        packs: List<Pair<String, List<LocalEmotes.Item>>>,
    ) {
        tabs.removeAllViews()
        tabs.addView(textTab(ctx, "设置", selected == "settings") { selected = "settings"; rerender(ctx) })
        tabs.addView(textTab(ctx, "最近", selected == "recent") { selected = "recent"; rerender(ctx) })
        for ((pack, items) in packs) {
            val key = "pack:$pack"
            val cell = FrameLayout(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 48), dp(ctx, 48))
                    .apply { marginEnd = dp(ctx, 8) }
                background = tabBackground(ctx, selected == key)
                setOnClickListener { selected = key; rerender(ctx) }
            }
            val iv = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(
                    ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
                ).apply { setMargins(dp(ctx, 9), dp(ctx, 9), dp(ctx, 9), dp(ctx, 9)) }
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            cell.addView(iv)
            items.firstOrNull()?.let { EmoteImages.load(iv, it.url) }
            tabs.addView(cell)
        }
    }

    private fun rerender(ctx: Context) {
        popup?.contentView?.let { render(ctx, it) }
    }

    private fun renderContent(
        ctx: Context,
        content: FrameLayout,
        packs: List<Pair<String, List<LocalEmotes.Item>>>,
    ) {
        content.removeAllViews()
        when {
            selected == "settings" -> content.addView(settingsPage(ctx))
            selected == "recent" -> {
                val recent = LocalEmotes.recentItems()
                // 2026-11-12 用户：「表情列表不要文字提示」⇒ 空就留白，不写引导文案
                if (recent.isNotEmpty()) content.addView(grid(ctx, recent))
            }
            selected.startsWith("pack:") -> {
                val name = selected.removePrefix("pack:")
                val items = packs.firstOrNull { it.first == name }?.second ?: emptyList()
                if (items.isNotEmpty()) content.addView(grid(ctx, items))
            }
        }
    }

    // ---- 设置页 -------------------------------------------------------------

    private fun settingsPage(ctx: Context): View {
        val scroll = ScrollView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }
        val column = LinearLayout(ctx).apply { orientation = LinearLayout.VERTICAL }
        scroll.addView(column)
        val items = LocalEmotes.all()
        if (items.isEmpty()) {
            // 2026-11-12 用户：「表情列表不要文字提示」——空就是空白
            return scroll
        }
        for ((index, item) in items.withIndex()) {
            val row = LinearLayout(ctx).apply {
                orientation = LinearLayout.HORIZONTAL
                gravity = Gravity.CENTER_VERTICAL
                setPadding(dp(ctx, 6), dp(ctx, 4), dp(ctx, 6), dp(ctx, 4))
            }
            val thumb = ImageView(ctx).apply {
                layoutParams = LinearLayout.LayoutParams(dp(ctx, 36), dp(ctx, 36))
                scaleType = ImageView.ScaleType.FIT_CENTER
            }
            EmoteImages.load(thumb, item.url)
            val name = TextView(ctx).apply {
                text = "${index + 1}. ${item.name}"
                setTextColor(0xFFEAEAEA.toInt())
                textSize = 13f
                maxLines = 1
                ellipsize = android.text.TextUtils.TruncateAt.END
                layoutParams = LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f)
                    .apply { marginStart = dp(ctx, 8) }
            }
            row.addView(thumb)
            row.addView(name)
            row.addView(smallButton(ctx, "↑") {
                LocalEmotes.move(item.url, -1)
                rerender(ctx)
            })
            row.addView(smallButton(ctx, "↓") {
                LocalEmotes.move(item.url, 1)
                rerender(ctx)
            })
            row.addView(smallButton(ctx, "移除", danger = true) {
                LocalEmotes.remove(item.url)
                rerender(ctx)
            })
            column.addView(row)
        }
        return scroll
    }

    // ---- 网格 ---------------------------------------------------------------

    private fun grid(ctx: Context, items: List<LocalEmotes.Item>): View {
        val scroll = ScrollView(ctx).apply {
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
            // 2026-11-12 用户：「表情数量多页面要能上下滑动」——显式开竖滑条 + 惯性滚动
            isVerticalScrollBarEnabled = true
            overScrollMode = View.OVER_SCROLL_ALWAYS
            isFillViewport = false
        }
        val column = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
        }
        var row: LinearLayout? = null
        val (columns, cellPx) = gridMetrics(ctx)
        for ((i, item) in items.withIndex()) {
            if (i % columns == 0) {
                row = LinearLayout(ctx).apply {
                    orientation = LinearLayout.HORIZONTAL
                    gravity = Gravity.START or Gravity.CENTER_VERTICAL
                }
                column.addView(row)
            }
            val cell = FrameLayout(ctx).apply {
                // ★ 2026-11-12 用户：「从左往右挨着铺开，数量不够也不要空那么大」——
                //   之前每格 `weight=1` 平分整行，数量少时格子被拉得很宽。改成**固定边长**。
                // 宽度用 [cellPx]（可用宽度 ÷ 列数），保证 7 列正好铺满、右边不留空。
                layoutParams = LinearLayout.LayoutParams(cellPx, dp(ctx, CELL_DP))
                // ★ 2026-11-12 用户：「都有保存按钮我需要你做个这个保存？要么点击就什么都不做！」
                //   ⇒ 私信里点 = 直接发出去；不能发（评论/发送失败）就**什么都不做**。
                setOnClickListener {
                    LocalEmotes.markUsed(item.url)
                    if (EmoteSender.dmAvailable()) {
                        Thread { EmoteSender.sendToDm(item) }.apply { isDaemon = true }.start()
                    }
                    rerender(ctx)
                }
            }
            val iv = ImageView(ctx).apply {
                layoutParams = FrameLayout.LayoutParams(cellPx, dp(ctx, CELL_DP))
                    .apply { gravity = Gravity.CENTER }
                scaleType = ImageView.ScaleType.FIT_CENTER
                setPadding(dp(ctx, 4), dp(ctx, 4), dp(ctx, 4), dp(ctx, 4))
            }
            EmoteImages.load(iv, item.url)
            cell.addView(iv)
            row?.addView(cell)
        }
        scroll.addView(column)
        return scroll
    }

    private fun saveToGalleryUnused(ctx: Context, item: LocalEmotes.Item) {
        Thread {
            val n = runCatching {
                SkinAssets.saveImagesToGallery(
                    ctx, "表情_" + item.name,
                    listOf(item.name + ".png" to item.url),
                )
            }.getOrDefault(0)
            if (n > 0) toast(ctx, "已保存到相册：${item.name}")
            else toast(ctx, "保存失败（网络或权限）")
        }.apply { isDaemon = true }.start()
    }

    // ---- 小控件 -------------------------------------------------------------

    private fun textTab(
        ctx: Context,
        label: String,
        active: Boolean,
        onClick: () -> Unit,
    ): TextView = TextView(ctx).apply {
        text = label
        textSize = 13f
        setTextColor(if (active) 0xFF00AEEC.toInt() else 0xFFB0B0B4.toInt())
        gravity = Gravity.CENTER
        layoutParams = LinearLayout.LayoutParams(
            ViewGroup.LayoutParams.WRAP_CONTENT, dp(ctx, 40),
        ).apply { marginEnd = dp(ctx, 8) }.also { }
        setPadding(dp(ctx, 12), 0, dp(ctx, 12), 0)
        background = tabBackground(ctx, active)
        setOnClickListener { onClick() }
    }

    private fun tabBackground(ctx: Context, active: Boolean): GradientDrawable =
        GradientDrawable().apply {
            setColor(if (active) 0x3300AEEC else 0x1AFFFFFF)
            cornerRadius = dp(ctx, 10).toFloat()
        }

    private fun smallButton(ctx: Context, label: String, danger: Boolean = false, onClick: () -> Unit): TextView =
        TextView(ctx).apply {
            text = label
            textSize = 12f
            setTextColor(if (danger) 0xFFFF6B6B.toInt() else 0xFFB0B0B4.toInt())
            gravity = Gravity.CENTER
            setPadding(dp(ctx, 10), dp(ctx, 6), dp(ctx, 10), dp(ctx, 6))
            setOnClickListener { onClick() }
        }

    private fun emptyHint(ctx: Context, text: String): View =
        TextView(ctx).apply {
            this.text = text
            setTextColor(0xFF8A8A8E.toInt())
            textSize = 12f
            gravity = Gravity.CENTER
            layoutParams = FrameLayout.LayoutParams(
                ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT,
            )
        }

    private fun toast(ctx: Context, msg: String) {
        runCatching {
            android.os.Handler(android.os.Looper.getMainLooper()).post {
                android.widget.Toast.makeText(ctx, msg, android.widget.Toast.LENGTH_SHORT).show()
            }
        }
    }

    private fun dp(ctx: Context, v: Int): Int =
        (v * ctx.resources.displayMetrics.density + 0.5f).toInt()

    // ---- 图片加载 -----------------------------------------------------------

    /**
     * 极简网络图加载：内存 LruCache + 3 线程池。
     *
     * 面板里全是 56dp 的小格子，没必要引第三方库；失败就留空（不刷错误占位）。
     */
    private object EmoteImages {

        private val cache = object : LruCache<String, Bitmap>(12 * 1024 * 1024) {
            override fun sizeOf(key: String, value: Bitmap): Int = value.byteCount
        }

        private val pool = Executors.newFixedThreadPool(3) { r ->
            Thread(r, "bilinp-emote-img").apply { isDaemon = true }
        }

        private val main = android.os.Handler(android.os.Looper.getMainLooper())

        @SuppressLint("SetTextI18n")
        fun load(view: ImageView, url: String) {
            if (url.isBlank()) return
            cache.get(url)?.let {
                view.setImageBitmap(it)
                return
            }
            view.tag = url
            pool.execute {
                val bitmap = runCatching { fetch(url) }.getOrNull()
                if (bitmap != null) cache.put(url, bitmap)
                main.post {
                    if (view.tag == url && bitmap != null) view.setImageBitmap(bitmap)
                }
            }
        }

        private fun fetch(url: String): Bitmap? {
            val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                connectTimeout = 8000
                readTimeout = 8000
                setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                setRequestProperty("Referer", "https://www.bilibili.com/")
            }
            return try {
                if (conn.responseCode !in 200..299) return null
                conn.inputStream.use { BitmapFactory.decodeStream(it) }
            } finally {
                conn.disconnect()
            }
        }
    }
}
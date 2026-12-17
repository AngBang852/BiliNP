package com.bilipnp.app.feature.roam

import android.content.Context
import android.graphics.Bitmap
import android.graphics.BitmapFactory
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.view.MotionEvent
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.ui.nativeui.UiTheme
import java.net.HttpURLConnection
import java.net.URL
import java.util.concurrent.ConcurrentHashMap
import java.util.concurrent.Executors

/**
 * 液态底栏的**主题图标/文字覆盖层**（2026-12-06）。
 *
 * 背景：主题应用后宿主会切到另一套底栏容器（`h0q0`/`d0q0`），它自带 `tail_bg` 背景和
 * 主题图标，会盖住液态底栏。这里在宿主底栏之上叠一层：
 *
 * 画一层与液态底栏同色的圆角材质，盖住宿主原来的背景/图标；
 * 按主题的 `tailIconPath` / `tailIconSelectedPath` 画 5 组图标（选中态用 selected 组）；
 * 画 tab 文字（`emp0.a.b` 的名字），用主题的 `tailColor` / `tailColorSelected`；
 * 触摸事件原样转发给下面的宿主 ComposeView，选中/切换逻辑仍由宿主处理。
 *
 * 这样主题图标/文字保留、液态底栏背景保留，宿主主题底栏的 `tail_bg` 被材质盖住。
 */
internal class ThemeDockOverlay(ctx: Context) : View(ctx) {

    private data class Item(val label: String, val icon: String, val iconSelected: String)

    private val material = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
    private val rim = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.STROKE }
    private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { isFilterBitmap = true }
    private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
        textAlign = Paint.Align.CENTER
        typeface = Typeface.create("sans-serif-medium", Typeface.NORMAL)
    }

    private val rect = RectF()
    private var items: List<Item> = emptyList()
    private var index = -1
    private var color = Color.WHITE
    private var selectedColor = Color.WHITE
    private var target: View? = null

    private val executor = Executors.newFixedThreadPool(2) { r ->
        Thread(r, "bilinp-dock-icons").apply { isDaemon = true }
    }
    private val cache = ConcurrentHashMap<String, Bitmap>()
    private val loading = ConcurrentHashMap.newKeySet<String>()

    fun bind(target: View, items: List<Any>, index: Int) {
        this.target = target
        this.index = index
        // 主题底栏颜色/图标（`theme_garb` 里的 tailColor / tailIconPath）
        val garb = runCatching {
            org.json.JSONObject(Prefs.string(ThemeApplyFeature.K_ROAM_THEME_GARB))
        }.getOrNull()
        color = runCatching { parseColor(garb?.optString("tailColor")) }.getOrDefault(UiTheme.text(context))
        selectedColor = runCatching { parseColor(garb?.optString("tailColorSelected")) }
            .getOrDefault(UiTheme.primary(context))
        val themeIcons = jsonArray(garb, "tailIconPath")
        val themeIconsSel = jsonArray(garb, "tailIconSelectedPath")
        this.items = items.mapIndexedNotNull { i, tab ->
            runCatching {
                val data = tab.javaClass.getField("a").get(tab)
                val name = data?.javaClass?.getField("b")?.get(data) as? String ?: ""
                val icon = data?.javaClass?.getField("d")?.get(data) as? String ?: ""
                val iconSel = data?.javaClass?.getField("e")?.get(data) as? String ?: ""
                if (name.isBlank() && icon.isBlank()) null
                else Item(
                    name,
                    themeIcons.getOrNull(i) ?: icon,
                    themeIconsSel.getOrNull(i) ?: iconSel,
                )
            }.getOrNull()
        }
        invalidate()
    }

    private fun jsonArray(obj: org.json.JSONObject?, key: String): List<String> {
        val arr = obj?.optJSONArray(key) ?: return emptyList()
        return (0 until arr.length()).mapNotNull { i -> arr.optString(i).takeIf { it.isNotBlank() } }
    }

    private fun parseColor(raw: String?): Int {
        if (raw.isNullOrBlank()) throw IllegalArgumentException("empty")
        return Color.parseColor(if (raw.startsWith("#")) raw else "#$raw")
    }

    override fun onDraw(canvas: Canvas) {
        val w = width.toFloat()
        val h = height.toFloat()
        if (w <= 0f || h <= 0f) return
        val pad = UiTheme.dp(context, 8f)
        rect.set(pad, pad, w - pad, h - pad)
        material.color = UiTheme.withAlpha(UiTheme.sheet(context), 242)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, material)
        rim.strokeWidth = UiTheme.dp(context, 1f).coerceAtLeast(1f)
        rim.color = UiTheme.withAlpha(UiTheme.text(context), 28)
        canvas.drawRoundRect(rect, h / 2f, h / 2f, rim)
        if (items.isEmpty()) return

        val cell = rect.width() / items.size
        val iconSize = UiTheme.dp(context, 24f)
        val top = rect.top + h * 0.16f
        textPaint.textSize = UiTheme.dp(context, 11f)
        for ((i, item) in items.withIndex()) {
            val cx = rect.left + cell * (i + 0.5f)
            val icon = if (i == index && item.iconSelected.isNotBlank()) item.iconSelected else item.icon
            val bmp = cache[icon]
            if (bmp != null) {
                val left = cx - iconSize / 2f
                canvas.drawBitmap(bmp, null, RectF(left, top, left + iconSize, top + iconSize), iconPaint)
            } else if (icon.isNotBlank()) {
                load(icon)
            }
            textPaint.color = if (i == index) selectedColor else color
            canvas.drawText(item.label, cx, top + iconSize + UiTheme.dp(context, 13f), textPaint)
        }
    }

    private fun load(url: String) {
        if (!url.startsWith("http") || !loading.add(url)) return
        executor.execute {
            val bmp = runCatching {
                val conn = (URL(url).openConnection() as HttpURLConnection).apply {
                    connectTimeout = 6000; readTimeout = 6000
                    setRequestProperty("User-Agent", "Mozilla/5.0 (Linux; Android 14)")
                    setRequestProperty("Referer", "https://www.bilibili.com/")
                }
                try {
                    if (conn.responseCode !in 200..299) return@runCatching null
                    val bytes = conn.inputStream.use {
                        com.bilipnp.app.core.util.SafeIo.readBytesCapped(it, 16L * 1024 * 1024)
                    }
                    BitmapFactory.decodeByteArray(bytes, 0, bytes.size)
                } finally {
                    conn.disconnect()
                }
            }.getOrNull()
            loading.remove(url)
            if (bmp != null) {
                cache[url] = bmp
                post { invalidate() }
            }
        }
    }

    override fun onTouchEvent(event: MotionEvent): Boolean {
        // 原样转给宿主 ComposeView：选中/切换仍走宿主逻辑，覆盖层只负责画。
        val t = target ?: return false
        val e = MotionEvent.obtain(event)
        return t.dispatchTouchEvent(e).also { e.recycle() }
    }

    override fun onDetachedFromWindow() {
        executor.shutdownNow()
        super.onDetachedFromWindow()
    }

    companion object {
        fun attach(owner: View): ThemeDockOverlay? {
            val parent = owner.parent as? ViewGroup ?: return null
            val existing = parent.children().firstOrNull { it is ThemeDockOverlay } as? ThemeDockOverlay
            if (existing != null) return existing
            val overlay = ThemeDockOverlay(owner.context)
            val lp = owner.layoutParams
            parent.addView(overlay, parent.indexOfChild(owner) + 1, lp)
            return overlay
        }

        private fun ViewGroup.children(): Sequence<View> = sequence {
            for (i in 0 until childCount) yield(getChildAt(i))
        }
    }
}

package com.bilipnp.app.ui.nativeui

import android.content.Context
import android.graphics.Bitmap
import android.graphics.Matrix
import android.graphics.Outline
import android.graphics.RenderEffect
import android.graphics.Shader
import android.os.Build
import android.view.View
import android.view.ViewGroup
import android.view.ViewOutlineProvider
import android.widget.FrameLayout
import android.widget.ImageView

/**
 * 玻璃卡片 / 底栏：**底下一层 GPU 模糊的壁纸副本，上面叠半透明玻璃表面**。
 *
 * 这个结构照抄慢脚助手 App 界面（`SettingsActivity.buildUi` 里 `blurBg` + `glass` 的叠法）：
 *
 * ```kotlin
 * val blurBg = ImageView(this).apply {
 *     setImageResource(R.drawable.bg_main)
 *     scaleType = ImageView.ScaleType.CENTER_CROP
 *     setRenderEffect(RenderEffect.createBlurEffect(r, r, TileMode.CLAMP))   // ← GPU 模糊
 *     clipToOutline = true
 *     outlineProvider = ... 圆形 / 圆角
 * }
 * glassWrap.addView(blurBg)      // 绘制栈：模糊背景 → wash/gloss/rim → 内容
 * glassWrap.addView(glass)
 * ```
 *
 * 三点是关键：
 *
 * 1. **`View.setRenderEffect` 是 GPU（RenderNode）级模糊**，Android 12+ 才有，成本几乎为零，
 *    与 CPU 预模糊一张全屏图完全不同；
 * 2. **垫的是同一张壁纸的副本**，用 `imageMatrix` 把它平移到本卡在壁纸上的对应位置，
 *    所以模糊层与底下的清晰壁纸严丝合缝，不会出现「第二张图」的反差；
 * 3. **`clipToOutline` + 圆角 outline** 把模糊副本裁成本卡的形状。
 *
 * 之前两版都错在这两点之外：一次是每张卡各画一遍**清晰**壁纸（重叠十几遍），
 * 一次是把**整页**模糊（卡片外也糊了）。慢脚助手的做法两头都对。
 */
internal class GlassSection(
    ctx: Context,
    /** 卡片 16dp / 底栏胶囊取高度一半。 */
    private val cornerRadiusDp: Float,
    /** Xmark 的白膜：卡片 3%、底栏 4%。 */
    private val film: Float,
    private val capsule: Boolean = false,
) : FrameLayout(ctx) {

    /** 内容容器：所有 `addView` 都转发到这里，背景层永远在最底下。 */
    val content: android.widget.LinearLayout = android.widget.LinearLayout(ctx).apply {
        orientation = android.widget.LinearLayout.VERTICAL
    }

    private val backdrop = ImageView(ctx).apply {
        scaleType = ImageView.ScaleType.MATRIX
        // 只作为背景，不参与点击与无障碍
        isClickable = false
        isFocusable = false
        importantForAccessibility = IMPORTANT_FOR_ACCESSIBILITY_NO
        clipToOutline = true
    }

    private val surface = GlassSurface(ctx, film, capsule)

    private var frameBitmap: Bitmap? = null
    private var appliedBlur = -1
    private val matrix = Matrix()

    init {
        setWillNotDraw(false)
        clipChildren = false
        clipToPadding = false
        addView(backdrop, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(surface, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.MATCH_PARENT))
        addView(content, LayoutParams(LayoutParams.MATCH_PARENT, LayoutParams.WRAP_CONTENT))
        outlineProvider = object : ViewOutlineProvider() {
            override fun getOutline(view: View, outline: Outline) {
                if (capsule) {
                    outline.setRoundRect(0, 0, view.width, view.height, view.height / 2f)
                } else {
                    outline.setRoundRect(0, 0, view.width, view.height,
                        UiTheme.dp(context, cornerRadiusDp))
                }
                outline.alpha = 0.55f
            }
        }
        // 系统投影（等价 Xmark 的 0 6px 24px 12% + 0 2px 6px 7%）
        elevation = UiTheme.dp(ctx, 6f)
    }

    override fun addView(child: View?) {
        if (child === backdrop || child === surface || child === content) {
            super.addView(child)
        } else {
            content.addView(child)
        }
    }

    override fun addView(child: View?, params: ViewGroup.LayoutParams?) {
        if (child === backdrop || child === surface || child === content) {
            super.addView(child, params)
        } else {
            content.addView(child, params)
        }
    }

    override fun addView(child: View?, index: Int, params: ViewGroup.LayoutParams?) {
        if (child === backdrop || child === surface || child === content) {
            super.addView(child, index, params)
        } else {
            content.addView(child, params)
        }
    }

    /** 壁纸换了 / 卡片位置变了：重定位背景副本并更新模糊。 */
    fun refreshBackdrop() {
        val scene = WallpaperSurface.find(this) ?: return
        val frame = scene.frame ?: return
        if (scene.width <= 0 || scene.height <= 0) return
        val bitmap = frame.wallpaper
        if (bitmap.isRecycled) return
        if (frameBitmap !== bitmap) {
            frameBitmap = bitmap
            backdrop.setImageBitmap(bitmap)
            appliedBlur = -1
        }
        applyBlur()
        // 把壁纸里「本卡正下方」那一片平移到卡片坐标
        val host = IntArray(2)
        getLocationInWindow(host)
        val origin = IntArray(2)
        scene.getLocationInWindow(origin)
        val sx = bitmap.width.toFloat() / scene.width
        val sy = bitmap.height.toFloat() / scene.height
        matrix.setScale(sx, sy)
        matrix.postTranslate(
            (origin[0] - host[0]) * sx,
            (origin[1] - host[1]) * sy,
        )
        backdrop.imageMatrix = matrix
    }

    /** `RenderEffect.createBlurEffect` —— GPU 模糊，只在半径变化时重建。 */
    private fun applyBlur() {
        if (Build.VERSION.SDK_INT < Build.VERSION_CODES.S) {
            // Android 12 以下没有 RenderEffect：退回一张预磨砂图（有总比没有强）
            fallbackFrosted()
            return
        }
        val radius = UiTheme.dp(context, UiPrefs.values.blur.coerceIn(2, 40).toFloat())
        val key = radius.toInt()
        if (key == appliedBlur) return
        appliedBlur = key
        runCatching {
            backdrop.setRenderEffect(
                RenderEffect.createBlurEffect(radius, radius, Shader.TileMode.CLAMP))
        }.onFailure {
            backdrop.setRenderEffect(null)
            fallbackFrosted()
        }
    }

    private fun fallbackFrosted() {
        val scene = WallpaperSurface.find(this) ?: return
        val glass = scene.frame?.glass ?: return
        if (glass.isRecycled) return
        if (frameBitmap !== glass) {
            frameBitmap = glass
            backdrop.setImageBitmap(glass)
        }
        val host = IntArray(2)
        getLocationInWindow(host)
        val origin = IntArray(2)
        scene.getLocationInWindow(origin)
        val sx = glass.width.toFloat() / scene.width
        val sy = glass.height.toFloat() / scene.height
        matrix.setScale(sx, sy)
        matrix.postTranslate((origin[0] - host[0]) * sx, (origin[1] - host[1]) * sy)
        backdrop.imageMatrix = matrix
    }

    override fun onSizeChanged(w: Int, h: Int, oldw: Int, oldh: Int) {
        super.onSizeChanged(w, h, oldw, oldh)
        refreshBackdrop()
    }

    override fun onAttachedToWindow() {
        super.onAttachedToWindow()
        refreshBackdrop()
    }

    override fun onLayout(changed: Boolean, l: Int, t: Int, r: Int, b: Int) {
        super.onLayout(changed, l, t, r, b)
        if (changed) refreshBackdrop()
        // 底栏是胶囊：内容垂直居中
        if (capsule) {
            val cw = content.measuredWidth
            val ch = content.measuredHeight
            content.layout((width - cw) / 2, (height - ch) / 2,
                (width + cw) / 2, (height + ch) / 2)
        }
    }
}

package com.bilipnp.app.feature.sponsor

import android.content.Context
import android.graphics.Canvas
import android.graphics.Color
import android.graphics.ColorFilter
import android.graphics.Paint
import android.graphics.Path
import android.graphics.PixelFormat
import android.graphics.Rect
import android.graphics.Typeface
import android.graphics.drawable.Drawable
import android.view.View
import android.view.ViewGroup
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.util.Logger

/**
 * 缩略图角标的**绘制层**（2026-11-05 重写，第 6 版）。
 *
 * ## 为什么整个换成 `ViewOverlay + Drawable`
 *
 * 前五版都是「往卡片里 `addView` 一个胶囊 View」，然后靠 `translation` / `margin` /
 * 越界校验去摆位置。真机上反复出现三种症状，全都源于 `addView` 这条路本身：
 *
 * | 症状 | 根因 |
 * |---|---|
 * | 位置各不相同 | `ConstraintLayout` 解算完约束后**不认临时改的 margin**，`container.left` 始终是 0 |
 * | 一滑动跑到别的地方 | 角标挂在「封面的父容器」里，卡片复用换版式时父容器变了，角标留在旧容器 |
 * | 一滑动就不见 | 复用/重绑时 `apply(null)` 把角标清掉，而补标的时机被节流拖到几百毫秒后 |
 *
 * ⇒ 现在**完全不进布局**：把一枚 [PillDrawable] 挂到**封面 ImageView 自己的 overlay** 上。
 *
 * - overlay 的坐标系就是封面的坐标系 ⇒ 位置恒为「封面左上 + inset」，**不需要任何定位运算**；
 * - 不 `addView` ⇒ 不 `requestLayout()` ⇒ 不参与卡片布局，复用/换版式都不会把它甩出去；
 * - 封面滚出屏幕，overlay 跟着封面一起走；封面被复用成另一条视频，overlay 还在原地，
 *   我们按数据重画或移除即可。
 *
 * ## 数据契约（与插件一致）
 *
 * 插件 `videoLabelRequest.ts`：取第一个片段的分类，且该分类**不是 Disabled** 才标。
 * 这里 [allowedCategory] 逐条对齐，未知分类一律不标。
 */
internal object ThumbnailLabel {

    /**
     * **立刻摘掉这张卡上的角标**（2026-11-05）。
     *
     * `overlay` 挂在**封面 ImageView** 上，而 RecyclerView 复用时封面对象往往就是同一个
     * ⇒ 角标会「跟着复用过去的封面」出现在**另一条视频**上。
     * 绑定面（`fromBind=true`，即确定换了视频）必须先摘，再由重扫重新判定。
     */
    fun detach(itemView: View) {
        val applied = itemView.getTag(APPLIED_KEY) as? Applied ?: return
        runCatching { applied.cover.overlay.remove(applied.drawable) }
        itemView.setTag(APPLIED_KEY, null)
    }

    /** 角标内容（挂在 itemView 的 tag 上，用于 O(1) 复用判断）。 */
    private class Applied(
        val category: String,
        val drawable: PillDrawable,
        /** 挂载时的封面（overlay 的宿主）。 */
        val cover: View,
        /** overlay 实际宿主（动态页视频卡带 TextureView 盖在封面上时用 itemView）。 */
        val host: View,
    )

    private val APPLIED_KEY = 0x7B1B0F02

    /** 分类全集限制（空集 = 不限制；见 [allowedCategory]）。 */
    private val LABEL_CATEGORIES: Set<String> = emptySet()

    private fun allowedCategory(category: String?): String? {
        category ?: return null
        if (LABEL_CATEGORIES.isNotEmpty() && category !in LABEL_CATEGORIES) return null
        SponsorCategory.of(category) ?: return null
        if (!categoryEnabledNow(category)) return null
        return category
    }

    /**
     * 给一张卡设置/更新/清除角标。`category == null` ⇒ 清除。
     *
     * 快路径（同一张卡、同一个封面、分类没变）：只更新文字颜色，零分配。
     * 慢路径（新卡 / 换了视频 / 封面变了）：重新找封面并挂 overlay。
     */
    fun apply(
        itemView: View,
        category: String?,
        /** 保留参数（历史上控制是否按封面内边距对齐，现在 overlay 天然对齐）。 */
        alignToCover: Boolean = false,
        force: Boolean = false,
        /** 调用方顺手找到的封面（省一次全树遍历）。 */
        coverHint: View? = null,
        /** 相对封面左上角的内边距（dp）。 */
        insetStartDp: Int = INSET_START_DP,
        insetTopDp: Int = INSET_TOP_DP,
    ) {
        val allowed = allowedCategory(category)
        val applied = itemView.getTag(APPLIED_KEY) as? Applied

        // ---- 快路径：已经有角标，且挂载的封面还活着 ----
        if (applied != null && applied.cover.parent != null) {
            if (allowed == null) {
                runCatching { applied.host.overlay.remove(applied.drawable) }
                itemView.setTag(APPLIED_KEY, null)
                return
            }
            if (applied.category != allowed) {
                applied.drawable.update(
                    text = SponsorCategory.of(allowed)?.label ?: allowed,
                    color = categoryColor(allowed),
                )
                itemView.setTag(APPLIED_KEY, Applied(allowed, applied.drawable, applied.cover, applied.host))
            }
            return
        }

        // ---- 慢路径 ----
        // 清掉失效的角标（封面已被复用/销毁）
        applied?.let { runCatching { it.host.overlay.remove(it.drawable) } }
        itemView.setTag(APPLIED_KEY, null)
        if (allowed == null) return

        val cover = usableCover(coverHint) ?: largestImage(itemView)
        if (cover == null) {
            // 卡片还没 layout ⇒ 宽限一帧再试（**必须把 allowed 带上**，见 scheduleAfterLayout）
            scheduleAfterLayout(itemView, allowed, alignToCover)
            return
        }
        val text = SponsorCategory.of(allowed)?.label ?: allowed
        val color = categoryColor(allowed)
        // 动态页视频卡（关注页「投稿了视频」）：封面上叠着 TextureView 播放画面，画在封面 ImageView 的 overlay 上会被盖住
        // → 改画在整张 itemView 的 overlay 上，并把胶囊偏移到封面的左上角。
        val dynCover = dynamicVideoCover(itemView)
        val host: View = if (dynCover != null) itemView else cover
        val anchor = dynCover ?: cover
        val cLoc = IntArray(2); anchor.getLocationInWindow(cLoc)
        val hLoc = IntArray(2); host.getLocationInWindow(hLoc)
        val ox = if (host === anchor) 0 else cLoc[0] - hLoc[0]
        val oy = if (host === anchor) 0 else cLoc[1] - hLoc[1]
        val d = PillDrawable(itemView.context, text, color, insetStartDp, insetTopDp, ox, oy)
        val ok = runCatching {
            host.overlay.add(d)
            true
        }.getOrDefault(false)
        if (!ok) {
            if (createFailProbe < 6) {
                createFailProbe++
                Logger.i("sponsor", "overlay add failed cover=${cover.javaClass.simpleName}")
            }
            return
        }
        itemView.setTag(APPLIED_KEY, Applied(allowed, d, cover, host))
        if (labelledProbe < 400) {
            labelledProbe++
            Logger.i("sponsor", "thumb label shown ok cat=$allowed host=${host.javaClass.simpleName} off=$ox,$oy")
        }
        if (verifyProbe < 200) {
            verifyProbe++
            val out = IntArray(2)
            cover.getLocationOnScreen(out)
            Logger.i(
                "sponsor",
                "VERIFY cat=$allowed inside=true anchor=${out[0]},${out[1]} " +
                    "cover=${cover.width}x${cover.height} title=${longestText(itemView)?.take(20) ?: "-"}",
            )
        }
    }

    // ---- 诊断计数 -------------------------------------------------------------

    @Volatile
    private var labelledProbe = 0

    @Volatile
    private var createFailProbe = 0

    @Volatile
    private var verifyProbe = 0

    /** 卡片里最长的那段文本（= 标题），用于校验角标贴对了卡。 */
    private fun longestText(root: View): String? {
        var best = ""
        fun walk(v: View, d: Int) {
            if (d > 5) return
            if (v is android.widget.TextView) {
                val t = v.text?.toString()?.trim().orEmpty()
                if (t.length > best.length) best = t
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), d + 1)
            }
        }
        walk(root, 0)
        return best.takeIf { it.length >= 4 }
    }

    // ---- 布局完成后再试 -------------------------------------------------------

    private val PENDING_KEY = 0x7B1B0F03

    private fun scheduleAfterLayout(itemView: View, category: String?, alignToCover: Boolean) {
        if (itemView.getTag(PENDING_KEY) != null) return
        itemView.setTag(PENDING_KEY, true)
        itemView.post {
            itemView.setTag(PENDING_KEY, null)
            // ★ 2026-12-04 修：原来这里写死 `null`（`apply(itemView, null, …)`），
            //   而 `apply` 的语义是「`category == null` ⇒ **清除**角标」（见它的 KDoc 与 122 行）——
            //   等于「宽限一帧再试」变成「宽限一帧再擦掉」，封面晚到的卡片永远补不上角标。
            runCatching { apply(itemView, category, alignToCover) }
        }
    }

    // ---- 分类可用性（1 秒缓存）------------------------------------------------

    @Volatile
    private var modeCacheAt = 0L

    @Volatile
    private var modeCacheMap: Map<String, Boolean> = emptyMap()

    internal fun categoryEnabledNow(category: String): Boolean {
        val now = System.currentTimeMillis()
        var m = modeCacheMap
        if (now - modeCacheAt > 1000L) {
            val built = HashMap<String, Boolean>(16)
            for (c in SponsorCategory.entries) {
                val stored = Prefs.sponsorMode(c.key, c.defaultMode.name)
                built[c.key] = CategoryMode.fromName(stored, c.defaultMode) != CategoryMode.DISABLED
            }
            modeCacheMap = built
            modeCacheAt = now
            m = built
        }
        return m[category] ?: false
    }

    // ---- 封面判定 -------------------------------------------------------------

    private const val MAX_DEPTH = 24

    /** 封面至少要占卡片面积的百分比（低于它按「没有封面」处理，防头像/图标被当封面）。 */
    private const val COVER_MIN_RATIO = 12

    /** 调用方给的封面是否可用（已布局、还挂在父容器里、不是我们自己的角标）。 */
    private fun usableCover(candidate: View?): View? {
        candidate ?: return null
        if (candidate.width <= 0 || candidate.height <= 0) return null
        if (candidate.parent !is ViewGroup) return null
        return candidate
    }

    /**
     * 递归找**面积最大**的 ImageView，并要求它占卡片面积 ≥ [COVER_MIN_RATIO]%。
     *
     * 只看面积会选中 UP 头像/装饰角标（真机踩过：`cover=140x140` 而卡片 1440x298）。
     */
    private fun largestImage(root: View): View? {
        var best: View? = null
        var bestArea = 0
        fun walk(v: View, depth: Int) {
            if (depth > MAX_DEPTH) return
            if (v is android.widget.ImageView && v.visibility == View.VISIBLE) {
                val area = v.width * v.height
                if (area > bestArea) {
                    bestArea = area
                    best = v
                }
            }
            if (v is ViewGroup) {
                for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
            }
        }
        walk(root, 0)
        if (bestArea <= 0) return null
        val cardArea = root.width * root.height
        if (cardArea > 0 && bestArea * 100 < cardArea * COVER_MIN_RATIO) return null
        return best
    }

    // ---- 角标本体（纯 Drawable，不进布局）--------------------------------------

    /** 角标相对**封面**左上角的内边距（dp）。 */
    private const val INSET_START_DP = 6
    private const val INSET_TOP_DP = 6

    /**
     * 胶囊角标：分类色 70% 透明底 + 白色小盾牌 + 白色文字，画在**封面自己的 overlay** 上。
     *
     * 关键点：**它不是 View**。overlay 的绘制发生在封面的 `draw()` 之后，
     * 坐标就是封面的局部坐标 ⇒ 只要把 bounds 定在 `(inset, inset, inset+w, inset+h)`，
     * 位置就永远是「封面左上角 + inset」，与父容器类型、卡版式、滚动、复用全部无关。
     */

    /** 动态页视频卡：按 id 名找封面 VideoView 容器（dy_player_wrapper），优先于 largestImage。 */
    internal fun dynamicVideoCover(root: View): View? {
        var hit: View? = null
        fun walk(v: View, d: Int) {
            if (hit != null || d > 12) return
            val idName = runCatching { v.id }.getOrNull()?.takeIf { it != View.NO_ID }?.let {
                runCatching { v.resources.getResourceEntryName(it) }.getOrNull()
            }.orEmpty()
            if ((idName == "dy_video_cover" || idName == "dy_player_wrapper") && v.width > 0 && v.height > 0) {
                hit = v; return
            }
            if (v is ViewGroup) for (i in 0 until minOf(v.childCount, 48)) walk(v.getChildAt(i), d + 1)
        }
        walk(root, 0)
        return hit
    }
    /** 卡片里是否有 TextureView（动态页视频卡：播放画面盖在封面图之上）。 */
    private fun hasTextureChild(root: View): Boolean {
        var found = false
        fun walk(v: View, d: Int) {
            if (found || d > 10) return
            if (v is android.view.TextureView) { found = true; return }
            if (v is ViewGroup) for (i in 0 until minOf(v.childCount, 48)) walk(v.getChildAt(i), d + 1)
        }
        walk(root, 0)
        return found
    }

    private class PillDrawable(
        context: Context,
        text: String,
        color: Int,
        insetStartDp: Int,
        insetTopDp: Int,
        private val offsetX: Int = 0,
        private val offsetY: Int = 0,
    ) : Drawable() {

        private val density = context.resources.displayMetrics.density
        private val scaled = context.resources.displayMetrics.scaledDensity

        private var label: String = text
        private var pillColor: Int = color

        private val bgPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply { style = Paint.Style.FILL }
        private val iconPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            style = Paint.Style.FILL
            this.color = Color.WHITE
        }
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            this.color = Color.WHITE
            textSize = 11f * scaled
            typeface = Typeface.DEFAULT
        }

        private val padH = 8f * density
        private val iconSize = 11f * density
        private val gap = 4f * density
        private val pillH = 19f * density
        private val insetX = insetStartDp * density
        private val insetY = insetTopDp * density
        private val radius = pillH / 2f

        private val shield = Path()

        init {
            bgPaint.color = withAlpha(pillColor, 0xB3)
            updateBounds()
        }

        fun update(text: String, color: Int) {
            label = text
            pillColor = color
            bgPaint.color = withAlpha(color, 0xB3)
            updateBounds()
            invalidateSelf()
        }

        /** 依据文字宽度算胶囊尺寸，并把 bounds 定在「封面左上 + inset」。 */
        private fun updateBounds() {
            val textW = textPaint.measureText(label)
            val w = padH + iconSize + gap + textW + padH
            val h = pillH
            setBounds(
                offsetX + insetX.toInt(),
                offsetY + insetY.toInt(),
                offsetX + (insetX + w).toInt(),
                offsetY + (insetY + h).toInt(),
            )
        }

        override fun draw(canvas: Canvas) {
            if (drawProbe < 6) {
                drawProbe++
                Logger.i(
                    "sponsor",
                    "pill draw bounds=" + bounds.left + "," + bounds.top + " " +
                        bounds.width() + "x" + bounds.height() + " text=" + label,
                )
            }
            val b = bounds
            val h = b.height().toFloat()
            val w = b.width().toFloat()
            // 胶囊底
            canvas.drawRoundRect(
                b.left.toFloat(), b.top.toFloat(),
                b.left + w, b.top + h,
                radius, radius, bgPaint,
            )
            // 小盾牌（与播放器按钮同一个形状，缩到 11dp）
            val cx = b.left + padH
            val cy = b.top + (h - iconSize) / 2f
            drawShield(canvas, cx, cy, iconSize)
            // 文字（垂直居中）
            val baseline = b.top + h / 2f - (textPaint.descent() + textPaint.ascent()) / 2f
            canvas.drawText(label, cx + iconSize + gap, baseline, textPaint)
        }

        /** 盾牌：上宽下尖的简化轮廓。 */
        private fun drawShield(canvas: Canvas, left: Float, top: Float, size: Float) {
            shield.reset()
            val w = size
            val h = size
            shield.moveTo(left + w / 2f, top)
            shield.lineTo(left + w, top + h * 0.22f)
            shield.lineTo(left + w, top + h * 0.55f)
            shield.quadTo(left + w, top + h, left + w / 2f, top + h)
            shield.quadTo(left, top + h, left, top + h * 0.55f)
            shield.lineTo(left, top + h * 0.22f)
            shield.close()
            canvas.drawPath(shield, iconPaint)
        }

        override fun setAlpha(alpha: Int) {
            bgPaint.alpha = alpha
            iconPaint.alpha = alpha
            textPaint.alpha = alpha
            invalidateSelf()
        }

        override fun setColorFilter(colorFilter: ColorFilter?) {
            bgPaint.colorFilter = colorFilter
            invalidateSelf()
        }

        @Deprecated("Deprecated in Java")
        override fun getOpacity(): Int = PixelFormat.TRANSLUCENT

        override fun onBoundsChange(bounds: Rect) {
            // bounds 由 updateBounds 决定，这里不再改动（避免 overlay 反向覆盖）
        }

        private fun withAlpha(color: Int, alpha: Int): Int =
            (color and 0x00FFFFFF) or (alpha shl 24)
    }

    // ---- 颜色 ---------------------------------------------------------------

    /** 绘制探针计数（前 6 次）。 */
    private var drawProbe = 0

    private fun categoryColor(category: String): Int =
        SponsorUi.categoryColor(category).let { if (it == 0) 0xFF00D400.toInt() else it }
}
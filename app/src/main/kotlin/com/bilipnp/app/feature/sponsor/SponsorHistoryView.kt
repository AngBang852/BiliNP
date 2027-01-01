package com.bilipnp.app.feature.sponsor

import android.graphics.Canvas
import android.graphics.Color
import android.graphics.Paint
import android.graphics.RectF
import android.graphics.Typeface
import android.os.Handler
import android.os.Looper
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import com.bilipnp.app.core.util.Logger

/**
 * 9.26 历史记录页（VertexActivity，整屏 Compose）的封面角标：
 * 读 Compose 语义树（AndroidComposeView.getSemanticsOwner → 根 SemanticsNode）拿可见标题节点的 rect，
 * 按标题反查 bvid / 分类，在 DecorView 上叠一层透明自绘 View，把胶囊角标画到封面的左上角。
 *
 * 语义树里的类几次 R8 改名：SemanticsOwner=n3k2、SemanticsNode=k3k2（k() 取 config e3k2、g() 取 rect、
 * i(false,false) 取子节点）、SemanticsConfiguration=e3k2（Iterable<Map.Entry<key,value>>，key 的 a 字段=名字）。
 * 名字对不上时静默返回，不影响宿主。
 */
internal object SponsorHistoryView {

    private const val HISTORY_ACTIVITY = "kntr.common.compose.launcher.VertexActivity"
    private const val FORCE_TEST = false
    private val main = Handler(Looper.getMainLooper())
    private var overlay: Overlay? = null
    private var attachedDecor: ViewGroup? = null
    private var tickScheduled = false
    private var tickCount = 0
    private var badDumps = 0

    // 2027-01-02：滑动时角标漂移 —— 原来角标位置只在 tick()（每 350ms）里按 Compose 语义树重算一次，
    // 滑动/惯性滚动期间封面每帧都在动，角标却停在 350ms 前的坐标上，直到停下后下一次 tick 才「归位」。
    // 现在挂 DecorView 的 OnPreDrawListener：宿主每一帧要画之前按最新语义树重算角标位置（滑动即跟随）；
    // 同时 Overlay.update 只在角标列表真变化时才 invalidate，静止时不会自己触发下一帧（不会空转）。
    private var preDrawDecor: ViewGroup? = null
    private var preDrawListener: android.view.ViewTreeObserver.OnPreDrawListener? = null
    private var inRefresh = false

    /** 反射句柄缓存（每帧都要走一遍语义树，不能每节点都 getMethod 一次）。 */
    private val methodCache = java.util.HashMap<String, Any>()
    private val fieldCache = java.util.HashMap<String, Any>()
    private val NONE = Any()

    private fun methodOf(cls: Class<*>, name: String, vararg params: Class<*>): java.lang.reflect.Method? {
        val key = cls.name + "#" + name + "/" + params.joinToString(",") { it.name }
        synchronized(methodCache) { methodCache[key]?.let { return it as? java.lang.reflect.Method } }
        val m = runCatching { cls.getMethod(name, *params) }.getOrNull()
        if (m != null) runCatching { m.isAccessible = true }
        synchronized(methodCache) { methodCache[key] = m ?: NONE }
        return m
    }

    private fun fieldOf(cls: Class<*>, name: String): java.lang.reflect.Field? {
        val key = cls.name + "#" + name
        synchronized(fieldCache) { fieldCache[key]?.let { return it as? java.lang.reflect.Field } }
        val f = runCatching { cls.getDeclaredField(name) }.getOrNull()
        if (f != null) runCatching { f.isAccessible = true }
        synchronized(fieldCache) { fieldCache[key] = f ?: NONE }
        return f
    }

    fun install() {
        main.post { schedule(300) }
    }

    private fun schedule(delay: Long) {
        if (tickScheduled) return
        tickScheduled = true
        main.postDelayed({ tickScheduled = false; tick() }, delay)
    }

    private fun detachPreDraw() {
        val d = preDrawDecor; val l = preDrawListener
        preDrawDecor = null; preDrawListener = null
        if (d != null && l != null) runCatching { d.viewTreeObserver.removeOnPreDrawListener(l) }
    }

    private fun attachPreDraw(decor: ViewGroup) {
        if (preDrawDecor === decor && preDrawListener != null) return
        detachPreDraw()
        val l = android.view.ViewTreeObserver.OnPreDrawListener {
            refreshNow(decor)
            true
        }
        runCatching { decor.viewTreeObserver.addOnPreDrawListener(l) }
        preDrawDecor = decor; preDrawListener = l
    }

    /** 按最新语义树重算角标并更新 overlay（OnPreDraw 每帧调用；重入保护）。 */
    private fun refreshNow(decor: ViewGroup) {
        if (inRefresh) return
        val o = overlay ?: return
        if (attachedDecor !== decor) return
        inRefresh = true
        try {
            val badges = collectBadges(decor)
            o.update(badges)
        } finally {
            inRefresh = false
        }
    }

    private fun hide() {
        detachPreDraw()
        attachedDecor?.let { d -> overlay?.let { o -> runCatching { d.removeView(o) } } }
        attachedDecor = null
    }

    private fun tick() {
        runCatching {
            val act = SponsorUi.currentActivityOrNull()
            if (act?.javaClass?.name != HISTORY_ACTIVITY || !HomeFeedLabels.enabled()) {
                hide(); schedule(400); return
            }
            val decor = act.window?.peekDecorView() as? ViewGroup ?: run { schedule(400); return }
            if (attachedDecor !== decor) {
                hide()
                val o = Overlay(act)
                o.layoutParams = FrameLayout.LayoutParams(ViewGroup.LayoutParams.MATCH_PARENT, ViewGroup.LayoutParams.MATCH_PARENT)
                o.isClickable = false; o.isFocusable = false
                runCatching { decor.addView(o) }
                overlay = o; attachedDecor = decor
            }
            val o = overlay ?: run { schedule(400); return }
            attachPreDraw(decor)
            refreshNow(decor)
            tickCount++
            schedule(350)
        }.onFailure { schedule(500) }
    }

    private data class Badge(val left: Float, val top: Float, val text: String, val color: Int)

    private fun collectBadges(decor: ViewGroup): List<Badge> {
        val cv = findComposeView(decor) ?: return emptyList()
        val owner = runCatching { methodOf(cv.javaClass, "getSemanticsOwner")?.invoke(cv) }.getOrNull() ?: return emptyList()
        val root = runCatching { methodOf(owner.javaClass, "a")?.invoke(owner) }.getOrNull() ?: return emptyList()

        val titles = ArrayList<Pair<RectF, String>>()
        val covers = ArrayList<RectF>()
        var count = 0

        fun cfgText(node: Any): String {
            val cfg = runCatching { methodOf(node.javaClass, "k")?.invoke(node) }.getOrNull() ?: return ""
            if (cfg !is Iterable<*>) return ""
            for (e in cfg) {
                val ent = e as? Map.Entry<*, *> ?: continue
                val k = ent.key ?: continue
                val name = runCatching {
                    fieldOf(k.javaClass, "a")?.get(k) as? String
                }.getOrNull() ?: continue
                if (name != "Text") continue
                val v = ent.value
                val s = when (v) {
                    is List<*> -> v.joinToString("|") { x ->
                        runCatching { methodOf(x!!.javaClass, "getText")?.invoke(x) as? String }.getOrNull()
                            ?: x?.toString().orEmpty()
                    }
                    else -> runCatching { methodOf(v!!.javaClass, "getText")?.invoke(v) as? String }.getOrNull()
                        ?: v?.toString().orEmpty()
                }
                if (s.isNotEmpty()) return s
            }
            return ""
        }

        fun rectOf(node: Any): RectF? {
            val r = runCatching { methodOf(node.javaClass, "g")?.invoke(node) }.getOrNull() ?: return null
            val l = runCatching { methodOf(r.javaClass, "getLeft")?.invoke(r) as? Float }.getOrNull() ?: return null
            val t = runCatching { methodOf(r.javaClass, "getTop")?.invoke(r) as? Float }.getOrNull() ?: return null
            val rr = runCatching { methodOf(r.javaClass, "getRight")?.invoke(r) as? Float }.getOrNull() ?: return null
            val b = runCatching { methodOf(r.javaClass, "getBottom")?.invoke(r) as? Float }.getOrNull() ?: return null
            return RectF(l, t, rr, b)
        }

        fun walk(node: Any?, depth: Int) {
            node ?: return
            if (depth > 14 || count > 900) return
            count++
            val rect = rectOf(node)
            if (rect != null) {
                val w = rect.width(); val h = rect.height()
                // 封面图容器：约 490x277（=1440 宽屏下 34% 宽，16:9），靠左
                if (rect.left in 0f..140f && w in 380f..640f && h in 230f..340f) covers.add(rect)
                val txt = cfgText(node)
                if (txt.length in 4..80) titles.add(rect to txt)
            }
            val kids = runCatching {
                methodOf(node.javaClass, "i", java.lang.Boolean.TYPE, java.lang.Boolean.TYPE)?.invoke(node, false, false)
            }.getOrNull() as? List<*>
            kids?.forEach { walk(it, depth + 1) }
        }
        walk(root, 0)

        if (badDumps < 3 && count > 0) {
            badDumps++
            Logger.i("sponsor", "history view nodes=$count titles=${titles.size} covers=${covers.size}")
        }
        val out = ArrayList<Badge>()
        for ((titleRect, text) in titles) {
            val bvid = HomeFeedLabels.bvidByUniqueTitle(text) ?: continue
            val cat = VideoLabelCache.cachedOnly(bvid) ?: run {
                VideoLabelCache.labelOf(bvid) { }
                null
            } ?: (if (FORCE_TEST) "sponsor" else continue)
            if (!ThumbnailLabel.categoryEnabledNow(cat)) continue
            val label = SponsorCategory.of(cat)?.label ?: continue
            // 找与标题同一行的封面
            var best: RectF? = null
            var bestDy = Float.MAX_VALUE
            for (c in covers) {
                val dy = Math.abs((c.top + c.height() / 2) - (titleRect.top + titleRect.height() / 2))
                if (dy < bestDy && dy < 160f) { bestDy = dy; best = c }
            }
            val cover = best ?: continue
            out.add(Badge(cover.left + 16f, cover.top + 16f, label, colorOf(cat)))
        }
        return out
    }

    private fun colorOf(cat: String): Int {
        val c = SponsorUi.categoryColor(cat)
        return (c and 0x00FFFFFF) or (0xE6 shl 24)
    }

    private fun findComposeView(v: View): View? {
        if (v.javaClass.name.contains("AndroidComposeView")) return v
        if (v is ViewGroup) for (i in 0 until minOf(v.childCount, 64)) findComposeView(v.getChildAt(i))?.let { return it }
        return null
    }

    private class Overlay(ctx: android.content.Context) : View(ctx) {
        private val badges = ArrayList<Badge>()
        private val bg = Paint(Paint.ANTI_ALIAS_FLAG)
        private val textPaint = Paint(Paint.ANTI_ALIAS_FLAG).apply {
            color = Color.WHITE
            textSize = 11f * resources.displayMetrics.scaledDensity
            typeface = Typeface.DEFAULT_BOLD
        }
        private val rect = RectF()

        init { setWillNotDraw(false) }

        fun update(list: List<Badge>) {
            // 2027-01-02：内容没变就不 invalidate —— OnPreDraw 每帧都会来，若每帧都 invalidate 会自己
            // 触发下一帧（空转）；只有角标真的动了（滑动）才重画。
            if (badges == list) return
            badges.clear(); badges.addAll(list)
            invalidate()
        }

        override fun onDraw(canvas: Canvas) {
            super.onDraw(canvas)
            val padH = 6f * resources.displayMetrics.density
            val padV = 3f * resources.displayMetrics.density
            val r = 4f * resources.displayMetrics.density
            for (b in badges) {
                val tw = textPaint.measureText(b.text)
                val fm = textPaint.fontMetrics
                val h = fm.descent - fm.ascent + padV * 2
                rect.set(b.left, b.top, b.left + tw + padH * 2, b.top + h)
                bg.color = b.color
                canvas.drawRoundRect(rect, r, r, bg)
                canvas.drawText(b.text, b.left + padH, b.top + padV - fm.ascent, textPaint)
            }
        }
    }
}

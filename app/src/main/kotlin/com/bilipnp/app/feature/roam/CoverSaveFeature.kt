package com.bilipnp.app.feature.roam

import android.app.Activity
import android.content.ContentValues
import android.content.Context
import android.graphics.Color
import android.graphics.drawable.GradientDrawable
import android.os.Build
import android.os.Environment
import android.provider.MediaStore
import android.view.Gravity
import android.view.View
import android.view.ViewGroup
import android.widget.FrameLayout
import android.widget.LinearLayout
import android.widget.TextView
import android.widget.Toast
import com.bilipnp.app.core.config.Prefs
import com.bilipnp.app.core.framework.HookRegistry
import com.bilipnp.app.core.util.Logger
import com.bilipnp.app.core.hook.IHookBridge
import java.io.File
import java.net.HttpURLConnection
import java.net.URL
import java.util.Locale

/**
 * 「长按封面保存封面」。
 *
 * ## 宿主结构（9.21 真机取证）
 *
 * 首页长按卡片弹出的「更多」菜单是 **原生** `BottomSheetDialogFragment`：
 * `com.bilibili.pegasus.feedbackdialog.FeedbackDialogFragmentV5`，菜单项为
 * 「添加至稍后再看 / 不感兴趣：当前视频 / UP / 我的世界」。
 * 它的内容虽然是 `ComposeView`（构造里 `setContent`），但**外层容器是原生 View**，
 * 所以我们不碰 Compose：在弹窗的 decor 上叠一颗自己的按钮即可。
 *
 * 封面地址来自 fragment 的两个 `String` 字段（构造参数 `(String, String, Z)` 直接赋值），
 * 运行时挑出 `http` 开头的那一个；拿不到就静默不显示按钮。
 *
 * ## 行为
 *
 * 开关打开后，长按首页封面 → 弹窗底部出现「保存封面」→ 点击下载并写进系统「下载」目录
 * （API 29+ 走 MediaStore.Downloads，旧系统写公共 Downloads 目录）。
 *
 * 红线：开关默认关；任何反射/网络失败都只 toast，不影响宿主菜单本身。
 */
internal object CoverSaveFeature {

    private const val F = HookRegistry.FEATURE_ROAM
    private const val SITE = 254
    private const val SIG = "pegasus.feedbackdialog#onViewCreated"
    private const val SITE_LONG = 255
    private const val SIG_LONG = "framework.view#performLongClick"
    private const val FRAGMENT = "com.bilibili.pegasus.feedbackdialog.FeedbackDialogFragmentV5"
    private const val TAG = "cover_save"

    /** 保存目录：下载/BiliNP（模块自己的专属文件夹，和别的功能共用同一处）。 */
    private const val FOLDER = "BiliNP"

    fun enabled(): Boolean = Prefs.bool(Prefs.K_ROAM_SAVE_COVER)

    fun install(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching { Class.forName(FRAGMENT, false, cl) }.getOrNull()
        if (cls == null) {
            HookRegistry.register(F, SITE, SIG, false, false, "$FRAGMENT not in host classloader")
            return
        }
        val method = pickLifecycle(cls)
        if (method == null) {
            HookRegistry.register(F, SITE, SIG, true, false, "no onViewCreated/onStart on $FRAGMENT")
            return
        }
        val ok = runCatching {
            xp.hook(method)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE, SIG))
                .intercept { chain ->
                    val result = chain.proceed()
                    runCatching { attach(chain.thisObject, chain.args.getOrNull(0)) }
                    result
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE, SIG, true, ok,
            reason = if (ok) "${method.name} -> 保存封面 pill on feedback sheet" else "hook() rejected",
        )
        Logger.i("roam", "cover_save arm=${method.name} armed=$ok")
        installLongPress(xp)
        installPopupDialog(xp, cl)
    }

    /**
     * 长按菜单的弹窗钩子（`Dialog.show()`）。
     *
     * 9.25 实测：单列首页普通视频卡长按弹出的是 KShare 的 Compose 分享面板 `lgk2`
     * （extends ComponentDialog，不是 FeedbackDialogFragmentV5，也不是旧的
     * `com.bilibili.app.comm.supermenu.core.a`）；旧 SuperMenu（core.a 及其子类）仍保留兼容。
     * 钩子在 `proceed()` 之后按实际对话框类分流到 [attachSharePanel] / [injectRow] / [injectSuperMenu]。
     */
    private fun installPopupDialog(xp: IHookBridge, cl: ClassLoader) {
        val cls = runCatching {
            Class.forName("com.bilibili.app.screen.adjust.widget.InternalScreenAdjustPopupDialog", false, cl)
        }.getOrNull()
        if (cls == null) { Logger.w("roam", "cover_save popup class missing"); return }
        val m = runCatching { android.app.Dialog::class.java.getDeclaredMethod("show") }.getOrNull()
        if (m == null) { Logger.w("roam", "cover_save popup Dialog.show missing"); return }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, 256, "dialog#show"))
                .intercept { chain ->
                    val d = chain.thisObject as? android.app.Dialog
                    val result = chain.proceed()
                    if (d != null) {
                        // 真机取证：实际弹出的可能是 core.a 的子类，不能写死 `javaClass.name ==`；
                        // 沿父类链判断是否 SuperMenu，并在长按后的短窗口内留一行日志便于核对。
                        val fresh = lastCover?.let { System.currentTimeMillis() - it.first < 8_000 } == true
                        if (enabled() && fresh && com.bilipnp.app.core.util.DebugMode.on) {
                            Logger.i("roam", "cover_save dialog shown cls=${d.javaClass.name} super=${d.javaClass.superclass?.name}")
                        }
                        if (isSuperMenuDialog(d) || d.javaClass.name == "lgk2") runCatching { attachDialog(d) }
                    }
                    result
                }
            true
        }.getOrElse { false }
        Logger.i("roam", "cover_save popup arm=Dialog.show armed=$ok")
    }

    /** 是否宿主 SuperMenu（`com.bilibili.app.comm.supermenu.core.a` 或其子类）。 */
    private fun isSuperMenuDialog(d: android.app.Dialog): Boolean {
        var c: Class<*>? = d.javaClass
        while (c != null) {
            if (c.name == "com.bilibili.app.comm.supermenu.core.a") return true
            c = c.superclass
        }
        return false
    }

    private fun attachDialog(dialog: android.app.Dialog?) {
        if (dialog == null || !enabled()) return
        val decor = runCatching { dialog.window?.decorView }.getOrNull() ?: return
        val ctx = decor.context ?: return
        val cover = lastCover?.takeIf { System.currentTimeMillis() - it.first < 15_000 }?.second ?: return
        decor.post {
            runCatching {
                val compose = findComposeView(decor)
                if (com.bilipnp.app.core.util.DebugMode.on) {
                    Logger.i("roam", "cover_save dialog decor=${decor.javaClass.name} compose=${compose?.javaClass?.name} cover=${cover.width}x${cover.height}")
                }
                when {
                    // 9.25 单列：长按弹出的是 KShare 的 Compose 分享面板（lgk2 extends ComponentDialog）。
                    dialog?.javaClass?.name == "lgk2" -> attachSharePanel(decor, ctx, cover)
                    compose != null -> injectRow(ctx, compose, cover)
                    else -> injectSuperMenu(decor, ctx, cover)
                }
            }
        }
    }

    /**
     * 9.25 单列首页长按弹出的不是旧 SuperMenu（core.a），而是 KShare 的 Compose 分享面板 `lgk2`
     * （`SharePanelDialog`，extends ComponentDialog）。真机视图树（SM-S9180，1440x3088，density 3.5）：
     * ```
     * DecorView 1440x3088
     *  └ z8k2 (CoordinatorLayout)
     *     ├ llk2 (BottomSheet 容器) 1440x937 @y=2151
     *     │   └ ComposeView 1440x884 @y=2151   ← 整块分享/操作内容都是 Compose，没有原生 RecyclerView
     *     └ ComposeView (加载指示，GONE)
     * ```
     * Compose 内容实测（截图逐像素量）：6 列网格，每格 66dp、左起 12dp；分享行 6 项占满，
     * 操作行只有 5 项（我不想看 / 稍后再看 / 收藏 / 倍速播放 / 自动播放），**第 6 格天然空着**；
     * 操作行图标区（44dp）顶边距 ComposeView 底约 102dp、图标中心距底 80dp、文案中心距底 44.6dp；
     * 面板里本来就没有底部「取消」按钮（只有右上角 X）。
     *
     * 做法：等面板滑入动画停稳（ComposeView 位置连续两次不变）后，在 DecorView 上按第 6 格叠一个
     * 同规格的自绘操作项（44dp 图标区 + 12sp Ga5 文案），不改宿主 Compose 内容。
     */
    private fun attachSharePanel(decor: View, ctx: Context, cover: android.graphics.Bitmap) {
        if (decor.findViewWithTag<View>(TAG) != null) return
        val decorRoot = decor as? FrameLayout ?: return
        var lastTop = Int.MIN_VALUE
        var lastH = -1
        var stable = 0
        var tries = 0
        fun attempt() {
            if (decor.findViewWithTag<View>(TAG) != null) return
            val compose = findVisibleComposeView(decor)
            if (compose == null || compose.width <= 0 || compose.height <= 0 || tries >= 60) {
                if (tries >= 60) {
                    Logger.w("roam", "cover_save sharepanel give up w=${compose?.width} h=${compose?.height}")
                } else {
                    tries++
                    decor.postDelayed({ runCatching { attempt() } }, 80L)
                }
                return
            }
            val loc = IntArray(2); compose.getLocationInWindow(loc)
            val dloc = IntArray(2); decor.getLocationInWindow(dloc)
            val relTop = loc[1] - dloc[1]
            if (relTop == lastTop && compose.height == lastH) stable++ else stable = 0
            lastTop = relTop
            lastH = compose.height
            if (stable < 2) {
                tries++
                decor.postDelayed({ runCatching { attempt() } }, 80L)
                return
            }
            runCatching {
                val slotW = dp(ctx, 66)
                val itemH = dp(ctx, 67)
                val left = loc[0] - dloc[0] + dp(ctx, 342)
                val top = relTop + compose.height - dp(ctx, 102)
                val item = buildSharePanelItem(ctx, cover)
                item.tag = TAG
                decorRoot.addView(item, FrameLayout.LayoutParams(slotW, itemH).apply {
                    leftMargin = left; topMargin = top
                })
                item.alpha = 0f
                item.animate().alpha(1f).setDuration(140L).start()
                Logger.i("roam", "cover_save sharepanel item added left=$left top=$top w=$slotW h=$itemH composeH=${compose.height} composeTop=$relTop")
            }.onFailure { Logger.w("roam", "cover_save sharepanel inject failed ${it.javaClass.simpleName}: ${it.message}") }
        }
        decor.post { runCatching { attempt() } }
    }

    /** DecorView 里面积最大的可见 ComposeView（lgk2 的内容面板；隐藏的加载指示 ComposeView 不算）。 */
    private fun findVisibleComposeView(root: View): View? {
        var best: View? = null
        var bestArea = 0
        fun walk(v: View) {
            if (v.javaClass.name.contains("ComposeView") && v.visibility == View.VISIBLE) {
                val area = v.width * v.height
                if (area > bestArea) { bestArea = area; best = v }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i))
        }
        walk(root)
        return best
    }

    /** Compose 分享面板第 6 格的自绘操作项：66dp 槽位，44dp 图标区（24dp 线性图标居中）+ 6dp + 12sp 文案。 */
    private fun buildSharePanelItem(ctx: Context, cover: android.graphics.Bitmap): View {
        val color = hostMenuTextColor(ctx)
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            clipChildren = false
        }
        val iconBox = FrameLayout(ctx)
        val glyph: View = hostIcon(ctx)?.let { d ->
            android.widget.ImageView(ctx).apply {
                setImageDrawable(d); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
        } ?: DownloadGlyph(ctx, color)
        iconBox.addView(glyph, FrameLayout.LayoutParams(dp(ctx, 24), dp(ctx, 24), Gravity.CENTER))
        col.addView(iconBox, LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44)))
        val label = TextView(ctx).apply {
            text = "保存封面"; textSize = 12f; setTextColor(color); includeFontPadding = false
            gravity = Gravity.CENTER; maxLines = 1
        }
        col.addView(label, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(ctx, 6) })
        col.isClickable = true
        col.setOnClickListener { saveBitmap(ctx, cover, label) }
        return col
    }

    /**
     * 宿主的 SuperMenu 底栏（9.25 反编译实证）：
     * - 内容布局 `bili_app_dialog_super_new_menu`：底部 sheet 里一个 LinearLayout(`recycler`) 纵向装若干「分组」；
     * - 每个分组 `bili_app_list_item_super_menu_dialog_group` = 标题 + 横向 RecyclerView（左右 padding 11dp）；
     * - 每个操作项 `bili_app_list_item_super_menu_dialog_menu` = 66dp 宽、图标区 44dp、下方 12sp 文案（Ga5）；
     * - 操作行只有 5 项（我不想看/稍后再看/收藏/倍速播放/自动播放），第 6 格天然空着；
     * - 新版样式里底部「取消」TextView 被宿主自己设为 GONE，只留右上角 X ——
     *   所以**不能**再拿「取消可见」当注入前提（旧实现因此空转 40 次后静默放弃）。
     *
     * 2026-12-29 按用户要求：「保存封面」做成操作图标行「自动播放」后面的第 6 个图标项；
     * 不缩宿主 RecyclerView，直接在 DecorView 上按第 6 格的位置叠一个同风格自绘项。
     */
    private fun injectSuperMenu(decor: View, ctx: Context, cover: android.graphics.Bitmap) {
        if (decor.findViewWithTag<View>(TAG) != null) return
        val decorRoot = decor as? FrameLayout ?: run {
            Logger.w("roam", "cover_save supermenu decor is not FrameLayout: ${decor.javaClass.name}")
            return
        }
        fun attempt(tries: Int) {
            if (decor.findViewWithTag<View>(TAG) != null) return
            val rv = findActionRecycler(decor)
            if (rv == null || rv.width <= 0 || rv.height <= 0 || rv.childCount < 2) {
                if (tries >= 40) {
                    Logger.w("roam", "cover_save supermenu give up rv=${rv?.javaClass?.name} w=${rv?.width} h=${rv?.height} n=${rv?.childCount}")
                    return
                }
                decor.postDelayed({ runCatching { attempt(tries + 1) } }, 60L)
                return
            }
            runCatching {
                // ① 旧版底栏（底部「取消」可见）才隐藏并收回它的高度；新版宿主已自己 GONE，不动布局。
                val cancel = findText(decor, "取消")
                if (cancel != null && cancel.visibility == View.VISIBLE && cancel.height > 0) {
                    val cancelH = cancel.height
                    val content = cancel.parent as? ViewGroup
                    val sheet = content?.parent as? ViewGroup
                    cancel.visibility = View.GONE
                    if (content != null && sheet != null) {
                        val lp = sheet.layoutParams
                        val newSheetH = (if (lp.height > 0) lp.height else sheet.height) - cancelH
                        if (newSheetH > rv.height) {
                            lp.height = newSheetH
                            sheet.layoutParams = lp
                            val clp = content.layoutParams
                            if (clp != null && clp.height > 0) {
                                clp.height = (clp.height - cancelH).coerceAtLeast(rv.height)
                                content.layoutParams = clp
                            }
                            sheet.requestLayout()
                        }
                    }
                }
                // ② 第 6 格 = 操作行最后一个子项右沿之后，同宽同高；叠在 DecorView 上，不改宿主 RecyclerView。
                val first = rv.getChildAt(0)
                val last = rv.getChildAt(rv.childCount - 1)
                val slotW = first.width
                if (slotW <= 0) return
                val slotLeft = last.right
                val loc = IntArray(2); rv.getLocationInWindow(loc)
                val dloc = IntArray(2); decor.getLocationInWindow(dloc)
                val left = loc[0] - dloc[0] + slotLeft
                val top = loc[1] - dloc[1]
                val item = buildActionItem(ctx, cover, rv.height)
                item.tag = TAG
                decorRoot.addView(item, FrameLayout.LayoutParams(slotW, rv.height).apply {
                    leftMargin = left; topMargin = top
                })
                item.alpha = 0f
                item.animate().alpha(1f).setDuration(140L).start()
                Logger.i("roam", "cover_save supermenu item added left=$left top=$top w=$slotW h=${rv.height} rvW=${rv.width} rvN=${rv.childCount} slotLeft=$slotLeft")
            }.onFailure { Logger.w("roam", "cover_save supermenu inject failed ${it.javaClass.simpleName}: ${it.message}") }
        }
        decor.post { runCatching { attempt(0) } }
    }

    /** 找到操作图标行：优先取包含「自动播放/我不想看/稍后再看」文案的 RecyclerView；找不到再退回最靠下、子项≥4 的。 */
    private fun findActionRecycler(root: View): ViewGroup? {
        var best: ViewGroup? = null
        var bestTop = -1
        fun containsAction(v: View): Boolean {
            if (v is TextView) {
                val t = v.text?.toString()
                if (t == "自动播放" || t == "我不想看" || t == "稍后再看") return true
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) if (containsAction(v.getChildAt(i))) return true
            return false
        }
        fun walk(v: View, top: Int, byText: Boolean) {
            val isRv = v.javaClass.name.contains("RecyclerView") && v is ViewGroup && v.width > 0
            val ok = isRv && if (byText) v.childCount >= 2 && containsAction(v) else v.childCount >= 4
            if (ok) {
                val absTop = top + v.top
                if (absTop > bestTop) { bestTop = absTop; best = v }
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), top + v.top, byText)
        }
        walk(root, 0, true)
        if (best == null) walk(root, 0, false)
        return best
    }

    /** 宿主操作项的文字/图标色（Ga5，跟随深浅主题）；取不到时退回宿主深色主题实测值。 */
    private fun hostMenuTextColor(ctx: Context): Int {
        val id = runCatching { ctx.resources.getIdentifier("Ga5", "color", "tv.danmaku.bili") }.getOrDefault(0)
        if (id != 0) runCatching { ctx.getColor(id) }.getOrNull()?.let { return it }
        return 0xFF9499A0.toInt()
    }

    /** 与宿主操作图标同风格的第 6 项：66dp 宽槽位内 44dp 图标区 + 6dp 间距 + 12sp 文案（Ga5），居中。 */
    private fun buildActionItem(ctx: Context, cover: android.graphics.Bitmap, itemH: Int): View {
        val color = hostMenuTextColor(ctx)
        val col = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            gravity = Gravity.CENTER_HORIZONTAL
            setPadding(dp(ctx, 3), 0, dp(ctx, 3), 0)
            clipChildren = false
        }
        val iconBox = FrameLayout(ctx)
        val glyph: View = hostIcon(ctx)?.let { d ->
            android.widget.ImageView(ctx).apply {
                setImageDrawable(d); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }
        } ?: DownloadGlyph(ctx, color)
        iconBox.addView(glyph, FrameLayout.LayoutParams(dp(ctx, 22), dp(ctx, 22), Gravity.CENTER))
        col.addView(iconBox, LinearLayout.LayoutParams(dp(ctx, 44), dp(ctx, 44)))
        val label = TextView(ctx).apply {
            text = "保存封面"; textSize = 12f; setTextColor(color); includeFontPadding = false
            gravity = Gravity.CENTER; maxLines = 1
        }
        col.addView(label, LinearLayout.LayoutParams(-2, -2).apply { topMargin = dp(ctx, 6) })
        col.minimumHeight = itemH
        col.isClickable = true
        col.setOnClickListener { saveBitmap(ctx, cover, label) }
        return col
    }

    private fun dp(ctx: Context, v: Int): Int = (v * ctx.resources.displayMetrics.density).toInt()

    private fun findText(v: View, label: String): View? {
        if (v is TextView && v.text?.toString() == label) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findText(v.getChildAt(i), label)?.let { return it }
        return null
    }

    private fun buildSaveOverlay(ctx: Context, cover: android.graphics.Bitmap, rowH: Int): View {
        val row = LinearLayout(ctx).apply {
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            setPadding(dp(ctx, 32), 0, dp(ctx, 32), 0)
        }
        val icon = hostIcon(ctx)
        if (icon != null) {
            row.addView(android.widget.ImageView(ctx).apply {
                setImageDrawable(icon); scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20)).apply { marginEnd = dp(ctx, 16) })
        } else {
            row.addView(DownloadGlyph(ctx), LinearLayout.LayoutParams(dp(ctx, 20), dp(ctx, 20)).apply { marginEnd = dp(ctx, 16) })
        }
        val label = TextView(ctx).apply {
            text = "保存封面"; textSize = 15f; setTextColor(0xFFF2F2F5.toInt()); includeFontPadding = false
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.setOnClickListener { saveBitmap(ctx, cover, label) }
        return LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            tag = TAG
            addView(View(ctx).apply { setBackgroundColor(0xFF2E3033.toInt()) },
                LinearLayout.LayoutParams(-1, dp(ctx, 1).coerceAtLeast(1)).apply { marginStart = dp(ctx, 24); marginEnd = dp(ctx, 24) })
            addView(row, LinearLayout.LayoutParams(-1, 0, 1f))
        }
    }

    private fun findComposeView(v: View): View? {
        if (v.javaClass.name.contains("ComposeView")) return v
        if (v is ViewGroup) for (i in 0 until v.childCount) findComposeView(v.getChildAt(i))?.let { return it }
        return null
    }

    /** 长按那一刻把卡片上的封面抓成位图（弹窗自己不带封面地址）。 */
    private fun installLongPress(xp: IHookBridge) {
        val m = runCatching { View::class.java.getDeclaredMethod("performLongClick") }.getOrNull()
        if (m == null) {
            HookRegistry.register(F, SITE_LONG, SIG_LONG, false, false, "View#performLongClick not resolvable")
            return
        }
        val ok = runCatching {
            xp.hook(m)
                .setExceptionMode(IHookBridge.ExceptionMode.PROTECTIVE)
                .setId(HookRegistry.makeId(F, SITE_LONG, SIG_LONG))
                .intercept { chain ->
                    val view = chain.thisObject as? View
                    if (view != null && enabled()) runCatching { captureCover(view) }
                    chain.proceed()
                }
            true
        }.getOrElse { false }
        HookRegistry.register(
            F, SITE_LONG, SIG_LONG, true, ok,
            reason = if (ok) "View#performLongClick -> snapshot cover bitmap" else "hook() rejected",
        )
        Logger.i("roam", "cover_save arm=longpress armed=$ok")
    }

    private fun pickLifecycle(cls: Class<*>): java.lang.reflect.Method? {
        val viewBundle = runCatching {
            cls.getDeclaredMethod("onViewCreated", View::class.java, android.os.Bundle::class.java)
        }.getOrNull()
        if (viewBundle != null) return viewBundle
        return runCatching { cls.getDeclaredMethod("onStart") }.getOrNull()
    }

    /** 弹窗出现后：读出封面地址，在 decor 上叠一颗「保存封面」按钮。 */
    private fun attach(fragment: Any?, firstArg: Any?) {
        if (fragment == null) return
        if (com.bilipnp.app.core.util.DebugMode.on) {
            Logger.i("roam", "cover_save attach enabled=${enabled()} arg=${firstArg?.javaClass?.simpleName}")
        }
        if (!enabled()) return
        val view = (firstArg as? View) ?: runCatching {
            fragment.javaClass.getMethod("getView").invoke(fragment) as? View
        }.getOrNull() ?: return
        val ctx = view.context ?: return
        if (com.bilipnp.app.core.util.DebugMode.on) {
            val chain = StringBuilder()
            var node: View? = view
            var depth = 0
            while (node != null && depth < 10) {
                val lp = node.layoutParams
                chain.append(node.javaClass.simpleName)
                    .append('#').append(runCatching { node.id }.getOrDefault(0))
                    .append(' ').append(node.width).append('x').append(node.height)
                    .append(" lp=").append(lp?.width).append('x').append(lp?.height)
                    .append(" | ")
                node = node.parent as? View
                depth++
            }
            Logger.i("roam", "cover_save chain $chain")
        }
        // 弹窗自身不带封面地址（构造参数与 map 里都没有），改用长按时抓到的封面位图。
        val cover = lastCover?.takeIf { System.currentTimeMillis() - it.first < 15_000 }?.second ?: return
        view.post {
            runCatching { injectRow(ctx, view, cover) }
        }
    }

    /** 长按时抓到的那张封面（位图 + 时间戳）。 */
    @Volatile private var lastCover: Pair<Long, android.graphics.Bitmap>? = null

    /**
     * 首页卡片长按：把被按的那张卡片里的封面图抓成位图。
     *
     * 宿主的更多菜单不带封面地址（`FeedbackDialogFragmentV5` 的构造参数与 map 里都没有），
     * 但封面此刻已经画在 ImageView 上，直接抓图最省事，也不依赖图片库的内部实现。
     */
    private fun captureCover(root: View) {
        // 单列首页长按根往往只是卡片上的「播放容器」：CardFragmentWithScrollContainer（1310x735，
        // 自身无背景、无子 View，draw 出来是空白黑图）；真正的封面 ImageView 在它的祖先（整张卡片）里。
        // 所以先在 root 子树里找，找不到就逐级往父容器找（最多 4 层，且父容器宽度不能明显超出卡片）。
        var anchor: View = root
        var steps = 0
        var image = largestImage(root)
        if (image == null) {
            var p = root.parent as? ViewGroup
            while (p != null && steps < 4) {
                // 父容器若比卡片宽出太多（说明已经爬到整页/列表），停止。
                if (root.width > 0 && p.width > root.width * 1.25f) break
                val found = largestImage(p)
                steps++
                if (found != null) { image = found; anchor = p; break }
                p = p.parent as? ViewGroup
            }
        }
        // 仍然找不到：退回把长按根自己画进位图（旧行为，能画出来的卡照旧可用）。
        val target = image ?: root.takeIf {
            val area = it.width * it.height
            val ratio = if (it.height > 0) it.width.toFloat() / it.height else 0f
            area > 200 * 120 && (it.javaClass.name.contains("CardFragment") || it.javaClass.name.contains("Cover", true) || ratio in 1.2f..2.2f)
        }
        if (com.bilipnp.app.core.util.DebugMode.on) {
            Logger.i("roam", "cover_save capture cls=${root.javaClass.simpleName} up=$steps anchor=${anchor.javaClass.simpleName} image=${target?.javaClass?.simpleName} ${target?.width}x${target?.height}")
        }
        if (target == null) return
        if (target.width <= 0 || target.height <= 0) return
        runCatching {
            val bitmap = android.graphics.Bitmap.createBitmap(
                target.width, target.height, android.graphics.Bitmap.Config.ARGB_8888,
            )
            target.draw(android.graphics.Canvas(bitmap))
            lastCover = System.currentTimeMillis() to bitmap
        }
    }

    private fun largestImage(view: View): View? {
        var best: View? = null
        var bestArea = 0
        val debug = com.bilipnp.app.core.util.DebugMode.on
        val tree = if (debug) StringBuilder() else null
        fun walk(v: View, depth: Int) {
            val area = v.width * v.height
            val isImage = v is android.widget.ImageView && v.drawable != null
            val cls = v.javaClass.name
            // 2026-12-29：单列首页的长按根是 CardFragmentWithScrollContainer，封面不再是带 drawable 的 ImageView
            // （实测 largestImage 返回 null → 弹窗里没有「保存封面」）。这里同时接受自定义封面 View
            // （类名含 Cover/Image）或带图片背景的 View；只要能在 Canvas 上 draw 出来就能抓图。
            val looksCover = cls.contains("Cover", true) || cls.contains("Image", true)
            val hasImageBg = v.background != null && v.background !is android.graphics.drawable.ColorDrawable
            if (area > bestArea && (isImage || (v !== view && (looksCover || hasImageBg) && area > 100 * 100))) {
                bestArea = area; best = v
            }
            val dumpTree = debug && (cls.contains("CardFragmentWithScrollContainer") || (best == null && tree != null && depth == 0))
            if (tree != null && (dumpTree || best == null) && depth <= 9 && area > 40 * 40) {
                val extra = when (v) {
                    is android.widget.ImageView -> " imgDrawable=${v.drawable?.javaClass?.simpleName}"
                    else -> " bg=${v.background?.javaClass?.simpleName}"
                }
                tree.append("  ".repeat(depth)).append(v.javaClass.simpleName)
                    .append(' ').append(v.width).append('x').append(v.height).append(extra).append('\n')
            }
            if (v is ViewGroup) for (i in 0 until v.childCount) walk(v.getChildAt(i), depth + 1)
        }
        walk(view, 0)
        if (tree != null && (best == null || view.javaClass.name.contains("CardFragmentWithScrollContainer"))) {
            Logger.i("roam", "cover_save tree ${view.javaClass.simpleName} best=${best?.javaClass?.simpleName}:\n$tree")
        }
        return best
    }

    /** 封面地址：构造参数里两个 String，挑 http 开头的那一个；找不到就扫全部 String 字段。 */
    private fun coverUrl(fragment: Any): String? {
        val names = arrayOf("J", "K")
        for (name in names) {
            val value = stringField(fragment, name)
            if (value != null && value.startsWith("http", true)) return value
        }
        for (field in fragment.javaClass.declaredFields) {
            if (field.type != String::class.java) continue
            val value = runCatching {
                field.isAccessible = true
                field.get(fragment) as? String
            }.getOrNull()
            if (value != null && value.startsWith("http", true)) return value
        }
        if (com.bilipnp.app.core.util.DebugMode.on) {
            val dump = names.joinToString(" ") { name ->
                "$name=${stringField(fragment, name)?.take(40).orEmpty()}"
            }
            val fields = fragment.javaClass.declaredFields.joinToString(", ") { field ->
                runCatching {
                    field.isAccessible = true
                    val value = field.get(fragment)
                    val text = when (value) {
                        null -> "null"
                        is String -> value.take(40)
                        else -> value.javaClass.simpleName
                    }
                    "${field.name}:${field.type.simpleName}=$text"
                }.getOrDefault("${field.name}:?")
            }
            val args = runCatching {
                (fragment.javaClass.getMethod("getArguments").invoke(fragment) as? android.os.Bundle)
                    ?.keySet()?.joinToString(",")
            }.getOrNull()
            val map = runCatching {
                fragment.javaClass.getDeclaredField("I").apply { isAccessible = true }
                    .get(fragment) as? Map<*, *>
            }.getOrNull()
            val mapDump = map?.entries?.joinToString(", ") { (k, v) ->
                "$k=${(v as? String)?.take(50) ?: v?.javaClass?.simpleName}"
            }
            val list = runCatching {
                fragment.javaClass.getDeclaredField("H").apply { isAccessible = true }
                    .get(fragment) as? List<*>
            }.getOrNull()
            val listDump = list?.joinToString(", ") { it?.javaClass?.simpleName ?: "null" }
            Logger.i("roam", "cover_save no-url $dump | map=$mapDump | list=$listDump | args=$args")
        }
        return null
    }

    private fun stringField(target: Any, name: String): String? = runCatching {
        target.javaClass.getDeclaredField(name).apply { isAccessible = true }.get(target) as? String
    }.getOrNull()

    /**
     * 把「保存封面」做成**和宿主菜单项一样的一行**：同样的圆角卡片底、同样的行高、
     * 左侧线性图标 + 16sp 文字。
     *
     * 宿主菜单内容是 `ComposeView`，插不进去；所以把 ComposeView 连同我们的行一起放进
     * 一个纵向容器里，整行就长在菜单的卡片内部，视觉上和原生项一致。
     */
    private fun injectRow(ctx: Context, anchor: View, cover: android.graphics.Bitmap) {
        val parent = anchor.parent as? ViewGroup ?: return
        if (parent.findViewWithTag<View>(TAG) != null) return
        val density = ctx.resources.displayMetrics.density
        fun dp(v: Int) = (v * density).toInt()

        val row = LinearLayout(ctx).apply {
            tag = TAG
            orientation = LinearLayout.HORIZONTAL
            gravity = Gravity.CENTER_VERTICAL
            minimumHeight = dp(52)
            setPadding(dp(16), 0, dp(16), 0)
            // 宿主分组卡片实测底色 #242628；这一行是「最后一组」的追加行，只圆下面两角。
            background = GradientDrawable().apply {
                cornerRadii = floatArrayOf(
                    0f, 0f, 0f, 0f,
                    dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(), dp(12).toFloat(),
                )
                setColor(0xFF242628.toInt())
            }
            isClickable = true
            isFocusable = true
        }
        val icon = hostIcon(ctx)
        if (icon != null) {
            row.addView(android.widget.ImageView(ctx).apply {
                setImageDrawable(icon)
                scaleType = android.widget.ImageView.ScaleType.FIT_CENTER
            }, LinearLayout.LayoutParams(dp(15), dp(15)).apply { marginEnd = dp(14) })
        } else {
            row.addView(DownloadGlyph(ctx), LinearLayout.LayoutParams(dp(15), dp(15)).apply {
                marginEnd = dp(14)
            })
        }
        val label = TextView(ctx).apply {
            text = "保存封面"
            textSize = 14f
            setTextColor(0xFFF2F2F5.toInt())
            includeFontPadding = false
        }
        row.addView(label, LinearLayout.LayoutParams(0, ViewGroup.LayoutParams.WRAP_CONTENT, 1f))
        row.setOnClickListener { saveBitmap(ctx, cover, label) }

        val wrap = LinearLayout(ctx).apply {
            orientation = LinearLayout.VERTICAL
            setPadding(dp(16), 0, dp(16), dp(8))
            // 分组内行与行之间那条细线（左侧留白），让这一行读起来是同一张卡的下一行。
            addView(View(ctx).apply { setBackgroundColor(0xFF2E3033.toInt()) },
                LinearLayout.LayoutParams(-1, dp(1).coerceAtLeast(1)).apply { marginStart = dp(16) })
            addView(row, LinearLayout.LayoutParams(-1, ViewGroup.LayoutParams.WRAP_CONTENT))
        }

        // 视图链：ComposeView → FrameLayout(wrap) → CoordinatorLayout → …
        // 那个 FrameLayout 就是弹窗内容容器（圆角底色画在它上面）。做法：
        // 把 ComposeView 的高度加高一行（内容仍顶对齐，底部多出空白），
        // 再把我们这一行放进容器的**底部**——于是行落在菜单底色内部、紧贴最后一项。
        val container = anchor.parent as? ViewGroup ?: return
        val baseHeight = if (anchor.height > 0) anchor.height else anchor.measuredHeight
        if (baseHeight <= 0) return
        val rowHeight = dp(52)
        // Compose 内容底部自带约 32dp 留白；把它抵掉，这一行才真正贴住最后一项。
        val bottomPad = dp(32)
        anchor.layoutParams = (anchor.layoutParams ?: FrameLayout.LayoutParams(-1, baseHeight)).apply {
            height = baseHeight + rowHeight - bottomPad
        }
        container.addView(
            wrap,
            FrameLayout.LayoutParams(-1, rowHeight, Gravity.BOTTOM),
        )
        row.alpha = 0f
        row.animate().alpha(1f).setDuration(120L).start()
    }

    /**
     * 直接复用宿主的图标资源：按常见名字去宿主包里找 drawable，找到就用它自己的图，
     * 线宽/圆角/视觉重量和菜单里其它项天然一致；找不到才退回自绘图标。
     */
    private fun hostIcon(ctx: Context): android.graphics.drawable.Drawable? {
        val pkg = "tv.danmaku.bili"
        for (name in ICON_CANDIDATES) {
            val id = runCatching { ctx.resources.getIdentifier(name, "drawable", pkg) }.getOrDefault(0)
            if (id == 0) continue
            val drawable = runCatching { ctx.getDrawable(id) }.getOrNull() ?: continue
            runCatching { drawable.setTint(hostMenuTextColor(ctx)) }
            if (com.bilipnp.app.core.util.DebugMode.on) {
                Logger.i("roam", "cover_save host icon=$name")
            }
            return drawable
        }
        return null
    }

    private val ICON_CANDIDATES = listOf(
        "ic_download", "ic_file_download", "ic_action_download", "icon_download",
        "bili_ic_download", "ic_download_line", "ic_download_white", "ic_video_download",
        "ic_save", "ic_save_line", "ic_save_white", "ic_cover_save", "ic_download_cover",
        "ic_pic_download", "ic_image_download",
    )

    /** 和宿主菜单同风格的线性下载图标（托盘 + 下箭头）。 */
    private class DownloadGlyph(ctx: Context, color: Int = 0xFFE6E6EA.toInt()) : View(ctx) {
        private val paint = android.graphics.Paint(android.graphics.Paint.ANTI_ALIAS_FLAG).apply {
            style = android.graphics.Paint.Style.STROKE
            strokeWidth = resources.displayMetrics.density * 1.8f
            strokeCap = android.graphics.Paint.Cap.ROUND
            strokeJoin = android.graphics.Paint.Join.ROUND
            this.color = color
        }

        override fun onDraw(canvas: android.graphics.Canvas) {
            val w = width.toFloat()
            val h = height.toFloat()
            if (w <= 0f || h <= 0f) return
            val cx = w / 2f
            canvas.drawLine(cx, h * 0.12f, cx, h * 0.62f, paint)
            val path = android.graphics.Path().apply {
                moveTo(cx - w * 0.18f, h * 0.42f)
                lineTo(cx, h * 0.64f)
                lineTo(cx + w * 0.18f, h * 0.42f)
            }
            canvas.drawPath(path, paint)
            val tray = android.graphics.Path().apply {
                moveTo(w * 0.16f, h * 0.70f)
                lineTo(w * 0.16f, h * 0.88f)
                lineTo(w * 0.84f, h * 0.88f)
                lineTo(w * 0.84f, h * 0.70f)
            }
            canvas.drawPath(tray, paint)
        }
    }

    private fun saveBitmap(ctx: Context, bitmap: android.graphics.Bitmap, pill: TextView) {
        pill.isEnabled = false
        pill.text = "保存中…"
        Thread {
            val result = runCatching { writeBitmap(ctx, bitmap) }
            val activity = com.bilipnp.app.core.util.HostActivity.unwrap(ctx)
            activity?.runOnUiThread {
                val message = result.getOrElse { "保存失败：${it.javaClass.simpleName}" }
                Toast.makeText(ctx, message, Toast.LENGTH_SHORT).show()
                pill.text = "保存封面"
                pill.isEnabled = true
            }
        }.apply { name = "bilinp-cover-save" }.start()
    }

    private fun writeBitmap(ctx: Context, bitmap: android.graphics.Bitmap): String {
        val name = "bilinp_cover_${System.currentTimeMillis()}.jpg"
        val bytes = java.io.ByteArrayOutputStream().use { out ->
            bitmap.compress(android.graphics.Bitmap.CompressFormat.JPEG, 92, out)
            out.toByteArray()
        }
        return write(ctx, name, bytes)
    }

    private fun write(ctx: Context, name: String, bytes: ByteArray): String {
        val mime = when (name.substringAfterLast('.')) {
            "png" -> "image/png"
            "webp" -> "image/webp"
            else -> "image/jpeg"
        }
        if (Build.VERSION.SDK_INT >= 29) {
            val values = ContentValues().apply {
                put(MediaStore.MediaColumns.DISPLAY_NAME, name)
                put(MediaStore.MediaColumns.MIME_TYPE, mime)
                put(MediaStore.MediaColumns.RELATIVE_PATH, "${Environment.DIRECTORY_DOWNLOADS}/$FOLDER")
                put(MediaStore.MediaColumns.IS_PENDING, 1)
            }
            val uri = ctx.contentResolver.insert(MediaStore.Downloads.EXTERNAL_CONTENT_URI, values)
                ?: return "保存失败：无法创建文件"
            ctx.contentResolver.openOutputStream(uri)?.use { it.write(bytes) }
            values.clear()
            values.put(MediaStore.MediaColumns.IS_PENDING, 0)
            ctx.contentResolver.update(uri, values, null, null)
            return "已保存到下载：$name"
        }
        val dir = File(Environment.getExternalStoragePublicDirectory(Environment.DIRECTORY_DOWNLOADS), FOLDER)
        dir.mkdirs()
        File(dir, name).writeBytes(bytes)
        return "已保存到下载：$name"
    }

    private fun register(resolved: Boolean, armed: Boolean, reason: String) {
        HookRegistry.register(F, SITE, SIG, resolved, armed, reason)
    }
}
